package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountInitialBarrierRedisScriptContribution;
import org.jooq.ConnectionProvider;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class CanonicalGameplayAccountInitialBarrierRedisOwnerTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  @Test
  void budgetedTargetReadReturnsAtDeadlineAndRetiresLateJdbcBorrow() throws Exception {
    var provider = mock(ConnectionProvider.class);
    var retirer = mock(CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer.class);
    Connection late = mock(Connection.class);
    var borrowEntered = new CountDownLatch(1);
    var allowBorrow = new CountDownLatch(1);
    when(provider.acquire())
        .thenAnswer(ignored -> {
          borrowEntered.countDown();
          if (!allowBorrow.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Controlled JDBC borrow was not released");
          }
          return late;
        });
    RedisClient redis = mock(RedisClient.class);
    Clock clock = Clock.systemUTC();
    var repository =
        spy(
            new CanonicalGameplayAccountInitialBarrierInitializerRepository(
                DSL.using(
                    new DefaultConfiguration()
                        .set(new RetiringConnectionProvider(provider, retirer)))));
    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis,
            mock(RedisScriptCatalog.class),
            repository,
            mock(CanonicalGameplayTenantGameplayTagRepository.class),
            mock(CanonicalGameplayProtectedIncarnationReceiver.class));
    Semaphore permits =
        (Semaphore)
            Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int maximum = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS;
    var originalDeadline = new java.util.concurrent.atomic.AtomicReference<OperationDeadline>();
    doAnswer(
            call -> {
              CanonicalGameplayOriginalNewCapacityExecutionBudget budget = call.getArgument(0);
              assertThat(budget.deadline()).isSameAs(originalDeadline.get());
              return call.callRealMethod();
            })
        .when(repository)
        .forBudget(any());
    var result =
        CompletableFuture.supplyAsync(() -> {
          UUID accountId = UUID.randomUUID();
          UUID tenantId = UUID.randomUUID();
          UUID namespaceId = UUID.randomUUID();
          var deadline =
              OperationDeadline.start(clock, Long.MAX_VALUE)
                  .withLimit(Deadline.after(1, TimeUnit.SECONDS));
          originalDeadline.set(deadline);
          return owner.verifyCurrentOpenForTarget(
              accountId, tenantId, namespaceId, clock, deadline);
        });
    try {
      assertThat(borrowEntered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
          .hasCauseInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      assertThat(permits.availablePermits()).isEqualTo(maximum - 1);
      verifyNoInteractions(late, redis);
    } finally {
      allowBorrow.countDown();
    }
    verify(provider, timeout(2_000)).release(late);
    var order = inOrder(provider, retirer);
    order.verify(provider).acquire();
    order.verify(retirer).retire(late);
    order.verify(provider).release(late);
    verifyNoInteractions(late, redis);
    boolean recoveredAllPermits = permits.tryAcquire(maximum, 2, TimeUnit.SECONDS);
    try {
      assertThat(recoveredAllPermits).isTrue();
      assertThat(permits.availablePermits()).isZero();
    } finally {
      if (recoveredAllPermits) permits.release(maximum);
    }
  }

  @Test
  void budgetedTargetReadRefusesSpringTransactionBeforeBorrowingJdbc() {
    var provider = mock(ConnectionProvider.class);
    RedisClient redis = mock(RedisClient.class);
    var owner = ownerWithConnectionProvider(provider, redis);
    Clock clock = Clock.systemUTC();
    TransactionSynchronizationManager.initSynchronization();
    try {
      assertThatThrownBy(() ->
              owner.verifyCurrentOpenForTarget(
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  clock,
                  OperationDeadline.start(clock, Long.MAX_VALUE)))
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
    verifyNoInteractions(provider, redis);
  }

  @Test
  void budgetedTargetReadChecksPhysicalAutoCommitBeforeReadingSource() throws Exception {
    var provider = mock(ConnectionProvider.class);
    Connection transaction = mock(Connection.class);
    when(provider.acquire()).thenReturn(transaction);
    when(transaction.getAutoCommit()).thenReturn(false);
    RedisClient redis = mock(RedisClient.class);
    var owner = ownerWithConnectionProvider(provider, redis);
    Clock clock = Clock.systemUTC();

    assertThat(
            owner.verifyCurrentOpenForTarget(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                clock,
                OperationDeadline.start(clock, Long.MAX_VALUE)))
        .isEqualTo(
            new CanonicalGameplayAccountInitialOpenProof.Refused(
                CanonicalGameplayAccountInitialOpenProof.Reason.SOURCE_CONTROL_UNAVAILABLE));
    verify(provider).acquire();
    verify(transaction).getAutoCommit();
    verify(provider).release(transaction);
    verifyNoMoreInteractions(transaction);
    verifyNoInteractions(redis);
  }

  private static CanonicalGameplayAccountInitialBarrierRedisOwner ownerWithConnectionProvider(
      ConnectionProvider provider, RedisClient redis) {
    return new CanonicalGameplayAccountInitialBarrierRedisOwner(
        redis,
        mock(RedisScriptCatalog.class),
        new CanonicalGameplayAccountInitialBarrierInitializerRepository(
            DSL.using(new DefaultConfiguration().set(provider))),
        mock(CanonicalGameplayTenantGameplayTagRepository.class),
        mock(CanonicalGameplayProtectedIncarnationReceiver.class));
  }

  private record RetiringConnectionProvider(
      ConnectionProvider connections,
      CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer retirer)
      implements ConnectionProvider,
          CanonicalGameplayOriginalNewCapacityExecutionBudget.ConnectionRetirer {
    @Override
    public Connection acquire() {
      return connections.acquire();
    }

    @Override
    public void release(Connection connection) {
      connections.release(connection);
    }

    @Override
    public void retire(Connection connection) throws SQLException {
      retirer.retire(connection);
    }
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void missingPhysicalValueAfterRecordedOpenRefusesWithoutFreshScriptAttempt() throws Exception {
    UUID requestId = UUID.randomUUID();
    UUID callerContextId = UUID.randomUUID();
    UUID initializerId = UUID.randomUUID();
    UUID accountId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    var original = new InitialGameplayLoginAttemptCoordinates(requestId, callerContextId, 17L);
    var snapshot =
        new CanonicalGameplayAccountInitialBarrierInitializerRepository.InitializerSnapshot(
            initializerId,
            requestId,
            callerContextId,
            17L,
            accountId,
            tenantId,
            namespaceId,
            DIGEST,
            "NO_ACTIVE_ACCOUNT_WIDE_FLOW",
            BigInteger.valueOf(8),
            BigInteger.valueOf(4),
            DIGEST,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.State.OPEN_INSTALLED,
            DIGEST,
            DIGEST,
            DIGEST,
            1_000L,
            1_100L,
            31_000L,
            DIGEST,
            DIGEST);

    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    when(repository.readTargetWithPending(accountId, tenantId, namespaceId))
        .thenReturn(Optional.of(snapshot));
    when(repository.readCurrent(requestId)).thenReturn(snapshot);
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    var assignment = mock(CanonicalGameplayTenantGameplayTagRepository.Assignment.class);
    when(tenantTags.existingAssignmentForInitialBarrierTarget(requestId)).thenReturn(assignment);
    when(assignment.isInitialBarrierTarget()).thenReturn(true);
    when(assignment.initialBarrierInitializerId()).thenReturn(initializerId);
    when(assignment.initialBarrierOriginalRequestId()).thenReturn(requestId);
    when(assignment.accountId()).thenReturn(accountId);
    when(assignment.tenantId()).thenReturn(tenantId);
    when(assignment.playableStateNamespaceId()).thenReturn(namespaceId);
    when(assignment.tenantGameplayTag()).thenReturn("g8-" + "b".repeat(32));

    var observation = mock(CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation.class);
    when(observation.ownerKind())
        .thenReturn(
            CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.INITIAL_ACCOUNT_BARRIER);
    when(observation.operationId()).thenReturn(initializerId);
    when(observation.requestId()).thenReturn(requestId);
    when(observation.originalCallerContextId()).thenReturn(callerContextId);
    when(observation.originalAttemptFence()).thenReturn(17L);
    when(observation.accountId()).thenReturn(accountId);
    when(observation.tenantId()).thenReturn(tenantId);
    when(observation.playableStateNamespaceId()).thenReturn(namespaceId);
    when(observation.sourceControlState()).thenReturn("NO_ACTIVE_ACCOUNT_WIDE_FLOW");
    when(observation.sourceControlEpoch()).thenReturn("8");
    when(observation.inventorySnapshotRevision()).thenReturn("4");
    when(observation.accountLoginEvidenceDigest()).thenReturn(DIGEST);
    when(observation.sourceControlDigest()).thenReturn(DIGEST);
    when(observation.barrierTargetDigest()).thenReturn(DIGEST);
    when(observation.incarnationDigest()).thenReturn(DIGEST);
    when(observation.acceptedAttestationDigest()).thenReturn(DIGEST);
    var receiver = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    when(receiver.observeForInitialAccountBarrier(requestId)).thenReturn(observation);

    RedisClient redis = mock(RedisClient.class);
    StatefulRedisConnection<byte[], byte[]> connection = mock(StatefulRedisConnection.class);
    RedisAsyncCommands<byte[], byte[]> commands = mock(RedisAsyncCommands.class);
    when(redis.connect(any(ByteArrayCodec.class))).thenReturn(connection);
    when(connection.isOpen()).thenReturn(true);
    when(connection.async()).thenReturn(commands);
    doReturn(future("gamesession_coord_app")).when(commands).aclWhoami();
    doReturn(future("none")).when(commands).type(any(byte[].class));
    RedisScriptCatalog catalog = mock(RedisScriptCatalog.class);

    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis, catalog, repository, tenantTags, receiver);
    var proof = owner.verifyOrInitialize(original, fixtureLogin(accountId), tenantId, namespaceId);

    assertThat(proof)
        .isEqualTo(
            new CanonicalGameplayAccountInitialOpenProof.Refused(
                CanonicalGameplayAccountInitialOpenProof.Reason
                    .PHYSICAL_VALUE_MISSING_OR_CONFLICTING));
    verify(repository, org.mockito.Mockito.never()).recordDispatchPossible(any(), any());
    verify(commands).type(any(byte[].class));
    verifyNoInteractions(catalog);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "absent",
        "own pending",
        "earlier LOGIN pending",
        "deadline during claim",
        "PLAY deadline live",
        "PLAY deadline during claim"
      })
  @SuppressWarnings({"unchecked", "rawtypes"})
  void possibleDispatchIsPersistedBeforeEvalAndMissingAfterwardNeverGetsAFreshCreate(String target)
      throws Exception {
    UUID requestId = UUID.randomUUID();
    UUID callerContextId = UUID.randomUUID();
    UUID initializerId = UUID.randomUUID();
    UUID accountId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    var original = new InitialGameplayLoginAttemptCoordinates(requestId, callerContextId, 17L);
    boolean expires = "deadline during claim".equals(target);
    boolean playExpires = "PLAY deadline during claim".equals(target);
    boolean playDeadline = playExpires || "PLAY deadline live".equals(target);
    boolean retainedPending = target.endsWith("pending");
    boolean laterLogin = "earlier LOGIN pending".equals(target);
    var never =
        snapshot(
            initializerId,
            original,
            accountId,
            tenantId,
            namespaceId,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.State.NEVER_DISPATCHED);
    var possible =
        new CanonicalGameplayAccountInitialBarrierInitializerRepository.InitializerSnapshot(
            initializerId,
            requestId,
            callerContextId,
            17L,
            accountId,
            tenantId,
            namespaceId,
            DIGEST,
            "NO_ACTIVE_ACCOUNT_WIDE_FLOW",
            BigInteger.valueOf(8),
            BigInteger.valueOf(4),
            DIGEST,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.State.DISPATCH_POSSIBLE,
            DIGEST,
            DIGEST,
            DIGEST,
            1_000L,
            1_100L,
            31_000L,
            null,
            DIGEST);
    var before = initialObservation(possible);

    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    when(repository.beginOrRead(any(), any(), any(), any())).thenReturn(never);
    var budget =
        new java.util.concurrent.atomic.AtomicReference<
            CanonicalGameplayOriginalNewCapacityExecutionBudget>();
    when(repository.forBudget(any()))
        .thenAnswer(call -> {
          budget.set(call.getArgument(0));
          return repository;
        });
    var playWorker = new java.util.concurrent.atomic.AtomicReference<Thread>();
    when(repository.recordDispatchPossible(requestId, before))
        .thenAnswer(ignored -> {
          if (expires) {
            when(before.observationDeadline()).thenReturn(Deadline.after(0, TimeUnit.NANOSECONDS));
          }
          if (playDeadline) playWorker.set(Thread.currentThread());
          if (playExpires) {
            // The commit itself finishes, but only once PLAY has no time left.
            while (!budget.get().operationDeadline().isExpired()) {
              java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
          }
          return possible;
        });
    when(repository.readTargetWithPending(accountId, tenantId, namespaceId))
        .thenReturn(retainedPending ? Optional.of(never) : Optional.empty());
    when(repository.readCurrent(requestId))
        .thenReturn(retainedPending ? never : possible, possible);
    when(repository.laterLoginMayFinishPending()).thenReturn(laterLogin);
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    var assignment = mock(CanonicalGameplayTenantGameplayTagRepository.Assignment.class);
    when(tenantTags.assignmentForInitialBarrierTarget(requestId)).thenReturn(assignment);
    when(tenantTags.existingAssignmentForInitialBarrierTarget(requestId)).thenReturn(assignment);
    when(assignment.isInitialBarrierTarget()).thenReturn(true);
    when(assignment.initialBarrierInitializerId()).thenReturn(initializerId);
    when(assignment.initialBarrierOriginalRequestId()).thenReturn(requestId);
    when(assignment.accountId()).thenReturn(accountId);
    when(assignment.tenantId()).thenReturn(tenantId);
    when(assignment.playableStateNamespaceId()).thenReturn(namespaceId);
    when(assignment.tenantGameplayTag()).thenReturn("g8-" + "b".repeat(32));
    var receiver = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    when(receiver.observeForInitialAccountBarrier(requestId)).thenReturn(before);
    when(receiver.observeForInitialAccountBarrier(eq(requestId), any())).thenReturn(before);
    when(tenantTags.forCapacityExecution(any())).thenReturn(tenantTags);

    RedisClient redis = mock(RedisClient.class);
    StatefulRedisConnection<byte[], byte[]> connection = mock(StatefulRedisConnection.class);
    RedisAsyncCommands<byte[], byte[]> commands = mock(RedisAsyncCommands.class);
    when(connection.isOpen()).thenReturn(true);
    when(connection.async()).thenReturn(commands);
    when(connection.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    when(connection.getOptions())
        .thenReturn(io.lettuce.core.ClientOptions.builder().autoReconnect(false).build());
    doReturn(future("gamesession_coord_app")).when(commands).aclWhoami();
    when(commands.scriptLoad(any(byte[].class)))
        .thenAnswer(invocation -> {
          verify(repository, org.mockito.Mockito.never()).recordDispatchPossible(any(), any());
          return future(
              java.util.HexFormat.of()
                  .formatHex(
                      java.security.MessageDigest.getInstance("SHA-1")
                          .digest(invocation.getArgument(0, byte[].class))));
        });
    when(commands.evalsha(any(), any(), any(byte[][].class), any(byte[][].class)))
        .thenAnswer(ignored -> {
          verify(repository).recordDispatchPossible(requestId, before);
          throw new IllegalStateException("controlled unknown EVAL outcome");
        });
    AtomicInteger connectionAttempts = new AtomicInteger();
    when(redis.connect(any(ByteArrayCodec.class)))
        .thenAnswer(ignored -> {
          if (connectionAttempts.getAndIncrement() == 0) return connection;
          throw new IllegalStateException("controlled lost readback connection");
        });
    RedisScriptCatalog catalog =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayAccountInitialBarrierRedisScriptContribution()));
    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis, catalog, repository, tenantTags, receiver);

    var login =
        laterLogin
            ? new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 18L)
            : original;
    if (playExpires) {
      assertThatThrownBy(() ->
              owner.verifyOrInitialize(
                  login,
                  fixtureLogin(accountId),
                  tenantId,
                  namespaceId,
                  Deadline.after(2, TimeUnit.SECONDS)))
          .isInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      // PLAY's caller returns at the deadline; its worker decides about the create afterwards.
      assertThat(playWorker.get().join(java.time.Duration.ofSeconds(5))).isTrue();
      assertThat(before.observationDeadline().isExpired()).isFalse();
    } else {
      var proof =
          playDeadline
              ? owner.verifyOrInitialize(
                  login,
                  fixtureLogin(accountId),
                  tenantId,
                  namespaceId,
                  Deadline.after(10, TimeUnit.SECONDS))
              : owner.verifyOrInitialize(login, fixtureLogin(accountId), tenantId, namespaceId);
      assertThat(proof)
          .isEqualTo(
              new CanonicalGameplayAccountInitialOpenProof.Refused(
                  CanonicalGameplayAccountInitialOpenProof.Reason.REMOTE_OUTCOME_UNCERTAIN));
      assertThat(connectionAttempts.get()).isEqualTo(2);
    }
    // The later LOGIN finishes the retained target and never begins one of its own.
    verify(repository, org.mockito.Mockito.times(laterLogin ? 0 : 1))
        .beginOrRead(any(), any(), any(), any());
    verify(repository).recordDispatchPossible(requestId, before);
    verify(commands, org.mockito.Mockito.times(expires || playExpires ? 0 : 1))
        .evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "live",
        "second observation earlier while live",
        "redis wait",
        "final wall expiry",
        "final wall rewind",
        "first observation expiry",
        "second observation expiry",
        "read and close fail"
      })
  @SuppressWarnings({"unchecked", "rawtypes"})
  void exactSameOriginalOpenReplayRequiresBothObservationWindows(String phase) throws Exception {
    boolean expiresDuringReadback = "redis wait".equals(phase);
    boolean expiresOnWall = "final wall expiry".equals(phase);
    boolean wallRewinds = "final wall rewind".equals(phase);
    boolean firstObservationExpires = "first observation expiry".equals(phase);
    boolean secondObservationExpires = "second observation expiry".equals(phase);
    boolean secondObservationIsEarlier =
        secondObservationExpires || "second observation earlier while live".equals(phase);
    boolean readAndCloseFail = "read and close fail".equals(phase);
    UUID requestId = UUID.randomUUID();
    UUID callerContextId = UUID.randomUUID();
    UUID initializerId = UUID.randomUUID();
    UUID accountId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    String tag = "g8-" + "b".repeat(32);
    var original = new InitialGameplayLoginAttemptCoordinates(requestId, callerContextId, 17L);
    var expected =
        CanonicalGameplayAccountInitialBarrierValue.open(
            accountId, tenantId, namespaceId, tag, initializerId, BigInteger.valueOf(8), DIGEST);
    var snapshot =
        new CanonicalGameplayAccountInitialBarrierInitializerRepository.InitializerSnapshot(
            initializerId,
            requestId,
            callerContextId,
            17L,
            accountId,
            tenantId,
            namespaceId,
            DIGEST,
            "NO_ACTIVE_ACCOUNT_WIDE_FLOW",
            BigInteger.valueOf(8),
            BigInteger.valueOf(4),
            DIGEST,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.State.OPEN_INSTALLED,
            DIGEST,
            DIGEST,
            DIGEST,
            1_000L,
            1_100L,
            31_000L,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.digestFields(
                expected.fields()),
            DIGEST);
    var assignment = mock(CanonicalGameplayTenantGameplayTagRepository.Assignment.class);
    when(assignment.isInitialBarrierTarget()).thenReturn(true);
    when(assignment.initialBarrierInitializerId()).thenReturn(initializerId);
    when(assignment.initialBarrierOriginalRequestId()).thenReturn(requestId);
    when(assignment.accountId()).thenReturn(accountId);
    when(assignment.tenantId()).thenReturn(tenantId);
    when(assignment.playableStateNamespaceId()).thenReturn(namespaceId);
    when(assignment.tenantGameplayTag()).thenReturn(tag);
    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    when(repository.beginOrRead(any(), any(), any(), any())).thenReturn(snapshot);
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    when(tenantTags.existingAssignmentForInitialBarrierTarget(requestId)).thenReturn(assignment);
    var beforeReadback = initialObservation(snapshot);
    var afterReadback = initialObservation(snapshot);
    var elapsed = new AtomicLong();
    var wallTime = new AtomicLong(2_100L);
    Deadline.Ticker ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return elapsed.get();
          }
        };
    when(beforeReadback.observationDeadline())
        .thenReturn(Deadline.after(secondObservationIsEarlier ? 40 : 20, TimeUnit.SECONDS, ticker));
    when(beforeReadback.expiresAtEpochMillis()).thenReturn(21_000L);
    when(afterReadback.observationDeadline())
        .thenReturn(Deadline.after(30, TimeUnit.SECONDS, ticker));
    when(afterReadback.issuedAtEpochMillis()).thenReturn(2_000L);
    when(afterReadback.observedAtEpochMillis()).thenReturn(2_100L);
    var observationClock = mock(Clock.class);
    when(observationClock.millis()).thenAnswer(ignored -> wallTime.get());
    var receiver =
        spy(
            new CanonicalGameplayProtectedIncarnationReceiver(
                repository, tenantTags, null, null, observationClock));
    var readbackCompleted = new AtomicBoolean();
    doReturn(beforeReadback)
        .doAnswer(ignored -> {
          assertThat(readbackCompleted.get()).as("Redis readback completed").isTrue();
          return afterReadback;
        })
        .when(receiver)
        .observeForInitialAccountBarrier(requestId);
    when(repository.readCurrent(requestId))
        .thenReturn(snapshot)
        .thenAnswer(ignored -> {
          if (expiresOnWall) wallTime.set(21_000L);
          if (wallRewinds) wallTime.set(1_999L);
          if (firstObservationExpires) elapsed.set(TimeUnit.SECONDS.toNanos(20));
          if (secondObservationExpires) elapsed.set(TimeUnit.SECONDS.toNanos(30));
          return snapshot;
        });

    Map<byte[], byte[]> raw = new HashMap<>();
    expected
        .fields()
        .forEach((field, value) ->
            raw.put(
                field.getBytes(StandardCharsets.US_ASCII),
                value.getBytes(StandardCharsets.US_ASCII)));
    RedisClient redis = mock(RedisClient.class);
    StatefulRedisConnection<byte[], byte[]> connection = mock(StatefulRedisConnection.class);
    RedisAsyncCommands<byte[], byte[]> commands = mock(RedisAsyncCommands.class);
    when(redis.connect(any(ByteArrayCodec.class))).thenReturn(connection);
    when(connection.isOpen()).thenReturn(true);
    when(connection.async()).thenReturn(commands);
    doReturn(future("gamesession_coord_app")).when(commands).aclWhoami();
    doReturn(future("hash")).when(commands).type(any(byte[].class));
    doReturn(future(-1L)).when(commands).pttl(any(byte[].class));
    doReturn(future(9L)).when(commands).hlen(any(byte[].class));
    var redisReadback = mock(RedisFuture.class);
    var readbackEntered = new CountDownLatch(1);
    var releaseReadback = new CountDownLatch(1);
    var readFailure = new AssertionError("Controlled Redis read failure");
    var closeFailure = new IllegalStateException("Controlled Redis close failure");
    if (readAndCloseFail) {
      doAnswer(
              ignored -> {
                throw closeFailure;
              })
          .when(connection)
          .close();
    }
    when(redisReadback.get(anyLong(), eq(TimeUnit.MILLISECONDS)))
        .thenAnswer(ignored -> {
          readbackEntered.countDown();
          if (!releaseReadback.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Controlled Redis readback was not released");
          }
          if (readAndCloseFail) throw readFailure;
          readbackCompleted.set(true);
          return raw;
        });
    doReturn(redisReadback).when(commands).hgetall(any(byte[].class));
    RedisScriptCatalog catalog = mock(RedisScriptCatalog.class);
    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis, catalog, repository, tenantTags, receiver);

    var proofFuture =
        CompletableFuture.supplyAsync(() ->
            owner.initializeOnce(
                original, mock(CanonicalGameplayLoginResult.class), tenantId, namespaceId));
    try {
      assertThat(readbackEntered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(proofFuture).isNotDone();
      if (expiresDuringReadback) elapsed.set(TimeUnit.SECONDS.toNanos(20));
    } finally {
      releaseReadback.countDown();
    }
    if (readAndCloseFail) {
      assertThatThrownBy(() -> proofFuture.get(5, TimeUnit.SECONDS))
          .isInstanceOfSatisfying(
              ExecutionException.class,
              failure -> {
                assertThat(failure.getCause()).isSameAs(readFailure);
                assertThat(readFailure.getSuppressed()).containsExactly(closeFailure);
              });
      return;
    }
    var proof = proofFuture.get(5, TimeUnit.SECONDS);

    if (expiresDuringReadback
        || expiresOnWall
        || wallRewinds
        || firstObservationExpires
        || secondObservationExpires) {
      assertThat(proof)
          .isEqualTo(
              new CanonicalGameplayAccountInitialOpenProof.Refused(
                  CanonicalGameplayAccountInitialOpenProof.Reason
                      .PROTECTED_OBSERVATION_UNAVAILABLE));
    } else {
      assertThat(proof).isInstanceOf(CanonicalGameplayAccountInitialOpenProof.CurrentOpen.class);
      var current = (CanonicalGameplayAccountInitialOpenProof.CurrentOpen) proof;
      assertThat(current.originalRequestId()).isEqualTo(requestId);
      assertThat(current.sourceControlEpoch()).isEqualTo(BigInteger.valueOf(8));
      assertThat(current.exactFields()).isEqualTo(expected.fields());
      assertThat(current.expiresAtEpochMillis()).isEqualTo(21_000L);
      assertThat(current.observationDeadline())
          .isSameAs(
              secondObservationIsEarlier
                  ? afterReadback.observationDeadline()
                  : beforeReadback.observationDeadline());
    }
    verify(repository, org.mockito.Mockito.times(expiresDuringReadback ? 1 : 2))
        .readCurrent(requestId);
    verify(repository).beginOrRead(eq(original), any(), eq(tenantId), eq(namespaceId));
    verify(repository, org.mockito.Mockito.times(3)).requireNoAmbientTransaction();
    var observationOrder = org.mockito.Mockito.inOrder(receiver, commands, redisReadback);
    observationOrder.verify(receiver).observeForInitialAccountBarrier(requestId);
    observationOrder.verify(commands).hgetall(any(byte[].class));
    observationOrder.verify(redisReadback).get(anyLong(), eq(TimeUnit.MILLISECONDS));
    observationOrder.verify(receiver).observeForInitialAccountBarrier(requestId);
    verify(receiver, org.mockito.Mockito.times(2)).observeForInitialAccountBarrier(requestId);
    verifyNoInteractions(catalog);
    verify(commands).hgetall(any(byte[].class));
    verify(commands, org.mockito.Mockito.never())
        .evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @SuppressWarnings({"unchecked", "rawtypes"})
  void installedOpenCanBeResolvedByExactTargetAndOnlyPerformsFreshReadback(boolean fixture)
      throws Exception {
    UUID requestId = UUID.randomUUID();
    UUID callerContextId = UUID.randomUUID();
    UUID initializerId = UUID.randomUUID();
    UUID accountId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    String tag = "g8-" + "b".repeat(32);
    var expected =
        CanonicalGameplayAccountInitialBarrierValue.open(
            accountId, tenantId, namespaceId, tag, initializerId, BigInteger.valueOf(8), DIGEST);
    var snapshot =
        new CanonicalGameplayAccountInitialBarrierInitializerRepository.InitializerSnapshot(
            initializerId,
            requestId,
            callerContextId,
            17L,
            accountId,
            tenantId,
            namespaceId,
            DIGEST,
            "NO_ACTIVE_ACCOUNT_WIDE_FLOW",
            BigInteger.valueOf(8),
            BigInteger.valueOf(4),
            DIGEST,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.State.OPEN_INSTALLED,
            DIGEST,
            DIGEST,
            DIGEST,
            1_000L,
            1_100L,
            31_000L,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.digestFields(
                expected.fields()),
            DIGEST);
    var assignment = mock(CanonicalGameplayTenantGameplayTagRepository.Assignment.class);
    when(assignment.isInitialBarrierTarget()).thenReturn(true);
    when(assignment.initialBarrierInitializerId()).thenReturn(initializerId);
    when(assignment.initialBarrierOriginalRequestId()).thenReturn(requestId);
    when(assignment.accountId()).thenReturn(accountId);
    when(assignment.tenantId()).thenReturn(tenantId);
    when(assignment.playableStateNamespaceId()).thenReturn(namespaceId);
    when(assignment.tenantGameplayTag()).thenReturn(tag);
    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    if (fixture) {
      when(repository.readTargetWithPending(accountId, tenantId, namespaceId))
          .thenReturn(Optional.of(snapshot));
    } else {
      when(repository.readInstalledOpenForTarget(accountId, tenantId, namespaceId))
          .thenReturn(Optional.of(snapshot));
    }
    when(repository.readCurrent(requestId)).thenReturn(snapshot);
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    when(tenantTags.existingAssignmentForInitialBarrierTarget(requestId)).thenReturn(assignment);
    var beforeReadback = initialObservation(snapshot);
    var afterReadback = initialObservation(snapshot);
    when(beforeReadback.observationDeadline()).thenReturn(Deadline.after(20, TimeUnit.SECONDS));
    var receiver = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    when(receiver.observeForInitialAccountBarrier(requestId))
        .thenReturn(beforeReadback, afterReadback);

    Map<byte[], byte[]> raw = new HashMap<>();
    expected
        .fields()
        .forEach((field, value) ->
            raw.put(
                field.getBytes(StandardCharsets.US_ASCII),
                value.getBytes(StandardCharsets.US_ASCII)));
    RedisClient redis = mock(RedisClient.class);
    StatefulRedisConnection<byte[], byte[]> connection = mock(StatefulRedisConnection.class);
    RedisAsyncCommands<byte[], byte[]> commands = mock(RedisAsyncCommands.class);
    when(redis.connect(any(ByteArrayCodec.class))).thenReturn(connection);
    when(connection.isOpen()).thenReturn(true);
    when(connection.async()).thenReturn(commands);
    doReturn(future("gamesession_coord_app")).when(commands).aclWhoami();
    doReturn(future("hash")).when(commands).type(any(byte[].class));
    doReturn(future(-1L)).when(commands).pttl(any(byte[].class));
    doReturn(future(9L)).when(commands).hlen(any(byte[].class));
    var redisReadback = future(raw);
    doReturn(redisReadback).when(commands).hgetall(any(byte[].class));
    RedisScriptCatalog catalog = mock(RedisScriptCatalog.class);
    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis, catalog, repository, tenantTags, receiver);

    var proof =
        fixture
            ? owner.verifyOrInitialize(
                new InitialGameplayLoginAttemptCoordinates(
                    UUID.randomUUID(), UUID.randomUUID(), 17L),
                fixtureLogin(accountId),
                tenantId,
                namespaceId)
            : owner.verifyCurrentOpenForTarget(accountId, tenantId, namespaceId);

    assertThat(proof).isInstanceOf(CanonicalGameplayAccountInitialOpenProof.CurrentOpen.class);
    var current = (CanonicalGameplayAccountInitialOpenProof.CurrentOpen) proof;
    assertThat(current.originalRequestId()).isEqualTo(requestId);
    assertThat(current.exactFields()).isEqualTo(expected.fields());
    assertThat(current.observationDeadline()).isSameAs(beforeReadback.observationDeadline());
    if (fixture) {
      verify(repository).readTargetWithPending(accountId, tenantId, namespaceId);
    } else {
      verify(repository).readInstalledOpenForTarget(accountId, tenantId, namespaceId);
    }
    verify(repository, org.mockito.Mockito.never()).beginOrRead(any(), any(), any(), any());
    verify(repository, org.mockito.Mockito.times(2)).readCurrent(requestId);
    verify(repository, org.mockito.Mockito.never()).acceptOpenReadback(any(), any());
    verify(tenantTags).existingAssignmentForInitialBarrierTarget(requestId);
    verify(tenantTags, org.mockito.Mockito.never()).assignmentForInitialBarrierTarget(requestId);
    var observationOrder = org.mockito.Mockito.inOrder(receiver, commands, redisReadback);
    observationOrder.verify(receiver).observeForInitialAccountBarrier(requestId);
    observationOrder.verify(commands).hgetall(any(byte[].class));
    observationOrder.verify(redisReadback).get(anyLong(), eq(TimeUnit.MILLISECONDS));
    observationOrder.verify(receiver).observeForInitialAccountBarrier(requestId);
    verify(receiver, org.mockito.Mockito.times(2)).observeForInitialAccountBarrier(requestId);
    verifyNoInteractions(catalog);
    verify(commands).hgetall(any(byte[].class));
    verify(commands, org.mockito.Mockito.never())
        .evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
  }

  @Test
  void missingAmbiguousAndStaleTargetResolutionNeverReachPhysicalReadOrCreate() {
    UUID missingAccount = UUID.randomUUID();
    UUID ambiguousAccount = UUID.randomUUID();
    UUID staleAccount = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    when(repository.readInstalledOpenForTarget(missingAccount, tenantId, namespaceId))
        .thenReturn(Optional.empty());
    when(repository.readInstalledOpenForTarget(ambiguousAccount, tenantId, namespaceId))
        .thenThrow(new IllegalStateException("multiple installed targets"));
    when(repository.readInstalledOpenForTarget(staleAccount, tenantId, namespaceId))
        .thenThrow(new IllegalStateException("NO_ACTIVE source changed"));
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    var receiver = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    RedisClient redis = mock(RedisClient.class);
    RedisScriptCatalog catalog = mock(RedisScriptCatalog.class);
    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis, catalog, repository, tenantTags, receiver);

    var missing = owner.verifyCurrentOpenForTarget(missingAccount, tenantId, namespaceId);
    var ambiguous = owner.verifyCurrentOpenForTarget(ambiguousAccount, tenantId, namespaceId);
    var stale = owner.verifyCurrentOpenForTarget(staleAccount, tenantId, namespaceId);

    assertThat(missing)
        .isEqualTo(
            new CanonicalGameplayAccountInitialOpenProof.Refused(
                CanonicalGameplayAccountInitialOpenProof.Reason.INITIAL_TARGET_ABSENT));
    var refused =
        new CanonicalGameplayAccountInitialOpenProof.Refused(
            CanonicalGameplayAccountInitialOpenProof.Reason.SOURCE_CONTROL_UNAVAILABLE);
    assertThat(ambiguous).isEqualTo(refused);
    assertThat(stale).isEqualTo(refused);
    verify(repository).readInstalledOpenForTarget(missingAccount, tenantId, namespaceId);
    verify(repository).readInstalledOpenForTarget(ambiguousAccount, tenantId, namespaceId);
    verify(repository).readInstalledOpenForTarget(staleAccount, tenantId, namespaceId);
    verifyNoInteractions(tenantTags, receiver, redis, catalog);
  }

  @Test
  void nonInstalledTargetIsRefusedWithoutFresheningOrRecreatingIt() {
    UUID accountId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    var never =
        snapshot(
            UUID.randomUUID(),
            new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 17L),
            accountId,
            tenantId,
            namespaceId,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.State.NEVER_DISPATCHED);
    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    when(repository.readInstalledOpenForTarget(accountId, tenantId, namespaceId))
        .thenReturn(Optional.of(never));
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    var receiver = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    RedisClient redis = mock(RedisClient.class);
    RedisScriptCatalog catalog = mock(RedisScriptCatalog.class);
    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis, catalog, repository, tenantTags, receiver);

    var proof = owner.verifyCurrentOpenForTarget(accountId, tenantId, namespaceId);

    assertThat(proof)
        .isEqualTo(
            new CanonicalGameplayAccountInitialOpenProof.Refused(
                CanonicalGameplayAccountInitialOpenProof.Reason.TARGET_NEVER_DISPATCHED));
    verify(repository).readInstalledOpenForTarget(accountId, tenantId, namespaceId);
    verifyNoInteractions(tenantTags, receiver, redis, catalog);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @SuppressWarnings({"unchecked", "rawtypes"})
  void ambiguousDispatchRetryRequiresExactOpenReadbackBeforeCompletingOriginalReceipt(
      boolean attestationChanged) throws Exception {
    UUID requestId = UUID.randomUUID();
    UUID callerContextId = UUID.randomUUID();
    UUID initializerId = UUID.randomUUID();
    UUID accountId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    String tag = "g8-" + "b".repeat(32);
    var original = new InitialGameplayLoginAttemptCoordinates(requestId, callerContextId, 17L);
    var pending =
        new CanonicalGameplayAccountInitialBarrierInitializerRepository.InitializerSnapshot(
            initializerId,
            requestId,
            callerContextId,
            17L,
            accountId,
            tenantId,
            namespaceId,
            DIGEST,
            "NO_ACTIVE_ACCOUNT_WIDE_FLOW",
            BigInteger.valueOf(8),
            BigInteger.valueOf(4),
            DIGEST,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.State.DISPATCH_POSSIBLE,
            DIGEST,
            DIGEST,
            DIGEST,
            1_000L,
            1_100L,
            31_000L,
            null,
            DIGEST);
    var installed =
        new CanonicalGameplayAccountInitialBarrierInitializerRepository.InitializerSnapshot(
            initializerId,
            requestId,
            callerContextId,
            17L,
            accountId,
            tenantId,
            namespaceId,
            DIGEST,
            "NO_ACTIVE_ACCOUNT_WIDE_FLOW",
            BigInteger.valueOf(8),
            BigInteger.valueOf(4),
            DIGEST,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.State.OPEN_INSTALLED,
            DIGEST,
            DIGEST,
            DIGEST,
            1_000L,
            1_100L,
            31_000L,
            DIGEST,
            DIGEST);
    var assignment = mock(CanonicalGameplayTenantGameplayTagRepository.Assignment.class);
    when(assignment.isInitialBarrierTarget()).thenReturn(true);
    when(assignment.initialBarrierInitializerId()).thenReturn(initializerId);
    when(assignment.initialBarrierOriginalRequestId()).thenReturn(requestId);
    when(assignment.accountId()).thenReturn(accountId);
    when(assignment.tenantId()).thenReturn(tenantId);
    when(assignment.playableStateNamespaceId()).thenReturn(namespaceId);
    when(assignment.tenantGameplayTag()).thenReturn(tag);
    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    when(repository.beginOrRead(any(), any(), any(), any())).thenReturn(pending);
    when(repository.readTargetWithPending(accountId, tenantId, namespaceId))
        .thenReturn(Optional.of(pending));
    when(repository.readCurrent(requestId)).thenReturn(pending);
    when(repository.acceptOpenReadback(any(), any())).thenReturn(installed);
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    when(tenantTags.existingAssignmentForInitialBarrierTarget(requestId)).thenReturn(assignment);
    var beforeReadback = initialObservation(pending);
    var afterReadback = initialObservation(pending);
    when(beforeReadback.observationDeadline()).thenReturn(Deadline.after(20, TimeUnit.SECONDS));
    if (attestationChanged) {
      when(afterReadback.acceptedAttestationDigest()).thenReturn("sha256:" + "b".repeat(64));
    }
    var receiver = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    when(receiver.observeForInitialAccountBarrier(requestId))
        .thenReturn(beforeReadback, afterReadback);

    var expected =
        CanonicalGameplayAccountInitialBarrierValue.open(
            accountId, tenantId, namespaceId, tag, initializerId, BigInteger.valueOf(8), DIGEST);
    Map<byte[], byte[]> raw = new HashMap<>();
    expected
        .fields()
        .forEach((field, value) ->
            raw.put(
                field.getBytes(StandardCharsets.US_ASCII),
                value.getBytes(StandardCharsets.US_ASCII)));
    RedisClient redis = mock(RedisClient.class);
    StatefulRedisConnection<byte[], byte[]> connection = mock(StatefulRedisConnection.class);
    RedisAsyncCommands<byte[], byte[]> commands = mock(RedisAsyncCommands.class);
    when(redis.connect(any(ByteArrayCodec.class))).thenReturn(connection);
    when(connection.isOpen()).thenReturn(true);
    when(connection.async()).thenReturn(commands);
    doReturn(future("gamesession_coord_app")).when(commands).aclWhoami();
    doReturn(future("hash")).when(commands).type(any(byte[].class));
    doReturn(future(-1L)).when(commands).pttl(any(byte[].class));
    doReturn(future(9L)).when(commands).hlen(any(byte[].class));
    var redisReadback = future(raw);
    doReturn(redisReadback).when(commands).hgetall(any(byte[].class));
    RedisScriptCatalog catalog = mock(RedisScriptCatalog.class);
    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis, catalog, repository, tenantTags, receiver);

    var proof = owner.verifyOrInitialize(original, fixtureLogin(accountId), tenantId, namespaceId);

    if (attestationChanged) {
      assertThat(proof)
          .isEqualTo(
              new CanonicalGameplayAccountInitialOpenProof.Refused(
                  CanonicalGameplayAccountInitialOpenProof.Reason
                      .PROTECTED_OBSERVATION_UNAVAILABLE));
      verify(repository, org.mockito.Mockito.never()).acceptOpenReadback(any(), any());
      verify(commands).hgetall(any(byte[].class));
      verify(commands, org.mockito.Mockito.never())
          .evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
      return;
    }
    assertThat(proof).isInstanceOf(CanonicalGameplayAccountInitialOpenProof.CurrentOpen.class);
    var current = (CanonicalGameplayAccountInitialOpenProof.CurrentOpen) proof;
    assertThat(current.originalRequestId()).isEqualTo(requestId);
    assertThat(current.exactFields()).isEqualTo(expected.fields());
    assertThat(current.observationDeadline()).isSameAs(beforeReadback.observationDeadline());
    verify(repository, org.mockito.Mockito.times(2)).readCurrent(requestId);
    var observationOrder =
        org.mockito.Mockito.inOrder(receiver, commands, redisReadback, repository);
    observationOrder.verify(receiver).observeForInitialAccountBarrier(requestId);
    observationOrder.verify(commands).hgetall(any(byte[].class));
    observationOrder.verify(redisReadback).get(anyLong(), eq(TimeUnit.MILLISECONDS));
    observationOrder.verify(receiver).observeForInitialAccountBarrier(requestId);
    var persisted =
        org.mockito.ArgumentCaptor.forClass(
            CanonicalGameplayAccountInitialBarrierRedisOwner.Readback.class);
    observationOrder.verify(repository).acceptOpenReadback(eq(requestId), persisted.capture());
    assertThat(persisted.getValue().beforeIncarnation()).isSameAs(beforeReadback);
    assertThat(persisted.getValue().afterIncarnation()).isSameAs(afterReadback);
    verify(receiver, org.mockito.Mockito.times(2)).observeForInitialAccountBarrier(requestId);
    verifyNoInteractions(catalog);
    verify(commands).hgetall(any(byte[].class));
    verify(commands, org.mockito.Mockito.never())
        .evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"multiple installed targets", "NO_ACTIVE source changed", "storage unavailable"})
  void fixtureTargetReadFailureNeverSelectsOrCreatesFromOriginal(String failure) {
    UUID accountId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    var original =
        new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 17L);
    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    when(repository.readTargetWithPending(accountId, tenantId, namespaceId))
        .thenThrow(new IllegalStateException(failure));
    org.mockito.Mockito.lenient()
        .when(repository.readCurrent(original.requestId()))
        .thenReturn(
            snapshot(
                UUID.randomUUID(),
                original,
                accountId,
                tenantId,
                namespaceId,
                CanonicalGameplayAccountInitialBarrierInitializerRepository.State
                    .NEVER_DISPATCHED));
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    var receiver = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    RedisClient redis = mock(RedisClient.class);
    RedisScriptCatalog catalog = mock(RedisScriptCatalog.class);
    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis, catalog, repository, tenantTags, receiver);
    assertThat(owner.verifyOrInitialize(original, fixtureLogin(accountId), tenantId, namespaceId))
        .isEqualTo(
            new CanonicalGameplayAccountInitialOpenProof.Refused(
                CanonicalGameplayAccountInitialOpenProof.Reason.SOURCE_CONTROL_UNAVAILABLE));
    verify(repository, org.mockito.Mockito.never()).readCurrent(any());
    verify(repository, org.mockito.Mockito.never()).beginOrRead(any(), any(), any(), any());
    verifyNoInteractions(tenantTags, receiver, redis, catalog);
  }

  @Test
  void anotherLoginsPendingTargetIsRefusedUnlessTheCompositionLetsLaterLoginsFinishIt() {
    UUID accountId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    var earlier =
        new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 17L);
    var pending =
        snapshot(
            UUID.randomUUID(),
            earlier,
            accountId,
            tenantId,
            namespaceId,
            CanonicalGameplayAccountInitialBarrierInitializerRepository.State.NEVER_DISPATCHED);
    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    when(repository.readTargetWithPending(accountId, tenantId, namespaceId))
        .thenReturn(Optional.of(pending));
    when(repository.readCurrent(earlier.requestId())).thenReturn(pending);
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    var receiver = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    RedisClient redis = mock(RedisClient.class);
    RedisScriptCatalog catalog = mock(RedisScriptCatalog.class);
    assertThat(
            new CanonicalGameplayAccountInitialBarrierRedisOwner(
                    redis, catalog, repository, tenantTags, receiver)
                .verifyOrInitialize(
                    new InitialGameplayLoginAttemptCoordinates(
                        UUID.randomUUID(), UUID.randomUUID(), 18L),
                    fixtureLogin(accountId),
                    tenantId,
                    namespaceId))
        .isEqualTo(
            new CanonicalGameplayAccountInitialOpenProof.Refused(
                CanonicalGameplayAccountInitialOpenProof.Reason.SOURCE_CONTROL_UNAVAILABLE));
    verify(repository, org.mockito.Mockito.never()).beginOrRead(any(), any(), any(), any());
    verifyNoInteractions(tenantTags, receiver, redis, catalog);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void installedFixtureDoesNotResumeWrongOrAbandonedOriginal(boolean abandoned) {
    UUID accountId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID namespaceId = UUID.randomUUID();
    var original =
        new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 17L);
    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    when(repository.readTargetWithPending(accountId, tenantId, namespaceId))
        .thenReturn(
            Optional.of(
                snapshot(
                    UUID.randomUUID(),
                    original,
                    accountId,
                    tenantId,
                    namespaceId,
                    CanonicalGameplayAccountInitialBarrierInitializerRepository.State
                        .NEVER_DISPATCHED)));
    if (abandoned) {
      when(repository.readCurrent(original.requestId()))
          .thenThrow(new IllegalStateException("Original INITIAL LOGIN was abandoned"));
    } else {
      when(repository.readCurrent(original.requestId()))
          .thenReturn(
              snapshot(
                  UUID.randomUUID(),
                  new InitialGameplayLoginAttemptCoordinates(
                      original.requestId(), UUID.randomUUID(), original.expectedAttemptFence()),
                  accountId,
                  tenantId,
                  namespaceId,
                  CanonicalGameplayAccountInitialBarrierInitializerRepository.State
                      .NEVER_DISPATCHED));
    }
    var tenantTags = mock(CanonicalGameplayTenantGameplayTagRepository.class);
    var receiver = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    RedisClient redis = mock(RedisClient.class);
    RedisScriptCatalog catalog = mock(RedisScriptCatalog.class);
    var owner =
        new CanonicalGameplayAccountInitialBarrierRedisOwner(
            redis, catalog, repository, tenantTags, receiver);
    assertThat(owner.verifyOrInitialize(original, fixtureLogin(accountId), tenantId, namespaceId))
        .isEqualTo(
            new CanonicalGameplayAccountInitialOpenProof.Refused(
                CanonicalGameplayAccountInitialOpenProof.Reason.SOURCE_CONTROL_UNAVAILABLE));
    verify(repository, org.mockito.Mockito.never()).beginOrRead(any(), any(), any(), any());
    verifyNoInteractions(tenantTags, receiver, redis, catalog);
  }

  private static CanonicalGameplayLoginResult fixtureLogin(UUID accountId) {
    var login = mock(CanonicalGameplayLoginResult.class);
    var evidence = mock(CanonicalGameplayLoginResult.NonSecretEvidence.class);
    when(login.evidence()).thenReturn(evidence);
    when(evidence.accountId()).thenReturn(accountId);
    return login;
  }

  private static CanonicalGameplayAccountInitialBarrierInitializerRepository.InitializerSnapshot
      snapshot(
          UUID initializerId,
          InitialGameplayLoginAttemptCoordinates original,
          UUID accountId,
          UUID tenantId,
          UUID namespaceId,
          CanonicalGameplayAccountInitialBarrierInitializerRepository.State state) {
    return new CanonicalGameplayAccountInitialBarrierInitializerRepository.InitializerSnapshot(
        initializerId,
        original.requestId(),
        original.callerContextId(),
        original.expectedAttemptFence(),
        accountId,
        tenantId,
        namespaceId,
        DIGEST,
        "NO_ACTIVE_ACCOUNT_WIDE_FLOW",
        BigInteger.valueOf(8),
        BigInteger.valueOf(4),
        DIGEST,
        state,
        null,
        null,
        null,
        0L,
        0L,
        0L,
        null,
        DIGEST);
  }

  private static CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation
      initialObservation(
          CanonicalGameplayAccountInitialBarrierInitializerRepository.InitializerSnapshot
              snapshot) {
    var observation = mock(CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation.class);
    when(observation.ownerKind())
        .thenReturn(
            CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.INITIAL_ACCOUNT_BARRIER);
    when(observation.operationId()).thenReturn(snapshot.initializerId());
    when(observation.requestId()).thenReturn(snapshot.originalRequestId());
    when(observation.originalCallerContextId()).thenReturn(snapshot.originalCallerContextId());
    when(observation.originalAttemptFence()).thenReturn(snapshot.originalAttemptFence());
    when(observation.accountId()).thenReturn(snapshot.accountId());
    when(observation.tenantId()).thenReturn(snapshot.tenantId());
    when(observation.playableStateNamespaceId()).thenReturn(snapshot.playableStateNamespaceId());
    when(observation.sourceControlState()).thenReturn(snapshot.sourceControlState());
    when(observation.sourceControlEpoch()).thenReturn(snapshot.sourceControlEpoch().toString());
    when(observation.inventorySnapshotRevision())
        .thenReturn(snapshot.inventorySnapshotRevision().toString());
    when(observation.accountLoginEvidenceDigest())
        .thenReturn(snapshot.accountLoginEvidenceDigest());
    when(observation.sourceControlDigest()).thenReturn(snapshot.sourceControlDigest());
    when(observation.barrierTargetDigest()).thenReturn(snapshot.targetDigest());
    when(observation.incarnationDigest()).thenReturn(DIGEST);
    when(observation.acceptedAttestationDigest()).thenReturn(DIGEST);
    when(observation.payloadDigest()).thenReturn(DIGEST);
    when(observation.issuedAtEpochMillis()).thenReturn(1_000L);
    when(observation.observedAtEpochMillis()).thenReturn(1_100L);
    when(observation.expiresAtEpochMillis()).thenReturn(31_000L);
    when(observation.observationDeadline()).thenReturn(Deadline.after(30, TimeUnit.SECONDS));
    return observation;
  }

  private static <T> RedisFuture<T> future(T value) throws Exception {
    RedisFuture<T> future = mock(RedisFuture.class);
    when(future.get(anyLong(), any(TimeUnit.class))).thenReturn(value);
    return future;
  }
}
