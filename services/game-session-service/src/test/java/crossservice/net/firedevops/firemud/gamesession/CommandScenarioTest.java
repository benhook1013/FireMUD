package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.stream.LongStream;
import net.firedevops.firemud.gamesession.CommandDriver.Command;
import net.firedevops.firemud.gamesession.CommandScenario.Mode;
import org.junit.jupiter.api.Test;
import org.opentest4j.TestAbortedException;
import org.testcontainers.DockerClientFactory;

class CommandScenarioTest {
  @Test
  void refusedMoveRetriesInTheSameDirectionAndLeavesOneUnansweredOnStall() throws Exception {
    List<Command> moves = new ArrayList<>();
    var driver =
        new StubDriver() {
          @Override
          public boolean send(int player, Command direction) throws InterruptedException {
            moves.add(direction);
            if (moves.size() == 3) {
              new CountDownLatch(1).await();
            }
            return moves.size() == 2;
          }
        };
    var result = new CommandScenario(1, 1, Mode.CLOSED_LOOP).run(driver, Duration.ofSeconds(1));
    assertTrue(result.jammed());
    assertEquals(List.of(Command.NORTH, Command.NORTH, Command.SOUTH), moves);
    assertEquals(1, result.refused());
    assertEquals(1, result.unanswered());
    assertEquals(1, result.samples().size());
  }

  @Test
  void idleWorldMeasuresTicksWithoutSendingMoves() throws Exception {
    var result = new CommandScenario(0, 100, Mode.IDLE).run(new StubDriver());
    assertEquals(100, result.samples().size());
    assertEquals(100, result.counts().get("ticks").longValue());
  }

  @Test
  void percentilesUseNearestRanksAmongCompletedMoves() {
    var samples = LongStream.rangeClosed(1, 100).map(n -> n * 1_000_000).boxed().toList();
    var result = new CommandScenario.Result(true, 9, 8, 1_000_000_000L, samples, Map.of());
    assertEquals("50.00ms", result.percentile(50));
    assertEquals("95.00ms", result.percentile(95));
    assertEquals("99.00ms", result.percentile(99));
  }

  @Test
  void comparesExactWorkEvenIfEveryMoveTakesAnHour() {
    var result =
        new CommandScenario.Result(
            false,
            0,
            0,
            Duration.ofHours(12).toNanos(),
            Collections.nCopies(CommandScenario.FIXED_SAMPLES, Duration.ofHours(1).toNanos()),
            Map.of("sql.game-session", 18L));
    var tick =
        new CommandScenario.Result(
            false, 0, 0, 100, List.of(100L), Map.of("sql.game-session", 18L));
    var limits = new Properties();
    CommandSpeedCrossServiceTest.checkCounts(result, tick, tick, limits);
    limits.setProperty("sql.game-session", "1.5");
    CommandSpeedCrossServiceTest.checkCounts(result, tick, tick, limits);
    limits.setProperty("sql.game-session", "1.49");
    assertThrows(
        AssertionError.class,
        () -> CommandSpeedCrossServiceTest.checkCounts(result, tick, tick, limits));
  }

  @Test
  void quickFailsWithoutDocker() {
    try (var docker = mockStatic(DockerClientFactory.class)) {
      var unavailable = mock(DockerClientFactory.class);
      docker.when(DockerClientFactory::instance).thenReturn(unavailable);
      var failure =
          assertThrows(AssertionError.class, () -> new CommandSpeedCrossServiceTest().quick());
      assertTrue(failure.getMessage().contains("requires Docker"));
    }
  }

  @Test
  void unsupportedCasesCannotProducePassingResults() {
    var driver =
        new StubDriver() {
          @Override
          public boolean supports(CommandScenario scenario) {
            return false;
          }
        };
    assertThrows(AssertionError.class, () -> new CommandScenario(50, 1, Mode.BATCH).run(driver));
    assertThrows(
        TestAbortedException.class, () -> new CommandScenario(0, 100, Mode.IDLE).run(driver));
    assertThrows(
        TestAbortedException.class,
        () -> SteadyLoad.run(driver, new CommandScenario(2, 1, Mode.STEADY), 2));
  }

