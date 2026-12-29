package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.abort;

import java.net.SocketException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.gamesession.CommandDriver.Command;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.springframework.dao.DataAccessResourceFailureException;

record CommandScenario(int players, int worlds, Mode mode) {
  enum Mode {
    QUICK,
    CLOSED_LOOP,
    IDLE,
    BATCH,
    STEADY
  }

  static final Duration NO_PROGRESS = Duration.ofSeconds(10);
  private static final Duration LOAD = Duration.ofSeconds(10);
  static final int FIXED_SAMPLES = 12;

  private record Answer(int player, boolean north, boolean applied, long elapsed) {}

  /** A worker interruption observed during this harness's shutdown. */
  private static final class ShutdownInterrupted extends Exception {
    ShutdownInterrupted(Exception cause) {
      super(cause);
    }
  }

  void enter(CommandDriver driver) throws Exception {
    if (!driver.supports(this)) {
      String message = "COMMAND SPEED UNSUPPORTED " + this;
      if (mode == Mode.QUICK || mode == Mode.BATCH) {
        fail(message);
      }
      abort(message);
    }
    driver.enter(players, worlds);
  }

  Result run(CommandDriver driver) throws Exception {
    return run(driver, NO_PROGRESS);
  }

  Result run(CommandDriver driver, Duration stallLimit) throws Exception {
    enter(driver);
    return switch (mode) {
      case IDLE, BATCH -> ticks(driver, stallLimit);
      case QUICK, CLOSED_LOOP -> moves(driver, stallLimit);
      case STEADY -> throw new IllegalArgumentException("Steady load needs a duration");
    };
  }

