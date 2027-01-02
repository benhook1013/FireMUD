package net.firedevops.firemud.gamesession.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.grpc.Context;
import io.grpc.Deadline;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import net.firedevops.firemud.account.v1.AuthenticateRequest;
import net.firedevops.firemud.account.v1.InitialGameplayLoginTokenWitness;
import net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest;
import net.firedevops.firemud.common.persistence.LoginAttemptCleanup;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayLoginAccountClient;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginDisposalResult;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginDisposalResult.Disposition;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginDisposalResult.ProofKind;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginJournalSnapshot;
import net.firedevops.firemud.gamesession.repository.InitialGameplayLoginCoordinationJournalRepository;
import net.firedevops.firemud.gamesession.repository.InitialGameplayLoginCoordinationJournalRepository.AbandonmentClaim;
import net.firedevops.firemud.gamesession.repository.InitialGameplayLoginCoordinationJournalRepository.JournalConflictException;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginAttemptClosure.AcknowledgedClosure;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCleanupOwner.CleanupObservation;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCleanupOwner.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Controlled journal/closure/client interface proof, not PostgreSQL, Redis, mTLS or custody proof.
 */
class InitialGameplayLoginCleanupOwnerTest {
  private static final InitialGameplayLoginAttemptCoordinates ORIGINAL =
      new InitialGameplayLoginAttemptCoordinates(uuid(1), uuid(2), 7);
  private static final UUID OPERATION = uuid(3);
  private static final AbandonmentClaim CLAIM =
      new AbandonmentClaim(ORIGINAL, OffsetDateTime.MIN, OffsetDateTime.MAX);

  @AfterEach
  void clearTransactions() {
    TransactionSynchronizationManager.clear();
  }

  @Test
  void reservationRequiresCommitAndIndependentReadbackAndDoesNotDispatchAuthentication() {
    Fixture fixture = new Fixture();
    assertThat(fixture.owner.reserve(ORIGINAL)).isEqualTo(fixture.snapshot);
    assertThat(fixture.events).containsExactly("reserve", "commit", "read");
    verifyNoInteractions(fixture.closure, fixture.account);
  }

  @ParameterizedTest
  @ValueSource(strings = {"commit", "readback", "changed"})
  void failedReservationNeverSuppliesACommittedReservation(String failure) {
    Fixture fixture = new Fixture();
    if (failure.equals("commit")) {
      fixture.transactions.failCommit = true;
    } else if (failure.equals("readback")) {
      doReturn(Optional.empty()).when(fixture.journal).readCommitted(ORIGINAL);
    } else {
      doReturn(
              Optional.of(
                  snapshot(
                      new InitialGameplayLoginAttemptCoordinates(uuid(8), uuid(2), 7),
                      false,
                      Optional.empty(),
                      Optional.empty(),
                      Optional.empty())))
          .when(fixture.journal)
          .readCommitted(ORIGINAL);
    }
    assertThatThrownBy(() -> fixture.owner.reserve(ORIGINAL))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(fixture.closure, fixture.account);
  }

