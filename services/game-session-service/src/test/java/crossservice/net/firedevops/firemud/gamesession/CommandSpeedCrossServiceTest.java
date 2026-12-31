package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import net.firedevops.firemud.gamesession.CommandScenario.Mode;
import net.firedevops.firemud.gamesession.testsupport.GameplayAsyncAssertions;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Use the locked Gradle wrapper with Docker and {@code :game-session-service:crossServiceTest
 * --tests '*CommandSpeedCrossServiceTest.quick' --rerun -i}. Quick checks twelve moves, then one
 * tick with one and fifty serially queued moves in separate fresh fixtures.
 *
 * <p>Set FIREMUD_COMMAND_SPEED=full and select the full method for idle worlds and the closed loop
 * (ten seconds of offers plus drain). Set it to steady and select the steady method for one command
 * per player per second until cutoff, even with a previous command outstanding.
 * FIREMUD_SPEED_PLAYERS, FIREMUD_SPEED_WORLDS and FIREMUD_SPEED_SECONDS default to 10, 1 and 10.
 * The steady report compares outstanding commands after the first and last full seconds.
 *
 * <p>Each row owns fresh services and stores. MOVE waits for its durable result (10 ms polling).
 * LOOK waits for a room view. Only quick work counts have limits. Time is diagnostic.
 */
@Execution(ExecutionMode.SAME_THREAD)
class CommandSpeedCrossServiceTest {
  @Test
  void regionalWalk(@TempDir Path scratch) throws Exception {
    try (var driver = new RegionalCommandDriver(scratch)) {
      driver.enter(1, 1);
      driver.verifyOrder();
    }
  }

  /** Run both arrival patterns on one named machine, with fresh databases for each row. */
  @ParameterizedTest
  @EnabledIfEnvironmentVariable(named = "FIREMUD_COMMAND_SPEED", matches = "regional")
  @EnumSource(SteadyLoad.Arrival.class)
  void regionalOneWorld(SteadyLoad.Arrival arrival, @TempDir Path scratch) throws Exception {
    regional(50, 1, arrival, scratch);
  }

  @ParameterizedTest
  @EnabledIfEnvironmentVariable(named = "FIREMUD_COMMAND_SPEED", matches = "regional")
  @EnumSource(SteadyLoad.Arrival.class)
  void regionalTenWorlds(SteadyLoad.Arrival arrival, @TempDir Path scratch) throws Exception {
    regional(1000, 10, arrival, scratch);
  }

  private void regional(int players, int worlds, SteadyLoad.Arrival arrival, Path scratch)
      throws Exception {
    int seconds = Integer.parseInt(System.getenv().getOrDefault("FIREMUD_SPEED_SECONDS", "300"));
    if (seconds < 4 || seconds % 4 != 0)
      throw new IllegalArgumentException("Use complete four-second cycles");
    String machine = java.net.InetAddress.getLocalHost().getHostName();
    var scenario = new CommandScenario(players, worlds, Mode.STEADY);
    try (var driver = new RegionalCommandDriver(scratch)) {
      var result = SteadyLoad.run(driver, scenario, seconds, arrival);
      System.out.printf(
          "REGIONAL SPEED machine=%s processors=%d %s rooms/world=3000 seconds=%d arrival=%s %s%n",
          machine,
          Runtime.getRuntime().availableProcessors(),
          scenario,
          seconds,
          arrival,
          "items".equals(System.getenv("FIREMUD_SPEED_MIX"))
              ? result.report().replace("MOVE", "ACTION").replace("moves/s", "actions/s")
              : result.report());
      assertEquals(players * seconds, result.sent());
      driver.verify(result.sent(), result.sent() - result.looks());
    }
  }

