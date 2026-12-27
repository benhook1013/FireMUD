package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.gamesession.region.CommandSql.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Outcome;
import net.firedevops.firemud.gamesession.text.RegionalAudience;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * Resolve names and connection generations in the locked region. No address leaves Game Session.
 */
final class RegionAudience {
  private RegionAudience() {}

  record Line(int ordinal, RegionalLine answer, Map<Address, RegionalLine> observers) {}

  private record Member(ConnectedActor actor, Address address) {}

  private static final String CONNECTED =
      """
      select a.display_name,a.room_instance_id,a.region_id,s.*
      from gs_command_actor a cross join lateral (
        select * from gs_command_session
        where tenant_id=a.tenant_id and game_instance_id=a.game_instance_id
          and namespace_id=a.namespace_id and actor_id=a.actor_id and end_reason is null
        limit 1
      ) s
      where a.tenant_id=?::uuid and a.game_instance_id=?::uuid
        and a.display_name is not null and a.room_instance_id is not null
        and a.open_binding_generation is not null
        and a.open_binding_generation=s.binding_generation
      """;

  static ConnectedActor actor(Record row) {
    return ConnectedActor.newBuilder()
        .setCharacterId(text(row, "actor_id"))
        .setName(text(row, "display_name"))
        .setRoomInstanceId(number(row, "room_instance_id"))
        .setAway(row.get("away", Boolean.class))
        .build();
  }

  static List<ConnectedActor> forPlanning(DSLContext tx, PlanMovesRequest pick) {
    return members(tx, pick.getTurn().getOwner(), pick.getMovesList(), Set.of()).values().stream()
        .map(Member::actor)
        .toList();
  }

  private static Map<String, Member> members(
      DSLContext tx, RegionOwner owner, List<PickedMove> moves, Set<Long> extraRooms) {
    var region = owner.getRegion();
    var tenant = region.getTenantId();
    var instance = region.getGameInstanceId();
    var rooms = new HashSet<>(extraRooms);
    var names = new HashSet<String>();
    for (var move : moves) {
      if (move.hasPlace()) rooms.add(move.getPlace().getRoomInstanceId());
      var action = move.getAction();
      if (action.getKind() == PlayerAction.Kind.KIND_TELL
          || action.getKind() == PlayerAction.Kind.KIND_WHISPER) names.add(action.getTarget());
    }
    var members = new LinkedHashMap<String, Member>();
    // Limit each room independently. Include speakers and exact targets even
    // beyond the first 101 so a crowded room cannot hide a private recipient.
    var rows =
        tx.fetch(
            """
            select found.* from jsonb_array_elements_text(?::jsonb) k(room)
            cross join lateral (
            """
                + CONNECTED
                + """
                  and a.region_id=?::uuid and a.region_epoch=? and a.room_instance_id=k.room::bigint
                  order by a.actor_id limit 101
                ) found
                union all
                select found.* from jsonb_array_elements_text(?::jsonb) k(name)
                cross join lateral (
                """
                + CONNECTED
                + """
                  and lower(a.display_name)=lower(k.name) order by a.actor_id limit 2
                ) found
                union all
                select found.* from jsonb_to_recordset(?::jsonb) k(namespace uuid,id uuid)
                cross join lateral (
                """
                + CONNECTED
                + """
                  and a.namespace_id=k.namespace and a.actor_id=k.id limit 1
                ) found
                """,
            json(rooms),
            tenant,
            instance,
            region.getRegionId(),
            owner.getRegionEpoch(),
            json(names),
            tenant,
            instance,
            json(
                moves.stream()
                    .map(m ->
                        Map.of(
                            "namespace",
                            m.getPlayer().getPlayableStateNamespaceId(),
                            "id",
                            m.getPlayer().getCharacterId()))
                    .toList()),
            tenant,
            instance);
    for (var row : rows) {
      var actor = actor(row);
      members.put(actor.getCharacterId(), new Member(actor, address(row)));
    }
    return members;
  }

  static Map<String, Line> lines(DSLContext tx, Sealed batch, List<Outcome> outcomes) {
    var result = new HashMap<String, Line>();
    var rooms = new HashSet<Long>();
    var moves = new ArrayList<PickedMove>();
    for (int i = 0; i < outcomes.size(); i++) {
      if (outcomes.get(i).state() != State.APPLIED) continue;
      var plan = batch.plans().get(i);
      moves.add(plan.getMove());
      if (plan.hasRoute()) {
        rooms.add(plan.getRoute().getFromRoomInstanceId());
        rooms.add(plan.getRoute().getToRoomInstanceId());
      }
    }
    var members =
        moves.isEmpty()
            ? Map.<String, Member>of()
            : members(tx, batch.turn().getOwner(), moves, rooms);
    var before = members.values().stream().map(Member::actor).toList();
    var after = new LinkedHashMap<String, ConnectedActor>();
    before.forEach(a -> after.put(a.getCharacterId(), a));
    for (int i = 0; i < outcomes.size(); i++) {
      var plan = batch.plans().get(i);
      if (outcomes.get(i).state() == State.APPLIED && plan.hasRoute()) {
        after.computeIfPresent(
            plan.getMove().getPlayer().getCharacterId(),
            (id, actor) ->
                actor.toBuilder().setRoomInstanceId(plan.getRoute().getToRoomInstanceId()).build());
      }
    }
    var finalActors = List.copyOf(after.values());
    for (int i = 0; i < outcomes.size(); i++) {
      var outcome = outcomes.get(i);
      var plan = batch.plans().get(i);
      var own = plan.getPresentation().toBuilder();
      if (plan.hasSpeech()) own.setText(plan.getMove().getAction().getText());
      if (outcome.state() != State.APPLIED) {
        own.setReason(outcome.state() == State.NEVER ? "NEVER" : outcome.reason());
      }
      var listeners = new LinkedHashMap<Address, RegionalLine>();
      if (outcome.state() == State.APPLIED && !before.isEmpty()) {
        var shown = plan.hasPresentation() ? plan.toBuilder().setPresentation(own).build() : plan;
        var audience = RegionalAudience.observers(before, finalActors, shown);
        for (var entry : audience.entrySet()) {
          if (plan.hasSpeech() && !plan.getSpeech().getListenersList().contains(entry.getKey()))
            continue;
          var recipient = members.get(entry.getKey());
          if (recipient != null) listeners.put(recipient.address(), entry.getValue());
        }
      }
      result.put(
          outcome.commandId(), new Line(i, plan.hasPresentation() ? own.build() : null, listeners));
    }
    return result;
  }
}
