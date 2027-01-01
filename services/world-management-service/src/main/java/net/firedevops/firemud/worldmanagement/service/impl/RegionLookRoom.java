package net.firedevops.firemud.worldmanagement.service.impl;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Context;
import io.grpc.Status;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.worldmanagement.dto.RoomSnapshotDto;
import net.firedevops.firemud.worldmanagement.dto.RoomSnapshotDto.RoomExitSnapshotDto;
import net.firedevops.firemud.worldmanagement.v1.LookRoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomResponse;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.Record;
import org.postgresql.jdbc.PgStatement;
import tools.jackson.databind.ObjectMapper;

/** Read location, region progress, room and exits from one PostgreSQL statement snapshot. */
public final class RegionLookRoom {
  // As in MOVE, preparation and placement bind the immutable launch evidence. Keep the
  // live lifecycle, actor and progress checks in the same snapshot as the room and exits.
  static final String ROOM_QUERY =
      """
      WITH actor AS MATERIALIZED (
        SELECT l.runtime_room_instance_id, l.row_version, l.active_lifecycle_epoch,
               w.id AS world_id, w.tenant_id, w.game_instance_id, m.region_id, m.last_batch_tick
        FROM (
          -- Only the primary key returns this order, so old statistics cannot pick another index
          -- and read every character in the world.
          SELECT * FROM character_location
          WHERE canonical_tenant_id = ? AND playable_state_namespace_id = ?
            AND canonical_game_instance_id = ? AND character_id BETWEEN ? AND ?
          ORDER BY character_id OFFSET 0
        ) l
        JOIN world_instance w ON w.id = l.world_instance_id AND w.status = 'ACTIVE'
          AND w.lifecycle_epoch = l.active_lifecycle_epoch
          AND w.canonical_tenant_id = l.canonical_tenant_id
          AND w.canonical_game_instance_id = l.canonical_game_instance_id
        JOIN world_move_region m ON m.tenant_id = l.canonical_tenant_id
          AND m.game_instance_id = l.canonical_game_instance_id
        WHERE l.playable_state_scope = ? AND l.canonical_account_id = ? AND l.realm_id = ?
          AND m.region_id = ? AND m.region_epoch = ? AND m.last_batch_tick >= ?
      ), current_room AS MATERIALIZED (
        SELECT a.runtime_room_instance_id, a.row_version, a.active_lifecycle_epoch,
               a.last_batch_tick, r.tenant_id, r.game_instance_id, r.id AS source_id,
               r.version, r.name, r.name_localized_variants_json, r.description,
               r.description_localized_variants_json
        FROM actor a
        JOIN room_instance r ON r.room_instance_row_id = a.runtime_room_instance_id
          AND r.tenant_id = a.tenant_id AND r.game_instance_id = a.game_instance_id
        JOIN region_instance region ON region.id = r.region_instance_id
          AND region.world_instance_id = a.world_id AND region.tenant_id = a.tenant_id
          AND region.game_instance_id = a.game_instance_id AND region.operational_region_id = a.region_id
      )
      SELECT r.*, e.id AS exit_id, e.direction, e.cost, dest.room_instance_row_id AS target,
             dest.name AS target_name, dest.name_localized_variants_json AS target_name_variants
      FROM current_room r
      LEFT JOIN room_instance_exit e ON e.from_room_instance_record_id = r.source_id
        AND e.tenant_id = r.tenant_id AND e.game_instance_id = r.game_instance_id
      LEFT JOIN room_instance dest ON dest.id = e.to_room_instance_record_id
        AND dest.tenant_id = r.tenant_id AND dest.game_instance_id = r.game_instance_id
      ORDER BY e.id
      """;

