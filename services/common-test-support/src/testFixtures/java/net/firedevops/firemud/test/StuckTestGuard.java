package net.firedevops.firemud.test;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/**
 * Ends a test JVM in which no test or class has started or finished for a long time.
 *
 * <p>JUnit's own time limit only interrupts test and lifecycle methods. This covers the rest: code
 * that ignores the interrupt, and extensions such as Testcontainers starting or stopping a
 * container. It prints where every thread is before it ends the JVM, so the stuck place is known.
 */
public final class StuckTestGuard implements TestExecutionListener {
  /** Set for every Test task in the root build; without it the guard is off. */
  private static final String LIMIT_PROPERTY = "firemud.test.stuck-minutes";

  private static final int STUCK_EXIT_CODE = 86;

  private final Duration limit;
  private final Consumer<String> onStuck;

  // Guarded by this, so new progress or a finished run always wins over an older reading.
  private Progress last;
  private Thread watcher;

  /** Used by the JUnit launcher. */
  public StuckTestGuard() {
    this(Duration.ofMinutes(Long.getLong(LIMIT_PROPERTY, 0L)), StuckTestGuard::endJvm);
  }

  StuckTestGuard(Duration limit, Consumer<String> onStuck) {
    this.limit = limit;
    this.onStuck = onStuck;
  }

  @Override
  public synchronized void testPlanExecutionStarted(TestPlan plan) {
    if (!limit.isPositive()) return;
    record("test run started");
    watcher = Thread.ofPlatform().daemon().name("stuck-test-guard").start(this::watch);
  }

  @Override
  public void executionStarted(TestIdentifier test) {
    record("started " + test.getUniqueId());
  }

  @Override
  public void executionFinished(TestIdentifier test, TestExecutionResult result) {
    record("finished " + test.getUniqueId());
  }

  @Override
  public synchronized void testPlanExecutionFinished(TestPlan plan) {
    var current = watcher;
    watcher = null;
    if (current != null) current.interrupt();
  }

  private synchronized void record(String event) {
    last = new Progress(event, System.nanoTime());
  }

  private void watch() {
    try {
      long remaining = remainingOrReport();
      while (remaining > 0) {
        TimeUnit.NANOSECONDS.sleep(remaining);
        remaining = remainingOrReport();
      }
    } catch (InterruptedException finished) {
      Thread.currentThread().interrupt();
    }
  }

  /** The time left before this run counts as stuck, or zero once it was reported or finished. */
  private synchronized long remainingOrReport() {
    if (watcher != Thread.currentThread()) return 0;
    long remaining = limit.toNanos() - (System.nanoTime() - last.atNanos());
    if (remaining <= 0) onStuck.accept(report(last));
    return remaining;
  }

  private String report(Progress progress) {
    var text =
        new StringBuilder("STUCK TEST: nothing started or finished for ")
            .append(limit)
            .append(". Last: ")
            .append(progress.event())
            .append('\n');
    for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
      var thread = entry.getKey();
      text.append('"')
          .append(thread.getName())
          .append("\" ")
          .append(thread.getState())
          .append('\n');
      for (var frame : entry.getValue()) text.append("    at ").append(frame).append('\n');
    }
    return text.toString();
  }

  private static void endJvm(String report) {
    // Gradle replaces System.err and would lose the text with the JVM, but it passes on the real
    // one.
    try (var stderr = new PrintStream(new FileOutputStream(FileDescriptor.err), true, UTF_8)) {
      stderr.println(report);
    }
    // Shutdown hooks could wait for the very thing that is stuck.
    Runtime.getRuntime().halt(STUCK_EXIT_CODE);
  }

  private record Progress(String event, long atNanos) {}
}