  @Test
  void serialBatchCountsOnlyTheSingleTick() throws Exception {
    var driver =
        new StubDriver() {
          private int queued;
          private long work;

          @Override
          public void queueMove(int player) {
            assertEquals(queued, player);
            queued++;
            work += 10;
          }

          @Override
          public void tick(int world) {
            assertEquals(0, world);
            assertEquals(50, queued);
            work += 3;
          }

          @Override
          public Map<String, Long> counts() {
            return Map.of("sql.game-session", work);
          }
        };
    var result = new CommandScenario(50, 1, Mode.BATCH).run(driver);
    assertEquals(1, result.samples().size());
    assertEquals(Map.of("sql.game-session", 3L), result.counts());
  }

  @Test
  void batchTotalsAndGrowthHaveIndependentLimits() {
    var quick =
        new CommandScenario.Result(
            false, 0, 0, 10, Collections.nCopies(12, 1L), Map.of("redis", 24L));
    var one = new CommandScenario.Result(false, 0, 0, 10, List.of(10L), Map.of("redis", 4L));
    var fifty = new CommandScenario.Result(false, 0, 0, 20, List.of(20L), Map.of("redis", 12L));
    for (var entry :
        Map.of("batch.1.redis", 4, "batch.50.redis", 12, "batch.growth.redis", 8).entrySet()) {
      var limits = new Properties();
      limits.setProperty(entry.getKey(), entry.getValue().toString());
      CommandSpeedCrossServiceTest.checkCounts(quick, one, fifty, limits);
      limits.setProperty(entry.getKey(), Integer.toString(entry.getValue() - 1));
      assertThrows(
          AssertionError.class,
          () -> CommandSpeedCrossServiceTest.checkCounts(quick, one, fifty, limits));
    }
  }

  @Test
  void simultaneousOffersShareOneStartAndSeparateAnswerTimes() throws Exception {
    assertEquals(0L, SteadyLoad.Arrival.TOGETHER.offset(999, 1000));
    assertEquals(999_000_000L, SteadyLoad.Arrival.SPREAD.offset(999, 1000));
    assertEquals(
        "99.00ms",
        SteadyLoad.p99(
            java.util.stream.LongStream.rangeClosed(1, 100)
                .map(i -> i * 1_000_000L)
                .boxed()
                .toList()));
    var result =
        SteadyLoad.run(
            new StubDriver() {
              @Override
              public boolean send(int player, Command command) {
                return true;
              }
            },
            new CommandScenario(4, 1, Mode.STEADY),
            1,
            SteadyLoad.Arrival.TOGETHER);
    assertEquals(4, result.sent());
    assertEquals(2, result.views());
    assertEquals(4, result.stats().samples().size());
  }

  @Test
  void steadyOffersTheNextCommandEvenIfTheLastIsUnanswered() throws Exception {
    var driver =
        new StubDriver() {
          @Override
          public boolean send(int player, Command command) throws InterruptedException {
            if (player == 1) {
              new CountDownLatch(1).await();
            }
            return command == Command.LOOK;
          }
        };
    var result = SteadyLoad.run(driver, new CommandScenario(2, 1, Mode.STEADY), 2);
    assertEquals(4, result.sent());
    assertEquals(2, result.looks());
    assertEquals(1, result.views());
    assertEquals(1, result.stats().samples().size());
    assertEquals(1, result.stats().refused());
    assertEquals(2, result.stats().unanswered());
    assertEquals(List.of(1, 2), result.waiting());
    assertEquals("yes", result.growth());
  }

  private static class StubDriver implements CommandDriver {
    private long ticks;

    @Override
    public void enter(int players, int worlds) {
      ticks = 100;
    }

    @Override
    public boolean send(int player, Command direction) throws InterruptedException {
      throw new AssertionError("Unexpected move");
    }

    @Override
    public boolean supports(CommandScenario scenario) {
      return true;
    }

    @Override
    public void queueMove(int player) {
      throw new AssertionError("Unexpected batch");
    }

    @Override
    public void tick(int world) {
      ticks++;
    }

    @Override
    public Map<String, Long> counts() {
      return Map.of("ticks", ticks);
    }

    @Override
    public void close() {}
  }
}
