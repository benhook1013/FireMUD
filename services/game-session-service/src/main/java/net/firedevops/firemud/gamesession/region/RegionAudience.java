package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionalWords.playerName;
import static net.firedevops.firemud.gamesession.region.CommandSql.*;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.ExtensionRegistryLite;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Outcome;
import net.firedevops.firemud.gamesession.text.RegionalAudience;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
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
      select a.display_name,a.room_instance_id,a.place_stale,a.region_id,s.*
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
        // World has a newer place than this one. Hear and see nothing here until it is confirmed.
        .setRoomInstanceId(
            row.get("place_stale", Boolean.class) ? 0 : number(row, "room_instance_id"))
        .setAway(row.get("away", Boolean.class))
        .build();
  }

  static List<ConnectedActor> forPlanning(DSLContext tx, PlanMovesRequest pick) {
    return members(tx, pick.getTurn().getOwner(), pick.getMovesList(), Map.of()).values().stream()
        .map(Member::actor)
        .toList();
  }

  private static Map<String, Member> members(
      DSLContext tx, RegionOwner owner, List<PickedMove> moves, Map<Long, Integer> departures) {
    var region = owner.getRegion();
    var tenant = region.getTenantId();
    var instance = region.getGameInstanceId();
    var rooms = new HashMap<>(departures);
    var names = new HashSet<String>();
    for (var move : moves) {
      if (move.hasPlace()) rooms.putIfAbsent(move.getPlace().getRoomInstanceId(), 0);
      var action = move.getAction();
      if (action.getKind() == PlayerAction.Kind.KIND_TELL
          || action.getKind() == PlayerAction.Kind.KIND_WHISPER) names.add(action.getTarget());
      if (action.getKind() == PlayerAction.Kind.KIND_EXAMINE) names.add(action.getItem());
    }
    var members = new LinkedHashMap<String, Member>();
    // Keep the crowd sentinel even if every departure falls in the sample.
    // Speakers, movers and exact targets are also included independently.
    var rows =
        tx.fetch(
            """
            select found.* from jsonb_each_text(?::jsonb) k(room,departures)
            cross join lateral (
            """
                + CONNECTED
                + """
                  and a.region_id=?::uuid and a.region_epoch=? and a.room_instance_id=k.room::bigint
                  and not a.place_stale
                  order by a.actor_id limit (101 + k.departures::int)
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
    add(members, rows);
    return members;
  }

  private static void add(Map<String, Member> members, Iterable<? extends Record> rows) {
    for (var row : rows) {
      var actor = actor(row);
      members.put(actor.getCharacterId(), new Member(actor, address(row)));
    }
  }

  /** People who joined since the seal can push a sealed listener out of the room's sample. */
  private static void addSealed(
      DSLContext tx, RegionOwner owner, Map<String, Member> members, Map<String, Address> sealed) {
    var missing =
        sealed.entrySet().stream()
            .filter(e -> !members.containsKey(e.getKey()))
            .map(e -> Map.of("id", e.getKey(), "session", e.getValue().holder().getSessionId()))
            .toList();
    if (missing.isEmpty()) return;
    var region = owner.getRegion();
    add(
        members,
        tx.fetch(
            """
            select a.display_name,a.room_instance_id,a.place_stale,a.region_id,s.*
            from jsonb_to_recordset(?::jsonb) k(id uuid,session uuid)
            cross join lateral (
              select * from gs_command_session
              where session_id=k.session and tenant_id=?::uuid and game_instance_id=?::uuid
              offset 0
            ) s
            cross join lateral (
              select * from gs_command_actor
              where (tenant_id,game_instance_id,namespace_id,actor_id)
                   =(s.tenant_id,s.game_instance_id,s.namespace_id,s.actor_id)
              offset 0
            ) a
            where s.actor_id=k.id and s.end_reason is null
              and a.display_name is not null and a.room_instance_id is not null
              and a.open_binding_generation=s.binding_generation
            """,
            json(missing),
            region.getTenantId(),
            region.getGameInstanceId()));
  }

  static Map<String, Address> atSeal(DSLContext tx, RegionOwner owner, List<MovePlan> plans) {
    // Look up exactly the planned listeners. Newcomers can push them out of the room's sample.
    var planned = new HashSet<Map<String, String>>();
    for (var plan : plans) {
      var namespace = plan.getMove().getPlayer().getPlayableStateNamespaceId();
      for (var id : plan.getSpeech().getListenersList())
        planned.add(Map.of("namespace", namespace, "id", id));
    }
    if (planned.isEmpty()) return Map.of();
    var region = owner.getRegion();
    var listeners = new HashMap<String, Address>();
    for (var row :
        tx.fetch(
            """
            select found.* from jsonb_to_recordset(?::jsonb) k(namespace uuid,id uuid)
            cross join lateral (
            """
                + CONNECTED
                + """
                  and a.namespace_id=k.namespace and a.actor_id=k.id limit 1
                ) found
                """,
            json(planned),
            region.getTenantId(),
            region.getGameInstanceId())) {
      listeners.put(text(row, "actor_id"), address(row));
    }
    return listeners;
  }

  // Game Session's private action_plan stores the reduced plan and one optional address
  // per listener, in plan order. Neither addresses nor speech text go back to Game Logic.
  static byte[] encode(MovePlan saved, Map<String, Address> listeners) {
    if (!saved.hasSpeech()) return saved.toByteArray();
    var bytes = new ByteArrayOutputStream();
    var out = CodedOutputStream.newInstance(bytes);
    try {
      out.writeMessageNoTag(saved);
      for (var id : saved.getSpeech().getListenersList()) {
        var address = listeners.get(id);
        out.writeBoolNoTag(address != null);
        if (address != null) {
          out.writeMessageNoTag(address.region());
          out.writeStringNoTag(address.server());
          out.writeMessageNoTag(address.holder());
        }
      }
      out.flush();
      return bytes.toByteArray();
    } catch (IOException failed) {
      throw new UncheckedIOException(failed);
    }
  }

  static MovePlan decode(Record row, Map<String, Address> listeners) {
    var bytes = row.get("action_plan", byte[].class);
    try {
      if (!row.get("speech", Boolean.class)) return MovePlan.parseFrom(bytes);
      var in = CodedInputStream.newInstance(bytes);
      var registry = ExtensionRegistryLite.getEmptyRegistry();
      var saved = in.readMessage(MovePlan.parser(), registry);
      for (var id : saved.getSpeech().getListenersList()) {
        if (!in.readBool()) continue;
        var address =
            new Address(
                in.readMessage(CommandRegion.parser(), registry),
                in.readStringRequireUtf8(),
                in.readMessage(CommandHolder.parser(), registry));
        var previous = listeners.putIfAbsent(id, address);
        require(previous == null || previous.equals(address));
      }
      require(in.isAtEnd());
      return saved;
    } catch (IOException invalid) {
      throw new IllegalStateException("Invalid sealed action");
    }
  }

  /** Saved speech outlives its connection, but planning only names connected players. */
  private static Map<String, String> departedSpeakers(
      DSLContext tx, Sealed batch, List<Outcome> outcomes) {
    var unnamed = new ArrayList<Map<String, String>>();
    for (int i = 0; i < outcomes.size(); i++) {
      var plan = batch.plans().get(i);
      if (outcomes.get(i).state() != State.APPLIED
          || !plan.hasSpeech()
          || !plan.getPresentation().getActor().isEmpty()) continue;
      var player = plan.getMove().getPlayer();
      unnamed.add(
          Map.of(
              "command",
              outcomes.get(i).commandId(),
              "namespace",
              player.getPlayableStateNamespaceId(),
              "id",
              player.getCharacterId()));
    }
    var names = new HashMap<String, String>();
    if (unnamed.isEmpty()) return names;
    var region = batch.turn().getOwner().getRegion();
    for (var row :
        tx.fetch(
            """
            select k.command,a.display_name from jsonb_to_recordset(?::jsonb) k(command text,namespace uuid,id uuid)
            join gs_command_actor a on (a.tenant_id,a.game_instance_id,a.namespace_id,a.actor_id)
              =(?::uuid,?::uuid,k.namespace,k.id)
            where a.display_name is not null
            """,
            json(unnamed),
            region.getTenantId(),
            region.getGameInstanceId())) {
      names.put(text(row, "command"), text(row, "display_name"));
    }
    return names;
  }

  static Map<String, Line> lines(
      DSLContext tx,
      Sealed batch,
      List<Outcome> outcomes,
      Map<String, Address> sealed,
      Map<String, String> examinations) {
    var result = new HashMap<String, Line>();
    var rooms = new HashMap<Long, Integer>();
    var moves = new ArrayList<PickedMove>();
    for (int i = 0; i < outcomes.size(); i++) {
      if (outcomes.get(i).state() != State.APPLIED) continue;
      var plan = batch.plans().get(i);
      moves.add(plan.getMove());
      if (plan.hasRoute()) {
        rooms.merge(plan.getRoute().getFromRoomInstanceId(), 1, Integer::sum);
        rooms.putIfAbsent(plan.getRoute().getToRoomInstanceId(), 0);
      }
    }
    var members =
        moves.isEmpty()
            ? Map.<String, Member>of()
            : members(tx, batch.turn().getOwner(), moves, rooms);
    if (!moves.isEmpty()) addSealed(tx, batch.turn().getOwner(), members, sealed);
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
    var departed = departedSpeakers(tx, batch, outcomes);
    for (int i = 0; i < outcomes.size(); i++) {
      var outcome = outcomes.get(i);
      var plan = batch.plans().get(i);
      var own = plan.getPresentation().toBuilder();
      if (plan.hasSpeech()) own.setText(plan.getMove().getAction().getText());
      if (examinations.containsKey(outcome.commandId()))
        own.setText(examinations.get(outcome.commandId()));
      var name = departed.get(outcome.commandId());
      if (name != null) own.setActor(playerName(name));
      if (outcome.state() != State.APPLIED) {
        own.setReason(outcome.state() == State.NEVER ? "NEVER" : outcome.reason());
      }
      var listeners = new LinkedHashMap<Address, RegionalLine>();
      if (outcome.state() == State.APPLIED && !before.isEmpty()) {
        var shown = plan.hasPresentation() ? plan.toBuilder().setPresentation(own).build() : plan;
        var audience = RegionalAudience.observers(before, finalActors, shown);
        for (var entry : audience.entrySet()) {
          var recipient = members.get(entry.getKey());
          if (recipient == null) continue;
          if (plan.hasSpeech() && !recipient.address().equals(sealed.get(entry.getKey()))) continue;
          listeners.put(recipient.address(), entry.getValue());
        }
      }
      result.put(
          outcome.commandId(), new Line(i, plan.hasPresentation() ? own.build() : null, listeners));
    }
    return result;
  }
}
