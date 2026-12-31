package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.gamesession.region.CommandSql.*;

import com.google.protobuf.ByteString;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.firedevops.firemud.common.command.CommandIntake;
import net.firedevops.firemud.common.command.CommandIntake.Admission;
import net.firedevops.firemud.common.command.CommandIntake.Binding;
import net.firedevops.firemud.common.command.CommandIntake.IdWindow;
import net.firedevops.firemud.common.command.CommandIntake.Locked;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.gamesession.region.CommandCompletion.End;
import net.firedevops.firemud.gamesession.region.RegionIntake.Input;
import net.firedevops.firemud.gamesession.region.RegionIntake.Kind;
import net.firedevops.firemud.gamesession.region.RegionIntake.Outcome;
import net.firedevops.firemud.gamesession.region.RegionIntake.Reply;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import org.jooq.DSLContext;
import org.jooq.Record;

/** One transaction per intake flush, with no SQL in the per-command decision loop. */
final class CommandAdmission {
  private CommandAdmission() {}

  private record Key(
      String tenant_id,
      String game_instance_id,
      String region_id,
      String namespace_id,
      String actor_id,
      String command_id) {
    Key(ForwardedCommand c) {
      this(
          c.getPlayer().getTenantId(),
          c.getPlayer().getGameInstanceId(),
          c.getExpectedOwner().getRegion().getRegionId(),
          c.getPlayer().getPlayableStateNamespaceId(),
          c.getPlayer().getCharacterId(),
          uuid(c.getCommandId()) ? c.getCommandId() : null);
    }
  }

  private record Actor(String tenant, String instance, String namespace, String actor) {
    Actor(PlayerExecutionContext p) {
      this(
          p.getTenantId(),
          p.getGameInstanceId(),
          p.getPlayableStateNamespaceId(),
          p.getCharacterId());
    }

    Actor(Record row) {
      this(
          text(row, "tenant_id"),
          text(row, "game_instance_id"),
          text(row, "namespace_id"),
          text(row, "actor_id"));
    }
  }

  private record Id(String tenant, String instance, String command) {
    Id(ForwardedCommand c) {
      this(c.getPlayer().getTenantId(), c.getPlayer().getGameInstanceId(), c.getCommandId());
    }

    Id(Record r) {
      this(text(r, "tenant_id"), text(r, "game_instance_id"), text(r, "command_id"));
    }
  }

  private record Known(Binding binding, Outcome outcome) {}

  private record Waiting(Id id, String group, long path, boolean place) {}

  private record Insert(
      Key key,
      String subject,
      String session,
      String scope,
      String realm,
      String generation,
      String server,
      long front,
      long sequence,
      long path,
      long epoch,
      long actor_order,
      long due,
      long first_tick,
      String request,
      int priority,
      int cost,
      boolean place,
      boolean step,
      String group_key) {}

  private record Update(
      Actor key, long sequence, long actor_order, long path, long broken, int used) {}

  private static final String KEYS =
      """
      with keys as (select distinct * from jsonb_to_recordset(?::jsonb)
        as k(tenant_id uuid,game_instance_id uuid,region_id uuid,namespace_id uuid,actor_id uuid,command_id uuid))
      """;
  /** In the lock order. Look each actor up by key, as {@link CommandSql#lockActors} does. */
  private static final String ACTORS =
      """
      , actors as (select distinct tenant_id,game_instance_id,namespace_id,actor_id from keys
        order by tenant_id,game_instance_id,namespace_id,actor_id)
      """;

  private static final class Slot {
    final Record session;
    final Record actor;
    final List<Waiting> waiting = new ArrayList<>();
    long settled;
    long order;
    long path;
    long broken;
    int used;

    Slot(Record session, Record actor) {
      this.session = session;
      this.actor = actor;
      settled = number(actor, "last_settled_sequence");
      order = number(actor, "last_actor_order");
      path = number(actor, "last_path");
      broken = number(actor, "broken_path");
      used = session.get("places_used", Integer.class);
    }

