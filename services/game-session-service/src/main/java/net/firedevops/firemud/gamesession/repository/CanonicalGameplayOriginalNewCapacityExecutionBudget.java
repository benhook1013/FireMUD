package net.firedevops.firemud.gamesession.repository;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.ProxyConnection;
import io.grpc.Context;
import io.grpc.Deadline;
import io.lettuce.core.api.StatefulConnection;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.jooq.ConnectionProvider;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.jooq.impl.DefaultTransactionProvider;
import org.postgresql.jdbc.PgConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.ConnectionProxy;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/** Resource boundary only for original-NEW capacity execution, never a shared datasource policy. */
final class CanonicalGameplayOriginalNewCapacityExecutionBudget {
  private static final Logger LOG =
      LoggerFactory.getLogger(CanonicalGameplayOriginalNewCapacityExecutionBudget.class);
  static final long MAX_OPERATION_MILLIS = 5_000L;
  static final int MAX_IN_FLIGHT_OPERATIONS = 4;
  private static final Semaphore OPERATIONS = new Semaphore(MAX_IN_FLIGHT_OPERATIONS);
  static final int MAX_BACKGROUND_OPERATIONS = 2;
  private static final Semaphore BACKGROUND_OPERATIONS = new Semaphore(MAX_BACKGROUND_OPERATIONS);
  private static final AtomicInteger RELEASE_FAILURE_RETAINED_OPERATIONS = new AtomicInteger();
  private static final AtomicInteger RETIRE_FAILURE_RETAINED_OPERATIONS = new AtomicInteger();
  private static final AtomicInteger REDIS_CLOSE_FAILURE_RETAINED_OPERATIONS = new AtomicInteger();

  static {
    Gauge.builder(
            "original_new_capacity_sql_release_failure_retained_operations",
            RELEASE_FAILURE_RETAINED_OPERATIONS,
            AtomicInteger::get)
        .description("Capacity SQL operation permits retained after an uncertain provider release")
        .register(Metrics.globalRegistry);
    Gauge.builder(
            "original_new_capacity_sql_retire_failure_retained_operations",
            RETIRE_FAILURE_RETAINED_OPERATIONS,
            AtomicInteger::get)
        .description("Capacity SQL operation permits retained after unproved connection retirement")
        .register(Metrics.globalRegistry);
    Gauge.builder(
            "original_new_capacity_redis_close_failure_retained_operations",
            REDIS_CLOSE_FAILURE_RETAINED_OPERATIONS,
            AtomicInteger::get)
        .description(
            "Capacity operation permits retained after failed or over-deadline Redis disposal")
        .register(Metrics.globalRegistry);
  }

  private final ThreadFactory cancellationThreads;
  private final boolean background;
  private final AtomicBoolean releaseFailureRecorded = new AtomicBoolean();
  private final AtomicBoolean retireFailureRecorded = new AtomicBoolean();
  private boolean redisCloseFailureRecorded;
  private final AtomicInteger outstandingConnections = new AtomicInteger();
  private final Context caller;
  private final Clock clock;
  private final Deadline deadline;
  private final long absoluteDeadlineMillis;
  private final AtomicBoolean cancelled = new AtomicBoolean();
  private final CompletableFuture<Object> result = new CompletableFuture<>();
  private final CompletableFuture<Void> physicallyReleased = new CompletableFuture<>();
  private final CompletableFuture<Void> resourcesDrained = new CompletableFuture<>();
  private final Object resources = new Object();
  private final Object lifecycle = new Object();
  private final Map<Connection, OwnedConnection> connections = new IdentityHashMap<>();
  private final Map<DSLContext, DSLContext> contexts = new IdentityHashMap<>();
  private Statement active;
  private OwnedConnection activeConnection;
  private int outstandingAsyncCloses;
  private int outstandingRetainedWork;
  private boolean workerDone;
  private boolean cancellationStarted;
  private boolean cancellationDone;
  private boolean released;
  private Runnable onPhysicalRelease;
  private Runnable settleAfterDrain;
  private boolean releaseDeferred;

  private CanonicalGameplayOriginalNewCapacityExecutionBudget(
      Clock clock,
      long explicitDeadline,
      ThreadFactory cancellationThreads,
      boolean background,
      Deadline enclosingDeadline,
      Deadline entryDeadline) {
    this.background = background;
    this.clock = clock;
    this.cancellationThreads = Objects.requireNonNull(cancellationThreads);
    caller = Context.current();
    long startedMillis = clock.millis();
    long nanos = TimeUnit.MILLISECONDS.toNanos(MAX_OPERATION_MILLIS);
    if (caller.getDeadline() != null)
      nanos = Math.min(nanos, caller.getDeadline().timeRemaining(TimeUnit.NANOSECONDS));
    if (enclosingDeadline != null)
      nanos = Math.min(nanos, enclosingDeadline.timeRemaining(TimeUnit.NANOSECONDS));
    Deadline local = entryDeadline;
    if (explicitDeadline != Long.MAX_VALUE) {
      long remaining;
      try {
        remaining = Math.subtractExact(explicitDeadline, startedMillis);
      } catch (ArithmeticException invalid) {
        throw unavailable();
      }
      long explicitNanos = TimeUnit.MILLISECONDS.toNanos(Math.min(MAX_OPERATION_MILLIS, remaining));
      nanos = Math.min(nanos, explicitNanos);
      local = local.minimum(Deadline.after(explicitNanos, TimeUnit.NANOSECONDS));
    }
    // Bound the exported Redis cutoff by what remains of the entry budget after the wall sample,
    // so a stall before the sample cannot push it past the local cap. Round down: rounding up
    // could let Redis accept a dispatched mutation after the monotonic budget expires.
    long entryMillis =
        TimeUnit.NANOSECONDS.toMillis(entryDeadline.timeRemaining(TimeUnit.NANOSECONDS));
    if (nanos <= 0 || entryMillis <= 0 || caller.isCancelled()) throw unavailable();
    try {
      absoluteDeadlineMillis =
          Math.min(
              explicitDeadline,
              Math.addExact(
                  startedMillis, Math.min(TimeUnit.NANOSECONDS.toMillis(nanos), entryMillis)));
    } catch (ArithmeticException invalid) {
      throw unavailable();
    }
    if (enclosingDeadline != null) local = local.minimum(enclosingDeadline);
    deadline = caller.getDeadline() == null ? local : local.minimum(caller.getDeadline());
  }

