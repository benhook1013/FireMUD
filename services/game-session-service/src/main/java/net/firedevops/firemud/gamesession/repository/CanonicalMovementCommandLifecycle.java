package net.firedevops.firemud.gamesession.repository;

import java.time.LocalDateTime;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Owner;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import org.jooq.DSLContext;
import org.jooq.Record;

/** Projects the batch owner's durable acknowledgement onto its exact original command row. */
final class CanonicalMovementCommandLifecycle {
  private CanonicalMovementCommandLifecycle() {}

  /** Called inside the batch stage transaction, after the real projection acknowledgement. */
  static void markStaged(DSLContext tx, Owner owner, Batch batch) {
    if (batch.cleared() || batch.state() != State.STAGED || !batch.matches(owner)) {
      throw inconsistent();
    }
    Record command = requireCommand(tx, owner, batch);
    String outcome = command.get("execution_outcome", String.class);
    String result = command.get("gameplay_result", String.class);
    LocalDateTime staged = command.get("staged_at", LocalDateTime.class);
    LocalDateTime completed = command.get("completed_at", LocalDateTime.class);
    LocalDateTime lastAttempt = command.get("last_attempt_at", LocalDateTime.class);
    if ("STAGED".equals(outcome)
        && "PENDING".equals(result)
        && staged != null
        && completed == null
        && staged.equals(lastAttempt)) {
      return;
    }
    if (!"ACCEPTED".equals(outcome)
        || !"PENDING".equals(result)
        || staged != null
        || completed != null) {
      throw inconsistent();
    }
    if (tx.execute(
            """
            UPDATE gameplay_command SET execution_outcome = 'STAGED',
                staged_at = statement_timestamp() AT TIME ZONE 'UTC',
                last_attempt_at = statement_timestamp() AT TIME ZONE 'UTC'
            WHERE id = ? AND original_move_transition_id = ?
                AND original_move_final_session_sha256 = ?
                AND execution_outcome = 'ACCEPTED' AND gameplay_result = 'PENDING'
                AND staged_at IS NULL AND completed_at IS NULL
            """,
            batch.command().rowId(),
            batch.command().transitionId(),
            batch.command().finalSessionSha256())
        != 1) {
      throw inconsistent();
    }
  }

  /** Called only after the batch owner settles the authenticated exact World receipt in this tx. */
  static void markApplied(DSLContext tx, Owner owner, Batch batch) {
    if (batch.cleared()
        || batch.state() != State.COMMITTED
        || owner.executorFence() < batch.originalFence()
        || owner.executorFence() == batch.originalFence() && !batch.matches(owner)) {
      throw inconsistent();
    }
    Record command = requireCommand(tx, owner, batch);
    String outcome = command.get("execution_outcome", String.class);
    String result = command.get("gameplay_result", String.class);
    LocalDateTime staged = command.get("staged_at", LocalDateTime.class);
    LocalDateTime completed = command.get("completed_at", LocalDateTime.class);
    LocalDateTime lastAttempt = command.get("last_attempt_at", LocalDateTime.class);
    LocalDateTime committed = command.get("batch_committed_at", LocalDateTime.class);
    if (staged == null || committed == null) {
      throw inconsistent();
    }
    if ("APPLIED".equals(outcome)
        && "SUCCESS".equals(result)
        && committed.equals(completed)
        && committed.equals(lastAttempt)) {
      return;
    }
    if (!"STAGED".equals(outcome)
        || !"PENDING".equals(result)
        || completed != null
        || !staged.equals(lastAttempt)) {
      throw inconsistent();
    }
    if (tx.execute(
            """
            UPDATE gameplay_command SET execution_outcome = 'APPLIED', gameplay_result = 'SUCCESS',
                completed_at = ?, last_attempt_at = ?
            WHERE id = ? AND original_move_transition_id = ?
                AND original_move_final_session_sha256 = ?
                AND execution_outcome = 'STAGED' AND gameplay_result = 'PENDING'
                AND staged_at IS NOT NULL AND completed_at IS NULL
            """,
            committed,
            committed,
            batch.command().rowId(),
            batch.command().transitionId(),
            batch.command().finalSessionSha256())
        != 1) {
      throw inconsistent();
    }
  }

  /** Called only after the batch owner abandoned the root that World excluded, in this tx. */
  static void markInterrupted(DSLContext tx, Owner owner, Batch batch) {
    if (batch.cleared()
        || batch.state() != State.COMMITTED
        || owner.executorFence() < batch.originalFence()
        || owner.executorFence() == batch.originalFence() && !batch.matches(owner)) {
      throw inconsistent();
    }
    LocalDateTime committed =
        requireCommand(tx, owner, batch).get("batch_committed_at", LocalDateTime.class);
    if (committed == null
        || tx.execute(
                """
                UPDATE gameplay_command SET execution_outcome = 'FAILED',
                    gameplay_result = 'NOT_APPLIED', failure_code = 'CANONICAL_MOVE_INTERRUPTED',
                    failure_message = 'The move was interrupted and did not happen',
                    completed_at = ?, last_attempt_at = ?
                WHERE id = ? AND original_move_transition_id = ?
                    AND original_move_final_session_sha256 = ?
                    AND execution_outcome IN ('ACCEPTED', 'STAGED') AND gameplay_result = 'PENDING'
                    AND completed_at IS NULL
                """,
                committed,
                committed,
                batch.command().rowId(),
                batch.command().transitionId(),
                batch.command().finalSessionSha256())
            != 1) {
      throw inconsistent();
    }
  }

  private static Record requireCommand(DSLContext tx, Owner owner, Batch batch) {
    // Scope comes from the retained canonical batch and root. The numeric command
    // row is the exact original locator checked at selection, never a UUID cast
    // or a newly active binding that could silently change on successor settlement.
    Record command =
        tx.fetchOne(
            """
            SELECT c.execution_outcome, c.gameplay_result, c.staged_at, c.completed_at, c.last_attempt_at,
                   b.committed_at AT TIME ZONE 'UTC' AS batch_committed_at
            FROM game_session_canonical_movement_batch b
            JOIN gameplay_command c ON c.id = b.command_row_id
            WHERE b.batch_id = ? AND b.tenant_id = ? AND b.game_instance_id = ? AND b.region_id = ?
                AND b.region_epoch = ? AND b.tick_id = ? AND b.original_fence = ?
                AND b.original_token_correlation = ? AND b.effect_id = ? AND b.request_digest = ?
                AND b.command_row_id = ? AND b.admission_transition_id = ?
                AND b.final_session_sha256 = ? AND b.state = ? AND b.cleared_at IS NULL
                AND c.failure_code IS NULL AND c.failure_message IS NULL
                AND gs_movement_batch_selects_command(b, c)
            FOR UPDATE OF c
            """,
            batch.batchId(),
            owner.tenantId(),
            owner.gameInstanceId(),
            owner.regionId(),
            owner.regionEpoch(),
            batch.tickId(),
            batch.originalFence(),
            batch.originalTokenCorrelation(),
            batch.effectId(),
            batch.requestDigest(),
            batch.command().rowId(),
            batch.command().transitionId(),
            batch.command().finalSessionSha256(),
            batch.state().name());
    if (command == null) {
      throw inconsistent();
    }
    return command;
  }

  private static IllegalStateException inconsistent() {
    return new IllegalStateException("Canonical movement batch command lifecycle differs");
  }
}
