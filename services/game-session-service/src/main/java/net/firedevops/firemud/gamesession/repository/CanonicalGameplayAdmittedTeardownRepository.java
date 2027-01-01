package net.firedevops.firemud.gamesession.repository;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.gamesession.repository.AdmittedTeardownSweep.Duty;
import org.jooq.Configuration;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jspecify.annotations.Nullable;
import org.postgresql.jdbc.PgStatement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Durable progress of ending one admitted original NEW binding. */
final class CanonicalGameplayAdmittedTeardownRepository {
  private static final String TRANSITION = "game_session_canonical_binding_transition";
  private static final String INVENTORY = "game_session_canonical_gameplay_binding_inventory";
  private static final String RESERVATION = "game_session_canonical_issuer_partition_reservation";
  private static final List<String> OBLIGATIONS =
      List.of(
          "game_session_canonical_binding_account_index_obligation",
          "game_session_canonical_binding_issuer_index_obligation",
          "game_session_canonical_binding_region_bridge_obligation");
  private static final String EFFECTS_UNSETTLED = "55006";

  private static final long STATEMENT_LIMIT_MILLIS = 2_000L;

  private final DSLContext dsl;

  CanonicalGameplayAdmittedTeardownRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  /**
   * Limit just the direct reads and claims. jOOQ normally applies its whole-second setting before
   * executeStart, which can overwrite a shorter driver timeout. Combine them on the actual
   * statement instead, without changing the caller's settings or the pooled connection.
   */
  private static DSLContext boundedStatements(Configuration source) {
    Integer seconds = source.settings().getQueryTimeout();
    long limit =
        seconds == null || seconds == 0
            ? STATEMENT_LIMIT_MILLIS
            : Math.min(STATEMENT_LIMIT_MILLIS, seconds * 1_000L);
    return source
        .deriveSettings(settings -> settings.withQueryTimeout(0))
        .deriveAppending(
            ExecuteListener.onExecuteStart(context -> {
              try {
                var statement =
                    Objects.requireNonNull(context.statement()).unwrap(PgStatement.class);
                long existing = statement.getQueryTimeoutMs();
                if (existing == 0 || existing > limit) statement.setQueryTimeoutMs(limit);
              } catch (SQLException failure) {
                throw new DataAccessException(
                    "Cannot bound the admission teardown statement", failure);
              }
            }))
        .dsl();
  }

  enum State {
    /** Admitted, with at most the logout intent retained. */
    OPEN,
    SETTLING,
    TERMINAL,
    RETIRED
  }

  /** Everything a different process needs to resume, read from retained rows only. */
  record Work(
      UUID transitionId,
      CanonicalGameplayOriginalNewCandidate candidate,
      OriginalNewCapacityExecution execution,
      String finalSessionSha256,
      long runtimeEntityId,
      String accountMember,
      @Nullable UUID logoutId,
      State state) {
    FinalizedCapacityTerminalReceipt receipt() {
      var lease = candidate.leaseEvidence();
      return new FinalizedCapacityTerminalReceipt(
          Objects.requireNonNull(logoutId),
          execution,
          candidate.transition().bindingGeneration(),
          finalSessionSha256,
          UUID.fromString((String) lease.carrier().get("leaseId")),
          lease.leaseFence(),
          lease.sha256());
    }
  }

  /** Returns null when the transition holds no admitted original NEW with its exact FINAL. */
  @Nullable Work read(UUID transitionId) {
    noAmbientTransaction();
    var reader = boundedStatements(dsl.configuration());
    Record row =
        reader.fetchOne(
            """
            SELECT t.original_new_candidate_bytes, t.original_new_candidate_digest,
                   t.original_new_final_session_sha256, e.canonical_execution, e.execution_digest,
                   region.runtime_entity_id, member.member,
                   intent.logout_id, teardown.state
              FROM game_session_canonical_binding_transition t
              JOIN game_session_original_new_capacity_execution e
                ON e.execution_digest = t.original_new_capacity_execution_digest
               AND e.transition_id = t.transition_id AND e.status = 'COMMITTED'
              JOIN game_session_canonical_binding_region_bridge_obligation region
                ON region.transition_id = t.transition_id AND region.status = 'ACKNOWLEDGED'
              JOIN game_session_canonical_account_member_repair_operation member
                ON member.transition_id = t.transition_id AND member.obligation_ordinal = 0
              LEFT JOIN game_session_original_new_admitted_logout_intent intent
                ON intent.transition_id = t.transition_id
               AND intent.execution_digest = e.execution_digest
              LEFT JOIN game_session_original_new_admitted_teardown teardown
                ON teardown.logout_id = intent.logout_id
             WHERE t.transition_id = ? AND t.status = 'COMMITTED'
               AND t.admission_lease_kind = 'NEW_BINDING'
               AND t.original_new_final_session_sha256 IS NOT NULL
            """,
            transitionId);
    if (row == null) return null;
    byte[] candidateBytes = row.get("original_new_candidate_bytes", byte[].class);
    var candidate = CanonicalGameplayOriginalNewCandidate.parseCanonical(candidateBytes);
    var execution =
        CanonicalGameplayRegionOwnerTransferRepository.decode(
            row.get("canonical_execution", byte[].class));
    String candidateDigest = "sha256:" + OriginalNewCapacityExecution.sha256(candidateBytes);
    if (!candidateDigest.equals(row.get("original_new_candidate_digest", String.class))
        || !candidateDigest.equals(execution.candidateDigest())
        || !candidate.bindingDecisionId().equals(transitionId)
        || !execution.transitionId().equals(transitionId)
        || !execution.digest().equals(row.get("execution_digest", String.class))) {
      throw conflict();
    }
    String state = row.get("state", String.class);
    return new Work(
        transitionId,
        candidate,
        execution,
        row.get("original_new_final_session_sha256", String.class),
        Objects.requireNonNull(row.get("runtime_entity_id", Long.class)),
        Objects.requireNonNull(row.get("member", String.class)),
        row.get("logout_id", UUID.class),
        state == null ? State.OPEN : State.valueOf(state));
  }