    Reply decide(
        Input input,
        Record region,
        IdWindow window,
        Map<Id, Known> known,
        List<Insert> inserts,
        List<End> ends) {
      var c = input.command();
      var id = new Id(c);
      var p = c.getPlayer();
      boolean served =
          p.getSessionId().equals(text(session, "session_id"))
              && p.getAccountId().equals(text(session, "subject_id"))
              && c.getBindingGeneration().equals(text(session, "binding_generation"))
              && session.get("end_reason") == null;
      var replaced =
          waiting.stream()
              .filter(w ->
                  (input.groupKey() != null && input.groupKey().equals(w.group()))
                      || (input.kind() == Kind.STEP_BACK
                          && w.place()
                          && w.path() < c.getPathNumber()))
              .toList();
      var locked =
          new Locked(
              owner(region),
              Optional.ofNullable(text(actor, "open_binding_generation")),
              number(session, "front_end_generation"),
              settled,
              served,
              session.get("capacity", Integer.class) - used + replaced.size(),
              broken);
      var current = Optional.ofNullable(known.get(id));
      var binding = current.map(Known::binding);
      var decision = CommandIntake.admission(window, c, input.place(), binding, locked);
      if (decision == Admission.REPEATED) {
        var answer = CommandIntake.repeatedAnswer(window, c, binding, locked);
        return new Reply(
            decision,
            answer == CommandIntake.RepeatAnswer.RETURN_EXISTING
                ? current.map(Known::outcome)
                : Optional.empty(),
            answer.name(),
            broken);
      }
      if (!decision.settlesSequence()) return rejected(decision);
      settled = c.getSessionSequence();
      path = Math.max(path, c.getPathNumber());
      if (decision == Admission.ACCEPT) {
        if (input.kind() == Kind.STEP_BACK)
          broken = CommandTransitions.recordBreak(broken, c.getPathNumber() - 1);
        for (var w : replaced)
          drop(
              w,
              input.kind() == Kind.STEP_BACK ? "STEP_BACK" : "REPLACED",
              ends,
              input.kind() == Kind.STEP_BACK ? broken : 0,
              known);
        long next = number(region, "last_tick") + 1;
        boolean step = input.kind() == Kind.STEP;
        long due = Math.max(next, input.dueTick());
        // Only the previous successful plan can set the actor's pace.
        Long nextStep = actor.get("next_step_tick", Long.class);
        long first = step && nextStep != null ? Math.max(due, nextStep) : due;
        var request = c.getNormalizedRequest();
        inserts.add(
            new Insert(
                new Key(c),
                p.getAccountId(),
                p.getSessionId(),
                p.getPlayableStateScope(),
                p.getRealmId().isEmpty() ? null : p.getRealmId(),
                c.getBindingGeneration(),
                text(session, "connection_server"),
                c.getFrontEndGeneration(),
                settled,
                c.getPathNumber(),
                number(region, "region_epoch"),
                ++order,
                due,
                first,
                Base64.getEncoder().encodeToString(request.toByteArray()),
                input.priority(),
                input.cost(),
                input.place(),
                step,
                input.groupKey()));
        used++;
        waiting.add(new Waiting(id, input.groupKey(), c.getPathNumber(), input.place()));
        var outcome = new Outcome(State.WAITING, "", Optional.empty(), first);
        known.put(id, new Known(Binding.of(c), outcome));
        return new Reply(decision, Optional.of(outcome), "", broken);
      }
      if (decision.breaksPath(input.place())) {
        broken = CommandTransitions.recordBreak(broken, c.getPathNumber());
        if (input.kind() != Kind.STEP_BACK && decision != Admission.EARLIER_STEP_FAILED) {
          for (var w : List.copyOf(waiting))
            if (w.place() && w.path() <= c.getPathNumber())
              drop(w, "EARLIER_STEP_FAILED", ends, broken, known);
        }
      }
      return new Reply(
          decision,
          decision == Admission.RETURN_EXISTING ? current.map(Known::outcome) : Optional.empty(),
          decision.name(),
          broken);
    }

    void drop(Waiting w, String reason, List<End> ends, long failedPath, Map<Id, Known> known) {
      waiting.remove(w);
      used--;
      var id = w.id();
      known.computeIfPresent(
          id,
          (ignored, k) ->
              new Known(k.binding(), new Outcome(State.NOT_APPLIED, reason, Optional.empty(), -1)));
      ends.add(
          new End(
              id.tenant(),
              id.instance(),
              id.command(),
              null,
              State.NOT_APPLIED,
              reason,
              null,
              null,
              failedPath));
    }
  }

  private static Reply rejected(Admission decision) {
    return new Reply(decision, Optional.empty(), decision.name(), 0);
  }