  static <T> T run(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation) {
    return run(
        clock,
        explicitDeadline,
        operation,
        Thread.ofVirtual().name("original-new-capacity-sql-cancel").factory());
  }

  static <T> T run(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      ThreadFactory cancellationThreads) {
    return run(clock, explicitDeadline, operation, cancellationThreads, false, null, null);
  }

  static <T> T runWithin(
      Clock clock,
      long explicitDeadline,
      Deadline enclosingDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation) {
    return run(
        clock,
        explicitDeadline,
        operation,
        Thread.ofVirtual().name("original-new-capacity-sql-cancel").factory(),
        false,
        null,
        null,
        Objects.requireNonNull(enclosingDeadline));
  }

  static <T> T runBackground(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation) {
    return run(
        clock,
        explicitDeadline,
        operation,
        Thread.ofVirtual().name("original-new-capacity-sql-cancel").factory(),
        true,
        null,
        null);
  }

  /** Notify only once admission refuses or all admitted physical work has finished. */
  static <T> T runBackground(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      Runnable onPhysicalRelease) {
    return run(
        clock,
        explicitDeadline,
        operation,
        Thread.ofVirtual().name("original-new-capacity-sql-cancel").factory(),
        true,
        null,
        Objects.requireNonNull(onPhysicalRelease));
  }

  static <T> T runBackgroundWithin(
      Clock clock,
      long explicitDeadline,
      Deadline enclosingDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      Runnable onPhysicalRelease) {
    return run(
        clock,
        explicitDeadline,
        operation,
        Thread.ofVirtual().name("original-new-capacity-sql-cancel").factory(),
        true,
        null,
        onPhysicalRelease,
        Objects.requireNonNull(enclosingDeadline));
  }

  /** A cleanup claim ends when its logical work can no longer issue writes. */
  static <T> T runBackgroundCleanup(
      Clock clock,
      long explicitDeadline,
      Deadline enclosingDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      Runnable onLogicalFinish) {
    return run(
        clock,
        explicitDeadline,
        operation,
        Thread.ofVirtual().name("original-new-capacity-sql-cancel").factory(),
        true,
        null,
        null,
        enclosingDeadline,
        Objects.requireNonNull(onLogicalFinish));
  }

  /** A result with private resources transfers ownership only after the caller's deadline check. */
  static <T> T runOwned(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      Consumer<T> disposeAbandoned) {
    Objects.requireNonNull(disposeAbandoned);
    return run(
        clock,
        explicitDeadline,
        operation,
        Thread.ofVirtual().name("original-new-capacity-sql-cancel").factory(),
        false,
        new OwnedResult<>((budget, value) -> disposeAbandoned.accept(value), true),
        null);
  }

  /** A local settlement inherits the abandoned claim's slot after its resources drain. */
  static <T> T runWithAbandonedSettlement(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      Deadline enclosingDeadline,
      Predicate<T> needsSettlement,
      Supplier<T> acknowledgedResult,
      BiConsumer<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> settleAbandoned,
      Consumer<Consumer<Boolean>> exposePermit) {
    return run(
        clock,
        explicitDeadline,
        operation,
        Thread.ofVirtual().name("original-new-capacity-sql-cancel").factory(),
        false,
        new OwnedResult<>(
            (budget, value) ->
                budget.settleWithInheritedPermit(scoped -> {
                  settleAbandoned.accept(scoped, value);
                  return null;
                }),
            true,
            needsSettlement,
            acknowledgedResult,
            exposePermit),
        null,
        enclosingDeadline);
  }

  static <T extends StatefulConnection<?, ?>> T runOwnedRedisConnection(
      Clock clock, Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation) {
    return run(
        clock,
        Long.MAX_VALUE,
        operation,
        Thread.ofVirtual().name("original-new-capacity-sql-cancel").factory(),
        false,
        new OwnedResult<>(
            CanonicalGameplayOriginalNewCapacityExecutionBudget::closeAbandonedRedisConnection,
            false),
        null);
  }

  private record OwnedResult<T>(
      BiConsumer<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> disposeAbandoned,
      boolean awaitPhysicalRelease,
      Predicate<T> needsSettlement,
      Supplier<T> acknowledgedResult,
      Consumer<Consumer<Boolean>> exposePermit) {
    private OwnedResult(
        BiConsumer<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> disposeAbandoned,
        boolean awaitPhysicalRelease) {
      this(disposeAbandoned, awaitPhysicalRelease, null, null, null);
    }
  }

