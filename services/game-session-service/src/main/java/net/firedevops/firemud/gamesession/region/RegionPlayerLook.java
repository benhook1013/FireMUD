package net.firedevops.firemud.gamesession.region;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.LookDecision;
import net.firedevops.firemud.common.command.CommandTransitions.PrecedingStep;
import net.firedevops.firemud.common.command.CommandTransitions.Step;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksRequest;
import net.firedevops.firemud.gamesession.client.RegionLookClient;
import net.firedevops.firemud.gamesession.presentation.LookViewOutput;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.text.RegionalText;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.LookFloor;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.gamesession.v1.LookWorkSpan;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import org.jooq.Configuration;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.Record;
import org.jooq.impl.DefaultConnectionProvider;
import org.postgresql.jdbc.PgStatement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.node.JsonNodeFactory;

/** One LOOK attempt. The connection retries WAIT on a save or finish, outside the input reader. */
public final class RegionPlayerLook {
  private static final Logger LOG = LoggerFactory.getLogger(RegionPlayerLook.class);

  // Total physical read capacity is unchanged. Optional arrivals cannot take the last slot.
  private static final int SERVER_READS = 64;
  private static final int WORLD_READS = 16;

  private record ReadSlots(Semaphore all, Semaphore arrivals) {
    ReadSlots(int total) {
      this(new Semaphore(total, true), new Semaphore(total - 1, true));
    }
  }

  private final ReadSlots server = new ReadSlots(SERVER_READS);
  private final ConcurrentHashMap<String, ReadSlots> worlds = new ConcurrentHashMap<>();
  private final DSLContext dsl;
  private final RegionLookClient logic;
  private final TypedLooks typed;
  private final boolean postMoveLookEnabled;

