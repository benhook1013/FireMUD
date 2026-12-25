package net.firedevops.firemud.gamesession.repository;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Durable selected-work custody for one canonical-region MOVE, independent of Redis projection. */
final class CanonicalMovementBatchRepository {
  private final DSLContext sourceDsl;
  private final DSLContext dsl;
  private final CanonicalMovementRootRepository roots;
  private final CanonicalGameplayOriginalNewCapacityExecutionBudget budget;

  CanonicalMovementBatchRepository(DSLContext dsl) {
    this(dsl, null);
  }

  private CanonicalMovementBatchRepository(
      DSLContext dsl, CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    this.sourceDsl = Objects.requireNonNull(dsl);
    this.budget = budget;
    this.dsl = budget == null ? dsl : budget.sql(dsl);
    this.roots = new CanonicalMovementRootRepository(this.dsl);
  }

  CanonicalMovementBatchRepository forBudget(
      CanonicalGameplayOriginalNewCapacityExecutionBudget operationBudget) {
    return new CanonicalMovementBatchRepository(sourceDsl, Objects.requireNonNull(operationBudget));
  }

  record Owner(
      UUID tenantId,
      UUID gameInstanceId,
      UUID regionId,
      long regionEpoch,
      long executorFence,
      String leaseTokenCorrelation,
      String ownerService,
      String ownerInstanceId) {
    Owner {
      for (UUID id : java.util.List.of(tenantId, gameInstanceId, regionId)) {
        if (id.equals(new UUID(0L, 0L))) throw unavailable();
      }
      if (regionEpoch <= 0
          || executorFence <= 0
          || !leaseTokenCorrelation.matches("[0-9a-f]{64}")
          || !"game-session-service".equals(ownerService)
          || ownerInstanceId.isBlank()) throw unavailable();
    }

    boolean matches(CanonicalMovementPlan plan) {
      return tenantId.equals(plan.tenantId())
          && gameInstanceId.equals(plan.gameInstanceId())
          && regionId.equals(plan.regionId())
          && regionEpoch == plan.regionEpoch();
    }
  }

  record CommandRef(long rowId, UUID transitionId, String finalSessionSha256) {
    CommandRef {
      if (rowId <= 0
          || transitionId.equals(new UUID(0L, 0L))
          || !finalSessionSha256.matches("[0-9a-f]{64}")) throw unavailable();
    }
  }

  enum State {
    PREPARED,
    STAGED,
    COMMITTED
  }

  record Batch(
      UUID batchId,
      long tickId,
      long originalFence,
      String originalTokenCorrelation,
      UUID effectId,
      String requestDigest,
      CommandRef command,
      State state,
      boolean cleared) {
    boolean matches(Owner owner) {
      return originalFence == owner.executorFence()
          && originalTokenCorrelation.equals(owner.leaseTokenCorrelation());
    }
  }

  record Snapshot(
      Owner owner,
      long lastCommittedTickId,
      UUID lastCommittedBatchId,
      Batch active,
      Batch lastCommitted) {}

  record StageResult(Batch batch, boolean advanced) {}

  /** Caller brackets a real same-slot Redis snapshot with these exact durable owner reads. */
  Snapshot read(Owner owner) {
    return transact(tx -> snapshot(tx, owner));
  }

  /** Exact root lookup inside the same bounded current region transaction. */
  Optional<CanonicalMovementRootRepository.RetainedMove> readRoot(
      Owner owner, CanonicalMovementRootRepository.CommandActor command) {
    if (!owner.tenantId().equals(command.tenantId())
        || !owner.gameInstanceId().equals(command.gameInstanceId())) throw unavailable();
    return transact(tx -> {
      snapshot(tx, owner);
      var retained = roots.readUnderLockedRegion(tx, command);
      if (retained.isPresent()
          && (!owner.matches(retained.get().plan())
              || owner.executorFence() < retained.get().plan().executorFence()))
        throw unavailable();
      return retained;
    });
  }