  @Test
  void commitsAbandonmentBeforeQualifiedClosureAndFrozenRequestBeforeAccountOutsideTransactions() {
    Fixture fixture = new Fixture();
    fixture.response = receipt(Disposition.RETIRED);
    var observation = fixture.owner.abandonAndRetire(ORIGINAL);
    assertThat(observation.status()).isEqualTo(Status.ACCOUNT_RETIRED);
    assertThat(fixture.events)
        .containsExactly(
            "abandon", "commit", "read", "closure", "freeze", "commit", "read", "account",
            "receipt", "commit", "read");
    assertThat(fixture.snapshot.abandoned()).isTrue();
    assertThat(fixture.snapshot.frozenRetirementRequest().orElseThrow().hasTokenWitness())
        .isFalse();
    assertThat(fixture.snapshot.retainedReceipt()).contains(fixture.response);
    verify(fixture.account, never())
        .authenticate(any(AuthenticateRequest.class), any(BooleanSupplier.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"unavailable", "lost-ack", "absent", "changed", "reset"})
  void unqualifiedClosureRetainsAbandonmentAndCannotDispatchAccount(String reason) {
    Fixture fixture = new Fixture();
    if (reason.equals("changed")) {
      doAnswer(
              invocation -> {
                Function<AcknowledgedClosure, CleanupObservation> continuation =
                    invocation.getArgument(1);
                return Optional.of(
                    continuation.apply(
                        new AcknowledgedClosure(
                            new InitialGameplayLoginAttemptCoordinates(uuid(8), uuid(9), 8))));
              })
          .when(fixture.closure)
          .withAcknowledgedClosure(any(), any());
    } else if (reason.equals("absent") || reason.equals("lost-ack")) {
      doReturn(Optional.empty()).when(fixture.closure).withAcknowledgedClosure(any(), any());
    } else {
      doThrow(new IllegalStateException("Controlled unqualified closure"))
          .when(fixture.closure)
          .withAcknowledgedClosure(any(), any());
    }
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    assertThat(fixture.snapshot.abandoned()).isTrue();
    assertThat(fixture.snapshot.frozenRetirementRequest()).isEmpty();
    verifyNoInteractions(fixture.account);
  }

  @ParameterizedTest
  @ValueSource(strings = {"abandon-commit", "abandon-read", "freeze-commit", "freeze-read"})
  void uncertainDurableBoundaryStopsItsFollowingDispatch(String failure) {
    Fixture fixture = new Fixture();
    if (failure.equals("abandon-commit")) {
      fixture.transactions.failCommit = true;
    } else if (failure.equals("abandon-read")) {
      doReturn(Optional.empty()).when(fixture.journal).readCommitted(ORIGINAL);
    } else if (failure.equals("freeze-commit")) {
      fixture.transactions.failAtCommit = 2;
    } else {
      doAnswer(invocation ->
              fixture.snapshot.frozenRetirementRequest().isPresent()
                  ? Optional.empty()
                  : Optional.of(fixture.snapshot))
          .when(fixture.journal)
          .readCommitted(ORIGINAL);
    }
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    verifyNoInteractions(fixture.account);
    if (failure.startsWith("abandon")) {
      verifyNoInteractions(fixture.closure);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"CONFLICT", "UNAVAILABLE"})
  void heldCleanupLogsOnlyFixedFailureCategory(String reason) {
    Fixture fixture = new Fixture();
    String sensitiveMessage = "private SQL and caller evidence diagnostic";
    RuntimeException failure =
        reason.equals("CONFLICT")
            ? new JournalConflictException()
            : new IllegalStateException(sensitiveMessage);
    doThrow(failure).when(fixture.journal).abandon(ORIGINAL);
    Logger logger = (Logger) LoggerFactory.getLogger(InitialGameplayLoginCleanupOwner.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);

    try {
      CleanupObservation observation = fixture.owner.abandonAndRetire(ORIGINAL);
      assertThat(observation.status()).isEqualTo(Status.HELD);
      assertThat(observation.coordinates()).isEqualTo(ORIGINAL);
      assertThat(appender.list).hasSize(1);
      ILoggingEvent event = appender.list.getFirst();
      assertThat(event.getFormattedMessage())
          .startsWith(
              "Initial LOGIN cleanup operation=ABANDON_AND_RETIRE reason=" + reason + " causes=")
          .doesNotContain(
              sensitiveMessage,
              ORIGINAL.requestId().toString(),
              ORIGINAL.callerContextId().toString());
      assertThat(event.getArgumentArray()).hasSize(2).startsWith(reason);
      assertThat(event.getThrowableProxy()).isNull();
      verify(fixture.journal).abandon(ORIGINAL);
      verifyNoInteractions(fixture.closure, fixture.account);
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void secretLossUsesOnlyOriginalCoordinatesAndKeepsAccountPendingAcrossRedrives() {
    Fixture fixture = new Fixture();
    var first = fixture.owner.abandonAndRetire(ORIGINAL);
    var second = fixture.owner.abandonAndRetire(ORIGINAL);
    assertThat(first.status()).isEqualTo(Status.ACCOUNT_PENDING);
    assertThat(second.status()).isEqualTo(Status.ACCOUNT_PENDING);
    assertThat(second.priorRetainedReceipt()).contains(fixture.response);
    assertThat(fixture.snapshot.abandoned()).isTrue();
    assertThat(fixture.snapshot.verifiedWitness()).isEmpty();
    verify(fixture.account, times(2))
        .retireInitialGameplayLogin(InitialGameplayLoginJournalSnapshot.request(ORIGINAL, null));
    verify(fixture.account, never())
        .authenticate(any(AuthenticateRequest.class), any(BooleanSupplier.class));
  }

  @Test
  void witnessAbsenceFreezesBeforeLostDispatchAndLateEvidenceCannotUpgradeRetry() {
    Fixture fixture = new Fixture();
    doThrow(new IllegalStateException("Controlled lost response"))
        .when(fixture.account)
        .retireInitialGameplayLogin(any());
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    RetireInitialGameplayLoginRequest originalRequest =
        fixture.snapshot.frozenRetirementRequest().orElseThrow();
    fixture.snapshot =
        snapshot(
            ORIGINAL,
            true,
            Optional.of(witness()),
            fixture.snapshot.frozenRetirementRequest(),
            Optional.empty());
    doReturn(fixture.response).when(fixture.account).retireInitialGameplayLogin(any());
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.ACCOUNT_PENDING);
    assertThat(fixture.snapshot.verifiedWitness()).contains(witness());
    assertThat(fixture.snapshot.frozenRetirementRequest()).contains(originalRequest);
    assertThat(originalRequest.hasTokenWitness()).isFalse();
    verify(fixture.account, times(2)).retireInitialGameplayLogin(originalRequest);
  }

  @Test
  void completeWitnessFreezesWithoutRetainingCredentialOrAuthenticationResponse() {
    Fixture fixture = new Fixture();
    fixture.snapshot =
        snapshot(ORIGINAL, false, Optional.of(witness()), Optional.empty(), Optional.empty());
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.ACCOUNT_PENDING);
    assertThat(fixture.snapshot.frozenRetirementRequest().orElseThrow().getTokenWitness())
        .isEqualTo(witness());
    verify(fixture.account)
        .retireInitialGameplayLogin(
            InitialGameplayLoginJournalSnapshot.request(ORIGINAL, witness()));
  }

  @Test
  void terminalRedriveCallsAccountAgainRatherThanReplayingTheJournalReceipt() {
    Fixture fixture = new Fixture();
    fixture.response = receipt(Disposition.RETIRED);
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.ACCOUNT_RETIRED);
    fixture.events.clear();
    var redrive = fixture.owner.abandonAndRetire(ORIGINAL);
    assertThat(redrive.priorRetainedReceipt()).contains(fixture.response);
    assertThat(redrive.currentCallReceipt()).contains(fixture.response);
    assertThat(fixture.events).contains("closure", "account");
    // The existing client/Account contract owns real marker reassertion; this proves it is invoked.
    verify(fixture.account, times(2)).retireInitialGameplayLogin(any());
    verify(fixture.closure, times(2)).withAcknowledgedClosure(any(), any());
  }

