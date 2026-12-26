package net.firedevops.firemud.accountservice.service.session;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Tenant creation may rely on playable-dev's Coordination Redis only while it is the exact primary
 * the installer recorded. The install tool resets or restores its data only while no Account Pod
 * runs, and never promotes the replica. It records a restarted primary under a higher fence, and
 * takes the same advisory lock exclusively for that, so no tenant creation spans the change. A
 * lease holds that lock on its own connection, which can be lost at any moment, so a transaction
 * that relies on the lease also holds it itself until it commits or rolls back.
 */
final class AccountFirstWalkCoordinationQualification
    implements AccountTenantCreationAdmissionCoordinationQualification {
  private static final String LOCK = "firemud-first-walk-account-coordination/";
  private static final Pattern RUN_ID = Pattern.compile("[0-9a-f]{40}");
  private static final int VALIDATION_SECONDS = 5;

  /** Each lease keeps one pooled connection while its caller opens SQL on another. */
  static final int LEASES = 3;

  private static final int LEASE_WAIT_SECONDS = 2;
  private final Semaphore leases = new Semaphore(LEASES);
  private final DataSource database;
  private final AccountCoordinationPinnedConnectionProvider redis;
  private final Supplier<byte[]> bindingFile;
  private final String bindingId;

  AccountFirstWalkCoordinationQualification(
      DataSource database,
      AccountCoordinationPinnedConnectionProvider redis,
      Supplier<byte[]> bindingFile,
      String bindingId) {
    this.database = Objects.requireNonNull(database);
    this.redis = Objects.requireNonNull(redis);
    this.bindingFile = Objects.requireNonNull(bindingFile);
    this.bindingId = Objects.requireNonNull(bindingId);
  }

  @Override
  public Optional<Lease> acquire(String familyScope, String protectedBindingId) {
    outsideSql();
    if (!AccountTenantCreationAdmissionRedisKeys.QUALIFICATION_SCOPE.equals(familyScope)
        || !bindingId.equals(protectedBindingId)) {
      return Optional.empty();
    }
    if (!permitted()) return Optional.empty();
    Connection session = null;
    Held held = null;
    boolean leased = false;
    try {
      session = database.getConnection();
      if (!query(session, "SELECT pg_try_advisory_lock_shared(hashtextextended(?, 0))")) {
        return Optional.empty();
      }
      // Owns the lock before the file is read, so an unreadable binding releases it too.
      held = new Held(session);
      held.original = binding();
      held.requireCurrent();
      var acquired = held;
      held = null;
      session = null;
      leased = true;
      return Optional.of(acquired);
    } catch (SQLException unavailable) {
      throw unavailable();
    } finally {
      try {
        if (held != null) held.close();
        else if (session != null) close(session);
      } finally {
        // A held lease that failed here has already returned its own permit.
        if (!leased && held == null) leases.release();
      }
    }
  }

  private boolean permitted() {
    try {
      return leases.tryAcquire(LEASE_WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private Binding binding() {
    var fields =
        AccountFirstWalkMounts.json(
            bindingFile.get(),
            "coordination-binding/binding.json",
            "firemud-first-walk-coordination-binding/v1",
            Set.of("bindingId", "fence", "primaryRunId"));
    var binding =
        new Binding(
            fields.text("bindingId"), fields.positive("fence"), fields.text("primaryRunId"));
    if (!bindingId.equals(binding.id())) throw fields.invalid("bindingId");
    if (!RUN_ID.matcher(binding.runId()).matches()) throw fields.invalid("primaryRunId");
    return binding;
  }

  private void requirePrimary(String runId) {
    try (var connection = redis.openPinnedConnection()) {
      var commands = connection.sync();
      if (!AccountGameplayDelegationRedisClient.REQUIRED_ACL_IDENTITY.equals(commands.aclWhoami())
          || !has(commands.info("server"), "run_id:" + runId)
          || !has(commands.info("persistence"), "aof_enabled:1")) {
        throw unavailable();
      }
      var replication = commands.info("replication");
      if (!has(replication, "role:master")
          || replication
              .lines()
              .noneMatch(line -> line.startsWith("slave") && line.contains("state=online"))) {
        throw unavailable();
      }
    }
  }

  private static boolean has(String info, String line) {
    return info != null && info.lines().anyMatch(line::equals);
  }

  /** Every query takes the lock's own text and answers one boolean. */
  private boolean query(Connection session, String sql) throws SQLException {
    try (var statement = session.prepareStatement(sql)) {
      statement.setQueryTimeout(VALIDATION_SECONDS);
      statement.setString(1, LOCK + bindingId);
      try (var result = statement.executeQuery()) {
        return result.next() && result.getBoolean(1);
      }
    }
  }

  private static void close(Connection session) {
    try {
      session.close();
    } catch (SQLException closing) {
      throw unavailable();
    }
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Coordination qualification cannot start inside SQL");
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact playable-dev Coordination primary is unavailable");
  }

  private record Binding(String id, long fence, String runId) {}

  private final class Held implements Lease {
    private final Connection session;
    private Binding original;
    private final AtomicBoolean closed = new AtomicBoolean();

    private Held(Connection session) {
      this.session = session;
    }

    @Override
    public String scope() {
      return AccountTenantCreationAdmissionRedisKeys.QUALIFICATION_SCOPE;
    }

    @Override
    public String protectedBindingId() {
      return original.id();
    }

    @Override
    public long fence() {
      return original.fence();
    }

    /**
     * Inside SQL the caller's transaction joins the lock first, so the installer waits for its
     * commit even if this lease is lost after the check. Then only the held lock and the file are
     * checked: no network call may start there.
     */
    @Override
    public void requireCurrent() {
      boolean inTransaction = TransactionSynchronizationManager.isActualTransactionActive();
      try {
        if (closed.get()
            || (inTransaction && !joinedByTransaction())
            || !query(
                session,
                "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype = 'advisory'"
                    + " AND pid = pg_backend_pid() AND mode = 'ShareLock' AND granted"
                    + " AND objsubid = 1 AND ((classid::bigint << 32) | objid::bigint)"
                    + " = hashtextextended(?, 0))")
            || !original.equals(binding())) {
          throw unavailable();
        }
      } catch (SQLException lost) {
        throw unavailable();
      }
      if (!inTransaction) requirePrimary(original.runId());
    }

    private boolean joinedByTransaction() throws SQLException {
      if (!TransactionSynchronizationManager.hasResource(database)) return false;
      var transaction = DataSourceUtils.getConnection(database);
      try {
        return query(
            transaction, "SELECT pg_try_advisory_xact_lock_shared(hashtextextended(?, 0))");
      } finally {
        DataSourceUtils.releaseConnection(transaction, database);
      }
    }

    @Override
    public void close() {
      if (!closed.compareAndSet(false, true)) return;
      try {
        if (!query(session, "SELECT pg_advisory_unlock_shared(hashtextextended(?, 0))")) {
          session.abort(Runnable::run);
        }
      } catch (SQLException lost) {
        // Never return a session that may still hold the lock to the pool.
        try {
          session.abort(Runnable::run);
        } catch (SQLException aborting) {
          throw unavailable();
        }
      } finally {
        leases.release();
        AccountFirstWalkCoordinationQualification.close(session);
      }
    }
  }
}
