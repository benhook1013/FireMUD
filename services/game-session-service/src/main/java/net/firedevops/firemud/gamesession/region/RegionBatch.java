package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.gamesession.region.CommandSql.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.firedevops.firemud.common.command.BatchTransitions;
import net.firedevops.firemud.common.command.BatchTransitions.FinishedMember;
import net.firedevops.firemud.common.command.BatchTransitions.Progress;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.common.command.ItemBatchContract;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.entitymanagement.v1.ItemBatch;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.SealedItem;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.region.CommandCompletion.End;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Outcome;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.SealedMove;
import org.jooq.DSLContext;
import org.jooq.Record;

/** Game Session owns both transaction boundaries. Planning and World calls happen outside. */
final class RegionBatch {
  private RegionBatch() {}

  private record Member(
      String command_id,
      long revision,
      int ordinal,
      int cost,
      Long delay,
      boolean speech,
      String action,
      String effect,
      String refusal) {}

  static void prepareMemberJson() {
    // Exercise the same record serializer used by the seal, without opening a transaction.
    json(List.of(new Member("", 0, 0, 0, 0L, false, null, null, null)));
  }

  static Optional<Sealed> seal(DSLContext tx, PlanMovesRequest pick, PlanMovesResponse plans) {
    var turn = pick.getTurn();
    var writer = turn.getOwner();
    var scope = writer.getRegion();
    var region = lockForWork(tx, writer);
    require(
        "ACTIVE".equals(text(region, "state"))
            && region.get("open_batch_id") == null
            && turn.getTickId() == number(region, "last_tick") + 1);
    // Intake may be replacing or cancelling one of these commands right now.
    lockActors(tx, scope, pick.getMovesList().stream().map(ActorKey::new).toList());
    var ids = pick.getMovesList().stream().map(PickedMove::getCommandId).toList();
    var waiting = new HashMap<String, PickedMove>();
    var effects = new HashMap<String, String>();
    var unavailable = new java.util.HashSet<String>();
    for (var plan : plans.getPlansList())
      if ("ITEM_UNAVAILABLE".equals(plan.getRefusalReason()))
        unavailable.add(plan.getMove().getCommandId());
    for (var r :
        tx.fetch(
            """
            select c.*,a.room_instance_id,a.location_version,a.lifecycle_epoch,a.place_stale,
                uuidv7() as allocation from gs_region_command c
            join jsonb_array_elements_text(?::jsonb) i(id) on c.command_id=i.id::uuid
            -- Probe the locked actor by its full key. Flattening this join can scan a crowded
            -- world once per picked command when PostgreSQL expects only a few actors.
            cross join lateral (
              select room_instance_id,location_version,lifecycle_epoch,place_stale
              from gs_command_actor t
              where (t.tenant_id,t.game_instance_id,t.namespace_id,t.actor_id)
                  =(c.tenant_id,c.game_instance_id,c.namespace_id,c.actor_id)
                and (t.region_id,t.region_epoch)=(c.region_id,c.region_epoch)
              offset 0
            ) a
            where (tenant_id,game_instance_id,region_id,region_epoch)=(?::uuid,?::uuid,?::uuid,?)
              and state='WAITING' and first_tick<=? and lane='ACTION' and source_kind='PLAYER'
              and not exists (select from gs_command_session s
                where (s.tenant_id,s.game_instance_id,s.namespace_id,s.actor_id)
                     =(c.tenant_id,c.game_instance_id,c.namespace_id,c.actor_id)
                  and s.end_reason is not null and s.end_reason <> 'DISCONNECTED'
                -- Keep this a lookup too, instead of a join to everybody in the world.
                offset 0)
            """,
            json(ids),
            scope.getTenantId(),
            scope.getGameInstanceId(),
            scope.getRegionId(),
            writer.getRegionEpoch(),
            turn.getTickId())) {
      var current = move(r);
      if (unavailable.contains(current.getCommandId())) {
        require(r.get("is_item", Boolean.class));
        continue;
      }
      if (r.get("is_item", Boolean.class))
        require(region.get("entity_ready", Boolean.class) && !r.get("place_stale", Boolean.class));
      waiting.put(current.getCommandId(), current);
      effects.put(current.getCommandId(), text(r, "allocation"));
    }
    if (!unavailable.isEmpty()) {
      tx.execute(
          "update gs_command_region set entity_ready=false where " + REGION,
          scope.getTenantId(),
          scope.getGameInstanceId(),
          scope.getRegionId());
    }
    String id = tx.fetchSingle("select uuidv7()").get(0, String.class);
    var world = MoveBatch.newBuilder().setTurn(turn).setBatchId(id);
    var entity = ItemBatch.newBuilder().setTurn(turn).setBatchId(id);
    var included = new ArrayList<MovePlan>();
    var members = new ArrayList<Member>();
    var listeners = RegionAudience.atSeal(tx, writer, plans.getPlansList());
    for (var plan : plans.getPlansList()) {
      var move = plan.getMove();
      var key = move.getCommandId();
      if (!move.equals(waiting.get(key))) continue;
      int ordinal = included.size();
      included.add(plan);
      String effect = plan.hasRoute() || plan.hasItem() ? effects.get(key) : null;
      if (plan.hasRoute())
        world.addMembers(
            SealedMove.newBuilder()
                .setOrdinal(ordinal)
                .setMove(move)
                .setRoute(plan.getRoute())
                .setEffectId(effect));
      if (plan.hasItem())
        entity.addMembers(
            SealedItem.newBuilder()
                .setOrdinal(ordinal)
                .setMove(move)
                .setMutation(plan.getItem())
                .setEffectId(effect));
      // Reconstitute the input from normalized_request. Keep the sealed place,
      // the typed decision and the listener IDs without a second copy of speech.
      String action = null;
      if (move.hasAction()) {
        var saved =
            plan.toBuilder().setMove(PickedMove.newBuilder().setPlace(move.getPlace())).build();
        action = Base64.getEncoder().encodeToString(RegionAudience.encode(saved, listeners));
      }
      members.add(
          new Member(
              key,
              move.getCommandRevision(),
              ordinal,
              plan.getCost(),
              plan.hasStepDelayMs() ? plan.getStepDelayMs() : null,
              plan.hasSpeech(),
              action,
              effect,
              plan.hasRefusalReason() ? plan.getRefusalReason() : null));
    }
    Optional<MoveBatch> subset =
        world.getMembersCount() == 0
            ? Optional.empty()
            : Optional.of(world.setDigest(MoveBatchContract.digest(world.build())).build());
    Optional<ItemBatch> items =
        entity.getMembersCount() == 0
            ? Optional.empty()
            : Optional.of(entity.setDigest(ItemBatchContract.digest(entity.build())).build());
    var candidate =
        included.isEmpty()
            ? Optional.<Sealed>empty()
            : Optional.of(new Sealed(id, turn, included, subset, items));
    var verdict = BatchTransitions.seal(pick, plans, turn, false, waiting, candidate);
    require(verdict != BatchTransitions.Seal.REJECT);
    if (verdict == BatchTransitions.Seal.RECHECK_ELIGIBILITY) return Optional.empty();
    // Reserve the first dispatch round in the seal transaction. A crash after commit is ambiguous.
    require(
        tx.execute(
                """
                insert into gs_command_batch(tenant_id,game_instance_id,region_id,region_epoch,tick_id,batch_id,
                  executor_fence,owner_count,member_count,world_count,world_manifest,world_digest,sealed_at,
                  entity_count,entity_manifest,entity_digest,attempts,last_attempt_at)
                values (?::uuid,?::uuid,?::uuid,?,?,?::uuid,?,?,?,?,?::bytea,?::bytea,statement_timestamp(),
                  ?,?::bytea,?::bytea,?,case when ? then statement_timestamp() end)
                on conflict(tenant_id,game_instance_id,region_id) do update
                  set (region_epoch,tick_id,batch_id,executor_fence,owner_count,member_count,world_count,world_manifest,
                       world_digest,entity_count,entity_manifest,entity_digest,sealed_at,attempts,last_attempt_at,finished_at,retry_state,
                       health_plan,health_allocation,health_receipt)=
                      (excluded.region_epoch,excluded.tick_id,excluded.batch_id,excluded.executor_fence,excluded.owner_count,
                       excluded.member_count,excluded.world_count,excluded.world_manifest,excluded.world_digest,
                       excluded.entity_count,excluded.entity_manifest,excluded.entity_digest,excluded.sealed_at,excluded.attempts,
                       excluded.last_attempt_at,null,null,null,null,null)
                  where gs_command_batch.finished_at is not null
                """,
                scope.getTenantId(),
                scope.getGameInstanceId(),
                scope.getRegionId(),
                writer.getRegionEpoch(),
                turn.getTickId(),
                id,
                writer.getExecutorFence(),
                writer.getOwnerCount(),
                included.size(),
                world.getMembersCount(),
                subset.map(MoveBatchContract::manifest).orElse(null),
                subset.map(b -> HexFormat.of().parseHex(b.getDigest().substring(7))).orElse(null),
                entity.getMembersCount(),
                items.map(ItemBatchContract::manifest).orElse(null),
                items.map(b -> HexFormat.of().parseHex(b.getDigest().substring(7))).orElse(null),
                subset.isPresent() || items.isPresent() ? 1 : 0,
                subset.isPresent() || items.isPresent())
            == 1);

    require(
        tx.execute(
                """
                with sealed as (
                  update gs_region_command c set state='IN_BATCH',batch_id=?::uuid,ordinal=m.ordinal,
                    plan_cost=m.cost,step_delay_ms=m.delay,effect_id=m.effect,speech=m.speech,
                    action_plan=decode(m.action,'base64'),
                    plan_ordinal=case when m.effect is not null then 0 end,plan_refusal=m.refusal
                  from jsonb_to_recordset(?::jsonb) as m(command_id uuid,revision bigint,ordinal int,cost int,
                      delay bigint,effect uuid,refusal text,speech boolean,action text)
                  where (c.tenant_id,c.game_instance_id,c.region_id,c.region_epoch)=(?::uuid,?::uuid,?::uuid,?)
                    and c.command_id=m.command_id and c.command_revision=m.revision and c.state='WAITING'
                  returning c.*
                )
                update gs_command_actor a set last_served_tick=?,deficit=1-s.plan_cost::bigint
                  from sealed s where (a.tenant_id,a.game_instance_id,a.namespace_id,a.actor_id)
                  =(s.tenant_id,s.game_instance_id,s.namespace_id,s.actor_id)
                """,
                id,
                json(members),
                scope.getTenantId(),
                scope.getGameInstanceId(),
                scope.getRegionId(),
                writer.getRegionEpoch(),
                turn.getTickId())
            == members.size());
    require(
        tx.execute(
                "update gs_command_region set open_batch_id=?::uuid where " + REGION,
                id,
                scope.getTenantId(),
                scope.getGameInstanceId(),
                scope.getRegionId())
            == 1);
    return candidate;
  }

