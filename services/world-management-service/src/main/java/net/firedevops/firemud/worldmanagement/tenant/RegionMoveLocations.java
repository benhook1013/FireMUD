package net.firedevops.firemud.worldmanagement.tenant;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.worldmanagement.v1.MoveAnswer;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.MoveRoute;
import net.firedevops.firemud.worldmanagement.v1.MoveRouteAnswer;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import org.jooq.DSLContext;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** The same route projection plans and rechecks a whole subset. No queries inside member loops. */
final class RegionMoveLocations {
  // Expand the input independently. Correlating it to the world can parse the entire JSON
  // array again for every character chosen by a nested loop.
  private static final String PICKED =
      """
      WITH picked AS MATERIALIZED (
        SELECT * FROM jsonb_to_recordset(?::jsonb) AS p(
          ordinal int, actor uuid, account uuid, namespace uuid, scope text, realm uuid, direction text)
      )
      """;
  // Look each pick up on its own. Otherwise PostgreSQL can read every character in the world and
  // then match them to the picks, even with fresh statistics. Only the primary key returns this
  // order, so the range and ORDER BY keep it from preferring the index of a room's occupants.
  private static final String LOCATIONS =
      """
      CROSS JOIN (SELECT * FROM picked ORDER BY actor OFFSET 0) p
      CROSS JOIN LATERAL (
        SELECT * FROM character_location
        WHERE canonical_tenant_id=w.canonical_tenant_id
          AND playable_state_namespace_id=p.namespace
          AND canonical_game_instance_id=w.canonical_game_instance_id
          AND character_id BETWEEN p.actor AND p.actor
        ORDER BY character_id OFFSET 0 <location-lock>
      ) l
      """;
  private static final String LOCATION_MATCHES =
      """
      l.playable_state_scope=p.scope AND l.canonical_account_id=p.account
        AND (p.realm IS NULL OR l.realm_id=p.realm)
      """;
  // Bound PostgreSQL's join search even on the first use of a connection. Each materialized
  // result contains only this batch's matching rows. Placement already binds the immutable
  // launch identity. Read live rooms and exits by the active world's own tenant and game keys.
  private static final String ROUTES =
      PICKED
          + """
          , active_world AS MATERIALIZED (
            SELECT id, tenant_id, game_instance_id, lifecycle_epoch,
                   canonical_tenant_id, canonical_game_instance_id
            FROM world_instance
            WHERE canonical_tenant_id=? AND canonical_game_instance_id=? AND status='ACTIVE'
          ), actors AS MATERIALIZED (
            SELECT p.ordinal, p.direction, l.runtime_room_instance_id, l.row_version,
                   l.active_lifecycle_epoch, w.id AS world_id,
                   w.tenant_id, w.game_instance_id
            FROM active_world w
          """
          + LOCATIONS.replace("<location-lock>", "")
          + "WHERE "
          + LOCATION_MATCHES
          + """
            AND w.id=l.world_instance_id AND w.lifecycle_epoch=l.active_lifecycle_epoch
            AND l.row_version < 9223372036854775807
          ), sources AS MATERIALIZED (
            SELECT a.*, src.id AS source_id, r.id AS region_id
            FROM actors a
            JOIN room_instance src ON src.room_instance_row_id=a.runtime_room_instance_id
              AND src.tenant_id=a.tenant_id AND src.game_instance_id=a.game_instance_id
            JOIN region_instance r ON r.id=src.region_instance_id AND r.world_instance_id=a.world_id
              AND r.tenant_id=a.tenant_id AND r.game_instance_id=a.game_instance_id AND r.operational_region_id=?
            <source-lock>
          )
          SELECT s.ordinal, s.runtime_room_instance_id, s.row_version, s.active_lifecycle_epoch,
                 e.id AS exit_id, dst.room_instance_row_id AS destination
          FROM sources s
          JOIN room_instance_exit e ON e.from_room_instance_record_id=s.source_id
            AND e.tenant_id=s.tenant_id AND e.game_instance_id=s.game_instance_id
            AND upper(e.direction COLLATE "C")=s.direction
          JOIN room_instance dst ON dst.id=e.to_room_instance_record_id AND dst.region_instance_id=s.region_id
            AND dst.tenant_id=s.tenant_id AND dst.game_instance_id=s.game_instance_id
            AND dst.room_instance_row_id<>s.runtime_room_instance_id
          <exit-lock>
          """;
  private static final String READ_ROUTES =
      ROUTES.replace("<source-lock>", "").replace("<exit-lock>", "");
  private static final String LOCKED_ROUTES =
      ROUTES
          .replace("<source-lock>", "FOR SHARE OF src, r")
          .replace("<exit-lock>", "FOR SHARE OF e, dst");
  // The picks arrive in character order, so every batch locks in the same order.
  static final String LOCK_ACTORS =
      PICKED
          + """
          SELECT l.character_id
          FROM (SELECT ?::uuid AS canonical_tenant_id, ?::uuid AS canonical_game_instance_id) w
          """
          + LOCATIONS.replace("<location-lock>", "FOR UPDATE")
          + "WHERE "
          + LOCATION_MATCHES;
  private static final String STEPS =
      """
      FROM jsonb_to_recordset(?::jsonb) AS s(
        actor uuid, namespace uuid, effect uuid, source bigint, destination bigint, version bigint)
      """;
  private final DSLContext dsl;

