package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Another player's step on the same issuer partition got in the way of this one. The partition
 * takes one physical change at a time, and each change is proven against the state of every member,
 * so players entering or leaving together meet here. Nothing is wrong and nothing was decided:
 * exactly the same step can be repeated.
 */
final class CanonicalGameplayIssuerPartitionBusyException extends IllegalStateException {
  private static final long serialVersionUID = 1L;
  private static final long LONGEST_PAUSE_MILLIS = 40;

  /**
   * A step always gets this long, even for a caller whose own time is nearly over. An issued change
   * that is left unfinished holds up everyone else on the partition.
   */
  private static final long SHORTEST_LIMIT_SECONDS = 2;

  /** For work that no player is waiting on, or that must not outlive the caller by much. */
  private static final long CLEANUP_LIMIT_SECONDS = 5;

  CanonicalGameplayIssuerPartitionBusyException(String message) {
    super(message);
  }

  /** Repeats one exactly resumable step while other players' steps are in its way. */
  static <T> T whileBusy(Deadline callerDeadline, Supplier<T> step) {
    var shortest = Deadline.after(SHORTEST_LIMIT_SECONDS, TimeUnit.SECONDS);
    var limit = callerDeadline.isBefore(shortest) ? shortest : callerDeadline;
    while (true) {
      try {
        return step.get();
      } catch (RuntimeException failure) {
        if (!isBusy(failure) || limit.isExpired()) throw failure;
        pause(failure);
      }
    }
  }

  static void whileBusy(Runnable cleanupStep) {
    whileBusy(
        Deadline.after(CLEANUP_LIMIT_SECONDS, TimeUnit.SECONDS),
        () -> {
          cleanupStep.run();
          return null;
        });
  }

  private static boolean isBusy(Throwable failure) {
    for (var cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof CanonicalGameplayIssuerPartitionBusyException) return true;
    }
    return false;
  }

  private static void pause(RuntimeException failure) {
    try {
      Thread.sleep(ThreadLocalRandom.current().nextLong(5, LONGEST_PAUSE_MILLIS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw failure;
    }
  }
}