  @Test
  void quick() throws Exception {
    Properties limits = new Properties();
    try (var input =
        CommandSpeedCrossServiceTest.class.getResourceAsStream("/command-speed.properties")) {
      limits.load(input);
    }
    assertTrue(
        DockerClientFactory.instance().isDockerAvailable(),
        "Quick command speed check requires Docker");
    var quick = measure(new CommandScenario(1, 1, Mode.QUICK));
    var one = measure(new CommandScenario(1, 1, Mode.BATCH));
    var fifty = measure(new CommandScenario(50, 1, Mode.BATCH));
    for (String counter : new String[] {"sql.game-session", "transactions", "redis", "grpc"}) {
      for (String prefix : new String[] {"", "batch.1.", "batch.50."}) {
        assertTrue(
            limits.containsKey(prefix + counter), "Missing work limit for " + prefix + counter);
      }
    }
    System.out.println(
        "COMMAND SPEED batch growth (50 minus 1) "
            + CommandScenario.delta(one.counts(), fifty.counts()));
    checkCounts(quick, one, fifty, limits);
  }

  @Test
  void blockedAdmissionReleasesItsWorkerBeforeTheLockIsLifted() throws Exception {
    var scenario = new CommandScenario(1, 1, Mode.BATCH);
    withDriver(
        scenario,
        (driver, postgres) -> {
          scenario.enter(driver);
          // Close the blocker first on test failure, so a regression cannot hang test teardown.
          try (var runner = Executors.newVirtualThreadPerTaskExecutor();
              var blocker = postgres.createConnection("");
              var sql = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            sql.execute("LOCK TABLE gameplay_command IN ACCESS EXCLUSIVE MODE");
            long budget = TimeUnit.MILLISECONDS.toNanos(CommandWork.NETWORK_MS + 5000L);
            long limit = System.nanoTime() + budget;
            var result = runner.submit(() -> scenario.ticks(driver, Duration.ofSeconds(2)));
            String waiting =
                """
                SELECT count(*) FROM pg_locks
                WHERE relation = 'gameplay_command'::regclass AND NOT granted
                  AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                """;
            BooleanSupplier blocked =
                () -> {
                  try (var rows = sql.executeQuery(waiting)) {
                    return rows.next() && rows.getInt(1) > 0;
                  } catch (java.sql.SQLException failed) {
                    throw new IllegalStateException(failed);
                  }
                };
            GameplayAsyncAssertions.assertEventually(
                "admission blocked on gameplay_command", Duration.ofSeconds(4), blocked);
            var stalled = result.get(limit - System.nanoTime(), TimeUnit.NANOSECONDS);
            assertTrue(stalled.jammed());
            assertEquals(1, stalled.unanswered());
            assertTrue(stalled.samples().isEmpty());
            // Interrupt closes the virtual thread's socket. PostgreSQL may notice later.
            // Keep the lock until the server has stopped waiting, within the same deadline.
            GameplayAsyncAssertions.assertEventually(
                "cancelled admission left PostgreSQL",
                Duration.ofNanos(limit - System.nanoTime()),
                () -> !blocked.getAsBoolean());
            blocker.rollback();
          }
          return null;
        });
  }

  static Stream<CommandScenario> scenarios() {
    return Stream.concat(
        Stream.of(1, 100).map(worlds -> new CommandScenario(0, worlds, Mode.IDLE)),
        Stream.of(1, 4, 16)
            .flatMap(worlds ->
                Stream.of(1, 10, 50, 200, 500)
                    .map(players -> new CommandScenario(players, worlds, Mode.CLOSED_LOOP))));
  }

  @ParameterizedTest
  @EnabledIfEnvironmentVariable(named = "FIREMUD_COMMAND_SPEED", matches = "full")
  @MethodSource("scenarios")
  void full(CommandScenario scenario) throws Exception {
    measure(scenario);
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "FIREMUD_COMMAND_SPEED", matches = "steady")
  void steady() throws Exception {
    var env = System.getenv();
    int seconds = Integer.parseInt(env.getOrDefault("FIREMUD_SPEED_SECONDS", "10"));
    var scenario =
        new CommandScenario(
            Integer.parseInt(env.getOrDefault("FIREMUD_SPEED_PLAYERS", "10")),
            Integer.parseInt(env.getOrDefault("FIREMUD_SPEED_WORLDS", "1")),
            Mode.STEADY);
    var result =
        withDriver(scenario, (driver, postgres) -> SteadyLoad.run(driver, scenario, seconds));
    System.out.println("COMMAND SPEED " + scenario + " seconds=" + seconds + " " + result.report());
  }

