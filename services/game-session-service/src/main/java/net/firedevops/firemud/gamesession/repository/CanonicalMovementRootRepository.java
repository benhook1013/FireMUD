package net.firedevops.firemud.gamesession.repository;

import java.nio.ByteBuffer;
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
  private static final int ROOM_FIELDS_BYTES = 3 * Long.BYTES;
  private final DSLContext dsl;

  CanonicalMovementRootRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl, "dsl");
  }

  Optional<Root> readRetained(CanonicalMovementPlan plan) {
    return find(dsl, plan);
  }

  /** Recovers the original plan before reading the character's possibly changed World location. */
  Optional<RetainedMove> readRetained(CommandActor command) {
    return find(dsl, command);
  }

  /** Checks the pending actor barrier without allocating or settling a command. */
  void requirePendingDispatch(RetainedMove move) {
    CanonicalMovementPlan plan = move.plan();
    if (move.root().applied() || readRetained(plan).filter(move.root()::equals).isEmpty()) {
      throw new IllegalStateException("Exact pending movement root unavailable");
    }
  }

  Optional<Root> reserve(CanonicalMovementPlan plan) {
    requireIndependentCommit();
    return dsl.transactionResult(
        configuration -> {
          DSLContext transaction = DSL.using(configuration);
          if (!lockCurrentRegion(transaction, plan, plan.executorFence())) return Optional.empty();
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
    return completeUnderFence(plan, receipt, plan.executorFence());
  }

  /** Settles the original root under a verified current fence in its unchanged region epoch. */
  boolean completeUnderFence(CanonicalMovementPlan plan, WorldReceipt receipt, long currentFence) {
    requireIndependentCommit();
    if (currentFence < plan.executorFence()
        || plan.toRoomId() != receipt.roomId()
        || plan.fromLocationVersion() + 1 != receipt.locationVersion()
        || !plan.digest().equals(receipt.requestDigest())) {
      return false;
    }
    return dsl.transactionResult(
        configuration -> {
          DSLContext transaction = DSL.using(configuration);
          if (!lockCurrentRegion(transaction, plan, currentFence)) return false;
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
    return find(transaction, CommandActor.of(plan))
        .map(
            retained -> {
              if (!retained.plan().equals(plan)) {
                throw conflictingPlan();
              }
              return retained.root();
            });
  }

  private static Optional<RetainedMove> find(DSLContext transaction, CommandActor command) {
    Record row =
        transaction.fetchOne(
            """
            SELECT effect_id, request_digest, manifest_version, serializer, manifest_bytes,
                   namespace_id, playable_state_scope, character_id, region_id, region_epoch,
                   executor_fence,
                   applied_at IS NOT NULL AS applied
            FROM game_session_movement_root
            WHERE tenant_id = ? AND game_instance_id = ? AND command_id = ? AND plan_ordinal = ?
            """,
            command.tenantId(),
            command.gameInstanceId(),
            command.commandId(),
            CanonicalMovementPlan.PLAN_ORDINAL);
    if (row == null) return Optional.empty();

    if (!command.namespaceId().equals(row.get("namespace_id", UUID.class))
        || !command.playableStateScope().equals(row.get("playable_state_scope", String.class))
        || !command.characterId().equals(row.get("character_id", UUID.class))) {
      throw conflictingPlan();
    }

    byte[] manifest = row.get("manifest_bytes", byte[].class);
    String digest = row.get("request_digest", String.class);
    if (row.get("manifest_version", Integer.class) != CanonicalMovementPlan.MANIFEST_VERSION
        || !CanonicalMovementPlan.SERIALIZER.equals(row.get("serializer", String.class))
        || manifest.length < ROOM_FIELDS_BYTES) {
      throw conflictingPlan();
    }

    // The final fields encode the source room, source version and destination in that order.
    // Re-encoding checks the entire retained manifest against its owner columns and command key.
    ByteBuffer rooms =
        ByteBuffer.wrap(manifest, manifest.length - ROOM_FIELDS_BYTES, ROOM_FIELDS_BYTES);
    var plan =
        new CanonicalMovementPlan(
            command.tenantId(),
            command.gameInstanceId(),
            command.namespaceId(),
            command.playableStateScope(),
            command.characterId(),
            row.get("region_id", UUID.class),
            row.get("region_epoch", Long.class),
            row.get("executor_fence", Long.class),
            command.commandId(),
            rooms.getLong(),
            rooms.getLong(),
            rooms.getLong());
    if (!digest.equals(plan.digest()) || !Arrays.equals(manifest, plan.bytes())) {
      throw conflictingPlan();
    }

    return Optional.of(
        new RetainedMove(
            plan,
            new Root(row.get("effect_id", UUID.class), digest, row.get("applied", Boolean.class))));
  }

  private static IllegalStateException conflictingPlan() {
    return new IllegalStateException("Movement command already has a different retained plan");
  }

  private static boolean lockCurrentRegion(
      DSLContext transaction, CanonicalMovementPlan plan, long currentFence) {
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
            currentFence)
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

  record CommandActor(
      UUID tenantId,
      UUID gameInstanceId,
      String commandId,
      UUID namespaceId,
      String playableStateScope,
      UUID characterId) {
    static CommandActor of(CanonicalMovementPlan plan) {
      return new CommandActor(
          plan.tenantId(),
          plan.gameInstanceId(),
          plan.commandId(),
          plan.namespaceId(),
          plan.playableStateScope(),
          plan.characterId());
    }
  }

  record RetainedMove(CanonicalMovementPlan plan, Root root) {}

  record WorldReceipt(UUID effectId, String requestDigest, long roomId, long locationVersion) {}
}