  /**
   * The execution of an original whose dispatched FINAL has no retained outcome yet, or null. Its
   * rows prove neither that FINAL ran nor that it did not.
   */
  @Nullable UnresolvedFinal readUnresolvedFinal(UUID transitionId) {
    noAmbientTransaction();
    var reader = boundedStatements(dsl.configuration());
    Record row =
        reader.fetchOne(
            """
            SELECT t.original_new_candidate_bytes, e.canonical_execution, e.execution_digest,
                   e.status, e.ambiguous
              FROM game_session_canonical_binding_transition t
              CROSS JOIN LATERAL (
                  -- A rearm keeps the closed executions before it, so the latest one decides.
                  -- Any other earlier outcome, or a shared fence, proves nothing.
                  SELECT latest.canonical_execution, latest.execution_digest, latest.status,
                         EXISTS (
                             SELECT 1 FROM game_session_original_new_capacity_execution other
                              WHERE other.transition_id = latest.transition_id
                                AND other.execution_digest <> latest.execution_digest
                                AND (other.status <> 'CLOSED'
                                     OR other.capacity_rearm_fence = latest.capacity_rearm_fence)
                         ) AS ambiguous
                    FROM game_session_original_new_capacity_execution latest
                   WHERE latest.transition_id = t.transition_id
                   ORDER BY latest.capacity_rearm_fence DESC LIMIT 1) e
             WHERE t.transition_id = ? AND t.admission_lease_kind = 'NEW_BINDING'
               AND (e.status = 'CLOSED' OR (e.status <> 'COMMITTED' AND t.status = 'PROVISIONAL')
                    OR (e.status = 'COMMITTED' AND t.status <> 'COMMITTED'))
            """,
            transitionId);
    if (row == null) return null;
    if (row.get("ambiguous", Boolean.class)) throw conflict();
    var candidate =
        CanonicalGameplayOriginalNewCandidate.parseCanonical(
            row.get("original_new_candidate_bytes", byte[].class));
    var execution =
        CanonicalGameplayRegionOwnerTransferRepository.decode(
            row.get("canonical_execution", byte[].class));
    if (!candidate.bindingDecisionId().equals(transitionId)
        || !execution.transitionId().equals(transitionId)
        || !execution.digest().equals(row.get("execution_digest", String.class))) {
      throw conflict();
    }
    return new UnresolvedFinal(
        candidate, execution, "CLOSED".equals(row.get("status", String.class)));
  }

  record UnresolvedFinal(
      CanonicalGameplayOriginalNewCandidate candidate,
      OriginalNewCapacityExecution execution,
      boolean closed) {}

  // Always select from the owner. Retries change scheduling only. In particular, expiry still
  // uses the serving clock, while the database alone decides when another server may retry.
  private static final String FINALS =
      """
      JOIN game_session_original_new_capacity_execution source
        ON source.transition_id = t.transition_id
      WHERE t.status = 'PROVISIONAL' AND t.admission_lease_kind = 'NEW_BINDING'
        AND source.status NOT IN ('COMMITTED', 'CLOSED')
      """;
  private static final String RELEASES =
      """
      JOIN game_session_canonical_gameplay_binding_inventory source
        ON source.binding_ref = t.candidate_binding_ref AND source.transition_id = t.transition_id
      WHERE source.lifecycle IN ('ACTIVE', 'TERMINAL_UNRESOLVED')
        AND t.status = 'COMMITTED' AND t.admission_lease_kind = 'NEW_BINDING'
        AND t.original_new_capacity_execution_digest IS NOT NULL
        AND ((source.lifecycle = 'ACTIVE' AND t.original_new_continuity_expires_at_ms <= ?
              AND t.transition_id <> ALL (?::uuid[]))
             OR EXISTS (SELECT 1 FROM game_session_original_new_admitted_logout_intent intent
                        WHERE intent.transition_id = t.transition_id))
      """;
  private static final String RECEIPTS =
      """
      JOIN game_session_original_new_admitted_teardown source
        ON source.transition_id = t.transition_id
      WHERE source.state = 'TERMINAL'
      """;