  private final DSLContext dsl;
  private final ObjectMapper mapper;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The injected ObjectMapper is a shared service dependency")
  public RegionLookRoom(DSLContext dsl, ObjectMapper mapper) {
    this.dsl =
        Objects.requireNonNull(dsl)
            .configuration()
            .deriveAppending(
                ExecuteListener.onExecuteStart(ctx -> {
                  try {
                    var jdbc = ctx.statement();
                    if (jdbc == null) throw Status.UNAVAILABLE.asRuntimeException();
                    var statement = jdbc.unwrap(PgStatement.class);
                    var deadline = Context.current().getDeadline();
                    statement.setQueryTimeoutMs(
                        RegionLookEvidence.statementTimeoutMillis(deadline));
                  } catch (SQLException failure) {
                    throw Status.UNAVAILABLE.withCause(failure).asRuntimeException();
                  }
                }))
            .dsl();
    this.mapper = Objects.requireNonNull(mapper);
  }

  public ReadLookRoomResponse read(ReadLookRoomRequest request) {
    String locale = request.getPreferredLocale();
    if (!request.getUnknownFields().asMap().isEmpty() || locale.length() > 128) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
    var read = request.getRead();
    RegionLookEvidence.requireRead(read);
    var floor = read.getFloor();
    var player = read.getPlayer();
    var rows =
        dsl.resultQuery(
                ROOM_QUERY,
                UUID.fromString(player.getTenantId()),
                UUID.fromString(player.getPlayableStateNamespaceId()),
                UUID.fromString(player.getGameInstanceId()),
                UUID.fromString(player.getCharacterId()),
                UUID.fromString(player.getCharacterId()),
                player.getPlayableStateScope(),
                UUID.fromString(player.getAccountId()),
                UUID.fromString(player.getRealmId()),
                UUID.fromString(floor.getRegion().getRegionId()),
                floor.getRegionEpoch(),
                read.getWork().getLastWorkTick())
            .fetch();
    if (rows.isEmpty()) throw Status.FAILED_PRECONDITION.asRuntimeException();
    Record room = rows.getFirst();
    long current = room.get("runtime_room_instance_id", Long.class);
    if (current != floor.getRoomInstanceId()) {
      return ReadLookRoomResponse.newBuilder().setCorrectedRoomInstanceId(current).build();
    }
    var exits = new ArrayList<RoomExitSnapshotDto>();
    for (Record row : rows) {
      var exit = row.get("exit_id", Long.class);
      if (exit == null) continue;
      var target = row.get("target", Long.class);
      if (target == null) throw Status.FAILED_PRECONDITION.asRuntimeException();
      String name =
          RoomServiceImpl.resolveLocalizedText(
              mapper,
              row.get("target_name", String.class),
              row.get("target_name_variants", String.class),
              locale);
      exits.add(
          RoomServiceImpl.exitSnapshot(
              exit,
              target,
              name,
              row.get("direction", String.class),
              row.get("cost", Integer.class)));
    }
    String name =
        RoomServiceImpl.resolveLocalizedText(
            mapper,
            room.get("name", String.class),
            room.get("name_localized_variants_json", String.class),
            locale);
    String description =
        RoomServiceImpl.resolveLocalizedText(
            mapper,
            room.get("description", String.class),
            room.get("description_localized_variants_json", String.class),
            locale);
    var snapshot =
        new RoomSnapshotDto(
            current,
            room.get("tenant_id", Long.class),
            room.get("game_instance_id", Long.class),
            name,
            RoomServiceImpl.buildShortDescription(description),
            description,
            exits,
            Map.of(),
            List.of());
    long applied = room.get("last_batch_tick", Long.class);
    String version =
        "world:"
            + room.get("active_lifecycle_epoch", Long.class)
            + ":"
            + current
            + ":"
            + room.get("version", Integer.class)
            + ":"
            + room.get("row_version", Long.class)
            + ":"
            + applied;
    return ReadLookRoomResponse.newBuilder()
        .setRoom(
            LookRoomSnapshot.newBuilder()
                .setProof(RegionLookEvidence.proof(read, applied, version))
                .setSnapshot(
                    WorldManagementGrpcService.projectRoomSnapshot(
                        snapshot, player.getTenantId(), player.getGameInstanceId(), version)))
        .build();
  }
}