  /**
   * Exact retained command/root of a batch whose outcome this process may not know. This is not an
   * admission read: selection already froze the original binding, and it need not remain ACTIVE to
   * settle.
   */
  CanonicalMovementRootRepository.RetainedMove readRecoveryRoot(Owner owner, Batch expected) {
    return transact(tx -> {
      Batch current = requireActive(snapshot(tx, owner), expected);
      if (!current.equals(expected) || current.cleared()) {
        throw unavailable();
      }
      Record actor =
          tx.fetchOne(
              """
              SELECT r.command_id, r.namespace_id, r.playable_state_scope, r.character_id
              FROM game_session_canonical_movement_batch b
              JOIN game_session_movement_root r ON r.effect_id = b.effect_id
              JOIN gameplay_command c ON c.id = b.command_row_id
              WHERE b.batch_id = ? AND b.tenant_id = ? AND b.game_instance_id = ?
                AND b.region_id = ? AND b.region_epoch = ? AND b.cleared_at IS NULL
                AND c.source_type = 'PLAYER' AND c.command_name IN ('MOVE','GO')
                AND gs_movement_command_matches_batch_state(b, c)
              FOR UPDATE OF c
              """,
              current.batchId(),
              owner.tenantId(),
              owner.gameInstanceId(),
              owner.regionId(),
              owner.regionEpoch());
      if (actor == null) throw unavailable();
      var command =
          new CanonicalMovementRootRepository.CommandActor(
              owner.tenantId(),
              owner.gameInstanceId(),
              actor.get("command_id", String.class),
              actor.get("namespace_id", UUID.class),
              actor.get("playable_state_scope", String.class),
              actor.get("character_id", UUID.class));
      var move =
          roots
              .readUnderLockedRegion(tx, command)
              .orElseThrow(CanonicalMovementBatchRepository::unavailable);
      var plan = move.plan();
      if (!owner.matches(plan)
          || plan.executorFence() != current.originalFence()
          || !current.effectId().equals(move.root().effectId())
          || !current.requestDigest().equals(move.root().requestDigest())
          || (current.state() == State.COMMITTED) != move.root().settled()) throw unavailable();
      requireRoot(tx, plan, current, current.state() == State.COMMITTED);
      return move;
    });
  }

  /** Read a cleared or active retained batch without authorizing new work or a World resend. */
  Batch readRetained(Owner owner, CanonicalMovementPlan plan, CommandRef command) {
    if (!owner.matches(plan)) throw unavailable();
    return transact(tx -> {
      snapshot(tx, owner);
      Record row =
          tx.fetchOne(
              """
              SELECT b.* FROM game_session_canonical_movement_batch b
              JOIN game_session_movement_root r ON r.effect_id = b.effect_id
              WHERE b.tenant_id = ? AND b.game_instance_id = ? AND b.region_id = ?
                AND b.region_epoch = ? AND b.command_row_id = ? AND b.admission_transition_id = ?
                AND b.final_session_sha256 = ? AND r.command_id = ?
              """,
              owner.tenantId(),
              owner.gameInstanceId(),
              owner.regionId(),
              owner.regionEpoch(),
              command.rowId(),
              command.transitionId(),
              command.finalSessionSha256(),
              plan.commandId());
      Batch retained = batch(row);
      requireRoot(tx, plan, retained, retained.state() == State.COMMITTED);
      if (owner.executorFence() < retained.originalFence()) throw unavailable();
      return retained;
    });
  }

  /** Reserve the existing effect identity and selected batch in ONE durable region transaction. */
  Batch prepare(
      Owner owner,
      Snapshot planningSnapshot,
      CanonicalMovementPlan plan,
      CommandRef command,
      String exactCommandText) {
    if (planningSnapshot == null
        || !planningSnapshot.owner().equals(owner)
        || planningSnapshot.active() != null
        || !owner.matches(plan)
        || owner.executorFence() != plan.executorFence()
        || exactCommandText == null
        || exactCommandText.isBlank()
        || exactCommandText.length() > 1000) throw unavailable();
    return transact(tx -> {
      Snapshot before = snapshot(tx, owner);
      if (before.active() != null) {
        Batch active = before.active();
        if (!active.matches(owner)
            || !active.command().equals(command)
            || !active.requestDigest().equals(plan.digest())
            || active.state() == State.COMMITTED) throw unavailable();
        requireRoot(tx, plan, active, false);
        if (tx.fetchOne(
                """
                SELECT 1 FROM gameplay_command
                WHERE id = ? AND command_id = ? AND original_move_transition_id = ?
                  AND original_move_final_session_sha256 = ? AND command_text = ?
                  AND execution_outcome = ? AND completed_at IS NULL
                FOR SHARE
                """,
                command.rowId(),
                plan.commandId(),
                command.transitionId(),
                command.finalSessionSha256(),
                exactCommandText,
                active.state() == State.PREPARED ? "ACCEPTED" : "STAGED")
            == null) throw unavailable();
        return active;
      }
      // The region row is locked by snapshot(). A different batch could
      // have committed and cleared while this command planned its World route.
      // Refuse before reserving any new root, even if the active slot is empty.
      if (!planningSnapshot.equals(before) || before.lastCommittedTickId() == Long.MAX_VALUE) {
        throw unavailable();
      }
      requireAcceptedOriginal(tx, plan, command, exactCommandText);
      var root =
          roots
              .reserveUnderLockedRegion(tx, plan)
              .orElseThrow(CanonicalMovementBatchRepository::unavailable);
      if (root.applied()) throw unavailable();
      Record row =
          tx.fetchOne(
              """
              INSERT INTO game_session_canonical_movement_batch
                  (tenant_id, game_instance_id, region_id, region_epoch, tick_id, original_fence,
                   original_token_correlation, command_row_id, admission_transition_id,
                   final_session_sha256, effect_id, request_digest)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
              RETURNING *
              """,
              owner.tenantId(),
              owner.gameInstanceId(),
              owner.regionId(),
              owner.regionEpoch(),
              before.lastCommittedTickId() + 1,
              owner.executorFence(),
              owner.leaseTokenCorrelation(),
              command.rowId(),
              command.transitionId(),
              command.finalSessionSha256(),
              root.effectId(),
              root.requestDigest());
      return batch(row);
    });
  }

