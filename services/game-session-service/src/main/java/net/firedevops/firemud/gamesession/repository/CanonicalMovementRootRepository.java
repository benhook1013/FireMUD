package net.firedevops.firemud.gamesession.repository;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Retains the Game Session-owned MOVE root and active actor barrier before World dispatch. */
final class CanonicalMovementRootRepository {
  private final DSLContext dsl;

  CanonicalMovementRootRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl, "dsl");
  }

  Optional<Root> readRetained(CanonicalMovementPlan plan) {
    return find(dsl, plan);
  }

  Optional<Root> reserve(CanonicalMovementPlan plan) {
    requireIndependentCommit();
    return dsl.transactionResult(
        configuration -> {
          DSLContext transaction = DSL.using(configuration);
          if (!lockCurrentRegion(transaction, plan)) return Optional.empty();
          lockActor(transaction, plan);
          Optional<Root> retained = find(transaction, plan);
          if (retained.isPresent()) return retained;
          if (actorHeld(transaction, plan)) return Optional.empty();
          transaction.execute(
              """
              INSERT INTO game_session_movement_root
                  (tenant_id, game_instance_id, command_id, plan_ordinal, namespace_id,
                   playable_state_scope, character_id, region_id, region_epoch, executor_fence,
                   manifest_version, serializer, manifest_bytes, request_digest)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
              ON CONFLICT (tenant_id, game_instance_id, command_id, plan_ordinal) DO NOTHING
              """,
              plan.tenantId(),
              plan.gameInstanceId(),
              plan.commandId(),
              CanonicalMovementPlan.PLAN_ORDINAL,
              plan.namespaceId(),
              plan.playableStateScope(),
              plan.characterId(),
              plan.regionId(),
              plan.regionEpoch(),
              plan.executorFence(),
              CanonicalMovementPlan.MANIFEST_VERSION,
              CanonicalMovementPlan.SERIALIZER,
              plan.bytes(),
              plan.digest());
          return find(transaction, plan);
        });
  }

  /** Caller must pass a receipt obtained from the authenticated World continuation. */
  boolean complete(CanonicalMovementPlan plan, WorldReceipt receipt) {
    requireIndependentCommit();
    if (plan.toRoomId() != receipt.roomId()
        || plan.fromLocationVersion() + 1 != receipt.locationVersion()
        || !plan.digest().equals(receipt.requestDigest())) {
      return false;
    }
    return dsl.transactionResult(
        configuration -> {
          DSLContext transaction = DSL.using(configuration);
          if (!lockCurrentRegion(transaction, plan)) return false;
          lockActor(transaction, plan);
          Optional<Root> retained = find(transaction, plan);
          Root root = retained.orElse(null);
          if (root == null || !root.effectId().equals(receipt.effectId())) {
            return false;
          }
          if (root.applied()) return true;
          return transaction.execute(
                  """
                  UPDATE game_session_movement_root
                  SET applied_at = clock_timestamp()
                  WHERE effect_id = ? AND applied_at IS NULL
                  """,
                  receipt.effectId())
              == 1;
        });
  }

  private static Optional<Root> find(DSLContext transaction, CanonicalMovementPlan plan) {
    Record row =
        transaction.fetchOne(
            """
            SELECT effect_id, request_digest, manifest_version, serializer, manifest_bytes,
                   applied_at IS NOT NULL AS applied
            FROM game_session_movement_root
            WHERE tenant_id = ? AND game_instance_id = ? AND command_id = ? AND plan_ordinal = ?
            """,
            plan.tenantId(),
            plan.gameInstanceId(),
            plan.commandId(),
            CanonicalMovementPlan.PLAN_ORDINAL);
    if (row == null) return Optional.empty();
    String digest = row.get("request_digest", String.class);
    if (row.get("manifest_version", Integer.class) != CanonicalMovementPlan.MANIFEST_VERSION
        || !CanonicalMovementPlan.SERIALIZER.equals(row.get("serializer", String.class))
        || !digest.equals(plan.digest())
        || !Arrays.equals(row.get("manifest_bytes", byte[].class), plan.bytes())) {
      throw new IllegalStateException("Movement command already has a different retained plan");
    }
    return Optional.of(
        new Root(row.get("effect_id", UUID.class), digest, row.get("applied", Boolean.class)));
  }

  private static boolean lockCurrentRegion(DSLContext transaction, CanonicalMovementPlan plan) {
    // A conflicting transaction can commit while this one waits for the actor lock.
    transaction.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
    return transaction.fetchOne(
            """
            SELECT region_id FROM game_session_region_runtime_status
            WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?
              AND region_epoch = ? AND executor_fence = ? AND NOT paused
            FOR SHARE
            """,
            plan.tenantId(),
            plan.gameInstanceId(),
            plan.regionId(),
            plan.regionEpoch(),
            plan.executorFence())
        != null;
  }

  private static void lockActor(DSLContext transaction, CanonicalMovementPlan plan) {
    // The owner-local barrier survives executor changes within the same runtime instance.
    String key =
        "game-session-movement-root/"
            + plan.tenantId()
            + "/"
            + plan.gameInstanceId()
            + "/"
            + plan.namespaceId()
            + "/"
            + plan.characterId();
    transaction.fetch("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", key);
  }

  private static boolean actorHeld(DSLContext transaction, CanonicalMovementPlan plan) {
    return transaction.fetchOne(
            """
            SELECT 1 FROM game_session_movement_root
            WHERE tenant_id = ? AND game_instance_id = ? AND namespace_id = ?
              AND character_id = ? AND applied_at IS NULL
            """,
            plan.tenantId(),
            plan.gameInstanceId(),
            plan.namespaceId(),
            plan.characterId())
        != null;
  }

  private static void requireIndependentCommit() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Movement root requires an independent Game Session commit");
    }
  }

  record Root(UUID effectId, String requestDigest, boolean applied) {}

  record WorldReceipt(UUID effectId, String requestDigest, long roomId, long locationVersion) {}
}
