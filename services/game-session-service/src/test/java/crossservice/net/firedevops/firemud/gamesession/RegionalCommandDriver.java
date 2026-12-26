package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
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
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * From the authenticated command boundary to the acknowledged notice. No timed login, lobby or
 * socket.
 */
final class RegionalCommandDriver implements CommandDriver {
  private static final Path WORLD =
      Path.of("../world-management-service/src/main/resources/db/migration");
  private static final String SERVER = "speed";
  private final Path scratch;
  private final PostgreSQLContainer<?> pg =
      new PostgreSQLContainer<>(TestContainerImages.postgres());
  private final GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);
  private final ArrayDeque<AutoCloseable> cleanup = new ArrayDeque<>();
  private final List<RegionPlayerCommands> players = new ArrayList<>();
  private final LongAdder submitted = new LongAdder();
  private final LongAdder answers = new LongAdder();
  private final LongAdder applied = new LongAdder();
  private final LongAdder refused = new LongAdder();
  private final LongAdder queries = new LongAdder();
  private final ConcurrentLinkedQueue<Long> work = new ConcurrentLinkedQueue<>();
  private DSLContext db;
  private DSLContext world;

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

  private static String prefix(Path path, String stop) throws Exception {
    String sql = Files.readString(path);
    return sql.substring(0, sql.indexOf(stop)).replace("${serviceSchema}", "speed");
  }

  private void populate(int count, int worlds) throws Exception {
    Flyway.configure()
        .dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
        .schemas("world_management_service")
        .defaultSchema("world_management_service")
        .placeholders(Map.of("serviceSchema", "world_management_service"))
        .locations(
            "filesystem:" + WORLD.toAbsolutePath().normalize(),
            "filesystem:"
                + Path.of("../common-saga/src/main/resources/db/migration/saga")
                    .toAbsolutePath()
                    .normalize())
        .load()
        .migrate();
    try (var connection = pg.createConnection("");
        var sql = connection.createStatement()) {
      sql.execute("create schema speed");
      sql.execute("set search_path to speed,world_management_service,public");
      var seed = Files.readString(Path.of("src/test/resources/regional-speed.sql"));
      sql.execute(
          seed.replace(":players", Integer.toString(count))
              .replace(":worlds", Integer.toString(worlds)));
      sql.execute(
          prefix(
              WORLD.resolve("V1078__world_player_movement.sql"),
              "DROP TRIGGER trg_world_guard_initial_character_location"));
      sql.execute(
          prefix(
              WORLD.resolve("V1081__region_move_answers.sql"),
              "INSERT INTO world_runtime_family_classification"));
      sql.execute(
          "create trigger guard before update on character_location for each row execute function world_guard_character_movement()");
      sql.execute(
          prefix(
              Path.of("src/main/resources/db/migration/V1094__region_commands.sql"),
              "INSERT INTO game_session_runtime_family_classification"));
      sql.execute("analyze");
    }
  }

  @Override
  public void enter(int count, int worlds) throws Exception {
    cleanup.push(pg);
    cleanup.push(redis);
    pg.start();
    redis.start();
    populate(count, worlds);
    db = DSL.using(pool("speed", 12), SQLDialect.POSTGRES);
    var reserve = DSL.using(pool("speed", 6), SQLDialect.POSTGRES);
    new CommandHistory(reserve, Duration.ofSeconds(5)).prepare();
    var worldPool = pool("speed,world_management_service,public", 12);
    world = DSL.using(worldPool, SQLDialect.POSTGRES);
    var entities = DSL.using(pool("speed", 10), SQLDialect.POSTGRES);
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
    var events = new RegionConnections(SERVER, a -> HolderEvidence.NOT_SERVED, a -> {});
    var connection = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
    connection.afterPropertiesSet();
    cleanup.push(connection::destroy);
    var leases = new RegionalLeaseOwner(new StringRedisTemplate(connection), recovery);
    cleanup.push(leases);
    var workers = Executors.newScheduledThreadPool(8, Thread.ofVirtual().factory());
    cleanup.push(workers::shutdownNow);
    var intake = new RegionIntake(events::serves, commands::save, workers, 64);
    var settings = new RegionSettings(250, 80, 60000, 8, 2, 4, 4, 3, 256, 128, 8);
    var scheduler =
        new RegionScheduler(timed(commands), recovery, leases, events, services.calls(), settings);
    cleanup.push(scheduler);
    scheduler.start();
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
      var address = scope.address(region, p.getSessionId(), "1");
      var resume =
          commands.open(
              owner,
              address,
              p.getPlayableStateNamespaceId(),
              p.getCharacterId(),
              p.getAccountId(),
              32);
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
              intake,
              look,
              workers,
              () -> scope.owner(region, 1).orElseThrow());
      events.open(player);
      players.add(player);
    }
    // Establish channels outside the measured interval and finish one round trip.
    assertTrue(send(0, Command.LOOK));
    assertTrue(send(0, Command.NORTH));
    assertTrue(send(0, Command.SOUTH));
    Thread.sleep(1100);
    work.clear();
  }

  private RegionCommands timed(PostgresRegionCommands commands) {
    return new RegionCommands() {
      private final Map<CommandTurn, Long> starts = new ConcurrentHashMap<>();

      @Override
      public Map<CommandTurn, PlanMovesRequest> pickOrAdvance(
          List<CommandTurn> due, Budget budget) {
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
        var result = commands.finish(owner, batch, answers);
        Long start = starts.remove(batch.turn());
        if (start != null) work.add(System.nanoTime() - start);
        return result;
      }
    };
  }

  @Override
  public boolean send(int player, Command command) throws Exception {
    var result = new CompletableFuture<Boolean>();
    String text = command.name().toLowerCase(java.util.Locale.ROOT);
    boolean step = command != Command.LOOK;
    var input =
        step
            ? new TextCommand(TextCommandType.MOVE, List.of(text), text)
            : new TextCommand(TextCommandType.LOOK, List.of(), text);
    submitted.increment();
    if (!players
        .get(player)
        .receive(
            input,
            r -> {
              boolean success = r.commandResult().accepted();
              if (!success) refused.increment();
              else if (step) applied.increment();
              answers.increment();
              result.complete(success);
              return true;
            })) throw new IllegalStateException("No command handler");
    return result.get(10, TimeUnit.SECONDS);
  }

  void verifyOrder() throws Exception {
    var player = players.getFirst();
    for (boolean twoSteps : List.of(false, true)) {
      var north = new CompletableFuture<Boolean>();
      var east = new CompletableFuture<Boolean>();
      var look = new CompletableFuture<String>();
      long before = queries.sum();
      assertTrue(
          player.receive(
              new TextCommand(TextCommandType.MOVE, List.of("north"), "north"),
              result -> north.complete(result.commandResult().accepted())));
      if (twoSteps) {
        assertTrue(
            player.receive(
                new TextCommand(TextCommandType.MOVE, List.of("east"), "east"),
                result -> east.complete(result.commandResult().accepted())));
      }
      assertTrue(
          player.receive(
              new TextCommand(TextCommandType.LOOK, List.of(), "look"),
              result -> {
                if (result.outputs().getFirst().payload() instanceof LookViewOutput view)
                  return look.complete(view.roomId());
                return look.complete("Refused");
              }));
      assertTrue(north.get(5, TimeUnit.SECONDS));
      assertEquals("R-10002", look.get(5, TimeUnit.SECONDS));
      assertTrue(
          queries.sum() - before <= 8,
          "Session rechecks plus the two remote reads must fit ten queries");
      if (twoSteps) {
        assertTrue(!east.isDone(), "LOOK must be returned during the walking delay");
        assertTrue(east.get(5, TimeUnit.SECONDS));
      } else assertTrue(send(0, Command.SOUTH));
      Thread.sleep(1100);
    }
    assertEquals(6, world.fetchCount(DSL.table("world_player_movement_receipt")));
    assertEquals(
        0,
        db.fetchSingle(
                """
                select count(*) from (
                  select tick_id-lag(tick_id) over (order by result_version) as gap
                  from gs_command_history where state='APPLIED'
                ) steps where gap<4
                """)
            .get(0, Integer.class));
  }

  void verify(int moves) throws Exception {
    long start = System.nanoTime();
    while (answers.sum() < submitted.sum()
        && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10)) Thread.sleep(10);
    long receipts = world.fetchCount(DSL.table("world_player_movement_receipt"));
    System.out.printf(
        "REGIONAL SPEED post-drain answers=%d submitted=%d applied=%d refused=%d receipts=%d active-tick-p99=%s%n",
        answers.sum(),
        submitted.sum(),
        applied.sum(),
        refused.sum(),
        receipts,
        SteadyLoad.p99(List.copyOf(work)));
    assertEquals(submitted.sum(), answers.sum());
    assertEquals(0, refused.sum());
    assertEquals(moves + 2L, applied.sum());
    assertEquals(applied.sum(), receipts);
    assertEquals(
        0,
        world.fetchCount(
            DSL.table("character_location l join players p on l.character_id=p.actor"),
            DSL.condition("l.runtime_room_instance_id<>p.room")));
  }

  @Override
  public Map<String, Long> counts() {
    return Map.of(
        "session.look.queries", queries.sum(), "answered", answers.sum(), "moved", applied.sum());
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
