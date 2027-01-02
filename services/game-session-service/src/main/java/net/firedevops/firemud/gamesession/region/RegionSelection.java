package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.gamesession.region.CommandSql.*;

import com.google.protobuf.ByteString;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamesession.region.RegionCommands.Budget;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.exception.DataAccessException;

final class RegionSelection {
  private RegionSelection() {}

  private record Due(String tenant_id, String game_instance_id, String region_id, long tick) {
    Due(CommandTurn t) {
      this(
          t.getOwner().getRegion().getTenantId(),
          t.getOwner().getRegion().getGameInstanceId(),
          t.getOwner().getRegion().getRegionId(),
          t.getTickId());
    }
  }

  private static final String DUE =
      """
      with due as (select * from jsonb_to_recordset(?::jsonb)
        as d(tenant_id uuid,game_instance_id uuid,region_id uuid,tick bigint))
      """;
  // Look for the typed head before applying its time gate. Independent work is ranked
  // separately per lane. Match each region-led partial index in a separate bounded lookup.
  // Once overdue, oldest due work takes precedence over fresh priority.
  private static final String ELIGIBLE =
      DUE
          + """
          , waiting as (
            select c.*,d.tick,r.entity_ready from due d
            join gs_command_region r using(tenant_id,game_instance_id,region_id)
            cross join lateral (select * from gs_region_command c
              where (c.tenant_id,c.game_instance_id,c.region_id,c.region_epoch)
                  =(r.tenant_id,r.game_instance_id,r.region_id,r.region_epoch)
                and c.state='WAITING' and c.depends_on_place
              order by c.namespace_id,c.actor_id,c.actor_order offset 0) c
            union all
            select c.*,d.tick,r.entity_ready from due d
            join gs_command_region r using(tenant_id,game_instance_id,region_id)
            cross join lateral (select * from gs_region_command c
              where (c.tenant_id,c.game_instance_id,c.region_id,c.region_epoch)
                  =(r.tenant_id,r.game_instance_id,r.region_id,r.region_epoch)
                and c.state='WAITING' and not c.depends_on_place and c.first_tick<=d.tick
              order by c.namespace_id,c.actor_id,c.lane,c.priority,c.due_tick_id,c.actor_order,c.source_kind,c.command_id offset 0) c
          ), heads as (
            select c.*,
              c.accepted_at<=statement_timestamp()-interval '5 seconds' as timed_out,row_number() over (
              partition by c.tenant_id,c.game_instance_id,c.region_id,c.namespace_id,c.actor_id,c.lane,c.depends_on_place
              order by case when c.depends_on_place then c.actor_order end,
                case when c.first_tick <= c.tick-8 then c.first_tick end nulls last,
                c.priority,c.due_tick_id,c.actor_order,c.source_kind,c.command_id) as position
            from waiting c
          )
          select h.*,a.deficit,a.last_served_tick,a.room_instance_id,a.location_version,a.lifecycle_epoch,a.place_stale from heads h
            left join gs_command_actor a using(tenant_id,game_instance_id,region_id,region_epoch,namespace_id,actor_id)
          where h.position=1 and h.first_tick<=h.tick
          order by case when h.first_tick<=h.tick-8 then h.first_tick end nulls last,
                   h.priority,h.due_tick_id,h.actor_order,h.source_kind,h.command_id
          """;

  static Map<CommandTurn, PlanMovesRequest> pick(
      DSLContext db, List<CommandTurn> turns, Budget budget) {
    if (turns.isEmpty()) return Map.of();
    try {
      return transaction(db, tx -> lockedPick(tx, turns, budget));
    } catch (DataAccessException problem) {
      // A bad idle row must not roll back every healthy clock. Never retry an
      // ambiguous commit as a later tick. Each half still compares the original turn.
      if (turns.size() == 1
          || problem.sqlState() == null
          || !(problem.sqlState().startsWith("23")
              || problem.sqlState().startsWith("22")
              || problem.sqlState().equals("P0001"))) throw problem;
      int half = turns.size() / 2;
      var result = new HashMap<CommandTurn, PlanMovesRequest>();
      for (var group : List.of(turns.subList(0, half), turns.subList(half, turns.size()))) {
        try {
          result.putAll(pick(db, group, budget));
        } catch (DataAccessException badRegion) {
          if (group.size() != 1) throw badRegion;
          // Retry this turn alone. Repeated errors without an answer do not prove a conflict.
        }
      }
      return Map.copyOf(result);
    }
  }

