package net.firedevops.firemud.accountservice.service.session;

import static net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.PAID_FIRST_INVOICE_PROVIDER_CANCELED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.InsufficientDispatchBudgetException;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.RetainedSuccess;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Outcome;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.TransitionResult;
import net.firedevops.firemud.accountservice.repository.StripeEventInboxRepository;
import net.firedevops.firemud.accountservice.service.AccountHostingSubscriptionLifecycleService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AccountHostingFirstInvoicePaymentServiceTest {
  private final AccountControlUiActorService actors = mock(AccountControlUiActorService.class);
  private final AccountRecentReauthenticationService reauthentication =
      mock(AccountRecentReauthenticationService.class);
  private final AccountHostingFirstInvoicePaymentRepository payments =
      mock(AccountHostingFirstInvoicePaymentRepository.class);
  private final StripeEventInboxRepository inbox = mock(StripeEventInboxRepository.class);
  private final StripeHostingFirstInvoicePaymentClient provider =
      mock(StripeHostingFirstInvoicePaymentClient.class);
  private final StripeHostingWebhookVerifier verifier = mock(StripeHostingWebhookVerifier.class);
  private final AccountHostingSubscriptionLifecycleService lifecycle =
      mock(AccountHostingSubscriptionLifecycleService.class);
  private final LocalTransactions transactions = new LocalTransactions();
  private final AccountHostingFirstInvoicePaymentService service =
      new AccountHostingFirstInvoicePaymentService(
          actors, reauthentication, payments, inbox, provider, verifier, lifecycle, transactions);

  @AfterEach
  void clearAmbient() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
    if (TransactionSynchronizationManager.isSynchronizationActive())
      TransactionSynchronizationManager.clearSynchronization();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void delayedSignedSuccessRequiresIndependentFulfillmentReadback(boolean receiptReadable)
      throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    long expectedVersion = candidate.expectedRowVersion();
    when(candidate.validUntil()).thenReturn(Instant.EPOCH);
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.candidateForSignedEvent(event)).thenReturn(Optional.of(candidate));
    var initialReceiptTransaction = new AtomicReference<Object>();
    when(payments.completed(invoice.subscriptionId(), lifecycleRequestId))
        .thenAnswer(call -> {
          assertThat(transactions.currentTransaction).isNotNull();
          initialReceiptTransaction.set(transactions.currentTransaction);
          return false;
        })
        .thenAnswer(call -> {
          assertThat(transactions.currentTransaction)
              .isNotNull()
              .isNotSameAs(initialReceiptTransaction.get());
          return receiptReadable;
        });
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(provider.observe(invoice))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          return observed;
        });
    var committed = new TransitionResult(lifecycleRequestId, Outcome.COMMITTED, 5, null);
    when(lifecycle.reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            expectedVersion,
            invoice.providerSubscriptionId(),
            null))
        .thenAnswer(call -> {
          assertThat(transactions.currentTransaction).isNull();
          return committed;
        });
    UUID subscriptionId = invoice.subscriptionId();

    if (receiptReadable) {
      assertThat(service.completeSigned("signed", "header").state()).isEqualTo("COMMITTED");
    } else {
      assertThatThrownBy(() -> service.completeSigned("signed", "header"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Independent first-invoice fulfillment readback refused");
    }
    var delivery = inOrder(inbox, payments, provider, lifecycle);
    delivery.verify(inbox).retainOrReplay(event);
    delivery.verify(payments).completed(subscriptionId, lifecycleRequestId);
    delivery.verify(provider).observe(invoice);
    delivery.verify(payments).retainSignedSuccess(event, observed);
    delivery
        .verify(lifecycle)
        .reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            expectedVersion,
            invoice.providerSubscriptionId(),
            null);
    verify(lifecycle, never()).readCurrent(invoice.tenantId());
    delivery.verify(payments).completed(subscriptionId, lifecycleRequestId);
    verify(provider, never()).confirm(any(), any(), any());
    verifyNoInteractions(actors, reauthentication);
  }

  @Test
  void redeliveryResumesTheOriginalLifecycleAfterSignedPaymentCommits() throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    UUID confirmationId = candidate.requestId();
    UUID subscriptionId = invoice.subscriptionId();
    var transactions = new LocalTransactions();
    var redeliveryService =
        new AccountHostingFirstInvoicePaymentService(
            actors, reauthentication, payments, inbox, provider, verifier, lifecycle, transactions);
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.candidateForSignedEvent(event)).thenReturn(Optional.of(candidate));
    var lifecycleCommitted = new AtomicBoolean();
    when(payments.completed(subscriptionId, lifecycleRequestId))
        .thenAnswer(call -> lifecycleCommitted.get());
    when(payments.retainedSuccess(subscriptionId))
        .thenAnswer(call ->
            transactions.signedSuccessCommitted
                ? Optional.of(new RetainedSuccess(confirmationId, lifecycleRequestId, false, null))
                : Optional.empty());
    doAnswer(
            call -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
              transactions.signedSuccessPending = true;
              return null;
            })
        .when(payments)
        .retainSignedSuccess(event, observed);
    when(provider.observe(invoice)).thenReturn(observed);
    when(lifecycle.reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            candidate.expectedRowVersion(),
            invoice.providerSubscriptionId(),
            null))
        .thenReturn(
            new TransitionResult(lifecycleRequestId, Outcome.RECONCILING, 0, "BACKOFF_OR_INFLIGHT"))
        .thenAnswer(call -> {
          lifecycleCommitted.set(true);
          return new TransitionResult(lifecycleRequestId, Outcome.COMMITTED, 5, null);
        });

    assertThat(redeliveryService.completeSigned("signed", "header"))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentService.Completion(
                "RECONCILING", confirmationId, "BACKOFF_OR_INFLIGHT"));
    assertThat(transactions.signedSuccessCommitted).isTrue();
    assertThat(redeliveryService.completeSigned("signed", "header"))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentService.Completion(
                "COMMITTED", confirmationId, null));

    verify(provider).observe(invoice);
    verify(payments).retainSignedSuccess(event, observed);
    verify(provider, never()).confirm(any(), any(), any());
    verify(lifecycle, times(2))
        .reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            candidate.expectedRowVersion(),
            invoice.providerSubscriptionId(),
            null);
    verify(inbox, times(2)).retainOrReplay(event);
    verify(payments, times(3)).completed(subscriptionId, lifecycleRequestId);
  }

  @Test
  void ownerReadsCommittedOriginalConfirmationWithoutReauthenticationOrProviderWork() {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID confirmationId = candidate.requestId();
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(invoice.ownerAccountId());
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          java.util.function.Function<
                  AccountControlUiActorService.AccountAuthenticatedActor, Object>
              action = call.getArgument(1);
          return action.apply(actor);
        });
    when(payments.requireOwner(invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(invoice);
    when(payments.hasCompleted(invoice.subscriptionId())).thenReturn(true);
    when(payments.confirmationRequestId(invoice.subscriptionId())).thenReturn(confirmationId);

    var result = service.describeOwner("bearer", invoice.subscriptionId());

    assertThat(result.state()).isEqualTo("COMMITTED");
    assertThat(result.confirmationRequestId()).isEqualTo(confirmationId);
    verifyNoInteractions(reauthentication, provider, lifecycle);
  }

  @ParameterizedTest
  @CsvSource({
    PAID_FIRST_INVOICE_PROVIDER_CANCELED + ", OPERATOR_RECONCILIATION_REQUIRED",
    "ATTEMPT_OR_STALL_BUDGET, TERMINAL_FAILURE"
  })
  void ownerReadsPaidCancellationAndItsCommittedResolutionWithoutProviderWork(
      String failureReason, String unresolvedState) {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID subscriptionId = invoice.subscriptionId();
    UUID confirmationId = candidate.requestId();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(invoice.ownerAccountId());
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          java.util.function.Function<
                  AccountControlUiActorService.AccountAuthenticatedActor, Object>
              action = call.getArgument(1);
          return action.apply(actor);
        });
    when(payments.requireOwner(subscriptionId, invoice.ownerAccountId())).thenReturn(invoice);
    when(payments.confirmationRequestId(subscriptionId)).thenReturn(confirmationId);
    when(payments.retainedSuccess(subscriptionId))
        .thenReturn(
            Optional.empty(),
            Optional.of(new RetainedSuccess(confirmationId, lifecycleRequestId, false, null)),
            Optional.of(
                new RetainedSuccess(confirmationId, lifecycleRequestId, true, failureReason)));
    when(payments.hasCommittedCancellationForPaidFailure(invoice, lifecycleRequestId))
        .thenReturn(false, true);

    assertThat(service.describeOwner("bearer", subscriptionId).state())
        .isEqualTo("AWAITING_PAYMENT");
    assertThat(service.describeOwner("bearer", subscriptionId).state()).isEqualTo("RECONCILING");
    var held = service.describeOwner("bearer", subscriptionId);
    assertThat(held.state()).isEqualTo(unresolvedState);
    assertThat(held.confirmationRequestId()).isEqualTo(confirmationId);
    var canceled = service.describeOwner("bearer", subscriptionId);
    assertThat(canceled.state()).isEqualTo("CANCELED");
    assertThat(canceled.confirmationRequestId()).isEqualTo(confirmationId);
    verify(payments, times(2)).hasCommittedCancellationForPaidFailure(invoice, lifecycleRequestId);
    verifyNoInteractions(reauthentication, provider, lifecycle);
  }

  @Test
  void terminalLifecycleFailureReturnsItsExactStoredReason() throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    String reason = "RETRY_BUDGET_EXHAUSTED";
    var retained = new RetainedSuccess(candidate.requestId(), lifecycleRequestId, true, reason);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.candidateForSignedEvent(event)).thenReturn(Optional.of(candidate));
    when(payments.completed(invoice.subscriptionId(), lifecycleRequestId)).thenReturn(false);
    when(payments.retainedSuccess(invoice.subscriptionId()))
        .thenReturn(Optional.empty(), Optional.of(retained));
    when(provider.observe(invoice)).thenReturn(observed);
    when(lifecycle.reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            candidate.expectedRowVersion(),
            invoice.providerSubscriptionId(),
            null))
        .thenReturn(new TransitionResult(lifecycleRequestId, Outcome.TERMINAL_FAILURE, 0, reason));

    var completion = service.completeSigned("signed", "header");
    var repeated = service.completeSigned("signed", "header");

    assertThat(completion.state()).isEqualTo("TERMINAL_FAILURE");
    assertThat(completion.requestId()).isEqualTo(candidate.requestId());
    assertThat(completion.reason()).isEqualTo(reason);
    assertThat(repeated).isEqualTo(completion);
    verify(provider).observe(invoice);
    verify(payments).retainSignedSuccess(event, observed);
    verify(lifecycle, never()).readCurrent(invoice.tenantId());
    verify(payments, times(2)).completed(invoice.subscriptionId(), lifecycleRequestId);
    verify(lifecycle, times(2))
        .reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            candidate.expectedRowVersion(),
            invoice.providerSubscriptionId(),
            null);
  }

  @ParameterizedTest
  @CsvSource({
    "PAID_FIRST_INVOICE_PROVIDER_CANCELED,false,OPERATOR_RECONCILIATION_REQUIRED",
    "PAID_FIRST_INVOICE_PROVIDER_CANCELED,true,CANCELED",
    "RETRY_BUDGET_EXHAUSTED,false,TERMINAL_FAILURE",
    "RETRY_BUDGET_EXHAUSTED,true,CANCELED"
  })
  void signedPaidFailureReplayReportsCanceledOnlyAfterExactCommittedCancellation(
      String reason, boolean cancellationCommitted, String expectedState) throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    var retained = new RetainedSuccess(candidate.requestId(), lifecycleRequestId, true, reason);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.candidateForSignedEvent(event)).thenReturn(Optional.of(candidate));
    when(payments.completed(invoice.subscriptionId(), lifecycleRequestId)).thenReturn(false);
    when(payments.retainedSuccess(invoice.subscriptionId())).thenReturn(Optional.of(retained));
    when(payments.hasRetainedCancellationForPaidFailure(invoice, lifecycleRequestId))
        .thenReturn(cancellationCommitted);
    when(lifecycle.reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            candidate.expectedRowVersion(),
            invoice.providerSubscriptionId(),
            null))
        .thenReturn(new TransitionResult(lifecycleRequestId, Outcome.TERMINAL_FAILURE, 0, reason));

    var completion = service.completeSigned("signed", "header");

    assertThat(completion.state()).isEqualTo(expectedState);
    assertThat(completion.requestId()).isEqualTo(candidate.requestId());
    assertThat(completion.reason()).isEqualTo(reason);
    verify(payments).hasRetainedCancellationForPaidFailure(invoice, lifecycleRequestId);
    verifyNoInteractions(provider);
    verify(payments, never()).retainSignedSuccess(any(), any());
  }

  @Test
  void alreadyCommittedPaymentReplaySurvivesLaterLifecycleAdvanceWithoutNewProviderRead()
      throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.candidateForSignedEvent(event)).thenReturn(Optional.of(candidate));
    when(payments.completed(invoice.subscriptionId(), lifecycleRequestId)).thenReturn(true);
    assertThat(service.completeSigned("signed", "header").state()).isEqualTo("COMMITTED");
    verifyNoInteractions(provider, lifecycle, actors, reauthentication);
    verify(inbox).retainOrReplay(event);
    verify(payments, never()).retainSignedSuccess(any(), any());
    verify(payments, times(2)).completed(invoice.subscriptionId(), lifecycleRequestId);
  }

  @Test
  void unmatchedSignedSuccessRetainsIntakeWithoutProviderOrFulfillment() throws Exception {
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.candidateForSignedEvent(event))
        .thenAnswer(ignored -> {
          assertThat(transactions.committedTransactions).isOne();
          return Optional.empty();
        });

    assertThat(service.completeSigned("signed", "header"))
        .isEqualTo(new AccountHostingFirstInvoicePaymentService.Completion("IGNORED", null, null));

    var intake = inOrder(inbox, payments);
    intake.verify(inbox).retainOrReplay(event);
    intake.verify(payments).candidateForSignedEvent(event);
    verifyNoInteractions(provider, lifecycle, actors, reauthentication);
    verify(payments, never()).retainSignedSuccess(any(), any());
  }

  @Test
  void ambientSqlAndForgedSignatureNeverReachProviderOrCompletion() throws Exception {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    assertThatThrownBy(() -> service.completeSigned("forged", "header"))
        .isInstanceOf(IllegalStateException.class);
    TransactionSynchronizationManager.setActualTransactionActive(false);
    when(verifier.verify("forged", "header"))
        .thenThrow(new IllegalArgumentException("signature refused"));
    assertThatThrownBy(() -> service.completeSigned("forged", "header"))
        .hasMessageContaining("signature refused");
    verifyNoInteractions(provider, inbox, payments, lifecycle);
  }

  @Test
  void expiredInvoiceRefusesBeforePrimaryAuthentication() {
    var invoice = signedCandidate().invoice();
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(invoice.ownerAccountId());
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          Function<AccountControlUiActorService.AccountAuthenticatedActor, Object> action =
              call.getArgument(1);
          return action.apply(actor);
        });
    when(payments.requireOwner(invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(invoice);
    var policy = mock(AccountRecentReauthenticationPolicy.Effective.class);
    when(policy.recentAgeSeconds()).thenReturn(300L);
    when(policy.maxClockSkewSeconds()).thenReturn(30L);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(2));
    var refusal = new IllegalStateException("First invoice expired");
    org.mockito.Mockito.doThrow(refusal)
        .when(payments)
        .requireReauthenticationEligible(invoice, invoice.ownerAccountId());
    when(reauthentication.reauthenticate(any(), any(), any()))
        .thenAnswer(call -> {
          Consumer<AccountRecentReauthenticationPolicy.Effective> check = call.getArgument(1);
          check.accept(policy);
          throw new AssertionError("An expired invoice must refuse before primary authentication");
        });

    assertThatThrownBy(() ->
            service.reauthenticate(
                "bearer",
                invoice.subscriptionId(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "person@example.test",
                "test-only-secret"))
        .isSameAs(refusal);
    verify(payments).requireReauthenticationEligible(invoice, invoice.ownerAccountId());
    verify(provider).confirmationTransportBudget();
    org.mockito.Mockito.verifyNoMoreInteractions(provider);
  }

  @Test
  void billingReauthenticationRequiresTransportHeadroomInsideOwnerPolicyCheck() {
    var invoice = signedCandidate().invoice();
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(invoice.ownerAccountId());
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          Function<AccountControlUiActorService.AccountAuthenticatedActor, Object> action =
              call.getArgument(1);
          return action.apply(actor);
        });
    when(payments.requireOwner(invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(invoice);
    var liveService = serviceAt(invoice.expiresAt().minusSeconds(60));
    var narrowPolicy = mock(AccountRecentReauthenticationPolicy.Effective.class);
    when(narrowPolicy.recentAgeSeconds()).thenReturn(5L);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));
    when(reauthentication.reauthenticate(any(), any(), any()))
        .thenAnswer(call -> {
          Consumer<AccountRecentReauthenticationPolicy.Effective> validatePolicy =
              call.getArgument(1);
          validatePolicy.accept(narrowPolicy);
          throw new AssertionError("The unusable policy must refuse before primary authentication");
        });

    assertThatThrownBy(() ->
            liveService.reauthenticate(
                "bearer",
                invoice.subscriptionId(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "person@example.test",
                "test-only-secret"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("billing reauthentication window must exceed");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void freshBillingReauthenticationRechecksDeadlineAtProofIssuance(boolean expiresDuringPrimary)
      throws com.stripe.exception.StripeException {
    var invoice = signedCandidate().invoice();
    // Availability and proof issuance are decided by the database, not clock skew.
    var liveService =
        serviceAt(
            expiresDuringPrimary
                ? invoice.expiresAt().minusSeconds(60)
                : invoice.expiresAt().plusMillis(250));
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(invoice.ownerAccountId());
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          Function<AccountControlUiActorService.AccountAuthenticatedActor, Object> action =
              call.getArgument(1);
          return action.apply(actor);
        });
    when(payments.requireOwner(invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(invoice);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));
    var effective = mock(AccountRecentReauthenticationPolicy.Effective.class);
    when(effective.recentAgeSeconds()).thenReturn(60L);
    when(effective.maxClockSkewSeconds()).thenReturn(0L);
    var evidence = mock(AccountRecentReauthenticationEvidence.class);
    UUID evidenceId = UUID.randomUUID();
    when(evidence.evidenceId()).thenReturn(evidenceId);
    when(reauthentication.reauthenticate(any(), any(), any()))
        .thenAnswer(call -> {
          Consumer<AccountRecentReauthenticationPolicy.Effective> check = call.getArgument(1);
          check.accept(effective);
          verify(payments).requireReauthenticationEligible(invoice, invoice.ownerAccountId());
          Consumer<Instant> checkIssuedAt = call.getArgument(2);
          Instant issuedAt =
              expiresDuringPrimary ? invoice.expiresAt() : invoice.expiresAt().minusSeconds(1);
          checkIssuedAt.accept(issuedAt);
          return evidence;
        });

    UUID reauthenticationRequestId = UUID.randomUUID();
    UUID confirmationRequestId = UUID.randomUUID();
    Supplier<UUID> invoke =
        () ->
            liveService.reauthenticate(
                "bearer",
                invoice.subscriptionId(),
                reauthenticationRequestId,
                confirmationRequestId,
                "person@example.test",
                "test-only-secret");
    if (expiresDuringPrimary) {
      assertThatThrownBy(invoke::get)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("First invoice expired");
    } else {
      assertThat(invoke.get()).isEqualTo(evidenceId);
    }

    var ownerRequest =
        org.mockito.ArgumentCaptor.forClass(AccountRecentReauthenticationService.Request.class);
    verify(reauthentication).reauthenticate(ownerRequest.capture(), any(), any());
    assertThat(ownerRequest.getValue())
        .extracting("requestId", "accountId", "purpose", "creationOperationId")
        .containsExactly(
            reauthenticationRequestId,
            invoice.ownerAccountId(),
            AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
            confirmationRequestId);
    verify(payments).requireReauthenticationEligible(invoice, invoice.ownerAccountId());
    verify(provider, never()).confirm(any(), any(), any());
  }

  @Test
  void settledInvoiceRefusesFreshBillingReauthenticationAtPrePrimaryCheck()
      throws com.stripe.exception.StripeException {
    var invoice = signedCandidate().invoice();
    var liveService = serviceAt(invoice.expiresAt().minusSeconds(60));
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(invoice.ownerAccountId());
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          Function<AccountControlUiActorService.AccountAuthenticatedActor, Object> action =
              call.getArgument(1);
          return action.apply(actor);
        });
    when(payments.requireOwner(invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(invoice);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));
    var effective = mock(AccountRecentReauthenticationPolicy.Effective.class);
    when(effective.recentAgeSeconds()).thenReturn(60L);
    when(effective.maxClockSkewSeconds()).thenReturn(0L);
    var refusal = new IllegalStateException("First invoice is no longer payable");
    when(reauthentication.reauthenticate(any(), any(), any()))
        .thenAnswer(call -> {
          Consumer<AccountRecentReauthenticationPolicy.Effective> check = call.getArgument(1);
          check.accept(effective);
          return null;
        });
    org.mockito.Mockito.doThrow(refusal)
        .when(payments)
        .requireReauthenticationEligible(invoice, invoice.ownerAccountId());

    assertThatThrownBy(() ->
            liveService.reauthenticate(
                "bearer",
                invoice.subscriptionId(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "person@example.test",
                "test-only-secret"))
        .isSameAs(refusal);
    verify(payments).requireReauthenticationEligible(invoice, invoice.ownerAccountId());
    verify(provider, never()).confirm(any(), any(), any());
  }

  @Test
  void exactBillingReauthenticationReplayKeepsItsExistingReplayPath() {
    var invoice = signedCandidate().invoice();
    var liveService = serviceAt(invoice.expiresAt());
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(invoice.ownerAccountId());
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          Function<AccountControlUiActorService.AccountAuthenticatedActor, Object> action =
              call.getArgument(1);
          return action.apply(actor);
        });
    when(payments.requireOwner(invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(invoice);
    var existing = mock(AccountRecentReauthenticationEvidence.class);
    UUID existingEvidenceId = UUID.randomUUID();
    when(existing.evidenceId()).thenReturn(existingEvidenceId);
    when(reauthentication.reauthenticate(any(), any(), any())).thenReturn(existing);
    org.mockito.Mockito.doThrow(new IllegalStateException("Invoice moved"))
        .when(payments)
        .requireReauthenticationEligible(invoice, invoice.ownerAccountId());

    assertThat(
            liveService.reauthenticate(
                "bearer",
                invoice.subscriptionId(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "person@example.test",
                "test-only-secret"))
        .isEqualTo(existingEvidenceId);
    verify(payments, never()).requireReauthenticationEligible(invoice, invoice.ownerAccountId());
  }

  private AccountHostingFirstInvoicePaymentService serviceAt(Instant now) {
    return new AccountHostingFirstInvoicePaymentService(
        actors,
        reauthentication,
        payments,
        inbox,
        provider,
        verifier,
        lifecycle,
        transactions,
        Clock.fixed(now, ZoneOffset.UTC));
  }

  @ParameterizedTest
  @CsvSource({"false, 7, 0", "false, 9, 3", "true, 9, 2", "true, 6, 0"})
  void billingPolicyWithoutConfirmationHeadroomRefusesConsent(
      boolean renewal, long ageSeconds, long skewSeconds) throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
        authorizationRequestId = renewal ? UUID.randomUUID() : requestId,
        evidenceId = UUID.randomUUID();
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(account);
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          java.util.function.Function<
                  AccountControlUiActorService.AccountAuthenticatedActor, Object>
              action = call.getArgument(1);
          return action.apply(actor);
        });
    var proof = mock(AccountRecentReauthenticationEvidence.class);
    when(proof.recentAgeSeconds()).thenReturn(ageSeconds);
    when(proof.maxClockSkewSeconds()).thenReturn(skewSeconds);
    when(reauthentication.requireCurrentBillingEvidenceLocked(
            evidenceId, account, authorizationRequestId))
        .thenReturn(proof);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));

    assertThatThrownBy(
            () -> {
              if (renewal) {
                service.renew(
                    "bearer",
                    subscription,
                    requestId,
                    authorizationRequestId,
                    4,
                    1,
                    evidenceId,
                    "tuple");
              } else {
                service.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple");
              }
            })
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("billing reauthentication window must exceed");
    verify(reauthentication, never()).validateAndConsumeLocked(any(), any(), any(), any());
    verifyNoInteractions(payments);
    verify(provider, never()).confirm(any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void consentDoesNotReturnFromTheOwnerCallbackAtItsDeadline(boolean renewal) throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
        authorization = renewal ? UUID.randomUUID() : requestId,
        evidenceId = UUID.randomUUID();
    Instant expiresAt = Instant.parse("2026-11-10T00:00:00Z");
    var liveService = serviceAt(expiresAt);
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(account);
    when(actor.expiresAt()).thenReturn(expiresAt);
    var proof = mock(AccountRecentReauthenticationEvidence.class);
    when(proof.recentAgeSeconds()).thenReturn(8L);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(2));
    when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, authorization))
        .thenReturn(proof);
    var callbackReturned = new AtomicBoolean();
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          java.util.function.Function<
                  AccountControlUiActorService.AccountAuthenticatedActor, Object>
              action = call.getArgument(1);
          Object result = action.apply(actor);
          callbackReturned.set(true);
          return result;
        });

    assertThatThrownBy(
            () -> {
              if (renewal) {
                liveService.renew(
                    "bearer", subscription, requestId, authorization, 4, 1, evidenceId, "tuple");
              } else {
                liveService.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple");
              }
            })
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("expired during first-invoice consent");
    assertThat(callbackReturned.get()).isFalse();
    if (renewal) {
      verify(payments)
          .renewAuthorization(
              account, requestId, authorization, subscription, 4, 1, "tuple", proof);
    } else {
      verify(payments).prepareConfirmation(account, requestId, subscription, 4, "tuple", proof);
    }
    verify(payments, never()).readDispatch(any(), any());
    verify(provider, never()).confirm(any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void renewedProofIsConsumedForItsOwnIdentityAndClaimRechecksCurrentOwnerAfterProviderReads(
      boolean bearerExpiresDuringProviderRead) throws Exception {
    UUID account = UUID.randomUUID(),
        original = UUID.randomUUID(),
        authorization = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        evidenceId = UUID.randomUUID();
    var liveService = serviceAt(Instant.parse("2026-11-09T23:59:30Z"));
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(account);
    var bearerExpiry = Instant.parse("2026-11-10T00:00:00Z");
    when(actor.expiresAt()).thenReturn(bearerExpiry);
    var providerReadCompleted = new AtomicBoolean();
    var bearerRefusal = new IllegalStateException("Original bearer expired");
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          if (bearerExpiresDuringProviderRead && providerReadCompleted.get()) throw bearerRefusal;
          java.util.function.Function<
                  AccountControlUiActorService.AccountAuthenticatedActor, Object>
              action = call.getArgument(1);
          return action.apply(actor);
        });
    var proof = mock(AccountRecentReauthenticationEvidence.class);
    when(proof.recentAgeSeconds()).thenReturn(8L);
    when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, authorization))
        .thenReturn(proof);
    var prepared = mock(ConfirmationDispatch.class);
    when(prepared.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(prepared.authorizationRequestId()).thenReturn(authorization);
    var dispatch = mock(ConfirmationDispatch.class);
    when(dispatch.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(dispatch.authorizationRequestId()).thenReturn(authorization);
    when(payments.renewAuthorization(
            account, original, authorization, subscription, 3, 1, "tuple", proof))
        .thenReturn(prepared);
    when(payments.readDispatch(prepared, account)).thenReturn(dispatch);
    var transportBudget = Duration.ofSeconds(2);
    when(provider.confirmationTransportBudget()).thenReturn(transportBudget);
    when(payments.claimCommand(dispatch, account, transportBudget, bearerExpiry)).thenReturn(null);
    var noHandoff = mock(StripeHostingFirstInvoicePaymentClient.Handoff.class);
    when(noHandoff.status()).thenReturn("AUTHORIZED_NOT_CONFIRMED");
    when(noHandoff.clientSecret()).thenReturn(null);
    when(provider.confirm(eq(dispatch), any(), any()))
        .thenAnswer(call -> {
          providerReadCompleted.set(true);
          java.util.function.Supplier<
                  net.firedevops.firemud.accountservice.repository
                      .AccountHostingFirstInvoicePaymentRepository.CommandClaim>
              claim = call.getArgument(1);
          assertThat(claim.get()).isNull();
          return noHandoff;
        });
    if (bearerExpiresDuringProviderRead) {
      assertThatThrownBy(() ->
              liveService.renew(
                  "bearer", subscription, original, authorization, 3, 1, evidenceId, "tuple"))
          .isSameAs(bearerRefusal);
      verify(payments, never()).claimCommand(any(), any(), any(), any());
    } else {
      var result =
          liveService.renew(
              "bearer", subscription, original, authorization, 3, 1, evidenceId, "tuple");
      assertThat(result.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
      assertThat(result.clientSecret()).isNull();
      verify(payments).claimCommand(dispatch, account, transportBudget, bearerExpiry);
    }
    verify(payments).readDispatch(prepared, account);
    assertThat(providerReadCompleted.get()).isTrue();
    verify(reauthentication)
        .validateAndConsumeLocked(
            proof, account, AccountRecentReauthenticationPolicy.BILLING_PURPOSE, authorization);
    verify(reauthentication, times(bearerExpiresDuringProviderRead ? 2 : 3))
        .requireCurrentBillingEvidenceLocked(evidenceId, account, authorization);
    verify(payments, never()).validateHandoffAuthorization(dispatch, account, proof);
    verifyNoInteractions(inbox, lifecycle, verifier);
  }

  @ParameterizedTest
  @ValueSource(strings = {"AUTHORIZED", "INSUFFICIENT_BUDGET", "REFUSED"})
  void finalDispatchAuthorizationUsesExactClaimActorEvidenceBudgetAndBearerExpiry(String outcome)
      throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
        evidenceId = UUID.randomUUID();
    long expectedRowVersion = 7;
    String acceptedTupleDigest = "sha256:" + "d".repeat(64);
    var liveService = serviceAt(Instant.parse("2026-11-09T23:59:30Z"));
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(account);
    var bearerExpiry = Instant.parse("2026-11-10T00:00:00Z");
    when(actor.expiresAt()).thenReturn(bearerExpiry);
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          java.util.function.Function<
                  AccountControlUiActorService.AccountAuthenticatedActor, Object>
              action = call.getArgument(1);
          return action.apply(actor);
        });
    var proof = mock(AccountRecentReauthenticationEvidence.class);
    when(proof.recentAgeSeconds()).thenReturn(8L);
    var finalProof = mock(AccountRecentReauthenticationEvidence.class);
    when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, requestId))
        .thenReturn(proof, proof, proof, finalProof);
    var prepared = mock(ConfirmationDispatch.class);
    when(prepared.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(prepared.authorizationRequestId()).thenReturn(requestId);
    var dispatch = mock(ConfirmationDispatch.class);
    when(dispatch.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(dispatch.authorizationRequestId()).thenReturn(requestId);
    when(payments.prepareConfirmation(
            account, requestId, subscription, expectedRowVersion, acceptedTupleDigest, proof))
        .thenReturn(prepared);
    when(payments.readDispatch(prepared, account)).thenReturn(dispatch);
    var transportBudget = Duration.ofSeconds(2);
    when(provider.confirmationTransportBudget()).thenReturn(transportBudget);
    var claim =
        mock(
            net.firedevops.firemud.accountservice.repository
                .AccountHostingFirstInvoicePaymentRepository.CommandClaim.class);
    when(payments.claimCommand(dispatch, account, transportBudget, bearerExpiry)).thenReturn(claim);
    var refusal = new IllegalStateException("final authorization refused");
    if (!"AUTHORIZED".equals(outcome)) {
      var failure =
          "INSUFFICIENT_BUDGET".equals(outcome)
              ? new InsufficientDispatchBudgetException()
              : refusal;
      org.mockito.Mockito.doThrow(failure)
          .when(payments)
          .authorizeClaimedDispatch(
              dispatch, claim, account, finalProof, transportBudget, bearerExpiry);
    }
    var handoff = mock(StripeHostingFirstInvoicePaymentClient.Handoff.class);
    when(provider.confirm(eq(dispatch), any(), any()))
        .thenAnswer(call -> {
          java.util.function.Supplier<
                  net.firedevops.firemud.accountservice.repository
                      .AccountHostingFirstInvoicePaymentRepository.CommandClaim>
              claimCommand = call.getArgument(1);
          java.util.function.Function<
                  net.firedevops.firemud.accountservice.repository
                      .AccountHostingFirstInvoicePaymentRepository.CommandClaim,
                  Instant>
              authorizeDispatch = call.getArgument(2);
          var exactClaim = claimCommand.get();
          assertThat(exactClaim).isSameAs(claim);
          assertThat(authorizeDispatch.apply(exactClaim)).isEqualTo(bearerExpiry);
          return handoff;
        });

    if ("REFUSED".equals(outcome)) {
      assertThatThrownBy(() ->
              liveService.confirm(
                  "bearer",
                  subscription,
                  requestId,
                  expectedRowVersion,
                  evidenceId,
                  acceptedTupleDigest))
          .isSameAs(refusal);
    } else {
      var result =
          liveService.confirm(
              "bearer",
              subscription,
              requestId,
              expectedRowVersion,
              evidenceId,
              acceptedTupleDigest);
      if ("INSUFFICIENT_BUDGET".equals(outcome)) {
        assertThat(result.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
        assertThat(result.clientSecret()).isNull();
      } else {
        assertThat(result).isSameAs(handoff);
      }
    }

    verify(payments)
        .prepareConfirmation(
            account, requestId, subscription, expectedRowVersion, acceptedTupleDigest, proof);
    var dispatchOrder = inOrder(payments, reauthentication);
    dispatchOrder.verify(payments).claimCommand(dispatch, account, transportBudget, bearerExpiry);
    dispatchOrder
        .verify(reauthentication)
        .requireCurrentBillingEvidenceLocked(evidenceId, account, requestId);
    dispatchOrder
        .verify(payments)
        .authorizeClaimedDispatch(
            dispatch, claim, account, finalProof, transportBudget, bearerExpiry);
    verify(payments, never()).validateHandoffAuthorization(dispatch, account, proof);
    verifyNoInteractions(inbox, lifecycle, verifier);
  }

  @Test
  void secretHandoffIsWithheldWhenAuthorizationChangesDuringProviderRead() throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
        evidenceId = UUID.randomUUID();
    var liveService = serviceAt(Instant.parse("2026-11-09T23:59:30Z"));
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(account);
    when(actor.expiresAt()).thenReturn(Instant.parse("2026-11-10T00:00:00Z"));
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          java.util.function.Function<
                  AccountControlUiActorService.AccountAuthenticatedActor, Object>
              action = call.getArgument(1);
          return action.apply(actor);
        });
    var proof = mock(AccountRecentReauthenticationEvidence.class);
    when(proof.recentAgeSeconds()).thenReturn(8L);
    when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, requestId))
        .thenReturn(proof);
    var dispatch = mock(ConfirmationDispatch.class);
    when(dispatch.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(dispatch.authorizationRequestId()).thenReturn(requestId);
    when(dispatch.authorizationVersion()).thenReturn(1L);
    when(payments.prepareConfirmation(account, requestId, subscription, 4, "tuple", proof))
        .thenReturn(dispatch);
    when(payments.readDispatch(dispatch, account)).thenReturn(dispatch);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));
    var providerHandoff = mock(StripeHostingFirstInvoicePaymentClient.Handoff.class);
    when(providerHandoff.clientSecret()).thenReturn("pi_exact_secret_controlled");
    var currentAuthorizationVersion = new AtomicLong(1);
    when(provider.confirm(eq(dispatch), any(), any()))
        .thenAnswer(call -> {
          currentAuthorizationVersion.incrementAndGet();
          return providerHandoff;
        });
    doAnswer(
            call -> {
              if (dispatch.authorizationVersion() != currentAuthorizationVersion.get()) {
                throw new IllegalStateException("authorization superseded");
              }
              return null;
            })
        .when(payments)
        .validateHandoffAuthorization(dispatch, account, proof);

    assertThatThrownBy(
            () -> liveService.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("authorization superseded");

    var handoff = inOrder(payments, provider);
    handoff.verify(payments).readDispatch(dispatch, account);
    handoff.verify(provider).confirm(eq(dispatch), any(), any());
    handoff.verify(payments).validateHandoffAuthorization(dispatch, account, proof);
    verify(payments, never()).claimCommand(any(), any(), any(), any());
  }

  @ParameterizedTest
  @CsvSource({"0, 1, true", "1, 0, true", "1, 1, false"})
  void secretHandoffRequiresCurrentBearerAndInvoiceAfterDisclosureTransaction(
      long invoiceExpiryOffset, long bearerExpiryOffset, boolean expired) throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
        evidenceId = UUID.randomUUID();
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(account);
    Instant transactionReturnedAt = Instant.parse("2026-11-10T00:00:00Z");
    Instant validUntil = transactionReturnedAt.plusMillis(invoiceExpiryOffset);
    Instant bearerExpiry = transactionReturnedAt.plusMillis(bearerExpiryOffset);
    when(actor.expiresAt()).thenReturn(bearerExpiry);
    var now = new AtomicReference<>(transactionReturnedAt.minusMillis(1));
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(call -> now.get());
    var actorCalls = new AtomicLong();
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          java.util.function.Function<
                  AccountControlUiActorService.AccountAuthenticatedActor, Object>
              action = call.getArgument(1);
          Object result = action.apply(actor);
          if (actorCalls.incrementAndGet() == 3) now.set(transactionReturnedAt);
          return result;
        });
    var proof = mock(AccountRecentReauthenticationEvidence.class);
    when(proof.recentAgeSeconds()).thenReturn(8L);
    when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, requestId))
        .thenReturn(proof);
    var dispatch = mock(ConfirmationDispatch.class);
    when(dispatch.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(dispatch.authorizationRequestId()).thenReturn(requestId);
    when(dispatch.validUntil()).thenReturn(validUntil);
    when(payments.prepareConfirmation(account, requestId, subscription, 4, "tuple", proof))
        .thenReturn(dispatch);
    when(payments.readDispatch(dispatch, account)).thenReturn(dispatch);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));
    var providerHandoff = mock(StripeHostingFirstInvoicePaymentClient.Handoff.class);
    when(providerHandoff.clientSecret()).thenReturn("pi_exact_secret_controlled");
    when(provider.confirm(eq(dispatch), any(), any())).thenReturn(providerHandoff);
    doAnswer(
            call -> {
              assertThat(now.get()).isBefore(validUntil).isBefore(bearerExpiry);
              return null;
            })
        .when(payments)
        .validateHandoffAuthorization(dispatch, account, proof);
    var checkout =
        new AccountHostingFirstInvoicePaymentService(
            actors,
            reauthentication,
            payments,
            inbox,
            provider,
            verifier,
            lifecycle,
            new LocalTransactions(),
            clock);

    if (expired) {
      assertThatThrownBy(
              () -> checkout.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Exact current first-invoice owner/payment evidence refused");
    } else {
      assertThat(
              checkout
                  .confirm("bearer", subscription, requestId, 4, evidenceId, "tuple")
                  .clientSecret())
          .isEqualTo("pi_exact_secret_controlled");
    }

    verify(payments).validateHandoffAuthorization(dispatch, account, proof);
    assertThat(now.get()).isEqualTo(transactionReturnedAt);
  }

  private static ConfirmationDispatch signedCandidate() {
    var invoice =
        new AccountHostingFirstInvoicePayment(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1,
            "sub_exact",
            "cus_exact",
            "pm_exact",
            "in_exact",
            "pi_exact",
            2400,
            "usd",
            "sha256:" + "a".repeat(64),
            "price_exact",
            1,
            1,
            "sha256:" + "b".repeat(64),
            false,
            Instant.parse("2026-11-01T00:00:00Z"),
            Instant.parse("2026-11-01T23:00:00Z"));
    var candidate = mock(ConfirmationDispatch.class);
    when(candidate.invoice()).thenReturn(invoice);
    when(candidate.requestId()).thenReturn(UUID.randomUUID());
    when(candidate.lifecycleRequestId()).thenReturn(UUID.randomUUID());
    when(candidate.expectedRowVersion()).thenReturn(3L);
    return candidate;
  }

  private static final class LocalTransactions extends AbstractPlatformTransactionManager {
    private static final long serialVersionUID = 1L;

    private transient Object currentTransaction;
    private int committedTransactions;
    private boolean signedSuccessPending;
    private boolean signedSuccessCommitted;

    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
      currentTransaction = transaction;
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
      currentTransaction = null;
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
      committedTransactions++;
      if (signedSuccessPending) {
        signedSuccessCommitted = true;
        signedSuccessPending = false;
      }
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
      signedSuccessPending = false;
    }
  }
}