  static List<Optional<Reply>> save(DSLContext tx, List<Input> inputs, Duration allowance) {
    String keys = json(inputs.stream().map(i -> new Key(i.command())).toList());
    var regions = new HashMap<CommandRegion, Record>();
    // Shut out an owner change but never a tick. The tick may still advance, so last_tick is
    // only a lower bound here. Seal takes the open tick and never one that already closed.
    for (var r :
        tx.fetch(
            KEYS
                + """
                select r.* from gs_command_region r join
                 (select distinct tenant_id,game_instance_id,region_id from keys) k using(tenant_id,game_instance_id,region_id)
                where r.state='ACTIVE'
                order by tenant_id,game_instance_id,region_id for key share of r skip locked
                """,
            keys)) regions.put(region(r), r);
    // A region that is not active is only read, so the owner installing or settling it never waits
    // for typing. One that is active but skipped has an owner change under way and is retried.
    if (!inputs.stream()
        .allMatch(i -> regions.containsKey(i.command().getExpectedOwner().getRegion())))
      for (var r :
          tx.fetch(
              KEYS
                  + """
                  select r.* from gs_command_region r join
                   (select distinct tenant_id,game_instance_id,region_id from keys) k using(tenant_id,game_instance_id,region_id)
                  where r.state<>'ACTIVE'
                  """,
              keys)) regions.putIfAbsent(region(r), r);
    var active =
        inputs.stream()
            .map(Input::command)
            .filter(c -> {
              var r = regions.get(c.getExpectedOwner().getRegion());
              return r != null
                  && "ACTIVE".equals(text(r, "state"))
                  && owner(r).equals(c.getExpectedOwner());
            })
            .map(Key::new)
            .toList();
    if (active.isEmpty())
      return inputs.stream()
          .map(i ->
              regions.containsKey(i.command().getExpectedOwner().getRegion())
                  ? Optional.of(rejected(Admission.NOT_OWNER))
                  : Optional.<Reply>empty())
          .toList();
    keys = json(active);
    var sessions = new HashMap<Actor, Record>();
    for (var s :
        tx.fetch(
            KEYS
                + ACTORS
                + """
                select s.* from actors k cross join lateral (select * from gs_command_session t
                  where (t.tenant_id,t.game_instance_id,t.namespace_id,t.actor_id)
                    =(k.tenant_id,k.game_instance_id,k.namespace_id,k.actor_id) offset 0 for update) s
                """,
            keys)) sessions.put(new Actor(s), s);
    var slots = new LinkedHashMap<Actor, Slot>();
    for (var a :
        tx.fetch(
            KEYS
                + ACTORS
                + """
                select a.* from actors k cross join lateral (select * from gs_command_actor t
                  where (t.tenant_id,t.game_instance_id,t.namespace_id,t.actor_id)
                    =(k.tenant_id,k.game_instance_id,k.namespace_id,k.actor_id) offset 0 for update) a
                """,
            keys)) {
      var key = new Actor(a);
      if (sessions.containsKey(key)) slots.put(key, new Slot(sessions.get(key), a));
    }
    // Different actors can claim the same scoped ID. A working-table unique key alone
    // cannot arbitrate a command accepted and replaced into history in a single flush.
    // Use a deterministic lock order and take a fresh snapshot for the two-table lookup.
    tx.fetch(
        KEYS
            + """
            select pg_advisory_xact_lock(scope_key,id_key) from (
              select distinct hashtext(tenant_id::text||game_instance_id::text) as scope_key,
                hashtext(command_id::text) as id_key from keys where command_id is not null
              order by 1,2
            ) ids
            """,
        keys);
    var window = window(tx, allowance);
    var known = known(tx, keys);
    for (var r :
        tx.fetch(
            KEYS
                + ACTORS
                + """
                select c.* from actors k cross join lateral (select * from gs_command_actor t
                  where (t.tenant_id,t.game_instance_id,t.namespace_id,t.actor_id)
                    =(k.tenant_id,k.game_instance_id,k.namespace_id,k.actor_id) offset 0) a
                cross join lateral (
                  select * from gs_region_command w
                  where (w.tenant_id,w.game_instance_id,w.region_id,w.region_epoch,w.namespace_id,w.actor_id)
                      =(a.tenant_id,a.game_instance_id,a.region_id,a.region_epoch,a.namespace_id,a.actor_id)
                    and w.state='WAITING' and w.depends_on_place
                  union all
                  select * from gs_region_command w
                  where (w.tenant_id,w.game_instance_id,w.region_id,w.region_epoch,w.namespace_id,w.actor_id)
                      =(a.tenant_id,a.game_instance_id,a.region_id,a.region_epoch,a.namespace_id,a.actor_id)
                    and w.state='WAITING' and not w.depends_on_place
                  offset 0) c
                where c.session_id is not null
                """,
            keys)) {
      var slot = slots.get(new Actor(r));
      if (slot != null)
        slot.waiting.add(
            new Waiting(
                new Id(r),
                text(r, "group_key"),
                number(r, "path_number"),
                r.get("depends_on_place", Boolean.class)));
    }
    var replies = new ArrayList<Optional<Reply>>();
    var inserts = new ArrayList<Insert>();
    var ends = new ArrayList<End>();
    for (var input : inputs) {
      var c = input.command();
      var scope = c.getExpectedOwner().getRegion();
      var r = regions.get(scope);
      var slot = slots.get(new Actor(c.getPlayer()));
      if (r == null) replies.add(Optional.empty());
      else if (!owner(r).equals(c.getExpectedOwner()) || !"ACTIVE".equals(text(r, "state")))
        replies.add(Optional.of(rejected(Admission.NOT_OWNER)));
      else if (slot == null
          || !region(slot.actor).equals(scope)
          || number(slot.actor, "region_epoch") != number(r, "region_epoch"))
        replies.add(Optional.of(rejected(Admission.STALE_BINDING)));
      else replies.add(Optional.of(slot.decide(input, r, window, known, inserts, ends)));
    }
    var updates = new ArrayList<Update>();
    slots.forEach((key, s) -> {
      if (s.settled != number(s.actor, "last_settled_sequence"))
        updates.add(new Update(key, s.settled, s.order, s.path, s.broken, s.used));
    });
    write(tx, inserts, updates);
    var breaks =
        slots.values().stream()
            .filter(s -> s.broken > number(s.actor, "broken_path"))
            .map(s -> new CommandCompletion.BrokenActor(s.actor))
            .toList();
    CommandCompletion.archive(tx, ends, null, false, breaks);
    return List.copyOf(replies);
  }