  private static Map<CommandTurn, PlanMovesRequest> lockedPick(
      DSLContext tx, List<CommandTurn> turns, Budget budget) {
    var requested = new HashMap<CommandRegion, CommandTurn>();
    for (var t : turns)
      require(t.hasTickId() && requested.put(t.getOwner().getRegion(), t) == null);
    var locked = new HashMap<CommandRegion, CommandTurn>();
    var result = new HashMap<CommandTurn, PlanMovesRequest>();
    for (var row :
        tx.fetch(
            DUE
                + """
                select r.* from gs_command_region r join due using(tenant_id,game_instance_id,region_id)
                order by tenant_id,game_instance_id,region_id for no key update of r skip locked
                """,
            json(turns.stream().map(Due::new).toList()))) {
      var t = requested.get(region(row));
      if (turns.size() == 1
          && owner(row).equals(t.getOwner())
          && "STALLED".equals(text(row, "state")))
        throw new IllegalStateException("Region is stalled");
      if (owner(row).equals(t.getOwner())
          && t.getTickId() >= 0
          && number(row, "last_tick") == t.getTickId()
          && number(row, "last_batch_tick") < t.getTickId()
          && "ACTIVE".equals(text(row, "state"))
          && row.get("open_batch_id") == null) {
        result.put(t, PlanMovesRequest.newBuilder().setTurn(t).build());
        continue;
      }
      // Only due turns backed by a currently live lease enter this boundary.
      if (CommandTransitions.canAdvanceIdle(
          owner(row),
          t.getOwner(),
          number(row, "last_tick"),
          t.getTickId(),
          "ACTIVE".equals(text(row, "state")),
          true,
          row.get("open_batch_id") != null,
          false)) locked.put(region(row), t);
    }
    if (locked.isEmpty()) return Map.copyOf(result);
    var eligible = new HashMap<CommandRegion, List<Record>>();
    // Intake can still be saving here. What it commits after this READ COMMITTED snapshot stays
    // waiting for the next tick.
    var dropped = new ArrayList<CommandCompletion.End>();
    for (var r : tx.fetch(ELIGIBLE, json(locked.values().stream().map(Due::new).toList()))) {
      boolean item = r.get("is_item", Boolean.class);
      // An actor without a place can still walk. One such actor never stops the others.
      boolean stale =
          item && Boolean.TRUE.equals(r.get("place_stale", Boolean.class))
              || "PLAYER".equals(text(r, "source_kind"))
                  && !r.get("is_step", Boolean.class)
                  && (r.get("room_instance_id") == null
                      || r.get("place_stale", Boolean.class) && !isTell(r));
      if (item || stale) {
        if (stale || !r.get("entity_ready", Boolean.class)) {
          if (stale || r.get("timed_out", Boolean.class))
            dropped.add(
                CommandCompletion.End.drop(
                    r,
                    CommandTransitions.State.NOT_APPLIED,
                    stale ? "PLACE_UNCONFIRMED" : "ITEM_UNAVAILABLE",
                    0));
          continue;
        }
      }
      eligible.computeIfAbsent(region(r), k -> new ArrayList<>()).add(r);
    }
    if (!dropped.isEmpty()) refuseWaiting(tx, dropped);
    var idle = new ArrayList<Due>();
    var stalled = new ArrayList<Due>();
    for (var t : locked.values()) {
      var rows = eligible.get(t.getOwner().getRegion());
      var request = PlanMovesRequest.newBuilder().setTurn(t);
      if (rows == null) idle.add(new Due(t));
      else {
        if (rows.stream()
            .anyMatch(row ->
                !"PLAYER".equals(text(row, "source_kind"))
                    || !"ACTION".equals(text(row, "lane"))
                    || row.get("last_served_tick") == null
                    || number(row, "cost") > budget.actionCost())) {
          org.slf4j.LoggerFactory.getLogger(RegionSelection.class)
              .error(
                  "Region {} stalled because the action planner cannot handle a due command",
                  t.getOwner().getRegion().getRegionId());
          stalled.add(new Due(t));
          continue;
        }
        for (var row : choose(rows, budget)) request.addMoves(move(row));
        if (request.getMovesList().stream()
            .anyMatch(net.firedevops.firemud.gamesession.v1.PickedMove::hasAction))
          request.addAllActors(RegionAudience.forPlanning(tx, request.build()));
        if (request.getMovesCount() == 0)
          continue; // Due work that cannot fit never becomes an idle tick.
      }
      result.put(t, request.build());
    }
    if (!stalled.isEmpty())
      require(
          tx.execute(
                  DUE
                      + """
                      update gs_command_region r set state='STALLED' from due d
                      where (r.tenant_id,r.game_instance_id,r.region_id)=(d.tenant_id,d.game_instance_id,d.region_id)
                      """,
                  json(stalled))
              == stalled.size());
    if (!idle.isEmpty())
      require(
          tx.execute(
                  DUE
                      + """
                      update gs_command_region r set last_tick=d.tick from due d
                      where (r.tenant_id,r.game_instance_id,r.region_id)=(d.tenant_id,d.game_instance_id,d.region_id)
                        and r.last_tick=d.tick-1 and r.open_batch_id is null
                      """,
                  json(idle))
              == idle.size());
    return Map.copyOf(result);
  }