  /** Acknowledge only after the actual Redis stage readback matched this exact batch. */
  StageResult markStaged(Owner owner, Batch expected) {
    return transact(tx -> {
      Batch current = requireActive(snapshot(tx, owner), expected);
      if (!current.matches(owner) || current.state() == State.COMMITTED) throw unavailable();
      if (current.state() == State.STAGED) {
        CanonicalMovementCommandLifecycle.markStaged(tx, owner, current);
        return new StageResult(current, false);
      }
      if (tx.execute(
              """
              UPDATE game_session_canonical_movement_batch SET state = 'STAGED'
              WHERE batch_id = ? AND state = 'PREPARED'
              """,
              current.batchId())
          != 1) throw unavailable();
      Batch staged = requireActive(snapshot(tx, owner), current);
      CanonicalMovementCommandLifecycle.markStaged(tx, owner, staged);
      return new StageResult(staged, true);
    });
  }

  /**
   * Sole terminal authority is an authenticated exact World receipt against the retained root. A
   * newer owner may settle a prior STAGED root but cannot stage or dispatch it.
   */
  Batch commit(Owner owner, Batch expected, CanonicalMovementPlan plan, WorldReceipt receipt) {
    if (!owner.matches(plan) || owner.executorFence() < plan.executorFence()) throw unavailable();
    return transact(tx -> {
      Snapshot before = snapshot(tx, owner);
      Batch current = requireActive(before, expected);
      if (plan.executorFence() != current.originalFence()
          || (owner.executorFence() == plan.executorFence() && !current.matches(owner))
          || current.state() == State.PREPARED) throw unavailable();
      requireRoot(tx, plan, current, current.state() == State.COMMITTED);
      if (!roots.completeUnderLockedRegion(tx, plan, receipt)) throw unavailable();
      if (current.state() == State.COMMITTED) {
        CanonicalMovementCommandLifecycle.markApplied(tx, owner, current);
        return current;
      }
      Batch committed = finishTick(tx, owner, before, current);
      CanonicalMovementCommandLifecycle.markApplied(tx, owner, committed);
      return committed;
    });
  }

  /**
   * Ends a batch whose effect World excluded for good. The tick it had taken is finished without
   * any effect, and its command is recorded as not applied.
   */
  Batch abandon(Owner owner, Batch expected, CanonicalMovementPlan plan) {
    if (!owner.matches(plan) || owner.executorFence() < plan.executorFence()) throw unavailable();
    return transact(tx -> {
      Snapshot before = snapshot(tx, owner);
      Batch current = requireActive(before, expected);
      if (plan.executorFence() != current.originalFence()
          || (owner.executorFence() == plan.executorFence() && !current.matches(owner))
          || current.state() == State.COMMITTED) throw unavailable();
      requireRoot(tx, plan, current, false);
      roots.abandonUnderLockedRegion(tx, plan);
      Batch committed = finishTick(tx, owner, before, current);
      CanonicalMovementCommandLifecycle.markInterrupted(tx, owner, committed);
      return committed;
    });
  }

