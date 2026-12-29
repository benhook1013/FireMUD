package net.firedevops.firemud.gamesession.repository;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiPredicate;
import java.util.function.Function;
import net.firedevops.firemud.common.logging.FailureCauses;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A slow attempt may finish its current step, but cannot take time or rows from the next duty. */
final class AdmittedTeardownSweep {
  private static final Logger LOG = LoggerFactory.getLogger(AdmittedTeardownSweep.class);

  enum Duty {
    RELEASE(24),
    FINAL(16),
    RECEIPT(24);

    final int limit;

    Duty(int limit) {
      this.limit = limit;
    }
  }

  private final Set<Duty> running = ConcurrentHashMap.newKeySet();
  private final Function<Duty, UUID> claim;
  private final BiPredicate<Duty, UUID> attempt;
  private final long sliceNanos;

  AdmittedTeardownSweep(
      Function<Duty, UUID> claim, BiPredicate<Duty, UUID> attempt, Duration slice) {
    this.claim = claim;
    this.attempt = attempt;
    this.sliceNanos = slice.toNanos();
  }

  /** Counts deferred attempts, including a busy or timed out duty. Never counts the backlog. */
  int run() {
    return run(Duty.values());
  }

  int run(Duty... duties) {
    // Spring tracks transactions on the calling thread, before we dispatch any work.
    CanonicalGameplayAdmittedTeardownRepository.noAmbientTransaction();
    int deferred = 0;
    for (Duty duty : duties) {
      if (Thread.currentThread().isInterrupted()) break;
      if (!running.add(duty)) {
        deferred++;
        continue;
      }
      long deadline = System.nanoTime() + sliceNanos;
      var task =
          new FutureTask<>(() -> {
            try {
              return drain(duty, deadline);
            } finally {
              running.remove(duty);
            }
          });
      Thread.ofVirtual().name("admitted-teardown-" + duty).start(task);
      try {
        deferred += task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      } catch (TimeoutException timedOut) {
        // Do not cancel an in-flight effect. Its owner still has to retain the outcome.
        deferred++;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return deferred + 1;
      } catch (ExecutionException failed) {
        if (failed.getCause() instanceof Error error) throw error;
        LOG.warn("Admitted cleanup unavailable duty={} causes={}", duty, FailureCauses.of(failed));
        deferred++;
      }
    }
    return deferred;
  }

  private int drain(Duty duty, long deadline) {
    int deferred = 0;
    for (int i = 0; i < duty.limit && deadline - System.nanoTime() > 0; i++) {
      UUID id = claim.apply(duty);
      if (id == null) break;
      // Finish the claimed item; the loop gate prevents another claim after the deadline.
      try {
        if (!attempt.test(duty, id)) deferred++;
      } catch (RuntimeException unresolved) {
        deferred++;
        LOG.warn("Admitted cleanup deferred duty={} causes={}", duty, FailureCauses.of(unresolved));
      }
    }
    return deferred;
  }
}
