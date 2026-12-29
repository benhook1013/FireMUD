package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class SteadyLoadMeasurementTest {
  private static final long START = 20_000_000_000L;

  private static long time(long millis) {
    return START + TimeUnit.MILLISECONDS.toNanos(millis);
  }

  @Test
  void delayedPollDoesNotMoveAReplyIntoAnEarlierSample() {
    var window = new SteadyLoad.MeasurementWindow(START, 2);
    assertTrue(window.offer(time(0)));
    assertTrue(window.offer(time(500)));
    // The scheduler resumes at 1.10s and sees a reply that completed at 1.05s.
    assertTrue(window.reply(time(0), time(1050)));
    assertTrue(window.offer(time(1100)));
    assertTrue(window.reply(time(1100), time(2000)));
    assertFalse(window.reply(time(500), time(2001)));
    assertEquals(List.of(2, 1), window.waiting(window.elapsed(time(2200))));
  }

  @Test
  void offersAtOrAfterCutoffNeverCountAsSentOrUnanswered() {
    var window = new SteadyLoad.MeasurementWindow(START, 2);
    assertTrue(window.offer(time(0)));
    assertTrue(window.offer(time(500)));
    // A delayed scheduler misses two slots and must not catch up after cutoff.
    assertFalse(window.offer(time(2000)));
    assertFalse(window.offer(time(2200)));
    assertTrue(window.finished(time(2200)));
    assertEquals(TimeUnit.SECONDS.toNanos(2), window.elapsed(time(2200)));
    assertEquals(List.of(2, 2), window.waiting(window.elapsed(time(2200))));
  }

  @Test
  void exactBoundaryOffersAndRepliesBelongToTheCorrectSample() {
    var window = new SteadyLoad.MeasurementWindow(START, 2);
    assertTrue(window.offer(time(0)));
    assertTrue(window.reply(time(0), time(1000)));
    assertTrue(window.offer(time(1000)));
    assertTrue(window.reply(time(1000), time(1000)));
    assertTrue(window.offer(time(1500)));
    // A refusal is a completed reply too.
    assertTrue(window.reply(time(1500), time(1800)));
    assertEquals(List.of(0), window.waiting(window.elapsed(time(1900))));
    assertEquals(List.of(0, 0), window.waiting(window.elapsed(time(2000))));
  }

  @ParameterizedTest
  @CsvSource({"true,999,1,0,0", "false,999,0,1,0", "true,1000,1,0,0", "true,1001,0,0,1"})
  void completionAfterLastPollUsesItsRecordedTime(
      boolean accepted, long completedMs, int sampled, int refused, int unanswered)
      throws Exception {
    var release = new CountDownLatch(1);
    var timestamped = new CountDownLatch(1);
    var caller = Thread.currentThread();
    var reads = new AtomicInteger();
    LongSupplier clock =
        () -> {
          if (Thread.currentThread() != caller) {
            timestamped.countDown();
            return time(completedMs);
          }
          return switch (reads.incrementAndGet()) {
            case 1, 2, 3, 4 -> time(0);
            case 5 -> time(500); // Last poll has no completed reply yet.
            case 6 -> time(999);
            case 7 -> { // Scheduler crosses cutoff before the next offer.
              release.countDown();
              await(timestamped);
              yield time(1001);
            }
            case 8 -> time(1001);
            case 9 -> time(1005);
            default -> throw new AssertionError("Unexpected clock read");
          };
        };
    var driver =
        new SyntheticDriver() {
          @Override
          public boolean send(int player, Command command) {
            assertEquals(0, player);
            assertEquals(Command.LOOK, command);
            await(release);
            return accepted;
          }
        };
    var result =
        SteadyLoad.run(driver, new CommandScenario(2, 1, CommandScenario.Mode.STEADY), 1, clock);
    assertEquals(1, result.sent());
    assertEquals(1, result.looks());
    assertEquals(sampled, result.views());
    assertEquals(sampled, result.stats().samples().size());
    if (sampled == 1)
      assertEquals(TimeUnit.MILLISECONDS.toNanos(completedMs), result.stats().samples().getFirst());
    assertEquals(refused, result.stats().refused());
    assertEquals(unanswered, result.stats().unanswered());
    assertEquals(List.of(unanswered), result.waiting());
    assertEquals(TimeUnit.SECONDS.toNanos(1), result.stats().elapsed());
    assertTrue(
        result
            .report()
            .contains("reply-window=1000.00ms counter-snapshot=1001.00..1005.00ms-from-start"));
    assertFalse(result.stats().jammed());
  }

  @Test
  void outstandingWorkerIsInterruptedAndNotCountedAsAReply() throws Exception {
    var entered = new CountDownLatch(1);
    var interrupted = new CountDownLatch(1);
    var reads = new AtomicInteger();
    LongSupplier clock =
        () ->
            switch (reads.incrementAndGet()) {
              case 1, 2, 3, 4 -> time(0);
              case 5 -> {
                await(entered);
                yield time(1000);
              }
              case 6, 7 -> time(1001);
              case 8 -> time(1005);
              default -> throw new AssertionError("Unexpected clock read");
            };
    var driver =
        new SyntheticDriver() {
          @Override
          public Map<String, Long> counts() {
            return Map.of("synthetic", interrupted.getCount() == 0 ? 1L : 0L);
          }

          @Override
          public boolean send(int player, Command command) throws InterruptedException {
            entered.countDown();
            try {
              if (!new CountDownLatch(1).await(2, TimeUnit.SECONDS)) {
                throw new AssertionError("Worker was not interrupted");
              }
              throw new AssertionError("Unexpected reply");
            } catch (InterruptedException cancelled) {
              interrupted.countDown();
              throw cancelled;
            }
          }
        };
    var result =
        SteadyLoad.run(driver, new CommandScenario(1, 1, CommandScenario.Mode.STEADY), 1, clock);
    assertEquals(0, interrupted.getCount());
    assertEquals(1, result.sent());
    assertEquals(1, result.stats().unanswered());
    assertEquals(0, result.stats().refused());
    assertEquals(List.of(), result.stats().samples());
    assertEquals(List.of(1), result.waiting());
    assertEquals(TimeUnit.SECONDS.toNanos(1), result.stats().elapsed());
    assertEquals(Map.of("synthetic", 0L), result.stats().counts());
  }

  @Test
  void completionAfterAnEarlyJamDoesNotExtendTheFrozenMeasurement() throws Exception {
    var release = new CountDownLatch(1);
    var timestamped = new CountDownLatch(1);
    var caller = Thread.currentThread();
    var reads = new AtomicInteger();
    LongSupplier clock =
        () -> {
          if (Thread.currentThread() != caller) {
            timestamped.countDown();
            return time(10001);
          }
          return switch (reads.incrementAndGet()) {
            case 1, 2, 3, 4 -> time(0);
            case 5 -> time(500);
            case 6, 7 -> time(10000);
            case 8 -> time(10005);
            default -> throw new AssertionError("Unexpected clock read");
          };
        };
    var countReads = new AtomicInteger();
    var driver =
        new SyntheticDriver() {
          @Override
          public boolean send(int player, Command command) {
            await(release);
            return true;
          }

          @Override
          public Map<String, Long> counts() {
            if (countReads.incrementAndGet() == 2) {
              release.countDown();
              await(timestamped);
            }
            return Map.of();
          }
        };
    var result =
        SteadyLoad.run(driver, new CommandScenario(2, 1, CommandScenario.Mode.STEADY), 20, clock);
    assertTrue(result.stats().jammed());
    assertEquals(TimeUnit.SECONDS.toNanos(10), result.stats().elapsed());
    assertEquals(1, result.sent());
    assertEquals(1, result.stats().unanswered());
    assertEquals(List.of(), result.stats().samples());
    assertEquals(java.util.Collections.nCopies(10, 1), result.waiting());
  }

  @Test
  void workerFailureObservedDuringTheMeasurementStillPropagates() {
    var failure = new IllegalStateException("Synthetic worker failure");
    var driver =
        new SyntheticDriver() {
          @Override
          public boolean send(int player, Command command) {
            throw failure;
          }
        };
    var reads = new AtomicInteger();
    var thrown =
        assertThrows(
            ExecutionException.class,
            () ->
                SteadyLoad.run(
                    driver,
                    new CommandScenario(1, 1, CommandScenario.Mode.STEADY),
                    1,
                    () -> time(reads.incrementAndGet() <= 5 ? 0 : 1001)));
    assertSame(failure, thrown.getCause());
  }

  private enum FailureKind {
    RUNTIME,
    ASSERTION,
    INTERRUPTED,
    DRIVER_CANCELLED
  }

  @ParameterizedTest
  @EnumSource(FailureKind.class)
  void failedFutureAfterLastPollPreservesTheGenuineFailure(FailureKind kind) {
    Throwable failure =
        switch (kind) {
          case RUNTIME -> new IllegalStateException("Synthetic worker failure");
          case ASSERTION -> new AssertionError("Synthetic worker assertion");
          case INTERRUPTED -> new InterruptedException("Synthetic independent interruption");
          case DRIVER_CANCELLED -> new CancellationException("Synthetic driver cancellation");
        };
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var worker = new AtomicReference<Thread>();
    var reads = new AtomicInteger();
    LongSupplier clock =
        () ->
            switch (reads.incrementAndGet()) {
              case 1, 2, 3, 4 -> time(0);
              case 5 -> {
                await(entered);
                yield time(500);
              }
              case 6 -> time(999);
              case 7 -> {
                release.countDown();
                // The failure is published after the last poll, but before shutdown begins.
                try {
                  worker.get().join(2000);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(interrupted);
                }
                assertFalse(worker.get().isAlive());
                yield time(1001);
              }
              case 8 -> time(1001);
              case 9 -> time(1005);
              default -> throw new AssertionError("Unexpected clock read");
            };
    var driver =
        new SyntheticDriver() {
          @Override
          public boolean send(int player, Command command) throws Exception {
            worker.set(Thread.currentThread());
            entered.countDown();
            await(release);
            if (failure instanceof Error error) throw error;
            throw (Exception) failure;
          }
        };
    var thrown =
        assertThrows(
            ExecutionException.class,
            () ->
                SteadyLoad.run(
                    driver, new CommandScenario(2, 1, CommandScenario.Mode.STEADY), 1, clock));
    assertSame(failure, thrown.getCause());
  }

  @Test
  void assertionDuringShutdownIsNotAnInterruptedReply() {
    var entered = new CountDownLatch(1);
    var reads = new AtomicInteger();
    var failure = new AssertionError("Synthetic shutdown assertion");
    LongSupplier clock =
        () ->
            switch (reads.incrementAndGet()) {
              case 1, 2, 3, 4 -> time(0);
              case 5 -> {
                await(entered);
                yield time(1000);
              }
              case 6, 7 -> time(1001);
              case 8 -> time(1005);
              default -> throw new AssertionError("Unexpected clock read");
            };
    var driver =
        new SyntheticDriver() {
          @Override
          public boolean send(int player, Command command) throws InterruptedException {
            entered.countDown();
            try {
              if (!new CountDownLatch(1).await(2, TimeUnit.SECONDS)) {
                throw new AssertionError("Worker was not interrupted");
              }
              throw new AssertionError("Unexpected reply");
            } catch (InterruptedException cancelled) {
              throw failure;
            }
          }
        };
    var thrown =
        assertThrows(
            ExecutionException.class,
            () ->
                SteadyLoad.run(
                    driver, new CommandScenario(1, 1, CommandScenario.Mode.STEADY), 1, clock));
    assertSame(failure, thrown.getCause());
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(2, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private abstract static class SyntheticDriver implements CommandDriver {
    @Override
    public boolean supports(CommandScenario scenario) {
      return true;
    }

    @Override
    public void enter(int players, int worlds) {}

    @Override
    public void queueMove(int player) {
      throw new AssertionError("Unexpected command");
    }

    @Override
    public void tick(int world) {
      throw new AssertionError("Unexpected tick");
    }

    @Override
    public Map<String, Long> counts() {
      return Map.of();
    }

    @Override
    public void close() {}
  }
}
