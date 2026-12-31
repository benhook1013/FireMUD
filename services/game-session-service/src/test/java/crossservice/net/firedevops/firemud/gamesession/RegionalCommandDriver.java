package net.firedevops.firemud.gamesession;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.presentation.LookViewOutput;
import net.firedevops.firemud.gamesession.region.CommandHistory;
import net.firedevops.firemud.gamesession.region.PostgresRegionCommands;
import net.firedevops.firemud.gamesession.region.RegionCommands;
import net.firedevops.firemud.gamesession.region.RegionConnections;
import net.firedevops.firemud.gamesession.region.RegionIntake;
import net.firedevops.firemud.gamesession.region.RegionPlayerCommands;
import net.firedevops.firemud.gamesession.region.RegionRoster;
import net.firedevops.firemud.gamesession.region.RegionScheduler;
import net.firedevops.firemud.gamesession.region.RegionSettings;
import net.firedevops.firemud.gamesession.region.RegionalSpeedServices;
import net.firedevops.firemud.gamesession.repository.RegionalLeaseOwner;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * From the authenticated command boundary to the acknowledged notice. No timed login, lobby or
 * socket.
 */
final class RegionalCommandDriver implements CommandDriver {
  private static final String SERVER = "speed";
  private final Path scratch;
  private final PostgreSQLContainer<?> pg =
      new PostgreSQLContainer<>(TestContainerImages.postgres());
  private final GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);
  private final ArrayDeque<AutoCloseable> cleanup = new ArrayDeque<>();
  private final List<RegionPlayerCommands> players = new ArrayList<>();
  private final List<ReplyWriter> replyWriters = new ArrayList<>();
  private final LongAdder submitted = new LongAdder();
  private final LongAdder answers = new LongAdder();
  private final LongAdder applied = new LongAdder();
  private final LongAdder refused = new LongAdder();
  private final LongAdder destinations = new LongAdder();
  private final LongAdder queries = new LongAdder();
  private final ConcurrentLinkedQueue<Long> work = new ConcurrentLinkedQueue<>();
  private DSLContext db;
  private DSLContext world;
  private Restart restart;
  // Publish the whole workload choice to senders at once. Zero means steps only.
  private volatile int mixedWorlds;
  private final ConcurrentLinkedQueue<Long> stepLatency = new ConcurrentLinkedQueue<>();
  private final LongAdder speech = new LongAdder();
  private final LongAdder things = new LongAdder();

  private static final class ReplyWriter {
    private final ArrayDeque<Runnable> pending = new ArrayDeque<>();

    synchronized void enqueue(Runnable reply) {
      pending.addLast(reply);
      if (pending.size() == 1) startNext();
    }

    private void startNext() {
      Runnable reply = pending.getFirst();
      Thread.startVirtualThread(() -> {
        try {
          reply.run();
        } finally {
          synchronized (this) {
            pending.removeFirst();
            if (!pending.isEmpty()) startNext();
          }
        }
      });
    }
  }

  @FunctionalInterface
  private interface Restart {
    void run() throws Exception;
  }

  private enum Selection {
    RUNNING,
    PAUSE_AFTER_MOVE,
    PAUSED
  }

  private volatile Selection selection = Selection.RUNNING;

  RegionalCommandDriver(Path scratch) {
    this.scratch = scratch;
  }

  @Override
  public boolean supports(CommandScenario scenario) {
    return scenario.mode() == CommandScenario.Mode.STEADY
        || scenario.mode() == CommandScenario.Mode.QUICK;
  }

  private HikariDataSource pool(String path, int size) {
    var pool = new HikariDataSource();
    pool.setJdbcUrl(pg.getJdbcUrl());
    pool.setUsername(pg.getUsername());
    pool.setPassword(pg.getPassword());
    pool.setConnectionInitSql("SET search_path TO " + path);
    pool.setMaximumPoolSize(size);
    pool.setMinimumIdle(1);
    pool.setConnectionTimeout(2000);
    cleanup.push(pool);
    return pool;
  }

  @Override
  public void enter(int count, int worlds) throws Exception {
    cleanup.push(pg);
    cleanup.push(redis);
    pg.start();
    redis.start();
    RegionalSpeedServices.populate(pg, count, worlds, Optional.empty());
    db = DSL.using(pool("speed", 12), SQLDialect.POSTGRES);
    var reserve = DSL.using(pool("speed", 6), SQLDialect.POSTGRES);
    new CommandHistory(reserve, Duration.ofSeconds(5)).prepare();
    var worldPool = pool("speed,world_management_service,public", 12);
    world = DSL.using(worldPool, SQLDialect.POSTGRES);
    var entityPool = pool("speed", 10);
    if (count >= 5 && "items".equals(System.getenv("FIREMUD_SPEED_MIX"))) {
      RegionalSpeedServices.lamps(entityPool, worlds);
      mixedWorlds = worlds;
    }
    var entities = DSL.using(entityPool, SQLDialect.POSTGRES);
    var scope = new RegionRoster(reserve, SERVER, 250);
    var instances = new ArrayList<UUID>();
    for (var w : db.fetch("select * from worlds order by id")) {
      var region =
          CommandRegion.newBuilder()
              .setTenantId(w.get("tenant", String.class))
              .setGameInstanceId(w.get("instance", String.class))
              .setRegionId(w.get("region", String.class))
              .build();
      scope.assigned(region, 1);
      instances.add(w.get("instance", UUID.class));
    }
    var services = new RegionalSpeedServices(scratch, worldPool, entities, instances);
    cleanup.push(services);
    var commands = new PostgresRegionCommands(db, SERVER, scope::targets, Duration.ofSeconds(5));
    var recovery =
        new PostgresRegionCommands(reserve, SERVER, scope::targets, Duration.ofSeconds(5));
    var events =
        new RegionConnections(
            RegionRoster.CONNECTION_SERVER, a -> HolderEvidence.NOT_SERVED, a -> {});
    var connection = RegionalSpeedServices.coordination(redis);
    cleanup.push(connection::destroy);
    var coordination = new StringRedisTemplate(connection);
    var leases = new RegionalLeaseOwner(coordination, recovery);
    cleanup.push(leases);
    var workers = Executors.newScheduledThreadPool(8, Thread.ofVirtual().factory());
    cleanup.push(workers::shutdownNow);
    var intake = new RegionIntake(events::serves, commands::save, workers, 64);
    var settings = new RegionSettings(250, 80, 60000, 8, 2, 4, 4, 3, 256, 128, 8);
    var scheduler =
        new RegionScheduler(timed(commands), recovery, leases, events, services.calls(), settings);
    cleanup.push(scheduler);
    scheduler.start();
    var activeScheduler = new java.util.concurrent.atomic.AtomicReference<>(scheduler);
    restart =
        () -> {
          // Kill only the scheduler. The originating connection stays live on the front end.
          scheduler.close();
          cleanup.remove(scheduler);
          leases.close();
          cleanup.remove(leases);
          var restored = new RegionRoster(reserve, SERVER, settings.intervalMs());
          var resumed =
              new PostgresRegionCommands(reserve, SERVER, restored::targets, Duration.ofSeconds(5));
          var next = new RegionalLeaseOwner(coordination, resumed);
          cleanup.push(next);
          var replacement =
              new RegionScheduler(
                  timed(commands), resumed, next, events, services.calls(), settings);
          cleanup.push(replacement);
          selection = Selection.RUNNING;
          replacement.start();
          activeScheduler.set(replacement);
        };
    long start = System.nanoTime();
    while (db.fetchCount(DSL.table("gs_command_region"), DSL.condition("state='ACTIVE'"))
        < worlds) {
      if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(30))
        throw new IllegalStateException(
            "Scheduler did not activate every region: "
                + db.fetch("select state,count(*) from gs_command_region group by state"));
      Thread.sleep(100);
    }
    var look =
        services.look(
            DSL.using(
                db.configuration()
                    .deriveAppending(
                        org.jooq.ExecuteListener.onExecuteStart(c -> queries.increment()))));
    for (var row : db.fetch("select * from players order by player")) {
      var region =
          CommandRegion.newBuilder()
              .setTenantId(row.get("tenant", String.class))
              .setGameInstanceId(row.get("instance", String.class))
              .setRegionId(row.get("region", String.class))
              .build();
      var owner = scope.owner(region, 1).orElseThrow();
      var p =
          PlayerExecutionContext.newBuilder()
              .setTenantId(region.getTenantId())
              .setGameInstanceId(region.getGameInstanceId())
              .setPlayableStateScope("SHARED")
              .setPlayableStateNamespaceId(row.get("namespace", String.class))
              .setCharacterId(row.get("actor", String.class))
              .setAccountId(row.get("account", String.class))
              .setRealmId(row.get("realm", String.class))
              .setSessionId(row.get("session", String.class))
              .setRequestId(UUID.randomUUID().toString())
              .build();
      var address = scope.address(owner, p.getSessionId(), "1");
      var resume =
          commands.open(
              owner,
              address,
              p.getPlayableStateNamespaceId(),
              p.getCharacterId(),
              p.getAccountId(),
              32,
              new PostgresRegionCommands.Placement(
                  "Actor" + players.size(), row.get("room", Long.class), 0, 1));
      var context =
          new RegionPlayerCommands.Binding(
              address,
              p,
              row.get("room", Long.class),
              resume.lastSettledSequence(),
              resume.path(),
              1000);
      var player =
          new RegionPlayerCommands(
              context,
              owner,
              () -> true,
              () -> activeScheduler.get().waiting(region),
              intake,
              look,
              workers,
              () -> scope.owner(region, 1).orElseThrow());
      player.observe(ignored -> true, () -> false);
      events.open(player);
      players.add(player);
      replyWriters.add(new ReplyWriter());
    }
    // Establish channels outside the measured interval and finish one round trip.
    assertTrue(send(0, Command.LOOK));
    assertTrue(send(0, Command.NORTH));
    assertTrue(send(0, Command.SOUTH));
    Thread.sleep(1100);
    work.clear();
    stepLatency.clear();
  }

  private RegionCommands timed(PostgresRegionCommands commands) {
    return new RegionCommands() {
      private final Map<CommandTurn, Long> starts = new ConcurrentHashMap<>();

      @Override
      public Map<CommandTurn, PlanMovesRequest> pickOrAdvance(
          List<CommandTurn> due, Budget budget) {
        // An omitted turn means busy. Leave intake, renewal and notice delivery running.
        if (selection == Selection.PAUSED) return Map.of();
        long start = System.nanoTime();
        var result = commands.pickOrAdvance(due, budget);
        result.forEach((turn, pick) -> {
          if (pick.getMovesCount() > 0) starts.putIfAbsent(turn, start);
        });
        return result;
      }

      @Override
      public Optional<Sealed> seal(PlanMovesRequest picked, PlanMovesResponse planned) {
        return commands.seal(picked, planned);
      }

      @Override
      public List<Outcome> finish(
          RegionOwner owner, Sealed batch, Optional<MoveBatchAnswers> answers) {
        // Arm before commit so the notice cannot wake the test ahead of the barrier.
        if (selection == Selection.PAUSE_AFTER_MOVE) selection = Selection.PAUSED;
        return measured(batch, commands.finish(owner, batch, answers));
      }

      @Override
      public List<Outcome> finishItems(
          RegionOwner owner,
          Sealed batch,
          Optional<MoveBatchAnswers> answers,
          ItemBatchAnswers items) {
        return measured(batch, commands.finishItems(owner, batch, answers, items));
      }

      private List<Outcome> measured(Sealed batch, List<Outcome> result) {
        Long start = starts.remove(batch.turn());
        if (start != null) work.add(System.nanoTime() - start);
        return result;
      }
    };
  }

  @Override
  public boolean send(int player, Command command) throws Exception {
    return sendAt(player, command, System.nanoTime());
  }

  boolean sendAt(int player, Command command, long due) throws Exception {
    var response = new CompletableFuture<Boolean>();
    String text = command.name().toLowerCase(java.util.Locale.ROOT);
    boolean action = command != Command.LOOK;
    // Use the same fixed arrivals and LOOK share as the walk-only run.
    // In every world 60% of actors walk, 20% speak and 20% alternate GET and DROP.
    int worlds = mixedWorlds;
    int group = worlds > 0 ? (player / worlds) % 5 : 0;
    TextCommand input;
    if (!action) input = new TextCommand(TextCommandType.LOOK, List.of(), text);
    else if (group == 3)
      input = new TextCommand(TextCommandType.SAY, List.of("hello"), "say hello");
    else if (group == 4) {
      var kind = command == Command.NORTH ? TextCommandType.GET : TextCommandType.DROP;
      input = new TextCommand(kind, List.of("lamp"), kind.name() + " lamp");
    } else input = new TextCommand(TextCommandType.MOVE, List.of(text), text);
    submitted.increment();
    // The writer must drain even after the load generator stops waiting at cutoff.
    RegionPlayerCommands.QueuedAnswer writer =
        prepare -> {
          replyWriters
              .get(player)
              .enqueue(() -> {
                try {
                  var reply = prepare.get().atWrite();
                  boolean success = reply.commandResult().accepted();
                  if (!success) refused.increment();
                  else if (input.type() == TextCommandType.MOVE) {
                    stepLatency.add(System.nanoTime() - due);
                    applied.increment();
                    if (reply.outputs().stream()
                        .anyMatch(output -> output.payload() instanceof LookViewOutput))
                      destinations.increment();
                  } else if (input.type() == TextCommandType.SAY) speech.increment();
                  else if (action) things.increment();
                  answers.increment();
                  response.complete(success);
                } catch (Throwable failure) {
                  response.completeExceptionally(failure);
                  throw failure;
                }
              });
          return true;
        };
    if (!players.get(player).receive(input, writer))
      throw new IllegalStateException("No command handler");
    return response.get(10, TimeUnit.SECONDS);
  }

  void verifyOrder() throws Exception {
    var player = players.getFirst();
    for (boolean twoSteps : List.of(false, true)) {
      var north = new CompletableFuture<Boolean>();
      var east = new CompletableFuture<Boolean>();
      var look = new CompletableFuture<String>();
      var completionOrder = new ConcurrentLinkedQueue<TextCommandType>();
      long queryCountBefore = queries.sum();
      assertTrue(
          player.receive(
              new TextCommand(TextCommandType.MOVE, List.of("north"), "north"),
              result -> north.complete(result.commandResult().accepted())));
      if (twoSteps) {
        assertTrue(
            player.receive(
                new TextCommand(TextCommandType.MOVE, List.of("east"), "east"),
                result -> {
                  completionOrder.add(TextCommandType.MOVE);
                  return east.complete(result.commandResult().accepted());
                }));
      }
      assertTrue(
          player.receive(
              new TextCommand(TextCommandType.LOOK, List.of(), "look"),
              result -> {
                completionOrder.add(TextCommandType.LOOK);
                if (result.outputs().getFirst().payload() instanceof LookViewOutput view)
                  return look.complete(view.roomId());
                return look.complete("Refused");
              }));
      assertTrue(north.get(5, TimeUnit.SECONDS));
      assertEquals("R-10002", look.get(5, TimeUnit.SECONDS));
      assertTrue(
          queries.sum() - queryCountBefore <= 8,
          "Session rechecks plus the two remote reads must fit ten queries");
      if (twoSteps) {
        assertTrue(east.get(5, TimeUnit.SECONDS));
        assertEquals(
            TextCommandType.LOOK,
            completionOrder.peek(),
            "LOOK must be returned during the walking delay");
      } else {
        long before = destinations.sum();
        assertTrue(send(0, Command.SOUTH));
        assertEquals(before + 1, destinations.sum());
      }
      Thread.sleep(1100);
    }
    selection = Selection.PAUSE_AFTER_MOVE;
    var first = new CompletableFuture<Boolean>();
    var second = new CompletableFuture<Boolean>();
    assertTrue(
        player.receive(
            new TextCommand(TextCommandType.MOVE, List.of("north"), "north"),
            r -> first.complete(r.commandResult().accepted())));
    assertTrue(
        player.receive(
            new TextCommand(TextCommandType.MOVE, List.of("south"), "south"),
            r -> second.complete(r.commandResult().accepted())));
    assertTrue(first.get(5, TimeUnit.SECONDS));
    assertEquals(Selection.PAUSED, selection);
    // SOUTH may have been submitted separately and still be committing.
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() ->
            assertEquals(
                1,
                db.fetchCount(DSL.table("gs_region_command"), DSL.condition("state='WAITING'"))));
    restart.run();
    assertTrue(second.get(10, TimeUnit.SECONDS));
    assertEquals(
        2L, db.fetchSingle("select owner_count from gs_command_region").get(0, Long.class));
    assertEquals(8, world.fetchCount(DSL.table("world_player_movement_receipt")));
    verifyPace();
  }

  private void verifyPace() {
    assertEquals(
        0,
        db.fetchSingle(
                """
                select count(*) from (
                  select tick_id-lag(tick_id) over (partition by tenant_id,game_instance_id,actor_id order by result_version) as gap
                  from gs_command_history where state='APPLIED' and result_version is not null
                ) steps where gap<4
                """)
            .get(0, Integer.class));
  }

  void verify(int sent, int moves) throws Exception {
    long start = System.nanoTime();
    while (answers.sum() < submitted.sum()
        && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10)) Thread.sleep(10);
    long receipts = world.fetchCount(DSL.table("world_player_movement_receipt"));
    System.out.printf(
        "REGIONAL SPEED post-drain answers=%d submitted=%d applied=%d refused=%d receipts=%d destinations=%d active-tick-p99=%s%n",
        answers.sum(),
        submitted.sum(),
        applied.sum(),
        refused.sum(),
        receipts,
        destinations.sum(),
        SteadyLoad.p99(List.copyOf(work)));
    // The three warmup commands are outside the timed arrivals.
    assertEquals(sent + 3L, submitted.sum());
    assertEquals(submitted.sum(), answers.sum());
    assertEquals(0, refused.sum());
    assertEquals(moves + 2L, applied.sum() + speech.sum() + things.sum());
    if (mixedWorlds > 0) {
      assertEquals(moves / 5, speech.sum());
      assertEquals(moves / 5, things.sum());
      assertEquals(things.sum(), db.fetchCount(DSL.table("entity_item_change")));
      assertEquals(
          players.size() / 5,
          db.fetchCount(DSL.table("entity_item"), DSL.condition("room_instance_id is not null")));
      assertEquals(
          0, db.fetchCount(DSL.table("entity_item"), DSL.condition("room_instance_id is null")));
      System.out.printf(
          "MIXED post-drain steps=%d items=%d speech=%d due-to-answer MOVE-p99=%s%n",
          applied.sum() - 2, things.sum(), speech.sum(), SteadyLoad.p99(List.copyOf(stepLatency)));
    }
    assertEquals(applied.sum(), receipts);
    verifyPace();
    assertEquals(
        0,
        world.fetchCount(
            DSL.table("character_location l join players p on l.character_id=p.actor"),
            DSL.condition("l.runtime_room_instance_id<>p.room")));
  }

  @Override
  public Map<String, Long> counts() {
    return Map.of(
        "session.look.queries",
        queries.sum(),
        "answered",
        answers.sum(),
        "moved",
        applied.sum(),
        "destinations",
        destinations.sum());
  }

  @Override
  public void queueMove(int player) {
    throw new UnsupportedOperationException("Use the scheduler's batch test");
  }

  @Override
  public void tick(int world) {
    throw new UnsupportedOperationException("The scheduler owns this clock");
  }

  @Override
  public void close() throws Exception {
    Exception failure = null;
    while (!cleanup.isEmpty()) {
      try {
        cleanup.pop().close();
      } catch (Exception e) {
        failure = e;
      }
    }
    if (failure != null) throw failure;
  }
}
