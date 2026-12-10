package integration.net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import integration.net.firedevops.firemud.accountservice.AccountTenantCreatorBootstrapIntegrationFixture;
import io.grpc.Context;
import io.grpc.Deadline;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.repository.AccountCapacityRefusalBudgetRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCreationBootstrapOperationRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.AccountTenantCapacityOwner;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.jdbc.PgStatement;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** PostgreSQL proof of the installed Account capacity schema and its durable write boundaries. */
class AccountTenantCapacityMigrationPostgresIntegrationTest {
  private static final AccountPostgresIntegrationFixture POSTGRES =
      new AccountPostgresIntegrationFixture();

  @BeforeAll
  static void start() {
    POSTGRES.start();
  }

  @AfterAll
  static void stop() {
    POSTGRES.stop();
  }

  private static FluentConfiguration capacityMigrations(DataSource data, String schema) {
    return Flyway.configure()
        .dataSource(data)
        .schemas(schema)
        .defaultSchema(schema)
        .placeholders(java.util.Map.of("serviceSchema", schema))
        .locations("classpath:db/migration");
  }

  @Test
  void retainedStatementCancelsWithinRemainingBudgetWithoutDiscardingPooledConnection() {
    try (var pool = new HikariDataSource()) {
      pool.setDataSource(POSTGRES.dataSource());
      pool.setMaximumPoolSize(1);
      pool.setMinimumIdle(0);
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(pool), SQLDialect.POSTGRES);
      var tx = new TransactionTemplate(new DataSourceTransactionManager(pool));
      tx.setReadOnly(true);
      int backend = dsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      var budgetBeforeListener = new AtomicLong();
      var driverTimeout = new AtomicLong();
      var queryElapsed = new AtomicLong();
      assertThatThrownBy(() ->
              tx.executeWithoutResult(status -> {
                dsl.execute("SET LOCAL statement_timeout = 5000");
                var executeStart = new AtomicReference<Long>();
                var ticker =
                    new Deadline.Ticker() {
                      @Override
                      public long nanoTime() {
                        Long start = executeStart.get();
                        return start == null ? 0 : System.nanoTime() - start;
                      }
                    };
                var deadline = Deadline.after(1, TimeUnit.SECONDS, ticker);
                var sampled =
                    dsl.configuration()
                        .deriveAppending(
                            ExecuteListener.onExecuteStart(ctx -> {
                              executeStart.set(System.nanoTime());
                              budgetBeforeListener.set(
                                  deadline.timeRemaining(TimeUnit.MILLISECONDS));
                            }))
                        .dsl();
                DSLContext retained =
                    java.util.Objects.requireNonNull(
                        ReflectionTestUtils.invokeMethod(
                            AccountTenantCapacityOwner.class,
                            "retainedQueryDsl",
                            sampled,
                            Context.ROOT,
                            deadline));
                var observed =
                    retained
                        .configuration()
                        .deriveAppending(
                            ExecuteListener.onExecuteStart(ctx -> {
                              try {
                                driverTimeout.set(
                                    java.util.Objects.requireNonNull(ctx.statement())
                                        .unwrap(PgStatement.class)
                                        .getQueryTimeoutMs());
                              } catch (java.sql.SQLException failure) {
                                throw new AssertionError(
                                    "Driver timeout could not be sampled", failure);
                              }
                            }))
                        .dsl();
                long started = System.nanoTime();
                try {
                  observed.fetch("SELECT pg_sleep(4)");
                } finally {
                  queryElapsed.set(System.nanoTime() - started);
                }
              }))
          .isInstanceOfSatisfying(
              DataAccessException.class,
              cancelled -> {
                assertThat(cancelled.sqlState()).isEqualTo("57014");
                assertThat(cancelled)
                    .hasMessageContaining("canceling statement due to user request");
              });
      assertThat(budgetBeforeListener.get()).isPositive();
      assertThat(driverTimeout.get()).isPositive().isLessThanOrEqualTo(budgetBeforeListener.get());
      // Leave two seconds of scheduler tolerance, but not enough for the full four-second sleep.
      assertThat(queryElapsed.get()).isPositive().isLessThan(TimeUnit.SECONDS.toNanos(3));
      // The cancel and rollback finished before the very same backend serves its next borrower.
      assertThat(dsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class))
          .isEqualTo(backend);
      assertThat(dsl.fetchSingle("SELECT 1").get(0, Integer.class)).isEqualTo(1);
    }
  }

  @Test
  void refusalsRequireTypedCauseAndGloballyUniqueAttempt() {
    String schema = "capacity_typed_refusals_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(POSTGRES.dataSource()).execute("CREATE SCHEMA " + schema);
    var data = POSTGRES.dataSource(schema);
    try {
      capacityMigrations(data, schema).load().migrate();
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      var tenant = source();
      transaction.executeWithoutResult(status ->
          new FreshTenantIdentityAssociationRepository(dsl, "prod").importVerified(tenant));
      transaction.executeWithoutResult(status ->
          new AccountCapacityRefusalBudgetRepository(dsl).provision(tenant.canonicalTenantId(), 2));
      UUID retainedAttempt = UUID.randomUUID();
      String insertRefusal =
          "INSERT INTO account_capacity_origin_decisions (tenant_uuid, request_id, admission_id,"
              + " capacity_rearm_fence, admission_attempt_id, mutation_digest, canonical_payload,"
              + " decision, decision_id, refusal_code) VALUES (?, ?, ?, 1, ?, ?, ?, 'NO_ACCEPT', ?, ?)";
      Object[] exact = {
        tenant.canonicalTenantId(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        retainedAttempt,
        "c".repeat(64),
        new byte[] {3},
        UUID.randomUUID(),
        null
      };
      assertThatThrownBy(() -> dsl.execute(insertRefusal, exact))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure)
                    .hasMessageContaining("account_capacity_origin_refusal_cause_required");
              });
      exact[exact.length - 1] = "UNKNOWN";
      assertThatThrownBy(() -> dsl.execute(insertRefusal, exact))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure)
                    .hasMessageContaining("account_capacity_origin_refusal_code_check");
              });
      assertThat(originRows(dsl, tenant.canonicalTenantId())).isEmpty();
      assertThat(refusalSlots(dsl)).isEmpty();
      exact[exact.length - 1] = "CAPACITY_QUOTA_EXCEEDED";
      assertThat(dsl.execute(insertRefusal, exact)).isEqualTo(1);
      var original = originRows(dsl, tenant.canonicalTenantId());
      Object[] duplicate = exact.clone();
      duplicate[0] = UUID.randomUUID();
      duplicate[1] = UUID.randomUUID();
      duplicate[2] = UUID.randomUUID();
      duplicate[6] = UUID.randomUUID();
      assertThatThrownBy(() -> dsl.execute(insertRefusal, duplicate))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23505");
                assertThat(failure).hasMessageContaining("account_capacity_origin_attempt_unique");
              });
      assertThat(originRows(dsl, tenant.canonicalTenantId())).isEqualTo(original);
      assertThat(refusalSlots(dsl))
          .containsExactly(new RefusalSlot(tenant.canonicalTenantId(), 1, (UUID) exact[6]));
    } finally {
      new JdbcTemplate(POSTGRES.dataSource()).execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }

  @Test
  void bootstrapClaimedBeforeCapacitySchemaIsNotBackfilledByTheUpgrade() {
    String schema = "capacity_upgrade_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(POSTGRES.dataSource()).execute("CREATE SCHEMA " + schema);
    var data = POSTGRES.dataSource(schema);
    try {
      capacityMigrations(data, schema).target("1038").load().migrate();
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      var repository = new FreshTenantIdentityAssociationRepository(dsl, "prod");
      var operations = new AccountTenantCreationBootstrapOperationRepository(dsl);
      var existing = source();
      var historical =
          Objects.requireNonNull(
              transaction.execute(status -> {
                repository.importVerified(existing);
                return AccountTenantCreatorBootstrapIntegrationFixture.claimBootstrap(
                    operations, new AccountRepository(dsl).save(creator()), existing);
              }));
      assertThat(historical.status()).isEqualTo("IN_PROGRESS");
      capacityMigrations(data, schema).load().migrate();
      // The upgrade must not stamp an association that predates the capacity schema.
      assertThat(
              Objects.requireNonNull(
                      dsl.fetchOne(
                          "SELECT capacity_birth_transaction FROM"
                              + " account_fresh_tenant_identity_associations WHERE"
                              + " canonical_tenant_id = ?",
                          existing.canonicalTenantId()))
                  .get("capacity_birth_transaction"))
          .isNull();
      var completed =
          Objects.requireNonNull(
              transaction.execute(status -> {
                var operation = operations.findForUpdate(historical.requestId()).orElseThrow();
                return operations.complete(
                    operation.requestId(),
                    AccountTenantCreatorBootstrapIntegrationFixture.completion(operation));
              }));
      assertThat(completed.status()).isEqualTo("COMMITTED");
      assertThat(dsl.fetchCount(DSL.table("account_tenant_capacity_usage"))).isZero();
      assertThat(dsl.fetchCount(DSL.table("account_tenant_capacity_reservations"))).isZero();
    } finally {
      new JdbcTemplate(POSTGRES.dataSource()).execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }

  @Test
  void lateBootstrapCompletionAndPlainNewImportCannotInitializeCapacity() {
    String schema = "capacity_migration_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(POSTGRES.dataSource()).execute("CREATE SCHEMA " + schema);
    var data = POSTGRES.dataSource(schema);
    try {
      capacityMigrations(data, schema).load().migrate();
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      var repository = new FreshTenantIdentityAssociationRepository(dsl, "prod");
      var operations = new AccountTenantCreationBootstrapOperationRepository(dsl);
      var existing = source();
      var claimed =
          Objects.requireNonNull(
              transaction.execute(status -> {
                repository.importVerified(existing);
                return AccountTenantCreatorBootstrapIntegrationFixture.claimBootstrap(
                    operations, new AccountRepository(dsl).save(creator()), existing);
              }));
      assertThat(claimed.status()).isEqualTo("IN_PROGRESS");
      var retained = transaction.execute(status -> repository.read(existing.canonicalTenantId()));
      assertThat(retained).contains(existing);
      assertThat(
              Objects.requireNonNull(
                      dsl.fetchOne(
                          "SELECT capacity_birth_transaction FROM"
                              + " account_fresh_tenant_identity_associations WHERE"
                              + " canonical_tenant_id = ?",
                          existing.canonicalTenantId()))
                  .get("capacity_birth_transaction"))
          .isNotNull();
      var completed =
          Objects.requireNonNull(
              transaction.execute(status -> {
                var operation = operations.findForUpdate(claimed.requestId()).orElseThrow();
                assertThat(operation.status()).isEqualTo("IN_PROGRESS");
                assertThat(operation.creationOperationId()).isEqualTo(existing.operationId());
                assertThat(operation.requestPayload()).isEqualTo(claimed.requestPayload());
                return operations.complete(
                    operation.requestId(),
                    AccountTenantCreatorBootstrapIntegrationFixture.completion(operation));
              }));
      assertThat(completed.status()).isEqualTo("COMMITTED");
      assertThat(completed.tenantUuid()).isEqualTo(existing.canonicalTenantId());
      assertThat(dsl.fetchCount(DSL.table("account_tenant_capacity_usage"))).isZero();
      var later = source();
      transaction.executeWithoutResult(status -> repository.importVerified(later));
      assertThat(
              Objects.requireNonNull(
                      dsl.fetchOne(
                          "SELECT capacity_birth_transaction FROM"
                              + " account_fresh_tenant_identity_associations WHERE"
                              + " canonical_tenant_id = ?",
                          later.canonicalTenantId()))
                  .get("capacity_birth_transaction"))
          .isNotNull();
      assertThat(dsl.fetchCount(DSL.table("account_tenant_capacity_usage"))).isZero();
      assertThat(dsl.fetchCount(DSL.table("account_tenant_capacity_reservations"))).isZero();
      assertThat(dsl.fetchCount(DSL.table("account_capacity_origin_decisions"))).isZero();
      assertThat(dsl.fetchCount(DSL.table("account_capacity_origin_refusal_budget"))).isZero();
      var budgets = new AccountCapacityRefusalBudgetRepository(dsl);
      assertThatThrownBy(() ->
              transaction.execute(
                  status -> budgets.requireReady(existing.canonicalTenantId(), 4, 2)))
          .isInstanceOf(AccountTenantCapacityRepository.CapacityException.class);
      transaction.executeWithoutResult(
          status -> budgets.provision(existing.canonicalTenantId(), 4));
      var beforeBudget =
          dsl.fetchSingle(
                  "SELECT *, xmin::text AS row_version FROM account_capacity_origin_refusal_budget"
                      + " WHERE tenant_uuid=?",
                  existing.canonicalTenantId())
              .intoMap();
      transaction.executeWithoutResult(
          status -> budgets.provision(existing.canonicalTenantId(), 4));
      assertThat(
              dsl.fetchSingle(
                      "SELECT *, xmin::text AS row_version FROM"
                          + " account_capacity_origin_refusal_budget WHERE tenant_uuid=?",
                      existing.canonicalTenantId())
                  .intoMap())
          .isEqualTo(beforeBudget);
      Long readyHeadroom =
          transaction.execute(status -> budgets.requireReady(existing.canonicalTenantId(), 4, 2));
      assertThat(readyHeadroom).isEqualTo(4L);
      assertThatThrownBy(() ->
              transaction.executeWithoutResult(
                  status -> budgets.provision(existing.canonicalTenantId(), 5)))
          .isInstanceOf(AccountTenantCapacityRepository.CapacityException.class);
      assertThatThrownBy(() ->
              transaction.execute(status -> budgets.requireReady(later.canonicalTenantId(), 4, 1)))
          .isInstanceOf(AccountTenantCapacityRepository.CapacityException.class);
      assertThatThrownBy(() ->
              transaction.executeWithoutResult(
                  status -> budgets.provision(existing.canonicalTenantId(), 0)))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(dsl.fetchCount(DSL.table("account_tenant_capacity_usage"))).isZero();
      assertThat(dsl.fetchCount(DSL.table("account_tenant_capacity_reservations"))).isZero();
      assertThat(dsl.fetchCount(DSL.table("account_capacity_origin_decisions"))).isZero();

    } finally {
      new JdbcTemplate(POSTGRES.dataSource()).execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }

  @Test
  void refusalBudgetRunsAfterIdentityArbitrationAndCountsTheInsertedLastSlot() throws Exception {
    String schema = "capacity_arbitration_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(POSTGRES.dataSource()).execute("CREATE SCHEMA " + schema);
    var data = POSTGRES.dataSource(schema);
    try {
      capacityMigrations(data, schema).load().migrate();
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      var tenant = source();
      transaction.executeWithoutResult(status -> {
        new FreshTenantIdentityAssociationRepository(dsl, "prod").importVerified(tenant);
        new AccountCapacityRefusalBudgetRepository(dsl).provision(tenant.canonicalTenantId(), 1);
      });
      UUID request = UUID.randomUUID(),
          admission = UUID.randomUUID(),
          attempt = UUID.randomUUID(),
          decision = UUID.randomUUID();
      String insert =
          """
          INSERT INTO account_capacity_origin_decisions
          (tenant_uuid, request_id, admission_id, capacity_rearm_fence, admission_attempt_id,
           mutation_digest, canonical_payload, decision, decision_id, refusal_code)
          VALUES (?, ?, ?, 1, ?, ?, ?, 'NO_ACCEPT', ?, 'CAPACITY_QUOTA_EXCEEDED')
          ON CONFLICT DO NOTHING
          """;
      Object[] original = {
        tenant.canonicalTenantId(),
        request,
        admission,
        attempt,
        "a".repeat(64),
        new byte[] {1},
        decision
      };
      assertThat(dsl.execute(insert, original)).isEqualTo(1);
      var retained =
          dsl.fetchSingle(
                  "SELECT *, xmin::text AS row_version FROM account_capacity_origin_decisions")
              .intoMap();
      var retainedBudget =
          dsl.fetchSingle(
                  "SELECT *, xmin::text AS row_version FROM account_capacity_origin_refusal_budget")
              .intoMap();
      // SQL arbitration: a different candidate decision ID for the same original is skipped
      // and must not charge the budget.
      Object[] retry = original.clone();
      retry[retry.length - 1] = UUID.randomUUID();
      assertThat(dsl.execute(insert, retry)).isZero();
      assertThat(
              dsl.fetchSingle(
                      "SELECT *, xmin::text AS row_version FROM"
                          + " account_capacity_origin_refusal_budget")
                  .intoMap())
          .isEqualTo(retainedBudget);
      assertThatThrownBy(() ->
              dsl.execute(
                  insert,
                  tenant.canonicalTenantId(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  "a".repeat(64),
                  new byte[] {1},
                  UUID.randomUUID()))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> assertThat(failure.sqlState()).isEqualTo("23514"));
      // A different outer identity with the same global attempt reaches conflict arbitration,
      // not the missing budget guard. The repository then verifies exact retained identity.
      assertThat(
              dsl.execute(
                  insert,
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  attempt,
                  "b".repeat(64),
                  new byte[] {2},
                  UUID.randomUUID()))
          .isZero();
      assertThat(
              dsl.fetchSingle(
                      "SELECT *, xmin::text AS row_version FROM account_capacity_origin_decisions")
                  .intoMap())
          .usingRecursiveComparison()
          .isEqualTo(retained);
      // A genuinely new refusal without a budget still fails and leaves no evidence.
      assertThatThrownBy(() ->
              dsl.execute(
                  insert,
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  "b".repeat(64),
                  new byte[] {2},
                  UUID.randomUUID()))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> assertThat(failure.sqlState()).isEqualTo("23514"));
      assertThat(dsl.fetchCount(DSL.table("account_capacity_origin_decisions"))).isEqualTo(1);

      var concurrentTenant = source();
      transaction.executeWithoutResult(status -> {
        new FreshTenantIdentityAssociationRepository(dsl, "prod").importVerified(concurrentTenant);
        new AccountCapacityRefusalBudgetRepository(dsl)
            .provision(concurrentTenant.canonicalTenantId(), 1);
      });
      UUID winningRequest = UUID.randomUUID();
      UUID winningAdmission = UUID.randomUUID();
      UUID winningAttempt = UUID.randomUUID();
      UUID winningDecision = UUID.randomUUID();
      UUID losingRequest = UUID.randomUUID();
      UUID losingAdmission = UUID.randomUUID();
      UUID losingAttempt = UUID.randomUUID();
      UUID losingDecision = UUID.randomUUID();
      assertThat(losingRequest).isNotEqualTo(winningRequest);
      assertThat(losingAdmission).isNotEqualTo(winningAdmission);
      assertThat(losingAttempt).isNotEqualTo(winningAttempt);
      String concurrentRefusalInsert =
          "INSERT INTO account_capacity_origin_decisions "
              + "(tenant_uuid, request_id, admission_id, capacity_rearm_fence, "
              + "admission_attempt_id, mutation_digest, canonical_payload, decision, "
              + "decision_id, refusal_code) "
              + "VALUES (?, ?, ?, 1, ?, ?, ?, 'NO_ACCEPT', ?, 'CAPACITY_QUOTA_EXCEEDED') "
              + "ON CONFLICT DO NOTHING";
      try (var stale = data.getConnection();
          var winner = data.getConnection()) {
        stale.setTransactionIsolation(java.sql.Connection.TRANSACTION_SERIALIZABLE);
        stale.setAutoCommit(false);
        winner.setAutoCommit(true);
        var staleDsl = DSL.using(stale, SQLDialect.POSTGRES);
        // Both origins are distinct and belong to one tenant with exactly one refusal slot.
        // Establish the losing transaction's snapshot before the winner commits its last slot.
        assertThat(
                staleDsl.fetch(
                    "SELECT slot FROM account_capacity_origin_refusal_slots WHERE tenant_uuid = ?",
                    concurrentTenant.canonicalTenantId()))
            .isEmpty();
        assertThat(
                DSL.using(winner, SQLDialect.POSTGRES)
                    .execute(
                        concurrentRefusalInsert,
                        concurrentTenant.canonicalTenantId(),
                        winningRequest,
                        winningAdmission,
                        winningAttempt,
                        "c".repeat(64),
                        new byte[] {3},
                        winningDecision))
            .isEqualTo(1);
        assertThatThrownBy(() ->
                staleDsl.execute(
                    concurrentRefusalInsert,
                    concurrentTenant.canonicalTenantId(),
                    losingRequest,
                    losingAdmission,
                    losingAttempt,
                    "d".repeat(64),
                    new byte[] {4},
                    losingDecision))
            .isInstanceOfSatisfying(
                org.jooq.exception.DataAccessException.class,
                failure -> assertThat(failure.sqlState()).isEqualTo("40001"));
        stale.rollback();
      }

      var winningOrigin =
          dsl.fetchSingle(
                  "SELECT *, xmin::text AS row_version FROM account_capacity_origin_decisions "
                      + "WHERE tenant_uuid = ?",
                  concurrentTenant.canonicalTenantId())
              .intoMap();
      assertThat(winningOrigin)
          .containsEntry("request_id", winningRequest)
          .containsEntry("admission_id", winningAdmission)
          .containsEntry("admission_attempt_id", winningAttempt)
          .containsEntry("decision", "NO_ACCEPT")
          .containsEntry("decision_id", winningDecision)
          .containsEntry("refusal_code", "CAPACITY_QUOTA_EXCEEDED");
      // Retry the exact rolled-back loser in a fresh transaction/snapshot, not a new original.
      var retryTransaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      retryTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
      assertThatThrownBy(() ->
              retryTransaction.executeWithoutResult(status ->
                  dsl.execute(
                      concurrentRefusalInsert,
                      concurrentTenant.canonicalTenantId(),
                      losingRequest,
                      losingAdmission,
                      losingAttempt,
                      "d".repeat(64),
                      new byte[] {4},
                      losingDecision)))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure).hasMessageContaining("Capacity refusal budget is exhausted");
              });
      assertThat(
              dsl.fetch(
                      "SELECT *, xmin::text AS row_version FROM account_capacity_origin_decisions "
                          + "WHERE tenant_uuid = ?",
                      concurrentTenant.canonicalTenantId())
                  .intoMaps())
          .usingRecursiveComparison()
          .isEqualTo(List.of(winningOrigin));
      assertThat(
              dsl.fetch(
                      "SELECT tenant_uuid, slot, decision_id "
                          + "FROM account_capacity_origin_refusal_slots WHERE tenant_uuid = ?",
                      concurrentTenant.canonicalTenantId())
                  .map(row ->
                      new RefusalSlot(
                          row.get("tenant_uuid", UUID.class),
                          row.get("slot", Long.class),
                          row.get("decision_id", UUID.class))))
          .containsExactly(
              new RefusalSlot(concurrentTenant.canonicalTenantId(), 1, winningDecision));
    } finally {
      new JdbcTemplate(POSTGRES.dataSource()).execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }

  @Test
  void paidCutoffUpgradePreservesRetainedEvaluationAndMakesFreshCutoffImmutable() {
    String schema = "capacity_paid_cutoff_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(POSTGRES.dataSource()).execute("CREATE SCHEMA " + schema);
    var data = POSTGRES.dataSource(schema);
    try {
      configureFlyway(data, schema, "1045").migrate();
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      var tenant = source();
      transaction.executeWithoutResult(status ->
          new FreshTenantIdentityAssociationRepository(dsl, "prod").importVerified(tenant));

      String legacyEvaluation = digest('a');
      String freshEvaluation = digest('b');
      String caller = "spiffe://firemud/ns/prod/sa/game-session-service";
      Instant evaluatedAt = Instant.parse("2026-11-02T00:00:00Z");
      var databaseExpiry = AccountTenantCapacityRepository.at(evaluatedAt.plusSeconds(30));
      var originalCutoff =
          AccountTenantCapacityRepository.at(evaluatedAt.plusSeconds(43).plusNanos(123_456_000));
      dsl.execute(
          "INSERT INTO account_tenant_capacity_evaluations (evaluation_identity, snapshot_identity,"
              + " tenant_uuid, caller_workload, owner_service, canonical_evidence, evaluated_at,"
              + " expires_at) VALUES (?, ?, ?, ?, 'game-session-service', ?, ?::timestamptz,"
              + " ?::timestamptz)",
          legacyEvaluation,
          digest('c'),
          tenant.canonicalTenantId(),
          caller,
          new byte[] {10, 0, 12},
          AccountTenantCapacityRepository.at(evaluatedAt),
          databaseExpiry);
      String legacyRowSql =
          "SELECT ((to_jsonb(evaluation) - 'original_paid_cutoff')"
              + " || jsonb_build_object('_original_xmin', evaluation.xmin::text))::text"
              + " FROM account_tenant_capacity_evaluations evaluation WHERE evaluation_identity = ?";
      String priorHistorySql =
          "SELECT (to_jsonb(history)"
              + " || jsonb_build_object('_original_xmin', history.xmin::text))::text AS image"
              + " FROM flyway_schema_history history WHERE version IS DISTINCT FROM '1046'"
              + " ORDER BY installed_rank";
      var legacyRow = dsl.fetchSingle(legacyRowSql, legacyEvaluation).get(0, String.class);
      var priorHistory = dsl.fetch(priorHistorySql).getValues("image", String.class);
      assertThat(priorHistory).isNotEmpty();

      var successor = configureFlyway(data, schema, "1046");
      assertThat(successor.migrate().migrationsExecuted).isEqualTo(1);
      assertThat(successor.validateWithResult().validationSuccessful).isTrue();
      assertThat(dsl.fetch(priorHistorySql).getValues("image", String.class))
          .isEqualTo(priorHistory);
      assertThat(dsl.fetchSingle(legacyRowSql, legacyEvaluation).get(0, String.class))
          .isEqualTo(legacyRow);

      String cutoffSql =
          "SELECT original_paid_cutoff FROM account_tenant_capacity_evaluations"
              + " WHERE evaluation_identity = ?";
      assertThat(dsl.fetchSingle(cutoffSql, legacyEvaluation).get(0)).isNull();

      assertThat(
              dsl.execute(
                  "INSERT INTO account_tenant_capacity_evaluations (evaluation_identity,"
                      + " snapshot_identity, tenant_uuid, caller_workload, owner_service,"
                      + " canonical_evidence, evaluated_at, expires_at, original_paid_cutoff)"
                      + " VALUES (?, ?, ?, ?, 'game-session-service', ?, ?::timestamptz,"
                      + " ?::timestamptz, ?::timestamptz)",
                  freshEvaluation,
                  digest('d'),
                  tenant.canonicalTenantId(),
                  caller,
                  new byte[] {13, 0, 14},
                  AccountTenantCapacityRepository.at(evaluatedAt),
                  databaseExpiry,
                  originalCutoff))
          .isEqualTo(1);
      assertThat(
              AccountTenantCapacityRepository.time(
                  dsl.fetchSingle(cutoffSql, freshEvaluation), "original_paid_cutoff"))
          .isEqualTo(originalCutoff.toInstant());

      assertThatThrownBy(() ->
              dsl.execute(
                  "UPDATE account_tenant_capacity_evaluations SET original_paid_cutoff ="
                      + " ?::timestamptz WHERE evaluation_identity = ?",
                  originalCutoff.plusSeconds(1),
                  freshEvaluation))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure)
                    .hasMessageContaining(
                        "Capacity evaluation and historical attempt evidence is immutable");
              });
      assertThat(
              AccountTenantCapacityRepository.time(
                  dsl.fetchSingle(cutoffSql, freshEvaluation), "original_paid_cutoff"))
          .isEqualTo(originalCutoff.toInstant());
    } finally {
      new JdbcTemplate(POSTGRES.dataSource()).execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }

  @Test
  void foldedCapacityBaselineUpgradesThrough1042WithoutRewritingRowsOrHistory() {
    verifyFoldedCapacityUpgrade(false);
    verifyFoldedCapacityUpgrade(true);
  }

  private static void verifyFoldedCapacityUpgrade(boolean populated) {
    String schema = "capacity_trigger_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(POSTGRES.dataSource()).execute("CREATE SCHEMA " + schema);
    var data = POSTGRES.dataSource(schema);
    try {
      configureFlyway(data, schema, "1040.1").migrate();
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      CapacityFixture capacity = populated ? populateCapacity(dsl, transaction) : null;
      PredecessorImage before1041 = predecessorImage(dsl);
      configureFlyway(data, schema, "1041").migrate();
      assertThat(migrationHistoryImage(dsl))
          .startsWith(before1041.migrationHistoryImage().toArray(String[]::new));
      assertThat(capacityFreshnessTableImages(dsl)).isEqualTo(before1041.tableImages());
      List<String> after1041Triggers = otherCapacityTriggerImages(dsl);
      assertThat(after1041Triggers).containsAll(before1041.otherTriggerImages());
      assertThat(after1041Triggers).isEqualTo(before1041.otherTriggerImages());
      assertThat(after1041Triggers)
          .anyMatch(image -> image.contains(":account_capacity_origin_reservation_guard:"));
      assertThat(exactUsageFunctionImage(dsl)).isEqualTo(before1041.exactUsageFunctionImage());
      assertThat(migrationChecksum(dsl)).isEqualTo(before1041.migrationChecksum());
      assertThat(
              dsl.fetch(
                      "SELECT version FROM flyway_schema_history WHERE success AND version IN ('1040', '1040.1', '1041') ORDER BY installed_rank")
                  .getValues("version", String.class))
          .containsExactly("1040", "1040.1", "1041");
      PredecessorImage before = predecessorImage(dsl);

      configureFlyway(data, schema, "1042").migrate();

      assertThat(migrationHistoryImage(dsl))
          .startsWith(before.migrationHistoryImage().toArray(String[]::new));
      assertThat(migrationChecksum(dsl)).isEqualTo(before.migrationChecksum());
      assertThat(capacityFreshnessTableImages(dsl)).isEqualTo(before.tableImages());
      assertThat(otherCapacityTriggerImages(dsl)).isEqualTo(before.otherTriggerImages());
      assertThat(exactUsageFunctionImage(dsl)).isEqualTo(before.exactUsageFunctionImage());
      assertThat(
              dsl.fetch(
                      "SELECT version FROM flyway_schema_history WHERE success AND version IN ('1040', '1040.1', '1041', '1042') ORDER BY installed_rank")
                  .getValues("version", String.class))
          .containsExactly("1040", "1040.1", "1041", "1042");
      assertThat(configureFlyway(data, schema, "1042").validateWithResult().validationSuccessful)
          .isTrue();
      assertReservationConstraintTriggers(dsl);

      if (populated) {
        assertCapacityTriggerBehavior(dsl, transaction, Objects.requireNonNull(capacity));
      }
    } finally {
      new JdbcTemplate(POSTGRES.dataSource()).execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }

  @Test
  void onlyFreshRefusalsSpendSlotsAndAcceptedOriginsRetainExactEvidence() {
    String schema = "capacity_refusal_slots_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(POSTGRES.dataSource()).execute("CREATE SCHEMA " + schema);
    var data = POSTGRES.dataSource(schema);
    try {
      capacityMigrations(data, schema).load().migrate();
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      var budgets = new AccountCapacityRefusalBudgetRepository(dsl);
      var tenant = source();
      var otherTenant = source();
      assertThat(otherTenant.canonicalTenantId()).isNotEqualTo(tenant.canonicalTenantId());
      transaction.executeWithoutResult(status -> {
        var tenants = new FreshTenantIdentityAssociationRepository(dsl, "prod");
        tenants.importVerified(tenant);
        tenants.importVerified(otherTenant);
      });

      transaction.executeWithoutResult(status -> {
        budgets.provision(tenant.canonicalTenantId(), 3);
        budgets.provision(otherTenant.canonicalTenantId(), 3);
      });
      UUID firstDecision = insertQuotaRefusal(dsl, tenant.canonicalTenantId());
      UUID secondDecision = insertQuotaRefusal(dsl, tenant.canonicalTenantId());
      UUID otherDecision = insertQuotaRefusal(dsl, otherTenant.canonicalTenantId());
      var acceptedTenant = source();
      var operations = new AccountTenantCreationBootstrapOperationRepository(dsl);
      transaction.executeWithoutResult(status -> {
        new FreshTenantIdentityAssociationRepository(dsl, "prod").importVerified(acceptedTenant);
        var claimed =
            AccountTenantCreatorBootstrapIntegrationFixture.claimBootstrap(
                operations, new AccountRepository(dsl).save(creator()), acceptedTenant);
        var current = operations.findForUpdate(claimed.requestId()).orElseThrow();
        assertThat(current.status()).isEqualTo("IN_PROGRESS");
        operations.complete(
            current.requestId(),
            AccountTenantCreatorBootstrapIntegrationFixture.completion(current));
      });

      Long remainingHeadroom =
          transaction.execute(status -> budgets.requireReady(tenant.canonicalTenantId(), 3, 1));
      assertThat(remainingHeadroom).isEqualTo(1L);
      assertThatThrownBy(() ->
              transaction.execute(status -> budgets.requireReady(tenant.canonicalTenantId(), 3, 2)))
          .isInstanceOf(AccountTenantCapacityRepository.CapacityException.class);
      Long otherRemainingHeadroom =
          transaction.execute(
              status -> budgets.requireReady(otherTenant.canonicalTenantId(), 3, 2));
      assertThat(otherRemainingHeadroom).isEqualTo(2L);
      var expectedSlots =
          List.of(
              new RefusalSlot(tenant.canonicalTenantId(), 1, firstDecision),
              new RefusalSlot(tenant.canonicalTenantId(), 2, secondDecision),
              new RefusalSlot(otherTenant.canonicalTenantId(), 1, otherDecision));
      String insertedDecision =
          "INSERT INTO account_capacity_origin_decisions (tenant_uuid, request_id, admission_id,"
              + " capacity_rearm_fence, admission_attempt_id, mutation_digest, canonical_payload,"
              + " decision, decision_id, refusal_code, evaluation_identity) VALUES"
              + " (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";
      assertThat(
              dsl.fetchOne(
                  "SELECT 1 FROM account_capacity_origin_refusal_budget WHERE tenant_uuid = ?",
                  acceptedTenant.canonicalTenantId()))
          .isNull();
      var accepted = freshAcceptedAttempt(dsl);
      transaction.executeWithoutResult(status ->
          insertAcceptedCapacityAttempt(dsl, acceptedTenant.canonicalTenantId(), accepted, 0, 1));
      assertThat(
              dsl.fetchOne(
                  "SELECT 1 FROM account_capacity_origin_refusal_slots WHERE tenant_uuid = ?",
                  acceptedTenant.canonicalTenantId()))
          .isNull();
      assertThat(refusalSlots(dsl)).containsExactlyInAnyOrderElementsOf(expectedSlots);
      assertTenantCapacityInventoryMatches(dsl, acceptedTenant.canonicalTenantId());
      assertThatThrownBy(() ->
              dsl.execute(
                  "INSERT INTO account_capacity_origin_refusal_slots (tenant_uuid, slot,"
                      + " decision_id) VALUES (?, 3, ?)",
                  acceptedTenant.canonicalTenantId(),
                  accepted.decisionId()))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> assertThat(failure.sqlState()).isEqualTo("23514"));
      assertThatThrownBy(() ->
              dsl.execute(
                  "INSERT INTO account_capacity_origin_refusal_slots (tenant_uuid, slot,"
                      + " decision_id) VALUES (?, 3, ?)",
                  acceptedTenant.canonicalTenantId(),
                  firstDecision))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> assertThat(failure.sqlState()).isEqualTo("23514"));
      assertThat(refusalSlots(dsl)).containsExactlyInAnyOrderElementsOf(expectedSlots);

      var acceptedOriginsBeforeReplay = originRows(dsl, acceptedTenant.canonicalTenantId());
      var acceptedReservationsBeforeReplay =
          reservationRows(dsl, acceptedTenant.canonicalTenantId());
      var acceptedUsageBeforeReplay = usageRows(dsl, acceptedTenant.canonicalTenantId());
      assertThat(acceptedOriginsBeforeReplay)
          .anySatisfy(row ->
              assertThat(row)
                  .containsEntry("request_id", accepted.requestId())
                  .containsEntry("admission_id", accepted.admissionId())
                  .containsEntry("admission_attempt_id", accepted.attemptId())
                  .containsEntry("mutation_digest", accepted.digest())
                  .containsEntry("decision", "ACCEPTED")
                  .containsEntry("evaluation_identity", accepted.evaluationIdentity())
                  .containsEntry(
                      "payload", java.util.HexFormat.of().formatHex(accepted.payload())));
      assertThat(acceptedReservationsBeforeReplay)
          .anySatisfy(row ->
              assertThat(row)
                  .containsEntry("request_id", accepted.requestId())
                  .containsEntry("admission_id", accepted.admissionId())
                  .containsEntry("admission_attempt_id", accepted.attemptId())
                  .containsEntry("mutation_digest", accepted.digest())
                  .containsEntry("capacity_delta", 1L)
                  .containsEntry("evaluation_identity", accepted.evaluationIdentity())
                  .containsEntry(
                      "payload", java.util.HexFormat.of().formatHex(accepted.payload())));

      assertThat(
              dsl.execute(
                  insertedDecision,
                  acceptedTenant.canonicalTenantId(),
                  accepted.requestId(),
                  accepted.admissionId(),
                  1L,
                  accepted.attemptId(),
                  accepted.digest(),
                  accepted.payload(),
                  "ACCEPTED",
                  UUID.randomUUID(),
                  null,
                  accepted.evaluationIdentity()))
          .isZero();
      assertThat(originRows(dsl, acceptedTenant.canonicalTenantId()))
          .isEqualTo(acceptedOriginsBeforeReplay);
      assertThat(reservationRows(dsl, acceptedTenant.canonicalTenantId()))
          .isEqualTo(acceptedReservationsBeforeReplay);
      assertThat(usageRows(dsl, acceptedTenant.canonicalTenantId()))
          .isEqualTo(acceptedUsageBeforeReplay);

      var rolledBackAccepted = freshAcceptedAttempt(dsl);
      transaction.executeWithoutResult(status -> {
        insertAcceptedCapacityAttempt(
            dsl, acceptedTenant.canonicalTenantId(), rolledBackAccepted, 1, 2);
        status.setRollbackOnly();
      });
      assertThat(
              dsl.fetchOne(
                  "SELECT 1 FROM account_capacity_origin_decisions WHERE tenant_uuid = ? AND"
                      + " request_id = ? AND admission_id = ?",
                  acceptedTenant.canonicalTenantId(),
                  rolledBackAccepted.requestId(),
                  rolledBackAccepted.admissionId()))
          .isNull();
      assertThat(
              dsl.fetchOne(
                  "SELECT 1 FROM account_tenant_capacity_reservations WHERE tenant_uuid = ? AND"
                      + " request_id = ? AND admission_id = ?",
                  acceptedTenant.canonicalTenantId(),
                  rolledBackAccepted.requestId(),
                  rolledBackAccepted.admissionId()))
          .isNull();
      assertThat(
              dsl.fetchOne(
                  "SELECT 1 FROM account_tenant_capacity_evaluations WHERE evaluation_identity = ?",
                  rolledBackAccepted.evaluationIdentity()))
          .isNull();
      assertThat(originRows(dsl, acceptedTenant.canonicalTenantId()))
          .isEqualTo(acceptedOriginsBeforeReplay);
      assertThat(reservationRows(dsl, acceptedTenant.canonicalTenantId()))
          .isEqualTo(acceptedReservationsBeforeReplay);
      assertThat(usageRows(dsl, acceptedTenant.canonicalTenantId()))
          .isEqualTo(acceptedUsageBeforeReplay);
      assertTenantCapacityInventoryMatches(dsl, acceptedTenant.canonicalTenantId());

      UUID refusedWithoutBudgetRequest = UUID.randomUUID();
      UUID refusedWithoutBudgetAdmission = UUID.randomUUID();
      assertThatThrownBy(() ->
              dsl.execute(
                  insertedDecision,
                  acceptedTenant.canonicalTenantId(),
                  refusedWithoutBudgetRequest,
                  refusedWithoutBudgetAdmission,
                  1L,
                  UUID.randomUUID(),
                  "7".repeat(64),
                  new byte[] {24, 25},
                  "NO_ACCEPT",
                  UUID.randomUUID(),
                  "CAPACITY_QUOTA_EXCEEDED",
                  null))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure).hasMessageContaining("Capacity refusal budget is unavailable");
              });
      assertThat(originRows(dsl, acceptedTenant.canonicalTenantId()))
          .isEqualTo(acceptedOriginsBeforeReplay);
      assertThat(reservationRows(dsl, acceptedTenant.canonicalTenantId()))
          .isEqualTo(acceptedReservationsBeforeReplay);
      assertThat(usageRows(dsl, acceptedTenant.canonicalTenantId()))
          .isEqualTo(acceptedUsageBeforeReplay);
      assertThat(refusalSlots(dsl)).containsExactlyInAnyOrderElementsOf(expectedSlots);

      UUID freshRequest = UUID.randomUUID();
      UUID freshAdmission = UUID.randomUUID();
      UUID freshAttempt = UUID.randomUUID();
      UUID freshDecision = UUID.randomUUID();
      Object[] freshRefusal = {
        tenant.canonicalTenantId(),
        freshRequest,
        freshAdmission,
        1L,
        freshAttempt,
        "f".repeat(64),
        new byte[] {13, 14},
        "NO_ACCEPT",
        freshDecision,
        "CAPACITY_QUOTA_EXCEEDED",
        null
      };
      transaction.executeWithoutResult(status -> {
        assertThat(dsl.execute(insertedDecision, freshRefusal)).isEqualTo(1);
        status.setRollbackOnly();
      });
      assertThat(refusalSlots(dsl)).containsExactlyInAnyOrderElementsOf(expectedSlots);
      assertThat(dsl.execute(insertedDecision, freshRefusal)).isEqualTo(1);
      expectedSlots =
          List.of(
              new RefusalSlot(tenant.canonicalTenantId(), 1, firstDecision),
              new RefusalSlot(tenant.canonicalTenantId(), 2, secondDecision),
              new RefusalSlot(tenant.canonicalTenantId(), 3, freshDecision),
              new RefusalSlot(otherTenant.canonicalTenantId(), 1, otherDecision));
      assertThat(refusalSlots(dsl)).containsExactlyInAnyOrderElementsOf(expectedSlots);

      Object[] refusalReplay = freshRefusal.clone();
      refusalReplay[8] = UUID.randomUUID();
      assertThat(dsl.execute(insertedDecision, refusalReplay)).isZero();
      assertThat(refusalSlots(dsl)).containsExactlyInAnyOrderElementsOf(expectedSlots);
      assertThat(
              dsl.execute(
                  insertedDecision,
                  tenant.canonicalTenantId(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  1L,
                  freshAttempt,
                  "1".repeat(64),
                  new byte[] {15},
                  "NO_ACCEPT",
                  UUID.randomUUID(),
                  "CAPACITY_QUOTA_EXCEEDED",
                  null))
          .isZero();
      assertThat(refusalSlots(dsl)).containsExactlyInAnyOrderElementsOf(expectedSlots);

      assertThatThrownBy(() ->
              dsl.execute(
                  insertedDecision,
                  tenant.canonicalTenantId(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  1L,
                  UUID.randomUUID(),
                  "2".repeat(64),
                  new byte[] {16},
                  "NO_ACCEPT",
                  UUID.randomUUID(),
                  "CAPACITY_QUOTA_EXCEEDED",
                  null))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure).hasMessageContaining("Capacity refusal budget is exhausted");
              });
      assertThat(dsl.fetchCount(DSL.table("account_capacity_origin_decisions"))).isEqualTo(5);
      assertThat(refusalSlots(dsl)).containsExactlyInAnyOrderElementsOf(expectedSlots);

      assertThatThrownBy(() ->
              dsl.execute(
                  "UPDATE account_capacity_origin_refusal_slots SET slot = slot + 10 WHERE"
                      + " tenant_uuid = ? AND slot = 1",
                  tenant.canonicalTenantId()))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure ->
                  assertThat(failure)
                      .hasMessageContaining("Account capacity origin decisions are immutable"));
      assertThatThrownBy(() ->
              dsl.execute(
                  "DELETE FROM account_capacity_origin_refusal_slots WHERE tenant_uuid = ? AND slot"
                      + " = 1",
                  tenant.canonicalTenantId()))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure ->
                  assertThat(failure)
                      .hasMessageContaining("Account capacity origin decisions are immutable"));
      assertThatThrownBy(() -> dsl.execute("TRUNCATE account_capacity_origin_refusal_slots"))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure ->
                  assertThat(failure)
                      .hasMessageContaining("Account capacity origin decisions are immutable"));
      assertThat(refusalSlots(dsl)).containsExactlyInAnyOrderElementsOf(expectedSlots);
    } finally {
      new JdbcTemplate(POSTGRES.dataSource()).execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }

  @Test
  void quotaAndExpiredEvaluationRefusalsShareOneBudget() {
    String schema = "capacity_expiry_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(POSTGRES.dataSource()).execute("CREATE SCHEMA " + schema);
    var data = POSTGRES.dataSource(schema);
    try {
      capacityMigrations(data, schema).load().migrate();
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      var tenant = source();
      var tenantId = tenant.canonicalTenantId();
      transaction.executeWithoutResult(status -> {
        new FreshTenantIdentityAssociationRepository(dsl, "prod").importVerified(tenant);
        new AccountCapacityRefusalBudgetRepository(dsl).provision(tenantId, 2);
      });

      String insert =
          """
          INSERT INTO account_capacity_origin_decisions
          (tenant_uuid, request_id, admission_id, capacity_rearm_fence, admission_attempt_id,
           mutation_digest, canonical_payload, decision, decision_id, refusal_code)
          VALUES (?, ?, ?, 1, ?, ?, ?, 'NO_ACCEPT', ?, ?)
          ON CONFLICT DO NOTHING
          """;
      UUID quotaDecision = UUID.randomUUID();
      assertThat(
              dsl.execute(
                  insert,
                  tenantId,
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  "a".repeat(64),
                  new byte[] {1},
                  quotaDecision,
                  "CAPACITY_QUOTA_EXCEEDED"))
          .isOne();
      String retainedRow =
          "SELECT *, xmin::text AS row_version FROM account_capacity_origin_decisions WHERE decision_id = ?";
      var quotaBefore = dsl.fetchSingle(retainedRow, quotaDecision).intoMap();

      UUID expiredDecision = UUID.randomUUID();
      Object[] expired = {
        tenantId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "b".repeat(64),
        new byte[] {2},
        expiredDecision,
        "CAPACITY_EVALUATION_EXPIRED"
      };
      assertThat(dsl.execute(insert, expired)).isOne();
      Object[] retry = expired.clone();
      retry[6] = UUID.randomUUID();
      assertThat(dsl.execute(insert, retry)).isZero();
      assertThatThrownBy(() ->
              dsl.execute(
                  insert,
                  tenantId,
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  "c".repeat(64),
                  new byte[] {3},
                  UUID.randomUUID(),
                  "CAPACITY_QUOTA_EXCEEDED"))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure).hasMessageContaining("Capacity refusal budget is exhausted");
              });

      assertThat(refusalSlots(dsl))
          .containsExactly(
              new RefusalSlot(tenantId, 1, quotaDecision),
              new RefusalSlot(tenantId, 2, expiredDecision));
      assertThat(dsl.fetchSingle(retainedRow, quotaDecision).intoMap())
          .usingRecursiveComparison()
          .isEqualTo(quotaBefore);
      assertThat(dsl.fetchSingle(retainedRow, expiredDecision).get("refusal_code", String.class))
          .isEqualTo("CAPACITY_EVALUATION_EXPIRED");
      assertThat(reservationRows(dsl, tenantId)).isEmpty();
      assertThat(usageRows(dsl, tenantId)).isEmpty();
    } finally {
      new JdbcTemplate(POSTGRES.dataSource()).execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }

  @Test
  void newReservationRollsBackWhenEvaluationExpiresBeforeDeferredValidation() {
    String schema = "capacity_commit_expiry_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(POSTGRES.dataSource()).execute("CREATE SCHEMA " + schema);
    var data = POSTGRES.dataSource(schema);
    try {
      capacityMigrations(data, schema).load().migrate();
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
      var tenant = source();
      var tenantId = tenant.canonicalTenantId();
      var operations = new AccountTenantCreationBootstrapOperationRepository(dsl);
      transaction.executeWithoutResult(status -> {
        new FreshTenantIdentityAssociationRepository(dsl, "prod").importVerified(tenant);
        var claimed =
            AccountTenantCreatorBootstrapIntegrationFixture.claimBootstrap(
                operations, new AccountRepository(dsl).save(creator()), tenant);
        var current = operations.findForUpdate(claimed.requestId()).orElseThrow();
        operations.complete(
            current.requestId(),
            AccountTenantCreatorBootstrapIntegrationFixture.completion(current));
      });
      // Sample inside the baseline transaction so a pause before it cannot expire the baseline.
      var retained =
          Objects.requireNonNull(
              transaction.execute(status -> {
                Instant expiry = databaseNow(dsl).plusSeconds(15);
                var attempt =
                    acceptedAttempt(expiry.minusSeconds(60), expiry, expiry.minusSeconds(1));
                insertAcceptedCapacityAttempt(dsl, tenantId, attempt, 0, 1);
                return attempt;
              }));
      Instant retainedExpiry = retained.evaluationExpiresAt();
      var oldReservations = reservationRows(dsl, tenantId);
      var oldOrigins = originRows(dsl, tenantId);
      var oldUsage = usageRows(dsl, tenantId);
      var provisional = new java.util.concurrent.atomic.AtomicBoolean();
      assertThatThrownBy(() ->
              transaction.executeWithoutResult(status -> {
                Instant evaluatedAt =
                    dsl.fetchSingle("SELECT clock_timestamp() AS observed")
                        .get("observed", java.time.OffsetDateTime.class)
                        .toInstant();
                Instant expiresAt = evaluatedAt.plusSeconds(10);
                var expiresDuringTransaction =
                    acceptedAttempt(evaluatedAt, expiresAt, expiresAt.minusMillis(1));
                insertAcceptedCapacityAttempt(dsl, tenantId, expiresDuringTransaction, 1, 2);
                assertThat(
                        dsl.fetchSingle(
                                "SELECT clock_timestamp() < ?::timestamptz AS fresh",
                                AccountTenantCapacityRepository.at(expiresAt))
                            .get("fresh", Boolean.class))
                    .isTrue();
                dsl.execute("SET LOCAL statement_timeout = '15s'");
                dsl.execute(
                    "SELECT pg_sleep_until(?::timestamptz)",
                    AccountTenantCapacityRepository.at(expiresAt));
                provisional.set(true);
              }))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(Objects.requireNonNull(failure.getServerErrorMessage()).getConstraint())
                    .isEqualTo("account_tenant_capacity_attempt_freshness");
              })
          .hasMessageContaining(
              "Capacity admission attempt is stale at the reservation write boundary");
      assertThat(provisional).isTrue();
      assertThat(originRows(dsl, tenantId)).isEqualTo(oldOrigins);
      assertThat(reservationRows(dsl, tenantId)).isEqualTo(oldReservations);
      assertThat(usageRows(dsl, tenantId)).isEqualTo(oldUsage);
      assertThat(dsl.fetchCount(DSL.table("account_tenant_capacity_evaluations"))).isOne();

      // An evaluation that has not started on the PostgreSQL clock cannot commit either.
      Instant future = databaseNow(dsl).plusSeconds(30);
      var notStarted = acceptedAttempt(future, future.plusSeconds(60), future.plusSeconds(30));
      assertThatThrownBy(() ->
              transaction.executeWithoutResult(
                  status -> insertAcceptedCapacityAttempt(dsl, tenantId, notStarted, 1, 2)))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(Objects.requireNonNull(failure.getServerErrorMessage()).getConstraint())
                    .isEqualTo("account_tenant_capacity_attempt_freshness");
              });
      assertThat(reservationRows(dsl, tenantId)).isEqualTo(oldReservations);
      assertThat(dsl.fetchCount(DSL.table("account_tenant_capacity_evaluations"))).isOne();

      // A reservation can expire before the evaluation that authorized it. Check its cutoff
      // while the evaluation is demonstrably still fresh on PostgreSQL's clock.
      var evaluationExpiry = new java.util.concurrent.atomic.AtomicReference<Instant>();
      assertThatThrownBy(() ->
              transaction.executeWithoutResult(status -> {
                Instant sampledAt = databaseNow(dsl);
                Instant reservationExpiry = sampledAt.plusSeconds(10);
                var reservationExpiresFirst =
                    acceptedAttempt(
                        sampledAt, reservationExpiry.plusSeconds(30), reservationExpiry);
                evaluationExpiry.set(reservationExpiresFirst.evaluationExpiresAt());
                insertAcceptedCapacityAttempt(dsl, tenantId, reservationExpiresFirst, 1, 2);
                assertThat(
                        dsl.fetchSingle(
                                "SELECT clock_timestamp() < ?::timestamptz AS fresh",
                                AccountTenantCapacityRepository.at(reservationExpiry))
                            .get("fresh", Boolean.class))
                    .as("the reservation is live immediately after staging")
                    .isTrue();
                dsl.execute("SET LOCAL statement_timeout = '15s'");
                dsl.execute(
                    "SELECT pg_sleep_until(?::timestamptz)",
                    AccountTenantCapacityRepository.at(reservationExpiry));
                assertThat(
                        dsl.fetchSingle(
                                "SELECT clock_timestamp() >= ?::timestamptz "
                                    + "AND clock_timestamp() < ?::timestamptz AS only_reservation_expired",
                                AccountTenantCapacityRepository.at(reservationExpiry),
                                AccountTenantCapacityRepository.at(
                                    reservationExpiresFirst.evaluationExpiresAt()))
                            .get("only_reservation_expired", Boolean.class))
                    .isTrue();
              }))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(Objects.requireNonNull(failure.getServerErrorMessage()).getConstraint())
                    .isEqualTo("account_tenant_capacity_attempt_freshness");
              })
          .hasMessageContaining(
              "Capacity admission attempt is stale at the reservation write boundary");
      assertThat(originRows(dsl, tenantId)).isEqualTo(oldOrigins);
      assertThat(reservationRows(dsl, tenantId)).isEqualTo(oldReservations);
      assertThat(usageRows(dsl, tenantId)).isEqualTo(oldUsage);

      assertThat(databaseNow(dsl))
          .as("the evaluation remains live after refusal of the expired reservation")
          .isBefore(evaluationExpiry.get());

      // A reservation may not be stored to outlive its retained evaluation.
      Instant evaluatedNow = databaseNow(dsl);
      var outlivesEvaluation =
          acceptedAttempt(evaluatedNow, evaluatedNow.plusSeconds(60), evaluatedNow.plusSeconds(90));
      assertThatThrownBy(() ->
              transaction.executeWithoutResult(
                  status -> insertAcceptedCapacityAttempt(dsl, tenantId, outlivesEvaluation, 1, 2)))
          .rootCause()
          .isInstanceOfSatisfying(
              org.postgresql.util.PSQLException.class,
              failure -> {
                assertThat(failure.getSQLState()).isEqualTo("23514");
                assertThat(Objects.requireNonNull(failure.getServerErrorMessage()).getConstraint())
                    .isEqualTo("account_tenant_capacity_attempt_freshness");
              });
      assertThat(reservationRows(dsl, tenantId)).isEqualTo(oldReservations);

      var fresh = freshAcceptedAttempt(dsl);
      transaction.executeWithoutResult(
          status -> insertAcceptedCapacityAttempt(dsl, tenantId, fresh, 1, 2));
      assertThat(reservationRows(dsl, tenantId)).hasSize(2);
      assertThat(originRows(dsl, tenantId)).hasSize(2);
      assertTenantCapacityInventoryMatches(dsl, tenantId);

      // Recovery of the retained attempt is exercised after an explicit, bounded database wait.
      transaction.executeWithoutResult(status -> {
        dsl.execute("SET LOCAL statement_timeout = '30s'");
        dsl.execute(
            "SELECT pg_sleep_until(?::timestamptz)",
            AccountTenantCapacityRepository.at(retainedExpiry));
      });
      assertThat(
              dsl.fetchSingle(
                      "SELECT clock_timestamp() > ?::timestamptz AS expired",
                      AccountTenantCapacityRepository.at(retainedExpiry))
                  .get("expired", Boolean.class))
          .isTrue();
      String recoverEvaluation =
          "UPDATE account_tenant_capacity_reservations SET evaluation_identity = ? "
              + "WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?";
      transaction.executeWithoutResult(status ->
          assertThat(
                  dsl.execute(
                      recoverEvaluation,
                      retained.evaluationIdentity(),
                      tenantId,
                      retained.requestId(),
                      retained.admissionId()))
              .isOne());
      var reservationsBeforeMismatch = reservationRows(dsl, tenantId);
      assertThatThrownBy(() ->
              transaction.executeWithoutResult(status ->
                  dsl.execute(
                      recoverEvaluation,
                      fresh.evaluationIdentity(),
                      tenantId,
                      retained.requestId(),
                      retained.admissionId())))
          .rootCause()
          .isInstanceOfSatisfying(
              java.sql.SQLException.class,
              failure -> assertThat(failure.getSQLState()).isEqualTo("23514"))
          .hasMessageContaining("Changed capacity attempt is an idempotency conflict");
      assertThat(reservationRows(dsl, tenantId)).isEqualTo(reservationsBeforeMismatch);
      assertTenantCapacityInventoryMatches(dsl, tenantId);
    } finally {
      new JdbcTemplate(POSTGRES.dataSource()).execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }

  private static UUID insertQuotaRefusal(org.jooq.DSLContext dsl, UUID tenantId) {
    UUID decision = UUID.randomUUID();
    assertThat(
            dsl.execute(
                "INSERT INTO account_capacity_origin_decisions (tenant_uuid, request_id, admission_id,"
                    + " capacity_rearm_fence, admission_attempt_id, mutation_digest, canonical_payload,"
                    + " decision, decision_id, refusal_code)"
                    + " VALUES (?, ?, ?, 1, ?, ?, ?, 'NO_ACCEPT', ?, 'CAPACITY_QUOTA_EXCEEDED')",
                tenantId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "a".repeat(64),
                new byte[] {1},
                decision))
        .isOne();
    return decision;
  }

  private static List<RefusalSlot> refusalSlots(org.jooq.DSLContext dsl) {
    return dsl.fetch(
            "SELECT tenant_uuid, slot, decision_id FROM account_capacity_origin_refusal_slots ORDER"
                + " BY tenant_uuid, slot")
        .map(row ->
            new RefusalSlot(
                row.get("tenant_uuid", UUID.class),
                row.get("slot", Long.class),
                row.get("decision_id", UUID.class)));
  }

  /** The deferred guard checks PostgreSQL time, so fixtures start from a database sample. */
  private static AcceptedCapacityAttempt freshAcceptedAttempt(org.jooq.DSLContext dsl) {
    Instant evaluatedAt = databaseNow(dsl);
    return acceptedAttempt(evaluatedAt, evaluatedAt.plusSeconds(60), evaluatedAt.plusSeconds(30));
  }

  private static Instant databaseNow(org.jooq.DSLContext dsl) {
    return dsl.fetchSingle("SELECT clock_timestamp() AS observed")
        .get("observed", java.time.OffsetDateTime.class)
        .toInstant();
  }

  private static AcceptedCapacityAttempt acceptedAttempt(
      Instant evaluatedAt, Instant evaluationExpiresAt, Instant reservationExpiresAt) {
    UUID requestId = UUID.randomUUID();
    return new AcceptedCapacityAttempt(
        requestId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID().toString().replace("-", "").repeat(2),
        ("fresh accepted capacity payload " + requestId).getBytes(StandardCharsets.UTF_8),
        "sha256:" + UUID.randomUUID().toString().replace("-", "").repeat(2),
        "sha256:" + UUID.randomUUID().toString().replace("-", "").repeat(2),
        evaluatedAt,
        evaluationExpiresAt,
        reservationExpiresAt,
        reservationExpiresAt.plusSeconds(60));
  }

  private static void insertAcceptedCapacityAttempt(
      org.jooq.DSLContext dsl,
      UUID tenantUuid,
      AcceptedCapacityAttempt attempt,
      long expectedHeldUnits,
      long newHeldUnits) {
    String callerWorkload = "controlled-capacity-fixture";
    dsl.execute(
        "INSERT INTO account_tenant_capacity_evaluations (evaluation_identity, snapshot_identity,"
            + " tenant_uuid, caller_workload, owner_service, canonical_evidence, evaluated_at,"
            + " expires_at) VALUES (?, ?, ?, ?, 'game-session-service', ?, ?::timestamptz,"
            + " ?::timestamptz)",
        attempt.evaluationIdentity(),
        attempt.snapshotIdentity(),
        tenantUuid,
        callerWorkload,
        ("fresh accepted evaluation " + attempt.requestId()).getBytes(StandardCharsets.UTF_8),
        AccountTenantCapacityRepository.at(attempt.evaluatedAt()),
        AccountTenantCapacityRepository.at(attempt.evaluationExpiresAt()));
    assertThat(
            dsl.execute(
                "UPDATE account_tenant_capacity_usage SET held_units = ?, usage_revision = ? WHERE"
                    + " tenant_uuid = ? AND owner_service = 'game-session-service' AND held_units ="
                    + " ? AND used_units = 0 AND usage_revision = ?",
                newHeldUnits,
                newHeldUnits + 1,
                tenantUuid,
                expectedHeldUnits,
                expectedHeldUnits + 1))
        .isEqualTo(1);
    assertThat(
            dsl.execute(
                "INSERT INTO account_capacity_origin_decisions (tenant_uuid, request_id,"
                    + " admission_id, capacity_rearm_fence, admission_attempt_id, mutation_digest,"
                    + " canonical_payload, decision, decision_id, refusal_code, evaluation_identity)"
                    + " VALUES (?, ?, ?, 1, ?, ?, ?, 'ACCEPTED', ?, NULL, ?)",
                tenantUuid,
                attempt.requestId(),
                attempt.admissionId(),
                attempt.attemptId(),
                attempt.digest(),
                attempt.payload(),
                attempt.decisionId(),
                attempt.evaluationIdentity()))
        .isEqualTo(1);
    assertThat(
            dsl.execute(
                "INSERT INTO account_tenant_capacity_reservations (tenant_uuid, request_id,"
                    + " admission_id, reservation_id, owner_service, caller_workload,"
                    + " admission_attempt_id, capacity_rearm_fence, reservation_fence,"
                    + " mutation_digest, canonical_payload, evaluation_identity, capacity_delta,"
                    + " expires_at, reconcile_deadline, state, execution_status) VALUES (?, ?, ?,"
                    + " ?, 'game-session-service', ?, ?, 1, 1, ?, ?, ?, 1, ?::timestamptz,"
                    + " ?::timestamptz, 'RESERVED', 'OWNER_EXECUTION_PENDING')",
                tenantUuid,
                attempt.requestId(),
                attempt.admissionId(),
                attempt.reservationId(),
                callerWorkload,
                attempt.attemptId(),
                attempt.digest(),
                attempt.payload(),
                attempt.evaluationIdentity(),
                AccountTenantCapacityRepository.at(attempt.reservationExpiresAt()),
                AccountTenantCapacityRepository.at(attempt.reconcileDeadline())))
        .isEqualTo(1);
  }

  private static List<java.util.Map<String, Object>> originRows(
      org.jooq.DSLContext dsl, UUID tenantUuid) {
    return dsl.fetch(
            "SELECT tenant_uuid, request_id, admission_id, capacity_rearm_fence,"
                + " admission_attempt_id, mutation_digest, encode(canonical_payload, 'hex') AS"
                + " payload, decision, decision_id, refusal_code, evaluation_identity, xmin::text"
                + " AS row_version FROM"
                + " account_capacity_origin_decisions WHERE tenant_uuid = ? ORDER BY decision_id",
            tenantUuid)
        .intoMaps();
  }

  private static List<java.util.Map<String, Object>> reservationRows(
      org.jooq.DSLContext dsl, UUID tenantUuid) {
    return dsl.fetch(
            "SELECT tenant_uuid, request_id, admission_id, reservation_id, owner_service,"
                + " caller_workload, admission_attempt_id, capacity_rearm_fence, reservation_fence,"
                + " mutation_digest, encode(canonical_payload, 'hex') AS payload,"
                + " evaluation_identity, capacity_delta, expires_at, reconcile_deadline, state,"
                + " execution_status, recovery_owner, recovery_claim_fence,"
                + " recovery_claim_expires_at, next_reconcile_at, recovery_policy_version,"
                + " recovery_attempt_count, recovery_escalated_at, encode(owner_readback, 'hex') AS"
                + " owner_readback, owner_readback_digest, xmin::text AS row_version FROM"
                + " account_tenant_capacity_reservations WHERE tenant_uuid = ? ORDER BY request_id,"
                + " admission_id",
            tenantUuid)
        .intoMaps();
  }

  private static List<java.util.Map<String, Object>> usageRows(
      org.jooq.DSLContext dsl, UUID tenantUuid) {
    return dsl.fetch(
            "SELECT tenant_uuid, owner_service, bootstrap_request_id, creation_evidence_digest,"
                + " held_units, used_units, usage_revision, xmin::text AS row_version FROM"
                + " account_tenant_capacity_usage WHERE tenant_uuid = ? ORDER BY owner_service",
            tenantUuid)
        .intoMaps();
  }

  private static void assertTenantCapacityInventoryMatches(
      org.jooq.DSLContext dsl, UUID tenantUuid) {
    var rows =
        dsl.fetch(
                "SELECT u.owner_service, u.held_units, u.used_units, COALESCE(sum(r.capacity_delta)"
                    + " FILTER (WHERE r.state IN ('RESERVED',"
                    + " 'QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION')), 0) AS"
                    + " reservation_held_units, COALESCE(sum(r.capacity_delta) FILTER (WHERE"
                    + " r.state = 'FINALIZED'), 0) AS reservation_used_units FROM"
                    + " account_tenant_capacity_usage u LEFT JOIN"
                    + " account_tenant_capacity_reservations r ON r.tenant_uuid = u.tenant_uuid AND"
                    + " r.owner_service = u.owner_service WHERE u.tenant_uuid = ? GROUP BY"
                    + " u.owner_service, u.held_units, u.used_units ORDER BY u.owner_service",
                tenantUuid)
            .intoMaps();
    assertThat(rows).hasSize(2);
    for (var row : rows) {
      assertThat(((Number) row.get("held_units")).longValue())
          .isEqualTo(((Number) row.get("reservation_held_units")).longValue());
      assertThat(((Number) row.get("used_units")).longValue())
          .isEqualTo(((Number) row.get("reservation_used_units")).longValue());
    }
  }

  private record AcceptedCapacityAttempt(
      UUID requestId,
      UUID admissionId,
      UUID attemptId,
      UUID decisionId,
      UUID reservationId,
      String digest,
      byte[] payload,
      String evaluationIdentity,
      String snapshotIdentity,
      Instant evaluatedAt,
      Instant evaluationExpiresAt,
      Instant reservationExpiresAt,
      Instant reconcileDeadline) {}

  private record RefusalSlot(UUID tenantUuid, long slot, UUID decisionId) {}

  static Flyway configureFlyway(javax.sql.DataSource data, String schema, String target) {
    return Flyway.configure()
        .dataSource(data)
        .schemas(schema)
        .defaultSchema(schema)
        .placeholders(java.util.Map.of("serviceSchema", schema))
        .locations("classpath:db/migration")
        .target(target)
        .load();
  }

  private static PredecessorImage predecessorImage(DSLContext dsl) {
    return new PredecessorImage(
        migrationHistoryImage(dsl),
        migrationChecksum(dsl),
        capacityFreshnessTableImages(dsl),
        otherCapacityTriggerImages(dsl),
        exactUsageFunctionImage(dsl));
  }

  private static List<String> migrationHistoryImage(DSLContext dsl) {
    return List.copyOf(
        dsl.fetch(
                "SELECT (to_jsonb(history) || jsonb_build_object('_original_xmin', history.xmin::text))::text AS history_image "
                    + "FROM flyway_schema_history history WHERE version IS DISTINCT FROM '1042' ORDER BY installed_rank")
            .getValues("history_image", String.class));
  }

  private static Integer migrationChecksum(DSLContext dsl) {
    return Objects.requireNonNull(
        dsl.fetchSingle("SELECT checksum FROM flyway_schema_history WHERE version = '1040'")
            .get(0, Integer.class));
  }

  static List<String> capacityTableImages(DSLContext dsl) {
    List<String> images = new ArrayList<>();
    for (String table :
        List.of(
            "accounts",
            "account_canonical_tenant_identity_claims",
            "account_fresh_tenant_identity_associations",
            "account_tenant_creation_bootstrap_operations",
            "account_tenant_capacity_usage",
            "account_tenant_capacity_evaluations",
            "account_tenant_capacity_reservations",
            "account_tenant_capacity_attempt_history",
            "account_tenant_capacity_recovery_evidence")) {
      appendCapacityTableImage(dsl, table, images);
    }
    return List.copyOf(images);
  }

  static List<String> capacityFreshnessTableImages(DSLContext dsl) {
    List<String> images = new ArrayList<>(capacityTableImages(dsl));
    appendCapacityTableImage(dsl, "account_capacity_origin_decisions", images);
    if (dsl.fetchSingle("SELECT to_regclass('account_tenant_capacity_conservation') IS NOT NULL")
        .get(0, Boolean.class)) {
      appendCapacityTableImage(dsl, "account_tenant_capacity_conservation", images);
    }
    return List.copyOf(images);
  }

  private static void appendCapacityTableImage(DSLContext dsl, String table, List<String> images) {
    images.add(table);
    images.addAll(
        dsl.fetch(
                "SELECT (to_jsonb(row_data) || jsonb_build_object('_original_xmin', row_data.xmin::text))::text AS row_image "
                    + "FROM "
                    + table
                    + " row_data ORDER BY row_image")
            .getValues("row_image", String.class));
  }

  private static List<String> otherCapacityTriggerImages(DSLContext dsl) {
    return List.copyOf(
        dsl.fetch(
                "SELECT relation.relname || ':' || t.tgname || ':' || t.tgenabled::text || ':' "
                    + "|| t.tgdeferrable::text || ':' || t.tginitdeferred::text || ':' "
                    + "|| pg_get_triggerdef(t.oid) AS trigger_image "
                    + "FROM pg_trigger t JOIN pg_class relation ON relation.oid = t.tgrelid "
                    + "JOIN pg_namespace namespace ON namespace.oid = relation.relnamespace "
                    + "WHERE namespace.nspname = current_schema() AND NOT t.tgisinternal "
                    + "AND relation.relname IN ('account_tenant_capacity_usage', "
                    + "'account_tenant_capacity_evaluations', 'account_tenant_capacity_reservations', "
                    + "'account_tenant_capacity_attempt_history', 'account_tenant_capacity_recovery_evidence') "
                    + "AND t.tgname NOT LIKE 'account_tenant_capacity_reservation_complete%' "
                    + "ORDER BY relation.relname, t.tgname")
            .getValues("trigger_image", String.class));
  }

  private static String exactUsageFunctionImage(DSLContext dsl) {
    return Objects.requireNonNull(
        dsl.fetchSingle(
                "SELECT pg_get_functiondef('account_tenant_capacity_exact_usage()'::regprocedure)")
            .get(0, String.class));
  }

  private static void assertReservationConstraintTriggers(DSLContext dsl) {
    assertReservationConstraintTrigger(
        dsl, "account_tenant_capacity_reservation_complete_insert", "after insert", null);
    assertReservationConstraintTrigger(
        dsl,
        "account_tenant_capacity_reservation_complete_update",
        "after update",
        "old.state is distinct from new.state");
    assertThat(
            dsl.fetchSingle(
                    "SELECT count(*) FROM pg_trigger WHERE tgrelid = "
                        + "'account_tenant_capacity_reservations'::regclass "
                        + "AND NOT tgisinternal AND tgname LIKE "
                        + "'account_tenant_capacity_reservation_complete%'")
                .get(0, Integer.class))
        .isEqualTo(2);
  }

  private static void assertReservationConstraintTrigger(
      DSLContext dsl, String name, String event, String condition) {
    Record trigger =
        Objects.requireNonNull(
            dsl.fetchSingle(
                "SELECT tgdeferrable, tginitdeferred, tgqual IS NOT NULL AS has_predicate, "
                    + "pg_get_triggerdef(oid) AS definition "
                    + "FROM pg_trigger WHERE tgrelid = 'account_tenant_capacity_reservations'::regclass "
                    + "AND NOT tgisinternal AND tgname = ?",
                name));
    assertThat(trigger.get("tgdeferrable", Boolean.class)).isTrue();
    assertThat(trigger.get("tginitdeferred", Boolean.class)).isTrue();
    String definition = trigger.get("definition", String.class).toLowerCase(Locale.ROOT);
    assertThat(definition).contains(event);
    assertThat(definition).contains("execute function account_tenant_capacity_exact_usage()");
    if (condition == null) {
      assertThat(trigger.get("has_predicate", Boolean.class)).isFalse();
    } else {
      String normalized =
          definition
              .replace("::text", "")
              .replace("(", "")
              .replace(")", "")
              .replaceAll("\\s+", " ");
      assertThat(normalized).contains(" when " + condition + " execute function ");
    }
  }

  static CapacityFixture populateCapacity(DSLContext dsl, TransactionTemplate transaction) {
    UUID accountUuid =
        Objects.requireNonNull(
            transaction.execute(status ->
                dsl.fetchSingle(
                        "INSERT INTO accounts (username, email, password_hash) VALUES (?, ?, ?) "
                            + "RETURNING account_uuid",
                        "capacity-" + UUID.randomUUID(),
                        "capacity-" + UUID.randomUUID() + "@example.test",
                        "test-password")
                    .get(0, UUID.class)));
    FreshTenantCreationEvidence tenant = source();
    UUID bootstrapRequest = UUID.randomUUID();
    UUID requestId = UUID.randomUUID();
    UUID admissionId = UUID.randomUUID();
    String evaluationIdentity = digest('a');
    String callerWorkload = "spiffe://firemud.test/account/game-session-service";

    transaction.executeWithoutResult(status -> {
      new FreshTenantIdentityAssociationRepository(dsl, "prod").importVerified(tenant);
      UUID attemptId = UUID.randomUUID();
      String mutationDigest = hex('c');
      byte[] canonicalPayload = new byte[] {8};
      dsl.execute(
          "INSERT INTO account_tenant_creation_bootstrap_operations "
              + "(request_id, schema_version, initiating_account_uuid, tenant_uuid, "
              + "creation_request_id, creation_operation_id, account_authorization_operation_id, "
              + "account_authorization_digest, creator_evidence_digest, creator_evidence_payload, "
              + "source_snapshot_payload, source_snapshot_digest, request_payload, request_digest, "
              + "baseline_membership_version, baseline_membership_authority_generation, "
              + "baseline_event_sequence, status) "
              + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 1, 0, 'IN_PROGRESS')",
          bootstrapRequest,
          accountUuid,
          tenant.canonicalTenantId(),
          tenant.creationRequestId(),
          tenant.operationId(),
          bootstrapRequest,
          digest('d'),
          tenant.evidenceDigest(),
          new byte[] {1},
          new byte[] {2},
          digest('e'),
          new byte[] {3},
          digest('f'));
      dsl.execute(
          "UPDATE account_tenant_creation_bootstrap_operations SET "
              + "membership_id = 1, membership_version = 2, membership_authority_generation = 1, "
              + "membership_lifecycle_state = 'ACTIVE', gameplay_admission_allowed = FALSE, "
              + "membership_roles_payload = convert_to('[\"tenantAdmin\"]', 'UTF8'), "
              + "event_stream_key = ?, event_request_id = ?, event_sequence = 1, event_id = ?, "
              + "event_digest = ?, caller_bound_authority_invalidated = FALSE, event_payload = ?, "
              + "audit_event_id = ?, audit_event_type = 'ACCOUNT_TENANT_CREATOR_BOOTSTRAPPED', "
              + "audit_occurred_at = CURRENT_TIMESTAMP, audit_payload_digest = ?, audit_payload = ?, "
              + "result_payload = ?, result_digest = ?, status = 'COMMITTED' WHERE request_id = ?",
          "account:auth-authority:v1:membership/" + accountUuid + "/" + tenant.canonicalTenantId(),
          bootstrapRequest.toString(),
          "capacity-bootstrap-" + bootstrapRequest,
          digest('1'),
          new byte[] {4},
          UUID.randomUUID(),
          digest('2'),
          new byte[] {5},
          new byte[] {6},
          digest('3'),
          bootstrapRequest);

      dsl.execute(
          "INSERT INTO account_tenant_capacity_evaluations "
              + "(evaluation_identity, snapshot_identity, tenant_uuid, caller_workload, "
              + "owner_service, canonical_evidence, evaluated_at, expires_at) "
              + "VALUES (?, ?, ?, ?, 'game-session-service', ?, CURRENT_TIMESTAMP, "
              + "CURRENT_TIMESTAMP + INTERVAL '5 minutes')",
          evaluationIdentity,
          digest('b'),
          tenant.canonicalTenantId(),
          callerWorkload,
          new byte[] {7});
      insertOriginDecisionIfPresent(
          dsl,
          tenant.canonicalTenantId(),
          requestId,
          admissionId,
          1,
          attemptId,
          mutationDigest,
          canonicalPayload,
          evaluationIdentity);
      dsl.execute(
          "INSERT INTO account_tenant_capacity_reservations "
              + "(tenant_uuid, request_id, admission_id, reservation_id, owner_service, "
              + "caller_workload, admission_attempt_id, capacity_rearm_fence, reservation_fence, "
              + "mutation_digest, canonical_payload, evaluation_identity, capacity_delta, expires_at, "
              + "state, execution_status, reconcile_deadline) "
              + "VALUES (?, ?, ?, ?, 'game-session-service', ?, ?, 1, 1, ?, ?, ?, 3, "
              + "CURRENT_TIMESTAMP + INTERVAL '5 minutes', 'RESERVED', "
              + "'OWNER_EXECUTION_PENDING', CURRENT_TIMESTAMP + INTERVAL '10 minutes')",
          tenant.canonicalTenantId(),
          requestId,
          admissionId,
          UUID.randomUUID(),
          callerWorkload,
          attemptId,
          mutationDigest,
          canonicalPayload,
          evaluationIdentity);
      dsl.execute(
          "UPDATE account_tenant_capacity_usage SET held_units = 3, usage_revision = 2 "
              + "WHERE tenant_uuid = ? AND owner_service = 'game-session-service'",
          tenant.canonicalTenantId());
    });
    return new CapacityFixture(
        tenant.canonicalTenantId(), requestId, admissionId, evaluationIdentity, callerWorkload);
  }

  private static void assertCapacityTriggerBehavior(
      DSLContext dsl, TransactionTemplate transaction, CapacityFixture capacity) {
    List<String> before = capacityTableImages(dsl);

    assertThatThrownBy(() ->
            transaction.executeWithoutResult(status ->
                dsl.execute(
                    "UPDATE account_tenant_capacity_reservations SET "
                        + "capacity_delta = capacity_delta + 1 "
                        + "WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?",
                    capacity.tenantUuid(),
                    capacity.requestId(),
                    capacity.admissionId())))
        .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("23514"));

    assertReservationInsertMismatchRefused(dsl, transaction, capacity);
    assertReservationStateChangeMismatchRefused(dsl, transaction, capacity);
    assertUsageWriteMismatchRefused(dsl, transaction, capacity);
    assertThat(capacityTableImages(dsl)).isEqualTo(before);

    transaction.executeWithoutResult(status -> {
      dsl.execute(
          "UPDATE account_tenant_capacity_usage SET held_units = held_units + 1, "
              + "usage_revision = usage_revision + 1 "
              + "WHERE tenant_uuid = ? AND owner_service = 'game-session-service'",
          capacity.tenantUuid());
      dsl.execute(
          "UPDATE account_tenant_capacity_reservations SET recovery_owner = ?, "
              + "recovery_claim_fence = recovery_claim_fence + 1, "
              + "recovery_claim_expires_at = CURRENT_TIMESTAMP + INTERVAL '1 minute' "
              + "WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?",
          UUID.randomUUID(),
          capacity.tenantUuid(),
          capacity.requestId(),
          capacity.admissionId());
      dsl.execute("SET CONSTRAINTS account_tenant_capacity_reservation_complete_update IMMEDIATE");
      dsl.execute(
          "UPDATE account_tenant_capacity_usage SET held_units = held_units - 1, "
              + "usage_revision = usage_revision + 1 "
              + "WHERE tenant_uuid = ? AND owner_service = 'game-session-service'",
          capacity.tenantUuid());
    });
    Record reservation =
        Objects.requireNonNull(
            dsl.fetchSingle(
                "SELECT state, recovery_claim_fence FROM account_tenant_capacity_reservations "
                    + "WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?",
                capacity.tenantUuid(),
                capacity.requestId(),
                capacity.admissionId()));
    assertThat(reservation.get("state", String.class)).isEqualTo("RESERVED");
    assertThat(reservation.get("recovery_claim_fence", Long.class)).isEqualTo(1L);
    Record usage =
        Objects.requireNonNull(
            dsl.fetchSingle(
                "SELECT held_units, used_units FROM account_tenant_capacity_usage "
                    + "WHERE tenant_uuid = ? AND owner_service = 'game-session-service'",
                capacity.tenantUuid()));
    assertThat(usage.get("held_units", Long.class)).isEqualTo(3L);
    assertThat(usage.get("used_units", Long.class)).isZero();
  }

  private static void assertReservationInsertMismatchRefused(
      DSLContext dsl, TransactionTemplate transaction, CapacityFixture capacity) {
    transaction.executeWithoutResult(status -> {
      UUID requestId = UUID.randomUUID();
      UUID admissionId = UUID.randomUUID();
      UUID attemptId = UUID.randomUUID();
      String mutationDigest = hex('4');
      byte[] canonicalPayload = new byte[] {9};
      insertOriginDecisionIfPresent(
          dsl,
          capacity.tenantUuid(),
          requestId,
          admissionId,
          1,
          attemptId,
          mutationDigest,
          canonicalPayload,
          capacity.evaluationIdentity());
      dsl.execute(
          "UPDATE account_tenant_capacity_usage SET held_units = held_units + 1, "
              + "usage_revision = usage_revision + 1 "
              + "WHERE tenant_uuid = ? AND owner_service = 'game-session-service'",
          capacity.tenantUuid());
      dsl.execute(
          "INSERT INTO account_tenant_capacity_reservations "
              + "(tenant_uuid, request_id, admission_id, reservation_id, owner_service, "
              + "caller_workload, admission_attempt_id, capacity_rearm_fence, "
              + "reservation_fence, mutation_digest, canonical_payload, evaluation_identity, "
              + "capacity_delta, expires_at, state, execution_status, reconcile_deadline) "
              + "VALUES (?, ?, ?, ?, 'game-session-service', ?, ?, 1, 1, ?, ?, ?, 0, "
              + "CURRENT_TIMESTAMP + INTERVAL '5 minutes', 'RESERVED', "
              + "'OWNER_EXECUTION_PENDING', CURRENT_TIMESTAMP + INTERVAL '10 minutes')",
          capacity.tenantUuid(),
          requestId,
          admissionId,
          UUID.randomUUID(),
          capacity.callerWorkload(),
          attemptId,
          mutationDigest,
          canonicalPayload,
          capacity.evaluationIdentity());
      status.setRollbackOnly();
      assertThatThrownBy(() ->
              dsl.execute(
                  "SET CONSTRAINTS account_tenant_capacity_reservation_complete_insert IMMEDIATE"))
          .satisfies(AccountTenantCapacityMigrationPostgresIntegrationTest::assertInventoryRefusal);
    });
  }

  private static void insertOriginDecisionIfPresent(
      DSLContext dsl,
      UUID tenantUuid,
      UUID requestId,
      UUID admissionId,
      long rearmFence,
      UUID attemptId,
      String mutationDigest,
      byte[] canonicalPayload,
      String evaluationIdentity) {
    if (dsl.fetchSingle("SELECT to_regclass('account_capacity_origin_decisions') IS NOT NULL")
        .get(0, Boolean.class)) {
      dsl.execute(
          "INSERT INTO account_capacity_origin_decisions "
              + "(tenant_uuid, request_id, admission_id, capacity_rearm_fence, admission_attempt_id, "
              + "mutation_digest, canonical_payload, evaluation_identity, decision, decision_id) "
              + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'ACCEPTED', ?)",
          tenantUuid,
          requestId,
          admissionId,
          rearmFence,
          attemptId,
          mutationDigest,
          canonicalPayload,
          evaluationIdentity,
          UUID.randomUUID());
    }
  }

  private static void assertReservationStateChangeMismatchRefused(
      DSLContext dsl, TransactionTemplate transaction, CapacityFixture capacity) {
    transaction.executeWithoutResult(status -> {
      dsl.execute(
          "UPDATE account_tenant_capacity_usage SET held_units = held_units + 1, "
              + "usage_revision = usage_revision + 1 "
              + "WHERE tenant_uuid = ? AND owner_service = 'game-session-service'",
          capacity.tenantUuid());
      dsl.execute(
          "UPDATE account_tenant_capacity_reservations SET state = 'RELEASED', "
              + "execution_status = 'NOT_EXECUTED_AFTER_AUTHORIZATION', "
              + "recovery_owner = ?, recovery_claim_fence = 1, "
              + "recovery_claim_expires_at = CURRENT_TIMESTAMP + INTERVAL '1 minute', "
              + "reservation_fence = reservation_fence + 1, owner_readback = ?, "
              + "owner_readback_digest = ? "
              + "WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?",
          UUID.randomUUID(),
          new byte[] {10},
          hex('5'),
          capacity.tenantUuid(),
          capacity.requestId(),
          capacity.admissionId());
      status.setRollbackOnly();
      assertThatThrownBy(() ->
              dsl.execute(
                  "SET CONSTRAINTS account_tenant_capacity_reservation_complete_update IMMEDIATE"))
          .satisfies(AccountTenantCapacityMigrationPostgresIntegrationTest::assertInventoryRefusal);
    });
  }

  private static void assertUsageWriteMismatchRefused(
      DSLContext dsl, TransactionTemplate transaction, CapacityFixture capacity) {
    assertThatThrownBy(() ->
            transaction.executeWithoutResult(status -> {
              dsl.execute(
                  "UPDATE account_tenant_capacity_usage SET used_units = used_units + 1, "
                      + "usage_revision = usage_revision + 1 "
                      + "WHERE tenant_uuid = ? AND owner_service = 'game-session-service'",
                  capacity.tenantUuid());
              dsl.execute("SET CONSTRAINTS account_tenant_capacity_usage_complete IMMEDIATE");
            }))
        .satisfies(AccountTenantCapacityMigrationPostgresIntegrationTest::assertInventoryRefusal);
  }

  private static void assertInventoryRefusal(Throwable failure) {
    assertThat(sqlState(failure)).isEqualTo("23514");
    assertThat(failure)
        .hasStackTraceContaining(
            "Capacity usage differs from its complete durable reservation inventory");
  }

  static String sqlState(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sqlException) {
        return sqlException.getSQLState();
      }
    }
    return null;
  }

  private static String digest(char digit) {
    return "sha256:" + String.valueOf(digit).repeat(64);
  }

  static String hex(char digit) {
    return String.valueOf(digit).repeat(64);
  }

  private record PredecessorImage(
      List<String> migrationHistoryImage,
      Integer migrationChecksum,
      List<String> tableImages,
      List<String> otherTriggerImages,
      String exactUsageFunctionImage) {}

  record CapacityFixture(
      UUID tenantUuid,
      UUID requestId,
      UUID admissionId,
      String evaluationIdentity,
      String callerWorkload) {}

  private static Account creator() {
    String suffix = UUID.randomUUID().toString().replace("-", "");
    var account = new Account();
    account.setUsername("capacity-" + suffix);
    account.setEmail(suffix + "@example.test");
    account.setPasswordHash("test-only-password-hash");
    account.setRole("player");
    return account;
  }

  private static FreshTenantCreationEvidence source() {
    UUID request = UUID.randomUUID(), operation = UUID.randomUUID(), tenant = UUID.randomUUID();
    String slug = "capacity-" + UUID.randomUUID().toString().substring(0, 8);
    String digest = GameTenantCreationDigest.requestDigest("prod", request, slug, "Capacity", null);
    long row = Math.abs((long) tenant.hashCode()) + 1;
    return new FreshTenantCreationEvidence(
        1,
        "prod",
        request,
        operation,
        digest,
        tenant,
        row,
        slug,
        "NEW_GAME_ROW",
        GameTenantCreationDigest.evidenceDigest(
            "prod", request, operation, digest, tenant, row, slug, "NEW_GAME_ROW"));
  }
}
