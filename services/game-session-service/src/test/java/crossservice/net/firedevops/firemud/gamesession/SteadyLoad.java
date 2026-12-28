package net.firedevops.firemud.gamesession;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamesession.CommandDriver.Command;

/** Each player has a fixed slot every second, independent of the completion of earlier commands. */
final class SteadyLoad {
  private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

  private SteadyLoad() {}

  private record Reply(Command command, boolean accepted, long due, long offered, long completed) {}

  static Result run(CommandDriver driver, CommandScenario scenario, int seconds) throws Exception {
    int players = scenario.players();
    if (players < 1 || scenario.worlds() < 1 || seconds < 1) {
      throw new IllegalArgumentException("Steady load needs positive players, worlds and seconds");
    }
    int target = Math.multiplyExact(seconds, players);
    scenario.enter(driver);
    var before = driver.counts();
    List<Long> delays = new ArrayList<>();
    int sent = 0;
    int looks = 0;
    int views = 0;
    int refused = 0;
    boolean jammed = false;
    long start = System.nanoTime();
    long lastAnswer = start;
    var window = new MeasurementWindow(start, seconds);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var replies = new ExecutorCompletionService<Reply>(workers);
      try {
        while (true) {
          int second = sent / players;
          int player = sent % players;
          long due = start + second * SECOND + player * SECOND / players;
          long stall = lastAnswer + CommandScenario.NO_PROGRESS.toNanos();
          long now = System.nanoTime();
          long remaining = Math.min(due - now, stall - now);
          // Drain ready replies even when the scheduler is late for a slot.
          var future = replies.poll(Math.max(0, remaining), TimeUnit.NANOSECONDS);
          if (future != null) {
            Reply reply = future.get();
            if (!window.reply(reply.offered(), reply.completed())) {
              continue; // A reply after cutoff was still outstanding during the measurement.
            }
            if (reply.accepted()) {
              delays.add(reply.completed() - reply.due());
              lastAnswer = Math.max(lastAnswer, reply.completed());
              if (reply.command() == Command.LOOK) {
                views++;
              }
            } else {
              refused++;
            }
            continue;
          }
          now = System.nanoTime();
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
          long offered = System.nanoTime();
          if (!window.offer(offered)) {
            break;
          }
          replies.submit(() ->
              new Reply(command, driver.send(player, command), due, offered, System.nanoTime()));
          if (command == Command.LOOK) {
            looks++;
          }
          sent++;
        }
        long elapsed = window.elapsed(System.nanoTime());
        return new Result(
            sent,
            looks,
            views,
            window.waiting(elapsed),
            new CommandScenario.Result(
                jammed,
                refused,
                sent - refused - delays.size(),
                elapsed,
                delays,
                CommandScenario.delta(before, driver.counts())));
      } finally {
        workers.shutdownNow();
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

  record Result(
      int sent, int looks, int views, List<Integer> waiting, CommandScenario.Result stats) {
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
              + "due-to-answer p50=%s p95=%s p99=%s moves/s=%.2f waiting-by-second=%s growing=%s%s",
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
          (answered - views) * 1e9 / stats.elapsed(),
          waiting,
          growth(),
          stats.workReport(false));
    }
  }
}
