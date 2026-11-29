package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Context.CancellableContext;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import java.lang.reflect.Constructor;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution;
import org.awaitility.Awaitility;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** Controlled connect behavior only, never source or execution authority. */
class CanonicalGameplayOriginalNewCapacityExecutionConnectionTest {
  @AfterEach
  void awaitConnectorAndBudgetWorkerCleanup() throws InterruptedException {
    Semaphore permits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int maximum = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    assertThat(permits.tryAcquire(maximum, 2, TimeUnit.SECONDS))
        .as("resource and cancellation workers restore all operation permits")
        .isTrue();
    permits.release(maximum);

    ThreadPoolExecutor connectors =
        (ThreadPoolExecutor)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionOwner.class, "CONNECTS"));
    // closeAsync() is observed before the connector task returns. Wait for executor task
    // completion as well, including after failed assertions in either timeout test.
    Awaitility.await()
        .atMost(2, TimeUnit.SECONDS)
        .untilAsserted(() -> {
          assertThat(connectors.getActiveCount()).isZero();
          assertThat(connectors.getCompletedTaskCount()).isEqualTo(connectors.getTaskCount());
        });
  }

  @Test
  void expiredCallDoesNotWaitForConnectionAndDisposesTheLateConnection() throws Exception {
    RedisClient redis = mock();
    DSLContext dsl = mock();
    CanonicalGameplayTenantGameplayTagRepository tags = mock();
    StatefulRedisConnection<byte[], byte[]> late = mock();
    var closeFinished = new CompletableFuture<Void>();
    when(late.closeAsync()).thenReturn(closeFinished);
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    when(redis.connect(ByteArrayCodec.INSTANCE))
        .thenAnswer(invocation -> {
          entered.countDown();
          // The blocking API would exit early on interruption while the underlying connect
          // could still run. It must stay owned until physical completion.
          release.await();
          return late;
        });
    var owner = owner(dsl, redis, tags);
    try (var cancelled = Context.current().withCancellation()) {
      var refusal =
          CompletableFuture.runAsync(() ->
              assertThatThrownBy(() -> cancelled.call(owner::connectForRead))
                  .isInstanceOf(IllegalStateException.class));
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      cancelled.cancel(null);
      refusal.get(2, TimeUnit.SECONDS);
      verifyNoInteractions(late, dsl, tags);
      release.countDown();
      verify(late, timeout(1000)).closeAsync();
      Semaphore operationPermits =
          (Semaphore)
              java.util.Objects.requireNonNull(
                  ReflectionTestUtils.getField(
                      CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
      assertThat(operationPermits.availablePermits())
          .isEqualTo(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS - 1);
      verifyNoInteractions(dsl, tags);
    } finally {
      release.countDown();
      closeFinished.complete(null);
    }
  }

  @Test
  void physicalConnectorWorkersSaturateFourSlotsWithoutQueuingAnotherAttempt() throws Exception {
    int maximum = CanonicalGameplayOriginalNewCapacityExecutionOwner.MAX_IN_FLIGHT_CONNECTS;
    CountDownLatch entered = new CountDownLatch(maximum), release = new CountDownLatch(1);
    ThreadPoolExecutor connectors =
        (ThreadPoolExecutor)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionOwner.class, "CONNECTS"));
    Semaphore permits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int operationMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    long completedBefore = connectors.getCompletedTaskCount();
    RedisClient redis = mock();
    var owner = owner(mock(), redis, mock());
    Runnable holdConnector =
        () -> {
          entered.countDown();
          try {
            release.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        };
    try {
      for (int index = 0; index < maximum; index++) {
        Awaitility.await()
            .atMost(2, TimeUnit.SECONDS)
            .until(() -> {
              try {
                connectors.execute(holdConnector);
                return true;
              } catch (RejectedExecutionException unavailable) {
                // The zero-queue executor may still be crossing into its idle handoff.
                return false;
              }
            });
      }
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(connectors.getActiveCount()).isEqualTo(maximum);
      assertThat(connectors.getQueue()).isEmpty();
      assertThat(connectors.getTaskCount()).isEqualTo(completedBefore + maximum);
      assertThat(permits.availablePermits()).isEqualTo(operationMaximum);
      var refusal =
          CompletableFuture.runAsync(() ->
              assertThatThrownBy(owner::connectForRead).isInstanceOf(IllegalStateException.class));
      refusal.get(2, TimeUnit.SECONDS);
      verifyNoInteractions(redis);
      assertThat(connectors.getActiveCount()).isEqualTo(maximum);
      assertThat(connectors.getQueue()).isEmpty();
      assertThat(connectors.getTaskCount()).isEqualTo(completedBefore + maximum);
    } finally {
      release.countDown();
    }
    Awaitility.await()
        .atMost(2, TimeUnit.SECONDS)
        .untilAsserted(() -> {
          assertThat(connectors.getActiveCount()).isZero();
          assertThat(connectors.getQueue()).isEmpty();
          assertThat(connectors.getCompletedTaskCount()).isEqualTo(completedBefore + maximum);
        });
    assertThat(permits.availablePermits()).isEqualTo(operationMaximum);
  }

  @Test
  void abandonedBackgroundConnectorsLeaveTwoWorkersForForeground() throws Exception {
    RedisClient redis = mock();
    int backgroundMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
    var lateConnections = new java.util.ArrayList<StatefulRedisConnection<byte[], byte[]>>();
    var foregroundConnections = new java.util.ArrayList<StatefulRedisConnection<byte[], byte[]>>();
    for (int index = 0; index < backgroundMaximum; index++) {
      StatefulRedisConnection<byte[], byte[]> late = mock();
      when(late.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
      lateConnections.add(late);
    }
    for (int index = 0; index < 2; index++) {
      StatefulRedisConnection<byte[], byte[]> foreground = mock();
      when(foreground.isOpen()).thenReturn(true);
      when(foreground.getOptions())
          .thenReturn(ClientOptions.builder().autoReconnect(false).build());
      when(foreground.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
      foregroundConnections.add(foreground);
    }

    var nextConnection = new java.util.concurrent.atomic.AtomicInteger();
    CountDownLatch ready = new CountDownLatch(backgroundMaximum), start = new CountDownLatch(1);
    CountDownLatch entered = new CountDownLatch(backgroundMaximum), release = new CountDownLatch(1);
    CountDownLatch foregroundEntered = new CountDownLatch(2);
    CountDownLatch foregroundRelease = new CountDownLatch(1);
    when(redis.connect(ByteArrayCodec.INSTANCE))
        .thenAnswer(invocation -> {
          int index = nextConnection.getAndIncrement();
          if (index < backgroundMaximum) {
            var late = lateConnections.get(index);
            entered.countDown();
            release.await();
            return late;
          }
          foregroundEntered.countDown();
          if (!foregroundRelease.await(2, TimeUnit.SECONDS)) {
            throw new AssertionError("foreground connector was not released");
          }
          return foregroundConnections.get(index - backgroundMaximum);
        });

    ThreadPoolExecutor connectors =
        (ThreadPoolExecutor)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionOwner.class, "CONNECTS"));
    Semaphore operationPermits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    Semaphore backgroundPermits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    int operationMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    long completedBefore = connectors.getCompletedTaskCount();
    var dsl = mock(DSLContext.class);
    var tags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    var scripts =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution()));
    var foregroundOwner = owner(dsl, redis, tags);
    var callerThreads = Executors.newFixedThreadPool(backgroundMaximum);
    var callers = new java.util.ArrayList<java.util.concurrent.Future<Void>>();
    var callerContexts = new java.util.ArrayList<CancellableContext>();
    try {
      for (int index = 0; index < backgroundMaximum; index++) {
        var context = Context.current().withCancellation();
        callerContexts.add(context);
        callers.add(
            callerThreads.submit(() -> {
              ready.countDown();
              start.await();
              assertThatThrownBy(() ->
                      context.call(() ->
                          CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                              Clock.systemUTC(),
                              Long.MAX_VALUE,
                              budget ->
                                  budgetOwner(dsl, redis, scripts, tags, budget).connectForRead())))
                  .isInstanceOf(IllegalStateException.class);
              return null;
            }));
      }
      assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      callerContexts.forEach(context -> context.cancel(null));
      for (var caller : callers) caller.get(3, TimeUnit.SECONDS);
      assertThat(operationPermits.availablePermits())
          .isEqualTo(operationMaximum - backgroundMaximum);
      assertThat(backgroundPermits.availablePermits()).isZero();
      assertThat(connectors.getActiveCount()).isEqualTo(backgroundMaximum);
      assertThat(connectors.getQueue()).isEmpty();

      // Background operation permits remain held by the blocked connectors, leaving two permits
      // for foreground calls that complete while both physical background connects remain active.
      var firstForeground = callerThreads.submit(() -> foregroundOwner.connectForRead());
      var secondForeground = callerThreads.submit(() -> foregroundOwner.connectForRead());
      assertThat(foregroundEntered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(firstForeground.isDone()).isFalse();
      assertThat(secondForeground.isDone()).isFalse();
      assertThat(backgroundPermits.availablePermits()).isZero();
      assertThat(connectors.getActiveCount()).isEqualTo(backgroundMaximum + 2);
      foregroundRelease.countDown();
      var firstResult = firstForeground.get(2, TimeUnit.SECONDS);
      var secondResult = secondForeground.get(2, TimeUnit.SECONDS);
      assertThat(List.of(firstResult, secondResult))
          .containsExactlyInAnyOrderElementsOf(foregroundConnections);
      firstResult.closeAsync();
      secondResult.closeAsync();
      verify(redis, org.mockito.Mockito.times(backgroundMaximum + 2))
          .connect(ByteArrayCodec.INSTANCE);
      Awaitility.await()
          .atMost(2, TimeUnit.SECONDS)
          .untilAsserted(() -> {
            assertThat(connectors.getActiveCount()).isEqualTo(backgroundMaximum);
            assertThat(operationPermits.availablePermits())
                .isEqualTo(operationMaximum - backgroundMaximum);
            assertThat(backgroundPermits.availablePermits()).isZero();
          });
      assertThat(connectors.getQueue()).isEmpty();
      assertThat(connectors.getTaskCount()).isEqualTo(completedBefore + backgroundMaximum + 2);
      lateConnections.forEach(org.mockito.Mockito::verifyNoInteractions);
    } finally {
      start.countDown();
      foregroundRelease.countDown();
      release.countDown();
      callerContexts.forEach(context -> context.cancel(null));
      callerThreads.shutdownNow();
    }

    Awaitility.await()
        .atMost(2, TimeUnit.SECONDS)
        .untilAsserted(() -> {
          assertThat(connectors.getActiveCount()).isZero();
          assertThat(connectors.getQueue()).isEmpty();
          assertThat(connectors.getCompletedTaskCount())
              .isEqualTo(completedBefore + backgroundMaximum + 2);
          assertThat(operationPermits.availablePermits()).isEqualTo(operationMaximum);
          assertThat(backgroundPermits.availablePermits())
              .isEqualTo(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS);
        });
    lateConnections.forEach(late -> verify(late).closeAsync());
    foregroundConnections.forEach(foreground -> verify(foreground).closeAsync());
    assertThat(callerThreads.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void failedLateCloseIsNotRetriedAndRetainsItsPermit() {
    RedisClient redis = mock();
    StatefulRedisConnection<byte[], byte[]> asyncFailure = mock();
    StatefulRedisConnection<byte[], byte[]> syncFailure = mock();
    for (StatefulRedisConnection<byte[], byte[]> connection : List.of(asyncFailure, syncFailure)) {
      when(connection.isOpen()).thenReturn(true);
      when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(true).build());
    }
    when(redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(asyncFailure, syncFailure);
    when(asyncFailure.closeAsync())
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("close failed")));
    when(syncFailure.closeAsync()).thenThrow(new IllegalStateException("close failed"));
    var owner = owner(mock(), redis, mock());
    Semaphore operationPermits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    var retained =
        (java.util.concurrent.atomic.AtomicInteger)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "REDIS_CLOSE_FAILURE_RETAINED_OPERATIONS"));
    int available = operationPermits.availablePermits();
    int before = retained.get();
    try {
      assertThatThrownBy(owner::connectForRead).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(owner::connectForRead).isInstanceOf(IllegalStateException.class);
      verify(asyncFailure).closeAsync();
      verify(syncFailure).closeAsync();
      assertThat(operationPermits.availablePermits()).isEqualTo(available - 2);
      assertThat(retained.get()).isEqualTo(before + 2);
    } finally {
      // No physical sockets exist in this mock fixture.
      operationPermits.release(available - operationPermits.availablePermits());
      retained.set(before);
    }
  }

  @Test
  void standalonePackagePathEntersTheActualBudgetScopeWithoutSqlOrTagAuthority() {
    RedisClient redis = mock();
    DSLContext dsl = mock();
    CanonicalGameplayTenantGameplayTagRepository tags = mock();
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    when(redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(connection);
    when(connection.isOpen()).thenReturn(true);
    when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    when(connection.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    assertThat(owner(dsl, redis, tags).connectForRead()).isSameAs(connection);
    connection.closeAsync();
    verifyNoInteractions(dsl, tags);
  }

  @Test
  void standaloneConnectionIsClosedIfDeadlineExpiresAfterConnectorHandoff() throws Exception {
    RedisClient redis = mock();
    DSLContext dsl = mock();
    CanonicalGameplayTenantGameplayTagRepository tags = mock();
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    Clock clock = mock();
    var handoffWorker = new AtomicReference<Thread>();
    var remainingClockReads = new AtomicInteger();
    when(clock.millis())
        .thenAnswer(invocation ->
            Thread.currentThread() == handoffWorker.get()
                    && remainingClockReads.decrementAndGet() <= 0
                ? 5_000L
                : 0L);
    when(redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(connection);
    when(connection.isOpen()).thenReturn(true);
    when(connection.getOptions())
        .thenAnswer(invocation -> {
          // The connector's last local check passes. The outer worker's next check expires.
          remainingClockReads.set(2);
          handoffWorker.set(Thread.currentThread());
          return ClientOptions.builder().autoReconnect(false).build();
        });
    var pendingClose = new CompletableFuture<Void>();
    when(connection.closeAsync()).thenReturn(pendingClose);
    var owner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            dsl, redis, RedisScriptCatalog.fromContributions(List.of()), clock, tags);
    Semaphore permits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    try {
      assertThatThrownBy(owner::connectForRead).isInstanceOf(IllegalStateException.class);
      verify(connection, timeout(2000)).closeAsync();
      assertThat(permits.availablePermits())
          .isEqualTo(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS - 1);
      verifyNoInteractions(dsl, tags);
    } finally {
      pendingClose.complete(null);
    }
  }

  @Test
  void failedConnectionAttemptDoesNotRetainAConnectorSlot() {
    RedisClient redis = mock();
    int maximum = CanonicalGameplayOriginalNewCapacityExecutionOwner.MAX_IN_FLIGHT_CONNECTS;
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    var failedAttempts = new java.util.concurrent.atomic.AtomicInteger();
    when(redis.connect(ByteArrayCodec.INSTANCE))
        .thenAnswer(invocation -> {
          if (failedAttempts.getAndIncrement() < maximum)
            throw new IllegalStateException("Controlled connect failure");
          return connection;
        });
    when(connection.isOpen()).thenReturn(true);
    when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    when(connection.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    var owner = owner(mock(), redis, mock());
    ThreadPoolExecutor connectors =
        (ThreadPoolExecutor)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionOwner.class, "CONNECTS"));
    long completedBefore = connectors.getCompletedTaskCount();

    for (int attempt = 0; attempt < maximum; attempt++) {
      int priorAttempts = failedAttempts.get();
      // A completed executor task can precede readiness for the next synchronous handoff.
      Awaitility.await()
          .atMost(2, TimeUnit.SECONDS)
          .until(() -> {
            assertThatThrownBy(owner::connectForRead).isInstanceOf(IllegalStateException.class);
            int observedAttempts = failedAttempts.get();
            if (observedAttempts == priorAttempts) return false;
            assertThat(observedAttempts).isEqualTo(priorAttempts + 1);
            return true;
          });
    }
    Awaitility.await()
        .atMost(2, TimeUnit.SECONDS)
        .until(() -> {
          try {
            assertThat(owner.connectForRead()).isSameAs(connection);
            return true;
          } catch (IllegalStateException refused) {
            if (failedAttempts.get() != maximum) throw refused;
            return false;
          }
        });
    Awaitility.await()
        .atMost(2, TimeUnit.SECONDS)
        .untilAsserted(() -> {
          assertThat(connectors.getActiveCount()).isZero();
          assertThat(connectors.getCompletedTaskCount()).isEqualTo(completedBefore + maximum + 1);
        });
    connection.closeAsync();
    verify(redis, org.mockito.Mockito.times(maximum + 1)).connect(ByteArrayCodec.INSTANCE);
  }

  private static CanonicalGameplayOriginalNewCapacityExecutionOwner owner(
      DSLContext dsl, RedisClient redis, CanonicalGameplayTenantGameplayTagRepository tags) {
    return new CanonicalGameplayOriginalNewCapacityExecutionOwner(
        dsl,
        redis,
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution())),
        Clock.systemUTC(),
        tags);
  }

  private static CanonicalGameplayOriginalNewCapacityExecutionOwner budgetOwner(
      DSLContext dsl,
      RedisClient redis,
      RedisScriptCatalog scripts,
      CanonicalGameplayTenantGameplayTagRepository tags,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    try {
      Constructor<CanonicalGameplayOriginalNewCapacityExecutionOwner> constructor =
          CanonicalGameplayOriginalNewCapacityExecutionOwner.class.getDeclaredConstructor(
              DSLContext.class,
              RedisClient.class,
              RedisScriptCatalog.class,
              Clock.class,
              CanonicalGameplayTenantGameplayTagRepository.class,
              CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
              StatefulRedisConnection.class);
      constructor.setAccessible(true);
      return constructor.newInstance(dsl, redis, scripts, Clock.systemUTC(), tags, budget, null);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("Unable to create scoped owner for connector proof", failure);
    }
  }
}