  Result ticks(CommandDriver driver, Duration stallLimit) throws Exception {
    // Serial admission intentionally excludes producer contention and all enqueue work.
    if (players > 0) {
      long admissionStart = System.nanoTime();
      var initial = driver.counts();
      var shuttingDown = new AtomicBoolean();
      TimedOutWorker timedOut = null;
      try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
        for (int player = 0; player < players; player++) {
          int index = player;
          var admission =
              workers.submit(shutdownAware(shuttingDown, () -> admit(driver, index, shuttingDown)));
          try {
            admission.get(stallLimit.toNanos(), TimeUnit.NANOSECONDS);
          } catch (TimeoutException jam) {
            try {
              timedOut =
                  new TimedOutWorker(
                      admission,
                      new Result(
                          true,
                          0,
                          1,
                          System.nanoTime() - admissionStart,
                          List.of(),
                          delta(initial, driver.counts())));
            } finally {
              shuttingDown.set(true);
              workers.shutdownNow();
            }
            break;
          }
        }
      }
      if (timedOut != null) return timedOut.afterJoin();
    }
    var before = driver.counts();
    List<Long> samples = new ArrayList<>();
    long start = System.nanoTime();
    var shuttingDown = new AtomicBoolean();
    TimedOutWorker timedOut = null;
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int world = 0; world < worlds; world++) {
        int index = world;
        long due = System.nanoTime();
        var tick =
            workers.submit(
                shutdownAware(
                    shuttingDown,
                    () -> {
                      driver.tick(index);
                      return System.nanoTime() - due;
                    }));
        try {
          samples.add(tick.get(stallLimit.toNanos(), TimeUnit.NANOSECONDS));
        } catch (TimeoutException jam) {
          try {
            timedOut =
                new TimedOutWorker(
                    tick,
                    new Result(
                        true,
                        0,
                        1,
                        System.nanoTime() - start,
                        samples,
                        delta(before, driver.counts())));
          } finally {
            shuttingDown.set(true);
            workers.shutdownNow();
          }
          break;
        }
      }
    }
    if (timedOut != null) return timedOut.afterJoin();
    return new Result(
        false, 0, 0, System.nanoTime() - start, samples, delta(before, driver.counts()));
  }

  private static Void admit(CommandDriver driver, int player, AtomicBoolean shuttingDown)
      throws Exception {
    try {
      driver.queueMove(player);
      return null;
    } catch (DataAccessResourceFailureException failure) {
      if (shuttingDown.get()
          && Thread.currentThread().isInterrupted()
          && interruptedRead(failure)) {
        throw new ShutdownInterrupted(failure);
      }
      throw failure;
    }
  }

  // Java 25 closes the socket when a virtual thread is interrupted during a read.
  // Only accept that single failure. A reset or a separate cleanup error still fails the run.
  private static boolean interruptedRead(DataAccessResourceFailureException failure) {
    return failure.getCause() instanceof PSQLException sql
        && PSQLState.CONNECTION_FAILURE.getState().equals(sql.getSQLState())
        && sql.getCause() instanceof SocketException socket
        && "Closed by interrupt".equals(socket.getMessage())
        && socket.getCause() == null
        && failure.getSuppressed().length == 0
        && sql.getNextException() == null
        && sql.getSuppressed().length == 0
        && socket.getSuppressed().length == 0;
  }

  private static <T> Callable<T> shutdownAware(AtomicBoolean shuttingDown, Callable<T> work) {
    return () -> {
      try {
        return work.call();
      } catch (InterruptedException interrupted) {
        if (shuttingDown.get()) throw new ShutdownInterrupted(interrupted);
        throw interrupted;
      }
    };
  }

  /** Inspect the future after joining the worker, without discarding its result on interruption. */
  private record TimedOutWorker(Future<?> future, Result result) {
    Result afterJoin() throws Exception {
      if (!future.isDone()) throw new IllegalStateException("Joined worker has no terminal result");
      try {
        future.get();
      } catch (ExecutionException failure) {
        if (!(failure.getCause() instanceof ShutdownInterrupted)) throw failure;
      }
      return result;
    }
  }

  private Result moves(CommandDriver driver, Duration stallLimit) throws Exception {
    Map<String, Long> before = driver.counts();
    List<Long> samples = new ArrayList<>();
    int refused = 0;
    int outstanding = players;
    boolean jammed = false;
    long start = System.nanoTime();
    long lastProgress = start;
    Result result;
    var workers = Executors.newVirtualThreadPerTaskExecutor();
    var replies = new ExecutorCompletionService<Answer>(workers);
    var shuttingDown = new AtomicBoolean();
    try (workers) {
      for (int player = 0; player < players; player++) {
        send(driver, replies, player, true, shuttingDown);
      }
      try {
        while (outstanding > 0) {
          long remaining = stallLimit.toNanos() - (System.nanoTime() - lastProgress);
          var reply = remaining > 0 ? replies.poll(remaining, TimeUnit.NANOSECONDS) : null;
          if (reply == null) {
            jammed = true;
            break;
          }
          Answer answer = reply.get();
          outstanding--;
          if (answer.applied()) {
            samples.add(answer.elapsed());
            lastProgress = System.nanoTime();
          } else {
            refused++;
          }
          boolean again =
              mode == Mode.QUICK
                  ? samples.size() + refused < FIXED_SAMPLES
                  : System.nanoTime() - start < LOAD.toNanos();
          if (again) {
            boolean nextNorth = answer.applied() ? !answer.north() : answer.north();
            send(driver, replies, answer.player(), nextNorth, shuttingDown);
            outstanding++;
          }
        }
        result =
            new Result(
                jammed,
                refused,
                outstanding,
                System.nanoTime() - start,
                samples,
                delta(before, driver.counts()));
      } finally {
        shuttingDown.set(true);
        workers.shutdownNow();
      }
    }
    // The result is frozen. Joining workers does not surface their stored exceptions.
    for (var reply = replies.poll(); reply != null; reply = replies.poll()) {
      try {
        reply.get();
      } catch (CancellationException cancelled) {
        // Cancelled work has no result to inspect.
      } catch (ExecutionException failure) {
        if (!(failure.getCause() instanceof ShutdownInterrupted)) throw failure;
      }
    }
    return result;
  }

  private static void send(
      CommandDriver driver,
      ExecutorCompletionService<Answer> replies,
      int player,
      boolean north,
      AtomicBoolean shuttingDown) {
    replies.submit(() -> {
      long start = System.nanoTime();
      try {
        boolean applied = driver.send(player, north ? Command.NORTH : Command.SOUTH);
        if (!applied) {
          Thread.sleep(20);
        }
        return new Answer(player, north, applied, System.nanoTime() - start);
      } catch (InterruptedException interrupted) {
        if (shuttingDown.get()) throw new ShutdownInterrupted(interrupted);
        throw interrupted;
      }
    });
  }

  static Map<String, Long> delta(Map<String, Long> before, Map<String, Long> after) {
    var delta = new TreeMap<String, Long>();
    after.forEach((key, count) -> delta.put(key, count - before.get(key)));
    return delta;
  }

  record Result(
      boolean jammed,
      int refused,
      int unanswered,
      long elapsed,
      List<Long> samples,
      Map<String, Long> counts) {
    Result {
      samples = samples.stream().sorted().toList();
      counts = Collections.unmodifiableSortedMap(new TreeMap<>(counts));
    }

    String percentile(int percent) {
      if (samples.isEmpty()) {
        return "n/a";
      }
      int rank = (samples.size() * percent + 99) / 100;
      return String.format(Locale.ROOT, "%.2fms", samples.get(rank - 1) / 1e6);
    }

    String report(boolean ticks) {
      int completed = samples.size();
      StringBuilder summary = new StringBuilder(jammed ? "JAMMED" : "finished");
      summary.append(
          String.format(
              Locale.ROOT,
              " completed=%d refused=%d unanswered=%d p50=%s p95=%s p99=%s",
              completed,
              refused,
              unanswered,
              percentile(50),
              percentile(95),
              percentile(99)));
      if (!ticks) {
        summary.append(String.format(Locale.ROOT, " moves/s=%.2f", completed * 1e9 / elapsed));
      }
      return summary.append(workReport(ticks)).toString();
    }

    String workReport(boolean ticks) {
      var summary = new StringBuilder(" totals=").append(counts);
      int attempted = samples.size() + refused + unanswered;
      if (attempted > 0) {
        summary.append(ticks ? " per tick" : " per command");
        counts.forEach((key, value) ->
            summary.append(
                String.format(Locale.ROOT, " %s=%.3f", key, (double) value / attempted)));
      }
      return summary.toString();
    }
  }
}
