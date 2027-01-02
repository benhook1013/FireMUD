package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** Controlled command transport only; mock carriers do not qualify admission or source custody. */
class CanonicalGameplayOriginalNewCapacityExecutionRedisCommandTest {
  private static final long REDIS_TIME_MILLIS = 1_700_000_000_123L;

  @Test
  void unboundedCallerDeadlineStillUsesOneFiniteOperationBudget() throws Exception {
    var fixture = new Fixture();
    var clock = mock(Clock.class);
    var elapsedMillis = new AtomicLong();
    when(clock.millis()).thenReturn(fixture.deadline - 100);
    when(clock.instant()).thenReturn(Instant.ofEpochMilli(fixture.deadline - 100));
    when(fixture.redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(fixture.connection);
    fixture.completeWhoami(() -> elapsedMillis.addAndGet(30));
    fixture.completeScriptLoad(() -> elapsedMillis.addAndGet(50));
    fixture.completeTime(() -> elapsedMillis.addAndGet(20));
    fixture.completeEvaluation();
    var owner =
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
            fixture.redis, fixture.catalog, clock, mock());
    assertThat(
            owner.closeCapacityExecutionOnce(
                fixture.execution,
                fixture.candidate,
                fixture.assignment,
                testDeadline(elapsedMillis)))
        .isEqualTo(4);
    assertThat(fixture.evaluationDeadlineMillis).hasValue(REDIS_TIME_MILLIS + 4_900L);
    verify(fixture.whoami)
        .get(
            org.mockito.ArgumentMatchers.longThat(value -> value > 0 && value <= 5000),
            eq(TimeUnit.MILLISECONDS));
    verify(fixture.evaluation)
        .get(
            org.mockito.ArgumentMatchers.longThat(value -> value > 0 && value <= 4900),
            eq(TimeUnit.MILLISECONDS));
  }

