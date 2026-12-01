package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

final class CanonicalGameplayOriginalNewCapacityExecutionHandoffTest {
  @Test
  void ownedReadbackIsNotExposedBeforePhysicalPermitRelease() throws Exception {
    var cleanup = new CompletableFuture<Void>();
    var captured = new AtomicReference<CanonicalGameplayOriginalNewCapacityExecutionBudget>();
    var callerThread = new AtomicReference<Thread>();
    var result = new Object();
    var operations =
        (java.util.concurrent.Semaphore)
            java.util.Objects.requireNonNull(
                org.springframework.test.util.ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int priorPermits = operations.availablePermits();
    var permitsAtHandoff = new java.util.concurrent.atomic.AtomicInteger(-1);
    try (var caller = Executors.newVirtualThreadPerTaskExecutor()) {
      var handoff =
          caller.submit(() -> {
            callerThread.set(Thread.currentThread());
            var owned =
                CanonicalGameplayOriginalNewCapacityExecutionBudget.runOwned(
                    Clock.systemUTC(),
                    Long.MAX_VALUE,
                    budget -> {
                      captured.set(budget);
                      budget.retainUntilAsyncClose(cleanup);
                      return result;
                    },
                    ignored -> {});
            return owned;
          });
      try {
        Awaitility.await()
            .atMost(2, TimeUnit.SECONDS)
            .untilAsserted(() -> {
              var budget = captured.get();
              assertThat(budget).isNotNull();
              var published =
                  (CompletableFuture<?>)
                      java.util.Objects.requireNonNull(
                          org.springframework.test.util.ReflectionTestUtils.getField(
                              budget, "result"));
              assertThat(published).isCompleted();
              var lifecycle =
                  java.util.Objects.requireNonNull(
                      org.springframework.test.util.ReflectionTestUtils.getField(
                          budget, "lifecycle"));
              synchronized (lifecycle) {
                assertThat(
                        org.springframework.test.util.ReflectionTestUtils.getField(
                            budget, "workerDone"))
                    .isEqualTo(true);
              }
              assertThat(handoff).isNotDone();
              assertThat(cleanup).isNotDone();
              Thread thread = callerThread.get();
              assertThat(thread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
              assertThat(
                      java.util.Arrays.stream(thread.getStackTrace())
                          .anyMatch(frame -> frame.getClassName().contains("CompletableFuture")))
                  .as("caller is blocked in the physical-release completion wait")
                  .isTrue();
            });
        // Sample the permit synchronously when physical release is signalled, so it must
        // already be back before the caller can be handed the readback.
        ((CompletableFuture<?>)
                java.util.Objects.requireNonNull(
                    org.springframework.test.util.ReflectionTestUtils.getField(
                        captured.get(), "physicallyReleased")))
            .thenRun(() -> permitsAtHandoff.set(operations.availablePermits()));
      } finally {
        cleanup.complete(null);
      }
      assertThat(handoff.get(2, TimeUnit.SECONDS)).isSameAs(result);
      assertThat(permitsAtHandoff).hasValue(priorPermits);
    }
  }

  @Test
  void callerDeadlineDuringPhysicalReleaseWaitDisposesTheResultOnce() throws Exception {
    var cleanup = new CompletableFuture<Void>();
    var captured = new AtomicReference<CanonicalGameplayOriginalNewCapacityExecutionBudget>();
    var disposals = new java.util.concurrent.atomic.AtomicInteger();
    var result = new Object();
    try (var caller = Executors.newVirtualThreadPerTaskExecutor()) {
      long deadline = System.currentTimeMillis() + 1_500L;
      var handoff =
          caller.submit(() ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.runOwned(
                  Clock.systemUTC(),
                  deadline,
                  budget -> {
                    captured.set(budget);
                    budget.retainUntilAsyncClose(cleanup);
                    return result;
                  },
                  disposed -> {
                    if (disposed == result) disposals.incrementAndGet();
                  }));
      try {
        Awaitility.await()
            .atMost(2, TimeUnit.SECONDS)
            .untilAsserted(() -> {
              var budget = captured.get();
              assertThat(budget).isNotNull();
              var lifecycle =
                  java.util.Objects.requireNonNull(
                      org.springframework.test.util.ReflectionTestUtils.getField(
                          budget, "lifecycle"));
              synchronized (lifecycle) {
                assertThat(
                        org.springframework.test.util.ReflectionTestUtils.getField(
                            budget, "workerDone"))
                    .isEqualTo(true);
              }
              // The worker disposes an unclaimed result before it finishes, so a finished worker
              // with no disposal proves the caller claimed the result and is in the release wait.
              assertThat(disposals).hasValue(0);
              assertThat(handoff).isNotDone();
            });
        // The caller's deadline passes while release is pending: it fails without the result.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> handoff.get(2, TimeUnit.SECONDS))
            .hasCauseInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      } finally {
        cleanup.complete(null);
      }
      Awaitility.await().atMost(2, TimeUnit.SECONDS).until(() -> disposals.get() == 1);
      assertThat(disposals).hasValue(1);
    }
  }
}
