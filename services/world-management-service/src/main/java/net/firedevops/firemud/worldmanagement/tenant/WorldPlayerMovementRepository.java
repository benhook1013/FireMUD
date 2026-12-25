package net.firedevops.firemud.worldmanagement.tenant;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * World-local character location and movement receipts.
 *
 * <p>Composition must verify the Game Session actor barrier and current executor authority. This
 * repository does not register a service endpoint or establish the caller's authority.
 */
public final class WorldPlayerMovementRepository {
  private static final String ACTIVE_LOCATION_TABLES =
      """
      FROM character_location l
      JOIN world_instance w ON w.id = l.world_instance_id AND w.status = 'ACTIVE'
          AND w.lifecycle_epoch = l.active_lifecycle_epoch
      JOIN world_canonical_instance_association a ON a.world_instance_id = w.id
          AND a.canonical_tenant_id = l.canonical_tenant_id
          AND a.canonical_game_instance_id = l.canonical_game_instance_id
          AND a.playable_state_namespace_id = l.playable_state_namespace_id
          AND a.playable_state_scope = l.playable_state_scope
          AND a.canonical_version_id = l.canonical_version_id
      """;
  private static final String LOCATION_SCOPE =
      """
      WHERE l.canonical_tenant_id = ? AND l.canonical_game_instance_id = ?
          AND l.playable_state_namespace_id = ? AND l.playable_state_scope = ?
      """;

  private final DSLContext dsl;
  private final TransactionTemplate transaction;
  private final WorldFirstWalkConsumerGuard firstWalk;

  public WorldPlayerMovementRepository(
      DSLContext dsl, PlatformTransactionManager transactionManager) {
    this(dsl, transactionManager, null);
  }

  /** First-walk composition: a new move also requires the instance's current registration. */
  static WorldPlayerMovementRepository forFirstWalk(
      DSLContext dsl,
      PlatformTransactionManager transactionManager,
      WorldFirstWalkConsumerGuard firstWalk) {
    return new WorldPlayerMovementRepository(
        dsl, transactionManager, Objects.requireNonNull(firstWalk, "firstWalk"));
  }

