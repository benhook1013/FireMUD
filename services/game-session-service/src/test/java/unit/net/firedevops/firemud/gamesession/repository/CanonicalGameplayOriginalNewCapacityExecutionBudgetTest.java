package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariProxyConnection;
import io.grpc.Context;
import io.grpc.Deadline;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.ConnectionFuture;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import org.awaitility.Awaitility;
import org.jooq.ConnectionProvider;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.jooq.impl.DefaultConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.postgresql.jdbc.PgConnection;
import org.springframework.test.util.ReflectionTestUtils;

/** Controlled acquisition/driver behavior, not database or owner-evidence qualification. */
class CanonicalGameplayOriginalNewCapacityExecutionBudgetTest {
  private static final Clock CLOCK = Clock.systemUTC();
  private static final long REDIS_TIME_MILLIS = 1_700_000_000_123L;

  @AfterEach
  void awaitResourceAndCancellationWorkerCleanup() throws InterruptedException {
    Semaphore permits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int maximum = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    // A mocked provider release is observed before its caller drains connection custody and
    // restores admission. Wait for the real worker/cancellation lifecycle, including on failure.
    assertThat(permits.tryAcquire(maximum, 2, TimeUnit.SECONDS))
        .as("resource and cancellation workers restore all operation permits")
        .isTrue();
    try {
      assertThat(permits.availablePermits())
          .as("operation teardown has exactly the configured permits")
          .isZero();
    } finally {
      permits.release(maximum);
    }
    Semaphore background =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    int maximumBackground =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
    assertThat(background.tryAcquire(maximumBackground, 2, TimeUnit.SECONDS))
        .as("background admission follows the same cleanup lifecycle")
        .isTrue();
    try {
      assertThat(background.availablePermits())
          .as("background teardown has exactly the configured permits")
          .isZero();
    } finally {
      background.release(maximumBackground);
    }
  }

  @Test
  void rollbackRetiresCapturedDriverWhenThePoolProxyLosesItsDelegate() throws SQLException {
    var dataSource = mock(HikariDataSource.class);
    var pooled = mock(HikariProxyConnection.class);
    var driver = mock(PgConnection.class);
    var delegateAvailable = new AtomicBoolean(true);
    when(dataSource.getConnection()).thenReturn(pooled);
    when(pooled.unwrap(PgConnection.class))
        .thenAnswer(invocation -> {
          if (!delegateAvailable.get()) throw new SQLException("delegate no longer available");
          return driver;
        });
    doAnswer(
            invocation -> {
              delegateAvailable.set(false);
              throw new SQLException("controlled rollback failure");
            })
        .when(pooled)
        .rollback();
    when(driver.isClosed()).thenReturn(false, true);
    when(pooled.isClosed()).thenReturn(false, true);
    when(pooled.getTypeMap()).thenThrow(new SQLException("closed PostgreSQL loan", "08003"));
    DSLContext source =
        DSL.using(new DataSourceConnectionProvider(dataSource), SQLDialect.POSTGRES);

    CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
        CLOCK,
        Long.MAX_VALUE,
        budget -> {
          var provider = budget.sql(source).configuration().connectionProvider();
          Connection borrowed = java.util.Objects.requireNonNull(provider.acquire());
          try {
            assertThatThrownBy(borrowed::rollback)
                .isInstanceOf(SQLException.class)
                .hasMessage("controlled rollback failure");
          } finally {
            provider.release(borrowed);
          }
          return null;
        });