  private static Batch finishTick(DSLContext tx, Owner owner, Snapshot before, Batch current) {
    if (before.lastCommittedTickId() != current.tickId() - 1) throw unavailable();
    if (tx.execute(
            """
            UPDATE game_session_canonical_movement_batch
            SET state = 'COMMITTED', committed_at = clock_timestamp()
            WHERE batch_id = ? AND state = ?
            """,
            current.batchId(),
            current.state().name())
        != 1) throw unavailable();
    if (tx.execute(
            """
            UPDATE game_session_region_runtime_status
            SET last_committed_tick_id = ?, last_committed_tick_batch_id = ?,
                updated_at = clock_timestamp()
            WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?
              AND region_epoch = ? AND executor_fence = ? AND lease_token_correlation = ?
              AND owner_service = ? AND owner_instance_id = ? AND NOT paused
              AND last_committed_tick_id = ?
              AND last_committed_tick_batch_id IS NOT DISTINCT FROM ?
            """,
            current.tickId(),
            current.batchId().toString(),
            owner.tenantId(),
            owner.gameInstanceId(),
            owner.regionId(),
            owner.regionEpoch(),
            owner.executorFence(),
            owner.leaseTokenCorrelation(),
            owner.ownerService(),
            owner.ownerInstanceId(),
            before.lastCommittedTickId(),
            before.lastCommittedBatchId() == null ? null : before.lastCommittedBatchId().toString())
        != 1) throw unavailable();
    return requireActive(snapshot(tx, owner), current);
  }

  /** Caller must prove exact terminal metadata and the fenced Redis cleanup postimage. */
  void markCleared(Owner owner, Batch expected) {
    transact(tx -> {
      Snapshot before = snapshot(tx, owner);
      if (before.active() == null
          && expected.batchId().equals(before.lastCommittedBatchId())
          && expected.tickId() == before.lastCommittedTickId()) {
        Record row =
            tx.fetchOne(
                """
                SELECT * FROM game_session_canonical_movement_batch
                WHERE batch_id = ? AND tenant_id = ? AND game_instance_id = ? AND region_id = ?
                  AND region_epoch = ? AND cleared_at IS NOT NULL
                """,
                expected.batchId(),
                owner.tenantId(),
                owner.gameInstanceId(),
                owner.regionId(),
                owner.regionEpoch());
        if (row != null && sameIdentity(batch(row), expected)) return null;
        throw unavailable();
      }
      Batch current = requireActive(before, expected);
      if (owner.executorFence() < current.originalFence()
          || (owner.executorFence() == current.originalFence() && !current.matches(owner))
          || current.state() != State.COMMITTED
          || !current.batchId().equals(before.lastCommittedBatchId())
          || current.tickId() != before.lastCommittedTickId()) throw unavailable();
      if (tx.execute(
              """
              UPDATE game_session_canonical_movement_batch SET cleared_at = clock_timestamp()
              WHERE batch_id = ? AND state = 'COMMITTED' AND cleared_at IS NULL
              """,
              current.batchId())
          != 1) throw unavailable();
      return null;
    });
  }

