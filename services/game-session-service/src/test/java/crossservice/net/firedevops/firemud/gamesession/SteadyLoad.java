package net.firedevops.firemud.gamesession;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import net.firedevops.firemud.gamesession.CommandDriver.Command;

/** Each player has a fixed slot every second, independent of the completion of earlier commands. */
final class SteadyLoad {
  private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

  private SteadyLoad() {}

  enum Arrival {
    SPREAD,
    TOGETHER;

    long offset(int player, int players) {
      return this == SPREAD ? player * SECOND / players : 0;
    }
  }

  private record Reply(Command command, boolean accepted, long due, long offered, long completed) {}

  /** A direct worker interrupt observed after this harness starts cancelling outstanding work. */
  private static final class ShutdownInterrupted extends Exception {
    ShutdownInterrupted(InterruptedException cause) {
      super(cause);
    }
  }

  static Result run(CommandDriver driver, CommandScenario scenario, int seconds) throws Exception {
    return run(driver, scenario, seconds, Arrival.SPREAD);
  }

  static Result run(CommandDriver driver, CommandScenario scenario, int seconds, Arrival arrival)
      throws Exception {
    return run(driver, scenario, seconds, arrival, System::nanoTime);
  }

  static Result run(CommandDriver driver, CommandScenario scenario, int seconds, LongSupplier clock)
      throws Exception {
    return run(driver, scenario, seconds, Arrival.SPREAD, clock);
  }

  private static Result run(
      CommandDriver driver,
      CommandScenario scenario,
      int seconds,
      Arrival arrival,
      LongSupplier clock)
      throws Exception {
    int players = scenario.players();
    if (players < 1 || scenario.worlds() < 1 || seconds < 1) {
      throw new IllegalArgumentException("Steady load needs positive players, worlds and seconds");
    }
    int target = Math.multiplyExact(seconds, players);
    scenario.enter(driver);
    var before = driver.counts();
    int sent = 0;
    int looks = 0;
    boolean jammed = false;
    long start = clock.getAsLong();
    var window = new MeasurementWindow(start, seconds);
    var measured = new ReplyMeasurements(window, start);
    long elapsed;
    long countSnapshotStarted;
    long countSnapshotFinished;
    Map<String, Long> counts;
    var workers = Executors.newVirtualThreadPerTaskExecutor();
    var replies = new ExecutorCompletionService<Reply>(workers);
    var shuttingDown = new AtomicBoolean();
    try (workers) {
      try {
        while (true) {
          int second = sent / players;
          int player = sent % players;
          long due = start + second * SECOND + arrival.offset(player, players);
          long stall = measured.lastAnswer + CommandScenario.NO_PROGRESS.toNanos();
          long now = clock.getAsLong();
          long remaining = Math.min(due - now, stall - now);
          // Drain ready replies even when the scheduler is late for a slot.
          var future = replies.poll(Math.max(0, remaining), TimeUnit.NANOSECONDS);
          if (future != null) {
            measured.record(future.get());
            continue;
          }
          now = clock.getAsLong();
          if (now - stall >= 0 && stall - start <= seconds * SECOND) {
            jammed = true;
            break;
          }
          if (window.finished(now)) {
            break;
          }
          if (sent == target || now - due < 0) {
            continue;
          }
          Command command = command(player, second);
          // A delayed scheduler may have crossed the cutoff since the last poll.
          long offered = clock.getAsLong();
          if (!window.offer(offered)) {
            break;
          }
          replies.submit(() -> {
            try {
              boolean accepted =
                  driver instanceof RegionalCommandDriver regional
                      ? regional.sendAt(player, command, due)
                      : driver.send(player, command);
              return new Reply(command, accepted, due, offered, clock.getAsLong());
            } catch (InterruptedException interrupted) {
              if (shuttingDown.get()) throw new ShutdownInterrupted(interrupted);
              throw interrupted;
            }
          });
          if (command == Command.LOOK) {
            looks++;
          }
          sent++;
        }
        // Freeze the measurement and the driver's counts before cancelling outstanding work.
        long snapshotStart = clock.getAsLong();
        elapsed = window.elapsed(snapshotStart);
        countSnapshotStarted = snapshotStart - start;
        counts = CommandScenario.delta(before, driver.counts());
        countSnapshotFinished = clock.getAsLong() - start;
      } finally {
        shuttingDown.set(true);
        workers.shutdownNow();
      }
    }
    // Closing the executor joins its workers, including any successful reply whose
    // completion-queue publication followed the final poll. Do not extend the measurement.
    for (var future = replies.poll(); future != null; future = replies.poll()) {
      try {
        Reply reply = future.get();
        if (reply.completed() - start <= elapsed) measured.record(reply);
      } catch (CancellationException cancelled) {
        // The future itself was cancelled; there is no reply to sample.
      } catch (ExecutionException failure) {
        // Preserve all genuine task failures, not just those observed in the normal poll.
        // Only a direct interruption observed during our shutdown is expected here.
        if (!(failure.getCause() instanceof ShutdownInterrupted)) throw failure;
      }
    }
    return new Result(
        sent,
        looks,
        measured.views,
        window.waiting(elapsed),
        p99(measured.lookDelays),
        p99(measured.moveDelays),
        countSnapshotStarted,
        countSnapshotFinished,
        new CommandScenario.Result(
            jammed,
            measured.refused,
            sent - measured.refused - measured.delays.size(),
            elapsed,
            measured.delays,
            counts));
  }