    var retirement = inOrder(pooled, driver, dataSource);
    retirement.verify(pooled).unwrap(PgConnection.class);
    retirement.verify(pooled).rollback();
    retirement.verify(driver).abort(any());
    retirement.verify(driver).isClosed();
    retirement.verify(pooled).getTypeMap();
    retirement.verify(pooled).isClosed();
    retirement.verify(pooled).close();
  }

  @Test
  void scopedCommitGuardRefusalStillAllowsRollbackAndPoolRelease() throws SQLException {
    ConnectionProvider provider = mock();
    Connection refusedRaw = mock();
    PreparedStatement freshStatement = mock();
    Connection freshRaw =
        mock(
            Connection.class,
            invocation ->
                invocation.getMethod().getName().equals("prepareStatement")
                        && invocation.getArguments().length == 1
                        && "SELECT 1".equals(invocation.getArgument(0))
                    ? freshStatement
                    : org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation));
    when(provider.acquire()).thenReturn(refusedRaw, freshRaw);
    when(refusedRaw.getAutoCommit()).thenReturn(false);
    when(freshRaw.getAutoCommit()).thenReturn(false);
    var guardCalls = new AtomicInteger();
    Runnable commitGuard =
        () -> {
          if (guardCalls.incrementAndGet() == 1) {
            throw new IllegalStateException("controlled commit guard refusal");
          }
        };
    DSLContext source = source(provider);

    CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
        CLOCK,
        Long.MAX_VALUE,
        budget -> {
          ConnectionProvider scoped =
              budget.sqlWithCommitGuard(source, commitGuard).configuration().connectionProvider();
          Connection refused = java.util.Objects.requireNonNull(scoped.acquire());
          assertThatThrownBy(refused::commit)
              .isInstanceOf(IllegalStateException.class)
              .hasMessage("controlled commit guard refusal");
          org.assertj.core.api.Assertions.assertThatCode(refused::rollback)
              .doesNotThrowAnyException();
          scoped.release(refused);

          Connection fresh = java.util.Objects.requireNonNull(scoped.acquire());
          org.assertj.core.api.Assertions.assertThatCode(
                  () -> {
                    try (var statement = fresh.prepareStatement("SELECT 1")) {
                      statement.execute();
                    }
                    fresh.commit();
                  })
              .doesNotThrowAnyException();
          // jOOQ's pool cleanup reset follows the successful commit without rechecking the guard.
          org.assertj.core.api.Assertions.assertThatCode(() -> fresh.setAutoCommit(true))
              .doesNotThrowAnyException();
          scoped.release(fresh);
          return null;
        });

    assertThat(guardCalls).hasValue(2);
    verify(refusedRaw, never()).commit();
    verify(refusedRaw).rollback();
    var freshCommit = inOrder(freshStatement, freshRaw);
    freshCommit.verify(freshStatement).execute();
    freshCommit.verify(freshRaw).commit();
    freshCommit.verify(freshRaw).setAutoCommit(true);
    verify(provider).release(refusedRaw);
    verify(provider).release(freshRaw);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlyPhysicallyAcknowledgedClaimSurvivesTransactionCleanupFailure(boolean committed)
      throws Exception {
    ConnectionProvider provider = mock();
    Connection raw = mock();
    when(provider.acquire()).thenReturn(raw);
    if (committed) {
      doThrow(new SQLException("Controlled return-to-auto-commit failure"))
          .when(raw)
          .setAutoCommit(true);
    } else {
      doThrow(new SQLException("Controlled commit acknowledgment loss")).when(raw).commit();
    }
    DSLContext source = source(provider);
    var acknowledged = new AtomicReference<Boolean>();
    var settlementCount = new AtomicInteger();

    assertThatThrownBy(() ->
            CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithAbandonedSettlement(
                CLOCK,
                OperationDeadline.start(CLOCK, Long.MAX_VALUE),
                budget -> {
                  var sql =
                      budget.sqlWithCommitAcknowledgement(
                          source, () -> acknowledged.set(Boolean.TRUE));
                  var scoped = sql.configuration().connectionProvider();
                  Connection borrowed = java.util.Objects.requireNonNull(scoped.acquire());
                  try {
                    borrowed.commit();
                    borrowed.setAutoCommit(true);
                    return Boolean.TRUE;
                  } catch (SQLException failure) {
                    throw new org.jooq.exception.DataAccessException(
                        "Controlled SQL failure", failure);
                  } finally {
                    scoped.release(borrowed);
                  }
                },
                Boolean.TRUE::equals,
                acknowledged::get,
                (settlement, exactClaim) -> {
                  assertThat(exactClaim).isTrue();
                  settlementCount.incrementAndGet();
                },
                ignored -> {
                  throw new AssertionError("An unsuccessful transaction result cannot be exposed");
                }))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .hasMessage("Controlled SQL failure");

    awaitResourceAndCancellationWorkerCleanup();
    verify(raw).commit();
    verify(provider).release(raw);
    assertThat(settlementCount).hasValue(committed ? 1 : 0);
  }

  @Test
  void scopedCommitGuardRechecksDeadlineAfterCallback() throws Exception {
    ConnectionProvider provider = mock();
    Connection raw = mock();
    when(provider.acquire()).thenReturn(raw);
    var expiredWorker = new AtomicReference<Thread>();
    // Expire at the guard's return on the resource worker while the caller awaits its refusal.
    var deadline =
        testDeadline(() ->
            Thread.currentThread() == expiredWorker.get() ? OperationDeadline.MAX_MILLIS : 0L);
    DSLContext source = source(provider);
    var guardEntered = new CompletableFuture<Thread>();
    var expireGuard = new CountDownLatch(1);
    var commitFailure = new CompletableFuture<Throwable>();
    var rollbackFailure = new CompletableFuture<Throwable>();
    var callerFailure = new CompletableFuture<Throwable>();

    var caller =
        Thread.ofVirtual()
            .start(() ->
                callerFailure.complete(
                    catchThrowable(() ->
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                            CLOCK,
                            deadline,
                            budget -> {
                              ConnectionProvider scoped =
                                  budget
                                      .sqlWithCommitGuard(
                                          source,
                                          () -> {
                                            guardEntered.complete(Thread.currentThread());
                                            awaitUninterruptibly(expireGuard);
                                            expiredWorker.set(Thread.currentThread());
                                          })
                                      .configuration()
                                      .connectionProvider();
                              Connection connection =
                                  java.util.Objects.requireNonNull(scoped.acquire());
                              try {
                                commitFailure.complete(catchThrowable(connection::commit));
                                rollbackFailure.complete(catchThrowable(connection::rollback));
                              } finally {
                                scoped.release(connection);
                              }
                              return null;
                            }))));
    Thread worker;
    try {
      worker = guardEntered.get(2, TimeUnit.SECONDS);
    } finally {
      expireGuard.countDown();
    }
    assertThat(callerFailure.get(2, TimeUnit.SECONDS))
        .isInstanceOf(CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
    assertThat(caller.join(Duration.ofSeconds(2))).isTrue();
    assertThat(worker.join(Duration.ofSeconds(2))).as("physical SQL cleanup finished").isTrue();
    assertThat(commitFailure.get(2, TimeUnit.SECONDS))
        .isInstanceOf(CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
    assertThat(rollbackFailure.get(2, TimeUnit.SECONDS)).isNull();

    verify(raw, never()).commit();
    verify(raw).rollback();
    verify(provider).release(raw);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void retainedCompanionCleanupReleasesOnlyItsOwnConnections(boolean companionFinishesFirst)
      throws Exception {
    ConnectionProvider provider = mock();
    Connection ownerRaw = mock();
    Connection companionRaw = mock();
    when(provider.acquire()).thenReturn(ownerRaw, companionRaw);
    var companionAcquired = new CountDownLatch(1);
    var finishCompanion = new CountDownLatch(1);
    var companionExited = new CompletableFuture<Void>();
    var companionFailure = new AtomicReference<Throwable>();
    var companionThread = new AtomicReference<Thread>();
    DSLContext source = source(provider);

    try {
      CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
          CLOCK,
          Long.MAX_VALUE,
          budget -> {
            var scoped = budget.sql(source).configuration().connectionProvider();
            scoped.acquire();
            var companionLifetime = new CompletableFuture<Void>();
            budget.retainUntilCompletion(companionLifetime);
            Thread worker =
                Thread.ofVirtual()
                    .start(() -> {
                      try {
                        scoped.acquire();
                        companionAcquired.countDown();
                        awaitUninterruptibly(finishCompanion);
                        budget.releaseRetainedWorkConnections();
                      } catch (RuntimeException | Error failure) {
                        companionFailure.set(failure);
                      } finally {
                        companionLifetime.complete(null);
                        companionExited.complete(null);
                      }
                    });
            companionThread.set(worker);
            try {
              assertThat(companionAcquired.await(2, TimeUnit.SECONDS)).isTrue();
              if (companionFinishesFirst) {
                finishCompanion.countDown();
                assertThat(companionExited.get(2, TimeUnit.SECONDS)).isNull();
                verify(provider).release(companionRaw);
                verify(provider, never()).release(ownerRaw);
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new AssertionError("Companion acquisition was interrupted", interrupted);
            } catch (java.util.concurrent.TimeoutException
                | java.util.concurrent.ExecutionException failure) {
              throw new AssertionError("Companion cleanup did not finish", failure);
            }
            return null;
          });
      verify(provider).release(ownerRaw);
      if (!companionFinishesFirst) verify(provider, never()).release(companionRaw);
    } finally {
      finishCompanion.countDown();
      Thread worker = companionThread.get();
      if (worker != null) worker.join(2000);
    }
    assertThat(companionExited.get(2, TimeUnit.SECONDS)).isNull();
    assertThat(companionFailure.get()).isNull();
    verify(provider).release(companionRaw);
  }

  @Test
  void ownedResultDisposesExactlyOnceAfterCallerCancellation() throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var disposed = new CountDownLatch(1);
    var value = new Object();
    var disposalCount = new AtomicInteger();
    var operations =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int priorOperations = operations.availablePermits();
    try (var caller = Context.current().withCancellation();
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var result =
          CompletableFuture.supplyAsync(
              () -> {
                var previous = caller.attach();
                try {
                  return CanonicalGameplayOriginalNewCapacityExecutionBudget.runOwned(
                      CLOCK,
                      Long.MAX_VALUE,
                      budget -> {
                        started.countDown();
                        awaitUninterruptibly(release);
                        return value;
                      },
                      abandoned -> {
                        if (abandoned == value) disposalCount.incrementAndGet();
                        disposed.countDown();
                      });
                } finally {
                  caller.detach(previous);
                }
              },
              executor);
      try {
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        caller.cancel(new IllegalStateException("controlled caller cancellation"));
        assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
            .hasCauseInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
        assertThat(disposalCount.get()).isZero();
      } finally {
        release.countDown();
      }
      assertThat(disposed.await(2, TimeUnit.SECONDS)).isTrue();
      // The cancelled worker returns its permit only after disposal has finished.
      org.awaitility.Awaitility.await()
          .atMost(2, TimeUnit.SECONDS)
          .until(() -> operations.availablePermits() == priorOperations);
      assertThat(disposalCount.get()).isEqualTo(1);
    }
    Object returned =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.runOwned(
            CLOCK, Long.MAX_VALUE, budget -> value, ignored -> disposalCount.incrementAndGet());
    assertThat(returned).isSameAs(value);
    assertThat(disposalCount.get()).isEqualTo(1);
  }

  @Test
  void backgroundPhysicalCompletionIncludesDelayedProviderReturn() throws Exception {
    ConnectionProvider provider = mock();
    Connection connection = mock();
    when(provider.acquire()).thenReturn(connection);
    var releaseEntered = new CountDownLatch(1);
    var providerMayReturn = new CountDownLatch(1);
    var physicallyReleased = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              releaseEntered.countDown();
              awaitUninterruptibly(providerMayReturn);
              return null;
            })
        .when(provider)
        .release(connection);
    var dsl = DSL.using(new DefaultConfiguration().set(provider).set(SQLDialect.POSTGRES));
    try (var caller = Context.current().withCancellation();
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var outcome =
          CompletableFuture.supplyAsync(
              () -> {
                var previous = caller.attach();
                try {
                  return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                      CLOCK,
                      Long.MAX_VALUE,
                      budget -> {
                        var scoped = budget.sql(dsl);
                        var scopedProvider = scoped.configuration().connectionProvider();
                        var acquired = scopedProvider.acquire();
                        scopedProvider.release(acquired);
                        return true;
                      },
                      physicallyReleased::countDown);
                } finally {
                  caller.detach(previous);
                }
              },
              executor);
      try {
        assertThat(releaseEntered.await(2, TimeUnit.SECONDS)).isTrue();
        caller.cancel(new IllegalStateException("controlled caller cancellation"));
        assertThatThrownBy(() -> outcome.get(2, TimeUnit.SECONDS))
            .hasCauseInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
        assertThat(physicallyReleased.getCount()).isEqualTo(1);
      } finally {
        providerMayReturn.countDown();
        assertThat(physicallyReleased.await(2, TimeUnit.SECONDS)).isTrue();
      }
      verify(provider).release(connection);
    }
  }

  @Test
  void retainedInitialGrantOnlyReadsSameLiveTokenAndRejectsReplacement() throws Exception {
    RedisClient client = mock(RedisClient.class);
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    RedisAsyncCommands<byte[], byte[]> commands = mock();
    RedisFuture<String> principal = mock();
    RedisFuture<byte[]> tokenRead = mock();
    RedisFuture<Long> ttlRead = mock();
    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    when(source.tenantId()).thenReturn(UUID.randomUUID());
    when(source.gameInstanceId()).thenReturn(UUID.randomUUID());
    when(source.regionId()).thenReturn(UUID.randomUUID());
    var preparation =
        mock(CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation.class);
    when(preparation.source()).thenReturn(source);
    when(preparation.regionEpoch()).thenReturn(1L);
    var status =
        mock(net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus.class);
    String token = UUID.randomUUID().toString();
    String correlation =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    when(preparation.leaseTokenCorrelation()).thenReturn(correlation);
    when(status.leaseTokenCorrelation()).thenReturn(correlation);
    when(status.regionEpoch()).thenReturn(1L);
    when(status.ownerService()).thenReturn("game-session-service");
    when(status.ownerInstanceId()).thenReturn("same-instance");
    var identity =
        new RuntimeIdentity(
            "game-session-service",
            "same-instance",
            "localhost",
            CLOCK.instant(),
            "test",
            "test",
            "test");
    var owner = new CanonicalGameplayRegionLeaseRedisOwner(client, mock(RedisScriptCatalog.class));
    when(client.connect(ByteArrayCodec.INSTANCE)).thenReturn(connection);
    when(connection.async()).thenReturn(commands);
    when(commands.aclWhoami()).thenReturn(principal);
    when(principal.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn("gamesession_coord_app");
    when(commands.get(any(byte[].class))).thenReturn(tokenRead);
    when(tokenRead.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
        .thenAnswer(ignored -> token.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    when(commands.pttl(any(byte[].class))).thenReturn(ttlRead);
    when(ttlRead.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(1000L);
    assertThat(
            owner
                .readRetainedInitialGrant(preparation, status, identity)
                .orElseThrow()
                .tokenCorrelation())
        .isEqualTo(correlation);
    when(ttlRead.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(-2L);
    assertThat(owner.readRetainedInitialGrant(preparation, status, identity)).isEmpty();
    when(ttlRead.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(1000L);
    when(tokenRead.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
        .thenAnswer(ignored ->
            UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    assertThatThrownBy(() -> owner.readRetainedInitialGrant(preparation, status, identity))
        .isInstanceOf(IllegalStateException.class);
    when(status.ownerInstanceId()).thenReturn("replacement-instance");
    assertThatThrownBy(() -> owner.readRetainedInitialGrant(preparation, status, identity))
        .isInstanceOf(IllegalStateException.class);
    verify(commands, org.mockito.Mockito.times(3)).aclWhoami();
    byte[] expectedLeaseKey =
        CanonicalGameplayRegionRedisKeys.lease(
                source.tenantId(), source.gameInstanceId(), source.regionId())
            .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    verify(commands, org.mockito.Mockito.times(3))
        .get(org.mockito.AdditionalMatchers.aryEq(expectedLeaseKey));
    verify(commands, org.mockito.Mockito.times(3))
        .pttl(org.mockito.AdditionalMatchers.aryEq(expectedLeaseKey));
    org.mockito.Mockito.verifyNoMoreInteractions(commands);
  }

  @Test
  void manualFactoryEnablesPerInstallationDeadline() {
    RedisClient client = mock();
    when(client.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    var owner = composeManualLeaseOwner(client, Duration.ofSeconds(30));
    assertThat(ReflectionTestUtils.getField(owner, "deadlineBoundInstallation")).isEqualTo(true);
  }

  @Test
  void manualFactoryRejectsReconnectEnabledCoordinationClient() {
    RedisClient client = mock();
    when(client.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(true).build());
    assertThatThrownBy(() -> composeManualLeaseOwner(client, Duration.ofSeconds(30)))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("coordinationRedis requires autoReconnect=false");
  }

  @Test
  void manualFactoryRequiresLeaseToCoverTheInstallationWindow() {
    RedisClient client = mock();
    when(client.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    var installationWindow =
        Duration.ofMillis(CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_OPERATION_MILLIS);
    assertThatThrownBy(() -> composeManualLeaseOwner(client, installationWindow))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("leaseTtl must exceed the bounded installation window");
  }

  @Test
  void manualFactoryRefusesSqlConnectionsThatCannotBeRetired() {
    RedisClient client = mock();
    when(client.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    var unsupported =
        DSL.using(
            new org.springframework.jdbc.datasource.DriverManagerDataSource(), SQLDialect.POSTGRES);
    assertThatThrownBy(() -> composeManualLeaseOwner(client, Duration.ofSeconds(30), unsupported))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("region lease SQL requires a retireable Hikari data source");
  }

  private static CanonicalGameplayRegionLeaseOwner composeManualLeaseOwner(
      RedisClient client, Duration leaseTtl) {
    return composeManualLeaseOwner(
        client,
        leaseTtl,
        DSL.using(mock(com.zaxxer.hikari.HikariDataSource.class), SQLDialect.POSTGRES));
  }

  private static CanonicalGameplayRegionLeaseOwner composeManualLeaseOwner(
      RedisClient client, Duration leaseTtl, DSLContext dsl) {
    return CanonicalGameplayRegionLeaseOwnerFactory.compose(
        dsl,
        client,
        RedisURI.create("redis://localhost:6379"),
        mock(RedisScriptCatalog.class),
        mock(CanonicalGameplayRegionIncarnationSource.class),
        mock(
            net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver
                .class),
        mock(RuntimeIdentity.class),
        leaseTtl,
        CLOCK);
  }

  @Test
  void installationFreezesDeadlineAndNeverExtendsExistingBudget() {
    Clock frozenClock = Clock.fixed(CLOCK.instant(), java.time.ZoneOffset.UTC);
    RedisClient client = mock(RedisClient.class);
    var owner =
        new CanonicalGameplayRegionLeaseRedisOwner(
            client, RedisURI.create("redis://localhost:6379"), mock(RedisScriptCatalog.class));
    var bounded = owner.forInstallation(frozenClock);
    var installationDeadline =
        (OperationDeadline) ReflectionTestUtils.getField(bounded, "handoffDeadline");
    assertThat(installationDeadline).isNotNull();
    assertThat(installationDeadline.toEpochCutoff(frozenClock))
        .isBetween(frozenClock.millis() + 1L, frozenClock.millis() + 5000L);
    var originalHandoffDeadline =
        OperationDeadline.start(frozenClock, frozenClock.millis() + 4000L);
    var shorter = owner.forHandoffDeadline(frozenClock, originalHandoffDeadline);
    shorter = shorter.forInstallation(frozenClock);
    var shorterDeadline =
        (OperationDeadline) ReflectionTestUtils.getField(shorter, "handoffDeadline");
    assertThat(shorterDeadline).isNotNull();
    assertThat(originalHandoffDeadline.toGrpcDeadline().isBefore(shorterDeadline.toGrpcDeadline()))
        .isFalse();
    assertThat(shorterDeadline.toEpochCutoff(frozenClock))
        .isBetween(frozenClock.millis() + 1L, frozenClock.millis() + 4000L);
    try (var context = Context.current().withCancellation()) {
      context.cancel(new IllegalStateException("cancelled before installation"));
      context.run(() ->
          assertThatThrownBy(() -> assertThat(owner.forInstallation(frozenClock)).isNotNull())
              .isInstanceOf(IllegalStateException.class));
    }
    verifyNoInteractions(client);
  }

  @Test
  void timedOutHandoffRedisConnectRetainsAdmissionThroughLateClose() throws Exception {
    RedisClient redis = mock();
    RedisURI uri = RedisURI.create("redis://localhost:6379");
    var owner =
        new CanonicalGameplayRegionLeaseRedisOwner(
            redis, uri, RedisScriptCatalog.fromContributions(List.of()));
    // Signals when the timed-out worker registers its late-cleanup handler on the handshake.
    CountDownLatch lateCleanupEntered = new CountDownLatch(1);
    CompletableFuture<StatefulRedisConnection<byte[], byte[]>> handshake =
        new CompletableFuture<>() {
          @Override
          public CompletableFuture<StatefulRedisConnection<byte[], byte[]>> whenComplete(
              java.util.function.BiConsumer<
                      ? super StatefulRedisConnection<byte[], byte[]>, ? super Throwable>
                  fn) {
            lateCleanupEntered.countDown();
            return super.whenComplete(fn);
          }
        };
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    CompletableFuture<Void> close = new CompletableFuture<>();
    CountDownLatch connected = new CountDownLatch(1);
    when(redis.connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class)))
        .thenAnswer(invocation -> {
          connected.countDown();
          return ConnectionFuture.from(new InetSocketAddress("localhost", 6379), handshake);
        });
    when(connection.closeAsync()).thenReturn(close);
    Semaphore permits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    int maximum = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;

    var wallClock = Clock.fixed(CLOCK.instant(), java.time.ZoneOffset.UTC);
    var earliestAdmittedCutoffNanos = new AtomicLong();
    var latestAdmittedCutoffNanos = new AtomicLong();
    var callerReturned = new AtomicLong();
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      // Leave the resource worker ample time to reach the blocked connect before the deadline.
      var caller =
          executor.submit(() -> {
            assertThatThrownBy(() ->
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                        wallClock,
                        wallClock.millis() + 2_000,
                        budget -> {
                          long sampledBeforeNanos = System.nanoTime();
                          long remainingNanos =
                              budget.operationDeadline().timeRemaining(TimeUnit.NANOSECONDS);
                          long sampledAfterNanos = System.nanoTime();
                          earliestAdmittedCutoffNanos.set(sampledBeforeNanos + remainingNanos);
                          latestAdmittedCutoffNanos.set(sampledAfterNanos + remainingNanos);
                          return ReflectionTestUtils.invokeMethod(owner, "openConnection", budget);
                        }))
                .isInstanceOf(IllegalStateException.class);
            callerReturned.set(System.nanoTime());
          });
      try {
        assertThat(connected.await(4, TimeUnit.SECONDS)).isTrue();
        caller.get(4, TimeUnit.SECONDS);
        // Bracket the clock read so a pause between samples cannot bias either bound.
        // The handshake waits in whole milliseconds; retain truncation and scheduler slack.
        assertThat(callerReturned.get())
            .isGreaterThanOrEqualTo(
                earliestAdmittedCutoffNanos.get() - TimeUnit.MILLISECONDS.toNanos(1))
            .isLessThanOrEqualTo(
                latestAdmittedCutoffNanos.get() + TimeUnit.MILLISECONDS.toNanos(1_100));
        assertThat(handshake.isDone()).isFalse();
        assertPermitRemainsHeld(permits, maximum);
        assertThat(lateCleanupEntered.await(2, TimeUnit.SECONDS)).isTrue();

        handshake.complete(connection);
        verify(connection, timeout(1000)).closeAsync();
        assertPermitRemainsHeld(permits, maximum);
      } finally {
        handshake.completeExceptionally(new IllegalStateException("test cleanup"));
        close.complete(null);
      }
      assertThat(permits.tryAcquire(maximum, 2, TimeUnit.SECONDS)).isTrue();
      permits.release(maximum);
      // Checked after disposal and permit return, covering the late connection's whole lifetime.
      verify(connection, never()).async();
    }
  }

  @Test
  void refusedHeldDnsExecutorReturnsOnlyProvenUnstartedSlot() throws Exception {
    var resolverSlots =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(HandoffRedisDialer.class, "DNS_SLOTS"));
    var channelSlots =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(HandoffRedisDialer.class, "REDIS_CHANNEL_SLOTS"));
    int resolverMaximum = resolverSlots.availablePermits();
    int channelMaximum = channelSlots.availablePermits();
    var queued = new java.util.concurrent.atomic.AtomicReference<Runnable>();
    var entered = new java.util.concurrent.atomic.AtomicInteger();
    var dialer =
        new HandoffRedisDialer(
            io.lettuce.core.ClientOptions.builder().autoReconnect(false).build(),
            task -> {
              queued.set(task);
              throw new java.util.concurrent.RejectedExecutionException(
                  "fixture admission refusal");
            },
            name -> {
              entered.incrementAndGet();
              return CompletableFuture.failedFuture(new IllegalStateException("not expected"));
            });
    try {
      var uri = RedisURI.create("rediss://coordination.fixture.test:6379");
      assertThatThrownBy(() -> dialer.prepare(uri, io.grpc.Deadline.after(1, TimeUnit.SECONDS)))
          .isInstanceOf(IllegalStateException.class)
          .hasCauseInstanceOf(java.util.concurrent.ExecutionException.class);
      assertThat(resolverSlots.availablePermits()).isEqualTo(resolverMaximum);
      queued.get().run();
      assertThat(entered).hasValue(0);
      assertThat(resolverSlots.availablePermits()).isEqualTo(resolverMaximum);
      assertThat(channelSlots.availablePermits()).isEqualTo(channelMaximum);
    } finally {
      dialer.shutdown().get(3, TimeUnit.SECONDS);
    }
  }

  @Test
  void timedOutHeldDnsRetainsOnlyResolverSlotsUntilTerminal() throws Exception {
    var entered = new CountDownLatch(2);
    var original = new CompletableFuture<java.net.InetAddress>();
    var resolverSlots =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(HandoffRedisDialer.class, "DNS_SLOTS"));
    var channelSlots =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(HandoffRedisDialer.class, "REDIS_CHANNEL_SLOTS"));
    int resolverMaximum = resolverSlots.availablePermits();
    int channelMaximum = channelSlots.availablePermits();
    var originalCalls = new java.util.concurrent.atomic.AtomicInteger();
    var dialer =
        new HandoffRedisDialer(
            io.lettuce.core.ClientOptions.builder().autoReconnect(false).build(),
            ignored -> {
              originalCalls.incrementAndGet();
              entered.countDown();
              return original;
            });
    var uri = RedisURI.create("rediss://coordination.fixture.test:6379");
    try (AutoCloseable stopDialer = () -> dialer.shutdown().get(3, TimeUnit.SECONDS);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        AutoCloseable releaseResolution =
            () -> original.completeExceptionally(new IllegalStateException("fixture shutdown"))) {
      var refusal =
          (java.util.concurrent.Callable<Throwable>)
              () -> {
                try {
                  dialer.prepare(uri, io.grpc.Deadline.after(400, TimeUnit.MILLISECONDS));
                  return null;
                } catch (IllegalStateException timeout) {
                  return timeout;
                }
              };
      var first = executor.submit(refusal);
      var second = executor.submit(refusal);
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(first.get(2, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
      assertThat(second.get(2, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
      assertThat(original.isCancelled()).isFalse();
      assertThat(resolverSlots.availablePermits()).isEqualTo(resolverMaximum - 2);
      assertThat(channelSlots.availablePermits()).isEqualTo(channelMaximum);
      assertThat(refusal.call()).isInstanceOf(IllegalStateException.class);
      assertThat(originalCalls).hasValue(2);
      original.completeExceptionally(new IllegalStateException("fixture terminal"));
      assertThat(resolverSlots.availablePermits()).isEqualTo(resolverMaximum);
      assertThat(channelSlots.availablePermits()).isEqualTo(channelMaximum);
      assertThat(refusal.call()).isInstanceOf(IllegalStateException.class);
      assertThat(originalCalls).hasValue(3);
    }
  }

  @Test
  void cancelledHeldResolutionSignalsRetainedSlotBeforeAnotherRequest() throws Exception {
    var resolverSlots =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(HandoffRedisDialer.class, "DNS_SLOTS"));
    int originalPermits = resolverSlots.availablePermits();
    var original = new CompletableFuture<java.net.InetAddress>();
    original.cancel(false);
    var logger =
        (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(HandoffRedisDialer.class);
    var events =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    var dialer =
        new HandoffRedisDialer(
            io.lettuce.core.ClientOptions.builder().autoReconnect(false).build(),
            ignored -> original);
    try {
      assertThatThrownBy(() ->
              dialer.prepare(
                  RedisURI.create("rediss://private-fixture.test:6379"),
                  io.grpc.Deadline.after(400, TimeUnit.MILLISECONDS)))
          .isInstanceOf(IllegalStateException.class)
          .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
      assertThat(resolverSlots.availablePermits()).isEqualTo(originalPermits - 1);
      assertThat(events.list)
          .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
          .containsExactly(
              "Held Redis transport disposal unproved (resource=dns); slot retained."
                  + " Game Session owner investigation required.");
      assertThat(events.list).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
    } finally {
      logger.detachAppender(events);
      events.stop();
      try {
        dialer.shutdown().get(3, TimeUnit.SECONDS);
      } finally {
        // Only the injected pre-cancelled future was used; there is no real resolver or socket.
        if (resolverSlots.availablePermits() == originalPermits - 1) resolverSlots.release();
      }
    }
  }

  @Test
  void queuedHeldDialWorkerCannotEnterDriverAfterAttemptCloses() throws Exception {
    var channelSlots =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(HandoffRedisDialer.class, "REDIS_CHANNEL_SLOTS"));
    int initialSlots = channelSlots.availablePermits();
    var dialer =
        new HandoffRedisDialer(
            io.lettuce.core.ClientOptions.builder().autoReconnect(false).build(),
            ignored ->
                CompletableFuture.completedFuture(java.net.InetAddress.getLoopbackAddress()));
    try {
      var attempt =
          dialer.prepare(
              RedisURI.create("rediss://coordination.fixture.test:6379"),
              io.grpc.Deadline.after(5, TimeUnit.SECONDS));
      synchronized (attempt) {
        // The real virtual worker cannot claim entry until this monitor is released.
        attempt.start();
        assertThat(channelSlots.availablePermits()).isEqualTo(initialSlots - 1);
        assertThat(attempt.close().isDone()).isTrue();
        assertThat(attempt.ready().isCompletedExceptionally()).isTrue();
        assertThat(channelSlots.availablePermits()).isEqualTo(initialSlots);
      }
      attempt.disposal().get(1, TimeUnit.SECONDS);
      assertThat(channelSlots.availablePermits()).isEqualTo(initialSlots);
    } finally {
      dialer.shutdown().get(3, TimeUnit.SECONDS);
    }
  }

  @Test
  void heldHandoffRetainsPermitUntilTransportConfirmsDisposal() throws Exception {
    RedisClient redis = mock();
    var uri = RedisURI.create("rediss://localhost:6379");
    uri.setTimeout(Duration.ofMillis(300));
    HandoffRedisDialer dialer = mock();
    HandoffRedisDialer.Attempt attempt = mock();
    CompletableFuture<StatefulRedisConnection<byte[], byte[]>> ready = new CompletableFuture<>();
    CompletableFuture<Void> disposed = new CompletableFuture<>();
    var started = new CountDownLatch(1);
    var closing = new CountDownLatch(1);
    when(dialer.prepare(eq(uri), any(io.grpc.Deadline.class))).thenReturn(attempt);
    when(attempt.ready()).thenReturn(ready);
    when(attempt.disposal()).thenReturn(disposed);
    doAnswer(
            ignored -> {
              started.countDown();
              return null;
            })
        .when(attempt)
        .start();
    when(attempt.close())
        .thenAnswer(ignored -> {
          closing.countDown();
          return disposed;
        });
    var owner =
        new CanonicalGameplayRegionLeaseRedisOwner(
            redis, uri, RedisScriptCatalog.fromContributions(List.of()), dialer);
    Semaphore permits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    int maximum = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var caller =
          executor.submit(() ->
              assertThatThrownBy(() ->
                      CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                          CLOCK,
                          CLOCK.millis() + 2_000,
                          budget ->
                              ReflectionTestUtils.invokeMethod(owner, "openConnection", budget)))
                  .isInstanceOf(IllegalStateException.class));
      try {
        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(closing.await(3, TimeUnit.SECONDS)).isTrue();
        caller.get(4, TimeUnit.SECONDS);
        assertPermitRemainsHeld(permits, maximum);
        verifyNoInteractions(redis);
      } finally {
        disposed.complete(null);
      }
      assertThat(permits.tryAcquire(maximum, 2, TimeUnit.SECONDS)).isTrue();
      permits.release(maximum);
    }
  }

  @Test
  void timelinePreparationRefusesReconnectBeforeQualifyingOrSubmittingRedisCommands() {
    RedisClient redis = mock();
    RedisURI uri = RedisURI.create("redis://localhost:6379");
    var catalog =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution()));
    var owner = new CanonicalGameplayRegionLeaseRedisOwner(redis, uri, catalog);
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    var preparation =
        mock(CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation.class);
    when(source.tenantId()).thenReturn(UUID.randomUUID());
    when(source.gameInstanceId()).thenReturn(UUID.randomUUID());
    when(source.regionId()).thenReturn(UUID.randomUUID());
    when(preparation.source()).thenReturn(source);
    when(preparation.operationId()).thenReturn(UUID.randomUUID());
    when(preparation.sourceDigest()).thenReturn("a".repeat(64));
    when(preparation.regionEpoch()).thenReturn(1L);
    when(redis.connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class)))
        .thenReturn(
            ConnectionFuture.from(
                new InetSocketAddress("localhost", 6379),
                CompletableFuture.completedFuture(connection)));
    when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(true).build());
    when(connection.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    RuntimeIdentity identity =
        new RuntimeIdentity(
            "game-session-service",
            "controlled-instance",
            "localhost",
            CLOCK.instant(),
            "controlled-test",
            "controlled-sha",
            "controlled-image");

    assertThatThrownBy(() ->
            owner
                .forHandoffDeadline(CLOCK, CLOCK.millis() + 4_000L)
                .prepareTimelineInitialization(preparation, Duration.ofSeconds(30), identity))
        .isInstanceOf(IllegalStateException.class);
    verify(connection, atLeastOnce()).getOptions();
    verify(connection, never()).async();
    verify(connection).closeAsync();
  }

  @Test
  void preparedTimelineRetainsAdmissionThroughRejectedCallersAsyncClose() throws Exception {
    RedisClient redis = mock();
    RedisURI uri = RedisURI.create("redis://localhost:6379");
    var catalog =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution()));
    var owner = new CanonicalGameplayRegionLeaseRedisOwner(redis, uri, catalog);
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    RedisAsyncCommands<byte[], byte[]> commands = mock();
    RedisFuture<String> principal = mock();
    RedisFuture<String> scriptLoad = mock();
    CompletableFuture<Void> close = new CompletableFuture<>();
    UUID tenantId = UUID.randomUUID();
    UUID gameInstanceId = UUID.randomUUID();
    UUID regionId = UUID.randomUUID();
    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    var preparation =
        mock(CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation.class);
    UUID operationId = UUID.randomUUID();
    String sourceDigest = "a".repeat(64);
    when(source.tenantId()).thenReturn(tenantId);
    when(source.gameInstanceId()).thenReturn(gameInstanceId);
    when(source.regionId()).thenReturn(regionId);
    when(preparation.source()).thenReturn(source);
    when(preparation.operationId()).thenReturn(operationId);
    when(preparation.sourceDigest()).thenReturn(sourceDigest);
    when(preparation.regionEpoch()).thenReturn(1L);
    when(preparation.phase())
        .thenReturn(
            CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.PREPARED);
    when(redis.connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class)))
        .thenReturn(
            ConnectionFuture.from(
                new InetSocketAddress("localhost", 6379),
                CompletableFuture.completedFuture(connection)));
    when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    when(connection.async()).thenReturn(commands);
    when(commands.aclWhoami()).thenReturn(principal);
    when(principal.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn("gamesession_coord_app");
    when(commands.scriptLoad(any(byte[].class))).thenReturn(scriptLoad);
    var descriptor =
        catalog.require(CanonicalGameplayRegionLeaseRedisScriptContribution.TIMELINE_INITIALIZE_ID);
    byte[] script;
    try (var scriptResource =
        CanonicalGameplayRegionLeaseRedisOwner.class
            .getClassLoader()
            .getResourceAsStream(descriptor.resourcePath())) {
      assertThat(scriptResource).isNotNull();
      script = scriptResource.readAllBytes();
    }
    String loadedSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(script));
    when(scriptLoad.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(loadedSha);
    stubRedisTime(commands);
    when(connection.closeAsync()).thenReturn(close);
    RedisFuture<Long> probed = mock();
    RedisFuture<byte[]> noEarlierStart = mock();
    when(commands.hget(any(byte[].class), any(byte[].class))).thenReturn(noEarlierStart);
    when(commands.<Long>evalsha(any(), any(), any(byte[][].class), any(byte[][].class)))
        .thenReturn(probed);
    when(probed.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(4L);
    RuntimeIdentity identity =
        new RuntimeIdentity(
            "game-session-service",
            "controlled-instance",
            "localhost",
            CLOCK.instant(),
            "controlled-test",
            "controlled-sha",
            "controlled-image");
    Semaphore operations =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int operationMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    Semaphore background =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    int backgroundMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;

    CanonicalGameplayRegionLeaseRedisOwner.PreparedTimelineInitialization prepared = null;
    ExecutorService closer = Executors.newSingleThreadExecutor();
    try {
      prepared =
          owner
              .forHandoffDeadline(CLOCK, CLOCK.millis() + 4000)
              .prepareTimelineInitialization(preparation, Duration.ofSeconds(30), identity);
      assertPermitRemainsHeld(operations, operationMaximum);
      assertPermitRemainsHeld(background, backgroundMaximum);

      ArgumentCaptor<byte[][]> arguments = ArgumentCaptor.forClass(byte[][].class);
      verify(commands, times(1)).evalsha(any(), any(), any(byte[][].class), arguments.capture());
      assertThat(arguments.getValue()[1])
          .isEqualTo("PROBE".getBytes(java.nio.charset.StandardCharsets.US_ASCII));

      var preparedInitialization = prepared;
      closer.submit(preparedInitialization::close).get(1, TimeUnit.SECONDS);
      verify(connection, timeout(1000)).closeAsync();
      assertPermitRemainsHeld(operations, operationMaximum);
      assertPermitRemainsHeld(background, backgroundMaximum);
      verify(commands).time();

      close.complete(null);
      assertThat(operations.tryAcquire(operationMaximum, 2, TimeUnit.SECONDS)).isTrue();
      operations.release(operationMaximum);
      assertThat(background.tryAcquire(backgroundMaximum, 2, TimeUnit.SECONDS)).isTrue();
      background.release(backgroundMaximum);
      verify(connection, org.mockito.Mockito.times(1)).closeAsync();
      verify(commands, times(1)).evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
    } finally {
      close.complete(null);
      closer.shutdown();
      try {
        assertThat(closer.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
      } finally {
        if (prepared != null) prepared.close();
      }
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void timelineInitializationUsesPreparedPermitWhileOtherBackgroundSlotIsOccupied(boolean composed)
      throws Exception {
    RedisClient redis = mock();
    RedisURI uri = RedisURI.create("redis://localhost:6379");
    var catalog =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution()));
    var owner = new CanonicalGameplayRegionLeaseRedisOwner(redis, uri, catalog);
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    RedisAsyncCommands<byte[], byte[]> commands = mock();
    RedisFuture<String> principal = mock();
    RedisFuture<String> scriptLoad = mock();
    RedisFuture<Long> probed = mock();
    RedisFuture<Long> initialized = mock();
    CompletableFuture<Void> close = new CompletableFuture<>();
    UUID tenantId = UUID.randomUUID();
    UUID gameInstanceId = UUID.randomUUID();
    UUID regionId = UUID.randomUUID();
    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    var preparation =
        mock(CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation.class);
    UUID operationId = UUID.randomUUID();
    String sourceDigest = "a".repeat(64);
    when(source.tenantId()).thenReturn(tenantId);
    when(source.gameInstanceId()).thenReturn(gameInstanceId);
    when(source.regionId()).thenReturn(regionId);
    when(preparation.source()).thenReturn(source);
    when(preparation.operationId()).thenReturn(operationId);
    when(preparation.sourceDigest()).thenReturn(sourceDigest);
    when(preparation.regionEpoch()).thenReturn(1L);
    when(preparation.phase())
        .thenReturn(
            CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.PREPARED);
    when(redis.connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class)))
        .thenReturn(
            ConnectionFuture.from(
                new InetSocketAddress("localhost", 6379),
                CompletableFuture.completedFuture(connection)));
    when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    when(connection.async()).thenReturn(commands);
    when(commands.aclWhoami()).thenReturn(principal);
    when(principal.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn("gamesession_coord_app");
    when(commands.scriptLoad(any(byte[].class))).thenReturn(scriptLoad);
    var descriptor =
        catalog.require(CanonicalGameplayRegionLeaseRedisScriptContribution.TIMELINE_INITIALIZE_ID);
    byte[] script;
    try (var scriptResource =
        CanonicalGameplayRegionLeaseRedisOwner.class
            .getClassLoader()
            .getResourceAsStream(descriptor.resourcePath())) {
      assertThat(scriptResource).isNotNull();
      script = scriptResource.readAllBytes();
    }
    String loadedSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(script));
    when(scriptLoad.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(loadedSha);
    var localMillis = new AtomicLong(CLOCK.millis());
    var elapsedMillis = new AtomicLong();
    var sampledTime = new java.util.concurrent.atomic.AtomicBoolean();
    Clock delayedSampleClock = mock();
    when(delayedSampleClock.millis()).thenAnswer(ignored -> localMillis.get());
    when(delayedSampleClock.instant())
        .thenAnswer(ignored -> Instant.ofEpochMilli(localMillis.get()));
    long samplingDelayMillis = 2_000L;
    RedisFuture<List<byte[]>> redisTime = mock();
    when(commands.time()).thenReturn(redisTime);
    when(redisTime.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
        .thenAnswer(ignored -> {
          localMillis.addAndGet(samplingDelayMillis);
          elapsedMillis.addAndGet(samplingDelayMillis);
          sampledTime.set(true);
          return List.of(
              "1700000000".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
              "123456".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        });
    when(connection.closeAsync()).thenReturn(close);
    RedisFuture<byte[]> noEarlierStart = mock();
    when(commands.hget(any(byte[].class), any(byte[].class))).thenReturn(noEarlierStart);
    when(commands.<Long>evalsha(any(), any(), any(byte[][].class), any(byte[][].class)))
        .thenReturn(probed)
        .thenReturn(initialized);
    when(probed.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(4L);
    when(initialized.get(anyLong(), eq(TimeUnit.NANOSECONDS))).thenReturn(1L);
    RuntimeIdentity identity =
        new RuntimeIdentity(
            "game-session-service",
            "controlled-instance",
            "localhost",
            CLOCK.instant(),
            "controlled-test",
            "controlled-sha",
            "controlled-image");
    var permitConstructor =
        CanonicalGameplayRegionRuntimeStatusRepository.InitialInitializationPermit.class
            .getDeclaredConstructor(UUID.class, String.class);
    permitConstructor.setAccessible(true);
    var permit = permitConstructor.newInstance(operationId, sourceDigest);
    Semaphore operations =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int operationMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    Semaphore background =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    int backgroundMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
    CountDownLatch otherBackgroundStarted = new CountDownLatch(1);
    CountDownLatch releaseOtherBackground = new CountDownLatch(1);

    CanonicalGameplayRegionLeaseRedisOwner.PreparedTimelineInitialization prepared = null;
    CompletableFuture<Boolean> otherBackground = null;
    CompletableFuture<?> initialization = null;
    long handoffBudgetMillis = 4_000L;
    long handoffDeadline = delayedSampleClock.millis() + handoffBudgetMillis;
    var operationDeadline =
        testDeadline(elapsedMillis::get).withWallLimit(delayedSampleClock, handoffDeadline);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        otherBackground =
            CompletableFuture.supplyAsync(
                () ->
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                        delayedSampleClock,
                        handoffDeadline,
                        budget -> {
                          otherBackgroundStarted.countDown();
                          awaitUninterruptibly(releaseOtherBackground);
                          return true;
                        }),
                executor);
        assertThat(otherBackgroundStarted.await(2, TimeUnit.SECONDS)).isTrue();
        if (composed) {
          initialization =
              CompletableFuture.supplyAsync(
                  () ->
                      CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
                          delayedSampleClock,
                          operationDeadline,
                          budget -> {
                            try (var session =
                                owner
                                    .forInstallation(delayedSampleClock, budget)
                                    .prepareTimelineInitialization(
                                        preparation, Duration.ofSeconds(30), identity)) {
                              return session.initialize(permit);
                            }
                          },
                          null),
                  executor);
        } else {
          prepared =
              owner
                  .forHandoffDeadline(delayedSampleClock, operationDeadline)
                  .prepareTimelineInitialization(preparation, Duration.ofSeconds(30), identity);
          var session = prepared;
          initialization =
              CompletableFuture.supplyAsync(() -> session.initialize(permit), executor);
        }
        verify(connection, timeout(1000)).closeAsync();
        verify(commands).time();
        var scriptArguments = org.mockito.ArgumentCaptor.forClass(byte[][].class);
        verify(commands, timeout(1000).times(2))
            .evalsha(
                any(),
                eq(ScriptOutputType.INTEGER),
                any(byte[][].class),
                scriptArguments.capture());
        byte[][] probe = scriptArguments.getAllValues().getFirst();
        byte[][] arguments = scriptArguments.getValue();
        assertThat(new String(probe[1], java.nio.charset.StandardCharsets.US_ASCII))
            .isEqualTo("PROBE");
        assertThat(new String(arguments[1], java.nio.charset.StandardCharsets.US_ASCII))
            .isEqualTo("INITIALIZE");
        int leaseExpiryIndex = 10;
        int mayCreateIndex = 11;
        int deadlineIndex = 12;
        assertThat(new String(probe[mayCreateIndex], java.nio.charset.StandardCharsets.US_ASCII))
            .isEqualTo("0");
        assertThat(
                new String(arguments[mayCreateIndex], java.nio.charset.StandardCharsets.US_ASCII))
            .isEqualTo("1");
        assertThat(arguments[leaseExpiryIndex]).containsExactly(probe[leaseExpiryIndex]);
        assertThat(arguments[deadlineIndex]).containsExactly(probe[deadlineIndex]);
        // The 30-second lease is capped by this four-second handoff's frozen deadline.
        assertThat(arguments[leaseExpiryIndex]).containsExactly(arguments[deadlineIndex]);
        long redisDeadline =
            Long.parseLong(
                new String(arguments[deadlineIndex], java.nio.charset.StandardCharsets.US_ASCII));
        assertThat(sampledTime).isTrue();
        assertThat(redisDeadline)
            .isBetween(
                REDIS_TIME_MILLIS + 1,
                REDIS_TIME_MILLIS + handoffBudgetMillis - samplingDelayMillis);
        assertThat(initialization.isDone()).isFalse();
        assertThat(background.availablePermits()).isZero();
        assertThat(operations.availablePermits()).isEqualTo(operationMaximum - 2);

        close.complete(null);
        assertThat(initialization.get(2, TimeUnit.SECONDS)).isNotNull();
        // Exactly PROBE and INITIALIZE, counted once initialization has finished.
        verify(commands, org.mockito.Mockito.times(2))
            .evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
        releaseOtherBackground.countDown();
        assertThat(otherBackground.get(2, TimeUnit.SECONDS)).isTrue();
        assertThat(operations.tryAcquire(operationMaximum, 2, TimeUnit.SECONDS)).isTrue();
        operations.release(operationMaximum);
        assertThat(background.tryAcquire(backgroundMaximum, 2, TimeUnit.SECONDS)).isTrue();
        background.release(backgroundMaximum);
        verify(connection).closeAsync();
      } finally {
        releaseOtherBackground.countDown();
        if (prepared != null) prepared.close();
        close.complete(null);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "success",
        "principal",
        "script",
        "callback",
        "close",
        "callback-close",
        "expired"
      })
  void regionCheckOwnsOneConnectionAcrossCommandsAndDisposal(String outcome) throws Exception {
    RedisClient redis = mock();
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    RedisAsyncCommands<byte[], byte[]> commands = mock();
    RedisFuture<String> principal = mock();
    RedisFuture<String> loaded = mock();
    RedisFuture<Long> evaluated = mock();
    var catalog =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution()));
    var owner =
        new CanonicalGameplayRegionLeaseRedisOwner(
            redis, RedisURI.create("redis://localhost:6379"), catalog);
    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    when(source.tenantId()).thenReturn(UUID.randomUUID());
    when(source.gameInstanceId()).thenReturn(UUID.randomUUID());
    when(source.regionId()).thenReturn(UUID.randomUUID());
    var identity =
        new RuntimeIdentity(
            "game-session-service",
            "controlled-instance",
            "localhost",
            CLOCK.instant(),
            "controlled-test",
            "controlled-sha",
            "controlled-image");
    var acquireScript =
        regionScript(
            catalog, CanonicalGameplayRegionLeaseRedisScriptContribution.BOUNDED_ACQUIRE_ID);
    var readScript =
        regionScript(catalog, CanonicalGameplayRegionLeaseRedisScriptContribution.READ_ID);
    String acquireSha =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(acquireScript));
    String readSha =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(readScript));
    when(redis.connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class)))
        .thenReturn(
            ConnectionFuture.from(
                new InetSocketAddress("localhost", 6379),
                CompletableFuture.completedFuture(connection)));
    when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    when(connection.async()).thenReturn(commands);
    when(commands.aclWhoami()).thenReturn(principal);
    when(principal.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
        .thenReturn(
            "gamesession_coord_app",
            outcome.equals("principal") ? "wrong" : "gamesession_coord_app");
    when(commands.scriptLoad(any(byte[].class))).thenReturn(loaded);
    when(loaded.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
        .thenReturn(acquireSha, outcome.equals("script") ? "0".repeat(40) : readSha);
    stubRedisTime(commands);
    when(commands.<Long>evalsha(any(), any(), any(byte[][].class), any(byte[][].class)))
        .thenReturn(evaluated);
    when(evaluated.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(1L);
    boolean closePending = outcome.equals("close") || outcome.equals("callback-close");
    CompletableFuture<Void> close =
        closePending ? pendingClose() : CompletableFuture.completedFuture(null);
    when(connection.closeAsync()).thenReturn(close);
    var primary = new IllegalArgumentException("controlled callback failure");
    var elapsedMillis = new AtomicLong();
    var expiredCommand = new AtomicReference<Throwable>();
    int before = operationPermits().availablePermits();
    try {
      Throwable failure =
          catchThrowable(() -> {
            var result =
                CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                    CLOCK,
                    testDeadline(elapsedMillis::get),
                    budget ->
                        owner.onOneConnection(
                            CLOCK,
                            budget,
                            scoped -> {
                              var grant =
                                  scoped.acquire(source, 1L, Duration.ofSeconds(30), identity);
                              verify(connection, never()).closeAsync();
                              if (outcome.equals("expired")) {
                                elapsedMillis.set(OperationDeadline.MAX_MILLIS);
                                Throwable rejected =
                                    catchThrowable(() -> scoped.requireCurrent(grant));
                                expiredCommand.set(rejected);
                                assertThat(rejected)
                                    .isInstanceOf(
                                        CanonicalGameplayOriginalNewCapacityExecutionBudget
                                            .BudgetUnavailable.class);
                                // Keep the original failure on the callback while disposal is
                                // attempted.
                                throw (RuntimeException) rejected;
                              }
                              scoped.requireCurrent(grant);
                              verify(connection, never()).closeAsync();
                              if (outcome.startsWith("callback")) throw primary;
                              return "checked";
                            }));
            assertThat(result).isEqualTo("checked");
          });
      if (outcome.equals("success")) {
        assertThat(failure).isNull();
      } else if (outcome.startsWith("callback")) {
        assertThat(failure).isSameAs(primary);
        if (closePending) {
          assertThat(failure.getSuppressed())
              .singleElement()
              .isInstanceOf(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
        } else {
          assertThat(failure.getSuppressed()).isEmpty();
        }
      } else if (outcome.equals("close") || outcome.equals("expired")) {
        assertThat(failure)
            .isInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      } else {
        assertThat(failure)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Canonical Game Session region lease is unavailable");
      }
      // The caller can time out before the resource worker finishes its finally block.
      verify(connection, timeout(1000).times(1)).closeAsync();
      if (outcome.equals("expired")) {
        assertThat(expiredCommand.get())
            .isInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      }
      verify(redis, times(1)).connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class));
      verify(connection, never()).close();
      int reads = outcome.equals("expired") ? 1 : 2;
      int loads = outcome.equals("principal") || outcome.equals("expired") ? 1 : 2;
      verify(commands, times(reads)).aclWhoami();
      var scripts = ArgumentCaptor.forClass(byte[].class);
      verify(commands, times(loads)).scriptLoad(scripts.capture());
      assertThat(scripts.getAllValues().getFirst()).isEqualTo(acquireScript);
      if (loads == 2) assertThat(scripts.getAllValues().getLast()).isEqualTo(readScript);
      verify(commands)
          .evalsha(
              eq(acquireSha),
              eq(ScriptOutputType.INTEGER),
              any(byte[][].class),
              any(byte[][].class));
      boolean readDispatched = !List.of("principal", "script", "expired").contains(outcome);
      verify(commands, times(readDispatched ? 1 : 0))
          .evalsha(
              eq(readSha), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class));
      verify(commands, times(readDispatched ? 2 : 1))
          .evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
      var order = inOrder(commands, connection);
      order.verify(commands).aclWhoami();
      order.verify(commands).scriptLoad(any(byte[].class));
      order
          .verify(commands)
          .evalsha(
              eq(acquireSha),
              eq(ScriptOutputType.INTEGER),
              any(byte[][].class),
              any(byte[][].class));
      if (reads == 2) order.verify(commands).aclWhoami();
      if (loads == 2) order.verify(commands).scriptLoad(any(byte[].class));
      if (readDispatched) {
        order
            .verify(commands)
            .evalsha(
                eq(readSha),
                eq(ScriptOutputType.INTEGER),
                any(byte[][].class),
                any(byte[][].class));
      }
      order.verify(connection).closeAsync();
      if (closePending) {
        assertThat(close).isNotDone();
        assertThat(operationPermits().availablePermits()).isEqualTo(before - 1);
      }
    } finally {
      close.complete(null);
    }
  }

  private static CompletableFuture<Void> pendingClose() {
    return new CompletableFuture<>() {
      @Override
      public Void get(long timeout, TimeUnit unit) throws TimeoutException {
        throw new TimeoutException("close still pending");
      }
    };
  }

  @ParameterizedTest
  @ValueSource(strings = {"load", "refused", "invalid", "timeout", "missing", "unexpected"})
  void onlyAnUnansweredRenewalExcludesHandoffAfterDrain(String outcome) throws Exception {
    RedisClient redis = mock();
    StatefulRedisConnection<byte[], byte[]> initial = mock();
    StatefulRedisConnection<byte[], byte[]> renewal = mock();
    StatefulRedisConnection<byte[], byte[]> probe = mock();
    when(redis.connect(ByteArrayCodec.INSTANCE))
        .thenReturn(initial)
        .thenReturn(renewal)
        .thenReturn(probe);
    var catalog =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution()));
    var owner = new CanonicalGameplayRegionLeaseRedisOwner(redis, catalog);
    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    var tenant = UUID.randomUUID();
    var instance = UUID.randomUUID();
    var region = UUID.randomUUID();
    when(source.tenantId()).thenReturn(tenant);
    when(source.gameInstanceId()).thenReturn(instance);
    when(source.regionId()).thenReturn(region);
    var identity = mock(RuntimeIdentity.class);
    when(identity.service()).thenReturn("game-session-service");
    when(identity.serviceInstanceId()).thenReturn("controlled-instance");
    var acquire =
        regionScript(catalog, CanonicalGameplayRegionLeaseRedisScriptContribution.ACQUIRE_ID);
    var renew = regionScript(catalog, CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_ID);
    var read = regionScript(catalog, CanonicalGameplayRegionLeaseRedisScriptContribution.READ_ID);
    stubLeaseCommands(initial, acquire);
    var commands = stubLeaseCommands(renewal, renew);
    stubLeaseCommands(probe, read);
    RedisFuture<Long> reply = mock();
    when(commands.<Long>evalsha(any(), any(), any(byte[][].class), any(byte[][].class)))
        .thenReturn(reply);
    switch (outcome) {
      case "load" -> when(commands.scriptLoad(renew)).thenThrow(new IllegalStateException());
      case "refused" -> when(reply.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(0L);
      case "invalid" -> when(reply.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(-1L);
      case "timeout" ->
          when(reply.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenThrow(new TimeoutException());
      case "missing" ->
          when(reply.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn((Long) null);
      case "unexpected" -> when(reply.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(2L);
      default -> throw new AssertionError(outcome);
    }

    var ttl = Duration.ofSeconds(30);
    var grant = owner.acquire(source, 1L, ttl, identity);
    var receiver = mock(RegionalLeaseOwner.class);
    assertThatThrownBy(() -> owner.renew(grant, ttl)).isInstanceOf(IllegalStateException.class);
    verify(renewal).close();
    if (outcome.equals("load")) verifyNoInteractions(reply);
    else verify(reply).get(anyLong(), eq(TimeUnit.MILLISECONDS));

    // A positive read proves liveness only. A command with no definite reply
    // must still prevent both handoff and further renewal of this grant.
    assertThat(owner.isCurrent(grant)).isTrue();
    if (List.of("load", "refused", "invalid").contains(outcome)) {
      grant.handoffTo(receiver);
      verify(receiver).accept(eq(tenant), eq(instance), eq(region), eq(1L), any());
    } else {
      assertThatThrownBy(() -> grant.handoffTo(receiver)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> owner.renew(grant, ttl)).isInstanceOf(IllegalStateException.class);
      verify(redis, times(3)).connect(ByteArrayCodec.INSTANCE);

      // Custody can still prove loss. That calls for replacement, never a
      // handoff of the original grant.
      StatefulRedisConnection<byte[], byte[]> lost = mock();
      when(redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(lost);
      var negative = stubLeaseCommands(lost, read);
      RedisFuture<Long> absent = mock();
      when(negative.<Long>evalsha(any(), any(), any(byte[][].class), any(byte[][].class)))
          .thenReturn(absent);
      when(absent.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(0L);
      assertThat(owner.isCurrent(grant)).isFalse();
      assertThatThrownBy(() -> grant.handoffTo(receiver)).isInstanceOf(IllegalStateException.class);
      verifyNoInteractions(receiver);
    }
  }

  @Test
  void borrowedRenewalsExcludeHandoffUntilBothConnectionsAreReleased() throws Exception {
    RedisClient redis = mock();
    StatefulRedisConnection<byte[], byte[]> shared = mock();
    StatefulRedisConnection<byte[], byte[]> separate = mock();
    var catalog =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution()));
    var owner =
        new CanonicalGameplayRegionLeaseRedisOwner(
            redis, RedisURI.create("redis://localhost:6379"), catalog);
    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    var tenant = UUID.randomUUID();
    var instance = UUID.randomUUID();
    var region = UUID.randomUUID();
    when(source.tenantId()).thenReturn(tenant);
    when(source.gameInstanceId()).thenReturn(instance);
    when(source.regionId()).thenReturn(region);
    var identity =
        new RuntimeIdentity(
            "game-session-service",
            "controlled-instance",
            "localhost",
            CLOCK.instant(),
            "controlled-test",
            "controlled-sha",
            "controlled-image");
    var address = InetSocketAddress.createUnresolved("localhost", 6379);
    when(redis.connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class)))
        .thenReturn(ConnectionFuture.from(address, CompletableFuture.completedFuture(shared)))
        .thenReturn(ConnectionFuture.from(address, CompletableFuture.completedFuture(separate)));
    var acquire =
        regionScript(
            catalog, CanonicalGameplayRegionLeaseRedisScriptContribution.BOUNDED_ACQUIRE_ID);
    var renew = regionScript(catalog, CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_ID);
    var sharedCommands = stubLeaseCommands(shared, acquire, renew);
    var separateCommands = stubLeaseCommands(separate, renew);
    var sharedClose = pendingClose();
    var separateClose = pendingClose();
    when(shared.closeAsync()).thenReturn(sharedClose);
    when(separate.closeAsync()).thenReturn(separateClose);
    var receiver = mock(RegionalLeaseOwner.class);
    var retained = new AtomicReference<CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant>();
    var ttl = Duration.ofSeconds(30);
    try {
      assertThatThrownBy(() ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                  CLOCK,
                  testDeadline(() -> 0),
                  budget ->
                      owner.onOneConnection(
                          CLOCK,
                          budget,
                          scoped -> {
                            var grant = scoped.acquire(source, 1L, ttl, identity);
                            retained.set(grant);
                            scoped.renew(grant, ttl);
                            verify(shared, never()).closeAsync();
                            assertThatThrownBy(() -> grant.handoffTo(receiver))
                                .isInstanceOf(IllegalStateException.class);
                            return null;
                          })))
          .isInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      verifyLeaseCommands(sharedCommands, acquire, renew);
      verifyNoInteractions(separateCommands);
      var grant = retained.get();
      assertThatThrownBy(() -> grant.handoffTo(receiver)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                  CLOCK,
                  testDeadline(() -> 0),
                  budget -> {
                    owner.forInstallation(CLOCK, budget).renew(grant, ttl);
                    return null;
                  }))
          .isInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      verifyLeaseCommands(separateCommands, renew);
      verifyNoMoreInteractions(sharedCommands);
      verify(shared).closeAsync();
      verify(separate).closeAsync();
      sharedClose.complete(null);
      assertThatThrownBy(() -> grant.handoffTo(receiver)).isInstanceOf(IllegalStateException.class);
      verifyNoInteractions(receiver);
      separateClose.complete(null);
      grant.handoffTo(receiver);
      grant.handoffTo(receiver);
      verify(receiver).accept(eq(tenant), eq(instance), eq(region), eq(1L), any());
    } finally {
      sharedClose.complete(null);
      separateClose.complete(null);
    }
  }

  private static RedisAsyncCommands<byte[], byte[]> stubLeaseCommands(
      StatefulRedisConnection<byte[], byte[]> connection, byte[]... scripts) throws Exception {
    RedisAsyncCommands<byte[], byte[]> commands = mock();
    RedisFuture<String> principal = mock();
    RedisFuture<Long> evaluated = mock();
    when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    when(connection.async()).thenReturn(commands);
    when(commands.aclWhoami()).thenReturn(principal);
    when(principal.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn("gamesession_coord_app");
    for (var script : scripts) {
      RedisFuture<String> loaded = mock();
      when(commands.scriptLoad(script)).thenReturn(loaded);
      when(loaded.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(leaseScriptSha(script));
    }
    stubRedisTime(commands);
    when(commands.<Long>evalsha(any(), any(), any(byte[][].class), any(byte[][].class)))
        .thenReturn(evaluated);
    // Every command gets a definitive synthetic reply. Only physical disposal is outstanding.
    when(evaluated.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(1L);
    return commands;
  }

  private static void verifyLeaseCommands(
      RedisAsyncCommands<byte[], byte[]> commands, byte[]... scripts) throws Exception {
    verify(commands, times(scripts.length)).aclWhoami();
    verify(commands, times(scripts.length)).time();
    for (var script : scripts) {
      verify(commands).scriptLoad(script);
      verify(commands)
          .evalsha(
              eq(leaseScriptSha(script)),
              eq(ScriptOutputType.INTEGER),
              any(byte[][].class),
              any(byte[][].class));
    }
    verifyNoMoreInteractions(commands);
  }

  private static String leaseScriptSha(byte[] script) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(script));
  }

  private static byte[] regionScript(RedisScriptCatalog catalog, String id) throws Exception {
    try (var stream =
        CanonicalGameplayRegionLeaseRedisOwner.class
            .getClassLoader()
            .getResourceAsStream(catalog.require(id).resourcePath())) {
      assertThat(stream).isNotNull();
      return stream.readAllBytes();
    }
  }

  private static void stubRedisTime(RedisAsyncCommands<byte[], byte[]> commands) throws Exception {
    RedisFuture<List<byte[]>> redisTime = mock();
    when(commands.time()).thenReturn(redisTime);
    when(redisTime.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
        .thenReturn(
            List.of(
                "1700000000".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                "123456".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void retainedReadbackReportsCloseFailureWithoutMaskingPrimary(boolean readFails)
      throws Exception {
    RedisClient redis = mock();
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    RedisAsyncCommands<byte[], byte[]> commands = mock();
    RedisFuture<String> principal = mock();
    when(redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(connection);
    when(connection.isOpen()).thenReturn(true);
    when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
    when(connection.async()).thenReturn(commands);
    when(commands.aclWhoami()).thenReturn(principal);
    when(principal.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn("gamesession_coord_app");
    // A pending close can time out while physical disposal continues.
    CompletableFuture<Void> close =
        new CompletableFuture<>() {
          @Override
          public Void get(long timeout, TimeUnit unit)
              throws java.util.concurrent.TimeoutException {
            throw new java.util.concurrent.TimeoutException("close still pending");
          }
        };
    var readCallbackSucceeded = new AtomicBoolean();
    var closeObservedSuccessfulReadback = new AtomicBoolean();
    when(connection.closeAsync())
        .thenAnswer(ignored -> {
          closeObservedSuccessfulReadback.set(readCallbackSucceeded.get());
          return close;
        });
    DSLContext dsl = source(mock());
    var owner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            dsl,
            redis,
            RedisScriptCatalog.fromContributions(
                List.of(new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution())),
            CLOCK,
            new CanonicalGameplayTenantGameplayTagRepository(dsl, "prod", 1));
    var primary = new IllegalArgumentException("read failed");
    var permits = operationPermits();
    int availableBefore = permits.availablePermits();

    try {
      assertThatThrownBy(() ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                  CLOCK,
                  CLOCK.millis() + 4000,
                  budget ->
                      owner
                          .forTransferBudget(budget)
                          .withTransferReadback(ignored -> {
                            if (readFails) throw primary;
                            readCallbackSucceeded.set(true);
                            return true;
                          })))
          .satisfies(failure -> {
            if (readFails) {
              assertThat(failure).isSameAs(primary);
              assertThat(failure.getSuppressed())
                  .singleElement()
                  .isInstanceOf(
                      CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
            } else {
              assertThat(failure)
                  .isInstanceOf(
                      CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
            }
          });
      assertThat(readCallbackSucceeded.get()).isEqualTo(!readFails);
      assertThat(closeObservedSuccessfulReadback.get()).isEqualTo(!readFails);
      verify(connection).closeAsync();
      assertThat(close).isNotDone();
      assertThat(permits.availablePermits()).isEqualTo(availableBefore - 1);
    } finally {
      close.complete(null);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void transferReadbackRetainsAdmissionUntilAsyncRedisCloseCompletes(boolean cancelCaller)
      throws Exception {
    RedisClient redis = mock();
    StatefulRedisConnection<byte[], byte[]> connection = mock();
    ClientOptions options = ClientOptions.builder().autoReconnect(false).build();
    RedisAsyncCommands<byte[], byte[]> commands = mock();
    RedisFuture<String> principal = mock();
    var closeWaitEntered = new CountDownLatch(1);
    CompletableFuture<Void> close =
        new CompletableFuture<>() {
          @Override
          public Void get(long timeout, TimeUnit unit)
              throws InterruptedException,
                  java.util.concurrent.ExecutionException,
                  java.util.concurrent.TimeoutException {
            closeWaitEntered.countDown();
            return super.get(timeout, unit);
          }
        };
    when(redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(connection);
    when(connection.isOpen()).thenReturn(true);
    when(connection.getOptions()).thenReturn(options);
    when(connection.async()).thenReturn(commands);
    when(commands.aclWhoami()).thenReturn(principal);
    when(principal.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn("gamesession_coord_app");
    var closeStarted = new CountDownLatch(1);
    when(connection.closeAsync())
        .thenAnswer(invocation -> {
          closeStarted.countDown();
          return close;
        });
    DSLContext dsl = source(mock());
    var owner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            dsl,
            redis,
            RedisScriptCatalog.fromContributions(
                List.of(new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution())),
            CLOCK,
            new CanonicalGameplayTenantGameplayTagRepository(dsl, "prod", 1));
    CountDownLatch readbackReturned = new CountDownLatch(1);
    CountDownLatch physicallyReleased = new CountDownLatch(1);
    Semaphore operations =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int operationMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    Semaphore background =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    int backgroundMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;

    try (var context = Context.current().withCancellation();
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var caller =
          executor.submit(() ->
              context.call(() ->
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                      CLOCK,
                      CLOCK.millis() + 4000,
                      budget -> {
                        owner
                            .forTransferBudget(budget)
                            .withTransferReadback(ignored -> {
                              readbackReturned.countDown();
                              return null;
                            });
                        return true;
                      },
                      physicallyReleased::countDown)));
      try {
        assertThat(readbackReturned.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(closeStarted.await(2, TimeUnit.SECONDS)).isTrue();
        // The worker is in the timed close wait, not merely registering the close.
        assertThat(closeWaitEntered.await(2, TimeUnit.SECONDS)).isTrue();
        assertPermitRemainsHeld(operations, operationMaximum);
        assertPermitRemainsHeld(background, backgroundMaximum);
        assertThat(close).isNotDone();
        assertThat(caller.isDone()).isFalse();
        assertThat(operations.availablePermits()).isEqualTo(operationMaximum - 1);
        assertThat(background.availablePermits()).isEqualTo(backgroundMaximum - 1);

        if (cancelCaller) {
          context.cancel(null);
          assertThatThrownBy(() -> caller.get(2, TimeUnit.SECONDS))
              .hasCauseInstanceOf(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
          assertThat(close).isNotDone();
          assertThat(physicallyReleased.getCount()).isEqualTo(1);
          assertThat(operations.availablePermits()).isEqualTo(operationMaximum - 1);
          assertThat(background.availablePermits()).isEqualTo(backgroundMaximum - 1);
        }
        assertThat(close.complete(null)).isTrue();
        if (!cancelCaller) assertThat(caller.get(2, TimeUnit.SECONDS)).isTrue();
      } finally {
        close.complete(null);
        assertThat(physicallyReleased.await(2, TimeUnit.SECONDS)).isTrue();
      }
      assertThat(operations.availablePermits()).isEqualTo(operationMaximum);
      assertThat(background.availablePermits()).isEqualTo(backgroundMaximum);
    }
    verify(connection).closeAsync();
  }

  private static void assertPermitRemainsHeld(Semaphore permits, int maximum)
      throws InterruptedException {
    boolean acquired = permits.tryAcquire(maximum, 100, TimeUnit.MILLISECONDS);
    if (acquired) permits.release(maximum);
    assertThat(acquired).isFalse();
  }

  @Test
  void actualOwnerReadReturnsAtDeadlineAndLateAcquisitionNeverExecutes() throws Exception {
    ConnectionProvider provider = mock();
    Connection connection = mock();
    RedisClient redis = mock();
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    when(provider.acquire())
        .thenAnswer(invocation -> {
          entered.countDown();
          awaitUninterruptibly(release);
          return connection;
        });
    DSLContext dsl = source(provider);
    var owner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            dsl,
            redis,
            RedisScriptCatalog.fromContributions(
                List.of(new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution())),
            CLOCK,
            new CanonicalGameplayTenantGameplayTagRepository(dsl, "prod", 1));
    var request = CapacityAdmissionTestFixture.playerRequest();
    var reservation =
        new TenantCapacityAdmission.Result(
            request.identity(),
            request.admissionAttemptId(),
            request.capacityRearmFence(),
            request.mutationDigest(),
            UUID.randomUUID(),
            1,
            request.evidence().expiresAt(),
            TenantCapacityAdmission.State.RESERVED,
            request.evidence().snapshotIdentity(),
            request.evidence().evaluationIdentity());
    var scheduler = Executors.newSingleThreadScheduledExecutor();
    try (var caller =
        new WatchdogCaller(
            CompletableFuture.runAsync(() ->
                assertThatThrownBy(() ->
                        Context.current()
                            .withDeadlineAfter(2, TimeUnit.SECONDS, scheduler)
                            .call(() -> owner.readExact(request, reservation)))
                    .isInstanceOf(IllegalStateException.class)),
            release::countDown)) {
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(caller.result()).isNotDone();
      caller.result().get(3500, TimeUnit.MILLISECONDS);
      Semaphore background =
          (Semaphore)
              java.util.Objects.requireNonNull(
                  ReflectionTestUtils.getField(
                      CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                      "BACKGROUND_OPERATIONS"));
      assertThat(background.availablePermits())
          .isEqualTo(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS - 1);
      verifyNoInteractions(connection, redis);
      release.countDown();
      verify(provider, timeout(2000)).release(connection);
      awaitResourceAndCancellationWorkerCleanup();
      verifyNoInteractions(connection, redis);
      assertThat(dsl.configuration().connectionProvider())
          .isInstanceOf(ControlledConnectionProvider.class);
    } finally {
      scheduler.shutdownNow();
    }
  }

  @Test
  void actualTransferCommittedReadBoundsAcquisitionAndCannotExecuteAfterItsDeadline()
      throws Exception {
    ConnectionProvider provider = mock();
    Connection connection = mock();
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    when(provider.acquire())
        .thenAnswer(invocation -> {
          entered.countDown();
          awaitUninterruptibly(release);
          return connection;
        });
    var inventory = new CanonicalGameplayBindingInventoryRepository(source(provider));
    var candidate = mock(CanonicalGameplayOriginalNewCandidate.class);
    UUID transitionId = UUID.randomUUID();
    when(candidate.bindingDecisionId()).thenReturn(transitionId);
    var caller = Executors.newVirtualThreadPerTaskExecutor();
    var pending = new AtomicReference<java.util.concurrent.Future<?>>();
    try (AutoCloseable cleanup =
        () -> {
          release.countDown();
          var submitted = pending.get();
          if (submitted != null) submitted.cancel(true);
          caller.shutdownNow();
          assertThat(caller.awaitTermination(5, TimeUnit.SECONDS))
              .as("bounded acquisition caller termination")
              .isTrue();
          verify(provider, timeout(2000)).release(connection);
          // The budget worker is separate from the caller; drain it before the final check.
          awaitResourceAndCancellationWorkerCleanup();
          verifyNoInteractions(connection);
        }) {
      var elapsed = new AtomicLong();
      var read =
          caller.submit(() -> {
            long started = System.nanoTime();
            var operation =
                OperationDeadline.start(CLOCK, CLOCK.millis() + 3000)
                    .withElapsedLimit(Duration.ofMillis(750));
            try {
              return inventory.withinTransferRead(
                  CLOCK,
                  operation,
                  scoped -> {
                    var budget =
                        (CanonicalGameplayOriginalNewCapacityExecutionBudget)
                            ReflectionTestUtils.getField(scoped, "budget");
                    assertThat(budget.operationDeadline())
                        .isLessThanOrEqualTo(operation.toGrpcDeadline());
                    return scoped.readRegionTransferCommittedSource(transitionId, candidate);
                  });
            } finally {
              elapsed.set(System.nanoTime() - started);
            }
          });
      pending.set(read);
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(() -> read.get(2500, TimeUnit.MILLISECONDS))
          .isInstanceOf(java.util.concurrent.ExecutionException.class)
          .hasCauseInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      // Timestamp the caller's own return, independent of when the asserting thread resumes.
      assertThat(elapsed.get())
          .as("transfer read returns at the original acquisition cutoff, with scheduling slack")
          .isBetween(Duration.ofMillis(700).toNanos(), Duration.ofMillis(1700).toNanos());
      verifyNoInteractions(connection);
    }
  }

  @Test
  void handoffStatusReadBoundsAcquisitionAndCannotExecuteAfterItsDeadline() throws Exception {
    ConnectionProvider provider = mock();
    Connection connection = mock();
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    when(provider.acquire())
        .thenAnswer(invocation -> {
          entered.countDown();
          awaitUninterruptibly(release);
          return connection;
        });
    var dsl = source(provider);
    var transferRepository =
        new CanonicalGameplayRegionOwnerTransferRepository(
            dsl, CLOCK, mock(CanonicalGameplayTenantGameplayTagRepository.class));
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            dsl,
            CLOCK,
            transferRepository,
            mock(CanonicalGameplayOriginalNewCapacityExecutionOwner.class),
            mock(CanonicalGameplayProtectedIncarnationReceiver.class));
    UUID tenantId = UUID.randomUUID();
    UUID gameInstanceId = UUID.randomUUID();
    var lifecycleRequest =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
            UUID.randomUUID(),
            "prod",
            tenantId,
            "world",
            gameInstanceId,
            UUID.randomUUID(),
            "SHARED",
            true,
            "budget-test",
            UUID.randomUUID(),
            "sha256:" + "a".repeat(64),
            "sha256:" + "b".repeat(64),
            "sha256:" + "c".repeat(64));
    var regionSource =
        new CanonicalGameplayRegionRuntimeStatusRepository.Source(
            tenantId,
            gameInstanceId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            1L,
            0L,
            lifecycleRequest,
            UUID.randomUUID(),
            "d".repeat(64),
            "sha256:" + "e".repeat(64));

    var caller = Executors.newVirtualThreadPerTaskExecutor();
    var pending = new AtomicReference<java.util.concurrent.Future<?>>();
    try (AutoCloseable cleanup =
        () -> {
          release.countDown();
          var submitted = pending.get();
          if (submitted != null) submitted.cancel(true);
          caller.shutdownNow();
          assertThat(caller.awaitTermination(5, TimeUnit.SECONDS))
              .as("bounded acquisition caller termination")
              .isTrue();
          verify(provider, timeout(2000)).release(connection);
          // The budget worker is separate from the caller; drain it before the final check.
          awaitResourceAndCancellationWorkerCleanup();
          verifyNoInteractions(connection);
        }) {
      var elapsed = new AtomicLong();
      var read =
          caller.submit(() -> {
            long started = System.nanoTime();
            var operation =
                OperationDeadline.start(CLOCK, CLOCK.millis() + 3000)
                    .withElapsedLimit(Duration.ofMillis(750));
            try {
              return transfer.withStatusRepository(
                  operation,
                  statusRepository -> {
                    var budget =
                        (CanonicalGameplayOriginalNewCapacityExecutionBudget)
                            ReflectionTestUtils.getField(statusRepository, "installationBudget");
                    assertThat(budget.operationDeadline())
                        .isLessThanOrEqualTo(operation.toGrpcDeadline());
                    return statusRepository.findTimelinePreparation(regionSource);
                  });
            } finally {
              elapsed.set(System.nanoTime() - started);
            }
          });
      pending.set(read);
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(() -> read.get(2500, TimeUnit.MILLISECONDS))
          .isInstanceOf(java.util.concurrent.ExecutionException.class)
          .hasCauseInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      // Timestamp the caller's own return, independent of when the asserting thread resumes.
      assertThat(elapsed.get())
          .as("status read returns at the original acquisition cutoff, with scheduling slack")
          .isBetween(Duration.ofMillis(700).toNanos(), Duration.ofMillis(1700).toNanos());
      verifyNoInteractions(connection);
    }
  }

  @Test
  void transferReadDerivesItsOwnTransactionProviderAndKeepsTheOriginalAbsoluteDeadline() {
    ConnectionProvider provider = mock();
    Connection connection = mock();
    when(provider.acquire()).thenReturn(connection);
    try {
      when(connection.getAutoCommit()).thenReturn(true);
    } catch (java.sql.SQLException failure) {
      throw new AssertionError(failure);
    }
    var original = source(provider);
    var installedProvider = original.configuration().connectionProvider();
    var sharedTransactions = mock(org.jooq.TransactionProvider.class);
    original.configuration().set(sharedTransactions);
    var inventory = new CanonicalGameplayBindingInventoryRepository(original);
    var expiredWorker = new AtomicReference<Thread>();
    var elapsedMillis = new AtomicLong();
    var deadline =
        testDeadline(() ->
            Thread.currentThread() == expiredWorker.get()
                ? OperationDeadline.MAX_MILLIS
                : elapsedMillis.get());
    var secondTransactionFailure = new AtomicReference<Throwable>();
    assertThatThrownBy(() ->
            inventory.withinTransferRead(
                CLOCK,
                deadline,
                scoped -> {
                  var sql = (DSLContext) ReflectionTestUtils.getField(scoped, "dsl");
                  assertThat(sql).isNotNull();
                  assertThat(sql.configuration().connectionProvider())
                      .isNotSameAs(provider)
                      .isNotSameAs(installedProvider);
                  assertThat(sql.configuration().transactionProvider())
                      .isNotSameAs(sharedTransactions);
                  boolean read =
                      sql.transactionResult(transaction ->
                          DSL.using(transaction).connectionResult(owned -> Boolean.TRUE));
                  assertThat(read).isTrue();

                  // Only the worker's deadline expires here. The caller can observe the exact
                  // refusal instead of cancelling the scope before it tries the second transaction.
                  expiredWorker.set(Thread.currentThread());
                  secondTransactionFailure.set(
                      catchThrowable(() ->
                          sql.transactionResult(transaction ->
                              DSL.using(transaction).connectionResult(owned -> Boolean.TRUE))));
                  return read;
                }))
        .isInstanceOf(CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
    assertThat(secondTransactionFailure.get())
        .isInstanceOf(CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
    elapsedMillis.set(OperationDeadline.MAX_MILLIS);
    assertThatThrownBy(() -> inventory.withinTransferRead(CLOCK, deadline, scoped -> Boolean.TRUE))
        .isInstanceOf(IllegalStateException.class);
    verify(provider).acquire();
    verify(provider).release(connection);
    verifyNoInteractions(sharedTransactions);
  }

  @Test
  void stalledStatementCancellationAllowsRetirementButPreventsPoolReturn() throws Exception {
    ConnectionProvider delegate = mock();
    var provider = new ControlledConnectionProvider(delegate);
    PreparedStatement statement = mock();
    Connection connection = preparedConnection(statement);
    when(delegate.acquire()).thenReturn(connection);
    CountDownLatch executing = new CountDownLatch(1), finishExecution = new CountDownLatch(1);
    CountDownLatch cancelling = new CountDownLatch(1), finishCancellation = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1), released = new CountDownLatch(1);
    var releasingWorker = new CompletableFuture<Thread>();
    AtomicBoolean returned = new AtomicBoolean();
    AtomicBoolean orderingViolation = new AtomicBoolean();
    when(statement.execute())
        .thenAnswer(invocation -> {
          executing.countDown();
          awaitUninterruptibly(finishExecution);
          return true;
        });
    doAnswer(
            invocation -> {
              if (returned.get()) orderingViolation.set(true);
              cancelling.countDown();
              awaitUninterruptibly(finishCancellation);
              if (returned.get()) orderingViolation.set(true);
              cancelled.countDown();
              return null;
            })
        .when(statement)
        .cancel();
    doAnswer(
            invocation -> {
              returned.set(true);
              if (cancelled.getCount() != 0) orderingViolation.set(true);
              released.countDown();
              return null;
            })
        .when(delegate)
        .release(connection);
    // Initialize the fixture DSL before starting the execution/cancellation budget.
    DSLContext dsl = source(provider);
    int availableBefore = operationPermits().availablePermits();
    long started = System.nanoTime();
    try (var caller =
        new WatchdogCaller(
            CompletableFuture.runAsync(() ->
                assertThatThrownBy(() ->
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                            CLOCK,
                            CLOCK.millis() + 2000,
                            budget -> {
                              DSLContext scopedSql = budget.sql(dsl);
                              ConnectionProvider scoped =
                                  scopedSql.configuration().connectionProvider();
                              var observed =
                                  new ConnectionProvider() {
                                    @Override
                                    public Connection acquire() {
                                      return scoped.acquire();
                                    }

                                    @Override
                                    public void release(Connection owned) {
                                      releasingWorker.complete(Thread.currentThread());
                                      scoped.release(owned);
                                    }
                                  };
                              return execute(DSL.using(scopedSql.configuration().derive(observed)));
                            }))
                    .isInstanceOf(IllegalStateException.class)),
            () -> {
              finishExecution.countDown();
              finishCancellation.countDown();
            })) {
      caller.result().get(3500, TimeUnit.MILLISECONDS);
      assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(3500);
      assertThat(executing.await(1, TimeUnit.SECONDS)).isTrue();
      assertThat(cancelling.await(1, TimeUnit.SECONDS)).isTrue();
      assertThat(provider.retirementAttempted.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(provider.retired(connection)).isTrue();
      finishExecution.countDown();
      var resourceWorker = releasingWorker.get(2, TimeUnit.SECONDS);
      Awaitility.await("resource worker waits inside the scoped release")
          .atMost(Duration.ofSeconds(2))
          .until(() ->
              resourceWorker.getState() == Thread.State.WAITING
                  && java.util.Arrays.stream(resourceWorker.getStackTrace())
                      .anyMatch(frame ->
                          frame.getClassName().endsWith("$OwnedConnection")
                              && frame.getMethodName().equals("release")));
      assertThat(released.getCount())
          .as("the underlying provider cannot return the loan while cancellation owns it")
          .isEqualTo(1);
      verify(delegate, never()).release(connection);
      assertThat(operationPermits().availablePermits()).isEqualTo(availableBefore - 1);
      finishCancellation.countDown();
      assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(released.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(orderingViolation).isFalse();
      verify(delegate, timeout(2000)).release(connection);
      verify(statement).cancel();
      verify(statement).setQueryTimeout(anyInt());
    }
  }

  @Test
  void cancellationRetiresBeforeDelayedDriverWorkResumes() throws Exception {
    ConnectionProvider delegate = mock();
    var provider = new ControlledConnectionProvider(delegate);
    PreparedStatement statement = mock();
    Connection connection = preparedConnection(statement);
    when(delegate.acquire()).thenReturn(connection);
    CountDownLatch insideDriver = new CountDownLatch(1), resumeDriver = new CountDownLatch(1);
    when(statement.execute())
        .thenAnswer(invocation -> {
          insideDriver.countDown();
          awaitUninterruptibly(resumeDriver);
          if (provider.retired(connection)) throw new java.sql.SQLException("retired connection");
          return true;
        });
    DSLContext dsl = source(provider);
    Semaphore permits = operationPermits();
    int availableBefore = permits.availablePermits();
    try (var context = Context.current().withCancellation();
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var caller =
          executor.submit(
              context.wrap(() ->
                  assertThatThrownBy(() ->
                          CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                              CLOCK, Long.MAX_VALUE, budget -> execute(budget.sql(dsl))))
                      .isInstanceOf(
                          CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable
                              .class)));
      try {
        assertThat(insideDriver.await(2, TimeUnit.SECONDS)).isTrue();
        context.cancel(null);
        caller.get(2, TimeUnit.SECONDS);
        assertThat(provider.retirementAttempted.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(provider.retired(connection)).isTrue();
        assertThat(permits.availablePermits()).isEqualTo(availableBefore - 1);
        verify(delegate, never()).release(connection);

        resumeDriver.countDown();
        verify(delegate, timeout(2000)).release(connection);
        assertThat(
                permits.tryAcquire(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS,
                    2,
                    TimeUnit.SECONDS))
            .isTrue();
        permits.release(
            CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS);
      } finally {
        resumeDriver.countDown();
      }
    }
  }

  @Test
  void failedConnectionRetirementKeepsConnectionAndOperationPermit() throws Exception {
    ConnectionProvider delegate = mock();
    var provider = new ControlledConnectionProvider(delegate);
    provider.failRetirement = true;
    PreparedStatement statement = mock();
    Connection connection = preparedConnection(statement);
    when(delegate.acquire()).thenReturn(connection);
    CountDownLatch insideDriver = new CountDownLatch(1), resumeDriver = new CountDownLatch(1);
    when(statement.execute())
        .thenAnswer(invocation -> {
          insideDriver.countDown();
          awaitUninterruptibly(resumeDriver);
          return true;
        });
    DSLContext dsl = source(provider);
    AtomicReference<CanonicalGameplayOriginalNewCapacityExecutionBudget> captured =
        new AtomicReference<>();
    Semaphore permits = operationPermits();
    AtomicInteger retained =
        (AtomicInteger)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "RETIRE_FAILURE_RETAINED_OPERATIONS"));
    int beforeRetained = retained.get();
    int availableBefore = permits.availablePermits();
    try (var context = Context.current().withCancellation();
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var caller =
          executor.submit(
              context.wrap(() ->
                  assertThatThrownBy(() ->
                          CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                              CLOCK,
                              Long.MAX_VALUE,
                              budget -> {
                                captured.set(budget);
                                return execute(budget.sql(dsl));
                              }))
                      .isInstanceOf(
                          CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable
                              .class)));
      try {
        assertThat(insideDriver.await(2, TimeUnit.SECONDS)).isTrue();
        context.cancel(null);
        caller.get(2, TimeUnit.SECONDS);
        assertThat(provider.retirementAttempted.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(provider.retired(connection)).isFalse();
        resumeDriver.countDown();
        var budget = captured.get();
        Object workerLifecycle =
            java.util.Objects.requireNonNull(ReflectionTestUtils.getField(budget, "lifecycle"));
        org.awaitility.Awaitility.await()
            .atMost(2, TimeUnit.SECONDS)
            .until(() -> {
              synchronized (workerLifecycle) {
                return Boolean.TRUE.equals(ReflectionTestUtils.getField(budget, "workerDone"));
              }
            });
        assertThat(permits.availablePermits()).isEqualTo(availableBefore - 1);
        assertThat(retained.get()).isEqualTo(beforeRetained + 1);
        assertThat(
                (AtomicInteger)
                    java.util.Objects.requireNonNull(
                        ReflectionTestUtils.getField(budget, "outstandingConnections")))
            .hasValue(1);
        assertThat(
                java.util.Objects.requireNonNull(ReflectionTestUtils.getField(budget, "released")))
            .isEqualTo(false);
        verify(delegate, never()).release(connection);
      } finally {
        resumeDriver.countDown();
        var budget = captured.get();
        if (budget != null) {
          Object lifecycle =
              java.util.Objects.requireNonNull(ReflectionTestUtils.getField(budget, "lifecycle"));
          org.awaitility.Awaitility.await()
              .atMost(2, TimeUnit.SECONDS)
              .until(() -> {
                synchronized (lifecycle) {
                  return Boolean.TRUE.equals(ReflectionTestUtils.getField(budget, "workerDone"))
                      && (!Boolean.TRUE.equals(
                              ReflectionTestUtils.getField(budget, "cancellationStarted"))
                          || Boolean.TRUE.equals(
                              ReflectionTestUtils.getField(budget, "cancellationDone")));
                }
              });
          synchronized (lifecycle) {
            synchronized (
                java.util.Objects.requireNonNull(
                    ReflectionTestUtils.getField(budget, "resources"))) {
              var connections =
                  (java.util.Map<?, ?>)
                      java.util.Objects.requireNonNull(
                          ReflectionTestUtils.getField(budget, "connections"));
              var outstanding =
                  (AtomicInteger)
                      java.util.Objects.requireNonNull(
                          ReflectionTestUtils.getField(budget, "outstandingConnections"));
              if (Boolean.FALSE.equals(ReflectionTestUtils.getField(budget, "released"))
                  && connections.size() == 1
                  && outstanding.get() == 1) {
                // This operation owns only the one disposable mock connection.
                connections.clear();
                outstanding.set(0);
                if (retained.get() == beforeRetained + 1) retained.decrementAndGet();
                ReflectionTestUtils.invokeMethod(budget, "releaseIfFinished");
              }
            }
          }
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void uncertainProviderReleaseRetainsOnePermitAndExposesItThroughMicrometer(boolean fatalCleanup)
      throws Exception {
    ConnectionProvider provider = mock();
    Connection first = mock(), second = mock();
    when(provider.acquire()).thenReturn(first, second);
    doThrow(
            fatalCleanup
                ? new AssertionError("Controlled uncertain pool return")
                : new IllegalStateException("Controlled uncertain pool return"))
        .when(provider)
        .release(org.mockito.ArgumentMatchers.any(Connection.class));
    AtomicReference<CanonicalGameplayOriginalNewCapacityExecutionBudget> captured =
        new AtomicReference<>();
    var registry = new SimpleMeterRegistry();
    try {
      Metrics.addRegistry(registry);
      AtomicInteger retained =
          (AtomicInteger)
              ReflectionTestUtils.getField(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                  "RELEASE_FAILURE_RETAINED_OPERATIONS");
      Semaphore permits =
          (Semaphore)
              ReflectionTestUtils.getField(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS");
      assertThat(retained).isNotNull();
      assertThat(permits).isNotNull();
      Semaphore background =
          (Semaphore)
              java.util.Objects.requireNonNull(
                  ReflectionTestUtils.getField(
                      CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                      "BACKGROUND_OPERATIONS"));
      int backgroundAvailable = background.availablePermits();
      int before = retained.get();
      int available = permits.availablePermits();
      var rollbackFailure = new AtomicReference<Throwable>();
      var autoCommitFailure = new AtomicReference<Throwable>();
      var borrowed = new AtomicReference<Connection>();
      var logicalFinishes = new AtomicInteger();
      var savepoint = mock(java.sql.Savepoint.class);
      try {
        assertThatThrownBy(() ->
                CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundCleanup(
                    CLOCK,
                    Long.MAX_VALUE,
                    null,
                    budget -> {
                      captured.set(budget);
                      var scoped =
                          budget.sql(source(provider)).configuration().connectionProvider();
                      Connection proxy = java.util.Objects.requireNonNull(scoped.acquire());
                      scoped.acquire();
                      borrowed.set(proxy);
                      try {
                        proxy.rollback(savepoint);
                        proxy.rollback();
                      } catch (java.sql.SQLException failure) {
                        throw new AssertionError(failure);
                      }
                      if (!fatalCleanup) {
                        assertThatThrownBy(() -> scoped.release(proxy))
                            .hasMessage("Controlled uncertain pool return");
                        rollbackFailure.set(
                            org.assertj.core.api.Assertions.catchThrowable(proxy::rollback));
                        autoCommitFailure.set(
                            org.assertj.core.api.Assertions.catchThrowable(
                                () -> proxy.setAutoCommit(true)));
                      }
                      return true;
                    },
                    logicalFinishes::incrementAndGet))
            .isInstanceOf(IllegalStateException.class);
        assertThat(logicalFinishes).hasValue(1);
        if (fatalCleanup) {
          Connection proxy = borrowed.get();
          rollbackFailure.set(org.assertj.core.api.Assertions.catchThrowable(proxy::rollback));
          autoCommitFailure.set(
              org.assertj.core.api.Assertions.catchThrowable(() -> proxy.setAutoCommit(true)));
        }
        assertThat(rollbackFailure.get()).isInstanceOf(java.sql.SQLException.class);
        assertThat(autoCommitFailure.get()).isInstanceOf(java.sql.SQLException.class);
        assertThat(
                registry
                    .get("original_new_capacity_sql_release_failure_retained_operations")
                    .gauge()
                    .value())
            .isEqualTo(before + 1);
        assertThat(permits.availablePermits()).isEqualTo(available - 1);
        assertThat(background.availablePermits()).isEqualTo(backgroundAvailable - 1);
        assertThat(ReflectionTestUtils.getField(captured.get(), "released")).isEqualTo(false);
        assertThat(
                (AtomicInteger)
                    ReflectionTestUtils.getField(captured.get(), "outstandingConnections"))
            .hasValue(2);
        verify(first).rollback(savepoint);
        verify(first).rollback();
        verify(first, never()).setAutoCommit(true);
        verify(provider).release(first);
        verify(provider).release(second);
      } finally {
        // Only mocked resources exist here. Restore JVM-wide fixture state after proving that
        // production code neither retries an uncertain return nor releases its retained permit.
        if (retained.get() == before + 1) {
          retained.decrementAndGet();
        }
        if (permits.availablePermits() == available - 1) permits.release();
        if (background.availablePermits() == backgroundAvailable - 1) background.release();
      }
    } finally {
      Metrics.removeRegistry(registry);
      registry.close();
    }
  }

  @Test
  void exceptionalOrCancelledRedisDisposalRetainsTheBudgetAndReportsIt() {
    var registry = new SimpleMeterRegistry();
    Metrics.addRegistry(registry);
    var retained =
        (AtomicInteger)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "REDIS_CLOSE_FAILURE_RETAINED_OPERATIONS"));
    var operations =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    var background =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    int priorOperations = operations.availablePermits();
    int priorBackground = background.availablePermits();
    int priorRetained = retained.get();
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.class);
    var events =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    CompletableFuture<Void> late = new CompletableFuture<>();
    CompletableFuture<Void> cancelled = new CompletableFuture<>();
    var operationsEntered = new AtomicInteger();
    boolean retainedStateVerified = false;
    try {
      assertThatThrownBy(() ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                  CLOCK,
                  Long.MAX_VALUE,
                  budget -> {
                    operationsEntered.incrementAndGet();
                    budget.awaitAsyncClose(
                        CompletableFuture.failedFuture(
                            new IllegalStateException(
                                "fixture diagnostic marker must not be emitted")));
                    return true;
                  }))
          .isExactlyInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
          CLOCK,
          Long.MAX_VALUE,
          budget -> {
            budget.retainUntilAsyncClose(cancelled);
            budget.retainUntilAsyncClose(late);
            operationsEntered.incrementAndGet();
            return true;
          });
      assertThat(events.list).hasSize(1);
      assertThat(operationsEntered.get()).isEqualTo(2);
      assertThat(cancelled.cancel(false)).isTrue();
      assertThat(late.completeExceptionally(new IllegalStateException("second close failure")))
          .isTrue();
      assertThat(events.list)
          .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
          .containsExactly(
              "Original NEW Redis close failed; operation permit retained (category=exception)",
              "Original NEW Redis close failed; operation permit retained (category=cancelled)");
      assertThat(events.list).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
      assertThat(operations.availablePermits()).isEqualTo(priorOperations - 2);
      assertThat(background.availablePermits()).isEqualTo(priorBackground - 2);
      assertThat(
              registry
                  .get("original_new_capacity_redis_close_failure_retained_operations")
                  .gauge()
                  .value())
          .isEqualTo(priorRetained + 2);
      retainedStateVerified = true;
    } finally {
      late.complete(null);
      cancelled.complete(null);
      logger.detachAppender(events);
      events.stop();
      // Undo only the retained state proven above. After a failed assertion a worker may still
      // own its permit, so leave the JVM-wide state alone and let the failure stand.
      if (retainedStateVerified) {
        operations.release(2);
        background.release(2);
        retained.addAndGet(-2);
      }
      Metrics.removeRegistry(registry);
      registry.close();
    }
  }

  @Test
  void timedOutRedisDisposalRetainsAndThenReleasesTheBudgetOnce() {
    var registry = new SimpleMeterRegistry();
    Metrics.addRegistry(registry);
    var retained =
        (AtomicInteger)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "REDIS_CLOSE_FAILURE_RETAINED_OPERATIONS"));
    var operations =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    var background =
        (Semaphore)
            (java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS")));
    int priorOperations = operations.availablePermits();
    int priorBackground = background.availablePermits();
    int priorRetained = retained.get();
    var close = new CompletableFuture<Void>();
    try {
      assertThatThrownBy(() ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                  CLOCK,
                  CLOCK.millis() + 1_000,
                  budget -> {
                    budget.awaitAsyncClose(close);
                    return true;
                  }))
          .isExactlyInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);

      var gauge =
          registry.get("original_new_capacity_redis_close_failure_retained_operations").gauge();
      Awaitility.await()
          .atMost(2, TimeUnit.SECONDS)
          .untilAsserted(() -> {
            assertThat(retained).hasValue(priorRetained + 1);
            assertThat(gauge.value()).isEqualTo(priorRetained + 1);
            assertThat(close).isNotDone();
            assertThat(operations.availablePermits()).isEqualTo(priorOperations - 1);
            assertThat(background.availablePermits()).isEqualTo(priorBackground - 1);
          });

      assertThat(close.complete(null)).isTrue();
      Awaitility.await()
          .atMost(2, TimeUnit.SECONDS)
          .untilAsserted(() -> {
            assertThat(operations.availablePermits()).isEqualTo(priorOperations);
            assertThat(background.availablePermits()).isEqualTo(priorBackground);
            assertThat(retained).hasValue(priorRetained);
            assertThat(gauge.value()).isEqualTo(priorRetained);
          });
    } finally {
      close.complete(null);
      Metrics.removeRegistry(registry);
      registry.close();
    }
  }

  @Test
  void redisCloseUsesShorterHandoffDeadlineAndRetainsPermitUntilCloseCompletes() throws Exception {
    var elapsedMillis = new AtomicLong();
    var operation = testDeadline(elapsedMillis::get);
    var handoff = operation.withElapsedLimit(Duration.ofMillis(25)).toGrpcDeadline();
    var close =
        new CompletableFuture<Void>() {
          @Override
          public Void get(long timeout, TimeUnit unit) throws TimeoutException {
            assertThat(unit.toNanos(timeout)).isEqualTo(TimeUnit.MILLISECONDS.toNanos(25));
            elapsedMillis.set(25);
            throw new TimeoutException("Controlled Redis close is still pending");
          }
        };
    var permits = operationPermits();
    int previousPermits = permits.availablePermits();
    var released = new CompletableFuture<Void>();
    try {
      CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
          CLOCK,
          operation,
          budget -> {
            assertThatThrownBy(() -> budget.awaitAsyncClose(close, handoff))
                .isExactlyInstanceOf(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
            assertThat(handoff.isExpired()).isTrue();
            assertThat(budget.remainingNanos()).isPositive();
            return null;
          },
          () -> released.complete(null));

      assertThat(close).isNotDone();
      assertThat(released).isNotDone();
      assertThat(permits.availablePermits()).isEqualTo(previousPermits - 1);
      assertThat(close.complete(null)).isTrue();
      released.get(2, TimeUnit.SECONDS);
      assertThat(permits.availablePermits()).isEqualTo(previousPermits);
    } finally {
      close.complete(null);
    }
  }

  @Test
  void startedRedisCloseIsReportedWhenRetainedWallCutoffAlreadyPassed() {
    var retained =
        (AtomicInteger)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "REDIS_CLOSE_FAILURE_RETAINED_OPERATIONS"));
    int priorRetained = retained.get();
    Clock clock = mock();
    var now = new AtomicLong(1_800_000_000_000L);
    when(clock.millis()).thenAnswer(ignored -> now.get());
    when(clock.instant()).thenAnswer(ignored -> Instant.ofEpochMilli(now.get()));
    long cutoff = now.get() + 4_000L;
    var deadline = testDeadline(() -> 0L).withWallLimit(clock, cutoff);
    var close = new CompletableFuture<Void>();
    try {
      assertThatThrownBy(() ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                  clock,
                  deadline,
                  budget -> {
                    now.set(cutoff);
                    assertThat(deadline.isExpired()).isFalse();
                    budget.retainUntilAsyncClose(close);
                    return null;
                  }))
          .isInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      Awaitility.await()
          .atMost(1, TimeUnit.SECONDS)
          .untilAsserted(() -> {
            assertThat(retained).hasValue(priorRetained + 1);
            assertThat(close).isNotDone();
          });
    } finally {
      close.complete(null);
    }
    assertThat(retained).hasValue(priorRetained);
  }

  @Test
  void cancellationAfterPoolReturnCannotCancelAReusedConnectionStatement() throws Exception {
    ConnectionProvider delegate = mock();
    var provider = new ControlledConnectionProvider(delegate);
    PreparedStatement statement = mock();
    Connection connection = preparedConnection(statement);
    when(delegate.acquire()).thenReturn(connection);
    when(statement.execute()).thenReturn(true);
    CountDownLatch returned = new CountDownLatch(1), finish = new CountDownLatch(1);
    CountDownLatch cancellationWorkerFinished = new CountDownLatch(1);
    DSLContext dsl = source(provider);
    try (var context = Context.current().withCancellation();
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var caller =
          executor.submit(
              context.wrap(() -> {
                assertThatThrownBy(() ->
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                            CLOCK,
                            Long.MAX_VALUE,
                            budget -> {
                              execute(budget.sql(dsl));
                              // Execute returns only after the scoped provider returned the
                              // connection; cancellation below must happen after that custody
                              // transition, while the operation remains active at finish.
                              returned.countDown();
                              awaitUninterruptibly(finish);
                              return true;
                            },
                            cancellation ->
                                Thread.ofVirtual()
                                    .name("test-original-new-capacity-cancel")
                                    .unstarted(() -> {
                                      try {
                                        cancellation.run();
                                      } finally {
                                        cancellationWorkerFinished.countDown();
                                      }
                                    })))
                    .isInstanceOf(IllegalStateException.class);
              }));
      try {
        assertThat(returned.await(2, TimeUnit.SECONDS)).isTrue();
        context.cancel(null);
        caller.get(2, TimeUnit.SECONDS);
      } finally {
        finish.countDown();
      }
    }
    assertThat(cancellationWorkerFinished.await(2, TimeUnit.SECONDS)).isTrue();
    awaitResourceAndCancellationWorkerCleanup();
    verify(statement, never()).cancel();
    assertThat(provider.retirementAttempted.getCount())
        .as("a returned connection is no longer in cancellation custody")
        .isEqualTo(1);
    assertThat(provider.retired(connection)).isFalse();
  }

  @Test
  void blockedAcquisitionsKeepAllFourSlotsAfterCallerTimeoutAndRejectWithoutQueueing()
      throws Exception {
    ConnectionProvider provider = mock();
    Connection connection = mock();
    int maximum = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    CountDownLatch entered = new CountDownLatch(maximum), release = new CountDownLatch(1);
    when(provider.acquire())
        .thenAnswer(invocation -> {
          entered.countDown();
          awaitUninterruptibly(release);
          return connection;
        });
    DSLContext source = source(provider);
    var callers = new ArrayList<CompletableFuture<Void>>();
    var executor = Executors.newFixedThreadPool(maximum);
    try {
      for (int index = 0; index < maximum; index++)
        callers.add(
            CompletableFuture.runAsync(
                () ->
                    assertThatThrownBy(() ->
                            CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                                CLOCK,
                                CLOCK.millis() + 3000,
                                budget -> execute(budget.sql(source))))
                        .isInstanceOf(IllegalStateException.class),
                executor));
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      for (var caller : callers) assertThat(caller.isDone()).isFalse();
      CompletableFuture.allOf(callers.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
      assertPromptBudgetRefusal(
          executor,
          () ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                  CLOCK, Long.MAX_VALUE, budget -> execute(budget.sql(source))));
      verify(provider, org.mockito.Mockito.times(maximum)).acquire();
      verifyNoInteractions(connection);
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
    // Verified only after every caller is known to have entered acquire().
    verify(provider, timeout(2000).times(maximum)).release(connection);
    awaitResourceAndCancellationWorkerCleanup();
  }

  @Test
  void backgroundSaturationReservesAdmissionCapacityWithoutExceedingCombinedFourSlots()
      throws Exception {
    ConnectionProvider provider = mock();
    Connection connection = mock();
    int backgroundMaximum =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
    int maximum = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    CountDownLatch backgroundEntered = new CountDownLatch(backgroundMaximum);
    CountDownLatch allEntered = new CountDownLatch(maximum);
    CountDownLatch release = new CountDownLatch(1);
    when(provider.acquire())
        .thenAnswer(invocation -> {
          backgroundEntered.countDown();
          allEntered.countDown();
          awaitUninterruptibly(release);
          return connection;
        });
    DSLContext source = source(provider);
    var callers = new ArrayList<CompletableFuture<Void>>();
    var executor = Executors.newFixedThreadPool(maximum);
    try {
      for (int index = 0; index < backgroundMaximum; index++)
        callers.add(
            CompletableFuture.runAsync(
                () ->
                    assertThatThrownBy(() ->
                            CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                                CLOCK,
                                CLOCK.millis() + 1000,
                                budget -> execute(budget.sql(source))))
                        .isInstanceOf(IllegalStateException.class),
                executor));
      assertThat(backgroundEntered.await(2, TimeUnit.SECONDS)).isTrue();
      var refused = new AtomicBoolean();
      assertPromptBudgetRefusal(
          executor,
          () ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                  CLOCK,
                  Long.MAX_VALUE,
                  budget -> {
                    refused.set(true);
                    return true;
                  }));
      assertThat(refused).isFalse();
      boolean admitted =
          CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
              CLOCK, Long.MAX_VALUE, budget -> Boolean.TRUE);
      assertThat(admitted).isTrue();
      for (int index = backgroundMaximum; index < maximum; index++)
        callers.add(
            CompletableFuture.runAsync(
                () ->
                    assertThatThrownBy(() ->
                            CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                                CLOCK,
                                CLOCK.millis() + 1000,
                                budget -> execute(budget.sql(source))))
                        .isInstanceOf(IllegalStateException.class),
                executor));
      assertThat(allEntered.await(2, TimeUnit.SECONDS)).isTrue();
      CompletableFuture.allOf(callers.toArray(CompletableFuture[]::new)).get(2, TimeUnit.SECONDS);
      // Callers timed out, but blocked acquisition still owns all four permits.
      assertPromptBudgetRefusal(
          executor,
          () ->
              CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                  CLOCK, Long.MAX_VALUE, budget -> execute(budget.sql(source))));
      verify(provider, org.mockito.Mockito.times(maximum)).acquire();
      verifyNoInteractions(connection);
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
    // Verified only after every caller is known to have entered acquire().
    verify(provider, timeout(2000).times(maximum)).release(connection);
  }

  private static void assertPromptBudgetRefusal(ExecutorService executor, Runnable extra)
      throws Exception {
    // The holders stay blocked. The independent watchdog is shorter than the five-second
    // operation budget, so an operation that queues and times out cannot satisfy this assertion.
    var refusal =
        executor.submit(() ->
            assertThatThrownBy(extra::run)
                .isInstanceOf(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class));
    try {
      refusal.get(2, TimeUnit.SECONDS);
    } finally {
      refusal.cancel(true);
    }
  }

  @Test
  void callerWaitUsesTheShorterRetainedWallTimeWhileTheWorkerIsBlocked() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CompletableFuture<Void>();
    var cutoff = CLOCK.instant().plusSeconds(4);
    var deadline = testDeadline(() -> 0L).withWallLimit(CLOCK, cutoff);
    Clock steppedClock = mock(Clock.class);
    var waitingThread = new AtomicReference<Thread>();
    var callerSamples = new AtomicInteger();
    when(steppedClock.instant())
        .thenAnswer(ignored -> {
          if (Thread.currentThread() == waitingThread.get()) {
            if (callerSamples.incrementAndGet() == 1) return cutoff.minusSeconds(4);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
          }
          return cutoff.minusMillis(50);
        });
    var result =
        CompletableFuture.runAsync(() -> {
          waitingThread.set(Thread.currentThread());
          assertThatThrownBy(() ->
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                      steppedClock,
                      deadline,
                      budget -> {
                        assertThat(budget.remainingNanos())
                            .isEqualTo(TimeUnit.MILLISECONDS.toNanos(50));
                        entered.countDown();
                        release.join();
                        return "late";
                      }))
              .isInstanceOf(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
        });

    try {
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      result.get(2, TimeUnit.SECONDS);
      assertThat(deadline.isExpired()).isFalse();
      assertThat(release).isNotDone();
      var permits =
          (Semaphore)
              java.util.Objects.requireNonNull(
                  ReflectionTestUtils.getField(
                      CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
      assertThat(permits.availablePermits())
          .isEqualTo(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS - 1);
    } finally {
      release.complete(null);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void postgresTimeoutsResampleTheRetainedWallCutoffAndNeverBindZero(boolean expiresBetweenBinds) {
    var now = new AtomicReference<>(CLOCK.instant());
    Clock steppedClock = mock(Clock.class);
    when(steppedClock.instant()).thenAnswer(ignored -> now.get());
    var cutoff = now.get().plusSeconds(4);
    var deadline = testDeadline(() -> 0L).withWallLimit(steppedClock, cutoff);
    DSLContext transaction = mock();
    when(transaction.fetchSingle(contains("statement_timeout"), anyLong(), anyLong()))
        .thenAnswer(ignored -> {
          now.set(expiresBetweenBinds ? cutoff.minusNanos(500_000L) : cutoff.minusMillis(500));
          return mock(Record.class);
        });
    when(transaction.fetchOptional(
            contains("transaction_timeout"), anyLong(), anyLong(), anyLong()))
        .thenReturn(Optional.of(mock(Record.class)));
    now.set(cutoff.minusMillis(1_000));

    Runnable armPostgresTimeouts =
        () ->
            CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                steppedClock,
                deadline,
                budget -> {
                  budget.boundPostgresReadTransaction(transaction);
                  return null;
                });

    if (expiresBetweenBinds) {
      assertThatThrownBy(armPostgresTimeouts::run)
          .isInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      verify(transaction, never())
          .fetchOptional(contains("transaction_timeout"), anyLong(), anyLong(), anyLong());
    } else {
      armPostgresTimeouts.run();
      verify(transaction)
          .fetchOptional(contains("transaction_timeout"), eq(500L), eq(500L), eq(500L));
    }
    verify(transaction).fetchSingle(contains("statement_timeout"), eq(1_000L), eq(1_000L));
  }

  @Test
  void scopedStatementEntersDriverWithLiveRetainedWallLimit() throws Exception {
    ConnectionProvider provider = mock();
    PreparedStatement statement = mock();
    when(provider.acquire()).thenReturn(preparedConnection(statement));
    when(statement.execute()).thenReturn(true);
    var clock = Clock.fixed(CLOCK.instant(), CLOCK.getZone());
    var deadline = testDeadline(() -> 0L).withWallLimit(clock, clock.instant().plusSeconds(3));
    DSLContext dsl = source(provider);

    boolean executed =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
            clock, deadline, budget -> execute(budget.sql(dsl)));

    assertThat(executed).isTrue();
    verify(statement).setQueryTimeout(3);
    verify(statement).execute();
  }

  @Test
  void scopedStatementRefusesDriverEntryAfterRetainedWallExpiry() throws Exception {
    ConnectionProvider provider = mock();
    PreparedStatement statement = mock();
    when(provider.acquire()).thenReturn(preparedConnection(statement));
    var now = new AtomicReference<>(CLOCK.instant());
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    var cutoff = now.get().plusSeconds(3);
    var deadline = testDeadline(() -> 0L).withWallLimit(clock, cutoff);
    doAnswer(
            ignored -> {
              now.set(cutoff);
              return null;
            })
        .when(statement)
        .setQueryTimeout(anyInt());
    DSLContext dsl = source(provider);

    assertThatThrownBy(() ->
            CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                clock, deadline, budget -> execute(budget.sql(dsl))))
        .isInstanceOf(IllegalStateException.class);

    assertThat(deadline.isExpired()).isFalse();
    awaitResourceAndCancellationWorkerCleanup();
    verify(statement).setQueryTimeout(3);
    verify(statement, never()).execute();
  }

  @Test
  void explicitDeadlineIsOneBudgetAcrossQueriesWithoutGrpcContext() throws Exception {
    ConnectionProvider provider = mock();
    PreparedStatement statement = mock();
    Connection connection = preparedConnection(statement);
    when(provider.acquire()).thenReturn(connection);
    AtomicInteger executions = new AtomicInteger(), queryTimeout = new AtomicInteger();
    AtomicInteger secondTimeout = new AtomicInteger();
    var admittedBudget = new AtomicReference<CanonicalGameplayOriginalNewCapacityExecutionBudget>();
    var remainingAtSecond = new AtomicLong();
    var elapsedMillis = new AtomicLong();
    var wallClock = Clock.fixed(Instant.ofEpochMilli(CLOCK.millis()), CLOCK.getZone());
    long cutoff = wallClock.millis() + 2_000L;
    var deadline = testDeadline(elapsedMillis::get).withWallLimit(wallClock, cutoff);
    doAnswer(
            invocation -> {
              queryTimeout.set(invocation.getArgument(0));
              return null;
            })
        .when(statement)
        .setQueryTimeout(anyInt());
    when(statement.execute())
        .thenAnswer(invocation -> {
          if (executions.incrementAndGet() == 1) {
            elapsedMillis.addAndGet(1500L);
          } else {
            secondTimeout.set(queryTimeout.get());
            remainingAtSecond.set(admittedBudget.get().remainingNanos());
          }
          return true;
        });
    DSLContext dsl = source(provider);
    CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        wallClock,
        deadline,
        budget -> {
          admittedBudget.set(budget);
          var sql = budget.sql(dsl);
          execute(sql);
          return execute(sql);
        });
    assertThat(remainingAtSecond)
        .as("the second query uses the remaining original budget")
        .hasValue(TimeUnit.MILLISECONDS.toNanos(500));
    assertThat(secondTimeout)
        .as("JDBC rounds the remaining 500 ms up to a one-second query timeout")
        .hasValue(1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void secondQueryCannotRenewAnAlreadyConsumedAbsoluteDeadline(boolean exhaustFirstQuery)
      throws Exception {
    ConnectionProvider provider = mock();
    PreparedStatement statement = mock();
    when(provider.acquire()).thenReturn(preparedConnection(statement));
    AtomicInteger executions = new AtomicInteger();
    var elapsedMillis = new AtomicLong();
    var deadline = testDeadline(elapsedMillis::get);
    when(statement.execute())
        .thenAnswer(invocation -> {
          if (executions.incrementAndGet() == 1 && exhaustFirstQuery) {
            elapsedMillis.set(OperationDeadline.MAX_MILLIS + 1L);
          }
          return true;
        });
    DSLContext dsl = source(provider);
    Runnable bothQueries =
        () ->
            CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                CLOCK,
                deadline,
                budget -> {
                  var sql = budget.sql(dsl);
                  execute(sql);
                  return execute(sql);
                });
    if (exhaustFirstQuery) {
      assertThatThrownBy(bothQueries::run)
          .isInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      assertThat(executions).hasValue(1);
    } else {
      bothQueries.run();
      assertThat(executions).hasValue(2);
    }
  }

  @Test
  void expiredExplicitBudgetDoesNotAcquireAndTagRebindingPreservesPrivateConfiguration() {
    ConnectionProvider provider = mock();
    DSLContext original = source(provider);
    DSLContext operation = mock();
    var tags = new CanonicalGameplayTenantGameplayTagRepository(original, "capacity-test", 7);
    var rebound = tags.withCapacityExecutionDsl(operation);
    assertThat(ReflectionTestUtils.getField(rebound, "dsl")).isSameAs(operation);
    assertThat(ReflectionTestUtils.getField(rebound, "workloadNamespace"))
        .isEqualTo("capacity-test");
    assertThat(ReflectionTestUtils.getField(rebound, "allocationVersion")).isEqualTo(7);
    assertThat(ReflectionTestUtils.getField(tags, "dsl")).isSameAs(original);
    assertThatThrownBy(() ->
            CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                CLOCK, CLOCK.millis() - 1, budget -> execute(budget.sql(original))))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(provider, operation);
  }

  @Test
  void blockedAcquisitionExpiresBeforeLateConnectionIsRetired() throws Exception {
    ConnectionProvider provider = mock();
    Connection connection = mock();
    CountDownLatch acquiring = new CountDownLatch(1), returnConnection = new CountDownLatch(1);
    when(provider.acquire())
        .thenAnswer(ignored -> {
          acquiring.countDown();
          awaitUninterruptibly(returnConnection);
          return connection;
        });
    var controlled = new ControlledConnectionProvider(provider);
    DSLContext dsl = source(controlled);
    var captured = new AtomicReference<CanonicalGameplayOriginalNewCapacityExecutionBudget>();
    var deadline = new AtomicLong();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var caller =
          executor.submit(() -> {
            deadline.set(CLOCK.millis() + 2_000);
            assertThatThrownBy(() ->
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                        CLOCK,
                        deadline.get(),
                        budget -> {
                          captured.set(budget);
                          return execute(budget.sql(dsl));
                        }))
                .isInstanceOf(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
          });
      try {
        assertThat(acquiring.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(caller.isDone()).isFalse();
        caller.get(3, TimeUnit.SECONDS);
        assertThat(CLOCK.millis()).isGreaterThanOrEqualTo(deadline.get());
        verify(provider).acquire();
        verify(provider, never()).release(connection);

        returnConnection.countDown();
        verify(provider, timeout(2000)).release(connection);
        Awaitility.await()
            .atMost(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(controlled.retired(connection)).isTrue());
        assertNoOwnedConnections(captured.get());
      } finally {
        returnConnection.countDown();
      }
    }
  }

  @Test
  void cancellationWorkerStartupFailureRetainsOnlyActualOutstandingResources() throws Exception {
    ConnectionProvider provider = mock();
    PreparedStatement statement = mock();
    Connection connection = preparedConnection(statement);
    when(provider.acquire()).thenReturn(connection);
    CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1);
    AtomicReference<CanonicalGameplayOriginalNewCapacityExecutionBudget> captured =
        new AtomicReference<>();
    when(statement.execute())
        .thenAnswer(invocation -> {
          entered.countDown();
          awaitUninterruptibly(finish);
          return true;
        });
    DSLContext dsl = source(provider);
    try (var context = Context.current().withCancellation();
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var caller =
          executor.submit(
              context.wrap(() -> {
                assertThatThrownBy(() ->
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                            CLOCK,
                            Long.MAX_VALUE,
                            budget -> {
                              captured.set(budget);
                              return execute(budget.sql(dsl));
                            },
                            ignored -> {
                              throw new java.util.concurrent.RejectedExecutionException(
                                  "Controlled startup refusal");
                            }))
                    .isInstanceOf(IllegalStateException.class);
              }));
      try {
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        context.cancel(null);
        caller.get(2, TimeUnit.SECONDS);
        verify(statement, never()).cancel();
        verify(provider, never()).release(connection);
        assertThat(ReflectionTestUtils.getField(captured.get(), "cancellationDone"))
            .isEqualTo(true);
        finish.countDown();
        verify(provider, timeout(2000)).release(connection);
        awaitResourceAndCancellationWorkerCleanup();
        assertNoOwnedConnections(captured.get());
        for (int index = 0;
            index
                < 2 * CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
            index++) {
          boolean admitted =
              CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                  CLOCK, Long.MAX_VALUE, budget -> true);
          assertThat(admitted).isTrue();
        }
      } finally {
        finish.countDown();
      }
    }
  }

  @Test
  void exceptionalCallbackDrainsAnAcquiredConnectionBeforeReleasingItsResourcePermit() {
    ConnectionProvider provider = mock();
    Connection connection = mock();
    when(provider.acquire()).thenReturn(connection);
    AtomicReference<CanonicalGameplayOriginalNewCapacityExecutionBudget> captured =
        new AtomicReference<>();
    assertThatThrownBy(() ->
            CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                CLOCK,
                Long.MAX_VALUE,
                budget -> {
                  captured.set(budget);
                  budget.sql(source(provider)).configuration().connectionProvider().acquire();
                  throw new IllegalStateException(
                      "Controlled exception before ordinary provider release");
                }))
        .isInstanceOf(IllegalStateException.class);
    verify(provider).release(connection);
    assertNoOwnedConnections(captured.get());
  }

  @Test
  void absoluteDeadlineStaysFrozenAcrossSqlWorkAndWallClockPassage() throws Exception {
    Clock clock = mock();
    AtomicLong now = new AtomicLong(1_800_000_000_000L);
    var elapsedMillis = new AtomicLong();
    when(clock.millis()).thenAnswer(ignored -> now.get());
    when(clock.instant()).thenAnswer(ignored -> Instant.ofEpochMilli(now.get()));
    long originalDeadline = now.get() + 4000;
    ConnectionProvider provider = mock();
    PreparedStatement statement = mock();
    when(provider.acquire()).thenReturn(preparedConnection(statement));
    when(statement.execute())
        .thenAnswer(ignored -> {
          now.addAndGet(1000);
          elapsedMillis.addAndGet(1000L);
          return true;
        });
    DSLContext dsl = source(provider);

    long retainedDeadline =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
            clock,
            testDeadline(elapsedMillis::get).withWallLimit(clock, originalDeadline),
            budget -> {
              assertThat(budget.absoluteDeadlineMillis()).isEqualTo(originalDeadline);
              execute(budget.sql(dsl));
              assertThat(budget.remainingMillis()).isBetween(1L, 3000L);
              return budget.absoluteDeadlineMillis();
            });

    assertThat(retainedDeadline).isEqualTo(originalDeadline);
    assertThat(now).hasValue(originalDeadline - 3000);
    verify(statement).execute();
  }

  @Test
  void defaultFiveSecondAbsoluteDeadlineDoesNotRenewAfterClockPassage() {
    Clock clock = mock();
    AtomicLong now = new AtomicLong(1_800_000_000_000L);
    var elapsedMillis = new AtomicLong();
    when(clock.millis()).thenAnswer(ignored -> now.get());
    long initial = now.get();

    long retainedDeadline =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
            clock,
            testDeadline(elapsedMillis::get),
            budget -> {
              long deadline = budget.absoluteDeadlineMillis();
              assertThat(budget.operationDeadline().timeRemaining(TimeUnit.MILLISECONDS))
                  .isEqualTo(5_000L);
              now.addAndGet(7_000L);
              assertThat(budget.operationDeadline().timeRemaining(TimeUnit.MILLISECONDS))
                  .isEqualTo(5_000L);
              elapsedMillis.addAndGet(1_000L);
              assertThat(budget.operationDeadline().timeRemaining(TimeUnit.MILLISECONDS))
                  .isEqualTo(4_000L);
              return deadline;
            });

    // Monotonic time elapsed before the wall sample may shorten, never lengthen, the cutoff.
    assertThat(retainedDeadline).isBetween(initial + 1, initial + 5_000L);
  }

  @Test
  void redisCutoffUsesMonotonicElapsedTimeWhenWallClockStaysFixed() {
    Clock clock = mock();
    long fixedWallMillis = 1_800_000_000_000L;
    long capMillis = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_OPERATION_MILLIS;
    long redisNowMillis = 9_000L;
    var elapsedMillis = new AtomicLong();
    when(clock.millis()).thenReturn(fixedWallMillis);
    when(clock.instant()).thenReturn(Instant.ofEpochMilli(fixedWallMillis));
    var deadline =
        testDeadline(elapsedMillis::get).withWallLimit(clock, fixedWallMillis + capMillis);
    elapsedMillis.set(200L);

    long redisCutoff = deadline.toRedisCutoff(clock, () -> redisNowMillis);

    assertThat(clock.instant()).isEqualTo(Instant.ofEpochMilli(fixedWallMillis));
    assertThat(redisCutoff).isEqualTo(redisNowMillis + capMillis - 200L);
  }

  @Test
  void incomingGrpcDeadlineCapsTheFrozenAbsoluteDeadline() throws Exception {
    Clock clock =
        Clock.fixed(java.time.Instant.ofEpochMilli(1_800_000_000_000L), java.time.ZoneOffset.UTC);
    var scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      long retainedDeadline =
          Context.current()
              .withDeadlineAfter(2, TimeUnit.SECONDS, scheduler)
              .call(() ->
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.run(
                      clock, clock.millis() + 4000, budget -> budget.absoluteDeadlineMillis()));
      assertThat(retainedDeadline).isBetween(clock.millis() + 1, clock.millis() + 2000);
    } finally {
      scheduler.shutdownNow();
    }
  }

  private static OperationDeadline testDeadline(java.util.function.LongSupplier elapsedMillis) {
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return TimeUnit.MILLISECONDS.toNanos(elapsedMillis.getAsLong());
          }
        };
    return ReflectionTestUtils.invokeMethod(OperationDeadline.class, "testing", ticker);
  }

  private static void assertNoOwnedConnections(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    Object monitor =
        java.util.Objects.requireNonNull(ReflectionTestUtils.getField(budget, "resources"));
    synchronized (monitor) {
      assertThat((java.util.Map<?, ?>) ReflectionTestUtils.getField(budget, "connections"))
          .isEmpty();
      assertThat((AtomicInteger) ReflectionTestUtils.getField(budget, "outstandingConnections"))
          .hasValue(0);
    }
  }

  /** A controlled JDBC answer, without invoking a resource-creating method during stubbing. */
  private static Connection preparedConnection(PreparedStatement statement) {
    return mock(
        Connection.class,
        invocation -> {
          if (invocation.getMethod().getName().equals("prepareStatement")) {
            assertThat(invocation.getArgument(0, String.class)).isEqualTo("controlled");
            return statement;
          }
          return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
        });
  }

  private static DSLContext source(ConnectionProvider provider) {
    ConnectionProvider scoped =
        provider instanceof CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer
            ? provider
            : new ControlledConnectionProvider(provider);
    return DSL.using(new DefaultConfiguration().set(SQLDialect.POSTGRES).set(scoped));
  }

  private static Semaphore operationPermits() {
    return (Semaphore)
        java.util.Objects.requireNonNull(
            ReflectionTestUtils.getField(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
  }

  private static final class ControlledConnectionProvider
      implements ConnectionProvider,
          CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer {
    private final ConnectionProvider delegate;
    private final java.util.Set<Connection> retired =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final CountDownLatch retirementAttempted = new CountDownLatch(1);
    private volatile boolean failRetirement;

    private ControlledConnectionProvider(ConnectionProvider delegate) {
      this.delegate = delegate;
    }

    @Override
    public Connection acquire() {
      return delegate.acquire();
    }

    @Override
    public void release(Connection connection) {
      delegate.release(connection);
    }

    @Override
    public synchronized void retire(Connection connection) throws java.sql.SQLException {
      retirementAttempted.countDown();
      if (failRetirement) throw new java.sql.SQLException("controlled retirement uncertainty");
      retired.add(connection);
    }

    private synchronized boolean retired(Connection connection) {
      return retired.contains(connection);
    }
  }

  private static boolean execute(DSLContext sql) {
    return sql.connectionResult(connection -> {
      try (var statement = connection.prepareStatement("controlled")) {
        return statement.execute();
      }
    });
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    boolean interrupted = false;
    for (; ; ) {
      try {
        latch.await();
        break;
      } catch (InterruptedException ignored) {
        interrupted = true;
      }
    }
    if (interrupted) Thread.currentThread().interrupt();
  }

  private record WatchdogCaller(CompletableFuture<Void> result, Runnable release)
      implements AutoCloseable {

    @Override
    public void close() throws Exception {
      release.run();
      // Await termination after releasing the fixture. The watchdog owns the assertion
      // outcome; this join ignores that outcome without ignoring a cleanup timeout.
      result.handle((ignored, failure) -> null).get(2, TimeUnit.SECONDS);
    }
  }
}