  /**
   * The end of an admission's continuity releases it only when its player is not connected. A
   * retained logout intent releases it either way.
   */
  @Nullable UUID claim(Duty duty, long nowMillis, Set<UUID> connected) {
    return switch (duty) {
      case FINAL -> claimOne(duty, FINALS);
      case RELEASE -> claimOne(duty, RELEASES, nowMillis, connected.toArray(UUID[]::new));
      case RECEIPT -> claimOne(duty, RECEIPTS);
    };
  }

  boolean claimReceipt(UUID transitionId) {
    return claimOne(Duty.RECEIPT, RECEIPTS + " AND t.transition_id = ?", transitionId) != null;
  }

  /**
   * Claim only the row we are about to attempt. The conflict predicate also covers a snapshot taken
   * before another server committed its claim but locked after it released the owner row.
   */
  private @Nullable UUID claimOne(Duty duty, String source, Object... criteria) {
    noAmbientTransaction();
    String sql =
        """
        WITH due AS (
            SELECT t.transition_id
              FROM game_session_canonical_binding_transition t
              LEFT JOIN game_session_admitted_teardown_retry retry
                ON retry.transition_id = t.transition_id AND retry.duty = ?
        """
            + source
            + """
                  AND (retry.next_try_at IS NULL OR retry.next_try_at <= statement_timestamp())
                ORDER BY coalesce(retry.next_try_at, t.created_at), t.transition_id
                LIMIT 1 FOR NO KEY UPDATE OF t, source SKIP LOCKED
            )
            INSERT INTO game_session_admitted_teardown_retry AS r
                (transition_id, duty, attempts, next_try_at)
            SELECT transition_id, ?, 1, clock_timestamp() + ? * interval '1 second' FROM due
            ON CONFLICT (transition_id, duty) DO UPDATE
               SET attempts = least(5, r.attempts + 1),
                   next_try_at = clock_timestamp()
                       + least(300, ? << r.attempts) * interval '1 second'
             WHERE r.next_try_at <= statement_timestamp()
            RETURNING transition_id
            """;
    var args = new java.util.ArrayList<Object>();
    args.add(duty.name());
    args.addAll(Arrays.asList(criteria));
    args.add(duty.name());
    int seconds = duty == Duty.RECEIPT ? 60 : 30;
    args.add(seconds);
    args.add(seconds);
    return dsl.connectionResult(connection -> {
      if (!connection.getAutoCommit()) throw conflict();
      return boundedStatements(dsl.configuration().derive(connection).derive(SQLDialect.POSTGRES))
          .fetchOptional(sql, args.toArray())
          .map(row -> row.get("transition_id", UUID.class))
          .orElse(null);
    });
  }

  /** Waits for any batch selection already in flight, then reports whether effects remain. */
  boolean effectsUnsettled(UUID transitionId) {
    noAmbientTransaction();
    return dsl.transactionResult(configuration -> {
      var tx = DSL.using(configuration);
      boundLockWait(tx);
      tx.execute(
          "SELECT 1 FROM " + INVENTORY + " WHERE transition_id = ? FOR UPDATE", transitionId);
      return Boolean.TRUE.equals(
          tx.fetchValue("SELECT gs_admitted_effects_unsettled(?)", transitionId));
    });
  }

