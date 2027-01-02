package net.firedevops.firemud.worldmanagement.service.impl;

import com.google.protobuf.CodedOutputStream;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Context;
import io.grpc.Status;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.worldmanagement.dto.RoomSnapshotDto;
import net.firedevops.firemud.worldmanagement.dto.RoomSnapshotDto.RoomExitSnapshotDto;
import net.firedevops.firemud.worldmanagement.tenant.RegionMovesGrpcService;
import net.firedevops.firemud.worldmanagement.v1.LookRoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsResponse;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.Record;
import org.postgresql.jdbc.PgStatement;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/** Read locations, region progress, rooms and exits from one PostgreSQL statement snapshot. */
public final class RegionLookRoom implements RegionMovesGrpcService.LookRoomHandler {
  // Matches the existing regional LOOK client inbound message limit.
  private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

  // As in MOVE, preparation and placement bind the immutable launch evidence. Keep the
  // live lifecycle, actor and progress checks in the same snapshot as the rooms and exits.
  // OFFSET 0 keeps each lookup on its key, whatever old statistics say about the whole table.
  static final String ROOM_QUERY =
      """
      WITH world AS MATERIALIZED (
        SELECT w.id, w.tenant_id, w.game_instance_id, w.lifecycle_epoch, w.canonical_tenant_id,
               w.canonical_game_instance_id, region.id AS region_row_id, m.last_batch_tick
        FROM world_instance w
        JOIN world_move_region m ON m.tenant_id = w.canonical_tenant_id
          AND m.game_instance_id = w.canonical_game_instance_id
        JOIN region_instance region ON region.world_instance_id = w.id
          AND region.tenant_id = w.tenant_id AND region.game_instance_id = w.game_instance_id
          AND region.operational_region_id = m.region_id
        WHERE w.canonical_tenant_id = ? AND w.canonical_game_instance_id = ? AND w.status = 'ACTIVE'
          AND m.region_id = ? AND m.region_epoch = ? AND m.last_batch_tick >= ?
      ), actor AS MATERIALIZED (
        SELECT q.n, l.runtime_room_instance_id, l.row_version, l.active_lifecycle_epoch,
               w.tenant_id, w.game_instance_id, w.region_row_id, w.last_batch_tick,
               min(q.n) OVER (PARTITION BY l.runtime_room_instance_id) AS lead
        FROM jsonb_to_recordset(?::jsonb)
          q(n int, ns uuid, actor uuid, scope text, account uuid, realm uuid)
        CROSS JOIN world w
        CROSS JOIN LATERAL (
          -- Only the primary key returns this order, so old statistics cannot pick another index
          -- and read every character in the world.
          SELECT * FROM character_location
          WHERE canonical_tenant_id = w.canonical_tenant_id AND playable_state_namespace_id = q.ns
            AND canonical_game_instance_id = w.canonical_game_instance_id
            AND character_id BETWEEN q.actor AND q.actor
          ORDER BY character_id OFFSET 0
        ) l
        WHERE l.world_instance_id = w.id AND l.active_lifecycle_epoch = w.lifecycle_epoch
          AND l.playable_state_scope = q.scope AND l.canonical_account_id = q.account
          AND l.realm_id = q.realm
      )
      SELECT a.n, a.lead, a.runtime_room_instance_id, a.row_version, a.active_lifecycle_epoch,
             a.last_batch_tick, seen.*
      FROM actor a
      -- The first player in each room brings its text and exits for everyone else there.
      LEFT JOIN LATERAL (
        SELECT r.tenant_id, r.game_instance_id, r.version, r.name, r.name_localized_variants_json,
               r.description, r.description_localized_variants_json, e.id AS exit_id, e.direction,
               e.cost, dest.room_instance_row_id AS target, dest.name AS target_name,
               dest.name_localized_variants_json AS target_name_variants
        FROM (
          SELECT * FROM room_instance
          WHERE room_instance_row_id = a.runtime_room_instance_id AND tenant_id = a.tenant_id
            AND game_instance_id = a.game_instance_id AND region_instance_id = a.region_row_id
          OFFSET 0
        ) r
        LEFT JOIN room_instance_exit e ON e.from_room_instance_record_id = r.id
          AND e.tenant_id = r.tenant_id AND e.game_instance_id = r.game_instance_id
        LEFT JOIN room_instance dest ON dest.id = e.to_room_instance_record_id
          AND dest.tenant_id = r.tenant_id AND dest.game_instance_id = r.game_instance_id
        WHERE a.n = a.lead
        OFFSET 0
      ) seen ON true
      ORDER BY a.n, seen.exit_id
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

  @Override
  public ReadLookRoomResponse read(ReadLookRoomRequest request) {
    return answers(List.of(request))
        .getFirst()
        .orElseThrow(Status.FAILED_PRECONDITION::asRuntimeException);
  }

  @Override
  public ReadLookRoomsResponse readAll(ReadLookRoomsRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty()) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
    return boundedAnswers(answers(request.getReadsList()), MAX_RESPONSE_BYTES);
  }

  /** Keep every position, with complete room evidence only when it fits in the response. */
  static ReadLookRoomsResponse boundedAnswers(
      List<Optional<ReadLookRoomResponse>> answers, int maxBytes) {
    var empty = ReadLookRoomResponse.getDefaultInstance();
    int emptyBytes =
        CodedOutputStream.computeMessageSize(ReadLookRoomsResponse.ANSWERS_FIELD_NUMBER, empty);
    // Reserve the repeated-message framing for every positional empty answer first.
    int remaining = maxBytes - answers.size() * emptyBytes;
    if (remaining < 0) throw new IllegalArgumentException("LOOK answer positions exceed the bound");
    var response = ReadLookRoomsResponse.newBuilder();
    for (var answer : answers) {
      var value = answer.orElse(empty);
      int extra =
          CodedOutputStream.computeMessageSize(ReadLookRoomsResponse.ANSWERS_FIELD_NUMBER, value)
              - emptyBytes;
      if (extra > remaining) {
        response.addAnswers(empty);
      } else {
        response.addAnswers(value);
        remaining -= extra;
      }
    }
    return response.build();
  }

  private List<Optional<ReadLookRoomResponse>> answers(List<ReadLookRoomRequest> requests) {
    for (var request : requests) {
      if (!request.getUnknownFields().asMap().isEmpty()
          || request.getPreferredLocale().length() > 128) {
        throw Status.INVALID_ARGUMENT.asRuntimeException();
      }
    }
    var reads = requests.stream().map(ReadLookRoomRequest::getRead).toList();
    RegionLookEvidence.requireReads(reads);
    var players = JsonNodeFactory.instance.arrayNode();
    for (int n = 0; n < reads.size(); n++) {
      var player = reads.get(n).getPlayer();
      players
          .addObject()
          .put("n", n)
          .put("ns", player.getPlayableStateNamespaceId())
          .put("actor", player.getCharacterId())
          .put("scope", player.getPlayableStateScope())
          .put("account", player.getAccountId())
          .put("realm", player.getRealmId());
    }
    var floor = reads.getFirst().getFloor();
    var actors = new HashMap<Integer, Record>();
    var rooms = new HashMap<Integer, List<Record>>();
    for (var row :
        dsl.resultQuery(
                ROOM_QUERY,
                UUID.fromString(floor.getRegion().getTenantId()),
                UUID.fromString(floor.getRegion().getGameInstanceId()),
                UUID.fromString(floor.getRegion().getRegionId()),
                floor.getRegionEpoch(),
                reads.getFirst().getWork().getLastWorkTick(),
                players.toString())
            .fetch()) {
      actors.put(row.get("n", Integer.class), row);
      if (row.get("name") != null)
        rooms.computeIfAbsent(row.get("n", Integer.class), ignored -> new ArrayList<>()).add(row);
    }
    var texts = new HashMap<RoomText, Optional<RoomSnapshotDto>>();
    var answers = new ArrayList<Optional<ReadLookRoomResponse>>(requests.size());
    for (int n = 0; n < requests.size(); n++) {
      var actor = actors.get(n);
      var request = requests.get(n);
      var room = actor == null ? null : rooms.get(actor.get("lead", Integer.class));
      answers.add(room == null ? Optional.empty() : answer(request, actor, room, texts));
    }
    return answers;
  }

  private record RoomText(long room, String locale) {}

  private Optional<ReadLookRoomResponse> answer(
      ReadLookRoomRequest request,
      Record actor,
      List<Record> room,
      Map<RoomText, Optional<RoomSnapshotDto>> texts) {
    var read = request.getRead();
    var player = read.getPlayer();
    long current = actor.get("runtime_room_instance_id", Long.class);
    if (current != read.getFloor().getRoomInstanceId()) {
      return Optional.of(
          ReadLookRoomResponse.newBuilder().setCorrectedRoomInstanceId(current).build());
    }
    var locale = request.getPreferredLocale();
    var snapshot =
        texts.computeIfAbsent(
            new RoomText(current, locale), ignored -> snapshot(current, room, locale));
    if (snapshot.isEmpty()) return Optional.empty();
    long applied = actor.get("last_batch_tick", Long.class);
    String version =
        "world:"
            + actor.get("active_lifecycle_epoch", Long.class)
            + ":"
            + current
            + ":"
            + room.getFirst().get("version", Integer.class)
            + ":"
            + actor.get("row_version", Long.class)
            + ":"
            + applied;
    return Optional.of(
        ReadLookRoomResponse.newBuilder()
            .setRoom(
                LookRoomSnapshot.newBuilder()
                    .setProof(RegionLookEvidence.proof(read, applied, version))
                    .setSnapshot(
                        WorldManagementGrpcService.projectRoomSnapshot(
                            snapshot.get(),
                            player.getTenantId(),
                            player.getGameInstanceId(),
                            version)))
            .build());
  }

  /** Empty when an exit leads nowhere. */
  private Optional<RoomSnapshotDto> snapshot(long current, List<Record> rows, String locale) {
    Record room = rows.getFirst();
    var exits = new ArrayList<RoomExitSnapshotDto>();
    for (Record row : rows) {
      var exit = row.get("exit_id", Long.class);
      if (exit == null) continue;
      var target = row.get("target", Long.class);
      if (target == null) return Optional.empty();
      exits.add(
          RoomServiceImpl.exitSnapshot(
              exit,
              target,
              text(row, "target_name", "target_name_variants", locale),
              row.get("direction", String.class),
              row.get("cost", Integer.class)));
    }
    String description = text(room, "description", "description_localized_variants_json", locale);
    return Optional.of(
        new RoomSnapshotDto(
            current,
            room.get("tenant_id", Long.class),
            room.get("game_instance_id", Long.class),
            text(room, "name", "name_localized_variants_json", locale),
            RoomServiceImpl.buildShortDescription(description),
            description,
            exits,
            Map.of(),
            List.of()));
  }

  private String text(Record row, String source, String variants, String locale) {
    return RoomServiceImpl.resolveLocalizedText(
        mapper, row.get(source, String.class), row.get(variants, String.class), locale);
  }
}