  /** The only action that doesn't depend on the room. */
  private static boolean isTell(Record command) {
    var request = ByteString.copyFrom(command.get("normalized_request", byte[].class));
    return RegionIntake.decode(request).getKind() == PlayerAction.Kind.KIND_TELL;
  }

  /** Intake can be changing the queue we just read. Leave a busy actor for the next tick. */
  private static void refuseWaiting(DSLContext tx, List<CommandCompletion.End> dropped) {
    String waiting =
        """
        from jsonb_to_recordset(?::jsonb) as d(tenant_id uuid,game_instance_id uuid,command_id uuid,reason text)
        join gs_region_command c using(tenant_id,game_instance_id,command_id)
        """;
    var locked =
        tx.fetch(
                "select d.* "
                    + waiting
                    + """
                    join gs_command_session s using(tenant_id,game_instance_id,namespace_id,actor_id)
                    join gs_command_actor a using(tenant_id,game_instance_id,namespace_id,actor_id)
                    where c.state='WAITING'
                    order by tenant_id,game_instance_id,namespace_id,actor_id for update of s,a skip locked
                    """,
                json(dropped))
            .intoMaps();
    if (locked.isEmpty()) return;
    // Intake may have ended the command before we locked its session. Only now trust its state.
    var ends =
        tx.fetch("select d.* " + waiting + " where c.state='WAITING'", json(locked))
            .map(r ->
                CommandCompletion.End.drop(
                    r, CommandTransitions.State.NOT_APPLIED, text(r, "reason"), 0));
    CommandCompletion.archive(tx, ends, null, true);
  }

  static List<Record> choose(List<Record> ordered, Budget budget) {
    var actions = new LinkedHashMap<String, Record>();
    for (var row : ordered) {
      // An unhandled effect can never be sent as an action.
      if (!"ACTION".equals(text(row, "lane"))) return List.of();
      actions.putIfAbsent(text(row, "actor_id"), row);
    }
    var sorted = new ArrayList<>(actions.values());
    // Service debt is debited only when sealed. Age bounds its influence even
    // when high-cost actors share a permanently saturated region with cheap ones.
    sorted.sort(
        Comparator.comparingLong((Record r) -> number(r, "last_served_tick") - number(r, "deficit"))
            .thenComparingLong(r -> number(r, "last_served_tick"))
            .thenComparing(r -> text(r, "actor_id")));
    var selected = new ArrayList<Record>();
    int remaining = budget.actionCost();
    for (var row : sorted) {
      if (selected.size() == budget.actionCount()) break;
      int cost = row.get("cost", Integer.class);
      if (cost > remaining) continue;
      remaining -= cost;
      selected.add(row);
    }
    return selected;
  }
}
