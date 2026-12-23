package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.CommandRef;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Owner;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockExecuteContext;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

/** Inert SQL-binding checks only; PostgreSQL guard/transaction proof needs the owner fixture. */
class CanonicalMovementCommandLifecycleTest {
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID INSTANCE = UUID.randomUUID();
  private static final UUID REGION = UUID.randomUUID();
  private static final UUID BATCH = UUID.randomUUID();
  private static final UUID EFFECT = UUID.randomUUID();
  private static final UUID TRANSITION = UUID.randomUUID();
  private static final String TOKEN = "a".repeat(64);
  private static final String FINAL_SHA = "b".repeat(64);
  private static final String DIGEST = "sha256:" + "c".repeat(64);
  private static final LocalDateTime STAGED = LocalDateTime.of(2026, 12, 23, 1, 2, 3);
  private static final LocalDateTime COMMITTED = STAGED.plusSeconds(1);

  @Test
  void exactStageUpdatesOnlyOnceAndRetainedStageIsReadOnly() {
    var accepted = new Harness("ACCEPTED", "PENDING", null, null, null, null);
    CanonicalMovementCommandLifecycle.markStaged(accepted.tx, owner(7, TOKEN), batch(State.STAGED));
    assertThat(accepted.calls).hasSize(2);
    assertThat(accepted.calls.get(0).sql()).contains("gs_movement_batch_selects_command(b, c)");
    assertThat(accepted.calls.get(1).sql())
        .contains("execution_outcome = 'STAGED'", "original_move_transition_id = ?");
    assertThat(accepted.calls.get(1).bindings()).hasSize(3);
    assertThat(accepted.calls.get(1).bindings()[2].toString()).isEqualTo(FINAL_SHA);
    var replay = new Harness("STAGED", "PENDING", STAGED, null, STAGED, null);
    CanonicalMovementCommandLifecycle.markStaged(replay.tx, owner(7, TOKEN), batch(State.STAGED));
    assertThat(replay.calls).hasSize(1);
  }

  @Test
  void successorMayProjectExactCommittedReceiptButCannotStage() {
    var staged = new Harness("STAGED", "PENDING", STAGED, null, STAGED, COMMITTED);
    var successor = owner(8, "d".repeat(64));
    assertThatThrownBy(() ->
            CanonicalMovementCommandLifecycle.markStaged(staged.tx, successor, batch(State.STAGED)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(staged.calls).isEmpty();
    CanonicalMovementCommandLifecycle.markApplied(staged.tx, successor, batch(State.COMMITTED));
    assertThat(staged.calls).hasSize(2);
    assertThat(staged.calls.get(1).sql())
        .contains("execution_outcome = 'APPLIED'", "gameplay_result = 'SUCCESS'");
    assertThat(staged.calls.get(1).bindings()).hasSize(5);
    var replay = new Harness("APPLIED", "SUCCESS", STAGED, COMMITTED, COMMITTED, COMMITTED);
    CanonicalMovementCommandLifecycle.markApplied(replay.tx, successor, batch(State.COMMITTED));
    assertThat(replay.calls).hasSize(1);
  }

  @Test
  void absentCommandAndInconsistentProgressRefuseBeforeAnyUpdate() {
    var absent = new Harness(null, null, null, null, null, null);
    assertThatThrownBy(() ->
            CanonicalMovementCommandLifecycle.markStaged(
                absent.tx, owner(7, TOKEN), batch(State.STAGED)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(absent.calls).hasSize(1);
    var unstaged = new Harness("ACCEPTED", "PENDING", null, null, null, COMMITTED);
    assertThatThrownBy(() ->
            CanonicalMovementCommandLifecycle.markApplied(
                unstaged.tx, owner(7, TOKEN), batch(State.COMMITTED)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(unstaged.calls).hasSize(1);
    var conflictingTerminal =
        new Harness("APPLIED", "SUCCESS", STAGED, COMMITTED.plusSeconds(1), COMMITTED, COMMITTED);
    assertThatThrownBy(() ->
            CanonicalMovementCommandLifecycle.markApplied(
                conflictingTerminal.tx, owner(7, TOKEN), batch(State.COMMITTED)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(conflictingTerminal.calls).hasSize(1);
  }

  private static Owner owner(long fence, String token) {
    return new Owner(TENANT, INSTANCE, REGION, 2L, fence, token, "game-session-service", "owner");
  }

  private static Batch batch(State state) {
    return new Batch(
        BATCH,
        3L,
        7L,
        TOKEN,
        EFFECT,
        DIGEST,
        new CommandRef(13L, TRANSITION, FINAL_SHA),
        state,
        false);
  }

  @SuppressWarnings("resource")
  private static final class Harness {
    private final List<MockExecuteContext> calls = new ArrayList<>();
    private final DSLContext tx;

    Harness(
        String outcome,
        String result,
        LocalDateTime staged,
        LocalDateTime completed,
        LocalDateTime lastAttempt,
        LocalDateTime committed) {
      var fields = DSL.using(SQLDialect.POSTGRES);
      var executionOutcome = DSL.field("execution_outcome", String.class);
      var gameplayResult = DSL.field("gameplay_result", String.class);
      var stagedAt = DSL.field("staged_at", LocalDateTime.class);
      var completedAt = DSL.field("completed_at", LocalDateTime.class);
      var lastAttemptAt = DSL.field("last_attempt_at", LocalDateTime.class);
      var batchCommittedAt = DSL.field("batch_committed_at", LocalDateTime.class);
      var rows =
          fields.newResult(
              executionOutcome,
              gameplayResult,
              stagedAt,
              completedAt,
              lastAttemptAt,
              batchCommittedAt);
      if (outcome != null) {
        var row =
            fields.newRecord(
                executionOutcome,
                gameplayResult,
                stagedAt,
                completedAt,
                lastAttemptAt,
                batchCommittedAt);
        row.values(outcome, result, staged, completed, lastAttempt, committed);
        rows.add(row);
      }
      tx =
          DSL.using(
              new MockConnection(context -> {
                calls.add(context);
                if (context.sql().contains("SELECT c.execution_outcome")) {
                  return new MockResult[] {new MockResult(rows.size(), rows)};
                }
                return new MockResult[] {new MockResult(1, null)};
              }),
              SQLDialect.POSTGRES);
    }
  }
}
