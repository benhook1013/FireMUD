package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class CommandScenarioTest {
  @Test
  void refusedMoveRetriesInTheSameDirectionAndLeavesOneUnansweredOnStall() throws Exception {
    List<String> moves = new ArrayList<>();
    var driver =
        new StubDriver() {
          @Override
          public boolean move(int player, String direction) throws InterruptedException {
            moves.add(direction);
            if (moves.size() == 3) {
              new CountDownLatch(1).await();
            }
            return moves.size() == 2;
          }
        };
    var result = new CommandScenario(1, 1, false).run(driver, Duration.ofSeconds(1));
    assertTrue(result.jammed());
    assertEquals(List.of("north", "north", "south"), moves);
    assertEquals(1, result.refused());
    assertEquals(1, result.unanswered());
    assertEquals(1, result.samples().size());
  }

  @Test
  void idleWorldMeasuresTicksWithoutSendingMoves() throws Exception {
    var result = new CommandScenario(0, 1, false).run(new StubDriver());
    assertEquals(CommandScenario.FIXED_SAMPLES, result.samples().size());
    assertEquals(CommandScenario.FIXED_SAMPLES, result.counts().get("ticks").longValue());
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
    var limits = new Properties();
    CommandSpeedCrossServiceTest.checkCounts(result, limits);
    limits.setProperty("sql.game-session", "1.5");
    CommandSpeedCrossServiceTest.checkCounts(result, limits);
    limits.setProperty("sql.game-session", "1.49");
    assertThrows(
        AssertionError.class, () -> CommandSpeedCrossServiceTest.checkCounts(result, limits));
  }

  private static class StubDriver implements CommandDriver {
    private long ticks;

    @Override
    public void enter(int players, int worlds) {
      ticks = 100;
    }

    @Override
    public boolean move(int player, String direction) throws InterruptedException {
      throw new AssertionError("Unexpected move");
    }

    @Override
    public void idleTick() {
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