  private static final class ReplyMeasurements {
    private final MeasurementWindow window;
    private final List<Long> delays = new ArrayList<>();
    private final List<Long> lookDelays = new ArrayList<>();
    private final List<Long> moveDelays = new ArrayList<>();
    private long lastAnswer;
    private int views;
    private int refused;

    ReplyMeasurements(MeasurementWindow window, long start) {
      this.window = window;
      lastAnswer = start;
    }

    void record(Reply reply) {
      if (!window.reply(reply.offered(), reply.completed())) {
        return; // A reply after cutoff was still outstanding during the measurement.
      }
      if (reply.accepted()) {
        long elapsed = reply.completed() - reply.due();
        delays.add(elapsed);
        (reply.command() == Command.LOOK ? lookDelays : moveDelays).add(elapsed);
        lastAnswer = Math.max(lastAnswer, reply.completed());
        if (reply.command() == Command.LOOK) views++;
      } else {
        refused++;
      }
    }
  }

  /** Scheduled samples are calculated from actual offer/reply times, not the poll time. */
  static final class MeasurementWindow {
    private final long start;
    private final long duration;
    private final int[] offered;
    private final int[] answered;

    MeasurementWindow(long start, int seconds) {
      this.start = start;
      this.duration = seconds * SECOND;
      this.offered = new int[seconds];
      this.answered = new int[seconds];
    }

    boolean finished(long now) {
      return now - start >= duration;
    }

    boolean offer(long now) {
      long since = now - start;
      if (finished(now)) {
        return false;
      }
      // An offer at a boundary belongs to the next second, after the sample.
      offered[(int) (since / SECOND)]++;
      return true;
    }

    boolean reply(long sentAt, long completedAt) {
      long since = completedAt - start;
      if (since > duration) {
        return false;
      }
      // Count a reply at the boundary, but never before its own offer's bucket.
      int returned = (int) ((Math.max(1, since) - 1) / SECOND);
      int dispatched = (int) ((sentAt - start) / SECOND);
      answered[Math.max(returned, dispatched)]++;
      return true;
    }

    long elapsed(long now) {
      return Math.min(now - start, duration);
    }

    List<Integer> waiting(long elapsed) {
      List<Integer> samples = new ArrayList<>();
      int outstanding = 0;
      for (int i = 0; i < elapsed / SECOND; i++) {
        outstanding += offered[i] - answered[i];
        samples.add(outstanding);
      }
      return List.copyOf(samples);
    }
  }

  private static Command command(int player, int second) {
    if ((player + second) % 2 == 0) {
      return Command.LOOK;
    }
    return second % 4 < 2 ? Command.NORTH : Command.SOUTH;
  }

  static String p99(List<Long> values) {
    if (values.isEmpty()) return "n/a";
    var sorted = values.stream().sorted().toList();
    return String.format(
        Locale.ROOT, "%.2fms", sorted.get((sorted.size() * 99 + 99) / 100 - 1) / 1e6);
  }

  record Result(
      int sent,
      int looks,
      int views,
      List<Integer> waiting,
      String lookP99,
      String moveP99,
      long countSnapshotStarted,
      long countSnapshotFinished,
      CommandScenario.Result stats) {
    String growth() {
      if (waiting.size() < 2) {
        return "unknown";
      }
      return waiting.getLast() > waiting.getFirst() ? "yes" : "no";
    }

    String report() {
      int answered = stats.samples().size();
      return String.format(
          Locale.ROOT,
          "%s sent=%d (LOOK=%d MOVE=%d) answered=%d (LOOK=%d MOVE=%d) refused=%d waiting=%d "
              + "due-to-answer p50=%s p95=%s p99=%s LOOK-p99=%s MOVE-p99=%s moves/s=%.2f waiting-by-second=%s growing=%s%s "
              + "reply-window=%.2fms counter-snapshot=%.2f..%.2fms-from-start",
          stats.jammed() ? "JAMMED" : "finished",
          sent,
          looks,
          sent - looks,
          answered,
          views,
          answered - views,
          stats.refused(),
          stats.unanswered(),
          stats.percentile(50),
          stats.percentile(95),
          stats.percentile(99),
          lookP99,
          moveP99,
          (answered - views) * 1e9 / stats.elapsed(),
          waiting,
          growth(),
          stats.workReport(false),
          stats.elapsed() / 1e6,
          countSnapshotStarted / 1e6,
          countSnapshotFinished / 1e6);
    }
  }
}