  private record Open(
      Sealed batch, List<Record> rows, Map<String, Address> listeners, boolean healthReady) {}

  static Optional<Sealed> recover(DSLContext tx, Record region) {
    return region.get("open_batch_id") == null
        ? Optional.empty()
        : Optional.of(read(tx, region).batch());
  }

  private static Open read(DSLContext tx, Record region) {
    var id = text(region, "open_batch_id");
    var header =
        tx.fetchSingle(
            "select * from gs_command_batch where batch_id=?::uuid and finished_at is null", id);
    var turn =
        CommandTurn.newBuilder()
            .setOwner(owner(header))
            .setTickId(number(header, "tick_id"))
            .build();
    var rows =
        tx.fetch("select * from gs_region_command where batch_id=?::uuid order by ordinal", id);
    require(
        rows.size() == number(header, "member_count")
            && region(header).equals(region(region))
            && number(header, "region_epoch") == number(region, "region_epoch")
            && turn.getTickId() == number(region, "last_tick") + 1);
    Optional<MoveBatch> world = Optional.empty();
    if (header.get("world_manifest") != null) {
      var moves =
          MoveManifest.read(
              header.get("world_manifest", byte[].class), header.get("world_digest", byte[].class));
      require(moves.getBatchId().equals(id) && moves.getTurn().equals(turn));
      world = Optional.of(moves);
    }
    var entity = ItemBatch.newBuilder().setTurn(turn).setBatchId(id);
    var plans = new ArrayList<MovePlan>();
    var listeners = new HashMap<String, Address>();
    int sent = 0;
    for (var row : rows) {
      int ordinal = plans.size();
      require(number(row, "ordinal") == ordinal);
      if (row.get("action_plan") != null) {
        var stored = RegionAudience.decode(row, listeners);
        var picked = move(row, stored.getMove().getPlace());
        var action = stored.toBuilder().setMove(picked).build();
        require(
            action.getCost() == number(row, "plan_cost")
                && action.hasSpeech() == row.get("speech", Boolean.class)
                && java.util.Objects.equals(
                    action.hasRefusalReason() ? action.getRefusalReason() : null,
                    text(row, "plan_refusal")));
        if (action.hasItem())
          entity.addMembers(
              SealedItem.newBuilder()
                  .setOrdinal(ordinal)
                  .setMove(picked)
                  .setMutation(action.getItem())
                  .setEffectId(text(row, "effect_id")));
        plans.add(action);
        continue;
      }
      var move = move(row);
      var plan =
          MovePlan.newBuilder()
              .setMove(move)
              .setCost(row.get("plan_cost", Integer.class))
              .setStepDelayMs(number(row, "step_delay_ms"));
      if (row.get("plan_refusal") != null) plan.setRefusalReason(text(row, "plan_refusal"));
      else {
        var member = world.orElseThrow().getMembers(sent++);
        require(
            member.getOrdinal() == ordinal
                && member.getMove().equals(move)
                && member.getEffectId().equals(text(row, "effect_id")));
        plan.setRoute(member.getRoute());
      }
      plans.add(plan.build());
    }
    require(
        sent == number(header, "world_count")
            && sent == world.map(MoveBatch::getMembersCount).orElse(0));
    require(entity.getMembersCount() == number(header, "entity_count"));
    Optional<ItemBatch> items = Optional.empty();
    if (entity.getMembersCount() > 0) {
      var part =
          entity
              .setDigest(
                  "sha256:" + HexFormat.of().formatHex(header.get("entity_digest", byte[].class)))
              .build();
      require(
          ItemBatchContract.valid(part)
              && Arrays.equals(
                  ItemBatchContract.manifest(part), header.get("entity_manifest", byte[].class)));
      items = Optional.of(part);
    }
    return new Open(
        new Sealed(id, turn, plans, world, items),
        rows,
        listeners,
        RegionHealthJournal.ready(header));
  }

