package net.firedevops.firemud.gamesession.region;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Deadline;
import io.grpc.Status;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.LookDecision;
import net.firedevops.firemud.common.command.CommandTransitions.PrecedingStep;
import net.firedevops.firemud.common.command.CommandTransitions.Step;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamesession.client.RegionLookClient;
import net.firedevops.firemud.gamesession.command.text.LookTextRenderer;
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
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.postgresql.jdbc.PgStatement;

/** One LOOK attempt. The connection retries WAIT on a save or finish, outside the input reader. */
public final class RegionPlayerLook {
  // Each attempt runs on a virtual thread. Wait for its world before borrowing server capacity.
  private final Semaphore server = new Semaphore(64, true);
  private final ConcurrentHashMap<String, Semaphore> worlds = new ConcurrentHashMap<>();
  private final DSLContext dsl;
  private final RegionLookClient logic;
  private final boolean postMoveLookEnabled;
  private final LookTextRenderer renderer = new LookTextRenderer();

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

  public Outcome attempt(
      Target target, long room, String locale, Deadline deadline, BooleanSupplier stillServed) {
    return read(target, room, locale, deadline, stillServed, false);
  }

  public Outcome inventory(
      Target target, long room, Deadline deadline, BooleanSupplier stillServed) {
    return read(target, room, "", deadline, stillServed, true);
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
      boolean inventory) {
    if (deadline.isExpired()) return Pending.STEP_UNDER_WAY;
    var world =
        worlds.computeIfAbsent(
            target.player().getGameInstanceId(), ignored -> new Semaphore(16, true));
    acquire(world, deadline);
    try {
      acquire(server, deadline);
      try {
        return resolve(target, room, false, locale, deadline, stillServed, inventory);
      } finally {
        server.release();
      }
    } finally {
      world.release();
    }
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

  private Outcome resolve(
      Target target,
      long room,
      boolean corrected,
      String locale,
      Deadline deadline,
      BooleanSupplier stillServed,
      boolean inventory) {
    if (!stillServed.getAsBoolean()) return Pending.STOPPED;
    var player = target.player();
    var holder = target.holder();
    // Saved steps survive transfer, but the sequence restarts on the new binding. Only
    // steps from this binding can have been typed after this LOOK.
    // The same statement names the other people here, so they belong to the tick we describe.
    if (deadline.isExpired()) return Pending.STEP_UNDER_WAY;
    var rows =
        dsl.configuration()
            .deriveAppending(
                ExecuteListener.onExecuteStart(ctx -> {
                  // Pool checkout and statement preparation consume the same two seconds.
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
            .dsl()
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
                  SELECT o.actor_id, o.display_name, o.room_instance_id, os.away, count(*) OVER () AS total
                  FROM gs_command_actor o CROSS JOIN LATERAL (
                    SELECT * FROM gs_command_session
                    WHERE tenant_id = o.tenant_id AND game_instance_id = o.game_instance_id
                      AND namespace_id = o.namespace_id AND actor_id = o.actor_id AND end_reason IS NULL
                    LIMIT 1
                  ) os
                  WHERE ? AND o.tenant_id = a.tenant_id AND o.game_instance_id = a.game_instance_id
                    AND o.region_id = a.region_id AND o.region_epoch = a.region_epoch
                    AND o.room_instance_id = CASE WHEN ? THEN ? ELSE coalesce(a.room_instance_id, ?) END AND o.actor_id <> a.actor_id
                    AND o.display_name IS NOT NULL
                    AND o.open_binding_generation IS NOT NULL
                    AND o.open_binding_generation = os.binding_generation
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
    var steps = new ArrayList<PrecedingStep>(3);
    if (row.get("last_settled_sequence", Long.class) < target.lastStepSequence()) {
      steps.add(new PrecedingStep(Step.UNSAVED, 0));
    }
    if (Boolean.TRUE.equals(row.get("sealed", Boolean.class))) {
      steps.add(new PrecedingStep(Step.SEALED, 0));
    }
    Long first = row.get("first_step", Long.class);
    if (first != null) steps.add(new PrecedingStep(Step.WAITING, first));
    LookDecision decision =
        CommandTransitions.look(steps, Math.incrementExact(tick), deadline.isExpired());
    if (decision == LookDecision.WAIT)
      return Boolean.TRUE.equals(row.get("inherited", Boolean.class))
          ? Pending.WAIT_INHERITED
          : Pending.WAIT;
    if (decision == LookDecision.STEP_UNDER_WAY) return Pending.STEP_UNDER_WAY;
    if (deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();

    if (!corrected && row.get("own_room") != null) room = row.get("own_room", Long.class);
    var floor =
        LookFloor.newBuilder()
            .setRegion(
                CommandRegion.newBuilder()
                    .setTenantId(player.getTenantId())
                    .setGameInstanceId(player.getGameInstanceId())
                    .setRegionId(target.regionId().toString()))
            .setRegionEpoch(target.epoch())
            .setCommittedTick(tick)
            .setRoomInstanceId(room)
            .build();
    var work = span(row.get("entity_work_tick", Long.class), tick);
    Long waiting = row.get("first_waiting", Long.class);
    long finished = waiting == null ? target.lastStepSequence() : waiting - 1;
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
    var request =
        ResolveRegionLookRequest.newBuilder()
            .addAllActors(others)
            .setOthers(others.isEmpty() ? 0 : row.get("total", Integer.class) - others.size())
            .setPlayer(player)
            .setFloor(floor)
            .setWorld(span(row.get("world_work_tick", Long.class), tick))
            .setEntity(work)
            .setPreferredLocale(locale)
            .build();
    var response = logic.look(request, deadline);
    if (!stillServed.getAsBoolean()) return Pending.STOPPED;
    if (deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    var view = view(request, response, target.postMove(), finished);
    if (view.room() == room) return view;
    // World knows the player is elsewhere. The people named above belong to the wrong room, so
    // read once more from the start with the right one.
    if (corrected) throw Status.FAILED_PRECONDITION.asRuntimeException();
    return resolve(target, view.room(), true, locale, deadline, stillServed, false);
  }

  private static LookWorkSpan span(long work, long tick) {
    return LookWorkSpan.newBuilder().setLastWorkTick(work).setNoLaterWorkThroughTick(tick).build();
  }

  private View view(
      ResolveRegionLookRequest request,
      ResolveRegionLookResponse response,
      boolean postMove,
      long finished) {
    var look = response.getLook();
    var room = look.getRoomInstance();
    // Game Logic may have followed one World correction. No other floor field may change.
    long actual = response.getWorld().getFloor().getRoomInstanceId();
    var corrected = request.getFloor().toBuilder().setRoomInstanceId(actual).build();
    var read = LookRead.newBuilder().setFloor(corrected).setPlayer(request.getPlayer());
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
        postMove
            ? renderer.toPlayerOutput(look, true, LookViewOutput.RefreshReason.MOVE_REFRESH)
            : renderer.toPlayerOutput(look),
        finished);
  }
}
