package net.firedevops.firemud.accountservice.service.session;

import io.grpc.Context;
import io.grpc.Deadline;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** One retained caller/operation cutoff for the read-only lineage registry proof. */
final class AccountLineageRedisReadBudget {
  private final Context caller = Context.current();
  private final Deadline operationDeadline;

  AccountLineageRedisReadBudget(Deadline operationDeadline) {
    this.operationDeadline = operationDeadline;
  }

  Duration remaining() {
    return Duration.ofNanos(remainingNanos());
  }

  private long remainingNanos() {
    if (Thread.currentThread().isInterrupted() || caller.isCancelled()) throw unavailable();
    long remaining = operationDeadline.timeRemaining(TimeUnit.NANOSECONDS);
    var deadline = caller.getDeadline();
    if (deadline != null)
      remaining = Math.min(remaining, deadline.timeRemaining(TimeUnit.NANOSECONDS));
    if (remaining <= 0L) throw unavailable();
    return remaining;
  }

  // Only cancel our wait. A late connection still needs closing, and a late token needs wiping.
  <T> T await(Supplier<? extends CompletionStage<T>> dispatch, Consumer<T> discard) {
    remainingNanos();
    var wait = new CompletableFuture<T>();
    Context.CancellationListener listener = ignored -> wait.completeExceptionally(unavailable());
    caller.addListener(listener, Runnable::run);
    try {
      remainingNanos();
      var pending = dispatch.get();
      pending.whenComplete((value, failure) -> {
        if (failure != null) wait.completeExceptionally(failure);
        else if (!wait.complete(value) && value != null) discard.accept(value);
      });
      T value = wait.get(remainingNanos(), TimeUnit.NANOSECONDS);
      remainingNanos();
      return value;
    } catch (InterruptedException interrupted) {
      abandon(wait, discard);
      Thread.currentThread().interrupt();
      throw unavailable();
    } catch (ExecutionException | TimeoutException | RuntimeException failure) {
      abandon(wait, discard);
      throw unavailable();
    } finally {
      caller.removeListener(listener);
    }
  }

  // If completion won just before timeout, the value is ours to discard here.
  private static <T> void abandon(CompletableFuture<T> wait, Consumer<T> discard) {
    if (!wait.completeExceptionally(unavailable()) && !wait.isCompletedExceptionally()) {
      T value = wait.getNow(null);
      if (value != null) discard.accept(value);
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Account lineage Redis read is unavailable");
  }
}