  static List<Outcome> finish(
      DSLContext tx,
      RegionOwner writer,
      Sealed batch,
      Optional<MoveBatchAnswers> answers,
      Optional<ItemBatchAnswers> items) {
    var region = lockForWork(tx, writer.getRegion());
    var scope = writer.getRegion();
    require(batch.turn().getOwner().getRegion().equals(scope));
    var openId = Optional.ofNullable(text(region, "open_batch_id"));
    var progress = new Progress(owner(region), number(region, "last_tick"), openId);
    long tick = batch.turn().getTickId();
    if (!openId.filter(batch.id()::equals).isPresent()) {
      var history =
          tx.fetch(
              """
              select * from gs_command_history where tenant_id=?::uuid and game_instance_id=?::uuid
                and region_id=?::uuid and region_epoch=? and tick_id=? and batch_id=?::uuid order by ordinal
              """,
              scope.getTenantId(),
              scope.getGameInstanceId(),
              scope.getRegionId(),
              batch.turn().getOwner().getRegionEpoch(),
              tick,
              batch.id());
      var members =
          history.map(
              r -> new FinishedMember(r.get("ordinal", Integer.class), text(r, "command_id")));
      require(BatchTransitions.completeHistory(batch, members));
      return history.map(r ->
          new Outcome(
              text(r, "command_id"),
              State.valueOf(text(r, "state")),
              r.get("reason") == null ? "" : text(r, "reason"),
              Optional.ofNullable(r.get("result_version", Long.class))));
    }
    require(
        List.of("ACTIVE", "SETTLING", "CLOSING").contains(text(region, "state"))
            && BatchTransitions.finish(progress, writer, batch, false, answers, items)
                == BatchTransitions.Finish.COMMIT);
    // A step saved during this finish must be paced or dropped by it, so wait for its intake first.
    lockSessionsAndActors(
        tx, scope, batch.plans().stream().map(p -> new ActorKey(p.getMove())).toList());
    var open = read(tx, region);
    require(open.batch().equals(batch) && open.healthReady());
    var ends = new ArrayList<End>();
    var outcomes = new ArrayList<Outcome>();
    var examinations = new HashMap<String, String>();
    var steps = new ArrayList<Step>();
    int sent = 0;
    int itemIndex = 0;
    for (var row : open.rows()) {
      var plan = batch.plans().get(outcomes.size());
      State state = State.REFUSED;
      String reason = plan.getRefusalReason();
      Long version = null;
      Long room = null;
      if (plan.hasRoute()) {
        var answer = answers.orElseThrow().getAnswers(sent++);
        if (answer.hasAppliedVersion()) {
          state = State.APPLIED;
          version = answer.getAppliedVersion();
          room = plan.getRoute().getToRoomInstanceId();
        } else if (answer.hasNever()) state = State.NEVER;
        else reason = answer.getRefusedReason();
      }
      if (plan.hasSpeech()) state = State.APPLIED;
      if (plan.hasItem()) {
        var answer = items.orElseThrow().getAnswers(itemIndex++);
        if (answer.hasApplied()) state = State.APPLIED;
        else if (answer.hasExamination()) {
          state = State.APPLIED;
          examinations.put(plan.getMove().getCommandId(), answer.getExamination());
        } else if (answer.hasNever()) state = State.NEVER;
        else reason = answer.getRefusedReason();
      }
      long broken = 0;
      if (row.get("is_step", Boolean.class)) {
        require(state != State.APPLIED || version != null);
        if (state != State.APPLIED) broken = number(row, "path_number");
        boolean stale = plan.hasRoute() && "STALE_ROUTE".equals(reason);
        long next =
            state == State.APPLIED
                ? CommandTransitions.firstStepTick(
                    tick + 1,
                    Optional.of(tick),
                    plan.getStepDelayMs(),
                    region.get("tick_interval_ms", Integer.class))
                : 0;
        steps.add(
            new Step(
                text(row, "namespace_id"),
                text(row, "actor_id"),
                broken,
                next,
                room,
                stale ? Long.valueOf(plan.getRoute().getFromLocationVersion()) : version,
                stale || version != null ? plan.getRoute().getLifecycleEpoch() : null,
                stale));
      }
      var command = plan.getMove().getCommandId();
      ends.add(
          new End(
              scope.getTenantId(),
              scope.getGameInstanceId(),
              command,
              batch.id(),
              state,
              reason.isEmpty() ? null : reason,
              version,
              room,
              broken));
      outcomes.add(new Outcome(command, state, reason, Optional.ofNullable(version)));
    }
    var lines = RegionAudience.lines(tx, batch, outcomes, open.listeners(), examinations);
    if (!steps.isEmpty()) adjustSteps(tx, writer, tick, steps, ends);
    CommandCompletion.archive(tx, ends, tick, true, List.of(), lines);
    require(
        tx.execute(
                "update gs_command_batch set"
                    + " finished_at=statement_timestamp(),world_manifest=null,entity_manifest=null"
                    + " where batch_id=?::uuid",
                batch.id())
            == 1);
    require(
        tx.execute(
                """
                update gs_command_region set open_batch_id=null,last_finished_batch_id=?::uuid,last_tick=?,last_batch_tick=?,
                  world_work_tick=case when ? then ? else world_work_tick end,
                  entity_work_tick=case when ? then ? else entity_work_tick end where open_batch_id=?::uuid
                """,
                batch.id(),
                tick,
                tick,
                batch.world().isPresent(),
                tick,
                batch.entity().isPresent(),
                tick,
                batch.id())
            == 1);
    return List.copyOf(outcomes);
  }

