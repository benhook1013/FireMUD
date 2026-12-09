package net.firedevops.firemud.accountservice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.stripe.exception.StripeException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver.ExpectedBinding;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver.ObservedSubscription;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionProvisioner;
import net.firedevops.firemud.accountservice.repository.AccountHostingBillingPolicyRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingPlanQuote;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Disposition;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Outcome;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Preparation;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProviderDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.TransitionResult;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionCreationRecord;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionIntentRepository.FenceRejectedException;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AccountHostingSubscriptionProvisioningServiceTest {
  private final AccountHostingSubscriptionLifecycleRepository repository =
      mock(AccountHostingSubscriptionLifecycleRepository.class);
  private final StripeHostingSubscriptionProvisioner provider =
      mock(StripeHostingSubscriptionProvisioner.class);
  private final StripeHostingFirstInvoicePaymentClient firstInvoiceProvider =
      mock(StripeHostingFirstInvoicePaymentClient.class);
  private final AccountHostingFirstInvoicePaymentRepository firstInvoices =
      mock(AccountHostingFirstInvoicePaymentRepository.class);
  private final LocalTransactions transactions = new LocalTransactions();
  private final AccountHostingSubscriptionProvisioningService service =
      new AccountHostingSubscriptionProvisioningService(
          repository, provider, firstInvoiceProvider, firstInvoices, transactions);
  private final ProvisioningClaim claim = mock(ProvisioningClaim.class);

  @AfterEach
  void clearAmbient() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  private enum RefusalPoint {
    CAPTURE_EVIDENCE,
    CAPTURE_EVIDENCE_SIBLING_RETAINED,
    CAPTURE_UNEXPECTED,
    RETAINED_READBACK_EVIDENCE
  }

  @ParameterizedTest
  @EnumSource(RefusalPoint.class)
  void onlyExpectedProviderCaptureRefusalDefersTheOriginalClaim(RefusalPoint point)
      throws Exception {
    var dispatch = mock(ProviderDispatch.class);
    when(dispatch.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(dispatch);
    when(repository.readProviderDispatch(dispatch)).thenReturn(dispatch);
    var located = mock(StripeHostingSubscriptionProvisioner.Located.class);
    when(located.observation()).thenReturn(mock(ObservedSubscription.class));
    when(located.providerSubscriptionId()).thenReturn("sub_original");
    when(provider.provision(dispatch)).thenReturn(located);
    var refusal =
        point == RefusalPoint.CAPTURE_UNEXPECTED
            ? new IllegalStateException("unexpected programming error")
            : new StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused();
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    if (point == RefusalPoint.RETAINED_READBACK_EVIDENCE) {
      when(firstInvoiceProvider.capture(dispatch, "sub_original")).thenReturn(observed);
      when(firstInvoices.retainAwaitingPayment(dispatch, "sub_original", observed))
          .thenReturn(mock(AccountHostingFirstInvoicePayment.class));
      when(firstInvoices.findPayableAwaitingPayment(claim)).thenReturn(null).thenThrow(refusal);
    } else {
      when(firstInvoiceProvider.capture(dispatch, "sub_original")).thenThrow(refusal);
    }
    if (point == RefusalPoint.CAPTURE_EVIDENCE) {
      when(repository.deferUnresolved(claim)).thenReturn(Disposition.WAITING);
      assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
          .isEqualTo(
              new AccountHostingSubscriptionProvisioningService.Pending(
                  Disposition.WAITING,
                  new StripeHostingSubscriptionProvisioner.Pending(
                      "FIRST_INVOICE_UNRESOLVED", null)));
      verify(repository).deferUnresolved(claim);
    } else if (point == RefusalPoint.CAPTURE_EVIDENCE_SIBLING_RETAINED) {
      var siblingInvoice = mock(AccountHostingFirstInvoicePayment.class);
      when(firstInvoices.findPayableAwaitingPayment(claim)).thenReturn(null, siblingInvoice);
      assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
          .isEqualTo(
              new AccountHostingSubscriptionProvisioningService.AwaitingPayment(siblingInvoice));
      verify(firstInvoices, times(2)).findPayableAwaitingPayment(claim);
      verify(repository, never()).deferUnresolved(any());
    } else {
      assertThatThrownBy(() -> service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
          .isSameAs(refusal);
      verify(repository).prepareProviderDispatch(any(), any());
      verify(repository).readProviderDispatch(dispatch);
      verifyNoMoreInteractions(repository);
      if (point == RefusalPoint.RETAINED_READBACK_EVIDENCE) {
        var qualification = org.mockito.Mockito.inOrder(firstInvoices);
        qualification.verify(firstInvoices).findPayableAwaitingPayment(claim);
        qualification
            .verify(firstInvoices)
            .retainAwaitingPayment(dispatch, "sub_original", observed);
        qualification.verify(firstInvoices).findPayableAwaitingPayment(claim);
      } else {
        verify(firstInvoices).findPayableAwaitingPayment(claim);
      }
      verifyNoMoreInteractions(firstInvoices);
    }
    verify(provider).provision(dispatch);
    verify(firstInvoiceProvider).capture(dispatch, "sub_original");
    if (point != RefusalPoint.RETAINED_READBACK_EVIDENCE) {
      verify(firstInvoices, never()).retainAwaitingPayment(any(), any(), any());
    }
  }

  @Test
  void claimCommitAndIndependentReadbackPrecedeProviderAndUnknownOutcomeDefersWithoutLifecycle() {
    ProviderDispatch prepared = mock(ProviderDispatch.class);
    ProviderDispatch readback = mock(ProviderDispatch.class);
    when(readback.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any()))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          return prepared;
        });
    when(repository.readProviderDispatch(prepared))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          assertThat(transactions.commits).isEqualTo(2);
          return readback;
        });
    when(provider.provision(readback))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();
          assertThat(transactions.commits).isEqualTo(3);
          return new StripeHostingSubscriptionProvisioner.Pending("UNKNOWN", null);
        });
    when(repository.deferUnresolved(claim))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          return Disposition.WAITING;
        });
    var result =
        (AccountHostingSubscriptionProvisioningService.Pending)
            service.provision(claim, UUID.randomUUID(), UUID.randomUUID());
    assertThat(result.disposition()).isEqualTo(Disposition.WAITING);
    assertThat(transactions.commits).isEqualTo(4);
    verify(firstInvoices).findPayableAwaitingPayment(claim);
    verifyNoMoreInteractions(firstInvoices);
    verifyNoInteractions(firstInvoiceProvider);
  }

  @ParameterizedTest
  @ValueSource(strings = {"DISPATCH_LEASE_EXPIRED", "PROVIDER_OUTCOME_UNKNOWN"})
  void expiredAttemptReturnsTypedPendingWithoutStartingLifecycle(String providerReason) {
    ProviderDispatch prepared = mock(ProviderDispatch.class);
    ProviderDispatch readback = mock(ProviderDispatch.class);
    when(readback.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(prepared);
    when(repository.readProviderDispatch(prepared)).thenReturn(readback);
    var providerResult = new StripeHostingSubscriptionProvisioner.Pending(providerReason, null);
    when(provider.provision(readback)).thenReturn(providerResult);
    when(repository.deferUnresolved(claim))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          return Disposition.ATTEMPT_EXPIRED;
        });

    assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.Pending(
                Disposition.ATTEMPT_EXPIRED, providerResult));
    assertThat(transactions.commits).isEqualTo(4);
    verify(firstInvoices).findPayableAwaitingPayment(claim);
    verifyNoMoreInteractions(firstInvoices);
    verifyNoInteractions(firstInvoiceProvider);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void refusedDispatchCommitsLocalDeferralWithoutCallingProvider(boolean readbackRefused) {
    ProviderDispatch prepared = mock(ProviderDispatch.class);
    if (readbackRefused) {
      when(repository.prepareProviderDispatch(any(), any())).thenReturn(prepared);
      when(repository.readProviderDispatch(prepared))
          .thenThrow(new FenceRejectedException("wallet observation advanced"));
    } else {
      when(repository.prepareProviderDispatch(any(), any()))
          .thenThrow(new FenceRejectedException("wallet observation advanced"));
    }
    when(repository.deferUnresolved(claim))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          return Disposition.TERMINAL_FAILURE;
        });

    assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.Pending(
                Disposition.TERMINAL_FAILURE,
                new StripeHostingSubscriptionProvisioner.Pending("DISPATCH_FENCE_REJECTED", null)));
    assertThat(transactions.commits).isEqualTo(readbackRefused ? 4 : 3);
    verify(repository).deferUnresolved(claim);
    verify(firstInvoices, times(2)).findPayableAwaitingPayment(claim);
    verifyNoMoreInteractions(firstInvoices);
    verifyNoInteractions(provider, firstInvoiceProvider);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void fencedDeferralReturnsInvoiceRetainedByTheSameClaim(boolean captureFailure) throws Exception {
    var winner = mock(AccountHostingFirstInvoicePayment.class);
    var refusal = new FenceRejectedException("sibling retained invoice before deferral");
    var winnerVisible = new AtomicBoolean();
    var deferralBegin = new AtomicInteger();
    var rollbacksBeforeDeferral = new AtomicInteger();
    when(firstInvoices.findPayableAwaitingPayment(claim))
        .thenAnswer(ignored -> {
          if (!winnerVisible.get()) return null;
          assertThat(transactions.rollbacks).isEqualTo(rollbacksBeforeDeferral.get() + 1);
          assertThat(transactions.begins).isEqualTo(deferralBegin.get() + 1);
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          return winner;
        });
    when(repository.deferUnresolved(claim))
        .thenAnswer(ignored -> {
          deferralBegin.set(transactions.begins);
          rollbacksBeforeDeferral.set(transactions.rollbacks);
          winnerVisible.set(true);
          throw refusal;
        });
    if (captureFailure) {
      var dispatch = mock(ProviderDispatch.class);
      var located = mock(StripeHostingSubscriptionProvisioner.Located.class);
      when(dispatch.claim()).thenReturn(claim);
      when(located.observation()).thenReturn(mock(ObservedSubscription.class));
      when(located.providerSubscriptionId()).thenReturn("sub_original");
      when(repository.prepareProviderDispatch(any(), any())).thenReturn(dispatch);
      when(repository.readProviderDispatch(dispatch)).thenReturn(dispatch);
      when(provider.provision(dispatch)).thenReturn(located);
      when(firstInvoiceProvider.capture(dispatch, "sub_original"))
          .thenThrow(mock(StripeException.class));
    } else {
      when(repository.prepareProviderDispatch(any(), any()))
          .thenThrow(new FenceRejectedException("dispatch refused"));
    }

    assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .isEqualTo(new AccountHostingSubscriptionProvisioningService.AwaitingPayment(winner));
    var order = org.mockito.Mockito.inOrder(firstInvoices, repository);
    order.verify(repository).deferUnresolved(claim);
    order.verify(firstInvoices).findPayableAwaitingPayment(claim);
    verify(firstInvoices, times(3)).findPayableAwaitingPayment(claim);
    verify(firstInvoices, never()).retainAwaitingPayment(any(), any(), any());
    if (captureFailure) {
      verify(provider).provision(any());
      verify(firstInvoiceProvider).capture(any(), any());
    } else {
      verifyNoInteractions(provider, firstInvoiceProvider);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void refusedDispatchRemainsWaitingAfterLostDeferralFence(boolean replacementRetained) {
    var stale = new FenceRejectedException("stale retained attempt");
    when(repository.prepareProviderDispatch(any(), any()))
        .thenThrow(new FenceRejectedException("dispatch refused"));
    when(repository.deferUnresolved(claim)).thenThrow(stale);
    if (replacementRetained) {
      when(firstInvoices.findPayableAwaitingPayment(claim))
          .thenReturn(null)
          .thenReturn(null)
          .thenThrow(new FenceRejectedException("invoice belongs to a replacement claim"));
    }

    assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.Pending(
                Disposition.WAITING,
                new StripeHostingSubscriptionProvisioner.Pending("DISPATCH_FENCE_REJECTED", null)));
    assertThat(transactions.commits).isEqualTo(replacementRetained ? 2 : 4);
    verify(firstInvoices, times(3)).findPayableAwaitingPayment(claim);
    verifyNoMoreInteractions(firstInvoices);
    verify(repository, times(replacementRetained ? 0 : 1))
        .resumePendingProvisioningCancellation(claim);
    verifyNoInteractions(provider, firstInvoiceProvider);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void refusedDispatchCanRecoverTheSameClaimsLinkedCancellation(boolean terminal) {
    when(repository.prepareProviderDispatch(any(), any()))
        .thenThrow(new FenceRejectedException("dispatch refused"));
    when(repository.deferUnresolved(claim))
        .thenThrow(new FenceRejectedException("cancellation won the fence"));
    UUID exactLifecycleId = UUID.randomUUID();
    var preparation = mock(Preparation.class);
    var outcome = terminal ? Outcome.TERMINAL_FAILURE : Outcome.RECONCILING;
    var expected =
        new TransitionResult(
            exactLifecycleId,
            outcome,
            0,
            terminal ? "ATTEMPT_OR_STALL_BUDGET" : "BACKOFF_OR_INFLIGHT");
    when(preparation.outcome()).thenReturn(outcome);
    when(preparation.result()).thenReturn(expected);
    when(repository.resumePendingProvisioningCancellation(claim)).thenReturn(preparation);

    assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.CancellationReconciliation(expected));
    verify(repository).resumePendingProvisioningCancellation(claim);
    verifyNoInteractions(provider, firstInvoiceProvider);
  }

  @Test
  void refusedDispatchReturnsTheExactCommittedCancellationWithoutDeferring() {
    UUID dispatchId = UUID.randomUUID();
    UUID lifecycleId = UUID.randomUUID();
    when(repository.prepareProviderDispatch(claim, dispatchId))
        .thenThrow(new FenceRejectedException("cancellation won the fence"));
    var committed = mock(Preparation.class);
    var result = new TransitionResult(lifecycleId, Outcome.COMMITTED, 4L, null);
    when(committed.outcome()).thenReturn(Outcome.COMMITTED);
    when(committed.result()).thenReturn(result);
    when(repository.resumeProvisioningCancellation(claim, lifecycleId)).thenReturn(committed);

    assertThat(service.provision(claim, dispatchId, lifecycleId))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.CancellationReconciliation(result));
    verify(repository).resumeProvisioningCancellation(claim, lifecycleId);
    verify(repository, never()).resumePendingProvisioningCancellation(any());
    verify(repository, never()).deferUnresolved(any());
    verifyNoInteractions(provider, firstInvoiceProvider);
  }

  @Test
  void refusedInitialRetainedReadReturnsWaitingBeforeDispatch() {
    when(firstInvoices.findPayableAwaitingPayment(claim))
        .thenThrow(new FenceRejectedException("retained read refused"));

    assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.Pending(
                Disposition.WAITING,
                new StripeHostingSubscriptionProvisioner.Pending(
                    "FIRST_INVOICE_READBACK_UNCONFIRMED", null)));
    verifyNoInteractions(repository, provider, firstInvoiceProvider);
    verify(firstInvoices).findPayableAwaitingPayment(claim);
  }

  @Test
  void refusedRecoveryRetainedReadReturnsWaitingWithoutRethrowing() {
    ProviderDispatch dispatch = mock(ProviderDispatch.class);
    when(dispatch.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(dispatch);
    when(repository.readProviderDispatch(dispatch)).thenReturn(dispatch);
    var providerResult = new StripeHostingSubscriptionProvisioner.Pending("UNKNOWN", null);
    when(provider.provision(dispatch)).thenReturn(providerResult);
    when(firstInvoices.findPayableAwaitingPayment(claim))
        .thenReturn(null)
        .thenThrow(new FenceRejectedException("retained recovery read refused"));
    when(repository.deferUnresolved(claim))
        .thenThrow(new FenceRejectedException("deferral fenced"));

    assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.Pending(
                Disposition.WAITING, providerResult));
    verify(provider).provision(dispatch);
    verify(repository).deferUnresolved(claim);
    verify(firstInvoices, times(2)).findPayableAwaitingPayment(claim);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"provisioning_checkout_claim_live", "first_invoice_checkout_invoice_live"})
  void expiredCheckoutCustodyRollsBackThenReadsBackAndDefersWithoutRetryingProvider(
      String constraint) throws com.stripe.exception.StripeException {
    ProviderDispatch dispatch = mock(ProviderDispatch.class);
    when(dispatch.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(dispatch);
    when(repository.readProviderDispatch(dispatch)).thenReturn(dispatch);
    var located = mock(StripeHostingSubscriptionProvisioner.Located.class);
    when(located.providerSubscriptionId()).thenReturn("sub_exact");
    when(located.observation()).thenReturn(mock(ObservedSubscription.class));
    when(provider.provision(dispatch)).thenReturn(located);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(firstInvoiceProvider.capture(dispatch, "sub_exact")).thenReturn(observed);
    var postgresFailure = mock(PSQLException.class);
    var serverError = mock(ServerErrorMessage.class);
    when(postgresFailure.getSQLState()).thenReturn("23514");
    when(postgresFailure.getServerErrorMessage()).thenReturn(serverError);
    when(serverError.getConstraint()).thenReturn(constraint);
    var claimExpiredAtCommit =
        new org.springframework.dao.DataIntegrityViolationException(
            "deferred checkout custody guard", postgresFailure);
    var retained = mock(AccountHostingFirstInvoicePayment.class);
    when(firstInvoices.retainAwaitingPayment(dispatch, "sub_exact", observed))
        .thenAnswer(call -> {
          transactions.commitRefusal = claimExpiredAtCommit;
          return retained;
        });
    when(firstInvoices.findPayableAwaitingPayment(claim))
        .thenReturn(null)
        .thenAnswer(call -> {
          assertThat(transactions.rollbacks).isOne();
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          return null;
        });
    when(repository.deferUnresolved(claim))
        .thenAnswer(call -> {
          assertThat(transactions.rollbacks).isOne();
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          return Disposition.ATTEMPT_EXPIRED;
        });

    assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.Pending(
                Disposition.ATTEMPT_EXPIRED,
                new StripeHostingSubscriptionProvisioner.Pending(
                    "FIRST_INVOICE_READBACK_UNCONFIRMED", null)));
    verify(provider).provision(dispatch);
    verify(firstInvoiceProvider).capture(dispatch, "sub_exact");
    var qualification = org.mockito.Mockito.inOrder(firstInvoices, repository);
    qualification.verify(firstInvoices).retainAwaitingPayment(dispatch, "sub_exact", observed);
    qualification.verify(firstInvoices).findPayableAwaitingPayment(claim);
    qualification.verify(repository).deferUnresolved(claim);
    verify(firstInvoices, times(2)).findPayableAwaitingPayment(claim);
    assertThat(transactions.rollbacks).isOne();
  }

  @Test
  void otherCheckoutCommitConstraintPropagatesWithoutDeferring()
      throws com.stripe.exception.StripeException {
    ProviderDispatch dispatch = mock(ProviderDispatch.class);
    when(dispatch.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(dispatch);
    when(repository.readProviderDispatch(dispatch)).thenReturn(dispatch);
    var located = mock(StripeHostingSubscriptionProvisioner.Located.class);
    when(located.providerSubscriptionId()).thenReturn("sub_exact");
    when(located.observation()).thenReturn(mock(ObservedSubscription.class));
    when(provider.provision(dispatch)).thenReturn(located);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(firstInvoiceProvider.capture(dispatch, "sub_exact")).thenReturn(observed);
    var postgresFailure = mock(PSQLException.class);
    var serverError = mock(ServerErrorMessage.class);
    when(postgresFailure.getSQLState()).thenReturn("23514");
    when(postgresFailure.getServerErrorMessage()).thenReturn(serverError);
    when(serverError.getConstraint()).thenReturn("first_invoice_provider_link_custody");
    var refusal =
        new org.springframework.dao.DataIntegrityViolationException(
            "deferred provider link custody guard", postgresFailure);
    var retained = mock(AccountHostingFirstInvoicePayment.class);
    when(firstInvoices.retainAwaitingPayment(dispatch, "sub_exact", observed))
        .thenAnswer(call -> {
          transactions.commitRefusal = refusal;
          return retained;
        });

    assertThatThrownBy(() -> service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .isSameAs(refusal);
    assertThat(transactions.rollbacks).isOne();
    verify(firstInvoices).findPayableAwaitingPayment(claim);
    verify(repository, never()).deferUnresolved(any());
    verify(provider).provision(dispatch);
  }

  @Test
  void creationRecoveryReplaysCommittedCancellationWithoutFreshProviderWork() {
    UUID creationId = UUID.randomUUID();
    UUID cancellationId = UUID.randomUUID();
    var committed = mock(Preparation.class);
    var result = new TransitionResult(cancellationId, Outcome.COMMITTED, 4L, null);
    when(committed.outcome()).thenReturn(Outcome.COMMITTED);
    when(committed.result()).thenReturn(result);
    when(repository.resumeProvisioningCancellation(creationId)).thenReturn(committed);

    assertThat(service.resumeCancellation(creationId))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.CancellationReconciliation(result));
    assertThat(transactions.commits).isEqualTo(1);
    verify(repository).resumeProvisioningCancellation(creationId);
    verifyNoInteractions(provider, firstInvoiceProvider, firstInvoices);
  }

  @Test
  void failedIndependentReadbackNeverCallsProvider() {
    ProviderDispatch prepared = mock(ProviderDispatch.class);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(prepared);
    when(repository.readProviderDispatch(prepared))
        .thenThrow(new IllegalStateException("readback rejected"));
    assertThatThrownBy(() -> service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .hasMessageContaining("readback rejected");
    assertThat(transactions.commits).isEqualTo(2);
    verify(firstInvoices).findPayableAwaitingPayment(claim);
    verifyNoMoreInteractions(firstInvoices);
    verifyNoInteractions(provider, firstInvoiceProvider);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void terminalCancellationRequiresAFreshReadAfterTheExactLifecycleFence(boolean stillCanceled) {
    var creation = mock(AccountSubscriptionCreationRecord.class);
    UUID creationId = UUID.randomUUID();
    UUID attemptId = UUID.randomUUID();
    UUID lifecycleId = UUID.randomUUID();
    when(creation.requestId()).thenReturn(creationId);
    when(claim.creation()).thenReturn(creation);
    when(claim.attemptId()).thenReturn(attemptId);
    when(claim.subscriptionRowVersion()).thenReturn(2L);
    var dispatch = mock(ProviderDispatch.class);
    when(dispatch.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(dispatch);
    when(repository.readProviderDispatch(dispatch)).thenReturn(dispatch);
    var located = mock(StripeHostingSubscriptionProvisioner.Located.class);
    var first = mock(ObservedSubscription.class);
    when(located.observation()).thenReturn(first);
    when(located.providerSubscriptionId()).thenReturn("sub_exact");
    when(first.providerStatusIsCanceled()).thenReturn(true);
    when(provider.provision(dispatch)).thenReturn(located);
    var preparation = mock(Preparation.class);
    var expected = mock(ExpectedBinding.class);
    when(preparation.binding()).thenReturn(expected);
    when(preparation.outcome()).thenReturn(Outcome.READY);
    when(repository.prepare(lifecycleId, creationId, 2L, "sub_exact", attemptId))
        .thenReturn(preparation);
    var fresh = mock(ObservedSubscription.class);
    when(fresh.providerStatusIsCanceled()).thenReturn(stillCanceled);
    when(firstInvoiceProvider.observeSubscription(expected))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          assertThat(transactions.commits).isEqualTo(4);
          return fresh;
        });
    var expectedTransition =
        stillCanceled
            ? new TransitionResult(lifecycleId, Outcome.COMMITTED, 4L, null)
            : new TransitionResult(
                lifecycleId, Outcome.RECONCILING, 0, "TERMINAL_CANCELLATION_UNCONFIRMED");
    if (stillCanceled) {
      when(repository.apply(preparation, fresh))
          .thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return expectedTransition;
          });
    } else {
      when(repository.recordUnconfirmedProvisioningCancellation(preparation, fresh))
          .thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return expectedTransition;
          });
    }

    assertThat(service.provision(claim, UUID.randomUUID(), lifecycleId))
        .isEqualTo(
            new AccountHostingSubscriptionProvisioningService.CancellationReconciliation(
                expectedTransition));
    verify(repository, times(stillCanceled ? 1 : 0)).apply(preparation, fresh);
    verify(repository, times(stillCanceled ? 0 : 1))
        .recordUnconfirmedProvisioningCancellation(preparation, fresh);
    verify(repository, never()).apply(preparation, first);
    verify(repository, never()).deferUnresolved(any());
    verify(firstInvoices, never()).retainAwaitingPayment(any(), any(), any());
  }

  @ParameterizedTest
  @CsvSource({
    "true, false, 2500, usd, 2500, usd, 2500, usd",
    "false, false, 2500, usd, 2500, usd, 2500, usd",
    "false, true, 2500, usd, 2500, usd, 2500, usd",
    "false, true, 2500, usd, 2500, eur, 2500, usd",
    "true, true, 2500, usd, 2500, usd, 2500, usd",
    "true, true, 2500, usd, 2400, usd, 2500, usd",
    "true, true, 2500, usd, 2500, usd, 2400, usd",
    "true, true, 2500, usd, 2400, usd, 2400, usd",
    "true, true, 2500, usd, 2500, eur, 2500, usd",
    "false, true, 2400, eur, 2400, eur, 2400, eur"
  })
  void firstInvoiceNeedsIndependentMatchingReadbackAndDefersOnlyWithNoRetainedMapping(
      boolean retentionWriteSucceeded,
      boolean hasReadback,
      long expectedAmount,
      String expectedCurrency,
      long readbackAmount,
      String readbackCurrency,
      long observedAmount,
      String observedCurrency)
      throws Exception {
    var readbacks = new AtomicInteger();
    var commitCountAtRetention = new AtomicInteger(-1);
    var rollbackCountAtRetention = new AtomicInteger(-1);
    ProviderDispatch dispatch = mock(ProviderDispatch.class);
    when(dispatch.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(dispatch);
    when(repository.readProviderDispatch(dispatch)).thenReturn(dispatch);
    var located = mock(StripeHostingSubscriptionProvisioner.Located.class);
    when(located.providerSubscriptionId()).thenReturn("sub_exact");
    when(located.observation()).thenReturn(mock(ObservedSubscription.class));
    when(provider.provision(dispatch)).thenReturn(located);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(firstInvoiceProvider.capture(dispatch, "sub_exact")).thenReturn(observed);
    UUID scopeId = UUID.randomUUID();
    var mapping = retainedInvoice(scopeId, expectedAmount, expectedCurrency);
    if (retentionWriteSucceeded) {
      when(firstInvoices.retainAwaitingPayment(dispatch, "sub_exact", observed))
          .thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            commitCountAtRetention.set(transactions.commits);
            rollbackCountAtRetention.set(transactions.rollbacks);
            return mapping;
          });
    } else {
      when(firstInvoices.retainAwaitingPayment(dispatch, "sub_exact", observed))
          .thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            commitCountAtRetention.set(transactions.commits);
            rollbackCountAtRetention.set(transactions.rollbacks);
            throw new FenceRejectedException("Invoice does not match the retained billing policy");
          });
    }
    var readback = retainedInvoice(scopeId, readbackAmount, readbackCurrency);
    if (hasReadback) {
      when(observed.invoiceId()).thenReturn("in_exact");
      when(observed.paymentIntentId()).thenReturn("pi_exact");
      when(observed.amount()).thenReturn(observedAmount);
      when(observed.currency()).thenReturn(observedCurrency);
      assertThat(readback).isNotSameAs(mapping);
      when(firstInvoices.findPayableAwaitingPayment(claim))
          .thenAnswer(call -> {
            if (readbacks.incrementAndGet() == 2) {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
              if (retentionWriteSucceeded) {
                assertThat(transactions.commits).isEqualTo(commitCountAtRetention.get() + 1);
                assertThat(transactions.rollbacks).isEqualTo(rollbackCountAtRetention.get());
              } else {
                assertThat(transactions.rollbacks).isEqualTo(rollbackCountAtRetention.get() + 1);
                assertThat(transactions.commits).isEqualTo(commitCountAtRetention.get());
              }
            }
            return readbacks.get() == 1 ? null : readback;
          });
    } else {
      when(firstInvoices.findPayableAwaitingPayment(claim)).thenReturn(null);
    }
    boolean shouldDefer = !retentionWriteSucceeded && !hasReadback;
    if (shouldDefer) {
      when(repository.deferUnresolved(claim)).thenReturn(Disposition.WAITING);
    }

    var result = service.provision(claim, UUID.randomUUID(), UUID.randomUUID());
    if (hasReadback
        && readbackAmount == expectedAmount
        && observedAmount == readbackAmount
        && readbackCurrency.equals(expectedCurrency)
        && observedCurrency.equals(expectedCurrency)) {
      assertThat(result)
          .isInstanceOfSatisfying(
              AccountHostingSubscriptionProvisioningService.AwaitingPayment.class,
              awaitingPayment -> assertThat(awaitingPayment.invoice()).isSameAs(readback));
    } else {
      assertThat(result)
          .isEqualTo(
              new AccountHostingSubscriptionProvisioningService.Pending(
                  Disposition.WAITING,
                  new StripeHostingSubscriptionProvisioner.Pending(
                      "FIRST_INVOICE_READBACK_UNCONFIRMED", null)));
    }
    if (!retentionWriteSucceeded
        && hasReadback
        && readbackAmount == expectedAmount
        && observedAmount == readbackAmount
        && readbackCurrency.equals(expectedCurrency)
        && observedCurrency.equals(expectedCurrency)) {
      var retentionOrder = org.mockito.Mockito.inOrder(firstInvoices);
      retentionOrder.verify(firstInvoices).findPayableAwaitingPayment(claim);
      retentionOrder.verify(firstInvoices).retainAwaitingPayment(dispatch, "sub_exact", observed);
      retentionOrder.verify(firstInvoices).findPayableAwaitingPayment(claim);
    }
    verify(firstInvoices, times(2)).findPayableAwaitingPayment(claim);
    verify(repository, times(shouldDefer ? 1 : 0)).deferUnresolved(claim);
    verify(provider).provision(dispatch);
    verify(firstInvoiceProvider).capture(dispatch, "sub_exact");
    verify(firstInvoices).retainAwaitingPayment(dispatch, "sub_exact", observed);
  }

  private static AccountHostingFirstInvoicePayment retainedInvoice(
      UUID scopeId, long amount, String currency) {
    var capturedAt = Instant.parse("2026-11-10T00:00:00Z");
    return new AccountHostingFirstInvoicePayment(
        scopeId,
        scopeId,
        scopeId,
        scopeId,
        scopeId,
        1L,
        "sub_exact",
        "cus_exact",
        "pm_exact",
        "in_exact",
        "pi_exact",
        amount,
        currency,
        "sha256:" + "a".repeat(64),
        "price_exact",
        1L,
        1L,
        "sha256:" + "b".repeat(64),
        false,
        capturedAt,
        capturedAt.plusSeconds(300));
  }

  @ParameterizedTest
  @CsvSource({
    "none,false",
    "provider subscription,false",
    "invoice,false",
    "payment intent,false",
    "none,true",
    "payment intent,true",
    "amount,true",
    "currency,true"
  })
  void onlyExactRetainedFirstInvoiceMappingIsPayable(
      String changedIdentity, boolean retainedAfterDeferral) throws Exception {
    ProviderDispatch dispatch = mock(ProviderDispatch.class);
    when(dispatch.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(dispatch);
    when(repository.readProviderDispatch(dispatch)).thenReturn(dispatch);
    var located = mock(StripeHostingSubscriptionProvisioner.Located.class);
    when(located.providerSubscriptionId()).thenReturn("sub_exact");
    when(located.observation()).thenReturn(mock(ObservedSubscription.class));
    when(provider.provision(dispatch)).thenReturn(located);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(observed.invoiceId()).thenReturn("in_exact");
    when(observed.paymentIntentId()).thenReturn("pi_exact");
    when(observed.amount()).thenReturn(2500L);
    when(observed.currency()).thenReturn("usd");
    when(firstInvoiceProvider.capture(dispatch, "sub_exact")).thenReturn(observed);
    when(firstInvoices.retainAwaitingPayment(dispatch, "sub_exact", observed))
        .thenThrow(new FenceRejectedException("Controlled retained mapping conflict"));
    var mapping = mock(AccountHostingFirstInvoicePayment.class);
    when(mapping.providerSubscriptionId())
        .thenReturn("provider subscription".equals(changedIdentity) ? "sub_other" : "sub_exact");
    when(mapping.invoiceId())
        .thenReturn("invoice".equals(changedIdentity) ? "in_other" : "in_exact");
    when(mapping.paymentIntentId())
        .thenReturn("payment intent".equals(changedIdentity) ? "pi_other" : "pi_exact");
    when(mapping.amount()).thenReturn("amount".equals(changedIdentity) ? 2600L : 2500L);
    when(mapping.currency()).thenReturn("currency".equals(changedIdentity) ? "eur" : "usd");
    if (retainedAfterDeferral) {
      when(firstInvoices.findPayableAwaitingPayment(claim))
          .thenReturn(null)
          .thenReturn(null)
          .thenReturn(mapping);
      when(repository.deferUnresolved(claim))
          .thenThrow(new FenceRejectedException("the retained checkout won deferral"));
    } else {
      when(firstInvoices.findPayableAwaitingPayment(claim)).thenReturn(null, mapping);
    }

    var result = service.provision(claim, UUID.randomUUID(), UUID.randomUUID());

    if ("none".equals(changedIdentity)) {
      assertThat(result)
          .isEqualTo(new AccountHostingSubscriptionProvisioningService.AwaitingPayment(mapping));
    } else {
      assertThat(result)
          .isEqualTo(
              new AccountHostingSubscriptionProvisioningService.Pending(
                  Disposition.WAITING,
                  new StripeHostingSubscriptionProvisioner.Pending(
                      "FIRST_INVOICE_READBACK_UNCONFIRMED", null)));
    }
    verify(firstInvoices, times(retainedAfterDeferral ? 3 : 2)).findPayableAwaitingPayment(claim);
    if (retainedAfterDeferral) {
      verify(repository).deferUnresolved(claim);
    } else {
      verify(repository, never()).deferUnresolved(any());
    }
    verify(provider).provision(dispatch);
    verify(firstInvoiceProvider).capture(dispatch, "sub_exact");
    verify(firstInvoices).retainAwaitingPayment(dispatch, "sub_exact", observed);
  }

  @ParameterizedTest
  @ValueSource(strings = {"absent", "wrong quantity", "query failure"})
  void onlyExpectedBillingPolicyRefusalDefersOriginalClaimAfterRollback(String policyState)
      throws Exception {
    ProviderDispatch dispatch = mock(ProviderDispatch.class);
    when(dispatch.claim()).thenReturn(claim);
    when(repository.prepareProviderDispatch(any(), any())).thenReturn(dispatch);
    when(repository.readProviderDispatch(dispatch)).thenReturn(dispatch);
    var located = mock(StripeHostingSubscriptionProvisioner.Located.class);
    when(located.providerSubscriptionId()).thenReturn("sub_exact");
    when(located.observation()).thenReturn(mock(ObservedSubscription.class));
    when(provider.provision(dispatch)).thenReturn(located);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(firstInvoiceProvider.capture(dispatch, "sub_exact")).thenReturn(observed);

    var quote = mock(AccountHostingPlanQuote.class);
    when(quote.providerPriceId()).thenReturn("price_exact");
    when(quote.providerQuantity()).thenReturn(1L);
    var policySql = mock(DSLContext.class);
    var policyFailure = new DataAccessException("controlled policy query failure");
    if ("query failure".equals(policyState)) {
      when(policySql.fetchOne(anyString(), eq("price_exact"))).thenThrow(policyFailure);
    } else if ("wrong quantity".equals(policyState)) {
      Record row = mock(Record.class);
      when(row.get("provider_price_id", String.class)).thenReturn("price_exact");
      when(row.get("policy_version", Long.class)).thenReturn(1L);
      when(row.get("quantity", Long.class)).thenReturn(2L);
      when(row.get("amount", Long.class)).thenReturn(2400L);
      when(row.get("currency", String.class)).thenReturn("usd");
      when(policySql.fetchOne(anyString(), eq("price_exact"))).thenReturn(row);
    }
    var policies = new AccountHostingBillingPolicyRepository(policySql);
    when(firstInvoices.retainAwaitingPayment(dispatch, "sub_exact", observed))
        .thenAnswer(call -> {
          policies.requireCurrent(quote);
          throw new AssertionError("Unusable fixture policy unexpectedly qualified");
        });

    if ("query failure".equals(policyState)) {
      assertThatThrownBy(() -> service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
          .isSameAs(policyFailure);
      verify(firstInvoices).findPayableAwaitingPayment(claim);
      verify(repository, never()).deferUnresolved(any());
    } else {
      when(repository.deferUnresolved(claim))
          .thenAnswer(call -> {
            assertThat(transactions.rollbacks).isOne();
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return Disposition.WAITING;
          });
      assertThat(service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
          .isEqualTo(
              new AccountHostingSubscriptionProvisioningService.Pending(
                  Disposition.WAITING,
                  new StripeHostingSubscriptionProvisioner.Pending(
                      "FIRST_INVOICE_BILLING_POLICY_UNAVAILABLE", null)));
      verify(firstInvoices, times(2)).findPayableAwaitingPayment(claim);
      verify(repository).deferUnresolved(claim);
    }
    assertThat(transactions.rollbacks).isOne();
    verify(firstInvoices).retainAwaitingPayment(dispatch, "sub_exact", observed);
  }

  @Test
  void ambientTransactionAndSynchronizationRefuseBeforeAnyEffects() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    assertThatThrownBy(() -> service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .hasMessageContaining("ambient SQL");
    TransactionSynchronizationManager.setActualTransactionActive(false);
    TransactionSynchronizationManager.initSynchronization();
    assertThatThrownBy(() -> service.provision(claim, UUID.randomUUID(), UUID.randomUUID()))
        .hasMessageContaining("ambient SQL");
    verifyNoInteractions(repository, provider, firstInvoiceProvider, firstInvoices);
  }

  private static final class LocalTransactions extends AbstractPlatformTransactionManager {
    private int begins;
    private int commits;
    private int rollbacks;
    private RuntimeException commitRefusal;

    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
      begins++;
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
      if (commitRefusal != null) {
        var refusal = commitRefusal;
        commitRefusal = null;
        throw refusal;
      }
      commits++;
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
      rollbacks++;
    }
  }
}