  private static void verifyPieces(DSLContext tx, List<Insert> inserts) {
    var pieces =
        inserts.stream()
            .map(i ->
                java.util.UUID.fromString(i.key().command_id()).getMostSignificantBits() >>> 16)
            .map(ms -> "gs_history_" + (ms - ms % CommandHistory.PIECE_MS))
            .distinct()
            .toList();
    int actual =
        tx.fetchSingle(
                """
                select count(*) from pg_inherits i join pg_class c on c.oid=i.inhrelid
                join jsonb_array_elements_text(?::jsonb) p(name) on p.name=c.relname
                where i.inhparent='gs_command_history'::regclass and not i.inhdetachpending
                """,
                json(pieces))
            .get(0, Integer.class);
    if (actual != pieces.size())
      throw new IllegalStateException("Command history partition missing");
  }

  private static void write(DSLContext tx, List<Insert> inserts, List<Update> updates) {
    if (!inserts.isEmpty()) {
      verifyPieces(tx, inserts);
      require(
          tx.execute(
                  """
                  insert into gs_region_command(tenant_id,game_instance_id,region_id,namespace_id,actor_id,command_id,
                    subject_id,session_id,playable_state_scope,realm_id,binding_generation,connection_server,
                    front_end_generation,session_sequence,path_number,region_epoch,actor_order,due_tick_id,first_tick,
                    normalized_request,content_fingerprint,priority,cost,depends_on_place,is_step,group_key,
                    command_revision,source_kind,lane,state,accepted_at)
                  select k.tenant_id,k.game_instance_id,k.region_id,k.namespace_id,k.actor_id,k.command_id,
                    i.subject,i.session,i.scope,i.realm,i.generation,i.server,i.front,i.sequence,i.path,i.epoch,
                    i.actor_order,i.due,i.first_tick,decode(i.request,'base64'),sha256(decode(i.request,'base64')),
                    i.priority,i.cost,i.place,i.step,i.group_key,1,'PLAYER','ACTION','WAITING',statement_timestamp()
                  from jsonb_to_recordset(?::jsonb) as i(key jsonb,subject uuid,session uuid,scope text,realm uuid,
                    generation numeric,server text,front bigint,sequence bigint,path bigint,epoch bigint,actor_order bigint,
                    due bigint,first_tick bigint,request text,priority int,cost int,place boolean,step boolean,group_key text)
                  cross join lateral jsonb_to_record(i.key) as k(tenant_id uuid,game_instance_id uuid,region_id uuid,
                    namespace_id uuid,actor_id uuid,command_id uuid)
                  """,
                  json(inserts))
              == inserts.size());
    }
    if (!updates.isEmpty())
      require(
          tx.execute(
                  """
                  with changes as (
                    select k.*,i.* from jsonb_to_recordset(?::jsonb) as i(key jsonb,sequence bigint,actor_order bigint,
                        path bigint,broken bigint,used int)
                    cross join lateral jsonb_to_record(i.key) as k(tenant uuid,instance uuid,namespace uuid,actor uuid)
                  ), seats as (
                    -- Both rows are locked above, so their positions cannot change under us.
                    update gs_command_session s set places_used=u.used from changes u
                      cross join lateral (select t.ctid as place from gs_command_session t
                        where (t.tenant_id,t.game_instance_id,t.namespace_id,t.actor_id)
                          =(u.tenant,u.instance,u.namespace,u.actor) offset 0) found
                    where s.ctid=found.place
                  )
                  update gs_command_actor a set last_settled_sequence=u.sequence,last_actor_order=u.actor_order,
                    last_path=u.path,broken_path=greatest(a.broken_path,u.broken)
                  from changes u cross join lateral (select t.ctid as place from gs_command_actor t
                      where (t.tenant_id,t.game_instance_id,t.namespace_id,t.actor_id)
                        =(u.tenant,u.instance,u.namespace,u.actor) offset 0) found
                  where a.ctid=found.place
                  """,
                  json(updates))
              == updates.size());
  }

