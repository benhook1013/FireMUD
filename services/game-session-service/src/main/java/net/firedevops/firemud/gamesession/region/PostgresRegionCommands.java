package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.gamesession.region.CommandSql.*;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.Disposition;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.region.CommandCompletion.End;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import org.jooq.DSLContext;
import org.jooq.Record;

/** Construct a separate instance with the reserved connection pool for Recovery. */
public final class PostgresRegionCommands
    implements RegionCommands, RegionCommands.Recovery, RegionIntake.Store {
  private final DSLContext db;
  private final String server;
  private final Supplier<Collection<Target>> assigned;
  private final Duration futureAllowance;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Injected service connection pool and assignment provider")
  public PostgresRegionCommands(
      DSLContext db,
      String server,
      Supplier<Collection<Target>> assigned,
      Duration futureAllowance) {
    if (server.isBlank() || futureAllowance.isNegative())
      throw new IllegalArgumentException("Invalid region configuration");
    this.db = db;
    this.server = server;
    this.assigned = assigned;
    this.futureAllowance = futureAllowance;
  }

  @Override
  public List<Optional<RegionIntake.Reply>> save(List<RegionIntake.Input> inputs) {
    return transaction(db, tx -> CommandAdmission.save(tx, inputs, futureAllowance));
  }

  /** Caller supplies the authenticated subject and actor, independent of current routing. */
  public RegionIntake.Status status(RegionIntake.Input input) {
    return transaction(db, tx -> CommandAdmission.status(tx, input.command(), futureAllowance));
  }

  @Override
  public Map<CommandTurn, PlanMovesRequest> pickOrAdvance(List<CommandTurn> due, Budget budget) {
    return RegionSelection.pick(db, due, budget);
  }

  @Override
  public Optional<Sealed> seal(PlanMovesRequest picked, PlanMovesResponse planned) {
    return transaction(db, tx -> RegionBatch.seal(tx, picked, planned));
  }

  @Override
  public List<Outcome> finish(
      RegionOwner writer, Sealed batch, Optional<MoveBatchAnswers> answers) {
    return transaction(db, tx -> RegionBatch.finish(tx, writer, batch, answers, Optional.empty()));
  }

  @Override
  public List<Outcome> finishItems(
      RegionOwner writer,
      Sealed batch,
      Optional<MoveBatchAnswers> answers,
      ItemBatchAnswers items) {
    return transaction(
        db, tx -> RegionBatch.finish(tx, writer, batch, answers, Optional.of(items)));
  }

  @Override
  public void entityReady(RegionOwner owner) {
    transaction(
        db,
        tx -> {
          var row = lockForWork(tx, owner);
          require("ACTIVE".equals(text(row, "state")));
          var scope = owner.getRegion();
          return tx.execute(
              "update gs_command_region set entity_ready=true where " + REGION,
              scope.getTenantId(),
              scope.getGameInstanceId(),
              scope.getRegionId());
        });
  }

  @Override
  public Collection<Target> targets() {
    var targets = List.copyOf(assigned.get());
    if (targets.isEmpty()) return List.of();
    return transaction(
        db,
        tx -> {
          var installed = new HashMap<CommandRegion, Record>();
          for (var r : tx.fetch("select * from gs_command_region")) installed.put(region(r), r);
          var result = new ArrayList<Target>();
          for (var target : targets) {
            var row = installed.get(target.region());
            if (row == null) result.add(target);
            else if (!List.of("STALLED", "PAUSED").contains(text(row, "state"))) {
              boolean open = row.get("open_batch_id") != null;
              result.add(
                  new Target(
                      target.region(),
                      open ? number(row, "region_epoch") : target.epoch(),
                      Optional.of(owner(row)),
                      open ? row.get("tick_interval_ms", Integer.class) : target.intervalMs(),
                      "CLOSING".equals(text(row, "state")),
                      open));
            }
          }
          return List.copyOf(result);
        });
  }

  @Override
  public Installed install(Target target, RegionOwner installing, String correlation) {
    var scope = target.region();
    require(
        MoveBatchContract.validOwner(installing)
            && scope.equals(installing.getRegion())
            && target.epoch() == installing.getRegionEpoch()
            && target.intervalMs() > 0
            && correlation.matches("[a-f0-9]{64}"));
    if (target.prior().isPresent()) closeToIntake(target, installing);
    return transaction(
        db,
        tx -> {
          if (target.prior().isEmpty()) {
            require(installing.getOwnerCount() == 1);
            tx.execute(
                """
                insert into gs_command_region(tenant_id,game_instance_id,region_id,region_epoch,executor_fence,
                  owner_server,lease_token_correlation,owner_count,tick_interval_ms,state)
                values(?::uuid,?::uuid,?::uuid,?,?,?,?,1,?,'SETTLING') on conflict do nothing
                """,
                scope.getTenantId(),
                scope.getGameInstanceId(),
                scope.getRegionId(),
                target.epoch(),
                installing.getExecutorFence(),
                server,
                correlation,
                target.intervalMs());
          }
          var row = lockForOwnerChange(tx, scope);
          boolean newEpoch = number(row, "region_epoch") != target.epoch();
          requireInstallable(row, target, installing);
          if (owner(row).equals(installing)) {
            require(
                server.equals(text(row, "owner_server"))
                    && correlation.equals(text(row, "lease_token_correlation")));
          } else {
            if (newEpoch) resetEpoch(tx, row, target.epoch());
            require(
                tx.execute(
                        """
                        update gs_command_region set state='SETTLING',entity_ready=false,region_epoch=?,executor_fence=?,owner_count=?,
                          tick_interval_ms=?,owner_server=?,lease_token_correlation=?
                        where (tenant_id,game_instance_id,region_id)=(?::uuid,?::uuid,?::uuid)
                        """,
                        target.epoch(),
                        installing.getExecutorFence(),
                        installing.getOwnerCount(),
                        target.intervalMs(),
                        server,
                        correlation,
                        scope.getTenantId(),
                        scope.getGameInstanceId(),
                        scope.getRegionId())
                    == 1);
          }
          return new Installed(
              newEpoch ? -1 : number(row, "last_tick"), RegionBatch.recover(tx, row));
        });
  }

  /**
   * PostgreSQL lets new intake join a key share lock while an owner change waits behind it, so
   * under steady typing the wait would never end. Intake locks only active regions. Commit CLOSING
   * first and just the intake already under way is left. The prior owner stays recorded so that the
   * next installation can start from it if we stop here, but it can never activate again.
   */
  private void closeToIntake(Target target, RegionOwner installing) {
    var scope = target.region();
    transaction(
        db,
        tx -> {
          var row = lockForWork(tx, scope);
          requireInstallable(row, target, installing);
          // A repeat after a lost reply. This owner may already have opened the region.
          if (owner(row).equals(installing)) return 0;
          return tx.execute(
              "update gs_command_region set state='CLOSING' where " + REGION,
              scope.getTenantId(),
              scope.getGameInstanceId(),
              scope.getRegionId());
        });
  }

  private static void requireInstallable(Record row, Target target, RegionOwner installing) {
    var current = owner(row);
    boolean open = row.get("open_batch_id") != null;
    require(!List.of("STALLED", "PAUSED").contains(text(row, "state")));
    // The prior writer can finish even while CLOSING. Rediscover the assignment if the batch
    // that justified installing at its original cadence has gone away.
    require(!target.openBatch() || open || current.equals(installing));
    require(
        current.getRegionEpoch() != target.epoch()
            || number(row, "tick_interval_ms") == target.intervalMs());
    require(
        (current.equals(installing) && !"CLOSING".equals(text(row, "state")))
            || (target.prior().filter(current::equals).isPresent()
                && CommandTransitions.installsSuccessor(current, installing, open)));
  }

  private static void resetEpoch(DSLContext tx, Record row, long epoch) {
    var r = region(row);
    var holders = tx.fetch(WAITING, r.getTenantId(), r.getGameInstanceId(), r.getRegionId());
    reconcile(tx, row, holders, true);
    tx.execute(
        "update gs_command_actor set"
            + " region_epoch=?,last_served_tick=-1,deficit=0,last_step_tick=null,"
            + "next_step_tick=null where "
            + REGION,
        epoch,
        r.getTenantId(),
        r.getGameInstanceId(),
        r.getRegionId());
    tx.execute(
        "update gs_command_region set"
            + " last_tick=-1,last_batch_tick=-1,world_work_tick=-1,entity_work_tick=-1,last_finished_batch_id=null"
            + " where "
            + REGION,
        r.getTenantId(),
        r.getGameInstanceId(),
        r.getRegionId());
  }

  private static final String WAITING =
      """
      select s.*,a.region_id,a.region_epoch,a.open_binding_generation,a.last_settled_sequence,
        a.last_actor_order,a.last_path from gs_command_session s join gs_command_actor a
        using(tenant_id,game_instance_id,namespace_id,actor_id)
      where (a.tenant_id,a.game_instance_id,a.region_id)=(?::uuid,?::uuid,?::uuid)
        and exists (select from gs_region_command c where c.state='WAITING' and c.session_id is not null and
            (c.tenant_id,c.game_instance_id,c.namespace_id,c.actor_id)=(a.tenant_id,a.game_instance_id,a.namespace_id,a.actor_id))
      order by s.session_id for update of s,a
      """;

  @Override
  public List<Address> waiting(RegionOwner owner) {
    return transaction(
        db,
        tx -> {
          lockForOwnerChange(tx, owner);
          var r = owner.getRegion();
          return tx.fetch(WAITING, r.getTenantId(), r.getGameInstanceId(), r.getRegionId())
              .map(CommandSql::address);
        });
  }

  @Override
  public boolean activate(RegionOwner owner, Map<Address, Disposition> decisions) {
    return transaction(
        db,
        tx -> {
          var row = lockForOwnerChange(tx, owner);
          require(row.get("open_batch_id") == null);
          if ("ACTIVE".equals(text(row, "state"))) return true;
          require("SETTLING".equals(text(row, "state")));
          var r = owner.getRegion();
          var holders = tx.fetch(WAITING, r.getTenantId(), r.getGameInstanceId(), r.getRegionId());
          if (holders.size() != decisions.size()) return false;
          for (var h : holders) {
            if (!settledBinding(h) || decisions.get(address(h)) != Disposition.KEEP) return false;
          }
          reconcile(tx, row, holders, false);
          return tx.execute(
                  "update gs_command_region set state='ACTIVE' where " + REGION,
                  r.getTenantId(),
                  r.getGameInstanceId(),
                  r.getRegionId())
              == 1;
        });
  }

  // The locked region excludes intake, seal, finish and transfers. Verify the actual header too:
  // an absent open pointer cannot settle a batch, including one containing only local refusals.
  private static void requireSettled(DSLContext tx, Record row) {
    require(row.get("open_batch_id") == null);
    require(
        !tx.fetchSingle("select restore_pending from gs_command_cutoff where singleton for share")
            .get(0, Boolean.class));
    var r = region(row);
    var batch =
        tx.fetchOne(
            "select * from gs_command_batch where " + REGION + " for update",
            r.getTenantId(),
            r.getGameInstanceId(),
            r.getRegionId());
    if (batch != null) {
      require(batch.get("finished_at") != null && batch.get("world_manifest") == null);
      if (number(batch, "region_epoch") == number(row, "region_epoch")) {
        require(
            text(batch, "batch_id").equals(text(row, "last_finished_batch_id"))
                && number(batch, "tick_id") == number(row, "last_batch_tick"));
        return;
      }
      // A reset keeps the completed header until the next seal replaces it.
      require(number(batch, "region_epoch") < number(row, "region_epoch"));
    }
    require(row.get("last_finished_batch_id") == null && number(row, "last_batch_tick") == -1);
  }

  private static ActorKey actorKey(Record row) {
    return new ActorKey(text(row, "namespace_id"), text(row, "actor_id"));
  }

  // A transfer also closes intake, but has no end reason. Wait for its governing binding.
  private static boolean settledBinding(Record holder) {
    if (holder.get("open_binding_generation") == null) {
      return EndReason.DISCONNECTED.name().equals(holder.get("end_reason"));
    }
    return holder.get("end_reason") == null
        && text(holder, "binding_generation").equals(text(holder, "open_binding_generation"));
  }

  // Admission writes PLAYER/ACTION and charges a place with the actor order and sequence. Only
  // seal can bind this row to a batch or effect, and dispatch requires the committed seal. No
  // transition puts a sealed command back in WAITING. Other intake contracts need their own proof.
  private static boolean unclaimedPlayer(Record c, Record h, long epoch) {
    return h != null
        && "PLAYER".equals(text(c, "source_kind"))
        && "ACTION".equals(text(c, "lane"))
        && number(c, "region_epoch") == epoch
        && number(h, "region_epoch") == epoch
        && settledBinding(h)
        && text(h, "subject_id").equals(text(c, "subject_id"))
        && number(c, "actor_order") <= number(h, "last_actor_order")
        && number(c, "path_number") <= number(h, "last_path")
        && (address(c).equals(address(h))
            ? number(c, "session_sequence") <= number(h, "last_settled_sequence")
            : c.get("binding_generation", java.math.BigInteger.class)
                    .compareTo(h.get("binding_generation", java.math.BigInteger.class))
                < 0)
        && c.get("batch_id") == null
        && c.get("ordinal") == null
        && c.get("effect_id") == null
        && !c.get("terminal", Boolean.class);
  }

  private static void reconcile(
      DSLContext tx, Record row, List<? extends Record> holders, boolean reset) {
    requireSettled(tx, row);
    var r = region(row);
    var sessions = new HashMap<ActorKey, Record>();
    for (var h : holders) sessions.put(actorKey(h), h);
    var charges = new HashMap<ActorKey, Integer>();
    var ends = new ArrayList<End>();
    var broken = new HashMap<ActorKey, Long>();
    // Start with every working row so a missing holder, service command or orphaned member
    // fences the whole operation even when it is missing from the session join.
    for (var c :
        tx.fetch(
            """
            select c.*,exists(select from gs_command_history h
              where (h.tenant_id,h.game_instance_id,h.command_id) =
                    (c.tenant_id,c.game_instance_id,c.command_id)) as terminal
            from gs_region_command c where (c.tenant_id,c.game_instance_id,c.region_id)=(?::uuid,?::uuid,?::uuid)
            for update of c
            """,
            r.getTenantId(),
            r.getGameInstanceId(),
            r.getRegionId())) {
      var actor = actorKey(c);
      var h = sessions.get(actor);
      var state = State.valueOf(text(c, "state"));
      boolean eligible = unclaimedPlayer(c, h, number(row, "region_epoch"));
      charges.merge(actor, 1, Integer::sum);
      if (!reset) {
        require(state == State.WAITING && eligible);
        continue;
      }
      require(CommandTransitions.onEpochChange(state, eligible) == State.NOT_APPLIED);
      long path = c.get("is_step", Boolean.class) ? number(c, "path_number") : 0;
      if (path > 0) broken.merge(actor, path, Math::max);
      ends.add(End.drop(c, State.NOT_APPLIED, "EPOCH_CHANGED", path));
    }
    for (var h : holders) require(number(h, "places_used") == charges.getOrDefault(actorKey(h), 0));
    if (!broken.isEmpty()) breakDroppedPaths(tx, r, broken);
    CommandCompletion.archive(tx, ends, null, true);
  }

  private record DroppedPath(String namespace_id, String actor_id, long path) {}

  // WAITING locked these actors. A new epoch must publish the broken path before reopening.
  private static void breakDroppedPaths(
      DSLContext tx, CommandRegion region, Map<ActorKey, Long> broken) {
    var paths = new ArrayList<DroppedPath>();
    broken.forEach(
        (actor, path) -> paths.add(new DroppedPath(actor.namespace_id(), actor.actor_id(), path)));
    require(
        tx.execute(
                """
                with paths as materialized (
                  select ?::uuid as tenant_id,?::uuid as game_instance_id,p.*
                    from jsonb_to_recordset(?::jsonb) p(namespace_id uuid,actor_id uuid,path bigint)
                )
                update gs_command_actor a set broken_path=greatest(a.broken_path,p.path)
                from paths p where (a.tenant_id,a.game_instance_id,a.namespace_id,a.actor_id)
                    =(p.tenant_id,p.game_instance_id,p.namespace_id,p.actor_id)
                """,
                region.getTenantId(),
                region.getGameInstanceId(),
                json(paths))
            == paths.size());
  }

  @Override
  public boolean active(RegionOwner expected, String tokenCorrelation, String ownerServer) {
    if (!server.equals(ownerServer) || !MoveBatchContract.validOwner(expected)) return false;
    var r = expected.getRegion();
    return transaction(
        db,
        tx -> {
          var row =
              tx.fetchOne(
                  "select * from gs_command_region where " + REGION,
                  r.getTenantId(),
                  r.getGameInstanceId(),
                  r.getRegionId());
          return row != null
              && "ACTIVE".equals(text(row, "state"))
              && expected.equals(owner(row))
              && server.equals(text(row, "owner_server"))
              && text(row, "lease_token_correlation").equals(tokenCorrelation);
        });
  }

  // With the prescribed pauses the last automatic send can start at 86,397.75 seconds.
  private static final int MAX_WORLD_ATTEMPTS = 17_284;

  @Override
  public Retry reserveRetry(RegionOwner owner, String batchId) {
    return transaction(
        db,
        tx -> {
          var region = lockForWork(tx, owner);
          require(
              List.of("ACTIVE", "SETTLING").contains(text(region, "state"))
                  && batchId.equals(text(region, "open_batch_id")));
          var batch =
              tx.fetchSingle(
                  """
                  select attempts, retry_state, sealed_at + interval '24 hours' <= statement_timestamp() as expired,
                         floor(extract(epoch from statement_timestamp()-last_attempt_at)*1000)::bigint as elapsed
                    from gs_command_batch
                   where batch_id=?::uuid and finished_at is null and (world_count>0 or entity_count>0)
                   for update
                  """,
                  batchId);
          int attempts = batch.get("attempts", Integer.class);
          var state = text(batch, "retry_state");
          boolean exhausted = attempts >= MAX_WORLD_ATTEMPTS || batch.get("expired", Boolean.class);
          if ("MANUAL".equals(state)) {
            // The operator authorized one settlement. Commit consumption before the RPC.
            require(exhausted && "SETTLING".equals(text(region, "state")));
            require(
                tx.execute(
                        """
                        update gs_command_batch set retry_state='SENT', attempts=attempts+1
                         where batch_id=?::uuid and retry_state='MANUAL' and finished_at is null
                        """,
                        batchId)
                    == 1);
            return new Retry(Math.incrementExact(attempts), 0, false);
          }
          // A lost commit reply, lost World reply or restart after SENT cannot authorize a
          // second dispatch. A conflict must never become eligible just because time passed.
          if (exhausted || state != null) {
            if (state == null || "SENT".equals(state)) {
              require(
                  tx.execute(
                          """
                          update gs_command_batch set retry_state='EXHAUSTED'
                           where batch_id=?::uuid and finished_at is null
                          """,
                          batchId)
                      == 1);
            }
            require(
                tx.execute(
                        """
                        update gs_command_region set state='STALLED'
                         where open_batch_id=?::uuid and executor_fence=? and owner_count=?
                        """,
                        batchId,
                        owner.getExecutorFence(),
                        owner.getOwnerCount())
                    == 1);
            return new Retry(attempts, 0, true);
          }
          if (attempts > 0) {
            long pause = RegionBackoff.delayMs(attempts);
            long remaining = pause - Math.max(0L, number(batch, "elapsed"));
            if (remaining > 0) return new Retry(attempts, remaining, false);
          }
          require(
              tx.execute(
                      """
                      update gs_command_batch set attempts=attempts+1,last_attempt_at=statement_timestamp()
                       where batch_id=?::uuid and finished_at is null
                      """,
                      batchId)
                  == 1);
          return new Retry(attempts + 1, 0, false);
        });
  }

  @Override
  public void stall(RegionOwner owner, String reason) {
    transaction(
        db,
        tx -> {
          var region = lockForWork(tx, owner);
          var open = text(region, "open_batch_id");
          if (open != null) {
            require(
                tx.execute(
                        """
                        update gs_command_batch set retry_state='CONFLICT'
                         where batch_id=?::uuid and finished_at is null
                        """,
                        open)
                    == 1);
          }
          var r = owner.getRegion();
          return tx.execute(
              "update gs_command_region set state='STALLED' where " + REGION,
              r.getTenantId(),
              r.getGameInstanceId(),
              r.getRegionId());
        });
  }

  private volatile String noticeCursor = "00000000-0000-0000-0000-000000000000";

  @Override
  public Collection<Notice> pending(int limit) {
    if (limit < 1) throw new IllegalArgumentException("Invalid notice limit");
    String after = noticeCursor;
    var results =
        transaction(
            db,
            tx ->
                tx.fetch(
                        """
                        (select 0 as page,created_at>=statement_timestamp()-interval '10 seconds' as fresh,* from gs_tick_notice where notice_id>?::uuid order by notice_id limit ?)
                        union all
                        (select 1 as page,created_at>=statement_timestamp()-interval '10 seconds' as fresh,* from gs_tick_notice where notice_id<=?::uuid order by notice_id limit ?)
                        order by page,notice_id limit ?
                        """,
                        after,
                        limit,
                        after,
                        limit,
                        limit)
                    .map(CommandCompletion::notice));
    if (results.isEmpty()) return results;
    noticeCursor = results.getLast().id();
    // An older notice can commit after the cursor has passed it. Deliver a region's ticks in order.
    return results.stream().sorted(java.util.Comparator.comparing(Notice::id)).toList();
  }

  @Override
  public void acknowledgeNotices(List<String> ids) {
    if (ids.isEmpty()) return;
    var confirmed = ids.stream().map(java.util.UUID::fromString).toArray(java.util.UUID[]::new);
    transaction(
        db,
        tx ->
            tx.execute(
                "delete from gs_tick_notice where notice_id=any(?::uuid[])", (Object) confirmed));
  }

  /** The actor survives a session; only the binding's sequence is reset on replacement. */
  public record Resume(long path, long lastSettledSequence, Long room) {
    public Resume(long path, long lastSettledSequence) {
      this(path, lastSettledSequence, null);
    }
  }

  public record Placement(String name, long room, long version, long epoch) {
    public Placement {
      if (name.isBlank() || room <= 0 || version < 0 || epoch <= 0)
        throw new IllegalArgumentException("Incomplete World placement");
    }
  }

  public Resume open(
      RegionOwner owner,
      Address address,
      String namespace,
      String actor,
      String subject,
      int capacity) {
    return open(owner, address, namespace, actor, subject, capacity, null);
  }

  public Resume open(
      RegionOwner owner,
      Address address,
      String namespace,
      String actor,
      String subject,
      int capacity,
      Placement place) {
    require(
        owner.getRegion().equals(address.region())
            && uuid(namespace)
            && uuid(actor)
            && uuid(subject)
            && uuid(address.holder().getSessionId())
            && address.holder().getBindingGeneration().matches("[1-9][0-9]*")
            && capacity > 0
            && !address.server().isBlank());
    return transaction(
        db,
        tx -> {
          var r = owner.getRegion();
          var h = address.holder();
          // Order the first open (no session row yet) and every retry against a logout intent.
          // A second statement sees an intent that committed while we waited for the binding.
          var admitted =
              tx.fetchOne(
                  """
                  select transition_id,lifecycle from game_session_canonical_gameplay_binding_inventory
                   where (tenant_id,game_instance_id,session_id,binding_generation)
                       = (?::uuid,?::uuid,?,?::numeric)
                     and (playable_state_namespace_id,character_id,account_id)=(?::uuid,?::uuid,?::uuid)
                   for share
                  """,
                  r.getTenantId(),
                  r.getGameInstanceId(),
                  h.getSessionId(),
                  h.getBindingGeneration(),
                  namespace,
                  actor,
                  subject);
          if (admitted != null) {
            require(
                "ACTIVE".equals(text(admitted, "lifecycle"))
                    && tx.fetchOne(
                            "select 1 from game_session_original_new_admitted_logout_intent where"
                                + " transition_id=?",
                            admitted.get("transition_id"))
                        == null);
          }
          var regionState = text(lockForWork(tx, owner), "state");
          require(List.of("ACTIVE", "SETTLING", "CLOSING").contains(regionState));
          int created =
              tx.execute(
                  """
                  insert into gs_command_session(tenant_id,game_instance_id,namespace_id,actor_id,session_id,
                     subject_id,binding_generation,connection_server,front_end_generation,capacity)
                  values(?::uuid,?::uuid,?::uuid,?::uuid,?::uuid,?::uuid,?::numeric,?,?,?)
                  on conflict(tenant_id,game_instance_id,namespace_id,actor_id) do nothing
                  """,
                  r.getTenantId(),
                  r.getGameInstanceId(),
                  namespace,
                  actor,
                  h.getSessionId(),
                  subject,
                  h.getBindingGeneration(),
                  address.server(),
                  h.getFrontEndGeneration(),
                  capacity);
          require(created == 0 || "ACTIVE".equals(regionState));
          var s =
              tx.fetchSingle(
                  """
                  select * from gs_command_session where (tenant_id,game_instance_id,namespace_id,actor_id)
                    =(?::uuid,?::uuid,?::uuid,?::uuid) for update
                  """,
                  r.getTenantId(),
                  r.getGameInstanceId(),
                  namespace,
                  actor);
          require(s.get("end_reason") == null && subject.equals(text(s, "subject_id")));
          tx.execute(
              """
              insert into gs_command_actor(tenant_id,game_instance_id,region_id,region_epoch,namespace_id,actor_id)
              values(?::uuid,?::uuid,?::uuid,?,?::uuid,?::uuid) on conflict do nothing
              """,
              r.getTenantId(),
              r.getGameInstanceId(),
              r.getRegionId(),
              owner.getRegionEpoch(),
              namespace,
              actor);
          var a =
              tx.fetchSingle(
                  """
                  select * from gs_command_actor where (tenant_id,game_instance_id,namespace_id,actor_id)
                    =(?::uuid,?::uuid,?::uuid,?::uuid) for update
                  """,
                  r.getTenantId(),
                  r.getGameInstanceId(),
                  namespace,
                  actor);
          require(region(a).equals(r) && number(a, "region_epoch") == owner.getRegionEpoch());
          boolean same =
              h.getSessionId().equals(text(s, "session_id"))
                  && h.getBindingGeneration().equals(text(s, "binding_generation"))
                  && address.server().equals(text(s, "connection_server"))
                  && h.getFrontEndGeneration() == number(s, "front_end_generation");
          if (!same) {
            require(
                a.get("open_binding_generation") == null
                    && number(s, "places_used") <= capacity
                    && new java.math.BigInteger(h.getBindingGeneration())
                            .compareTo(s.get("binding_generation", java.math.BigInteger.class))
                        > 0);
            tx.execute(
                """
                update gs_command_session set session_id=?::uuid,binding_generation=?::numeric,connection_server=?,
                  front_end_generation=?,capacity=?,away=false where (tenant_id,game_instance_id,namespace_id,actor_id)
                  =(?::uuid,?::uuid,?::uuid,?::uuid)
                """,
                h.getSessionId(),
                h.getBindingGeneration(),
                address.server(),
                h.getFrontEndGeneration(),
                capacity,
                r.getTenantId(),
                r.getGameInstanceId(),
                namespace,
                actor);
          }
          tx.execute(
              """
              update gs_command_actor set open_binding_generation=?::numeric,last_settled_sequence=case when ? then last_settled_sequence else 0 end
                where (tenant_id,game_instance_id,namespace_id,actor_id)=(?::uuid,?::uuid,?::uuid,?::uuid)
              """,
              h.getBindingGeneration(),
              same,
              r.getTenantId(),
              r.getGameInstanceId(),
              namespace,
              actor);
          Long room = a.get("room_instance_id", Long.class);
          if (place != null) {
            boolean newer =
                room == null
                    || place.epoch() > number(a, "lifecycle_epoch")
                    || (place.epoch() == number(a, "lifecycle_epoch")
                        && place.version() > number(a, "location_version"));
            boolean confirmed =
                newer
                    || (place.epoch() == number(a, "lifecycle_epoch")
                        && place.version() == number(a, "location_version")
                        && place.room() == room);
            if (newer) room = place.room();
            require(
                tx.execute(
                        """
                        update gs_command_actor set display_name=?,room_instance_id=?,location_version=?,
                            lifecycle_epoch=?,place_stale=place_stale and not ?
                        where (tenant_id,game_instance_id,namespace_id,actor_id)=(?::uuid,?::uuid,?::uuid,?::uuid)
                        """,
                        place.name(),
                        room,
                        newer ? place.version() : number(a, "location_version"),
                        newer ? place.epoch() : number(a, "lifecycle_epoch"),
                        confirmed,
                        r.getTenantId(),
                        r.getGameInstanceId(),
                        namespace,
                        actor)
                    == 1);
          }
          return new Resume(
              CommandTransitions.resumedPath(number(a, "last_path"), number(a, "broken_path")),
              same ? number(a, "last_settled_sequence") : 0,
              room);
        });
  }

  private static Record binding(DSLContext tx, Address address) {
    var r = address.region();
    var h = address.holder();
    return tx.fetchOne(
        """
        select s.*,a.region_id,a.open_binding_generation from gs_command_session s join gs_command_actor a
          using(tenant_id,game_instance_id,namespace_id,actor_id)
        where (a.tenant_id,a.game_instance_id,a.region_id,s.session_id,s.binding_generation,s.front_end_generation,s.connection_server)
          =(?::uuid,?::uuid,?::uuid,?::uuid,?::numeric,?,?) for update of s,a
        """,
        r.getTenantId(),
        r.getGameInstanceId(),
        r.getRegionId(),
        h.getSessionId(),
        h.getBindingGeneration(),
        h.getFrontEndGeneration(),
        address.server());
  }

  /** A gameplay interruption can break the current path even when there is nothing queued. */
  public void breakPath(RegionOwner owner, String namespace, String actor, long path) {
    require(path > 0 && path < Long.MAX_VALUE);
    transaction(
        db,
        tx -> {
          require("ACTIVE".equals(text(lockForWork(tx, owner), "state")));
          var r = owner.getRegion();
          lockSessionsAndActors(tx, r, List.of(new ActorKey(namespace, actor)));
          var row =
              tx.fetchSingle(
                  """
                  update gs_command_actor set last_path=greatest(last_path,?),broken_path=greatest(broken_path,?)
                    where (tenant_id,game_instance_id,region_id,namespace_id,actor_id)
                     =(?::uuid,?::uuid,?::uuid,?::uuid,?::uuid) returning *
                  """,
                  path,
                  path,
                  r.getTenantId(),
                  r.getGameInstanceId(),
                  r.getRegionId(),
                  namespace,
                  actor);
          var dropped =
              tx.fetch(
                  """
                  select * from gs_region_command where state='WAITING' and depends_on_place and path_number<=?
                    and (tenant_id,game_instance_id,region_id,namespace_id,actor_id)
                      =(?::uuid,?::uuid,?::uuid,?::uuid,?::uuid)
                  """,
                  path,
                  r.getTenantId(),
                  r.getGameInstanceId(),
                  r.getRegionId(),
                  namespace,
                  actor);
          CommandCompletion.archive(
              tx,
              dropped.map(c -> End.drop(c, State.NOT_APPLIED, "PATH_BROKEN", path)),
              null,
              true,
              List.of(new CommandCompletion.BrokenActor(row)));
          return true;
        });
  }

  public void closeForTransfer(RegionOwner owner, Address address) {
    require(owner.getRegion().equals(address.region()));
    transaction(
        db,
        tx -> {
          lockForWork(tx, owner);
          var row = binding(tx, address);
          if (row == null || row.get("end_reason") != null) {
            throw new IllegalStateException("Regional command precondition changed");
          }
          return close(tx, row);
        });
  }

  private static int close(DSLContext tx, Record row) {
    return tx.execute(
        """
        update gs_command_actor set open_binding_generation=null
          where (tenant_id,game_instance_id,namespace_id,actor_id)=(?,?,?,?)
        """,
        row.get("tenant_id"),
        row.get("game_instance_id"),
        row.get("namespace_id"),
        row.get("actor_id"));
  }

  @Override
  public void end(Address address, EndReason reason) {
    // The acceptance survives even if archiving waiting commands later rolls back.
    if (recordEnd(address, reason)) settleEnd(address);
  }

  boolean recordEnd(Address address, EndReason reason) {
    return transaction(db, tx -> recordEnd(tx, address, reason));
  }

  /** A sealed command settles normally. Only unsealed work needs end recovery. */
  public List<Address> unfinishedEnds() {
    return transaction(
        db,
        tx ->
            tx.fetch(
                    """
                    select s.*,a.region_id from gs_command_session s join gs_command_actor a
                      using(tenant_id,game_instance_id,namespace_id,actor_id)
                    where s.end_reason is not null and s.end_reason <> 'DISCONNECTED'
                      and s.places_used>0 and exists (
                        select from gs_region_command c where c.state='WAITING' and c.session_id is not null
                          and (c.tenant_id,c.game_instance_id,c.namespace_id,c.actor_id)
                           =(s.tenant_id,s.game_instance_id,s.namespace_id,s.actor_id))
                    """)
                .map(CommandSql::address));
  }

  public void settleEnd(Address address) {
    transaction(db, tx -> settleEnd(tx, address));
  }

  /** Run in the transaction recording the logout intent, after locking the admitted binding. */
  public static void endAdmission(DSLContext tx, UUID transitionId) {
    var current =
        tx.fetchOne(
            """
            select s.*,a.region_id from gs_admitted_command_session(?) s
            join gs_command_actor a using(tenant_id,game_instance_id,namespace_id,actor_id)
            where s.end_reason is null or s.end_reason='DISCONNECTED'
            """,
            transitionId);
    if (current != null && recordEnd(tx, address(current), EndReason.CONTINUITY_OVER)) {
      settleEnd(tx, address(current));
    }
  }

  private static boolean recordEnd(DSLContext tx, Address address, EndReason reason) {
    lockForWork(tx, address.region());
    var s = binding(tx, address);
    if (s == null) return false;
    // A later independent end can still cancel waiting work. Never downgrade a terminal reason.
    if (s.get("end_reason") != null) {
      if (!EndReason.DISCONNECTED.name().equals(s.get("end_reason")))
        return number(s, "places_used") > 0;
      if (reason == EndReason.DISCONNECTED) return false;
    }
    close(tx, s);
    tx.execute(
        """
        update gs_command_session set end_reason=? where (tenant_id,game_instance_id,session_id)=(?,?,?)
        """,
        reason.name(),
        s.get("tenant_id"),
        s.get("game_instance_id"),
        s.get("session_id"));
    // The saved commands keep their places until finish. Draining cannot race past them.
    return reason != EndReason.DISCONNECTED && number(s, "places_used") > 0;
  }

  private static boolean settleEnd(DSLContext tx, Address address) {
    lockForWork(tx, address.region());
    var s = binding(tx, address);
    if (s == null || s.get("end_reason") == null) return false;
    var reason = EndReason.valueOf(text(s, "end_reason"));
    if (reason == EndReason.DISCONNECTED) return false;
    var rows =
        tx.fetch(
            """
            select * from gs_region_command where state='WAITING' and session_id is not null
              and (tenant_id,game_instance_id,namespace_id,actor_id)=(?,?,?,?)
            """,
            s.get("tenant_id"),
            s.get("game_instance_id"),
            s.get("namespace_id"),
            s.get("actor_id"));
    CommandCompletion.archive(
        tx, rows.map(c -> End.drop(c, State.NOT_APPLIED, reason.name(), 0)), null, true);
    return true;
  }

  @Override
  public List<Address> drained() {
    return transaction(
        db,
        tx ->
            tx.fetch(
                    """
                    select s.*,a.region_id from gs_command_session s join gs_command_actor a
                     using(tenant_id,game_instance_id,namespace_id,actor_id)
                     where s.end_reason is not null and s.places_used=0 order by s.session_id
                    """)
                .map(CommandSql::address));
  }

  @Override
  public void acknowledgeTeardown(Address address) {
    transaction(
        db,
        tx -> {
          lockForWork(tx, address.region());
          var s = binding(tx, address);
          if (s == null) return false;
          require(s.get("end_reason") != null && number(s, "places_used") == 0);
          tx.execute(
              """
              update gs_command_actor set last_settled_sequence=0
               where (tenant_id,game_instance_id,namespace_id,actor_id)=(?,?,?,?)
              """,
              s.get("tenant_id"),
              s.get("game_instance_id"),
              s.get("namespace_id"),
              s.get("actor_id"));
          return tx.execute(
                  """
                  delete from gs_command_session where (tenant_id,game_instance_id,session_id,binding_generation)=(?,?,?,?)
                  """,
                  s.get("tenant_id"),
                  s.get("game_instance_id"),
                  s.get("session_id"),
                  s.get("binding_generation"))
              == 1;
        });
  }
}