  private WorldPlayerMovementRepository(
      DSLContext dsl,
      PlatformTransactionManager transactionManager,
      WorldFirstWalkConsumerGuard firstWalk) {
    this.firstWalk = firstWalk;
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    transaction =
        new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Optional<Location> read(Actor actor) {
    return readCurrentLocation(actor).map(CurrentLocation::location);
  }

  /** Reads the current room and its movement authority coordinates in one World snapshot. */
  public Optional<CurrentLocation> readCurrentLocation(Actor actor) {
    return readCurrentLocation(actor, null);
  }

  Optional<CurrentLocation> readCurrentPlacedLocation(Actor actor, UUID placementId) {
    return readCurrentLocation(actor, Objects.requireNonNull(placementId, "placementId"));
  }

  private Optional<CurrentLocation> readCurrentLocation(Actor actor, UUID placementId) {
    var scope = actor.scope();
    return dsl.fetchOptional(
            """
            SELECT l.runtime_room_instance_id, l.row_version, l.active_lifecycle_epoch,
                   region.operational_region_id
            """
                + ACTIVE_LOCATION_TABLES
                + """
                JOIN world_canonical_instance_topology_identity mapping
                  ON mapping.world_instance_id = w.id AND mapping.family = 'ROOM'
                  AND mapping.canonical_game_instance_id = l.canonical_game_instance_id
                  AND mapping.runtime_room_instance_id = l.runtime_room_instance_id
                JOIN room_instance room ON room.id = mapping.runtime_row_id
                  AND room.room_instance_row_id = l.runtime_room_instance_id
                  AND room.tenant_id = w.tenant_id AND room.game_instance_id = w.game_instance_id
                  AND room.template_room_id = mapping.template_private_row_key
                JOIN region_instance region ON region.id = room.region_instance_id
                  AND region.world_instance_id = w.id AND region.operational_region_id IS NOT NULL
                  AND region.tenant_id = w.tenant_id AND region.game_instance_id = w.game_instance_id
                JOIN world_canonical_instance_topology_identity region_mapping
                  ON region_mapping.world_instance_id = w.id AND region_mapping.family = 'REGION'
                  AND region_mapping.canonical_game_instance_id = l.canonical_game_instance_id
                  AND region_mapping.runtime_row_id = region.id
                  AND region_mapping.runtime_identity = region.canonical_region_instance_id
                """
                + LOCATION_SCOPE
                + """
                AND l.character_id = ?
                AND (CAST(? AS UUID) IS NULL OR l.initial_location_operation_id = ?)
                """,
            scope.tenantId(),
            scope.gameInstanceId(),
            scope.namespaceId(),
            scope.playableStateScope(),
            actor.characterId(),
            placementId,
            placementId)
        .map(WorldPlayerMovementRepository::location);
  }

  private static CurrentLocation location(Record row) {
    return new CurrentLocation(
        new Location(
            row.get("runtime_room_instance_id", Long.class), row.get("row_version", Long.class)),
        row.get("operational_region_id", UUID.class),
        row.get("active_lifecycle_epoch", Long.class));
  }

  /** Reads a stored same-region exit and the exact source location in one World snapshot. */
  public Optional<MovementRoute> readMovementRoute(Actor actor, String direction) {
    String selection =
        Objects.requireNonNull(direction, "direction").strip().toUpperCase(Locale.ROOT);
    if (selection.isEmpty() || selection.length() > 32) {
      throw new IllegalArgumentException("Expected a room exit direction");
    }
    var scope = actor.scope();
    return dsl.fetchOptional(
            """
            SELECT l.runtime_room_instance_id, l.row_version, l.active_lifecycle_epoch,
                   region.operational_region_id, destination.room_instance_row_id AS destination
            """
                + ACTIVE_LOCATION_TABLES
                + """
                JOIN world_canonical_instance_topology_identity source_map
                  ON source_map.world_instance_id = w.id AND source_map.family = 'ROOM'
                  AND source_map.canonical_game_instance_id = l.canonical_game_instance_id
                  AND source_map.runtime_room_instance_id = l.runtime_room_instance_id
                JOIN room_instance source ON source.id = source_map.runtime_row_id
                  AND source.room_instance_row_id = l.runtime_room_instance_id
                  AND source.tenant_id = w.tenant_id AND source.game_instance_id = w.game_instance_id
                JOIN region_instance region ON region.id = source.region_instance_id
                  AND region.world_instance_id = w.id AND region.operational_region_id IS NOT NULL
                JOIN room_instance_exit link ON link.from_room_instance_record_id = source.id
                  AND link.tenant_id = w.tenant_id AND link.game_instance_id = w.game_instance_id
                JOIN world_canonical_instance_topology_identity exit_map
                  ON exit_map.world_instance_id = w.id AND exit_map.family = 'ROOM_EXIT'
                  AND exit_map.canonical_game_instance_id = l.canonical_game_instance_id
                  AND exit_map.runtime_row_id = link.id
                JOIN room_instance destination ON destination.id = link.to_room_instance_record_id
                  AND destination.region_instance_id = region.id AND destination.id <> source.id
                  AND destination.tenant_id = w.tenant_id
                  AND destination.game_instance_id = w.game_instance_id
                JOIN world_canonical_instance_topology_identity destination_map
                  ON destination_map.world_instance_id = w.id AND destination_map.family = 'ROOM'
                  AND destination_map.canonical_game_instance_id = l.canonical_game_instance_id
                  AND destination_map.runtime_room_instance_id = destination.room_instance_row_id
                  AND destination_map.runtime_row_id = destination.id
                """
                + LOCATION_SCOPE
                + """
                 AND l.character_id = ?
                 AND UPPER(link.direction COLLATE "C") = ?
                LIMIT 2
                """,
            scope.tenantId(),
            scope.gameInstanceId(),
            scope.namespaceId(),
            scope.playableStateScope(),
            actor.characterId(),
            selection)
        .map(row -> new MovementRoute(location(row), row.get("destination", Long.class)));
  }

  public List<UUID> listOccupants(Scope scope, long roomInstanceId, UUID after, int limit) {
    if (roomInstanceId <= 0 || limit < 1 || limit > 256) {
      throw new IllegalArgumentException("Expected a room and an occupancy page of 1 to 256");
    }
    return dsl.fetch(
            "SELECT l.character_id "
                + ACTIVE_LOCATION_TABLES
                + LOCATION_SCOPE
                + """
                 AND l.runtime_room_instance_id = ?
                 AND (CAST(? AS UUID) IS NULL OR l.character_id > CAST(? AS UUID))
                ORDER BY l.character_id LIMIT ?
                """,
            scope.tenantId(),
            scope.gameInstanceId(),
            scope.namespaceId(),
            scope.playableStateScope(),
            roomInstanceId,
            after,
            after,
            limit)
        .getValues("character_id", UUID.class);
  }

  Receipt commit(Move move) {
    return Objects.requireNonNull(
        transaction.execute(status -> {
          if (firstWalk != null && readReceipt(move).isEmpty()) {
            firstWalk.requireCurrentForWrite(move.actor().scope().gameInstanceId());
          }
          return receipt(call("world_commit_player_movement", move));
        }));
  }

  /**
   * Decides a move whose outcome its caller cannot know. Returns the receipt if the move was
   * committed; empty means that this effect did not happen and can never be committed later.
   */
  Optional<Receipt> settle(Move move) {
    return Objects.requireNonNull(
        transaction.execute(status -> {
          var row = call("world_settle_player_movement", move);
          return row.get("effect_id") == null ? Optional.empty() : Optional.of(receipt(row));
        }));
  }

  private Record call(String function, Move move) {
    var scope = move.actor().scope();
    return dsl.fetchSingle(
        "SELECT * FROM " + function + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        scope.tenantId(),
        scope.gameInstanceId(),
        scope.namespaceId(),
        scope.playableStateScope(),
        move.actor().characterId(),
        move.effectId(),
        move.requestDigest(),
        move.operationalRegionId(),
        move.regionEpoch(),
        move.executorFence(),
        move.from().roomInstanceId(),
        move.destinationRoomInstanceId(),
        move.from().version());
  }

  /** Reads the original terminal movement receipt without re-entering the write transaction. */
  public Optional<Receipt> readReceipt(Move move) {
    var scope = move.actor().scope();
    return dsl.fetchOptional(
            """
            SELECT receipt.effect_id, receipt.request_digest, receipt.to_room_instance_id,
                   receipt.to_location_version
            FROM world_player_movement_receipt receipt
            JOIN character_location location
              ON location.canonical_tenant_id = receipt.canonical_tenant_id
             AND location.canonical_game_instance_id = receipt.canonical_game_instance_id
             AND location.playable_state_namespace_id = receipt.playable_state_namespace_id
             AND location.character_id = receipt.character_id
            WHERE receipt.canonical_tenant_id = ? AND receipt.canonical_game_instance_id = ?
              AND receipt.playable_state_namespace_id = ? AND location.playable_state_scope = ?
              AND receipt.character_id = ? AND receipt.effect_id = ? AND receipt.request_digest = ?
              AND receipt.operational_region_id = ? AND receipt.region_epoch = ?
              AND receipt.executor_fence = ? AND receipt.from_room_instance_id = ?
              AND receipt.from_location_version = ? AND receipt.to_room_instance_id = ?
            """,
            scope.tenantId(),
            scope.gameInstanceId(),
            scope.namespaceId(),
            scope.playableStateScope(),
            move.actor().characterId(),
            move.effectId(),
            move.requestDigest(),
            move.operationalRegionId(),
            move.regionEpoch(),
            move.executorFence(),
            move.from().roomInstanceId(),
            move.from().version(),
            move.destinationRoomInstanceId())
        .map(WorldPlayerMovementRepository::receipt);
  }

  private static Receipt receipt(Record row) {
    return new Receipt(
        row.get("effect_id", UUID.class),
        row.get("request_digest", String.class),
        new Location(
            row.get("to_room_instance_id", Long.class),
            row.get("to_location_version", Long.class)));
  }

  public record Scope(
      UUID tenantId, UUID gameInstanceId, UUID namespaceId, String playableStateScope) {
    public Scope {
      Objects.requireNonNull(tenantId, "tenantId");
      Objects.requireNonNull(gameInstanceId, "gameInstanceId");
      Objects.requireNonNull(namespaceId, "namespaceId");
      if (!"SHARED".equals(playableStateScope) && !"ISOLATED".equals(playableStateScope)) {
        throw new IllegalArgumentException("Expected a canonical playable state scope");
      }
    }
  }

  public record Actor(Scope scope, UUID characterId) {
    public Actor {
      Objects.requireNonNull(scope, "scope");
      Objects.requireNonNull(characterId, "characterId");
    }
  }

  public record Location(long roomInstanceId, long version) {
    public Location {
      if (roomInstanceId <= 0 || version < 0) {
        throw new IllegalArgumentException("Expected a canonical room and location version");
      }
    }
  }

  public record CurrentLocation(Location location, UUID operationalRegionId, long lifecycleEpoch) {}

  public record MovementRoute(CurrentLocation source, long destinationRoomId) {}

  public record Move(
      Actor actor,
      UUID effectId,
      String requestDigest,
      UUID operationalRegionId,
      long regionEpoch,
      long executorFence,
      Location from,
      long destinationRoomInstanceId) {}

  public record Receipt(UUID effectId, String requestDigest, Location destination) {}
}
