package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.Properties;
import java.util.stream.Stream;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * With Docker, run the locked Gradle wrapper with {@code :game-session-service:crossServiceTest
 * --tests '*CommandSpeedCrossServiceTest.quick' --rerun -i}. The quick case measures twelve
 * alternating moves in a single world with immediate ticks only. For all loads, set
 * FIREMUD_COMMAND_SPEED=full and select {@code *CommandSpeedCrossServiceTest.full}. Each row owns
 * fresh services, stores and a Redis replica. Distribute the total players round-robin across the
 * requested worlds, sending moves for ten seconds and then draining outstanding commands.
 *
 * <p>Latency includes the wait for a durable answer, sampled every 10 ms. Rates include drain time.
 * Work per command includes refusals and outstanding requests. Only quick counts are checked.
 */
@Testcontainers(disabledWithoutDocker = true)
@Execution(ExecutionMode.SAME_THREAD)
class CommandSpeedCrossServiceTest {
  @Test
  void quick() throws Exception {
    Properties limits = new Properties();
    try (var input =
        CommandSpeedCrossServiceTest.class.getResourceAsStream("/command-speed.properties")) {
      limits.load(input);
    }
    checkCounts(measure(new CommandScenario(1, 1, true)), limits);
  }

  static Stream<CommandScenario> scenarios() {
    return Stream.concat(
        Stream.of(new CommandScenario(0, 1, false)),
        Stream.of(1, 4, 16)
            .flatMap(worlds ->
                Stream.of(1, 10, 50, 200, 500)
                    .map(players -> new CommandScenario(players, worlds, false))));
  }

  @ParameterizedTest
  @EnabledIfEnvironmentVariable(named = "FIREMUD_COMMAND_SPEED", matches = "full")
  @MethodSource("scenarios")
  void full(CommandScenario scenario) throws Exception {
    measure(scenario);
  }

  private static CommandScenario.Result measure(CommandScenario scenario) throws Exception {
    try (var network = Network.newNetwork();
        var postgres =
            new PostgreSQLContainer<>(TestContainerImages.postgres()).withDatabaseName("firemud");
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
          var driver =
              new TickCommandDriver(
                  postgres, redis, reader, !scenario.quick() && scenario.players() > 0)) {
        var result = scenario.run(driver);
        System.out.println(
            "COMMAND SPEED " + scenario + " " + result.report(scenario.players() == 0));
        return result;
      }
    }
  }

  static void checkCounts(CommandScenario.Result result, Properties limits) {
    assertEquals(CommandScenario.FIXED_SAMPLES, result.samples().size(), "Incomplete quick run");
    for (String name : limits.stringPropertyNames()) {
      assertTrue(result.counts().containsKey(name), "Unknown counter " + name);
      BigDecimal limit = new BigDecimal(limits.getProperty(name));
      BigDecimal allowed = limit.multiply(BigDecimal.valueOf(result.samples().size()));
      long actual = result.counts().get(name);
      assertTrue(
          BigDecimal.valueOf(actual).compareTo(allowed) <= 0,
          () ->
              name
                  + " measured "
                  + actual
                  + " total, allowed "
                  + allowed
                  + " ("
                  + limit
                  + " per move)");
    }
  }
}
