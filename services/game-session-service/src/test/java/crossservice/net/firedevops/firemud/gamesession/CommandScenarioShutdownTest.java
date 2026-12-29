package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class CommandScenarioShutdownTest {
  @Test
  void discoversGenuineWorkerFailureAfterFinalPoll() {
    var failure = new AssertionError("Synthetic worker failure");
    var driver = new ShutdownDriver(failure);
    var observed = assertThrows(ExecutionException.class, () -> run(driver));
    assertSame(failure, observed.getCause());
    assertTrue(driver.interrupted.get());
  }

  @Test
  void expectedCancellationPreservesFrozenResult() throws Exception {
    var driver = new ShutdownDriver(null);
    var result = run(driver);
    assertTrue(driver.interrupted.get());
    assertTrue(result.jammed());
    assertEquals(0, result.refused());
    assertEquals(1, result.unanswered());
    assertTrue(result.samples().isEmpty());
    assertEquals(Map.of("synthetic", 0L), result.counts());
  }

  private static CommandScenario.Result run(ShutdownDriver driver) throws Exception {
    return new CommandScenario(1, 1, CommandScenario.Mode.CLOSED_LOOP).run(driver, Duration.ZERO);
  }

  private static final class ShutdownDriver implements CommandDriver {
    private final CountDownLatch entered = new CountDownLatch(1);
    private final AtomicBoolean interrupted = new AtomicBoolean();
    private final AssertionError failure;
    private int snapshots;

    ShutdownDriver(AssertionError failure) {
      this.failure = failure;
    }

    @Override
    public boolean supports(CommandScenario scenario) {
      return true;
    }

    @Override
    public void enter(int players, int worlds) {}

    @Override
    public boolean send(int player, Command command) throws InterruptedException {
      entered.countDown();
      try {
        if (!new CountDownLatch(1).await(2, TimeUnit.SECONDS)) {
          throw new AssertionError("Synthetic worker was not cancelled");
        }
        throw new AssertionError("Unexpected completion");
      } catch (InterruptedException signal) {
        interrupted.set(true);
        if (failure != null) throw failure;
        throw signal;
      }
    }

    @Override
    public Map<String, Long> counts() {
      if (++snapshots == 2) {
        try {
          assertTrue(entered.await(2, TimeUnit.SECONDS));
        } catch (InterruptedException signal) {
          Thread.currentThread().interrupt();
          throw new AssertionError(signal);
        }
      }
      return Map.of("synthetic", interrupted.get() ? 1L : 0L);
    }

    @Override
    public void queueMove(int player) {
      throw new AssertionError("Unexpected operation");
    }

    @Override
    public void tick(int world) {
      throw new AssertionError("Unexpected operation");
    }

    @Override
    public void close() {}
  }
}