  private static <T> T run(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      ThreadFactory cancellationThreads,
      boolean background,
      OwnedResult<T> ownedResult,
      Runnable onPhysicalRelease) {
    return run(
        clock,
        explicitDeadline,
        operation,
        cancellationThreads,
        background,
        ownedResult,
        onPhysicalRelease,
        null);
  }

  private static <T> T run(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      ThreadFactory cancellationThreads,
      boolean background,
      OwnedResult<T> ownedResult,
      Runnable onPhysicalRelease,
      Deadline enclosingDeadline) {
    return run(
        clock,
        explicitDeadline,
        operation,
        cancellationThreads,
        background,
        ownedResult,
        onPhysicalRelease,
        enclosingDeadline,
        null);
  }

  private static <T> T run(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      ThreadFactory cancellationThreads,
      boolean background,
      OwnedResult<T> ownedResult,
      Runnable onPhysicalRelease,
      Deadline enclosingDeadline,
      Runnable onLogicalFinish) {
    return run(
        clock,
        explicitDeadline,
        operation,
        cancellationThreads,
        background,
        ownedResult,
        onPhysicalRelease,
        enclosingDeadline,
        onLogicalFinish,
        false);
  }

  private static <T> T run(
      Clock clock,
      long explicitDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
      ThreadFactory cancellationThreads,
      boolean background,
      OwnedResult<T> ownedResult,
      Runnable onPhysicalRelease,
      Deadline enclosingDeadline,
      Runnable onLogicalFinish,
      boolean inheritedPermit) {
    Deadline entryDeadline = Deadline.after(MAX_OPERATION_MILLIS, TimeUnit.MILLISECONDS);
    final CanonicalGameplayOriginalNewCapacityExecutionBudget budget;
    try {
      budget =
          new CanonicalGameplayOriginalNewCapacityExecutionBudget(
              clock,
              explicitDeadline,
              cancellationThreads,
              background,
              enclosingDeadline,
              entryDeadline);
      budget.check();
      // Background reads and transfer work share the same four-operation ceiling, but cannot
      // consume the two slots reserved for final admission. Neither class waits in a queue.
      if (background && !BACKGROUND_OPERATIONS.tryAcquire()) throw unavailable();
      if (!inheritedPermit && !OPERATIONS.tryAcquire()) {
        if (background) BACKGROUND_OPERATIONS.release();
        throw unavailable();
      }
    } catch (RuntimeException | Error refusal) {
      if (inheritedPermit) OPERATIONS.release();
      if (onLogicalFinish != null) onLogicalFinish.run();
      if (onPhysicalRelease != null) onPhysicalRelease.run();
      throw refusal;
    }
    budget.onPhysicalRelease = onPhysicalRelease;
    boolean deferRelease = ownedResult != null && ownedResult.needsSettlement() != null;
    budget.releaseDeferred = deferRelease;
    boolean permitExposed = false;
    var resultClaimed = ownedResult == null ? null : new CompletableFuture<Boolean>();
    Context.CancellationListener listener = ignored -> budget.cancel();
    budget.caller.addListener(listener, Runnable::run);
    try {
      Runnable resource =
          () -> {
            Context previous = budget.caller.attach();
            T value = null;
            Throwable failure = null;
            try {
              budget.check();
              value = operation.apply(budget);
              budget.check();
            } catch (RuntimeException | Error unavailable) {
              failure = unavailable;
            } finally {
              try {
                try {
                  if (onLogicalFinish != null) onLogicalFinish.run();
                } finally {
                  budget.releaseOutstandingConnections();
                }
              } catch (RuntimeException | Error cleanupFailure) {
                if (failure == null) failure = cleanupFailure;
                else if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
              }
              try {
                if (deferRelease) {
                  // The creating commit can be acknowledged before jOOQ cleanup returns.
                  T completed = value != null ? value : ownedResult.acknowledgedResult().get();
                  synchronized (budget.lifecycle) {
                    budget.settleAfterDrain =
                        completed == null || !ownedResult.needsSettlement().test(completed)
                            ? null
                            : () -> ownedResult.disposeAbandoned().accept(budget, completed);
                  }
                  budget.workerFinished();
                  budget.publishResult(value, failure);
                } else if (resultClaimed != null) {
                  try {
                    budget.publishResult(value, failure);
                    if (!resultClaimed.join() && value != null) {
                      ownedResult.disposeAbandoned().accept(budget, value);
                    }
                  } finally {
                    budget.workerFinished();
                  }
                } else {
                  budget.workerFinished();
                  budget.publishResult(value, failure);
                }
              } finally {
                budget.caller.detach(previous);
              }
            }
          };
      try {
        Thread.ofVirtual().name("original-new-capacity-resource").start(resource);
      } catch (RuntimeException | Error startupFailure) {
        // No worker started: always finish the lifecycle, and keep the startup failure primary.
        try {
          if (onLogicalFinish != null) onLogicalFinish.run();
        } catch (RuntimeException | Error notificationFailure) {
          startupFailure.addSuppressed(notificationFailure);
        } finally {
          synchronized (budget.lifecycle) {
            budget.workerDone = true;
            budget.releaseIfFinished();
          }
        }
        throw startupFailure;
      }
      @SuppressWarnings("unchecked")
      T value = (T) budget.result.get(budget.remainingNanos(), TimeUnit.NANOSECONDS);
      budget.check();
      if (deferRelease) {
        // The slot stays reserved until exposure or abandonment wins this deadline check.
        budget.resourcesDrained.get(budget.remainingNanos(), TimeUnit.NANOSECONDS);
        budget.check();
        if (ownedResult.exposePermit() != null && ownedResult.needsSettlement().test(value)) {
          ownedResult.exposePermit().accept(budget::finishSendClaim);
          permitExposed = true;
        }
        resultClaimed.complete(true);
      } else if (resultClaimed != null) {
        resultClaimed.complete(true);
        // A claimed connection transfers directly to the caller. An abandoned one must be
        // retired by the worker before that worker can release the operation permit.
        if (!ownedResult.awaitPhysicalRelease()) return value;
        // Do not let the next SQL phase race the physical release of a claimed heap result.
        boolean exposed = false;
        try {
          budget.physicallyReleased.get(budget.remainingNanos(), TimeUnit.NANOSECONDS);
          budget.check();
          exposed = true;
        } finally {
          if (!exposed && value != null) ownedResult.disposeAbandoned().accept(budget, value);
        }
      }
      return value;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      budget.cancel();
      throw unavailable();
    } catch (java.util.concurrent.ExecutionException failure) {
      if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
      throw unavailable();
    } catch (java.util.concurrent.TimeoutException | RuntimeException failure) {
      budget.cancel();
      throw unavailable();
    } finally {
      if (resultClaimed != null) resultClaimed.complete(false);
      budget.caller.removeListener(listener);
      if (deferRelease && !permitExposed) budget.finishSendClaim(resultClaimed.join());
    }
  }