  @Test
  void fenceUsesTheEarlierCallerOrOperationDeadlineOnTheWire() throws Exception {
    for (long callerBudget : new long[] {2_000L, 30_000L}) {
      var fixture = new Fixture();
      var clock = mock(Clock.class);
      long start = fixture.deadline - 5_000L;
      var elapsedMillis = new AtomicLong();
      when(clock.millis()).thenReturn(start);
      when(clock.instant()).thenReturn(Instant.ofEpochMilli(start));
      when(fixture.redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(fixture.connection);
      fixture.completeWhoami(() -> elapsedMillis.addAndGet(30));
      fixture.completeScriptLoad(() -> elapsedMillis.addAndGet(50));
      var sampledTime = new java.util.concurrent.atomic.AtomicBoolean();
      fixture.completeTime(() -> sampledTime.set(true));
      when(fixture.evaluation.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
          .thenReturn(
              CanonicalGameplayOriginalNewFinalAdmissionRedisOwner
                  .CAPACITY_EXECUTION_FENCED_INDETERMINATE);
      var owner =
          new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
              fixture.redis, fixture.catalog, clock, mock());
      UUID dispatchId = UUID.randomUUID();

      assertThat(
              owner.fenceCapacityExecutionOnce(
                  fixture.execution,
                  fixture.candidate,
                  fixture.assignment,
                  dispatchId,
                  testDeadline(elapsedMillis).withWallLimit(clock, start + callerBudget),
                  () -> {
                    assertThat(sampledTime).isTrue();
                    assertThat(fixture.evaluationSubmissions).hasValue(0);
                    elapsedMillis.addAndGet(10L);
                  }))
          .isEqualTo(
              CanonicalGameplayOriginalNewFinalAdmissionRedisOwner
                  .CAPACITY_EXECUTION_FENCED_INDETERMINATE);
      assertThat(fixture.evaluationAction).hasValue("FENCE");
      assertThat(fixture.evaluationPayload).hasValue(dispatchId.toString());

      long expectedBudget = Math.min(callerBudget, 5_000L);
      assertThat(fixture.evaluationSubmissions).hasValue(1);
      assertThat(fixture.evaluationDeadlineMillis)
          .hasValue(REDIS_TIME_MILLIS + expectedBudget - 80L);
      verify(fixture.evaluation)
          .get(
              org.mockito.ArgumentMatchers.longThat(
                  value -> value > 0 && value <= expectedBudget - 90),
              eq(TimeUnit.MILLISECONDS));
    }
  }

  @Test
  void unscopedCloseUsesOneAbsoluteDeadlineForEveryCommand() throws Exception {
    var fixture = new Fixture();
    var clock = mock(Clock.class);
    var elapsedMillis = new AtomicLong();
    when(clock.millis()).thenReturn(fixture.deadline - 2_000);
    when(clock.instant()).thenReturn(Instant.ofEpochMilli(fixture.deadline - 2_000));
    when(fixture.redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(fixture.connection);
    fixture.completeWhoami(() -> elapsedMillis.addAndGet(600));
    fixture.completeScriptLoad(() -> elapsedMillis.addAndGet(1_000));
    fixture.completeEvaluation();
    var owner =
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
            fixture.redis, fixture.catalog, clock, mock());
    assertThat(
            owner.closeCapacityExecutionOnce(
                fixture.execution,
                fixture.candidate,
                fixture.assignment,
                testDeadline(elapsedMillis).withWallLimit(clock, fixture.deadline)))
        .isEqualTo(4);
    assertThat(fixture.evaluationDeadlineMillis).hasValue(REDIS_TIME_MILLIS + 400L);
    verify(fixture.whoami)
        .get(
            org.mockito.ArgumentMatchers.longThat(value -> value > 0 && value <= 2_000),
            eq(TimeUnit.MILLISECONDS));
    verify(fixture.scriptLoad)
        .get(
            org.mockito.ArgumentMatchers.longThat(value -> value > 0 && value <= 1_400),
            eq(TimeUnit.MILLISECONDS));
    verify(fixture.evaluation)
        .get(
            org.mockito.ArgumentMatchers.longThat(value -> value > 0 && value <= 400),
            eq(TimeUnit.MILLISECONDS));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  @org.junit.jupiter.api.Timeout(10)
  void defaultOwnerBoundsSlowConnectAndDisposesLateConnectionWithoutCommands(boolean deadlineDriven)
      throws Exception {
    var fixture = new Fixture();
    var contextRef = new AtomicReference<io.grpc.Context.CancellableContext>();
    var entered = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var disposed = new java.util.concurrent.CountDownLatch(1);
    when(fixture.redis.connect(ByteArrayCodec.INSTANCE))
        .thenAnswer(ignored -> {
          entered.countDown();
          // The deadline-driven case leaves the context uncancelled; only its deadline expires.
          if (!deadlineDriven) {
            contextRef.get().cancel(new TimeoutException("controlled connect-phase expiry"));
          }
          while (release.getCount() != 0) {
            try {
              release.await();
            } catch (InterruptedException cancelled) {
              /* physical connect ignores cancellation */
            }
          }
          return fixture.connection;
        });
    when(fixture.connection.closeAsync())
        .thenAnswer(ignored -> {
          disposed.countDown();
          return CompletableFuture.completedFuture(null);
        });
    int priorOperations = operationPermits().availablePermits();
    var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    try (var context =
        io.grpc.Context.current()
            .withDeadlineAfter(deadlineDriven ? 1_500 : 5_000, TimeUnit.MILLISECONDS, timer)) {
      contextRef.set(context);
      var caller =
          CompletableFuture.runAsync(() -> {
            var previous = context.attach();
            try {
              assertThatThrownBy(() ->
                      new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                              fixture.redis, fixture.catalog, Clock.systemUTC(), mock())
                          .closeCapacityExecutionOnce(
                              fixture.execution,
                              fixture.candidate,
                              fixture.assignment,
                              fixture.deadline))
                  .isInstanceOf(IllegalStateException.class);
            } finally {
              context.detach(previous);
            }
          });
      try {
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        caller.get(2, TimeUnit.SECONDS);
        assertThat(release.getCount()).isEqualTo(1);
        verifyNoInteractions(fixture.whoami, fixture.scriptLoad, fixture.evaluation);
      } finally {
        release.countDown();
        caller.get(2, TimeUnit.SECONDS);
      }
      assertThat(disposed.await(2, TimeUnit.SECONDS)).isTrue();
      awaitOperationPermits(priorOperations);
      verify(fixture.connection, never()).async();
      verify(fixture.connection, never()).close();
    } finally {
      release.countDown();
      timer.shutdownNow();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  @org.junit.jupiter.api.Timeout(10)
  void defaultOwnerBoundsCloseWithoutReturningSuccessAfterUnknownDisposal(boolean deadlineDriven)
      throws Exception {
    var fixture = new Fixture();
    fixture.completeWhoami(() -> {});
    fixture.completeScriptLoad(() -> {});
    fixture.completeEvaluation();
    when(fixture.redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(fixture.connection);
    var waitingForClose = new CountDownLatch(1);
    var close =
        new CompletableFuture<Void>() {
          @Override
          public Void get(long timeout, TimeUnit unit)
              throws InterruptedException, ExecutionException, TimeoutException {
            waitingForClose.countDown();
            return super.get(timeout, unit);
          }
        };
    when(fixture.connection.closeAsync()).thenReturn(close);
    int priorOperations = operationPermits().availablePermits();
    var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    try (var context =
        io.grpc.Context.current()
            .withDeadlineAfter(deadlineDriven ? 1_500 : 5_000, TimeUnit.MILLISECONDS, timer)) {
      var caller =
          CompletableFuture.runAsync(() -> {
            var previous = context.attach();
            try {
              assertThatThrownBy(() ->
                      new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                              fixture.redis, fixture.catalog, Clock.systemUTC(), mock())
                          .closeCapacityExecutionOnce(
                              fixture.execution,
                              fixture.candidate,
                              fixture.assignment,
                              fixture.deadline))
                  .isInstanceOf(IllegalStateException.class);
            } finally {
              context.detach(previous);
            }
          });
      try {
        assertThat(waitingForClose.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(fixture.evaluationSubmissions).hasValue(1);
        assertThat(close).isNotDone();
        // A deadline-driven caller may already have failed by the time this thread resumes.
        if (!deadlineDriven) {
          assertThat(caller).isNotDone();
          context.cancel(new TimeoutException("controlled close-phase expiry"));
        }
        caller.get(2, TimeUnit.SECONDS);
        assertThat(close).isNotDone();
        // Pending disposal still holds the operation permit after the caller has failed.
        assertThat(operationPermits().availablePermits()).isEqualTo(priorOperations - 1);
        verify(fixture.connection, never()).close();
      } finally {
        close.complete(null);
        caller.get(2, TimeUnit.SECONDS);
      }
      awaitOperationPermits(priorOperations);
    } finally {
      close.complete(null);
      timer.shutdownNow();
    }
  }

  @Test
  void scopedCloseUsesShrinkingCommandWaitsAndHandsDisposalToItsBudget() throws Exception {
    var fixture = new Fixture();
    AtomicLong remaining = new AtomicLong(500);
    var close = new CompletableFuture<Void>();
    var trackedClose = new AtomicReference<CompletableFuture<Void>>();
    when(fixture.connection.closeAsync()).thenReturn(close);
    fixture.completeWhoami(() -> remaining.set(300));
    fixture.completeScriptLoad(() -> remaining.set(100));
    fixture.completeEvaluation();

    assertThat(
            fixture
                .scoped(remaining::get, trackedClose::set)
                .closeCapacityExecutionOnce(
                    fixture.execution, fixture.candidate, fixture.assignment, fixture.deadline))
        .isEqualTo(4);

    verify(fixture.whoami).get(500, TimeUnit.MILLISECONDS);
    verify(fixture.scriptLoad).get(300, TimeUnit.MILLISECONDS);
    verify(fixture.time).get(100, TimeUnit.MILLISECONDS);
    verify(fixture.evaluation).get(100, TimeUnit.MILLISECONDS);
    verifyNoInteractions(fixture.redis);
    verify(fixture.connection).closeAsync();
    verify(fixture.connection, never()).close();
    assertThat(trackedClose.get()).isSameAs(close);
  }

  @Test
  void timeTimeoutDisposesConnectionWithoutSubmittingMutation() throws Exception {
    var fixture = new Fixture();
    fixture.completeWhoami(() -> {});
    fixture.completeScriptLoad(() -> {});
    var close = new CompletableFuture<Void>();
    var trackedClose = new AtomicReference<CompletableFuture<Void>>();
    when(fixture.connection.closeAsync()).thenReturn(close);
    when(fixture.time.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenThrow(new TimeoutException());

    assertThatThrownBy(() ->
            fixture
                .scoped(() -> 500L, trackedClose::set)
                .closeCapacityExecutionOnce(
                    fixture.execution, fixture.candidate, fixture.assignment, fixture.deadline))
        .isInstanceOf(IllegalStateException.class);

    assertThat(fixture.timeSubmissions).hasValue(1);
    assertThat(fixture.evaluationSubmissions).hasValue(0);
    verify(fixture.connection).closeAsync();
    verify(fixture.connection, never()).close();
    assertThat(trackedClose.get()).isSameAs(close);
  }

  @Test
  void expiryAfterSuccessfulTimeReplyDisposesConnectionWithoutSubmittingMutation()
      throws Exception {
    var fixture = new Fixture();
    fixture.completeWhoami(() -> {});
    fixture.completeScriptLoad(() -> {});
    AtomicLong remaining = new AtomicLong(500);
    fixture.completeTime(() -> remaining.set(0));
    var close = new CompletableFuture<Void>();
    var trackedClose = new AtomicReference<CompletableFuture<Void>>();
    when(fixture.connection.closeAsync()).thenReturn(close);

    assertThatThrownBy(() ->
            fixture
                .scoped(remaining::get, trackedClose::set)
                .closeCapacityExecutionOnce(
                    fixture.execution, fixture.candidate, fixture.assignment, fixture.deadline))
        .isInstanceOf(IllegalStateException.class);

    assertThat(remaining).hasValue(0);
    assertThat(fixture.timeSubmissions).hasValue(1);
    assertThat(fixture.evaluationSubmissions).hasValue(0);
    assertThat(fixture.scriptSubmissions).hasValue(1);
    verify(fixture.connection).closeAsync();
    verify(fixture.connection, never()).close();
    assertThat(trackedClose.get()).isSameAs(close);
  }

  @Test
  void expiryAfterPrincipalCheckPreventsScriptSubmission() throws Exception {
    var fixture = new Fixture();
    AtomicLong remaining = new AtomicLong(500);
    fixture.completeWhoami(() -> remaining.set(0));

    assertThatThrownBy(() ->
            fixture
                .scoped(remaining::get)
                .closeCapacityExecutionOnce(
                    fixture.execution, fixture.candidate, fixture.assignment, fixture.deadline))
        .isInstanceOf(IllegalStateException.class);

    verifyNoInteractions(fixture.scriptLoad, fixture.time, fixture.evaluation);
    assertThat(fixture.timeSubmissions).hasValue(0);
    assertThat(fixture.scriptSubmissions).hasValue(0);
    assertThat(fixture.evaluationSubmissions).hasValue(0);
    verify(fixture.connection).closeAsync();
    verifyNoInteractions(fixture.redis);
  }

  @Test
  void expiryAfterScriptLoadPreventsMutatingEvaluationSubmission() throws Exception {
    var fixture = new Fixture();
    AtomicLong remaining = new AtomicLong(500);
    fixture.completeWhoami(() -> {});
    fixture.completeScriptLoad(() -> remaining.set(0));

    assertThatThrownBy(() ->
            fixture
                .scoped(remaining::get)
                .closeCapacityExecutionOnce(
                    fixture.execution, fixture.candidate, fixture.assignment, fixture.deadline))
        .isInstanceOf(IllegalStateException.class);

    assertThat(fixture.scriptSubmissions).hasValue(1);
    assertThat(fixture.evaluationSubmissions).hasValue(0);
    verifyNoInteractions(fixture.time, fixture.evaluation, fixture.redis);
    assertThat(fixture.timeSubmissions).hasValue(0);
    verify(fixture.connection).closeAsync();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void finalAdmissionRefusalKeepsRedisDetailsOutOfLogsAndCaller(boolean failedCommand)
      throws Exception {
    var fixture = new Fixture();
    if (failedCommand) {
      fixture.completeWhoami(() -> {});
      fixture.completeScriptLoad(() -> {});
      when(fixture.evaluation.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
          .thenThrow(
              new ExecutionException(
                  "key=session:game:private", new IllegalArgumentException("value=private")));
    } else {
      when(fixture.whoami.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
          .thenReturn("private-principal");
    }
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(
                CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.class);
    var events =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    try {
      var refusal =
          assertThrows(
              IllegalStateException.class,
              () ->
                  fixture
                      .scoped(() -> 500L)
                      .closeCapacityExecutionOnce(
                          fixture.execution,
                          fixture.candidate,
                          fixture.assignment,
                          fixture.deadline));
      String message = "Original NEW final admission Redis readback is unavailable";
      assertThat(refusal).hasMessage(message).hasNoCause();
      assertThat(refusal.getSuppressed()).isEmpty();
      assertThat(events.list).hasSize(1);
      var event = events.list.getFirst();
      assertThat(event.getThrowableProxy()).isNull();
      if (failedCommand) {
        assertThat(event.getArgumentArray())
            .containsExactly(message, "ExecutionException", "IllegalArgumentException");
        assertThat(event.getFormattedMessage())
            .isEqualTo(message + ": ExecutionException caused by IllegalArgumentException");
      } else {
        assertThat(event.getArgumentArray()).hasSize(2).startsWith(message);
        assertThat(event.getFormattedMessage())
            .matches(message + ": refused at requirePrincipal:[0-9]+");
      }
    } finally {
      logger.detachAppender(events);
      events.stop();
    }
  }

  @Test
  void timedOutEvaluationIsIndeterminateAndClosesAsynchronouslyWithoutResubmission()
      throws Exception {
    var fixture = new Fixture();
    fixture.completeWhoami(() -> {});
    fixture.completeScriptLoad(() -> {});
    when(fixture.evaluation.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
        .thenThrow(new TimeoutException("Controlled lost write reply"));

    assertThatThrownBy(() ->
            fixture
                .scoped(() -> 100)
                .closeCapacityExecutionOnce(
                    fixture.execution, fixture.candidate, fixture.assignment, fixture.deadline))
        .isInstanceOf(IllegalStateException.class);

    assertThat(fixture.evaluationSubmissions).hasValue(1);
    verify(fixture.evaluation).get(100, TimeUnit.MILLISECONDS);
    verify(fixture.connection).closeAsync();
    verify(fixture.connection, never()).close();
    verifyNoInteractions(fixture.redis);
  }

  @Test
  void unscopedCloseCapsWaitsAtFiveSecondsAndUsesBoundedAsyncCleanup() throws Exception {
    var fixture = new Fixture();
    fixture.completeWhoami(() -> {});
    fixture.completeScriptLoad(() -> {});
    fixture.completeEvaluation();
    when(fixture.redis.connect(ByteArrayCodec.INSTANCE)).thenReturn(fixture.connection);

    assertThat(
            new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                    fixture.redis,
                    fixture.catalog,
                    Clock.fixed(java.time.Instant.now(), java.time.ZoneOffset.UTC),
                    mock())
                .closeCapacityExecutionOnce(
                    fixture.execution, fixture.candidate, fixture.assignment))
        .isEqualTo(4);

    verify(fixture.redis).connect(ByteArrayCodec.INSTANCE);
    verify(fixture.whoami)
        .get(
            org.mockito.ArgumentMatchers.longThat(value -> value > 0 && value <= 5000),
            eq(TimeUnit.MILLISECONDS));
    verify(fixture.scriptLoad)
        .get(
            org.mockito.ArgumentMatchers.longThat(value -> value > 0 && value <= 5000),
            eq(TimeUnit.MILLISECONDS));
    verify(fixture.evaluation)
        .get(
            org.mockito.ArgumentMatchers.longThat(value -> value > 0 && value <= 5000),
            eq(TimeUnit.MILLISECONDS));
    verify(fixture.connection).closeAsync();
    verify(fixture.connection, never()).close();
  }

  private static OperationDeadline testDeadline(AtomicLong elapsedMillis) {
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return TimeUnit.MILLISECONDS.toNanos(elapsedMillis.get());
          }
        };
    return ReflectionTestUtils.invokeMethod(OperationDeadline.class, "testing", ticker);
  }

  private static java.util.concurrent.Semaphore operationPermits() {
    return (java.util.concurrent.Semaphore)
        java.util.Objects.requireNonNull(
            org.springframework.test.util.ReflectionTestUtils.getField(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
  }

  /** The resource worker returns its permit only after physical disposal has finished. */
  private static void awaitOperationPermits(int expected) {
    org.awaitility.Awaitility.await()
        .atMost(2, TimeUnit.SECONDS)
        .until(() -> operationPermits().availablePermits() == expected);
  }

  private static final class Fixture {
    final RedisClient redis = mock();
    final StatefulRedisConnection<byte[], byte[]> connection = mock();
    final RedisFuture<String> whoami = mock();
    final RedisFuture<String> scriptLoad = mock();
    final RedisFuture<List<byte[]>> time = mock();
    final RedisFuture<Long> evaluation = mock();
    final AtomicLong timeSubmissions = new AtomicLong();
    final AtomicLong scriptSubmissions = new AtomicLong();
    final AtomicLong evaluationSubmissions = new AtomicLong();
    final AtomicLong evaluationDeadlineMillis = new AtomicLong();
    final java.util.concurrent.atomic.AtomicReference<String> evaluationAction =
        new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.concurrent.atomic.AtomicReference<String> evaluationPayload =
        new java.util.concurrent.atomic.AtomicReference<>();
    final CanonicalGameplayOriginalNewCandidate candidate = mock();
    final OriginalNewCapacityExecution execution = mock();
    final CanonicalGameplayTenantGameplayTagRepository.Assignment assignment = mock();
    final RedisScriptCatalog catalog =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution()));
    final long deadline = System.currentTimeMillis() + 5000;
    String loadedSha;

    @SuppressWarnings("unchecked")
    Fixture() throws Exception {
      var request = CapacityAdmissionTestFixture.playerRequest();
      var player = (TenantCapacityAdmission.PlayerContext) request.context();
      UUID tenant = request.identity().tenantId();
      UUID transitionId = request.identity().admissionId();
      var binding =
          new CanonicalGameplayBindingIdentity(
              player.accountId(),
              tenant,
              player.playableStateNamespaceId(),
              player.characterId(),
              "SHARED",
              player.gameInstanceId(),
              1,
              player.sessionId().toString(),
              UUID.randomUUID(),
              BigInteger.ONE,
              "firemud-account-service",
              BigInteger.ONE,
              BigInteger.ONE,
              BigInteger.ONE,
              BigInteger.ONE);
      byte[] candidateBytes = "controlled-candidate".getBytes(StandardCharsets.US_ASCII);
      byte[] executionBytes = "controlled-execution".getBytes(StandardCharsets.US_ASCII);
      when(candidate.bindingIdentity()).thenReturn(binding);
      when(candidate.bindingDecisionId()).thenReturn(transitionId);
      when(candidate.transition())
          .thenReturn(
              new CanonicalGameplayOriginalNewCandidate.TransitionSource(
                  transitionId,
                  binding.bindingRef(),
                  BigInteger.ONE,
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  UUID.randomUUID()));
      when(candidate.canonicalBytes()).thenAnswer(ignored -> candidateBytes.clone());
      when(assignment.isBindingTransition()).thenReturn(true);
      when(assignment.transitionId()).thenReturn(transitionId);
      when(assignment.tenantId()).thenReturn(tenant);
      when(assignment.accountId()).thenReturn(binding.accountId());
      when(assignment.playableStateNamespaceId()).thenReturn(binding.playableStateNamespaceId());
      when(assignment.characterId()).thenReturn(binding.characterId());
      when(assignment.gameInstanceId()).thenReturn(binding.gameInstanceId());
      when(assignment.sessionId()).thenReturn(binding.sessionId());
      when(assignment.bindingRef()).thenReturn(binding.bindingRef());
      when(assignment.tenantGameplayTag()).thenReturn("g1-0123456789abcdef0123456789abcdef");
      when(execution.request()).thenReturn(request);
      when(execution.canonicalBytes()).thenAnswer(ignored -> executionBytes.clone());
      when(execution.digest())
          .thenReturn(CanonicalGameplayIssuerMemberV2Codec.sha256(executionBytes));
      when(execution.candidateDigest())
          .thenReturn(CanonicalGameplayIssuerMemberV2Codec.sha256(candidateBytes));
      when(execution.transitionId()).thenReturn(transitionId);
      RedisAsyncCommands<byte[], byte[]> commands =
          mock(
              RedisAsyncCommands.class,
              invocation -> {
                return switch (invocation.getMethod().getName()) {
                  case "aclWhoami" -> whoami;
                  case "time" -> {
                    timeSubmissions.incrementAndGet();
                    yield time;
                  }
                  case "scriptLoad" -> {
                    scriptSubmissions.incrementAndGet();
                    loadedSha =
                        HexFormat.of()
                            .formatHex(
                                MessageDigest.getInstance("SHA-1")
                                    .digest(invocation.getArgument(0, byte[].class)));
                    yield scriptLoad;
                  }
                  case "evalsha" -> {
                    evaluationSubmissions.incrementAndGet();
                    var arguments = (byte[][]) invocation.getRawArguments()[3];
                    evaluationDeadlineMillis.set(
                        Long.parseLong(new String(arguments[14], StandardCharsets.US_ASCII)));
                    evaluationPayload.set(new String(arguments[15], StandardCharsets.US_ASCII));
                    evaluationAction.set(new String(arguments[17], StandardCharsets.US_ASCII));
                    yield evaluation;
                  }
                  default -> org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
                };
              });
      when(connection.isOpen()).thenReturn(true);
      when(connection.getOptions())
          .thenReturn(io.lettuce.core.ClientOptions.builder().autoReconnect(false).build());
      when(connection.async()).thenReturn(commands);
      when(connection.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
      completeTime(() -> {});
    }

    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner scoped(LongSupplier remaining) {
      return scoped(remaining, CompletableFuture::join);
    }

    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner scoped(
        LongSupplier remaining, Consumer<CompletableFuture<Void>> close) {
      return new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
          redis, catalog, Clock.systemUTC(), mock(), () -> connection, remaining, close);
    }

    void completeWhoami(Runnable completion) throws Exception {
      when(whoami.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
          .thenAnswer(ignored -> {
            completion.run();
            return "gamesession_coord_app";
          });
    }

    void completeScriptLoad(Runnable completion) throws Exception {
      when(scriptLoad.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
          .thenAnswer(ignored -> {
            completion.run();
            return loadedSha;
          });
    }

    void completeTime(Runnable completion) throws Exception {
      when(time.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
          .thenAnswer(ignored -> {
            completion.run();
            return List.of(
                "1700000000".getBytes(StandardCharsets.US_ASCII),
                "123456".getBytes(StandardCharsets.US_ASCII));
          });
    }

    void completeEvaluation() throws Exception {
      when(evaluation.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(4L);
    }
  }
}
