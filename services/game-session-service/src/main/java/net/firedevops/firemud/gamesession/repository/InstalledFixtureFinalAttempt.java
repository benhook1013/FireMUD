package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.CapacityRefusedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the installed fixture's FINAL and records how long each step took. The first FINAL in a new
 * process can outlast its operation limit after the admission is committed but before Account's
 * confirmation is rechecked. The exact original operation is then repeated once, with its own
 * complete checks, while the original lease is still current. Logs carry step names, times and
 * exception types only.
 */
@SuppressFBWarnings(
    value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
    justification = "The installed fixture reads its own container's CPU accounting.")
final class InstalledFixtureFinalAttempt {
  private static final Logger LOG = LoggerFactory.getLogger(InstalledFixtureFinalAttempt.class);
  private static final Path CPU_ACCOUNTING = Path.of("/sys/fs/cgroup/cpu.stat");
  private static final int MAX_CAUSES = 8;

  private InstalledFixtureFinalAttempt() {}

  static <T> T run(BooleanSupplier mayRepeat, Function<Consumer<String>, T> exactOriginal) {
    try {
      return timed(1, exactOriginal);
    } catch (CapacityRefusedException refused) {
      throw refused;
    } catch (IllegalStateException uncertain) {
      if (!mayRepeat.getAsBoolean()) throw uncertain;
      try {
        return timed(2, exactOriginal);
      } catch (RuntimeException | Error repeated) {
        if (repeated != uncertain) repeated.addSuppressed(uncertain);
        throw repeated;
      }
    }
  }

  private static <T> T timed(int attempt, Function<Consumer<String>, T> operation) {
    var timer = new Timer(attempt);
    try {
      T result = operation.apply(timer);
      timer.finish("complete", "none");
      return result;
    } catch (RuntimeException | Error failure) {
      timer.finish("failed", causes(failure));
      throw failure;
    }
  }

  static String causes(Throwable failure) {
    return Stream.iterate(failure, Objects::nonNull, Throwable::getCause)
        .limit(MAX_CAUSES)
        .map(cause -> cause.getClass().getSimpleName() + "@" + origin(cause))
        .collect(Collectors.joining(","));
  }

  private static String origin(Throwable failure) {
    return Arrays.stream(failure.getStackTrace())
        .filter(frame -> frame.getClassName().startsWith("net.firedevops.firemud."))
        .findFirst()
        .map(frame ->
            frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1)
                + ":"
                + frame.getLineNumber())
        .orElse("unavailable");
  }

  /** Separates a CPU-starved container from slow code; zero means the figure is unavailable. */
  private static long throttledMicros() {
    try (var lines = Files.lines(CPU_ACCOUNTING)) {
      return lines
          .filter(line -> line.matches("throttled_usec [0-9]{1,18}"))
          .mapToLong(line -> Long.parseLong(line.substring(line.indexOf(' ') + 1)))
          .findFirst()
          .orElse(0L);
    } catch (IOException | RuntimeException unavailable) {
      return 0L;
    }
  }

  private static final class Timer implements Consumer<String> {
    private final int attempt;
    private final long throttledBefore = throttledMicros();
    private final long started = System.nanoTime();
    private long previous = started;

    private Timer(int attempt) {
      this.attempt = attempt;
    }

    @Override
    public void accept(String step) {
      long now = System.nanoTime();
      LOG.info(
          "Installed fixture original NEW final step attempt={} step={} step_ms={} elapsed_ms={}",
          attempt,
          step,
          Duration.ofNanos(now - previous).toMillis(),
          Duration.ofNanos(now - started).toMillis());
      previous = now;
    }

    private void finish(String outcome, String causes) {
      LOG.info(
          "Installed fixture original NEW final attempt={} outcome={} since_last_step_ms={}"
              + " elapsed_ms={} cpu_throttled_ms={} load_average={} causes={}",
          attempt,
          outcome,
          Duration.ofNanos(System.nanoTime() - previous).toMillis(),
          Duration.ofNanos(System.nanoTime() - started).toMillis(),
          (throttledMicros() - throttledBefore) / 1000,
          ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage(),
          causes);
    }
  }
}
