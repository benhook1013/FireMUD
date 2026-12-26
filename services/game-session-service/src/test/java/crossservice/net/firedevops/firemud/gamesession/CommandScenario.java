package net.firedevops.firemud.gamesession;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

record CommandScenario(int players, int worlds, boolean quick) {
  private static final Duration NO_PROGRESS = Duration.ofSeconds(10);
  private static final Duration LOAD = Duration.ofSeconds(10);
  static final int FIXED_SAMPLES = 12;

  private record Answer(int player, boolean north, boolean applied, long elapsed) {}

  Result run(CommandDriver driver) throws Exception {
    return run(driver, NO_PROGRESS);
  }

  Result run(CommandDriver driver, Duration stallLimit) throws Exception {
    driver.enter(players, worlds);
    Map<String, Long> before = driver.counts();
    List<Long> samples = new ArrayList<>();
    int refused = 0;
    int outstanding = Math.max(1, players);
    boolean jammed = false;
    long start = System.nanoTime();
    long lastProgress = start;
    long end;
    var delta = new TreeMap<String, Long>();
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var replies = new ExecutorCompletionService<Answer>(workers);
      for (int player = 0; player < outstanding; player++) {
        send(driver, replies, player, true);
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
              quick || players == 0
                  ? samples.size() + refused < FIXED_SAMPLES
                  : System.nanoTime() - start < LOAD.toNanos();
          if (again) {
            boolean nextNorth = answer.applied() ? !answer.north() : answer.north();
            send(driver, replies, answer.player(), nextNorth);
            outstanding++;
          }
        }
        end = System.nanoTime();
        driver.counts().forEach((key, count) -> delta.put(key, count - before.get(key)));
      } finally {
        workers.shutdownNow();
      }
    }
    return new Result(
        jammed, refused, outstanding, end - start, samples.stream().sorted().toList(), delta);
  }

  private void send(
      CommandDriver driver, ExecutorCompletionService<Answer> replies, int player, boolean north) {
    replies.submit(() -> {
      long start = System.nanoTime();
      if (players == 0) {
        driver.idleTick();
        return new Answer(player, north, true, System.nanoTime() - start);
      }
      boolean applied = driver.move(player, north ? "north" : "south");
      if (!applied) {
        Thread.sleep(20);
      }
      return new Answer(player, north, applied, System.nanoTime() - start);
    });
  }

  record Result(
      boolean jammed,
      int refused,
      int unanswered,
      long elapsed,
      List<Long> samples,
      Map<String, Long> counts) {
    Result {
      samples = List.copyOf(samples);
      counts = Collections.unmodifiableSortedMap(new TreeMap<>(counts));
    }

    String percentile(int percent) {
      if (samples.isEmpty()) {
        return "n/a";
      }
      int rank = (samples.size() * percent + 99) / 100;
      return String.format(Locale.ROOT, "%.2fms", samples.get(rank - 1) / 1e6);
    }

    String report(boolean idle) {
      int completed = samples.size();
      StringBuilder summary = new StringBuilder(jammed ? "JAMMED" : "finished");
      summary.append(
          String.format(
              Locale.ROOT,
              " completed=%d refused=%d unanswered=%d p50=%s p95=%s p99=%s moves/s=%.2f",
              completed,
              refused,
              unanswered,
              percentile(50),
              percentile(95),
              percentile(99),
              idle ? 0.0 : completed * 1e9 / elapsed));
      summary.append(" totals=").append(counts);
      int attempted = completed + refused + unanswered;
      if (attempted > 0) {
        summary.append(idle ? " per tick" : " per command");
        counts.forEach((key, value) ->
            summary.append(
                String.format(Locale.ROOT, " %s=%.3f", key, (double) value / attempted)));
      }
      return summary.toString();
    }
  }
}
