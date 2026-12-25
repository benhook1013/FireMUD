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

/** Retains MOVE roots and PICKUP reservations under the same durable actor gate. */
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

  Optional<RetainedMove> readUnderLockedRegion(DSLContext transaction, CommandActor command) {
    return find(transaction, command);
  }

  /** Checks the pending actor barrier without allocating or settling a command. */
  void requirePendingDispatch(RetainedMove move) {
    CanonicalMovementPlan plan = move.plan();
    if (move.root().settled() || readRetained(plan).filter(move.root()::equals).isEmpty()) {
      throw new IllegalStateException("Exact pending movement root unavailable");
    }
  }

  Optional<Root> reserve(CanonicalMovementPlan plan) {
    requireIndependentCommit();
    return dsl.transactionResult(configuration -> {
      DSLContext transaction = DSL.using(configuration);
      if (!lockCurrentRegion(transaction, plan, plan.executorFence())) return Optional.empty();
      return reserveUnderLockedRegion(transaction, plan);
    });
  }

  /** Transaction-aware reservation; caller must already hold the exact current region lock. */
  Optional<Root> reserveUnderLockedRegion(DSLContext transaction, CanonicalMovementPlan plan) {
    lockActor(transaction, plan);
    Optional<Root> retained = find(transaction, plan);
    if (retained.isPresent()) return retained;
    if (actorHeld(
        transaction,
        plan.tenantId(),
        plan.gameInstanceId(),
        plan.namespaceId(),
        plan.characterId())) return Optional.empty();
    Record inserted =
        transaction.fetchOne(
            """
            INSERT INTO game_session_movement_root
                (tenant_id, game_instance_id, command_id, plan_ordinal, namespace_id,
                 playable_state_scope, character_id, region_id, region_epoch, executor_fence,
                 manifest_version, serializer, manifest_bytes, request_digest)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (tenant_id, game_instance_id, command_id, plan_ordinal) DO NOTHING
            RETURNING effect_id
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
    if (inserted != null) {
      UUID effectId = inserted.get(0, UUID.class);
      lockEffect(transaction, plan.tenantId(), plan.gameInstanceId(), effectId);
      if (transaction.fetchOne(
              """
              SELECT 1 FROM game_session_pickup_barrier
              WHERE tenant_id = ? AND game_instance_id = ? AND effect_id = ?
              """,
              plan.tenantId(),
              plan.gameInstanceId(),
              effectId)
          != null) {
        throw new IllegalStateException("MOVE root is already retained for PICKUP");
      }
    }
    return find(transaction, plan);
  }

  /** Reserves the existing root before reading the actor's current World location. */
  Optional<RetainedPickup> reservePickup(PickupReservation pickup) {
    requireIndependentCommit();
    return dsl.transactionResult(configuration -> {
      DSLContext transaction = DSL.using(configuration);
      if (!lockCurrentRegion(transaction, pickup, pickup.executorFence())) {
        return Optional.empty();
      }
      lockActor(transaction, pickup);
      Optional<RetainedPickup> retained = findPickup(transaction, pickup);
      if (retained.isPresent()) return retained;
      if (actorHeld(
          transaction,
          pickup.tenantId(),
          pickup.gameInstanceId(),
          pickup.namespaceId(),
          pickup.characterId())) return Optional.empty();
      lockEffect(transaction, pickup.tenantId(), pickup.gameInstanceId(), pickup.effectId());
      if (transaction.fetchOne(
              """
              SELECT 1 FROM game_session_movement_root
              WHERE tenant_id = ? AND game_instance_id = ? AND effect_id = ?
              """,
              pickup.tenantId(),
              pickup.gameInstanceId(),
              pickup.effectId())
          != null) {
        throw new IllegalStateException("PICKUP root is already retained for MOVE");
      }
      transaction.execute(
          """
          INSERT INTO game_session_pickup_barrier
              (tenant_id, game_instance_id, effect_id, request_digest, namespace_id,
               playable_state_scope, character_id, actor_entity_id, room_instance_id,
               region_id, region_epoch, executor_fence)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          ON CONFLICT (tenant_id, game_instance_id, effect_id) DO NOTHING
          """,
          pickup.tenantId(),
          pickup.gameInstanceId(),
          pickup.effectId(),
          pickup.requestDigest(),
          pickup.namespaceId(),
          pickup.playableStateScope(),
          pickup.characterId(),
          pickup.actorEntityId(),
          pickup.roomInstanceId(),
          pickup.regionId(),
          pickup.regionEpoch(),
          pickup.executorFence());
      return findPickup(transaction, pickup);
    });
  }

  /** Reads the original reservation for reconciliation under a verified current fence. */
  Optional<RetainedPickup> readRetainedPickupUnderFence(
      PickupReservation pickup, long currentFence) {
    requireIndependentCommit();
    return dsl.transactionResult(configuration -> {
      DSLContext transaction = DSL.using(configuration);
      if (!lockCurrentRegion(transaction, pickup, currentFence)) return Optional.empty();
      lockActor(transaction, pickup);
      return findPickup(transaction, pickup);
    });
  }

  /** Caller must supply terminal evidence verified against the authenticated Entity owner. */
  boolean completePickup(PickupReservation pickup, PickupTerminalReceipt receipt) {
    return completePickupUnderFence(pickup, receipt, pickup.executorFence());
  }

  /**
   * Settles the original reservation with verified Entity evidence and current region authority.
   */
  boolean completePickupUnderFence(
      PickupReservation pickup, PickupTerminalReceipt receipt, long currentFence) {
    requireIndependentCommit();
    if (!pickup.equals(receipt.reservation())) return false;
    return dsl.transactionResult(configuration -> {
      DSLContext transaction = DSL.using(configuration);
      if (!lockCurrentRegion(transaction, pickup, currentFence)) return false;
      lockActor(transaction, pickup);
      var retained = findPickup(transaction, pickup).orElse(null);
      if (retained == null) return false;
      if (retained.terminal() != null) return retained.terminal().equals(receipt);
      return transaction.execute(
              """
              UPDATE game_session_pickup_barrier
              SET settled_at = clock_timestamp(), outcome = ?, entity_receipt_digest = ?
              WHERE tenant_id = ? AND game_instance_id = ? AND effect_id = ?
                AND settled_at IS NULL
              """,
              receipt.outcome().name(),
              receipt.entityReceiptDigest(),
              pickup.tenantId(),
              pickup.gameInstanceId(),
              pickup.effectId())
          == 1;
    });
  }

  private static Optional<RetainedPickup> findPickup(
      DSLContext transaction, PickupReservation pickup) {
    Record row =
        transaction.fetchOne(
            """
            SELECT request_digest, namespace_id, playable_state_scope, character_id, actor_entity_id,
                   room_instance_id, region_id, region_epoch, executor_fence, outcome,
                   entity_receipt_digest
            FROM game_session_pickup_barrier
            WHERE tenant_id = ? AND game_instance_id = ? AND effect_id = ?
            """,
            pickup.tenantId(),
            pickup.gameInstanceId(),
            pickup.effectId());
    if (row == null) return Optional.empty();
    var retained =
        new PickupReservation(
            pickup.tenantId(),
            pickup.gameInstanceId(),
            pickup.effectId(),
            row.get("request_digest", String.class),
            row.get("namespace_id", UUID.class),
            row.get("playable_state_scope", String.class),
            row.get("character_id", UUID.class),
            row.get("actor_entity_id", Long.class),
            row.get("room_instance_id", Long.class),
            row.get("region_id", UUID.class),
            row.get("region_epoch", Long.class),
            row.get("executor_fence", Long.class));
    if (!pickup.equals(retained)) {
      throw new IllegalStateException("PICKUP root already has a different retained reservation");
    }
    String outcome = row.get("outcome", String.class);
    var terminal =
        outcome == null
            ? null
            : new PickupTerminalReceipt(
                retained,
                PickupOutcome.valueOf(outcome),
                row.get("entity_receipt_digest", String.class));
    return Optional.of(new RetainedPickup(retained, terminal));
  }

  /** Caller must pass a receipt obtained from the authenticated World continuation. */
  boolean complete(CanonicalMovementPlan plan, WorldReceipt receipt) {
    return completeUnderFence(plan, receipt, plan.executorFence());
  }

  /** Settles the original root under a verified current fence in its unchanged region epoch. */
  boolean completeUnderFence(CanonicalMovementPlan plan, WorldReceipt receipt, long currentFence) {
    requireIndependentCommit();
    if (currentFence < plan.executorFence() || !validReceipt(plan, receipt)) return false;
    return dsl.transactionResult(configuration -> {
      DSLContext transaction = DSL.using(configuration);
      if (!lockCurrentRegion(transaction, plan, currentFence)) return false;
      return completeUnderLockedRegion(transaction, plan, receipt);
    });
  }

  /** Caller holds the current region lock and has authenticated the exact World receipt. */
  boolean completeUnderLockedRegion(
      DSLContext transaction, CanonicalMovementPlan plan, WorldReceipt receipt) {
    if (!validReceipt(plan, receipt)) return false;
    lockActor(transaction, plan);
    Optional<Root> retained = find(transaction, plan);
    Root root = retained.orElse(null);
    if (root == null || !root.effectId().equals(receipt.effectId())) {
      return false;
    }
    if (root.settled()) return root.applied();
    return transaction.execute(
            """
            UPDATE game_session_movement_root
            SET applied_at = clock_timestamp()
            WHERE effect_id = ? AND applied_at IS NULL AND abandoned_at IS NULL
            """,
            receipt.effectId())
        == 1;
  }

  /** Caller holds the current region lock and World excluded this exact effect for good. */
  void abandonUnderLockedRegion(DSLContext transaction, CanonicalMovementPlan plan) {
    lockActor(transaction, plan);
    if (transaction.execute(
            """
            UPDATE game_session_movement_root SET abandoned_at = clock_timestamp()
            WHERE tenant_id = ? AND game_instance_id = ? AND command_id = ? AND plan_ordinal = ?
              AND request_digest = ? AND applied_at IS NULL AND abandoned_at IS NULL
            """,
            plan.tenantId(),
            plan.gameInstanceId(),
            plan.commandId(),
            CanonicalMovementPlan.PLAN_ORDINAL,
            plan.digest())
        != 1) {
      throw new IllegalStateException("Exact pending movement root unavailable");
    }
  }

  private static boolean validReceipt(CanonicalMovementPlan plan, WorldReceipt receipt) {
    return plan.toRoomId() == receipt.roomId()
        && plan.fromLocationVersion() + 1 == receipt.locationVersion()
        && plan.digest().equals(receipt.requestDigest());
  }

  private static Optional<Root> find(DSLContext transaction, CanonicalMovementPlan plan) {
    return find(transaction, CommandActor.of(plan))
        .map(retained -> {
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
                   applied_at IS NOT NULL AS applied, abandoned_at IS NOT NULL AS abandoned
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
            new Root(
                row.get("effect_id", UUID.class),
                digest,
                row.get("applied", Boolean.class),
                row.get("abandoned", Boolean.class))));
  }

  private static IllegalStateException conflictingPlan() {
    return new IllegalStateException("Movement command already has a different retained plan");
  }

  private static boolean lockCurrentRegion(
      DSLContext transaction, CanonicalMovementPlan plan, long currentFence) {
    return lockCurrentRegion(
        transaction,
        plan.tenantId(),
        plan.gameInstanceId(),
        plan.regionId(),
        plan.regionEpoch(),
        currentFence);
  }

  private static boolean lockCurrentRegion(
      DSLContext transaction, PickupReservation pickup, long currentFence) {
    return currentFence >= pickup.executorFence()
        && lockCurrentRegion(
            transaction,
            pickup.tenantId(),
            pickup.gameInstanceId(),
            pickup.regionId(),
            pickup.regionEpoch(),
            currentFence);
  }

  private static boolean lockCurrentRegion(
      DSLContext transaction,
      UUID tenantId,
      UUID gameInstanceId,
      UUID regionId,
      long regionEpoch,
      long currentFence) {
    // A conflicting transaction can commit while this one waits for the actor lock.
    transaction.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
    return transaction.fetchOne(
            """
            SELECT region_id FROM game_session_region_runtime_status
            WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?
              AND region_epoch = ? AND executor_fence = ? AND NOT paused
            FOR SHARE
            """,
            tenantId,
            gameInstanceId,
            regionId,
            regionEpoch,
            currentFence)
        != null;
  }

  private static void lockActor(DSLContext transaction, CanonicalMovementPlan plan) {
    lockActor(
        transaction,
        plan.tenantId(),
        plan.gameInstanceId(),
        plan.namespaceId(),
        plan.characterId());
  }

  private static void lockActor(DSLContext transaction, PickupReservation pickup) {
    lockActor(
        transaction,
        pickup.tenantId(),
        pickup.gameInstanceId(),
        pickup.namespaceId(),
        pickup.characterId());
  }

  private static void lockActor(
      DSLContext transaction,
      UUID tenantId,
      UUID gameInstanceId,
      UUID namespaceId,
      UUID characterId) {
    // Both reservations serialize on the original MOVE actor key, independently of the fence.
    String key =
        "game-session-movement-root/"
            + tenantId
            + "/"
            + gameInstanceId
            + "/"
            + namespaceId
            + "/"
            + characterId;
    transaction.fetch("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", key);
  }

  private static void lockEffect(
      DSLContext transaction, UUID tenantId, UUID gameInstanceId, UUID effectId) {
    // MOVE allocates its scalar in PostgreSQL, while PICKUP already carries its scalar.
    // Serialize the cross-kind checks even when the same scoped scalar names different actors.
    String key = "game-session-spatial-effect/" + tenantId + "/" + gameInstanceId + "/" + effectId;
    transaction.fetch("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", key);
  }

  private static boolean actorHeld(
      DSLContext transaction,
      UUID tenantId,
      UUID gameInstanceId,
      UUID namespaceId,
      UUID characterId) {
    return transaction.fetchOne(
            """
            SELECT 1 FROM game_session_movement_root
            WHERE tenant_id = ? AND game_instance_id = ? AND namespace_id = ?
              AND character_id = ? AND applied_at IS NULL AND abandoned_at IS NULL
            UNION ALL
            SELECT 1 FROM game_session_pickup_barrier
            WHERE tenant_id = ? AND game_instance_id = ? AND namespace_id = ?
              AND character_id = ? AND settled_at IS NULL
            LIMIT 1
            """,
            tenantId,
            gameInstanceId,
            namespaceId,
            characterId,
            tenantId,
            gameInstanceId,
            namespaceId,
            characterId)
        != null;
  }

  private static void requireIndependentCommit() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Spatial action requires an independent Game Session commit");
    }
  }

  /** An abandoned root never changed the character, and World makes sure that it never will. */
  record Root(UUID effectId, String requestDigest, boolean applied, boolean abandoned) {
    Root(UUID effectId, String requestDigest, boolean applied) {
      this(effectId, requestDigest, applied, false);
    }

    boolean settled() {
      return applied || abandoned;
    }
  }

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

  record PickupReservation(
      UUID tenantId,
      UUID gameInstanceId,
      UUID effectId,
      String requestDigest,
      UUID namespaceId,
      String playableStateScope,
      UUID characterId,
      long actorEntityId,
      long roomInstanceId,
      UUID regionId,
      long regionEpoch,
      long executorFence) {
    PickupReservation {
      UUID nil = new UUID(0, 0);
      if (nil.equals(Objects.requireNonNull(tenantId))
          || nil.equals(Objects.requireNonNull(gameInstanceId))
          || nil.equals(Objects.requireNonNull(namespaceId))
          || nil.equals(Objects.requireNonNull(characterId))
          || nil.equals(Objects.requireNonNull(regionId))
          || Objects.requireNonNull(effectId).version() != 7
          || effectId.variant() != 2
          || !requestDigest.matches("sha256:[0-9a-f]{64}")
          || (!"SHARED".equals(playableStateScope) && !"ISOLATED".equals(playableStateScope))
          || actorEntityId <= 0
          || roomInstanceId <= 0
          || regionEpoch <= 0
          || executorFence <= 0) {
        throw new IllegalArgumentException("Expected an exact canonical PICKUP reservation");
      }
    }
  }

  enum PickupOutcome {
    APPLIED,
    NOT_APPLIED
  }

  record PickupTerminalReceipt(
      PickupReservation reservation, PickupOutcome outcome, String entityReceiptDigest) {
    PickupTerminalReceipt {
      Objects.requireNonNull(reservation);
      Objects.requireNonNull(outcome);
      if (!entityReceiptDigest.matches("sha256:[0-9a-f]{64}")) {
        throw new IllegalArgumentException("Expected the Entity terminal receipt digest");
      }
    }
  }

  record RetainedPickup(PickupReservation reservation, PickupTerminalReceipt terminal) {}
}