  private void finishSendClaim(boolean enteringStub) {
    synchronized (lifecycle) {
      if (!releaseDeferred) throw new IllegalStateException("Account send claim already finished");
      releaseDeferred = false;
      if (enteringStub) settleAfterDrain = null;
      releaseIfFinished();
    }
  }

  private void workerFinished() {
    synchronized (lifecycle) {
      workerDone = true;
      releaseIfFinished();
    }
  }

  private void publishResult(Object value, Throwable failure) {
    if (failure != null) {
      result.completeExceptionally(failure);
      return;
    }
    try {
      check();
      result.complete(value);
    } catch (RuntimeException expired) {
      result.completeExceptionally(expired);
    }
  }

  long remainingNanos() {
    if (cancelled.get() || caller.isCancelled()) throw unavailable();
    long remainingMillis;
    try {
      remainingMillis = Math.subtractExact(absoluteDeadlineMillis, clock.millis());
    } catch (ArithmeticException invalid) {
      throw unavailable();
    }
    long nanos =
        Math.min(
            deadline.timeRemaining(TimeUnit.NANOSECONDS),
            TimeUnit.MILLISECONDS.toNanos(remainingMillis));
    if (nanos <= 0) throw unavailable();
    return nanos;
  }

  long remainingMillis() {
    return Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos()));
  }

  /** Caps an already opened, explicitly read-only PostgreSQL transaction. */
  void boundReadOnlyTransaction(DSLContext transaction) {
    // Cap the whole read, including later statements that wait on locks even after
    // the JDBC loan has been retired. Preserve stricter server timeouts.
    long timeoutMillis = remainingMillis();
    transaction.fetchSingle(
        "SELECT set_config('statement_timeout', LEAST(?::bigint,"
            + " COALESCE(NULLIF(setting::bigint, 0), ?::bigint))::text, true)"
            + " FROM pg_settings WHERE name='statement_timeout'",
        timeoutMillis,
        timeoutMillis);
    // PostgreSQL does not shorten an already active transaction timer just by setting
    // another nonzero duration. Rearm it only if its current deadline is later.
    timeoutMillis = remainingMillis();
    transaction
        .fetchOptional(
            """
            SELECT CASE
              WHEN setting::bigint = 0
                THEN set_config(name, ?::text, true)
              WHEN setting::bigint - EXTRACT(EPOCH FROM clock_timestamp() - transaction_timestamp()) * 1000 > ?
                THEN CASE WHEN set_config(name, '0', true) = '0'
                  THEN set_config(name, ?::text, true)
                END
              ELSE setting
            END
            FROM pg_settings WHERE name='transaction_timeout'
            """,
            timeoutMillis,
            timeoutMillis,
            timeoutMillis)
        .orElseThrow(() ->
            new IllegalStateException(
                "Bounded Game Session reads require PostgreSQL transaction_timeout"));
  }

  Deadline operationDeadline() {
    check();
    // Snapshot the wall-clock bound too, so an exported RPC deadline never outlives the budget.
    // Anchor before sampling, so a pause after the sample cannot extend the exported cap.
    Deadline sampledAt = Deadline.after(0, TimeUnit.NANOSECONDS);
    return deadline.minimum(sampledAt.offset(remainingNanos(), TimeUnit.NANOSECONDS));
  }

  long absoluteDeadlineMillis() {
    check();
    return absoluteDeadlineMillis;
  }

  void check() {
    remainingNanos();
  }

  /** Releases the resource permit only after the registered Redis disposal succeeds. */
  void retainUntilAsyncClose(CompletableFuture<Void> closeAttempt) {
    retainUntilAsyncClose(closeAttempt, true);
  }

  /**
   * Registers permit custody for a disposal. A disposal registered before its close starts (the
   * connection is still in use) passes {@code closeStarted = false} and calls {@link
   * #watchAsyncClose} when the close actually starts, so an in-use connection is never reported as
   * a failed close.
   */
  void retainUntilAsyncClose(CompletableFuture<Void> closeAttempt, boolean closeStarted) {
    Objects.requireNonNull(closeAttempt);
    synchronized (lifecycle) {
      outstandingAsyncCloses++;
    }
    closeAttempt.whenComplete((ignored, failure) -> {
      if (failure != null) {
        recordRedisCloseRetained(redisCloseFailureCategory(failure));
        return;
      }
      synchronized (lifecycle) {
        outstandingAsyncCloses--;
        if (outstandingAsyncCloses == 0 && redisCloseFailureRecorded) {
          redisCloseFailureRecorded = false;
          REDIS_CLOSE_FAILURE_RETAINED_OPERATIONS.decrementAndGet();
        }
        releaseIfFinished();
      }
    });
    if (closeStarted) watchAsyncClose(closeAttempt);
  }

  /** Reports a started close still pending at the effective cutoff, even with no waiter. */
  void watchAsyncClose(CompletableFuture<Void> closeAttempt) {
    // Report a close still pending at the effective operation cutoff (monotonic or wall-clock,
    // whichever ends first) even when no caller awaits it.
    long effectiveRemainingNanos;
    try {
      effectiveRemainingNanos = remainingNanos();
    } catch (RuntimeException expired) {
      effectiveRemainingNanos = 0L;
    }
    CompletableFuture.runAsync(
        () -> {
          if (!closeAttempt.isDone()) recordRedisCloseRetained("timeout");
        },
        CompletableFuture.delayedExecutor(effectiveRemainingNanos, TimeUnit.NANOSECONDS));
  }

  /** Keeps this operation's permits until borrowed work has actually exited. */
  void retainUntilCompletion(CompletableFuture<?> work) {
    Objects.requireNonNull(work);
    synchronized (lifecycle) {
      outstandingRetainedWork++;
    }
    work.whenComplete((ignored, failure) -> {
      synchronized (lifecycle) {
        outstandingRetainedWork--;
        releaseIfFinished();
      }
    });
  }

  private void recordRedisCloseRetained(String category) {
    synchronized (lifecycle) {
      if (outstandingAsyncCloses == 0 || redisCloseFailureRecorded) return;
      redisCloseFailureRecorded = true;
      REDIS_CLOSE_FAILURE_RETAINED_OPERATIONS.incrementAndGet();
    }
    // Keep command data and selectors out of the diagnostic.
    LOG.warn("Original NEW Redis close failed; operation permit retained (category={})", category);
  }

  private static String redisCloseFailureCategory(Throwable failure) {
    Throwable cause =
        failure instanceof CompletionException && failure.getCause() != null
            ? failure.getCause()
            : failure;
    if (cause instanceof CancellationException) return "cancelled";
    if (cause instanceof io.lettuce.core.RedisConnectionException) return "redis-connection";
    if (cause instanceof io.lettuce.core.RedisCommandTimeoutException
        || cause instanceof java.util.concurrent.TimeoutException) return "timeout";
    if (cause instanceof Error) return "error";
    return "exception";
  }

  /** Waits for one Redis close attempt only through this operation's deadline. */
  void awaitAsyncClose(CompletableFuture<Void> closeAttempt) {
    retainUntilAsyncClose(closeAttempt);
    try {
      closeAttempt.get(remainingNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      // The permit stays held until the pending close completes; report it like a timeout.
      if (!closeAttempt.isDone()) recordRedisCloseRetained("interrupted");
      throw unavailable();
    } catch (java.util.concurrent.ExecutionException
        | java.util.concurrent.CancellationException failedClose) {
      throw unavailable();
    } catch (java.util.concurrent.TimeoutException | BudgetUnavailable expired) {
      if (!closeAttempt.isDone()) recordRedisCloseRetained("timeout");
      throw unavailable();
    }
  }

  void closeAbandonedRedisConnection(StatefulConnection<?, ?> connection) {
    try {
      awaitAsyncClose(startRedisClose(connection));
    } catch (BudgetUnavailable ignored) {
      // The budget retains disposal custody. Preserve the original failure.
    }
  }

  static CompletableFuture<Void> startRedisClose(StatefulConnection<?, ?> connection) {
    try {
      return Objects.requireNonNull(connection.closeAsync());
    } catch (RuntimeException | Error failure) {
      return CompletableFuture.failedFuture(failure);
    }
  }

  /** Both acquisition and statements run only inside the capped resource worker. */
  DSLContext sql(DSLContext source) {
    check();
    synchronized (contexts) {
      return contexts.computeIfAbsent(source, original -> scopedSql(original, null, null));
    }
  }

  /** Uses the same operation budget for one transaction with an additional commit guard. */
  DSLContext sqlWithCommitGuard(DSLContext source, Runnable beforeCommit) {
    check();
    return scopedSql(source, Objects.requireNonNull(beforeCommit), null);
  }

  /** Reports physical commit acknowledgment before the transaction provider performs cleanup. */
  DSLContext sqlWithCommitAcknowledgement(DSLContext source, Runnable onCommitAcknowledged) {
    check();
    return scopedSql(source, null, Objects.requireNonNull(onCommitAcknowledged));
  }

  private DSLContext scopedSql(
      DSLContext original, Runnable beforeCommit, Runnable onCommitAcknowledged) {
    ConnectionProvider provider = original.configuration().connectionProvider();
    ConnectionProvider scoped =
        new ConnectionProvider() {
          @Override
          public Connection acquire() throws DataAccessException {
            check();
            Connection acquired = provider.acquire();
            if (acquired == null) throw unavailable();
            var owned = new OwnedConnection(provider, acquired, beforeCommit, onCommitAcknowledged);
            try {
              // No query can run on a connection that arrives after cancellation/deadline.
              synchronized (resources) {
                connections.put(owned.proxy, owned);
                outstandingConnections.incrementAndGet();
              }
              check();
              return owned.proxy;
            } catch (RuntimeException expired) {
              // The deadline can expire before the caller starts cancellation.
              owned.retire();
              owned.release();
              throw expired;
            }
          }

          @Override
          public void release(Connection connection) throws DataAccessException {
            OwnedConnection owned;
            synchronized (resources) {
              owned = connections.get(connection);
            }
            if (owned == null) throw unavailable();
            owned.release();
          }
        };
    return DSL.using(
        original.configuration().derive(scoped).derive(new DefaultTransactionProvider(scoped)));
  }

  void cancel() {
    if (!cancelled.compareAndSet(false, true)) return;
    result.completeExceptionally(unavailable());
    synchronized (lifecycle) {
      if (workerDone && outstandingRetainedWork == 0) return;
      cancellationStarted = true;
    }
    // One coordinator retires the loans while at most one statement cancellation runs separately.
    // Both must finish before returning the operation permit.
    Runnable cancellation =
        () -> {
          CompletableFuture<Void> statementCancellation = null;
          try {
            synchronized (resources) {
              if (activeConnection != null) {
                statementCancellation = activeConnection.cancelStatement(active);
              }
              for (OwnedConnection connection : new ArrayList<>(connections.values())) {
                try {
                  connection.retire();
                } catch (RuntimeException ignored) {
                  // Unproved retirement leaves the connection owned and this operation admitted.
                }
              }
            }
          } finally {
            if (statementCancellation != null) statementCancellation.join();
            synchronized (lifecycle) {
              cancellationDone = true;
              releaseIfFinished();
            }
          }
        };
    try {
      Thread thread = Objects.requireNonNull(cancellationThreads.newThread(cancellation));
      thread.start();
    } catch (RuntimeException | Error startupFailure) {
      // No cancellation worker exists. The resource worker still owns acquisition/query/cleanup;
      // its outstanding resources, rather than a failed-start flag, continue to retain admission.
      synchronized (lifecycle) {
        cancellationDone = true;
        releaseIfFinished();
      }
    }
  }

  private void releaseOutstandingConnections() {
    // The main resource worker and a retained companion each own independent JDBC work. One
    // worker's completion must not return another live worker's connection to the pool.
    Thread connectionOwner = Thread.currentThread();
    ArrayList<OwnedConnection> outstanding;
    synchronized (resources) {
      outstanding =
          connections.values().stream()
              .filter(connection -> connection.connectionOwner == connectionOwner)
              .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }
    Throwable failure = null;
    for (OwnedConnection connection : outstanding) {
      try {
        connection.release();
      } catch (RuntimeException | Error cleanupFailure) {
        if (failure == null) failure = cleanupFailure;
        else if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
      }
    }
    if (failure instanceof Error error) throw error;
    if (failure instanceof RuntimeException runtime) throw runtime;
  }

  /** Releases SQL connections opened by one retained companion operation. */
  void releaseRetainedWorkConnections() {
    releaseOutstandingConnections();
  }

  private void releaseIfFinished() {
    if (!released
        && workerDone
        && outstandingConnections.get() == 0
        && outstandingAsyncCloses == 0
        && outstandingRetainedWork == 0
        && (!cancellationStarted || cancellationDone)) {
      resourcesDrained.complete(null);
      if (releaseDeferred) return;
      released = true;
      if (settleAfterDrain == null) {
        OPERATIONS.release();
      } else {
        startAbandonedSettlement();
      }
      if (background) BACKGROUND_OPERATIONS.release();
      physicallyReleased.complete(null);
      // A notification failure must not keep the worker from publishing its result.
      if (onPhysicalRelease != null) {
        try {
          onPhysicalRelease.run();
        } catch (RuntimeException notificationFailure) {
          LOG.warn(
              "Original NEW physical-release notification failed (category={})",
              notificationFailure.getClass().getSimpleName());
        }
      }
    }
  }

  private void startAbandonedSettlement() {
    // The original worker and cancellation have returned their resources. The new operation
    // takes custody of the still-admitted slot and is responsible for releasing it.
    Runnable settlement = settleAfterDrain;
    settleAfterDrain = null;
    try {
      Thread.ofVirtual()
          .name("original-new-capacity-abandoned-settlement")
          .start(() -> {
            try {
              settlement.run();
            } catch (RuntimeException failure) {
              LOG.warn("Committed Account send permission was abandoned; settlement unconfirmed");
            }
          });
    } catch (RuntimeException | Error startupFailure) {
      OPERATIONS.release();
      LOG.warn("Could not start abandoned Account send settlement");
    }
  }

  private <T> T settleWithInheritedPermit(
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation) {
    return run(
        clock, Long.MAX_VALUE, operation, cancellationThreads, false, null, null, null, null, true);
  }

  private void recordRetirementFailure(Throwable failure) {
    if (retireFailureRecorded.compareAndSet(false, true)) {
      RETIRE_FAILURE_RETAINED_OPERATIONS.incrementAndGet();
      LOG.warn(
          "Original NEW SQL connection retirement is unproved; operation permit retained (category={})",
          sqlRetirementFailureCategory(failure));
    }
  }

  private static String sqlRetirementFailureCategory(Throwable failure) {
    if (failure instanceof SQLException) return "sql-exception";
    if (failure instanceof Error) return "error";
    return "exception";
  }

  /** Package-private test seam; production uses the pinned Spring/Hikari/PostgreSQL chain below. */
  interface ConnectionRetirer {
    void retire(Connection connection) throws SQLException;
  }

  private static ConnectionRetirer captureConnectionRetirer(
      ConnectionProvider provider, Connection raw) {
    if (provider instanceof ConnectionRetirer testRetirer) return testRetirer;
    try {
      return capturePooledConnection(provider, raw);
    } catch (SQLException | RuntimeException | Error unproved) {
      // Preserve acquisition and release semantics for providers without a qualified retirement
      // path. Whenever retirement is required, this connection retains its admission permit.
      return ignored -> {
        throw unproved;
      };
    }
  }

  private static ConnectionRetirer capturePooledConnection(
      ConnectionProvider provider, Connection raw) throws SQLException {
    if (!(provider instanceof DataSourceConnectionProvider dataSourceProvider)) {
      throw new SQLException("Unsupported capacity SQL connection provider");
    }
    HikariDataSource pool = requireHikariDataSource(dataSourceProvider.dataSource());
    Connection pooled =
        raw instanceof ConnectionProxy springProxy ? springProxy.getTargetConnection() : raw;
    if (!(pooled instanceof ProxyConnection)
        || !pooled.getClass().getName().equals("com.zaxxer.hikari.pool.HikariProxyConnection")) {
      throw new SQLException("Unsupported capacity SQL pooled connection");
    }
    PgConnection driver = Objects.requireNonNull(pooled.unwrap(PgConnection.class));
    // Hikari can swap its delegate for a closed sentinel during JDBC work. Capture the actual
    // driver before handing the proxy to the borrower, while both still identify this loan.
    return ignored -> {
      if (!driver.isClosed()) {
        driver.abort(Runnable::run);
        if (!driver.isClosed()) {
          throw new SQLException("PostgreSQL connection remained open after abort");
        }
      }
      pool.evictConnection(pooled);
    };
  }

  static void requireRetireableSql(DSLContext sql) {
    if (!(sql.configuration().connectionProvider()
        instanceof DataSourceConnectionProvider provider)) {
      throw new IllegalArgumentException(
          "region lease SQL requires a retireable Hikari data source");
    }
    try {
      requireHikariDataSource(provider.dataSource());
    } catch (SQLException unsupported) {
      throw new IllegalArgumentException(
          "region lease SQL requires a retireable Hikari data source", unsupported);
    }
  }

  private static HikariDataSource requireHikariDataSource(DataSource source) throws SQLException {
    DataSource current = source;
    while (current instanceof DelegatingDataSource delegating) {
      current = delegating.getTargetDataSource();
      if (current == null) throw new SQLException("Capacity SQL datasource target is unavailable");
    }
    if (!(current instanceof HikariDataSource hikari)) {
      throw new SQLException("Unsupported capacity SQL datasource");
    }
    return hikari;
  }

  private final class OwnedConnection {
    private final ConnectionProvider provider;
    private final Connection raw;
    private final Connection proxy;
    private final ConnectionRetirer retirer;
    private final Runnable beforeCommit;
    private final Thread connectionOwner;
    private boolean returned;
    private boolean releaseAttempted;
    private boolean retired;
    private boolean retirementFailed;
    private boolean rollbackFailed;
    private CompletableFuture<Void> statementCancellation;
    // Until the owner acknowledges a full transaction end, an auto-commit reset can commit work.
    private boolean transactionMayHaveWork = true;

    OwnedConnection(
        ConnectionProvider provider,
        Connection raw,
        Runnable beforeCommit,
        Runnable onCommitAcknowledged) {
      this.provider = provider;
      this.raw = raw;
      this.beforeCommit = beforeCommit;
      connectionOwner = Thread.currentThread();
      retirer = captureConnectionRetirer(provider, raw);
      proxy =
          (Connection)
              Proxy.newProxyInstance(
                  Connection.class.getClassLoader(),
                  new Class<?>[] {Connection.class},
                  (ignored, method, args) -> {
                    if (method.getName().equals("close")) {
                      release();
                      return null;
                    }
                    if (method.getName().equals("unwrap")
                        && ((Class<?>) args[0]).isInstance(OwnedConnection.this.proxy))
                      return OwnedConnection.this.proxy;
                    if (method.getName().equals("rollback")) return rollback(method, args);
                    boolean commit = method.getName().equals("commit");
                    boolean isClosed = method.getName().equals("isClosed");
                    boolean resetAutoCommit =
                        method.getName().equals("setAutoCommit") && Boolean.TRUE.equals(args[0]);
                    if (isClosed || resetAutoCommit) {
                      synchronized (resources) {
                        if (rollbackFailed && resetAutoCommit) {
                          // Enabling auto-commit can commit pending writes on a live connection.
                          // Release must retire this connection instead of resetting it.
                          return null;
                        }
                        // A throwing release may already have transferred ownership.
                        if (releaseAttempted || retired || retirementFailed) {
                          if (isClosed) return true;
                          throw new SQLException("Connection is no longer owned");
                        }
                        // After an acknowledged commit or full rollback, this is just cleanup.
                        if (isClosed
                            || beforeCommit == null
                            || !transactionMayHaveWork
                            || raw.getAutoCommit()) return invoke(raw, method, args);
                      }
                    }
                    requireOwnedCall();
                    if (beforeCommit != null && (commit || resetAutoCommit)) {
                      // A blocking guard must leave cancellation free to retire this loan.
                      beforeCommit.run();
                      requireOwnedCall();
                    }
                    // This qualifies entry only. An admitted COMMIT can still lose its reply.
                    Object value = invoke(raw, method, args);
                    if (commit || resetAutoCommit) transactionMayHaveWork = false;
                    if (commit && onCommitAcknowledged != null) onCommitAcknowledged.run();
                    if (value instanceof Statement statement) {
                      try {
                        check();
                        return statement(statement);
                      } catch (RuntimeException expired) {
                        // Close outside the lock so it cannot hold up connection retirement.
                        statement.close();
                        throw expired;
                      }
                    }
                    return value;
                  });
    }

    private void requireOwnedCall() throws SQLException {
      synchronized (resources) {
        check();
        if (releaseAttempted || retired || retirementFailed) {
          throw new SQLException("Connection is no longer owned");
        }
      }
    }

    private Object rollback(Method method, Object[] args) throws Throwable {
      synchronized (resources) {
        if (releaseAttempted || retired || retirementFailed || rollbackFailed) {
          throw new SQLException("Connection is no longer available for rollback");
        }
      }
      // The resource worker still owns pool return. Cancellation can abort this exact connection
      // while the driver is waiting for rollback to finish.
      try {
        Object result = invoke(raw, method, args);
        if (args == null || args.length == 0) transactionMayHaveWork = false;
        return result;
      } catch (Throwable failure) {
        synchronized (resources) {
          rollbackFailed = true;
        }
        throw failure;
      }
    }

    private Object statement(Statement rawStatement) {
      Class<?> type =
          rawStatement instanceof CallableStatement
              ? CallableStatement.class
              : rawStatement instanceof PreparedStatement
                  ? PreparedStatement.class
                  : Statement.class;
      return Proxy.newProxyInstance(
          type.getClassLoader(),
          new Class<?>[] {type},
          (ignored, method, args) -> {
            String name = method.getName();
            if (name.equals("getConnection")) return proxy;
            if (name.equals("close")) {
              synchronized (resources) {
                if (active == rawStatement) {
                  active = null;
                  activeConnection = null;
                }
              }
              // Close outside the lock so a stalled driver close cannot block retirement.
              return invoke(rawStatement, method, args);
            }
            if (name.startsWith("execute")) {
              synchronized (resources) {
                check();
                if (returned) throw unavailable();
                if (beforeCommit != null) transactionMayHaveWork = true;
                active = rawStatement;
                activeConnection = this;
                rawStatement.setQueryTimeout(
                    (int) Math.max(1, (remainingNanos() + 999_999_999L) / 1_000_000_000L));
              }
              check();
            } else if (!name.equals("isClosed") && !name.equals("cancel")) check();
            return invoke(rawStatement, method, args);
          });
    }

    // Called under resources while this statement and connection still identify the same loan.
    CompletableFuture<Void> cancelStatement(Statement statement) {
      var finished = new CompletableFuture<Void>();
      statementCancellation = finished;
      try {
        Thread.ofVirtual()
            .name("original-new-capacity-statement-cancel")
            .start(() -> {
              try {
                statement.cancel();
              } catch (SQLException | RuntimeException ignored) {
                // Cancellation is best effort. The coordinator still retires the loan.
              } finally {
                finished.complete(null);
              }
            });
      } catch (RuntimeException | Error startupFailure) {
        finished.complete(null);
      }
      return finished;
    }

    void release() {
      CompletableFuture<Void> pendingCancellation;
      synchronized (resources) {
        pendingCancellation = statementCancellation;
        if (pendingCancellation == null || pendingCancellation.isDone()) {
          releaseUnderCustody();
          return;
        }
      }
      // The cancel request can still touch this loan even after physical retirement.
      pendingCancellation.join();
      synchronized (resources) {
        releaseUnderCustody();
      }
    }

    private void releaseUnderCustody() {
      if (returned || releaseAttempted) return;
      if (cancelled.get() || rollbackFailed || retirementFailed) retire();
      releaseAttempted = true;
      if (activeConnection == this) {
        active = null;
        activeConnection = null;
      }
      // A throwing provider release has uncertain ownership. Do not retry it blindly or free
      // the resource permit as though that connection were known to have returned to its pool.
      try {
        provider.release(raw);
      } catch (RuntimeException | Error uncertainReturn) {
        if (releaseFailureRecorded.compareAndSet(false, true)) {
          RELEASE_FAILURE_RETAINED_OPERATIONS.incrementAndGet();
          // The caller may already have timed out; keep a redacted record for the runbook.
          LOG.warn(
              "Original NEW SQL provider release failed; operation permit retained (category={})",
              uncertainReturn.getClass().getSimpleName());
        }
        throw uncertainReturn;
      }
      returned = true;
      if (connections.remove(proxy) != null) outstandingConnections.decrementAndGet();
    }

    /**
     * Must run under resources so cancellation and pool return retain single connection custody.
     */
    void retire() {
      synchronized (resources) {
        if (retired) return;
        if (retirementFailed) throw unavailable();
        if (returned || releaseAttempted) {
          retirementFailed = true;
          recordRetirementFailure(new SQLException("Connection custody already transferred"));
          throw unavailable();
        }
        try {
          retirer.retire(raw);
          retired = true;
        } catch (SQLException | RuntimeException | Error unproved) {
          retirementFailed = true;
          recordRetirementFailure(unproved);
          throw unavailable();
        }
      }
    }
  }

  private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException failure) {
      throw failure.getCause();
    }
  }

  static final class BudgetUnavailable extends IllegalStateException {
    private BudgetUnavailable() {
      super("Original NEW capacity execution budget is unavailable");
    }
  }

  static BudgetUnavailable unavailable() {
    return new BudgetUnavailable();
  }
}