  public RegionPlayerLook(DSLContext dsl, RegionLookClient logic) {
    this(dsl, logic, true);
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Injected database context and LOOK client")
  public RegionPlayerLook(DSLContext dsl, RegionLookClient logic, boolean postMoveLookEnabled) {
    this.postMoveLookEnabled = postMoveLookEnabled;
    this.dsl = Objects.requireNonNull(dsl);
    this.logic = Objects.requireNonNull(logic);
    this.typed = new TypedLooks(logic);
  }

  boolean postMoveLookEnabled() {
    return postMoveLookEnabled;
  }

  /** Captured from PLAY and the original connection. Only the room hint changes on a retry. */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Immutable player and holder protobufs")
  public record Target(
      PlayerExecutionContext player,
      CommandHolder holder,
      String server,
      UUID regionId,
      long epoch,
      long lastStepSequence,
      boolean postMove) {
    public Target(
        PlayerExecutionContext player,
        CommandHolder holder,
        String server,
        UUID regionId,
        long epoch,
        long lastStepSequence) {
      this(player, holder, server, regionId, epoch, lastStepSequence, false);
    }

    public Target {
      if (!player.getSessionId().equals(holder.getSessionId())
          || !holder.getBindingGeneration().matches("[1-9][0-9]*")
          || holder.getFrontEndGeneration() <= 0
          || server.isBlank()
          || epoch <= 0
          || lastStepSequence < 0) {
        throw new IllegalArgumentException("Invalid LOOK binding");
      }
    }
  }

  public sealed interface Outcome permits Pending, View {}

  public enum Pending implements Outcome {
    WAIT,
    WAIT_INHERITED,
    STEP_UNDER_WAY,
    STOPPED
  }

  public record View(long room, PlayerOutput output, long finishedThrough) implements Outcome {}

  /** A player whose step just finished, and the room it led to. */
  public record Arrival(Target target, long room, String locale) {}

  /** A late view is not shown, so the deadline goes with it. Empty when there is none to show. */
  public record Arriving(Deadline deadline, Future<Optional<View>> view) {}

  /**
   * What everyone moved by one batch sees, in the given order. Each group of players shares one
   * read here and one call to Game Logic. Nothing is tried again.
   */
  public List<Arriving> arrivals(List<Arrival> arrivals) {
    return arrivals(arrivals, Deadline.after(1, TimeUnit.SECONDS));
  }

  List<Arriving> arrivals(List<Arrival> arrivals, Deadline deadline) {
    var views = new ArrayList<Arriving>(arrivals.size());
    for (int from = 0; from < arrivals.size(); from += RegionLookEvidence.MAX_BATCH) {
      var group =
          List.copyOf(
              arrivals.subList(
                  from, Math.min(arrivals.size(), from + RegionLookEvidence.MAX_BATCH)));
      var read = arrivalRead(group, deadline);
      for (int i = 0; i < group.size(); i++) {
        int n = i;
        views.add(new Arriving(deadline, read.thenApply(seen -> seen.get(n))));
      }
    }
    return views;
  }

  public Outcome attempt(
      Target target, long room, String locale, Deadline deadline, BooleanSupplier stillServed) {
    return attempt(target, room, locale, deadline, stillServed, "");
  }

  Outcome attempt(
      Target target,
      long room,
      String locale,
      Deadline deadline,
      BooleanSupplier stillServed,
      String examination) {
    return read(target, room, locale, deadline, stillServed, false, examination);
  }

  public Outcome inventory(
      Target target, long room, Deadline deadline, BooleanSupplier stillServed) {
    return read(target, room, "", deadline, stillServed, true, "");
  }

  boolean away(PlayerExecutionContext player, Address address, boolean value) {
    return dsl.query(
                """
                update gs_command_session set away=?
                where (tenant_id,game_instance_id,namespace_id,actor_id,session_id,binding_generation,front_end_generation,
                  connection_server)=(?::uuid,?::uuid,?::uuid,?::uuid,?::uuid,?::numeric,?,?) and end_reason is null
                """,
                value,
                player.getTenantId(),
                player.getGameInstanceId(),
                player.getPlayableStateNamespaceId(),
                player.getCharacterId(),
                player.getSessionId(),
                address.holder().getBindingGeneration(),
                address.holder().getFrontEndGeneration(),
                address.server())
            .queryTimeout(1)
            .execute()
        == 1;
  }

  private Outcome read(
      Target target,
      long room,
      String locale,
      Deadline deadline,
      BooleanSupplier stillServed,
      boolean inventory,
      String examination) {
    if (deadline.isExpired()) return Pending.STEP_UNDER_WAY;
    return bounded(
        target,
        deadline,
        () -> resolve(target, room, false, locale, deadline, stillServed, inventory, examination));
  }

  private ReadSlots world(Target target) {
    return worlds.computeIfAbsent(
        target.player().getGameInstanceId(), ignored -> new ReadSlots(WORLD_READS));
  }

  private <T> T bounded(Target target, Deadline deadline, Supplier<T> read) {
    var world = world(target).all();
    acquire(world, deadline);
    try {
      acquire(server.all(), deadline);
      try {
        return read.get();
      } finally {
        server.all().release();
      }
    } finally {
      world.release();
    }
  }

  // Optional views have bounded worker admission before a thread is created.
  // A timed-out caller does not give physical capacity back while the worker owns a loan.
  private CompletableFuture<List<Optional<View>>> arrivalRead(
      List<Arrival> group, Deadline deadline) {
    List<Optional<View>> empty = Collections.nCopies(group.size(), Optional.empty());
    var result = new CompletableFuture<List<Optional<View>>>();
    var custody = new RegionLookWorkerCustody();
    var loan = new RegionLookSnapshotLoan();
    var world = world(group.getFirst().target());
    if (deadline.isExpired() || !world.arrivals().tryAcquire()) {
      return CompletableFuture.completedFuture(empty);
    }
    if (!server.arrivals().tryAcquire()) {
      world.arrivals().release();
      return CompletableFuture.completedFuture(empty);
    }
    try {
      Thread.startVirtualThread(() -> {
        boolean worldHeld = false;
        boolean serverHeld = false;
        List<Optional<View>> seen = empty;
        Throwable failed = null;
        try {
          if (custody.begin(!deadline.isExpired())) {
            acquire(world.all(), deadline);
            worldHeld = true;
            acquire(server.all(), deadline);
            serverHeld = true;
            if (custody.canContinue(!deadline.isExpired())) {
              seen = together(group, deadline, loan, custody);
            }
          }
        } catch (RuntimeException | Error failure) {
          failed = failure;
        } finally {
          // A provider return that could not be verified does not free physical slots.
          if (custody.workerFinished(loan.returnConfirmed())) {
            if (serverHeld) server.all().release();
            if (worldHeld) world.all().release();
            server.arrivals().release();
            world.arrivals().release();
          } else if (!loan.returnConfirmed()) {
            LOG.warn("Regional arrival read resource return unconfirmed; retaining admission");
          }
        }
        if (failed != null) {
          result.completeExceptionally(failed);
        } else {
          result.complete(custody.claimResult(!deadline.isExpired()) ? seen : empty);
        }
      });
    } catch (RuntimeException | Error notStarted) {
      if (custody.workerNotStarted()) {
        server.arrivals().release();
        world.arrivals().release();
      }
      result.completeExceptionally(notStarted);
    }
    return result;
  }

  private static void acquire(Semaphore slots, Deadline deadline) {
    try {
      if (!slots.tryAcquire(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS))
        throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw Status.CANCELLED.asRuntimeException();
    }
  }

  private DSLContext timed(Deadline deadline) {
    return timed(dsl.configuration(), deadline);
  }

  private static DSLContext timed(Configuration configuration, Deadline deadline) {
    return configuration
        .deriveAppending(
            ExecuteListener.onExecuteStart(ctx -> {
              // Pool checkout and statement preparation consume the same deadline.
              long remaining = deadline.timeRemaining(TimeUnit.MILLISECONDS);
              if (remaining <= 0) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
              try {
                var jdbc = ctx.statement();
                if (jdbc == null) throw Status.UNAVAILABLE.asRuntimeException();
                jdbc.unwrap(PgStatement.class).setQueryTimeoutMs(Math.min(1000, remaining));
              } catch (SQLException failure) {
                throw Status.UNAVAILABLE.withCause(failure).asRuntimeException();
              }
            }))
        .dsl();
  }

  private Outcome resolve(
      Target target,
      long room,
      boolean corrected,
      String locale,
      Deadline deadline,
      BooleanSupplier stillServed,
      boolean inventory,
      String examination) {
    if (!stillServed.getAsBoolean()) return Pending.STOPPED;
    var player = target.player();
    var holder = target.holder();
    // Saved steps survive transfer, but the sequence restarts on the new binding. Only
    // steps from this binding can have been typed after this LOOK.
    // The same statement names the other people here, so they belong to the tick we describe.
    // EXAMINE selects a name by the same PostgreSQL lower() rule as RegionalWords.sameName.
    if (deadline.isExpired()) return Pending.STEP_UNDER_WAY;
    var rows =
        timed(deadline)
            .resultQuery(
                """
                SELECT r.state, r.last_tick, r.world_work_tick, r.entity_work_tick, a.last_settled_sequence,
                       prior.sealed, prior.first_step, prior.inherited, prior.first_waiting, a.room_instance_id AS own_room, here.*
                FROM gs_command_region r
                JOIN gs_command_actor a USING (tenant_id, game_instance_id, region_id, region_epoch)
                JOIN gs_command_session s ON s.tenant_id = a.tenant_id AND s.game_instance_id = a.game_instance_id
                  AND s.namespace_id = a.namespace_id AND s.actor_id = a.actor_id
                  AND s.binding_generation = a.open_binding_generation
                CROSS JOIN LATERAL (
                  SELECT bool_or(c.state = 'IN_BATCH') AS sealed,
                         bool_or(c.session_id <> s.session_id OR c.binding_generation <> s.binding_generation
                                 OR c.front_end_generation <> s.front_end_generation) AS inherited,
                         min(c.session_sequence) FILTER (WHERE c.state = 'WAITING'
                             AND c.session_id = s.session_id AND c.binding_generation = s.binding_generation
                             AND c.front_end_generation = s.front_end_generation) AS first_waiting,
                         min(c.first_tick) FILTER (WHERE c.state = 'WAITING') AS first_step
                  FROM gs_region_command c
                  WHERE c.tenant_id = a.tenant_id AND c.game_instance_id = a.game_instance_id
                    AND c.region_id = a.region_id AND c.region_epoch = a.region_epoch
                    AND c.namespace_id = a.namespace_id AND c.actor_id = a.actor_id
                    AND c.source_kind = 'PLAYER'
                    AND (c.state = 'WAITING' OR c.batch_id = r.open_batch_id)
                    AND (c.session_id <> s.session_id OR c.binding_generation <> s.binding_generation
                      OR c.front_end_generation <> s.front_end_generation OR c.session_sequence <= ?)
                ) prior
                LEFT JOIN LATERAL (
                  SELECT o.actor_id, o.display_name, o.room_instance_id, o.place_stale, os.away, count(*) OVER () AS total
                  FROM gs_command_actor o CROSS JOIN LATERAL (
                    SELECT * FROM gs_command_session
                    WHERE tenant_id = o.tenant_id AND game_instance_id = o.game_instance_id
                      AND namespace_id = o.namespace_id AND actor_id = o.actor_id AND end_reason IS NULL
                    LIMIT 1
                  ) os
                  WHERE ? AND o.tenant_id = a.tenant_id AND o.game_instance_id = a.game_instance_id
                    AND o.region_id = a.region_id AND o.region_epoch = a.region_epoch
                    AND o.room_instance_id = CASE WHEN ? THEN ? ELSE coalesce(a.room_instance_id, ?) END AND o.actor_id <> a.actor_id
                    AND o.display_name IS NOT NULL AND NOT o.place_stale
                    AND o.open_binding_generation IS NOT NULL
                    AND o.open_binding_generation = os.binding_generation
                    AND (? OR lower(o.display_name) = lower(?))
                  ORDER BY o.actor_id LIMIT 20
                ) here ON true
                WHERE r.tenant_id = ? AND r.game_instance_id = ? AND r.region_id = ? AND r.region_epoch = ?
                  AND a.namespace_id = ? AND a.actor_id = ?
                  AND s.subject_id = ? AND s.session_id = ? AND s.binding_generation = ?
                  AND s.connection_server = ? AND s.front_end_generation = ? AND s.end_reason IS NULL
                """,
                target.lastStepSequence(),
                !inventory,
                corrected,
                room,
                room,
                examination.isEmpty(),
                examination.strip(),
                UUID.fromString(player.getTenantId()),
                UUID.fromString(player.getGameInstanceId()),
                target.regionId(),
                target.epoch(),
                UUID.fromString(player.getPlayableStateNamespaceId()),
                UUID.fromString(player.getCharacterId()),
                UUID.fromString(player.getAccountId()),
                UUID.fromString(holder.getSessionId()),
                new BigInteger(holder.getBindingGeneration()),
                target.server(),
                holder.getFrontEndGeneration())
            .fetch();
    if (rows.isEmpty() || !stillServed.getAsBoolean()) return Pending.STOPPED;
    var row = rows.getFirst();
    if (!"ACTIVE".equals(row.get("state", String.class)))
      throw Status.UNAVAILABLE.asRuntimeException();
    long tick = row.get("last_tick", Long.class);
    LookDecision decision = decide(row, target.lastStepSequence(), deadline);
    if (decision == LookDecision.WAIT)
      return Boolean.TRUE.equals(row.get("inherited", Boolean.class))
          ? Pending.WAIT_INHERITED
          : Pending.WAIT;
    if (decision == LookDecision.STEP_UNDER_WAY) return Pending.STEP_UNDER_WAY;
    if (deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();

    if (!corrected && row.get("own_room") != null) room = row.get("own_room", Long.class);
    var floor = floor(target, tick, room);
    var work = span(row.get("entity_work_tick", Long.class), tick);
    long finished = finished(row, target);
    if (inventory) {
      var read = LookRead.newBuilder().setPlayer(player).setFloor(floor).setWork(work);
      var inventoryResult =
          logic.inventory(ResolveInventoryRequest.newBuilder().setRead(read).build(), deadline);
      if (!stillServed.getAsBoolean()) return Pending.STOPPED;
      if (deadline.isExpired()
          || !CommandTransitions.provesFloor(floor, work, inventoryResult.getProof()))
        throw Status.UNAVAILABLE.asRuntimeException();
      return new View(
          room, PlayerOutput.message(RegionalText.inventory(inventoryResult)), finished);
    }
    var others =
        rows.stream().filter(r -> r.get("actor_id") != null).map(RegionAudience::actor).toList();
    var request = request(target, floor, row, locale);
    if (!examination.isEmpty()) request = request.toBuilder().setInspect(true).build();
    var response = typed.look(request, deadline);
    if (!stillServed.getAsBoolean()) return Pending.STOPPED;
    if (deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    long actual = response.getCorrectedRoomInstanceId();
    if (actual == 0) {
      int more = others.isEmpty() ? 0 : row.get("total", Integer.class) - others.size();
      var view =
          view(request, response, RegionalText.players(others, more), target.postMove(), finished);
      if (examination.isEmpty()) return view;
      return new View(
          view.room(),
          RoomInspection.output(examination, response.getSubjectsList(), others),
          finished);
    }
    // World knows the player is elsewhere. The people read above belong to the wrong room, so
    // read once more from the start with the right one.
    if (corrected || actual < 0 || actual == room)
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    return resolve(target, actual, true, locale, deadline, stillServed, false, examination);
  }

  private static LookDecision decide(Record row, long lastStepSequence, Deadline deadline) {
    var steps = new ArrayList<PrecedingStep>(3);
    if (row.get("last_settled_sequence", Long.class) < lastStepSequence) {
      steps.add(new PrecedingStep(Step.UNSAVED, 0));
    }
    if (Boolean.TRUE.equals(row.get("sealed", Boolean.class))) {
      steps.add(new PrecedingStep(Step.SEALED, 0));
    }
    Long first = row.get("first_step", Long.class);
    if (first != null) steps.add(new PrecedingStep(Step.WAITING, first));
    return CommandTransitions.look(
        steps, Math.incrementExact(row.get("last_tick", Long.class)), deadline.isExpired());
  }

  private static LookFloor floor(Target target, long tick, long room) {
    return LookFloor.newBuilder()
        .setRegion(
            CommandRegion.newBuilder()
                .setTenantId(target.player().getTenantId())
                .setGameInstanceId(target.player().getGameInstanceId())
                .setRegionId(target.regionId().toString()))
        .setRegionEpoch(target.epoch())
        .setCommittedTick(tick)
        .setRoomInstanceId(room)
        .build();
  }

  private static long finished(Record row, Target target) {
    Long waiting = row.get("first_waiting", Long.class);
    return waiting == null ? target.lastStepSequence() : waiting - 1;
  }

  private static ResolveRegionLookRequest request(
      Target target, LookFloor floor, Record row, String locale) {
    long tick = floor.getCommittedTick();
    return ResolveRegionLookRequest.newBuilder()
        .setPlayer(target.player())
        .setFloor(floor)
        .setWorld(span(row.get("world_work_tick", Long.class), tick))
        .setEntity(span(row.get("entity_work_tick", Long.class), tick))
        .setPreferredLocale(locale)
        .build();
  }

  // The same checks as one LOOK, for every mover in one snapshot. Each lookup is by key, and the
  // first mover in each room brings the people there for the others.
  private static final String ARRIVALS =
      """
      WITH mover AS MATERIALIZED (
        SELECT q.n, r.state, r.last_tick, r.world_work_tick, r.entity_work_tick, a.tenant_id, a.game_instance_id,
               a.region_id, a.region_epoch, a.room_instance_id AS own_room, a.last_settled_sequence,
               a.display_name IS NOT NULL AND NOT a.place_stale AS listed, a.actor_id AS own_actor,
               prior.sealed, prior.first_step, prior.first_waiting,
               min(q.n) OVER (PARTITION BY a.room_instance_id) AS lead
        FROM jsonb_to_recordset(?::jsonb) q(n int, ns uuid, actor uuid, subject uuid, session uuid,
          generation numeric, server text, front_end bigint, last_step bigint, room bigint)
        CROSS JOIN LATERAL (
          SELECT * FROM gs_command_region
          WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ? AND region_epoch = ? OFFSET 0
        ) r
        CROSS JOIN LATERAL (
          SELECT * FROM gs_command_actor
          WHERE tenant_id = r.tenant_id AND game_instance_id = r.game_instance_id
            AND namespace_id = q.ns AND actor_id = q.actor OFFSET 0
        ) a
        CROSS JOIN LATERAL (
          SELECT * FROM gs_command_session
          WHERE tenant_id = r.tenant_id AND game_instance_id = r.game_instance_id
            AND namespace_id = q.ns AND actor_id = q.actor OFFSET 0
        ) s
        CROSS JOIN LATERAL (
          SELECT bool_or(c.state = 'IN_BATCH') AS sealed,
                 min(c.session_sequence) FILTER (WHERE c.state = 'WAITING' AND c.own) AS first_waiting,
                 min(c.first_tick) FILTER (WHERE c.state = 'WAITING') AS first_step
          FROM (
            SELECT w.*, w.session_id = s.session_id AND w.binding_generation = s.binding_generation
                AND w.front_end_generation = s.front_end_generation AS own
            FROM gs_region_command w
            WHERE w.tenant_id = a.tenant_id AND w.game_instance_id = a.game_instance_id
              AND w.region_id = a.region_id AND w.region_epoch = a.region_epoch
              AND w.namespace_id = a.namespace_id AND w.actor_id = a.actor_id
          ) c
          WHERE c.source_kind = 'PLAYER' AND (c.state = 'WAITING' OR c.batch_id = r.open_batch_id)
            AND (NOT c.own OR c.session_sequence <= q.last_step)
        ) prior
        WHERE a.region_id = r.region_id AND a.region_epoch = r.region_epoch AND a.room_instance_id = q.room
          AND s.binding_generation = a.open_binding_generation AND s.subject_id = q.subject
          AND s.session_id = q.session AND s.binding_generation = q.generation
          AND s.connection_server = q.server AND s.front_end_generation = q.front_end
          AND s.end_reason IS NULL
      )
      SELECT m.n, m.lead, m.state, m.last_tick, m.world_work_tick, m.entity_work_tick, m.last_settled_sequence,
             m.sealed, m.first_step, m.first_waiting, m.listed, m.own_actor, here.*
      FROM mover m
      LEFT JOIN LATERAL (
        SELECT o.actor_id, o.display_name, o.room_instance_id, o.place_stale, os.away, count(*) OVER () AS total
        FROM gs_command_actor o CROSS JOIN LATERAL (
          SELECT * FROM gs_command_session
          WHERE tenant_id = o.tenant_id AND game_instance_id = o.game_instance_id
            AND namespace_id = o.namespace_id AND actor_id = o.actor_id AND end_reason IS NULL
          LIMIT 1
        ) os
        WHERE m.n = m.lead AND o.tenant_id = m.tenant_id AND o.game_instance_id = m.game_instance_id
          AND o.region_id = m.region_id AND o.region_epoch = m.region_epoch
          AND o.room_instance_id = m.own_room AND o.display_name IS NOT NULL AND NOT o.place_stale
          AND o.open_binding_generation IS NOT NULL
          AND o.open_binding_generation = os.binding_generation
        ORDER BY o.actor_id LIMIT 21
      ) here ON true
      ORDER BY m.n, here.actor_id
      """;

  /** Anyone without a clear answer gets none. Their step has already been confirmed. */
  private List<Optional<View>> together(
      List<Arrival> arrivals,
      Deadline deadline,
      RegionLookSnapshotLoan loan,
      RegionLookWorkerCustody custody) {
    var players = JsonNodeFactory.instance.arrayNode();
    for (int n = 0; n < arrivals.size(); n++) {
      var target = arrivals.get(n).target();
      var holder = target.holder();
      players
          .addObject()
          .put("n", n)
          .put("ns", target.player().getPlayableStateNamespaceId())
          .put("actor", target.player().getCharacterId())
          .put("subject", target.player().getAccountId())
          .put("session", holder.getSessionId())
          .put("generation", new BigInteger(holder.getBindingGeneration()))
          .put("server", target.server())
          .put("front_end", holder.getFrontEndGeneration())
          .put("last_step", target.lastStepSequence())
          .put("room", arrivals.get(n).room());
    }
    // One batch belongs to one region and epoch. A mover from any other finds no row.
    var region = arrivals.getFirst().target();
    // Only this snapshot borrows SQL, entirely on its arrival worker. jOOQ uses the
    // same loan; the original provider returns it once, before the Game Logic read.
    var rows =
        loan.read(
            dsl.configuration().connectionProvider(),
            () -> custody.canContinue(!deadline.isExpired()),
            connection ->
                timed(
                        dsl.configuration().derive(new DefaultConnectionProvider(connection)),
                        deadline)
                    .resultQuery(
                        ARRIVALS,
                        players.toString(),
                        UUID.fromString(region.player().getTenantId()),
                        UUID.fromString(region.player().getGameInstanceId()),
                        region.regionId(),
                        region.epoch())
                    .fetch()
                    .intoGroups(row -> row.get("n", Integer.class)));
    var asked = new ArrayList<Integer>();
    var requests = ResolveRegionLooksRequest.newBuilder();
    for (int n = 0; n < arrivals.size(); n++) {
      var arrival = arrivals.get(n);
      var own = rows.get(n);
      if (own == null) continue;
      var row = own.getFirst();
      if (!"ACTIVE".equals(row.get("state", String.class))
          || decide(row, arrival.target().lastStepSequence(), deadline) != LookDecision.READ)
        continue;
      asked.add(n);
      var floor = floor(arrival.target(), row.get("last_tick", Long.class), arrival.room());
      requests.addLooks(request(arrival.target(), floor, row, arrival.locale()));
    }
    var views =
        new ArrayList<Optional<View>>(Collections.nCopies(arrivals.size(), Optional.empty()));
    if (asked.isEmpty() || !custody.canContinue(!deadline.isExpired())) return views;
    var response = logic.looks(requests.build(), deadline);
    if (response.getAnswersCount() != asked.size()
        || !response.getUnknownFields().asMap().isEmpty())
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    for (int i = 0; i < asked.size(); i++) {
      int n = asked.get(i);
      var answer = response.getAnswers(i);
      // Empty, or World has a newer room for this player.
      if (!answer.hasLook()) continue;
      var row = rows.get(n).getFirst();
      var target = arrivals.get(n).target();
      try {
        views.set(
            n,
            Optional.of(
                view(
                    requests.getLooks(i),
                    answer,
                    others(row, rows.get(row.get("lead", Integer.class))),
                    true,
                    finished(row, target))));
      } catch (StatusRuntimeException unproven) {
        // Only this player goes without.
      }
    }
    return views;
  }

  /** The people in the room as this player sees them, without the player. */
  private static String others(Record self, List<Record> here) {
    var people =
        here.stream()
            .filter(r -> r.get("actor_id") != null)
            .filter(r -> !Objects.equals(r.get("actor_id"), self.get("own_actor")))
            .limit(20)
            .map(RegionAudience::actor)
            .toList();
    int total =
        here.getFirst().get("actor_id") == null ? 0 : here.getFirst().get("total", Integer.class);
    if (self.get("listed", Boolean.class)) total--;
    return RegionalText.players(people, Math.max(0, total - people.size()));
  }

  private static LookWorkSpan span(long work, long tick) {
    return LookWorkSpan.newBuilder().setLastWorkTick(work).setNoLaterWorkThroughTick(tick).build();
  }

  private View view(
      ResolveRegionLookRequest request,
      ResolveRegionLookResponse response,
      String players,
      boolean postMove,
      long finished) {
    var look = response.getLook();
    var room = look.getRoomInstance();
    long actual = request.getFloor().getRoomInstanceId();
    var read = LookRead.newBuilder().setFloor(request.getFloor()).setPlayer(request.getPlayer());
    RegionLookEvidence.requireProof(read.setWork(request.getWorld()).build(), response.getWorld());
    RegionLookEvidence.requireProof(
        read.setWork(request.getEntity()).build(), response.getEntity());
    if (!response.getUnknownFields().asMap().isEmpty()
        || !look.getUnknownFields().asMap().isEmpty()
        || look.hasError()
        || !room.getUnknownFields().asMap().isEmpty()
        || !room.getTenantId().equals(request.getPlayer().getTenantId())
        || !room.getGameInstanceId().equals(request.getPlayer().getGameInstanceId())
        || !room.getRoomInstanceId().equals("R-" + actual)
        || !look.getWorldSnapshotId().equals(response.getWorld().getComponentVersion())
        || !look.getEntitySnapshotId().equals(response.getEntity().getComponentVersion())
        || look.getLookSnapshotId().isBlank()
        || look.getRoomName().isBlank()) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    return new View(
        actual,
        PlayerOutput.view(
            LookViewOutput.from(
                    look,
                    true,
                    postMove
                        ? LookViewOutput.RefreshReason.MOVE_REFRESH
                        : LookViewOutput.RefreshReason.EXPLICIT_LOOK)
                .withRoomSubjects(players, response.getRoomDetailsList())),
        finished);
  }
}