  RegionMoveLocations(DSLContext dsl) {
    this.dsl = dsl;
    MovePlanChecks.prepareCodecs(JsonNodeFactory.instance.arrayNode()::toString);
  }

  static void validate(ReadMoveRoutesRequest request) {
    var turn = request.getTurn();
    if (!request.getUnknownFields().asMap().isEmpty()
        || !turn.getUnknownFields().asMap().isEmpty()
        || !MoveBatchContract.validOwner(turn.getOwner())
        || !turn.hasTickId()
        || turn.getTickId() < 0
        || request.getMovesCount() == 0) {
      throw new IllegalArgumentException("Invalid turn");
    }
    var actors = new HashSet<String>();
    var commands = new HashSet<String>();
    for (var move : request.getMovesList()) {
      if (!MoveBatchContract.validPick(turn.getOwner(), move)
          || !actors.add(move.getPlayer().getCharacterId())
          || !commands.add(move.getCommandId())) {
        throw new IllegalArgumentException("Invalid pick");
      }
    }
  }

  private static ObjectNode pick(ArrayNode picks, int ordinal, PickedMove move) {
    var player = move.getPlayer();
    var row =
        picks
            .addObject()
            .put("ordinal", ordinal)
            .put("actor", player.getCharacterId())
            .put("account", player.getAccountId())
            .put("namespace", player.getPlayableStateNamespaceId())
            .put("scope", player.getPlayableStateScope());
    if (!player.getRealmId().isEmpty()) row.put("realm", player.getRealmId());
    String direction = move.getDirection().strip().toUpperCase(Locale.ROOT);
    if (direction.length() <= 32 && direction.indexOf(0) < 0) row.put("direction", direction);
    return row;
  }

  ReadMoveRoutesResponse routes(ReadMoveRoutesRequest request) {
    var picks = JsonNodeFactory.instance.arrayNode();
    for (int i = 0; i < request.getMovesCount(); i++) pick(picks, i, request.getMoves(i));
    var routes = find(request.getTurn().getOwner().getRegion(), picks.toString(), false);
    var response = ReadMoveRoutesResponse.newBuilder().setTurn(request.getTurn());
    for (int i = 0; i < request.getMovesCount(); i++) {
      var answer = MoveRouteAnswer.newBuilder().setMove(request.getMoves(i));
      var route = routes.get(i);
      if (route == null) answer.setRefusalReason("NO_ROUTE");
      else answer.setRoute(route);
      response.addAnswers(answer);
    }
    return response.build();
  }

  static String routeQuery(boolean lock) {
    return lock ? LOCKED_ROUTES : READ_ROUTES;
  }

