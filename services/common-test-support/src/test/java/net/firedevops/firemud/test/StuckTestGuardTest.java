package net.firedevops.firemud.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

class StuckTestGuardTest {
  private final TestPlan plan = mock(TestPlan.class);

  @Test
  void reportsWhereEveryThreadIsOnceNothingHasProgressed() throws Exception {
    var stuck = new CompletableFuture<String>();
    new StuckTestGuard(Duration.ofMillis(50), stuck::complete).testPlanExecutionStarted(plan);

    assertThat(stuck.get(10, TimeUnit.SECONDS))
        .contains("STUCK TEST", "test run started", Thread.currentThread().getName());
  }

  @Test
  void aFinishedRunIsNeverReported() throws Exception {
    var stuck = new CompletableFuture<String>();
    var guard = new StuckTestGuard(Duration.ofMillis(300), stuck::complete);
    guard.testPlanExecutionStarted(plan);
    guard.testPlanExecutionFinished(plan);

    TimeUnit.MILLISECONDS.sleep(600);
    assertThat(stuck).isNotDone();
  }

  @Test
  void progressOrTheEndOfTheRunWinsOverAnExpiredWait() throws Exception {
    for (boolean finishes : new boolean[] {true, false}) {
      var stuck = new CompletableFuture<String>();
      var guard = new StuckTestGuard(Duration.ofSeconds(1), stuck::complete);
      guard.testPlanExecutionStarted(plan);
      // Long enough for the watcher to start its wait, which then ends while this thread holds the
      // guard.
      TimeUnit.MILLISECONDS.sleep(200);
      synchronized (guard) {
        TimeUnit.MILLISECONDS.sleep(1200);
        if (finishes) {
          guard.testPlanExecutionFinished(plan);
        } else {
          guard.executionStarted(mock(TestIdentifier.class));
        }
      }
      TimeUnit.MILLISECONDS.sleep(100);
      assertThat(stuck).isNotDone();
      guard.testPlanExecutionFinished(plan);
    }
  }
}