  @Test
  void unavailableTerminalRedriveKeepsPriorReceiptSeparateFromCurrentAvailability() {
    Fixture fixture = new Fixture();
    fixture.response = receipt(Disposition.RETIRED);
    fixture.owner.abandonAndRetire(ORIGINAL);
    doThrow(new IllegalStateException("Unavailable"))
        .when(fixture.account)
        .retireInitialGameplayLogin(any());
    var redrive = fixture.owner.abandonAndRetire(ORIGINAL);
    assertThat(redrive.status()).isEqualTo(Status.HELD);
    assertThat(redrive.priorRetainedReceipt()).contains(fixture.response);
    assertThat(redrive.currentCallReceipt()).isEmpty();
    assertThat(fixture.snapshot.retainedReceipt()).contains(fixture.response);
  }

  @ParameterizedTest
  @ValueSource(strings = {"operation", "coordinates", "pair", "pending-downgrade"})
  void changedAccountReplayDoesNotReplaceTheOriginalTerminalReceipt(String change) {
    Fixture fixture = new Fixture();
    fixture.response = receipt(Disposition.RETIRED);
    fixture.owner.abandonAndRetire(ORIGINAL);
    var retained = fixture.snapshot.retainedReceipt();
    fixture.response =
        switch (change) {
          case "operation" ->
              new InitialGameplayLoginDisposalResult(
                  uuid(1), uuid(2), uuid(9), Disposition.RETIRED, ProofKind.PHYSICAL_TOKEN_DENIAL);
          case "coordinates" ->
              new InitialGameplayLoginDisposalResult(
                  uuid(8),
                  uuid(2),
                  OPERATION,
                  Disposition.RETIRED,
                  ProofKind.PHYSICAL_TOKEN_DENIAL);
          case "pair" -> receipt(Disposition.NO_TOKEN);
          case "pending-downgrade" -> receipt(Disposition.PENDING);
          default -> throw new AssertionError(change);
        };
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    assertThat(fixture.snapshot.retainedReceipt()).isEqualTo(retained);
    verify(fixture.journal, times(1)).recordDisposalReceipt(any(), any());
  }