  private Map<Integer, MoveRoute> find(CommandRegion region, String picks, boolean lock) {
    var tenant = UUID.fromString(region.getTenantId());
    var instance = UUID.fromString(region.getGameInstanceId());
    if (lock) {
      // As in placement and V1078: freeze the lifecycle before taking any actor locks.
      dsl.fetch(
          "SELECT id FROM world_instance WHERE canonical_tenant_id=? AND"
              + " canonical_game_instance_id=? FOR SHARE",
          tenant,
          instance);
      dsl.fetch(LOCK_ACTORS, picks, tenant, instance);
    }
    var routes = new HashMap<Integer, MoveRoute>();
    for (var row :
        dsl.fetch(
            routeQuery(lock), picks, tenant, instance, UUID.fromString(region.getRegionId()))) {
      int ordinal = row.get("ordinal", Integer.class);
      // An ambiguous direction cannot authorize either edge.
      if (routes.containsKey(ordinal)) {
        routes.put(ordinal, null);
        continue;
      }
      routes.put(
          ordinal,
          MoveRoute.newBuilder()
              .setFromRoomInstanceId(row.get("runtime_room_instance_id", Long.class))
              .setFromLocationVersion(row.get("row_version", Long.class))
              .setExitId(row.get("exit_id", Long.class))
              .setToRoomInstanceId(row.get("destination", Long.class))
              .setLifecycleEpoch(row.get("active_lifecycle_epoch", Long.class))
              .build());
    }
    return routes;
  }

  MoveBatchAnswers move(MoveBatch batch) {
    var picks = JsonNodeFactory.instance.arrayNode();
    for (var member : batch.getMembersList()) pick(picks, member.getOrdinal(), member.getMove());
    var owner = batch.getTurn().getOwner();
    var region = owner.getRegion();
    var routes = find(region, picks.toString(), true);
    var answers =
        MoveBatchAnswers.newBuilder().setBatchId(batch.getBatchId()).setDigest(batch.getDigest());
    var steps = JsonNodeFactory.instance.arrayNode();
    for (var member : batch.getMembersList()) {
      var answer =
          MoveAnswer.newBuilder()
              .setOrdinal(member.getOrdinal())
              .setCommandId(member.getMove().getCommandId())
              .setEffectId(member.getEffectId());
      var route = member.getRoute();
      if (route.equals(routes.get(member.getOrdinal()))) {
        var player = member.getMove().getPlayer();
        steps
            .addObject()
            .put("actor", player.getCharacterId())
            .put("namespace", player.getPlayableStateNamespaceId())
            .put("effect", member.getEffectId())
            .put("source", route.getFromRoomInstanceId())
            .put("destination", route.getToRoomInstanceId())
            .put("version", route.getFromLocationVersion());
        answer.setAppliedVersion(route.getFromLocationVersion() + 1);
      } else {
        answer.setRefusedReason("STALE_ROUTE");
      }
      answers.addAnswers(answer);
    }
    if (!steps.isEmpty()) {
      var tenant = UUID.fromString(region.getTenantId());
      var instance = UUID.fromString(region.getGameInstanceId());
      String rows = steps.toString();
      // V1078's numeric executor_fence holds the owner count on batch receipts.
      // The sealed digest binds the exact opaque fence kept in world_move_region.
      int inserted =
          dsl.execute(
              """
              INSERT INTO world_player_movement_receipt
                (canonical_tenant_id, canonical_game_instance_id, effect_id, playable_state_namespace_id,
                 character_id, request_digest, operational_region_id, region_epoch, executor_fence,
                 from_room_instance_id, to_room_instance_id, from_location_version, to_location_version)
              SELECT ?, ?, s.effect, s.namespace, s.actor, ?, ?, ?, ?,
                     s.source, s.destination, s.version, s.version+1
              """
                  + STEPS,
              tenant,
              instance,
              batch.getDigest(),
              UUID.fromString(region.getRegionId()),
              owner.getRegionEpoch(),
              owner.getOwnerCount(),
              rows);
      int updated =
          dsl.execute(
              """
              UPDATE character_location l SET runtime_room_instance_id=s.destination, row_version=s.version+1
              """
                  + STEPS
                  + """
                  WHERE l.canonical_tenant_id=? AND l.canonical_game_instance_id=?
                    AND l.playable_state_namespace_id=s.namespace AND l.character_id=s.actor
                    AND l.runtime_room_instance_id=s.source AND l.row_version=s.version
                  """,
              rows,
              tenant,
              instance);
      if (inserted != steps.size() || updated != steps.size()) {
        throw new IllegalStateException("Incomplete World location write");
      }
    }
    return answers.build();
  }
}