  /** The version and epoch belong to the new place, or to the refused route when stale. */
  private record Step(
      String namespace_id,
      String actor_id,
      long broken,
      long next_tick,
      Long room,
      Long version,
      Long epoch,
      boolean stale) {}

  private static void adjustSteps(
      DSLContext tx, RegionOwner writer, long tick, List<Step> steps, List<End> ends) {
    var scope = writer.getRegion();
    for (var row :
        tx.fetch(
            """
            -- Join on the world's columns. As constants they invite a scan of the whole world.
            with steps as materialized (select ?::uuid as tenant_id,?::uuid as game_instance_id,s.*
              from jsonb_to_recordset(?::jsonb) as s(namespace_id uuid,actor_id uuid,
                broken bigint,next_tick bigint,room bigint,version bigint,epoch bigint,stale boolean)), changed as (
              update gs_command_actor a set broken_path=greatest(a.broken_path,s.broken),
                last_step_tick=case when s.broken=0 then ? else a.last_step_tick end,
                next_step_tick=case when s.broken=0 then s.next_tick else a.next_step_tick end,
                -- PLAY can confirm a newer place while a batch is open. A late refusal says nothing about it.
                place_stale=case when s.stale then a.place_stale or a.room_instance_id is null
                    or (s.epoch,s.version)>=(a.lifecycle_epoch,a.location_version)
                  when s.room is not null then false else a.place_stale end,
                (room_instance_id,location_version,lifecycle_epoch)=(
                  select s.room,s.version,s.epoch where s.room is not null and
                    (a.room_instance_id is null or (s.epoch,s.version)>(a.lifecycle_epoch,a.location_version))
                  union all select a.room_instance_id,a.location_version,a.lifecycle_epoch
                    where s.room is null or (s.epoch,s.version)<=(a.lifecycle_epoch,a.location_version))
              from steps s where (a.tenant_id,a.game_instance_id,a.namespace_id,a.actor_id)
                 =(s.tenant_id,s.game_instance_id,s.namespace_id,s.actor_id)
              returning a.tenant_id,a.game_instance_id,a.region_id,a.region_epoch,a.namespace_id,a.actor_id,
                s.broken,a.next_step_tick
            ), paced as (
              update gs_region_command c set first_tick=greatest(c.due_tick_id,a.next_step_tick),
                command_revision=c.command_revision+1
              from changed a cross join lateral {steps} found
              where c.ctid=found.place and found.is_step and a.broken=0
            )
            select c.*,a.broken from changed a cross join lateral {waiting} c
              where a.broken>0 and c.path_number<=a.broken
            """
                .replace("{steps}", CommandSql.waitingPlaceWork("w.ctid as place,w.is_step", "a"))
                .replace("{waiting}", CommandSql.waitingPlaceWork("*", "a")),
            scope.getTenantId(),
            scope.getGameInstanceId(),
            json(steps),
            tick)) {
      ends.add(End.drop(row, State.NOT_APPLIED, "EARLIER_STEP_FAILED", number(row, "broken")));
    }
  }
}
