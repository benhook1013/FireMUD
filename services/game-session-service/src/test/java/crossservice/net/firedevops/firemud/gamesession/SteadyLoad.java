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

  enum Arrival {
    SPREAD,
    TOGETHER;

    long offset(int player, int players) {
      return this == SPREAD ? player * SECOND / players : 0;
    }
  }

  private record Reply(Command command, boolean accepted, long due, long completed) {}

  static Result run(CommandDriver driver, CommandScenario scenario, int seconds) throws Exception {
    return run(driver, scenario, seconds, Arrival.SPREAD);
  }

  static Result run(CommandDriver driver, CommandScenario scenario, int seconds, Arrival arrival)
      throws Exception {
    int players = scenario.players();
    if (players < 1 || scenario.worlds() < 1 || seconds < 1) {
      throw new IllegalArgumentException("Steady load needs positive players, worlds and seconds");
    }
    int target = Math.multiplyExact(seconds, players);
    scenario.enter(driver);
    var before = driver.counts();
    List<Long> delays = new ArrayList<>();
    List<Long> lookDelays = new ArrayList<>();
    List<Long> moveDelays = new ArrayList<>();
    List<Integer> waiting = new ArrayList<>();
    int sent = 0;
    int looks = 0;
    int views = 0;
    int refused = 0;
    boolean jammed = false;
    long start = System.nanoTime();
    long lastAnswer = start;
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var replies = new ExecutorCompletionService<Reply>(workers);
      try {
        while (waiting.size() < seconds) {
          int second = sent / players;
          int player = sent % players;
          long due = start + second * SECOND + arrival.offset(player, players);
          long stall = lastAnswer + CommandScenario.NO_PROGRESS.toNanos();
          long now = System.nanoTime();
          long remaining = Math.min(due - now, stall - now);
          // Drain ready replies even when the scheduler is late for a slot.
          var future = replies.poll(Math.max(0, remaining), TimeUnit.NANOSECONDS);
          if (future != null) {
            Reply reply = future.get();
            if (reply.completed() - start > seconds * SECOND) {
              continue; // A reply after cutoff was still outstanding during the measurement.
            }
            if (reply.accepted()) {
              long elapsed = reply.completed() - reply.due();
              delays.add(elapsed);
              (reply.command() == Command.LOOK ? lookDelays : moveDelays).add(elapsed);
              lastAnswer = Math.max(lastAnswer, reply.completed());
              if (reply.command() == Command.LOOK) {
                views++;
              }
            } else {
              refused++;
            }
            continue;
          }
          // Sample before starting the next second. Preserve the queue at cutoff, before cleanup.
          if (second > waiting.size() && System.nanoTime() - due >= 0) {
            waiting.add(sent - delays.size() - refused);
          }
          if (System.nanoTime() - stall >= 0) {
            jammed = true;
            break;
          }
          if (sent == target) {
            break;
          }
          Command command = command(player, second);
          if (command == Command.LOOK) {
            looks++;
          }
          replies.submit(() ->
              new Reply(
                  command,
                  driver instanceof RegionalCommandDriver regional
                      ? regional.sendAt(player, command, due)
                      : driver.send(player, command),
                  due,
                  System.nanoTime()));
          sent++;
        }
        return new Result(
            sent,
            looks,
            views,
            List.copyOf(waiting),
            p99(lookDelays),
            p99(moveDelays),
            new CommandScenario.Result(
                jammed,
                refused,
                sent - refused - delays.size(),
                System.nanoTime() - start,
                delays,
                CommandScenario.delta(before, driver.counts())));
      } finally {
        workers.shutdownNow();
      }
    }
  }

  static String p99(List<Long> values) {
    if (values.isEmpty()) return "n/a";
    var sorted = values.stream().sorted().toList();
    return String.format(
        Locale.ROOT, "%.2fms", sorted.get((sorted.size() * 99 + 99) / 100 - 1) / 1e6);
  }

  private static Command command(int player, int second) {
    if ((player + second) % 2 == 0) {
      return Command.LOOK;
    }
    return second % 4 < 2 ? Command.NORTH : Command.SOUTH;
  }

  record Result(
      int sent,
      int looks,
      int views,
      List<Integer> waiting,
      String lookP99,
      String moveP99,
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
          "%s sent=%d (LOOK=%d MOVE=%d) answered=%d (LOOK=%d MOVE=%d) refused=%d waiting=%d"
              + " due-to-answer p50=%s p95=%s p99=%s LOOK-p99=%s MOVE-p99=%s moves/s=%.2f"
              + " waiting-by-second=%s growing=%s%s",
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
          stats.workReport(false));
    }
  }
}