  private static CommandScenario.Result measure(CommandScenario scenario) throws Exception {
    return withDriver(
        scenario,
        (driver, postgres) -> {
          var result = scenario.run(driver);
          System.out.println(
              "COMMAND SPEED "
                  + scenario
                  + " "
                  + result.report(scenario.mode() == Mode.BATCH || scenario.mode() == Mode.IDLE));
          return result;
        });
  }

  @FunctionalInterface
  private interface Run<T> {
    T run(CommandDriver driver, PostgreSQLContainer<?> postgres) throws Exception;
  }

  private static <T> T withDriver(CommandScenario scenario, Run<T> run) throws Exception {
    try (var network = Network.newNetwork();
        var postgres =
            new PostgreSQLContainer<>(TestContainerImages.postgres())
                .withDatabaseName("firemud")
                .withCommand("postgres", "-c", "statement_timeout=" + CommandWork.STATEMENT_MS);
        var redis =
            new GenericContainer<>(TestContainerImages.redis())
                .withExposedPorts(6379)
                .withNetwork(network)
                .withNetworkAliases("coord")
                .withCommand(
                    "redis-server",
                    "--appendonly",
                    "yes",
                    "--appendfsync",
                    "everysec",
                    "--repl-diskless-sync-delay",
                    "0");
        var replica =
            new GenericContainer<>(TestContainerImages.redis())
                .withExposedPorts(6379)
                .withNetwork(network)
                .withCommand("redis-server", "--replicaof", "coord", "6379")) {
      postgres.start();
      redis.start();
      replica.start();
      try (var reader = postgres.createConnection("");
          var driver = new TickCommandDriver(postgres, redis, reader, scenario.mode())) {
        if (!driver.supports(scenario)) {
          System.out.println("COMMAND SPEED UNSUPPORTED " + scenario);
        }
        return run.run(driver, postgres);
      }
    }
  }

  static void checkCounts(
      CommandScenario.Result quick,
      CommandScenario.Result one,
      CommandScenario.Result fifty,
      Properties limits) {
    assertEquals(CommandScenario.FIXED_SAMPLES, quick.samples().size(), "Incomplete quick run");
    assertEquals(1, one.samples().size(), "Incomplete single-move tick");
    assertEquals(1, fifty.samples().size(), "Incomplete 50-move tick");
    var extra = CommandScenario.delta(one.counts(), fifty.counts());
    var totals = new TreeMap<>(quick.counts());
    one.counts().forEach((name, count) -> totals.put("batch.1." + name, count));
    fifty.counts().forEach((name, count) -> totals.put("batch.50." + name, count));
    extra.forEach((name, count) -> totals.put("batch.growth." + name, count));
    for (String name : limits.stringPropertyNames()) {
      assertTrue(totals.containsKey(name), "Unknown counter " + name);
      BigDecimal limit = new BigDecimal(limits.getProperty(name));
      int divisor = quick.counts().containsKey(name) ? quick.samples().size() : 1;
      BigDecimal allowed = limit.multiply(BigDecimal.valueOf(divisor));
      long actual = totals.get(name);
      if (!name.startsWith("batch.growth.")) {
        assertTrue(actual > 0, "No work recorded for " + name);
      }
      assertTrue(
          BigDecimal.valueOf(actual).compareTo(allowed) <= 0,
          () -> name + " measured " + actual + " total, allowed " + allowed);
    }
  }
}