  @Test
  void receiptCommitLossDoesNotReportSuccessfulCurrentCompletion() {
    Fixture fixture = new Fixture();
    fixture.response = receipt(Disposition.RETIRED);
    fixture.transactions.failAtCommit = 3;
    var observation = fixture.owner.abandonAndRetire(ORIGINAL);
    assertThat(observation.status()).isEqualTo(Status.HELD);
    assertThat(observation.currentCallReceipt()).isEmpty();
    verify(fixture.account).retireInitialGameplayLogin(any());
    verify(fixture.closure, never()).forget(any());
  }

  @Test
  void ambientTransactionCannotSpanRemoteCalls() {
    Fixture fixture = new Fixture();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    assertThatThrownBy(() -> fixture.owner.abandonAndRetire(ORIGINAL))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> fixture.owner.reserve(ORIGINAL))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(fixture.journal, fixture.closure, fixture.account);
  }

  @Test
  void finishedLoginCleanupCanStartWhileTheRetirementSweepIsBlocked() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var retentionStarted = new CountDownLatch(1);
    var finished = new CountDownLatch(1);
    var owner = mock(InitialGameplayLoginCleanupOwner.class);
    when(owner.resumeUnfinished())
        .thenAnswer(invocation -> {
          entered.countDown();
          if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Blocked scheduler");
          finished.countDown();
          return 0;
        });
    var sweep = new InitialGameplayLoginCleanupSweep(owner::resumeUnfinished);
    try {
      var retention =
          new LoginAttemptCleanup(
              new SimpleMeterRegistry(),
              "game.session",
              (time, id) -> {
                retentionStarted.countDown();
                return new LoginAttemptCleanup.Page(0, 0, null, null);
              });
      sweep.start();
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      sweep.start();
      retention.schedule();
      assertThat(retentionStarted.await(5, TimeUnit.SECONDS)).isTrue();
      verify(owner).resumeUnfinished();
    } finally {
      release.countDown();
    }
    assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void aHeldRetirementIsResumedFromTheJournalUntilAccountIsTerminal() {
    Fixture fixture = new Fixture();
    when(fixture.journal.claimDueAbandonments(64)).thenReturn(List.of(CLAIM));
    doReturn(Optional.empty())
        .doAnswer(invocation -> {
          Function<AcknowledgedClosure, CleanupObservation> continuation =
              invocation.getArgument(1);
          return Optional.of(continuation.apply(new AcknowledgedClosure(ORIGINAL)));
        })
        .when(fixture.closure)
        .withAcknowledgedClosure(any(), any());
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);

    assertThat(fixture.owner.resumeUnfinished()).isEqualTo(1); // Account still answers PENDING.
    fixture.response = receipt(Disposition.RETIRED);
    assertThat(fixture.owner.resumeUnfinished()).isZero();
    assertThat(fixture.snapshot.retainedReceipt()).contains(fixture.response);
  }

  @Test
  void onlyATerminalAnswerLetsTheClosedRecordGoAndAFailureToRemoveItChangesNothing() {
    Fixture fixture = new Fixture();
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.ACCOUNT_PENDING);
    verify(fixture.closure, never()).forget(any());
    fixture.response =
        new InitialGameplayLoginDisposalResult(
            fixture.response.requestId(),
            fixture.response.callerContextId(),
            fixture.response.disposalOperationId(),
            Disposition.EXPIRED,
            ProofKind.GUARD_WINDOW_ELAPSED);
    doThrow(new IllegalStateException("Controlled Redis failure"))
        .when(fixture.closure)
        .forget(ORIGINAL);
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.ACCOUNT_EXPIRED);
    verify(fixture.closure).forget(ORIGINAL);
    assertThat(fixture.snapshot.retainedReceipt()).contains(fixture.response);
  }

  @Test
  void anAbandonmentTheJournalCouldNotRecordIsRecordedBeforeAccountIsAsked() {
    Fixture fixture = new Fixture();
    fixture.response = receipt(Disposition.RETIRED);
    fixture.failAbandon = true;
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    assertThat(fixture.owner.resumeUnfinished()).isEqualTo(1);
    assertThat(fixture.snapshot.abandoned()).isFalse();
    verifyNoInteractions(fixture.account);

    fixture.failAbandon = false;
    fixture.events.clear();
    assertThat(fixture.owner.resumeUnfinished()).isZero();
    assertThat(fixture.events.indexOf("abandon")).isNotNegative();
    assertThat(fixture.events.indexOf("abandon")).isLessThan(fixture.events.indexOf("account"));
    assertThat(fixture.snapshot.retainedReceipt()).contains(fixture.response);
  }

  @Test
  void anAttemptThatWasNeverReservedIsForgottenOnceTheJournalAnswers() {
    Fixture fixture = new Fixture();
    fixture.failAbandon = true;
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    doThrow(new IllegalStateException("Controlled journal failure"))
        .doReturn(Optional.empty())
        .when(fixture.journal)
        .readCommitted(ORIGINAL);

    assertThat(fixture.owner.resumeUnfinished()).isEqualTo(1);
    assertThat(fixture.owner.resumeUnfinished()).isZero();
    clearInvocations(fixture.journal);
    assertThat(fixture.owner.resumeUnfinished()).isZero();
    verify(fixture.journal, never()).abandon(any());
    verifyNoInteractions(fixture.account);
  }

  @Test
  void anAttemptRecordedByTheSweepButStillPendingIsTriedAndCountedOnce() {
    Fixture fixture = new Fixture();
    fixture.failAbandon = true;
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    fixture.failAbandon = false;
    when(fixture.journal.claimDueAbandonments(63)).thenReturn(List.of(CLAIM));
    fixture.events.clear();

    assertThat(fixture.owner.resumeUnfinished()).isEqualTo(1);
    assertThat(fixture.events).containsOnlyOnce("account");
  }

  @Test
  void anAbandonmentWhoseCommitWasNotAcknowledgedIsRetriedByThisProcess() {
    Fixture fixture = new Fixture();
    fixture.response = receipt(Disposition.RETIRED);
    fixture.transactions.failCommit = true;
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    assertThat(fixture.owner.resumeUnfinished()).isEqualTo(1);
    verifyNoInteractions(fixture.account);

    fixture.transactions.failCommit = false;
    assertThat(fixture.owner.resumeUnfinished()).isZero();
    assertThat(fixture.snapshot.retainedReceipt()).contains(fixture.response);
    fixture.events.clear();
    assertThat(fixture.owner.resumeUnfinished()).isZero();
    assertThat(fixture.events).isEmpty();
  }

  @Test
  void slowLocalAccountRetryLeavesTimeForUnrelatedDurableRetirement() {
    Fixture fixture = new Fixture();
    fixture.failAbandon = true;
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    fixture.failAbandon = false;
    var durable = new InitialGameplayLoginAttemptCoordinates(uuid(8), uuid(9), 8);
    var durableRequest = prepareDurable(fixture, durable);
    var localRequest = InitialGameplayLoginJournalSnapshot.request(ORIGINAL, null);
    doAnswer(
            invocation -> {
              var deadline = Context.current();
              var expired = new CountDownLatch(1);
              Context.CancellationListener listener = ignored -> expired.countDown();
              deadline.addListener(listener, Runnable::run);
              try {
                assertThat(expired.await(8, TimeUnit.SECONDS)).isTrue();
              } finally {
                deadline.removeListener(listener);
              }
              throw io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException();
            })
        .when(fixture.account)
        .retireInitialGameplayLogin(localRequest);

    assertThat(fixture.owner.resumeUnfinished()).isEqualTo(1);
    verify(fixture.account).retireInitialGameplayLogin(localRequest);
    verify(fixture.account).retireInitialGameplayLogin(durableRequest);
    verify(fixture.journal).recordDisposalReceipt(eq(durable), any());
  }

  @Test
  void localRowLockDefersItsOriginalWithoutConsumingDurableQueueTurn() {
    Fixture fixture = new Fixture();
    fixture.failAbandon = true;
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    fixture.failAbandon = false;
    var durable = new InitialGameplayLoginAttemptCoordinates(uuid(8), uuid(9), 8);
    var durableRequest = prepareDurable(fixture, durable);
    var localWriter = mock(InitialGameplayLoginCoordinationJournalRepository.class);
    doAnswer(
            invocation -> {
              LongSupplier lockBudget = invocation.getArgument(0);
              assertThat(lockBudget.getAsLong()).isBetween(1L, 1000L);
              return localWriter;
            })
        .when(fixture.journal)
        .withLocalLockBudget(any());
    when(localWriter.abandon(ORIGINAL))
        .thenThrow(new IllegalStateException("Controlled SQL row-lock timeout"));

    assertThat(fixture.owner.resumeUnfinished()).isEqualTo(1);
    verify(localWriter).abandon(ORIGINAL);
    verify(fixture.account, never())
        .retireInitialGameplayLogin(InitialGameplayLoginJournalSnapshot.request(ORIGINAL, null));
    verify(fixture.account).retireInitialGameplayLogin(durableRequest);
    verify(fixture.journal).recordDisposalReceipt(eq(durable), any());

    // A lock timeout does not forget the local original. It succeeds on its
    // next bounded sweep once the journal can record abandonment.
    doReturn(fixture.journal).when(fixture.journal).withLocalLockBudget(any());
    when(fixture.journal.claimDueAbandonments(63)).thenReturn(List.of());
    fixture.response = receipt(Disposition.RETIRED);
    assertThat(fixture.owner.resumeUnfinished()).isZero();
    verify(fixture.account)
        .retireInitialGameplayLogin(InitialGameplayLoginJournalSnapshot.request(ORIGINAL, null));
  }

  @Test
  void claimedDurableAttemptUsesRemainingSweepLockBudget() {
    Fixture fixture = new Fixture();
    var durable = new InitialGameplayLoginAttemptCoordinates(uuid(8), uuid(9), 8);
    var durableRequest = prepareDurable(fixture, durable);
    var ticker = mock(Deadline.Ticker.class);
    var deadline = Deadline.after(5, TimeUnit.SECONDS, ticker);
    var budget = new AtomicReference<LongSupplier>();
    doAnswer(
            invocation -> {
              budget.set(invocation.getArgument(0));
              assertThat(budget.get().getAsLong()).isEqualTo(5000);
              return fixture.journal;
            })
        .when(fixture.journal)
        .withDurableLockBudget(any());
    var claims = fixture.journal.claimDueAbandonments(63);
    assertThat(claims).hasSize(1);
    when(fixture.journal.claimDueAbandonments(64))
        .thenAnswer(invocation -> {
          when(ticker.nanoTime()).thenReturn(TimeUnit.MILLISECONDS.toNanos(4750));
          return claims;
        });
    try (var timer = Executors.newSingleThreadScheduledExecutor()) {
      assertThat(fixture.owner.drain(deadline, timer)).isZero();
    }
    assertThat(budget.get()).as("durable sweep lock budget").isNotNull();
    assertThat(budget.get().getAsLong()).isEqualTo(250);
    verify(fixture.journal).withDurableLockBudget(any());
    verify(fixture.account).retireInitialGameplayLogin(durableRequest);
    verify(fixture.journal).recordDisposalReceipt(eq(durable), any());
  }

  @Test
  void genuineAccountUnavailabilityBeforeLocalSliceExpiryStillStopsSweep() {
    Fixture fixture = new Fixture();
    fixture.failAbandon = true;
    assertThat(fixture.owner.abandonAndRetire(ORIGINAL).status()).isEqualTo(Status.HELD);
    fixture.failAbandon = false;
    doThrow(io.grpc.Status.UNAVAILABLE.asRuntimeException())
        .when(fixture.account)
        .retireInitialGameplayLogin(any());

    assertThat(fixture.owner.resumeUnfinished()).isEqualTo(1);
    verify(fixture.account).retireInitialGameplayLogin(any());
    verify(fixture.journal, never()).claimDueAbandonments(anyInt());
  }

  private static RetireInitialGameplayLoginRequest prepareDurable(
      Fixture fixture, InitialGameplayLoginAttemptCoordinates coordinates) {
    var request = InitialGameplayLoginJournalSnapshot.request(coordinates, null);
    var response =
        new InitialGameplayLoginDisposalResult(
            coordinates.requestId(),
            coordinates.callerContextId(),
            uuid(10),
            Disposition.RETIRED,
            ProofKind.PHYSICAL_TOKEN_DENIAL);
    var abandoned =
        snapshot(coordinates, true, Optional.empty(), Optional.empty(), Optional.empty());
    var frozen =
        snapshot(coordinates, true, Optional.empty(), Optional.of(request), Optional.empty());
    var retained =
        snapshot(coordinates, true, Optional.empty(), Optional.of(request), Optional.of(response));
    when(fixture.journal.claimDueAbandonments(63))
        .thenReturn(
            List.of(new AbandonmentClaim(coordinates, OffsetDateTime.MIN, OffsetDateTime.MAX)));
    doReturn(abandoned).when(fixture.journal).abandon(coordinates);
    doReturn(Optional.of(abandoned), Optional.of(frozen), Optional.of(retained))
        .when(fixture.journal)
        .readCommitted(coordinates);
    doReturn(frozen).when(fixture.journal).freezeRetirementRequest(coordinates);
    doReturn(retained).when(fixture.journal).recordDisposalReceipt(coordinates, response);
    doAnswer(
            invocation -> {
              Function<AcknowledgedClosure, CleanupObservation> continuation =
                  invocation.getArgument(1);
              return Optional.of(continuation.apply(new AcknowledgedClosure(coordinates)));
            })
        .when(fixture.closure)
        .withAcknowledgedClosure(eq(coordinates), any());
    doReturn(response).when(fixture.account).retireInitialGameplayLogin(request);
    return request;
  }

  private static InitialGameplayLoginJournalSnapshot snapshot(
      InitialGameplayLoginAttemptCoordinates coordinates,
      boolean abandoned,
      Optional<InitialGameplayLoginTokenWitness> witness,
      Optional<RetireInitialGameplayLoginRequest> request,
      Optional<InitialGameplayLoginDisposalResult> receipt) {
    return new InitialGameplayLoginJournalSnapshot(
        coordinates, abandoned, witness, request, receipt);
  }

  private static InitialGameplayLoginTokenWitness witness() {
    return InitialGameplayLoginTokenWitness.newBuilder()
        .setTokenJti(uuid(4).toString())
        .setTokenSha256("a".repeat(64))
        .setTokenGeneration(1)
        .setIssuanceFence(19)
        .build();
  }

  private static InitialGameplayLoginDisposalResult receipt(Disposition disposition) {
    return new InitialGameplayLoginDisposalResult(
        ORIGINAL.requestId(),
        ORIGINAL.callerContextId(),
        OPERATION,
        disposition,
        switch (disposition) {
          case PENDING -> ProofKind.NONE;
          case RETIRED -> ProofKind.PHYSICAL_TOKEN_DENIAL;
          case NO_TOKEN -> ProofKind.NO_ISSUANCE_BINDING;
          case EXPIRED -> ProofKind.GUARD_WINDOW_ELAPSED;
        });
  }

  private static UUID uuid(int suffix) {
    return UUID.fromString("10000000-0000-4000-8000-%012d".formatted(suffix));
  }

  private static final class Fixture {
    private final List<String> events = new ArrayList<>();
    private final InitialGameplayLoginCoordinationJournalRepository journal =
        mock(InitialGameplayLoginCoordinationJournalRepository.class);
    private final InitialGameplayLoginAttemptClosure closure =
        mock(InitialGameplayLoginAttemptClosure.class);
    private final CanonicalGameplayLoginAccountClient account =
        mock(CanonicalGameplayLoginAccountClient.class);
    private final RecordingTransactions transactions = new RecordingTransactions(events);
    private final InitialGameplayLoginCleanupOwner owner =
        new InitialGameplayLoginCleanupOwner(journal, closure, account, transactions);
    private InitialGameplayLoginJournalSnapshot snapshot =
        snapshot(ORIGINAL, false, Optional.empty(), Optional.empty(), Optional.empty());
    private InitialGameplayLoginDisposalResult response = receipt(Disposition.PENDING);
    private boolean failAbandon;

    private Fixture() {
      when(journal.withLocalLockBudget(any())).thenReturn(journal);
      when(journal.withDurableLockBudget(any())).thenReturn(journal);
      when(journal.reserve(ORIGINAL))
          .thenAnswer(invocation -> {
            assertTransaction();
            events.add("reserve");
            return snapshot;
          });
      when(journal.readCommitted(ORIGINAL))
          .thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            events.add("read");
            return Optional.of(snapshot);
          });
      when(journal.abandon(ORIGINAL))
          .thenAnswer(invocation -> {
            assertTransaction();
            if (failAbandon) throw new IllegalStateException("Controlled journal failure");
            events.add("abandon");
            snapshot =
                snapshot(
                    ORIGINAL,
                    true,
                    snapshot.verifiedWitness(),
                    snapshot.frozenRetirementRequest(),
                    snapshot.retainedReceipt());
            return snapshot;
          });
      when(journal.freezeRetirementRequest(ORIGINAL))
          .thenAnswer(invocation -> {
            assertTransaction();
            events.add("freeze");
            snapshot =
                snapshot(
                    ORIGINAL,
                    true,
                    snapshot.verifiedWitness(),
                    Optional.of(
                        snapshot
                            .frozenRetirementRequest()
                            .orElseGet(() ->
                                InitialGameplayLoginJournalSnapshot.request(
                                    ORIGINAL, snapshot.verifiedWitness().orElse(null)))),
                    snapshot.retainedReceipt());
            return snapshot;
          });
      when(journal.recordDisposalReceipt(any(), any()))
          .thenAnswer(invocation -> {
            assertTransaction();
            events.add("receipt");
            snapshot =
                snapshot(
                    ORIGINAL,
                    true,
                    snapshot.verifiedWitness(),
                    snapshot.frozenRetirementRequest(),
                    Optional.of(invocation.getArgument(1)));
            return snapshot;
          });
      when(closure.withAcknowledgedClosure(any(), any()))
          .thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(snapshot.abandoned()).isTrue();
            events.add("closure");
            Function<AcknowledgedClosure, CleanupObservation> continuation =
                invocation.getArgument(1);
            return Optional.of(continuation.apply(new AcknowledgedClosure(ORIGINAL)));
          });
      when(account.retireInitialGameplayLogin(any()))
          .thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(snapshot.frozenRetirementRequest()).contains(invocation.getArgument(0));
            events.add("account");
            return response;
          });
    }
  }

  private static void assertTransaction() {
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
    assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isFalse();
    assertThat(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
        .isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private static final class RecordingTransactions implements PlatformTransactionManager {
    private final List<String> events;
    private int commits;
    private int failAtCommit;
    private boolean failCommit;

    private RecordingTransactions(List<String> events) {
      this.events = events;
    }

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) {
      TransactionDefinition effectiveDefinition =
          definition == null ? new DefaultTransactionDefinition() : definition;
      TransactionSynchronizationManager.setActualTransactionActive(true);
      TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
          effectiveDefinition.getIsolationLevel());
      TransactionSynchronizationManager.setCurrentTransactionReadOnly(
          effectiveDefinition.isReadOnly());
      return new SimpleTransactionStatus();
    }

    @Override
    public void commit(TransactionStatus status) {
      commits++;
      TransactionSynchronizationManager.clear();
      if (failCommit || commits == failAtCommit) {
        throw new IllegalStateException("Controlled lost COMMIT acknowledgement");
      }
      events.add("commit");
    }

    @Override
    public void rollback(TransactionStatus status) {
      TransactionSynchronizationManager.clear();
    }
  }
}