  /**
   * Starts settlement after the serving fence was read back. Accepted commands that were never
   * selected are abandoned here, so none can run under the ended binding. Returns false while a
   * selected effect still has to settle.
   */
  boolean settle(Work work) {
    noAmbientTransaction();
    try {
      dsl.transaction(configuration -> {
        var tx = DSL.using(configuration);
        boundLockWait(tx);
        BigInteger clock = CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(tx);
        if (tx.execute(
                "INSERT INTO game_session_original_new_admitted_teardown"
                    + " (logout_id, transition_id, state) VALUES (?, ?, 'SETTLING')"
                    + " ON CONFLICT DO NOTHING",
                work.logoutId(),
                work.transitionId())
            == 0) return;
        tx.execute(
            """
            UPDATE gameplay_command SET execution_outcome = 'ABANDONED',
                gameplay_result = 'NOT_APPLIED', failure_code = 'SESSION_ENDED',
                completed_at = statement_timestamp() AT TIME ZONE 'UTC'
             WHERE original_move_transition_id = ? AND execution_outcome = 'ACCEPTED'
               AND staged_at IS NULL AND completed_at IS NULL
            """,
            work.transitionId());
        BigDecimal next = new BigDecimal(clock.add(BigInteger.ONE));
        advance(tx, TRANSITION, "", next, work, "status = 'COMMITTED'");
        advance(
            tx,
            INVENTORY,
            "lifecycle = 'TERMINAL_UNRESOLVED', ",
            next,
            work,
            "lifecycle = 'ACTIVE'");
        advance(
            tx, RESERVATION, "lifecycle = 'RELEASE_PENDING', ", next, work, "lifecycle = 'BOUND'");
        for (String obligation : OBLIGATIONS) {
          advance(tx, obligation, "", next, work, "status = 'ACKNOWLEDGED'");
        }
        bumpClock(tx, clock, next);
      });
      return true;
    } catch (DataAccessException refused) {
      if (EFFECTS_UNSETTLED.equals(refused.sqlState())) return false;
      throw refused;
    }
  }

  /** Retains the receipt and frees the character in one transaction. */
  void complete(Work work) {
    noAmbientTransaction();
    var receipt = work.receipt();
    dsl.transaction(configuration -> {
      var tx = DSL.using(configuration);
      boundLockWait(tx);
      BigInteger clock = CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(tx);
      if (tx.execute(
              "UPDATE game_session_original_new_admitted_teardown SET state = 'TERMINAL',"
                  + " receipt_digest = ?, canonical_receipt = ?"
                  + " WHERE logout_id = ? AND state = 'SETTLING'",
              receipt.digest(),
              receipt.canonicalBytes(),
              work.logoutId())
          == 0) return;
      BigDecimal next = new BigDecimal(clock.add(BigInteger.ONE));
      // Completed obligations keep their own evidence and revisions.
      advance(tx, TRANSITION, "", next, work, "status = 'COMMITTED'");
      advance(
          tx,
          INVENTORY,
          "lifecycle = 'TERMINAL', ",
          next,
          work,
          "lifecycle = 'TERMINAL_UNRESOLVED'");
      advance(tx, RESERVATION, "", next, work, "lifecycle = 'RELEASED'");
      bumpClock(tx, clock, next);
    });
  }

  /** The retained bytes, not a rebuilt value, decide what may be delivered. */
  FinalizedCapacityTerminalReceipt retainedReceipt(Work work) {
    noAmbientTransaction();
    var receipt = work.receipt();
    var reader = boundedStatements(dsl.configuration());
    byte[] retained =
        (byte[])
            reader.fetchValue(
                "SELECT canonical_receipt FROM game_session_original_new_admitted_teardown"
                    + " WHERE logout_id = ?",
                work.logoutId());
    if (!Arrays.equals(receipt.canonicalBytes(), retained)) throw conflict();
    return receipt;
  }

  /** Only after Account's exact acknowledgement of the retained receipt. */
  void retire(Work work) {
    noAmbientTransaction();
    dsl.transaction(configuration -> {
      var tx = DSL.using(configuration);
      boundLockWait(tx);
      tx.execute(
          "UPDATE game_session_original_new_admitted_teardown SET state = 'RETIRED'"
              + " WHERE logout_id = ? AND state = 'TERMINAL'",
          work.logoutId());
    });
  }

  /**
   * A held row must fail this admission rather than block the sweep. Limit only the caller's
   * teardown transaction, preserving any already stricter lock timeout.
   */
  static void boundLockWait(DSLContext tx) {
    tx.fetch(
        "SELECT set_config('lock_timeout',"
            + " LEAST(5000, NULLIF(setting::bigint, 0))::text, true)"
            + " FROM pg_settings WHERE name = 'lock_timeout'");
  }

  private static void advance(
      DSLContext tx, String table, String change, BigDecimal next, Work work, String expected) {
    if (tx.execute(
            "UPDATE "
                + table
                + " SET "
                + change
                + "inventory_revision = ? WHERE transition_id = ? AND "
                + expected,
            next,
            work.transitionId())
        != 1) throw conflict();
  }

  private static void bumpClock(DSLContext tx, BigInteger current, BigDecimal next) {
    if (tx.execute(
            "UPDATE game_session_canonical_binding_inventory_clock SET inventory_revision = ?"
                + " WHERE singleton_id = 1 AND inventory_revision = ?",
            next,
            new BigDecimal(current))
        != 1) throw conflict();
  }

  static void noAmbientTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw conflict();
  }

  private static CanonicalGameplayBindingInventoryConflictException conflict() {
    return new CanonicalGameplayBindingInventoryConflictException(
        "Admitted teardown does not match its retained original admission");
  }
}
