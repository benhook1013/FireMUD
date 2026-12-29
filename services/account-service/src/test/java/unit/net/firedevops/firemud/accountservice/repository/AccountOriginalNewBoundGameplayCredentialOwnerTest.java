package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionCallerVerifier;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationSigner;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationTokenRegistry;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewCredentialRequest;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AccountOriginalNewBoundGameplayCredentialOwnerTest {
  @AfterEach
  void clearTransactionContext() {
    TransactionSynchronizationManager.clear();
  }

  @Test
  void bothIssueApisRefuseAmbientTransactionsBeforeCallerVerificationOrSourceReads() {
    DataSource dataSource = mock(DataSource.class);
    AccountGameplayAdmissionCallerVerifier callerVerifier = mock();
    AccountGameplayDelegationSigner signer = mock();
    AccountGameplayDelegationTokenRegistry tokenRegistry = mock();
    AccountResponseEnvelopeCryptography responseCryptography = mock();
    var owner =
        new AccountOriginalNewBoundGameplayCredentialOwner(
            dataSource,
            "test",
            callerVerifier,
            signer,
            tokenRegistry,
            responseCryptography,
            Clock.fixed(Instant.parse("2026-10-27T00:00:00Z"), ZoneOffset.UTC));
    var peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/game-session-service").orElseThrow();
    OriginalNewCredentialRequest request = mock();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() -> {
          assertThatThrownBy(() -> owner.issue("unlogged-test-token", null))
              .isInstanceOf(StatusRuntimeException.class)
              .satisfies(failure ->
                  assertThat(Status.fromThrowable(failure).getCode())
                      .isEqualTo(Status.Code.FAILED_PRECONDITION));
          assertThatThrownBy(() -> owner.issue(request))
              .isInstanceOf(StatusRuntimeException.class)
              .satisfies(failure ->
                  assertThat(Status.fromThrowable(failure).getCode())
                      .isEqualTo(Status.Code.FAILED_PRECONDITION));
        });
    verifyNoInteractions(dataSource, callerVerifier, signer, tokenRegistry, responseCryptography);
  }

  @Test
  void expiryDuringFallbackEndsBothBatchAndExactAnswers() {
    var fast = lineage();
    var exact = lineage();
    var current = lineage();
    var clock = mock(Clock.class);
    when(clock.millis()).thenReturn(1000L);
    var result =
        new AccountOriginalNewLineageCheckRepository.Result(
            Set.of(fast, current),
            Set.of(),
            Set.of(exact),
            Map.of(fast, 1100L, exact, 1100L, current, 1101L));

    var answer =
        AccountOriginalNewBoundGameplayCredentialOwner.completeLineageCheck(
            result, clock, (candidate, cutoff) -> when(clock.millis()).thenReturn(1100L));

    assertThat(answer.active()).containsExactly(current);
    assertThat(answer.ended()).containsExactlyInAnyOrder(fast, exact);
  }

  @Test
  void blockedExactFallbackLeavesCollectedAnswersAndResponseMargin() throws Exception {
    var batchActive = lineage();
    var batchEnded = lineage();
    var exactActive = lineage();
    var exactEnded = lineage();
    var blocked = lineage();
    var notStarted = lineage();
    var result =
        new AccountOriginalNewLineageCheckRepository.Result(
            Set.of(batchActive),
            Set.of(batchEnded),
            new LinkedHashSet<>(List.of(exactActive, exactEnded, blocked, notStarted)),
            Map.of(batchActive, Long.MAX_VALUE, exactActive, Long.MAX_VALUE));
    var release = new Semaphore(0);
    var entered = new CountDownLatch(1);
    var exited = new CountDownLatch(1);
    var workerCancelled = new AtomicBoolean();
    // The parent deadline's ticker stays controlled; the bounded get still
    // waits in real time for the blocked worker, using only the derived budget.
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return 0L;
          }
        };
    try (var caller =
        Context.current()
            .withDeadline(
                Deadline.after(1_200, TimeUnit.MILLISECONDS, ticker),
                controlledDeadlineScheduler())) {
      var answer =
          caller.call(() ->
              AccountOriginalNewBoundGameplayCredentialOwner.completeLineageCheck(
                  result,
                  Clock.systemUTC(),
                  (candidate, cutoff) -> {
                    assertThat(cutoff.timeRemaining(TimeUnit.MILLISECONDS)).isEqualTo(700L);
                    if (candidate.equals(exactActive)) return;
                    if (candidate.equals(exactEnded)) {
                      throw new AccountOriginalNewBoundGameplayCredentialOwner
                          .LineageNotActiveException();
                    }
                    if (candidate.equals(blocked)) {
                      entered.countDown();
                      try {
                        release.acquireUninterruptibly();
                        workerCancelled.set(Context.current().isCancelled());
                      } finally {
                        exited.countDown();
                      }
                      return;
                    }
                    throw new AssertionError("Fallback started after the response budget");
                  }));
      assertThat(entered.getCount()).isZero();
      assertThat(exited.getCount()).isEqualTo(1L);
      assertThat(answer.active()).containsExactlyInAnyOrder(batchActive, exactActive);
      assertThat(answer.ended()).containsExactlyInAnyOrder(batchEnded, exactEnded);
      assertThat(caller.getDeadline().timeRemaining(TimeUnit.MILLISECONDS)).isEqualTo(1_200L);
      assertThat(caller.isCancelled()).isFalse();
      release.release();
      assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(workerCancelled).isTrue();
    } finally {
      release.release();
    }
  }

  private static OriginalNewLineage lineage() {
    return new OriginalNewLineage(
        UUID.randomUUID(), UUID.randomUUID(), 1, "a".repeat(64), "b".repeat(64), 1, 1);
  }

  @Test
  void cancelledBatchReadsKeepSharedSlotsUntilLateConnectionsClose() throws Exception {
    var pool = mock(DataSource.class);
    var borrowing = new CountDownLatch(4);
    var closing = new CountDownLatch(4);
    var allowBorrow = new Semaphore(0);
    var allowClose = new Semaphore(0);
    var borrowers = new ConcurrentLinkedQueue<Thread>();
    var loans = new ConcurrentLinkedQueue<Connection>();
    for (int i = 0; i < 4; i++) {
      var loan = mock(Connection.class);
      doAnswer(
              ignored -> {
                closing.countDown();
                allowClose.acquireUninterruptibly();
                return null;
              })
          .when(loan)
          .close();
      loans.add(loan);
    }
    when(pool.getConnection())
        .thenAnswer(ignored -> {
          borrowers.add(Thread.currentThread());
          var loan = loans.poll();
          if (loan == null) throw new SQLException("Unexpected fifth borrow");
          borrowing.countDown();
          allowBorrow.acquireUninterruptibly();
          return loan;
        });
    var owner =
        new AccountOriginalNewBoundGameplayCredentialOwner(
            pool,
            "test",
            mock(AccountGameplayAdmissionCallerVerifier.class),
            mock(AccountGameplayDelegationSigner.class),
            mock(AccountGameplayDelegationTokenRegistry.class),
            mock(AccountResponseEnvelopeCryptography.class),
            Clock.systemUTC());
    var peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/game-session-service").orElseThrow();
    var authenticated = Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer);
    var lineage = lineage();
    try (var handlers = Executors.newFixedThreadPool(4);
        var caller = authenticated.withCancellation()) {
      try {
        var calls = new ArrayList<Future<?>>();
        for (int i = 0; i < 4; i++) {
          calls.add(
              handlers.submit(() -> caller.call(() -> owner.checkLineages(List.of(lineage)))));
        }
        assertThat(borrowing.await(4, TimeUnit.SECONDS)).isTrue();
        caller.cancel(null);
        // The callers must return even though the pool ignores interruption.
        for (var call : calls) {
          assertThatThrownBy(() -> call.get(4, TimeUnit.SECONDS))
              .isInstanceOf(ExecutionException.class)
              .cause()
              .isInstanceOf(IllegalStateException.class)
              .hasMessage("Original-new bound gameplay credential is unavailable");
        }
        allowBorrow.release(4);
        assertThat(closing.await(4, TimeUnit.SECONDS)).isTrue();
        // A fresh exact read must still see all four slots in use during cleanup.
        assertThatThrownBy(() -> authenticated.run(() -> owner.requireActiveLineage(lineage)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Original-new bound gameplay credential is unavailable");
        assertThat(borrowers).hasSize(4);
      } finally {
        allowBorrow.release(4);
        allowClose.release(4);
      }
    } finally {
      for (var borrower : borrowers) {
        borrower.join(TimeUnit.SECONDS.toMillis(4));
        assertThat(borrower.isAlive()).isFalse();
      }
    }
  }

  @Test
  void cancelledLineageCallerDoesNotAcquireSqlOrReadRegistry() {
    DataSource dataSource = mock(DataSource.class);
    AccountGameplayAdmissionCallerVerifier callerVerifier = mock();
    AccountGameplayDelegationSigner signer = mock();
    AccountGameplayDelegationTokenRegistry tokenRegistry = mock();
    AccountResponseEnvelopeCryptography responseCryptography = mock();
    var owner =
        new AccountOriginalNewBoundGameplayCredentialOwner(
            dataSource,
            "test",
            callerVerifier,
            signer,
            tokenRegistry,
            responseCryptography,
            Clock.fixed(Instant.parse("2026-10-27T00:00:00Z"), ZoneOffset.UTC));
    var peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/game-session-service").orElseThrow();
    OriginalNewLineage lineage = mock();
    try (var caller =
        Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer).withCancellation()) {
      caller.cancel(null);
      caller.run(() -> {
        assertThatThrownBy(() -> owner.requireActiveLineage(lineage))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Original-new bound gameplay credential is unavailable");
        assertThatThrownBy(() -> owner.checkLineages(List.of(lineage)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Original-new bound gameplay credential is unavailable");
      });
    }
    verifyNoInteractions(dataSource, callerVerifier, signer, tokenRegistry, responseCryptography);
  }

  @Test
  void lineageReadRefreshesTheRemainingDeadlineBeforeEachSourceStage() {
    var now = new AtomicLong();
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return now.get();
          }
        };
    Deadline operationDeadline = Deadline.after(2, TimeUnit.SECONDS, ticker);
    DSLContext dsl = mock();
    var scheduler = controlledDeadlineScheduler();
    try (var caller =
        Context.current().withDeadline(Deadline.after(10, TimeUnit.SECONDS, ticker), scheduler)) {
      caller.run(() -> {
        AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(dsl, operationDeadline);
        now.set(TimeUnit.MILLISECONDS.toNanos(1_500));
        AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(dsl, operationDeadline);
        now.set(TimeUnit.SECONDS.toNanos(2));
        assertThatThrownBy(() ->
                AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(
                    dsl, operationDeadline))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Original-new bound gameplay credential is unavailable");
      });
    }
    verify(dsl).fetch(AccountOriginalNewBoundGameplayCredentialOwner.LINEAGE_TIMEOUT_SQL, 2000L);
    verify(dsl).fetch(AccountOriginalNewBoundGameplayCredentialOwner.LINEAGE_TIMEOUT_SQL, 500L);
    verifyNoMoreInteractions(dsl);
  }

  @Test
  void lineageReadHonorsEarlierCallerDeadline() {
    var now = new AtomicLong();
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return now.get();
          }
        };
    Deadline operationDeadline = Deadline.after(2, TimeUnit.SECONDS, ticker);
    DSLContext dsl = mock();
    var scheduler = controlledDeadlineScheduler();
    try (var caller =
        Context.current().withDeadline(Deadline.after(1, TimeUnit.SECONDS, ticker), scheduler)) {
      caller.run(() -> {
        AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(dsl, operationDeadline);
        now.set(TimeUnit.MILLISECONDS.toNanos(750));
        AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(dsl, operationDeadline);
        now.set(TimeUnit.SECONDS.toNanos(1));
        assertThatThrownBy(() ->
                AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(
                    dsl, operationDeadline))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Original-new bound gameplay credential is unavailable");
      });
    }
    verify(dsl).fetch(AccountOriginalNewBoundGameplayCredentialOwner.LINEAGE_TIMEOUT_SQL, 1000L);
    verify(dsl).fetch(AccountOriginalNewBoundGameplayCredentialOwner.LINEAGE_TIMEOUT_SQL, 250L);
    verifyNoMoreInteractions(dsl);
  }

  // gRPC schedules cancellation on the supplied scheduler using a delay sampled from the ticker.
  // A real executor would expire a caller while this test's controlled ticker is still unchanged.
  private static ScheduledExecutorService controlledDeadlineScheduler() {
    var scheduler = mock(ScheduledExecutorService.class);
    doReturn(mock(ScheduledFuture.class))
        .when(scheduler)
        .schedule(any(Runnable.class), anyLong(), any());
    return scheduler;
  }

  @Test
  void lineageReadCancellationDuringTimeoutSetupStopsBeforeTheSourceRead() {
    Deadline operationDeadline =
        Deadline.after(
            2,
            TimeUnit.SECONDS,
            new Deadline.Ticker() {
              @Override
              public long nanoTime() {
                return 0L;
              }
            });
    try (var caller = Context.current().withCancellation()) {
      DSLContext dsl =
          mock(
              DSLContext.class,
              invocation -> {
                caller.cancel(null);
                return null;
              });
      caller.run(() ->
          assertThatThrownBy(() ->
                  AccountOriginalNewBoundGameplayCredentialOwner.stopWithCaller(
                      dsl, operationDeadline))
              .isInstanceOf(IllegalStateException.class)
              .hasMessage("Original-new bound gameplay credential is unavailable"));
      verify(dsl).fetch(AccountOriginalNewBoundGameplayCredentialOwner.LINEAGE_TIMEOUT_SQL, 2000L);
      verifyNoMoreInteractions(dsl);
    }
  }

  @Test
  void finalConfirmationFailsClosedUntilProtectedGsReadbackIsWired() {
    DataSource dataSource = mock(DataSource.class);
    AccountGameplayAdmissionCallerVerifier callerVerifier =
        mock(AccountGameplayAdmissionCallerVerifier.class);
    AccountGameplayDelegationSigner signer = mock(AccountGameplayDelegationSigner.class);
    AccountGameplayDelegationTokenRegistry tokenRegistry =
        mock(AccountGameplayDelegationTokenRegistry.class);
    AccountResponseEnvelopeCryptography responseCryptography =
        mock(AccountResponseEnvelopeCryptography.class);
    var owner =
        new AccountOriginalNewBoundGameplayCredentialOwner(
            dataSource,
            "test",
            callerVerifier,
            signer,
            tokenRegistry,
            responseCryptography,
            Clock.fixed(Instant.parse("2026-10-27T00:00:00Z"), ZoneOffset.UTC));

    assertThatThrownBy(() -> owner.confirmOriginalFinalAdmission("unlogged-test-token", null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Original-new bound gameplay credential is unavailable");
    verifyNoInteractions(dataSource, callerVerifier, signer, tokenRegistry, responseCryptography);
  }
}