  private static IdWindow window(DSLContext tx, Duration allowance) {
    var cutoff =
        tx.fetchSingle(
            "select clock_timestamp() as db_now,refuse_before from gs_command_cutoff where"
                + " singleton for share");
    return new IdWindow(
        cutoff.get("db_now", OffsetDateTime.class).toInstant(),
        cutoff.get("refuse_before", OffsetDateTime.class).toInstant(),
        allowance);
  }

  private static Map<Id, Known> known(DSLContext tx, String keys) {
    var known = new HashMap<Id, Known>();
    for (var r :
        tx.fetch(
            KEYS
                + ACTORS
                + """
                , ids as (select distinct tenant_id,game_instance_id,command_id from keys)
                select c.tenant_id,c.game_instance_id,c.command_id,c.subject_id,c.actor_id,c.content_fingerprint,c.state,
                  null::text as reason,null::bigint as result_version,c.first_tick from gs_region_command c join ids
                  using(tenant_id,game_instance_id,command_id)
                union all
                select h.tenant_id,h.game_instance_id,h.command_id,h.subject_id,h.actor_id,h.content_fingerprint,h.state,
                  h.reason,h.result_version,-1 from gs_command_history h join ids using(tenant_id,game_instance_id,command_id)
                """,
            keys)) {
      var binding =
          new Binding(
              text(r, "subject_id"),
              text(r, "actor_id"),
              ByteString.copyFrom(r.get("content_fingerprint", byte[].class)));
      require(
          known.put(
                  new Id(r),
                  new Known(
                      binding,
                      new Outcome(
                          State.valueOf(text(r, "state")),
                          text(r, "reason"),
                          Optional.ofNullable(r.get("result_version", Long.class)),
                          number(r, "first_tick"))))
              == null);
    }
    return known;
  }

  /** This read cannot settle a lost group. Only the locked sequence can prove a refusal. */
  static RegionIntake.Status status(DSLContext tx, ForwardedCommand c, Duration allowance) {
    if (!CommandIntake.validLookup(c))
      return new RegionIntake.Status(Optional.empty(), "REFUSED_ID");
    var window = window(tx, allowance);
    var existing = known(tx, json(List.of(new Key(c)))).get(new Id(c));
    if (existing != null) {
      // A clock rollback can put a saved ID beyond the current future allowance.
      if (!existing.binding().equals(Binding.of(c)))
        return new RegionIntake.Status(Optional.empty(), "REFUSED_ID");
      return new RegionIntake.Status(Optional.of(existing.outcome()), "");
    }
    if (window.pastCutoff(c.getCommandId()))
      return new RegionIntake.Status(Optional.empty(), "EXPIRED_UNKNOWN");
    return new RegionIntake.Status(
        Optional.empty(), window.accepts(c.getCommandId()) ? "UNKNOWN" : "REFUSED_ID");
  }
}