  private <T> T transact(Function<DSLContext, T> operation) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
    return dsl.transactionResult(configuration -> {
      DSLContext tx = DSL.using(configuration);
      tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
      if (budget != null) budget.boundPostgresReadTransaction(tx);
      T result = operation.apply(tx);
      if (budget != null) budget.check();
      return result;
    });
  }

  private static Snapshot snapshot(DSLContext tx, Owner owner) {
    Record region =
        tx.fetchOne(
            """
            SELECT last_committed_tick_id, last_committed_tick_batch_id
            FROM game_session_region_runtime_status
            WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?
              AND region_epoch = ? AND executor_fence = ? AND lease_token_correlation = ?
              AND owner_service = ? AND owner_instance_id = ? AND NOT paused
            FOR UPDATE
            """,
            owner.tenantId(),
            owner.gameInstanceId(),
            owner.regionId(),
            owner.regionEpoch(),
            owner.executorFence(),
            owner.leaseTokenCorrelation(),
            owner.ownerService(),
            owner.ownerInstanceId());
    if (region == null) throw unavailable();
    long tick = region.get("last_committed_tick_id", Long.class);
    String batchId = region.get("last_committed_tick_batch_id", String.class);
    if ((tick == -1) != (batchId == null)) throw unavailable();
    UUID committed = batchId == null ? null : UUID.fromString(batchId);
    if (committed != null && !committed.toString().equals(batchId)) throw unavailable();
    Batch lastCommitted = null;
    if (committed != null) {
      Record last =
          tx.fetchOne(
              """
              SELECT b.* FROM game_session_canonical_movement_batch b
              JOIN game_session_movement_root r ON r.effect_id = b.effect_id
              WHERE b.batch_id = ? AND b.tenant_id = ? AND b.game_instance_id = ?
                AND b.region_id = ? AND b.region_epoch = ? AND b.tick_id = ?
                AND b.state = 'COMMITTED' AND (r.applied_at IS NOT NULL OR r.abandoned_at IS NOT NULL)
                AND r.tenant_id = b.tenant_id AND r.game_instance_id = b.game_instance_id
                AND r.region_id = b.region_id AND r.region_epoch = b.region_epoch
                AND r.executor_fence = b.original_fence AND r.request_digest = b.request_digest
              """,
              committed,
              owner.tenantId(),
              owner.gameInstanceId(),
              owner.regionId(),
              owner.regionEpoch(),
              tick);
      lastCommitted = batch(last);
      if (owner.executorFence() < lastCommitted.originalFence()
          || (owner.executorFence() == lastCommitted.originalFence()
              && !lastCommitted.matches(owner))) throw unavailable();
    }
    Record activeRow =
        tx.fetchOne(
            """
            SELECT b.*, r.applied_at IS NOT NULL AS root_applied,
                   r.abandoned_at IS NOT NULL AS root_abandoned,
                   (r.tenant_id = b.tenant_id AND r.game_instance_id = b.game_instance_id
                    AND r.region_id = b.region_id AND r.region_epoch = b.region_epoch
                    AND r.executor_fence = b.original_fence AND r.request_digest = b.request_digest)
                       AS root_matches
            FROM game_session_canonical_movement_batch b
            JOIN game_session_movement_root r ON r.effect_id = b.effect_id
            WHERE b.tenant_id = ? AND b.game_instance_id = ? AND b.region_id = ?
              AND b.cleared_at IS NULL
            """,
            owner.tenantId(),
            owner.gameInstanceId(),
            owner.regionId());
    Batch active = activeRow == null ? null : batch(activeRow);
    boolean applied = active != null && activeRow.get("root_applied", Boolean.class);
    boolean abandoned = active != null && activeRow.get("root_abandoned", Boolean.class);
    if (active != null
        && (!Boolean.TRUE.equals(activeRow.get("root_matches", Boolean.class))
            || activeRow.get("region_epoch", Long.class) != owner.regionEpoch()
            || owner.executorFence() < active.originalFence()
            || (owner.executorFence() == active.originalFence() && !active.matches(owner))
            || (active.state() == State.PREPARED && applied)
            || (active.state() != State.COMMITTED && abandoned)
            || (active.state() == State.COMMITTED
                ? active.tickId() != tick
                    || !active.batchId().equals(committed)
                    || !(applied || abandoned)
                : tick == Long.MAX_VALUE || active.tickId() != tick + 1))) throw unavailable();
    if (lastCommitted != null
        && (active == null || !active.batchId().equals(lastCommitted.batchId()))
        && !lastCommitted.cleared()) throw unavailable();
    if (active != null
        && active.state() == State.COMMITTED
        && (lastCommitted == null || !active.equals(lastCommitted))) throw unavailable();
    // Unsupported standalone or foreign-epoch roots cannot be mistaken for an empty region.
    if (tx.fetchOne(
            """
            SELECT 1 FROM game_session_movement_root r
            WHERE r.tenant_id = ? AND r.game_instance_id = ? AND r.region_id = ?
              AND r.applied_at IS NULL AND r.abandoned_at IS NULL AND NOT EXISTS (
                SELECT 1 FROM game_session_canonical_movement_batch b
                WHERE b.effect_id = r.effect_id AND b.cleared_at IS NULL)
            UNION ALL
            SELECT 1 FROM game_session_pickup_barrier p
            WHERE p.tenant_id = ? AND p.game_instance_id = ? AND p.region_id = ?
              AND p.settled_at IS NULL
            LIMIT 1
            """,
            owner.tenantId(),
            owner.gameInstanceId(),
            owner.regionId(),
            owner.tenantId(),
            owner.gameInstanceId(),
            owner.regionId())
        != null) throw unavailable();
    return new Snapshot(owner, tick, committed, active, lastCommitted);
  }

  private static void requireAcceptedOriginal(
      DSLContext tx, CanonicalMovementPlan plan, CommandRef command, String exactCommandText) {
    if (tx.fetchOne(
            """
            SELECT c.id FROM gameplay_command c
            JOIN game_session_canonical_binding_transition t ON t.transition_id = c.original_move_transition_id
            JOIN game_session_canonical_gameplay_binding_inventory b
              ON b.binding_ref = t.candidate_binding_ref AND b.transition_id = t.transition_id
              AND b.binding_generation = t.candidate_binding_generation
              AND b.tenant_id = t.tenant_id AND b.playable_state_namespace_id = t.playable_state_namespace_id
              AND b.character_id = t.character_id
            WHERE c.id = ? AND c.command_id = ? AND c.original_move_transition_id = ?
              AND c.original_move_final_session_sha256 = ? AND c.command_text = ?
              AND c.execution_outcome = 'ACCEPTED' AND c.staged_at IS NULL AND c.completed_at IS NULL
              AND c.source_type = 'PLAYER' AND c.command_name IN ('MOVE','GO')
              AND t.status = 'COMMITTED' AND t.admission_lease_kind = 'NEW_BINDING'
              AND t.original_new_final_session_sha256 = c.original_move_final_session_sha256
              AND t.admission_target_game_session_tenant_id = c.tenant_id
              AND b.lifecycle = 'ACTIVE' AND b.account_id = c.account_uuid
              AND NOT EXISTS (SELECT 1 FROM game_session_original_new_admitted_logout_intent closing
                  WHERE closing.transition_id = t.transition_id)
              AND b.runtime_game_instance_id = c.game_instance_id
              AND b.playable_state_scope = c.playable_state_scope
              AND b.region_id::text = c.region_id AND b.region_epoch = c.region_epoch
              AND b.tenant_id = ? AND b.game_instance_id = ? AND b.region_id = ?
              AND b.region_epoch = ? AND b.playable_state_namespace_id = ?
              AND b.playable_state_scope = ? AND b.character_id = ?
            FOR UPDATE OF c FOR SHARE OF t,b
            """,
            command.rowId(),
            plan.commandId(),
            command.transitionId(),
            command.finalSessionSha256(),
            exactCommandText,
            plan.tenantId(),
            plan.gameInstanceId(),
            plan.regionId(),
            plan.regionEpoch(),
            plan.namespaceId(),
            plan.playableStateScope(),
            plan.characterId())
        == null) throw unavailable();
  }

  private static void requireRoot(
      DSLContext tx, CanonicalMovementPlan plan, Batch batch, boolean requireSettled) {
    if (!plan.digest().equals(batch.requestDigest())
        || tx.fetchOne(
                """
                SELECT 1 FROM game_session_movement_root
                WHERE effect_id = ? AND tenant_id = ? AND game_instance_id = ? AND region_id = ?
                  AND region_epoch = ? AND executor_fence = ? AND command_id = ?
                  AND manifest_bytes = ? AND request_digest = ?
                  AND (NOT ? OR applied_at IS NOT NULL OR abandoned_at IS NOT NULL)
                """,
                batch.effectId(),
                plan.tenantId(),
                plan.gameInstanceId(),
                plan.regionId(),
                plan.regionEpoch(),
                plan.executorFence(),
                plan.commandId(),
                plan.bytes(),
                plan.digest(),
                requireSettled)
            == null) throw unavailable();
  }

  private static Batch requireActive(Snapshot snapshot, Batch expected) {
    if (snapshot.active() == null || !sameIdentity(snapshot.active(), expected))
      throw unavailable();
    return snapshot.active();
  }

  private static boolean sameIdentity(Batch a, Batch b) {
    return a.batchId().equals(b.batchId())
        && a.tickId() == b.tickId()
        && a.originalFence() == b.originalFence()
        && a.originalTokenCorrelation().equals(b.originalTokenCorrelation())
        && a.effectId().equals(b.effectId())
        && a.requestDigest().equals(b.requestDigest())
        && a.command().equals(b.command());
  }

  private static Batch batch(Record row) {
    if (row == null) throw unavailable();
    return new Batch(
        row.get("batch_id", UUID.class),
        row.get("tick_id", Long.class),
        row.get("original_fence", Long.class),
        row.get("original_token_correlation", String.class),
        row.get("effect_id", UUID.class),
        row.get("request_digest", String.class),
        new CommandRef(
            row.get("command_row_id", Long.class),
            row.get("admission_transition_id", UUID.class),
            row.get("final_session_sha256", String.class)),
        State.valueOf(row.get("state", String.class)),
        row.get("cleared_at") != null);
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Canonical movement batch custody unavailable");
  }
}
