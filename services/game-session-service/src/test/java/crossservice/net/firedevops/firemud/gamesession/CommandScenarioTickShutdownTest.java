package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.SocketException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.springframework.dao.DataAccessResourceFailureException;

class CommandScenarioTickShutdownTest {
  @Test
  void admissionShutdownRetainsWorkerFailure() {
    genuineFailure(true);
  }

  @Test
  void tickShutdownRetainsWorkerFailure() {
    genuineFailure(false);
  }

  @Test
  void admissionShutdownInterruptionKeepsFrozenResult() throws Exception {
    expectedInterruption(true);
  }

  @Test
  void tickShutdownInterruptionKeepsFrozenResult() throws Exception {
    expectedInterruption(false);
  }

  @Test
  void admissionShutdownRetainsConnectionReset() {
    assertReadFailure(new SocketException("Connection reset"));
  }

  @Test
  void admissionShutdownRetainsCleanupFailureAlongsideInterrupt() {
    var closed = new SocketException("Closed by interrupt");
    closed.addSuppressed(new IllegalStateException("Cleanup failed"));
    assertReadFailure(closed);
  }

  private static void assertReadFailure(SocketException cause) {
    var sql = new PSQLException("Read failed", PSQLState.CONNECTION_FAILURE, cause);
    var failure = new DataAccessResourceFailureException("Admission failed", sql);
    var driver =
        new TickShutdownDriver(
            true,
            () -> {
              Thread.currentThread().interrupt();
              throw failure;
            });
    var observed = assertThrows(ExecutionException.class, () -> run(driver, true));
    assertSame(failure, observed.getCause());
    assertTrue(driver.interrupted.get());
  }

  private static void genuineFailure(boolean admission) {
    var failure = new AssertionError("Synthetic worker cleanup failure");
    var driver =
        new TickShutdownDriver(
            admission,
            () -> {
              throw failure;
            });
    var observed = assertThrows(ExecutionException.class, () -> run(driver, admission));
    assertSame(failure, observed.getCause());
    assertTrue(driver.interrupted.get());
  }

  private static void expectedInterruption(boolean admission) throws Exception {
    var driver = new TickShutdownDriver(admission, () -> {});
    var result = run(driver, admission);
    assertTrue(driver.interrupted.get());
    assertTrue(result.jammed());
    assertEquals(0, result.refused());
    assertEquals(1, result.unanswered());
    assertTrue(result.samples().isEmpty());
    assertEquals(Map.of("synthetic", 0L), result.counts());
  }

  private static CommandScenario.Result run(TickShutdownDriver driver, boolean admission)
      throws Exception {
    return new CommandScenario(admission ? 1 : 0, 1, CommandScenario.Mode.IDLE)
        .ticks(driver, Duration.ofMillis(200));
  }

  private static final class TickShutdownDriver implements CommandDriver {
    private final boolean admission;
    private final Runnable onInterrupt;
    private final CountDownLatch entered = new CountDownLatch(1);
    private final AtomicBoolean interrupted = new AtomicBoolean();
    private int snapshots;

    TickShutdownDriver(boolean admission, Runnable onInterrupt) {
      this.admission = admission;
      this.onInterrupt = onInterrupt;
    }

    @Override
    public boolean supports(CommandScenario scenario) {
      return true;
    }

    @Override
    public void enter(int players, int worlds) {}

    @Override
    public boolean send(int player, Command command) {
      throw new AssertionError("Unexpected synthetic operation");
    }

    @Override
    public void queueMove(int player) throws InterruptedException {
      if (!admission) throw new AssertionError("Unexpected synthetic admission");
      waitForShutdown();
    }

    @Override
    public void tick(int world) throws InterruptedException {
      if (admission) throw new AssertionError("Unexpected synthetic tick");
      waitForShutdown();
    }

    private void waitForShutdown() throws InterruptedException {
      entered.countDown();
      try {
        if (!new CountDownLatch(1).await(2, TimeUnit.SECONDS)) {
          throw new AssertionError("Synthetic worker was not interrupted");
        }
        throw new AssertionError("Unexpected completion");
      } catch (InterruptedException signal) {
        interrupted.set(true);
        onInterrupt.run();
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
    public void close() {}
  }
}
