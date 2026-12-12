package net.firedevops.firemud.worldmanagement.tenant;

import java.util.List;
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
  private static final String ACTIVE_LOCATIONS =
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
      WHERE l.canonical_tenant_id = ? AND l.canonical_game_instance_id = ?
          AND l.playable_state_namespace_id = ? AND l.playable_state_scope = ?
      """;

  private final DSLContext dsl;
  private final TransactionTemplate transaction;

  public WorldPlayerMovementRepository(
      DSLContext dsl, PlatformTransactionManager transactionManager) {
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    transaction =
        new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Optional<Location> read(Actor actor) {
    var scope = actor.scope();
    return dsl.fetchOptional(
            "SELECT l.runtime_room_instance_id, l.row_version "
                + ACTIVE_LOCATIONS
                + " AND l.character_id = ?",
            scope.tenantId(),
            scope.gameInstanceId(),
            scope.namespaceId(),
            scope.playableStateScope(),
            actor.characterId())
        .map(
            row ->
                new Location(
                    row.get("runtime_room_instance_id", Long.class),
                    row.get("row_version", Long.class)));
  }

  public List<UUID> listOccupants(Scope scope, long roomInstanceId, UUID after, int limit) {
    if (roomInstanceId <= 0 || limit < 1 || limit > 256) {
      throw new IllegalArgumentException("Expected a room and an occupancy page of 1 to 256");
    }
    return dsl.fetch(
            "SELECT l.character_id "
                + ACTIVE_LOCATIONS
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

  public Receipt commit(Move move) {
    var scope = move.actor().scope();
    return Objects.requireNonNull(
        transaction.execute(
            status -> {
              var row =
                  dsl.fetchSingle(
                      "SELECT * FROM world_commit_player_movement(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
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
              return receipt(row);
            }));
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
