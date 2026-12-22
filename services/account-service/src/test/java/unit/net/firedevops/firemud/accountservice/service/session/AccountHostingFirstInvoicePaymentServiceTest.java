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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountAuthorityUnavailable;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.SignedPaymentRead;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ClaimTransportBudgetRefused;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.LatePaidReplayObservationUnavailable;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.RetainedSuccess;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Outcome;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.TransitionResult;
import net.firedevops.firemud.accountservice.repository.StripeEventInboxRepository;
import net.firedevops.firemud.accountservice.service.AccountHostingSubscriptionLifecycleService;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationException;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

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

  @Test
  void authenticatedOwnerReadExposesOnlyTheVerifiedOriginalReferenceWithoutRestoringProof() {
    var invoice = signedCandidate().invoice();
    var original = UUID.randomUUID();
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
    when(payments.ownerRowVersion(invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(3L);
    when(payments.preRowOriginalRequestId(invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(original);
    var view = service.describeOwner("bearer", invoice.subscriptionId());
    assertThat(view.preRowOriginalRequestId()).isEqualTo(original);
    assertThat(view.confirmationRequestId()).isNull();
    assertThat(view.authorizationVersion()).isZero();
    assertThat(view.expectedRowVersion()).isEqualTo(3);
    assertThat(view.tupleDigest()).isEqualTo(invoice.digest());
    verifyNoInteractions(reauthentication, provider, lifecycle, inbox, verifier);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void initialFulfillmentAndReplayUseTheSameImmutableReceiptAfterAuthorityAdvance(
      boolean refreshSample) throws Exception {
    var time = new java.util.concurrent.atomic.AtomicLong();
    var service =
        new AccountHostingFirstInvoicePaymentService(
            actors,
            reauthentication,
            payments,
            inbox,
            provider,
            verifier,
            lifecycle,
            transactions,
            Clock.systemUTC(),
            time::get);
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    long expectedVersion = candidate.expectedRowVersion();
    when(candidate.validUntil()).thenReturn(Instant.EPOCH);
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(candidate, false));
    when(payments.completed(invoice.subscriptionId(), lifecycleRequestId)).thenReturn(false, true);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(provider.observeSignedPayment(invoice))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          return new SignedPaymentRead.Paid(observed);
        });
    if (refreshSample) {
      when(payments.signedSuccessObservationClockDelay(observed))
          .thenAnswer(call -> {
            time.set(Duration.ofMillis(600).toNanos());
            return Duration.ofMillis(800);
          })
          .thenReturn(Duration.ofMillis(1));
    } else {
      when(payments.signedSuccessObservationClockDelay(observed)).thenReturn(Duration.ZERO);
    }
    when(payments.retainSignedOutcome(event, observed))
        .thenReturn(new AccountHostingFirstInvoicePaymentRepository.SignedOutcome(candidate, null));
    var committed = new TransitionResult(lifecycleRequestId, Outcome.COMMITTED, 5, null);
    when(lifecycle.reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            expectedVersion,
            invoice.providerSubscriptionId(),
            null))
        .thenReturn(committed);
    var expected =
        new AccountHostingFirstInvoicePaymentService.Completion("COMMITTED", candidate.requestId());
    assertThat(service.completeSigned("signed", "header")).isEqualTo(expected);
    assertThat(service.completeSigned("signed", "header")).isEqualTo(expected);
    verify(payments, times(refreshSample ? 2 : 1)).signedSuccessObservationClockDelay(observed);
    verify(lifecycle, never()).readCurrent(invoice.tenantId());
    verify(payments, times(4)).completed(invoice.subscriptionId(), lifecycleRequestId);
    verify(lifecycle, times(1))
        .reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            expectedVersion,
            invoice.providerSubscriptionId(),
            null);
    verify(provider, times(1)).observeSignedPayment(invoice);
    verify(provider, times(0)).confirm(any(), any(), any());
    verify(payments, times(1)).retainSignedOutcome(event, observed);
    verifyNoInteractions(actors, reauthentication);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void delayedSignedSuccessReadsExactImmutableFulfillmentInOwnerOrder(boolean receiptReadable)
      throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    long expectedVersion = candidate.expectedRowVersion();
    when(candidate.validUntil()).thenReturn(Instant.EPOCH);
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(candidate, false));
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
    when(provider.observeSignedPayment(invoice)).thenReturn(new SignedPaymentRead.Paid(observed));
    when(payments.signedSuccessObservationClockDelay(observed)).thenReturn(Duration.ZERO);
    when(payments.retainSignedOutcome(event, observed))
        .thenReturn(new AccountHostingFirstInvoicePaymentRepository.SignedOutcome(candidate, null));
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
      assertThat(service.completeSigned("signed", "header"))
          .isEqualTo(
              new AccountHostingFirstInvoicePaymentService.Completion(
                  "COMMITTED", candidate.requestId()));
    } else {
      assertThatThrownBy(() -> service.completeSigned("signed", "header"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Independent first-invoice fulfillment readback refused");
    }
    var delivery = inOrder(inbox, payments, provider, lifecycle);
    delivery.verify(inbox).retainOrReplay(event);
    delivery.verify(payments).classifySignedEvent(event);
    delivery.verify(payments).completed(subscriptionId, lifecycleRequestId);
    delivery.verify(provider).observeSignedPayment(invoice);
    delivery.verify(payments).signedSuccessObservationClockDelay(observed);
    delivery.verify(payments).retainSignedOutcome(event, observed);
    verify(provider).observeSignedPayment(invoice);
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
  void openInvoiceAndExpiredObservationKeepTheSameSignedDeliveryRetryable() throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    UUID confirmationId = candidate.requestId();
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    var paid = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(candidate, false));
    when(payments.completed(invoice.subscriptionId(), lifecycleRequestId))
        .thenReturn(false, false, false, true);
    when(provider.observeSignedPayment(invoice))
        .thenReturn(
            SignedPaymentRead.Pending.OPEN_INVOICE,
            new SignedPaymentRead.Paid(paid),
            new SignedPaymentRead.Paid(paid));
    when(payments.signedSuccessObservationClockDelay(paid)).thenReturn(Duration.ZERO);
    when(payments.retainSignedOutcome(event, paid))
        .thenThrow(LatePaidReplayObservationUnavailable.class)
        .thenReturn(new AccountHostingFirstInvoicePaymentRepository.SignedOutcome(candidate, null));
    when(lifecycle.reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            candidate.expectedRowVersion(),
            invoice.providerSubscriptionId(),
            null))
        .thenReturn(new TransitionResult(lifecycleRequestId, Outcome.COMMITTED, 5, null));

    assertThat(service.completeSigned("signed", "header"))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentService.Completion(
                "RECONCILING", confirmationId, "FIRST_INVOICE_STILL_OPEN"));
    verify(inbox).retainOrReplay(event);
    verify(payments, never()).retainSignedOutcome(any(), any());
    verifyNoInteractions(lifecycle);

    assertThat(service.completeSigned("signed", "header"))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentService.Completion(
                "RECONCILING", confirmationId, "FIRST_INVOICE_OBSERVATION_EXPIRED"));
    verifyNoInteractions(lifecycle);

    assertThat(service.completeSigned("signed", "header"))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentService.Completion("COMMITTED", confirmationId));
    verify(inbox, times(3)).retainOrReplay(event);
    verify(provider, times(3)).observeSignedPayment(invoice);
    verify(provider, never()).confirm(any(), any(), any());
    verify(payments, times(2)).retainSignedOutcome(event, paid);
    verify(lifecycle)
        .reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            candidate.expectedRowVersion(),
            invoice.providerSubscriptionId(),
            null);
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
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(candidate, false));
    when(payments.signedSuccessObservationClockDelay(observed)).thenReturn(Duration.ZERO);
    when(payments.retainSignedOutcome(event, observed))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          transactions.signedSuccessPending = true;
          return new AccountHostingFirstInvoicePaymentRepository.SignedOutcome(candidate, null);
        });
    var lifecycleCommitted = new AtomicBoolean();
    when(payments.completed(subscriptionId, lifecycleRequestId))
        .thenAnswer(call -> lifecycleCommitted.get());
    when(payments.retainedSuccess(subscriptionId))
        .thenAnswer(call ->
            transactions.signedSuccessCommitted
                ? Optional.of(new RetainedSuccess(confirmationId, lifecycleRequestId, false, null))
                : Optional.empty());
    when(provider.observeSignedPayment(invoice)).thenReturn(new SignedPaymentRead.Paid(observed));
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

    verify(provider).observeSignedPayment(invoice);
    verify(payments).signedSuccessObservationClockDelay(observed);
    verify(payments).retainSignedOutcome(event, observed);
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
  void signedSuccessAheadOfDatabaseBeyondBoundStaysHeld() throws Exception {
    var candidate = signedCandidate();
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(candidate, false));
    when(provider.observeSignedPayment(candidate.invoice()))
        .thenReturn(new SignedPaymentRead.Paid(observed));
    when(payments.signedSuccessObservationClockDelay(observed)).thenReturn(Duration.ofSeconds(2));

    assertThatThrownBy(() -> service.completeSigned("signed", "header"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("The original signed observation is ahead of PostgreSQL");

    verify(provider).observeSignedPayment(candidate.invoice());
    verify(payments, never()).retainSignedOutcome(any(), any());
    verifyNoInteractions(lifecycle);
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

  @Test
  void ownerReadsReconciliationFromExactSignedIntakeWithoutProviderWork() {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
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
    UUID requestId = candidate.requestId();
    when(payments.confirmationRequestId(invoice.subscriptionId())).thenReturn(requestId);
    when(payments.hasQualifyingSignedSuccessIntake(invoice, requestId)).thenReturn(true);
    org.mockito.Mockito.lenient()
        .when(payments.preRowOriginalRequestId(invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(UUID.randomUUID());

    var status = service.describeOwner("bearer", invoice.subscriptionId());

    assertThat(status.state()).isEqualTo("RECONCILING");
    assertThat(status.confirmationRequestId()).isEqualTo(candidate.requestId());
    assertThat(status.preRowOriginalRequestId()).isNull();
    verifyNoInteractions(inbox, reauthentication, provider, lifecycle);
  }

  @ParameterizedTest
  @CsvSource({
    "false,false,RECONCILING",
    "true,false,RECONCILING",
    "false,true,OPERATOR_RECONCILIATION_REQUIRED"
  })
  void ownerDistinguishesHeldSignedIntakeFromRetainedOperatorObligation(
      boolean consentNowExists, boolean hasOperatorObligation, String expectedState) {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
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
    UUID confirmationRequestId = consentNowExists ? candidate.requestId() : null;
    when(payments.confirmationRequestId(invoice.subscriptionId()))
        .thenReturn(confirmationRequestId);
    when(payments.hasRetainedUnconsentedPaidOwnerConflict(invoice))
        .thenReturn(hasOperatorObligation);
    if (!hasOperatorObligation) {
      when(payments.hasReconciliationOnlySignedSuccessIntake(invoice)).thenReturn(true);
    }

    var status = service.describeOwner("bearer", invoice.subscriptionId());

    assertThat(status.state()).isEqualTo(expectedState);
    if (hasOperatorObligation) {
      verify(payments, never()).hasReconciliationOnlySignedSuccessIntake(invoice);
    }
    assertThat(status.confirmationRequestId()).isEqualTo(confirmationRequestId);
    assertThat(status.preRowOriginalRequestId()).isNull();
    verifyNoInteractions(inbox, reauthentication, provider, lifecycle);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        PAID_FIRST_INVOICE_PROVIDER_CANCELED,
        "ATTEMPT_OR_STALL_BUDGET",
        "ABSOLUTE_DEADLINE"
      })
  void ownerReadsPaidCancellationAndItsCommittedResolutionWithoutProviderWork(
      String failureReason) {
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
    assertThat(held.state()).isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    assertThat(held.confirmationRequestId()).isEqualTo(confirmationId);
    verify(payments, never()).hasCommittedCancellationForPaidFailure(invoice, lifecycleRequestId);

    when(payments.hasCanceledCheckout(invoice)).thenReturn(true);
    var unprovedCancellation = service.describeOwner("bearer", subscriptionId);
    assertThat(unprovedCancellation.state()).isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    assertThat(unprovedCancellation.preRowOriginalRequestId()).isNull();
    var canceled = service.describeOwner("bearer", subscriptionId);
    assertThat(canceled.state()).isEqualTo("CANCELED");
    assertThat(canceled.confirmationRequestId()).isEqualTo(confirmationId);
    assertThat(canceled.preRowOriginalRequestId()).isNull();

    when(payments.retainedSuccess(subscriptionId)).thenReturn(Optional.empty());
    assertThat(service.describeOwner("bearer", subscriptionId).state()).isEqualTo("CANCELED");
    when(payments.hasReconciliationOnlySignedSuccessIntake(invoice)).thenReturn(true);
    when(payments.confirmationRequestId(subscriptionId)).thenReturn(null);
    var canceledWithoutConsent = service.describeOwner("bearer", subscriptionId);
    assertThat(canceledWithoutConsent.state()).isEqualTo("RECONCILING");
    assertThat(canceledWithoutConsent.preRowOriginalRequestId()).isNull();
    when(payments.confirmationRequestId(subscriptionId)).thenReturn(confirmationId);
    when(payments.hasQualifyingSignedSuccessIntake(invoice, confirmationId)).thenReturn(true);
    assertThat(service.describeOwner("bearer", subscriptionId).state()).isEqualTo("RECONCILING");
    when(payments.hasRetainedLatePaidConflict(invoice, confirmationId)).thenReturn(true);
    var latePaidConflict = service.describeOwner("bearer", subscriptionId);
    assertThat(latePaidConflict.state()).isEqualTo("OPERATOR_RECONCILIATION_REQUIRED");
    assertThat(latePaidConflict.confirmationRequestId()).isEqualTo(confirmationId);
    assertThat(latePaidConflict.preRowOriginalRequestId()).isNull();
    when(payments.confirmationRequestId(subscriptionId)).thenReturn(null);
    when(payments.hasReconciliationOnlySignedSuccessIntake(invoice)).thenReturn(false);
    var canceledWithoutConfirmation = service.describeOwner("bearer", subscriptionId);
    assertThat(canceledWithoutConfirmation.state()).isEqualTo("CANCELED");
    assertThat(canceledWithoutConfirmation.confirmationRequestId()).isNull();
    assertThat(canceledWithoutConfirmation.preRowOriginalRequestId()).isNull();
    verify(payments, never()).preRowOriginalRequestId(any(), any());
    verify(payments, times(2)).hasCommittedCancellationForPaidFailure(invoice, lifecycleRequestId);
    verifyNoInteractions(reauthentication, provider, lifecycle);
  }

  @ParameterizedTest
  @ValueSource(strings = {"PAID_FIRST_INVOICE_PROVIDER_CANCELED", "ATTEMPT_OR_STALL_BUDGET"})
  void paidTerminalReconciliationPreservesOperatorStateAndReasonOnRetry(String reason)
      throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    var retained = new RetainedSuccess(candidate.requestId(), lifecycleRequestId, true, reason);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(candidate, false));
    when(payments.retainedSuccess(invoice.subscriptionId()))
        .thenReturn(Optional.empty(), Optional.of(retained));
    when(provider.observeSignedPayment(invoice)).thenReturn(new SignedPaymentRead.Paid(observed));
    when(payments.signedSuccessObservationClockDelay(observed)).thenReturn(Duration.ZERO);
    when(payments.retainSignedOutcome(event, observed))
        .thenReturn(new AccountHostingFirstInvoicePaymentRepository.SignedOutcome(candidate, null));
    when(lifecycle.reconcile(
            lifecycleRequestId,
            invoice.creationRequestId(),
            candidate.expectedRowVersion(),
            invoice.providerSubscriptionId(),
            null))
        .thenReturn(new TransitionResult(lifecycleRequestId, Outcome.TERMINAL_FAILURE, 0, reason));

    var completion = service.completeSigned("signed", "header");
    assertThat(completion)
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentService.Completion(
                "OPERATOR_RECONCILIATION_REQUIRED", candidate.requestId(), reason));
    assertThat(service.completeSigned("signed", "header")).isEqualTo(completion);
    verify(provider).observeSignedPayment(invoice);
    verify(payments).retainSignedOutcome(event, observed);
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
    PAID_FIRST_INVOICE_PROVIDER_CANCELED + ", false",
    PAID_FIRST_INVOICE_PROVIDER_CANCELED + ", true",
    "ATTEMPT_OR_STALL_BUDGET, false",
    "ATTEMPT_OR_STALL_BUDGET, true"
  })
  void signedPaidFailureReplayReportsCanceledOnlyAfterExactCommittedCancellation(
      String reason, boolean cancellationCommitted) throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    var retained = new RetainedSuccess(candidate.requestId(), lifecycleRequestId, true, reason);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(candidate, false));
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

    assertThat(completion.state())
        .isEqualTo(cancellationCommitted ? "CANCELED" : "OPERATOR_RECONCILIATION_REQUIRED");
    assertThat(completion.requestId()).isEqualTo(candidate.requestId());
    assertThat(completion.reason()).isEqualTo(reason);
    verify(payments).hasRetainedCancellationForPaidFailure(invoice, lifecycleRequestId);
    verifyNoInteractions(provider);
    verify(payments, never()).retainSignedSuccess(any(), any());
    verify(payments, never()).retainSignedOutcome(any(), any());
  }

  @Test
  void vetoOnlyExactIntakeReconcilesWithoutProviderOrLifecycleWork() throws Exception {
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, true, true));
    assertThat(service.completeSigned("signed", "header").state()).isEqualTo("RECONCILING");
    verify(inbox).retainOrReplay(event);
    verifyNoInteractions(provider, lifecycle);
    verify(payments, never()).hasPreConsentLatePaidReplay(any());
  }

  @Test
  void exactLatePaidConflictReplayNeverReadsProviderOrChangesLifecycle() throws Exception {
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    UUID requestId = UUID.randomUUID();
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.retainedSignedConflictRequestId(event)).thenReturn(requestId);

    assertThat(service.completeSigned("signed", "header"))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentService.Completion(
                "OPERATOR_RECONCILIATION_REQUIRED", requestId));

    verify(inbox).retainOrReplay(event);
    verify(payments).retainedSignedConflictRequestId(event);
    verifyNoInteractions(provider, lifecycle, actors, reauthentication);
  }

  @Test
  void unrelatedSignedEventIsRetainedWithoutDispatchOrLifecycleWork() throws Exception {
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    when(verifier.verify("signed", "header")).thenReturn(event);

    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, false));

    assertThat(service.completeSigned("signed", "header"))
        .isEqualTo(new AccountHostingFirstInvoicePaymentService.Completion("IGNORED", null));

    verify(inbox).retainOrReplay(event);
    verify(payments).classifySignedEvent(event);
    verifyNoInteractions(provider, lifecycle, actors, reauthentication);
  }

  @Test
  void verifiedUnconsentedPaymentBeforeCancellationReturnsOperatorWithoutProviderWork()
      throws Exception {
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    UUID operator = UUID.randomUUID();
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, true));
    when(payments.retainUnconsentedSignedSuccess(event)).thenReturn(operator);
    assertThat(service.completeSigned("signed", "header"))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentService.Completion(
                "OPERATOR_RECONCILIATION_REQUIRED", operator));
    verify(inbox).retainOrReplay(event);
    verifyNoInteractions(provider, lifecycle, actors, reauthentication);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "first_invoice_primary_paid_observation_expired",
        "first_invoice_related_paid_observation_expired",
        "unrelated_constraint"
      })
  void verifiedUnconsentedLatePaymentRecordsOnlyOperatorConflict(String firstFailureConstraint)
      throws Exception {
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    var invoice = mock(AccountHostingFirstInvoicePayment.class);
    var observed = mock(StripeHostingFirstInvoicePaymentClient.Observation.class);
    UUID cancellationId = UUID.randomUUID();
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, true));
    when(payments.unconsentedCanceledInvoice(event)).thenReturn(invoice);
    when(provider.observeSignedPayment(invoice)).thenReturn(new SignedPaymentRead.Paid(observed));
    when(payments.signedSuccessObservationClockDelay(observed)).thenReturn(Duration.ZERO);
    var retained =
        new AccountHostingFirstInvoicePaymentRepository.SignedOutcome(null, cancellationId);
    if (firstFailureConstraint.isEmpty()) {
      when(payments.retainSignedOutcome(event, observed)).thenReturn(retained);
    } else {
      var postgres = mock(PSQLException.class);
      var detail = mock(ServerErrorMessage.class);
      when(postgres.getSQLState()).thenReturn("23514");
      when(postgres.getServerErrorMessage()).thenReturn(detail);
      when(detail.getConstraint()).thenReturn(firstFailureConstraint);
      var wrapped = new IllegalStateException(postgres);
      when(payments.retainSignedOutcome(event, observed)).thenThrow(wrapped).thenReturn(retained);
      if ("unrelated_constraint".equals(firstFailureConstraint)) {
        assertThatThrownBy(() -> service.completeSigned("signed", "header")).isSameAs(wrapped);
        verify(inbox).retainOrReplay(event);
        verify(provider, never()).confirm(any(), any(), any());
        verifyNoInteractions(lifecycle, actors, reauthentication);
        return;
      }
      assertThat(service.completeSigned("signed", "header"))
          .isEqualTo(
              new AccountHostingFirstInvoicePaymentService.Completion(
                  "RECONCILING", null, "FIRST_INVOICE_OBSERVATION_EXPIRED"));
    }

    assertThat(service.completeSigned("signed", "header"))
        .isEqualTo(
            new AccountHostingFirstInvoicePaymentService.Completion(
                "OPERATOR_RECONCILIATION_REQUIRED", cancellationId));

    int attempts = firstFailureConstraint.isEmpty() ? 1 : 2;
    verify(inbox, times(attempts)).retainOrReplay(event);
    verify(provider, times(attempts)).observeSignedPayment(invoice);
    verify(provider, times(0)).confirm(any(), any(), any());
    verifyNoInteractions(lifecycle, actors, reauthentication);
  }

  @Test
  void alreadyCommittedPaymentReplaySurvivesLaterLifecycleAdvanceWithoutNewProviderRead()
      throws Exception {
    var candidate = signedCandidate();
    var invoice = candidate.invoice();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    when(payments.classifySignedEvent(event))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.SignedClassification(candidate, false));
    when(payments.completed(invoice.subscriptionId(), lifecycleRequestId)).thenReturn(true);
    assertThat(service.completeSigned("signed", "header").state()).isEqualTo("COMMITTED");
    verifyNoInteractions(provider, lifecycle, actors, reauthentication);
    verify(inbox).retainOrReplay(event);
    verify(payments, never()).retainSignedOutcome(any(), any());
    verify(payments, times(2)).completed(invoice.subscriptionId(), lifecycleRequestId);
  }

  @Test
  void unmatchedSignedSuccessRetainsIntakeWithoutProviderOrFulfillment() throws Exception {
    var event = mock(StripeHostingWebhookVerifier.VerifiedEvent.class);
    when(verifier.verify("signed", "header")).thenReturn(event);
    var intakeTransaction = new AtomicReference<Object>();
    doAnswer(
            ignored -> {
              assertThat(transactions.currentTransaction).isNotNull();
              intakeTransaction.set(transactions.currentTransaction);
              return null;
            })
        .when(inbox)
        .retainOrReplay(event);
    when(payments.retainedSignedConflictRequestId(event))
        .thenAnswer(ignored -> {
          assertThat(transactions.boundaries)
              .contains(new TransactionBoundary(intakeTransaction.get(), "commit"));
          return null;
        });
    when(payments.classifySignedEvent(event))
        .thenAnswer(ignored -> {
          assertThat(transactions.currentTransaction)
              .isNotNull()
              .isNotSameAs(intakeTransaction.get());
          assertThat(transactions.boundaries)
              .contains(new TransactionBoundary(intakeTransaction.get(), "commit"));
          return new AccountHostingFirstInvoicePaymentRepository.SignedClassification(null, false);
        });

    assertThat(service.completeSigned("signed", "header"))
        .isEqualTo(new AccountHostingFirstInvoicePaymentService.Completion("IGNORED", null, null));

    var intake = inOrder(inbox, payments);
    intake.verify(inbox).retainOrReplay(event);
    intake.verify(payments).classifySignedEvent(event);
    verifyNoInteractions(provider, lifecycle, actors, reauthentication);
    verify(payments, never()).retainSignedOutcome(any(), any());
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
  void billingReauthenticationUsesTheOwnerDatabaseClockBeforePrimaryAuthentication() {
    var invoice = signedCandidate().invoice();
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(invoice.ownerAccountId());
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          Function<AccountControlUiActorService.AccountAuthenticatedActor, Object> action =
              call.getArgument(1);
          return action.apply(actor);
        });
    long rowVersion = 4;
    when(payments.readReauthenticationOwnerBinding(
            invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.ReauthenticationOwnerBinding(
                invoice, rowVersion, null, 0, null));
    var skewedService = serviceAt(invoice.expiresAt().plusMillis(250));
    UUID requestId = UUID.randomUUID();
    var evidence = mock(AccountRecentReauthenticationEvidence.class);
    UUID evidenceId = UUID.randomUUID();
    when(evidence.evidenceId()).thenReturn(evidenceId);
    when(reauthentication.reauthenticateAndBindBilling(
            any(), eq(actors), eq("bearer"), any(), any()))
        .thenReturn(evidence);

    assertThat(
            skewedService.reauthenticate(
                "bearer",
                invoice.subscriptionId(),
                UUID.randomUUID(),
                requestId,
                requestId,
                rowVersion,
                0,
                invoice.digest(),
                invoice.expiresAt(),
                AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose
                    .INITIAL_CONFIRMATION,
                "person@example.test",
                "test-only-secret"))
        .isEqualTo(evidenceId);
    var order = inOrder(payments, reauthentication);
    order.verify(payments).requireBillingInvoiceUnexpired(invoice);
    order
        .verify(reauthentication)
        .reauthenticateAndBindBilling(any(), eq(actors), eq("bearer"), any(), any());
    verifyNoInteractions(provider);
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
    long rowVersion = 4;
    when(payments.readReauthenticationOwnerBinding(
            invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(
            new AccountHostingFirstInvoicePaymentRepository.ReauthenticationOwnerBinding(
                invoice, rowVersion, null, 0, null));
    var liveService = serviceAt(invoice.expiresAt().minusSeconds(60));
    var narrowPolicy = mock(AccountRecentReauthenticationPolicy.Effective.class);
    when(narrowPolicy.recentAgeSeconds()).thenReturn(5L);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));
    when(reauthentication.reauthenticateAndBindBilling(
            any(), eq(actors), eq("bearer"), any(), any()))
        .thenAnswer(call -> {
          Consumer<AccountRecentReauthenticationPolicy.Effective> validatePolicy =
              call.getArgument(3);
          validatePolicy.accept(narrowPolicy);
          throw new AssertionError("The unusable policy must refuse before billing proof binding");
        });

    UUID originalRequest = UUID.randomUUID();
    assertThatThrownBy(() ->
            liveService.reauthenticate(
                "bearer",
                invoice.subscriptionId(),
                UUID.randomUUID(),
                originalRequest,
                originalRequest,
                rowVersion,
                0,
                invoice.digest(),
                invoice.expiresAt(),
                AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose
                    .INITIAL_CONFIRMATION,
                "person@example.test",
                "test-only-secret"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("billing reauthentication window must exceed");
  }

  @ParameterizedTest
  @ValueSource(strings = {"payable", "settled", "busy", "exact replay", "replay busy", "renewal"})
  void typedBillingReauthenticationChecksCheckoutOnlyForFreshProof(String checkout)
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
    long rowVersion = 2L;
    var ownerBinding =
        new AccountHostingFirstInvoicePaymentRepository.ReauthenticationOwnerBinding(
            invoice,
            rowVersion,
            new net.firedevops.firemud.accountservice.repository.AccountSubscriptionCreateRequest
                .OwnerFence(invoice.ownerAccountId(), 3L, UUID.randomUUID()),
            invoice.instrumentVersion(),
            net.firedevops.firemud.accountservice.repository.AccountPaymentInstrumentRecord.State
                .ATTACHABLE);
    when(payments.readReauthenticationOwnerBinding(
            invoice.subscriptionId(), invoice.ownerAccountId()))
        .thenReturn(ownerBinding);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));
    var effective = mock(AccountRecentReauthenticationPolicy.Effective.class);
    when(effective.recentAgeSeconds()).thenReturn(60L);
    var evidence = mock(AccountRecentReauthenticationEvidence.class);
    var evidenceId = UUID.randomUUID();
    when(evidence.evidenceId()).thenReturn(evidenceId);
    var ownerTransactions = new LocalTransactions();
    var ownerTransaction = new TransactionTemplate(ownerTransactions);
    boolean replayBusy = "replay busy".equals(checkout);
    boolean exactReplay = "exact replay".equals(checkout) || replayBusy;
    when(reauthentication.reauthenticateAndBindBilling(
            any(), eq(actors), eq("bearer"), any(), any()))
        .thenAnswer(call ->
            ownerTransaction.execute(unused -> {
              if (!exactReplay) {
                Consumer<AccountRecentReauthenticationPolicy.Effective> check = call.getArgument(3);
                check.accept(effective);
              }
              Consumer<AccountRecentReauthenticationEvidence> bind = call.getArgument(4);
              bind.accept(evidence);
              return evidence;
            }));
    var refusal = new IllegalStateException("First invoice is no longer payable");
    var busy =
        mock(AccountHostingFirstInvoicePaymentRepository.FreshReauthenticationInvoiceBusy.class);
    if ("settled".equals(checkout) || "busy".equals(checkout)) {
      org.mockito.Mockito.doThrow("busy".equals(checkout) ? busy : refusal)
          .when(payments)
          .requireReauthenticationEligible(
              org.mockito.ArgumentMatchers.same(ownerBinding), eq(invoice.ownerAccountId()));
    }
    UUID evidenceRequestId = UUID.fromString("00000000-0000-0000-0000-000000000001");
    UUID original = UUID.fromString("00000000-0000-0000-0000-000000000002");
    boolean renewal = "renewal".equals(checkout);
    UUID authorization =
        renewal ? UUID.fromString("00000000-0000-0000-0000-000000000003") : original;
    long authorizationVersion = renewal ? 2L : 0L;
    var purpose =
        renewal
            ? AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose.FOLLOWUP_RENEWAL
            : AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose
                .INITIAL_CONFIRMATION;
    var billingContext =
        new AccountRecentReauthenticationEvidence.BillingContext(
            invoice.ownerAccountId(),
            invoice.subscriptionId(),
            original,
            invoice.digest(),
            rowVersion,
            invoice.expiresAt(),
            authorization,
            authorizationVersion,
            purpose);
    if (replayBusy) {
      org.mockito.Mockito.doThrow(busy)
          .when(payments)
          .bindReauthenticationContext(
              invoice.ownerAccountId(), invoice.subscriptionId(), billingContext, evidence);
    }
    java.util.function.Supplier<UUID> request =
        () ->
            liveService.reauthenticate(
                "bearer",
                invoice.subscriptionId(),
                evidenceRequestId,
                authorization,
                original,
                rowVersion,
                authorizationVersion,
                invoice.digest(),
                invoice.expiresAt(),
                purpose,
                "person@example.test",
                "test-only-secret");
    if ("busy".equals(checkout) || replayBusy) {
      assertThatThrownBy(request::get)
          .isExactlyInstanceOf(org.springframework.dao.CannotAcquireLockException.class)
          .hasCause(busy);
      assertThat(ownerTransactions.boundaries)
          .extracting(TransactionBoundary::outcome)
          .containsExactly("begin", "rollback");
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      verify(payments, org.mockito.Mockito.times(replayBusy ? 1 : 0))
          .bindReauthenticationContext(any(), any(), any(), any());
    } else if ("settled".equals(checkout)) {
      assertThatThrownBy(request::get).isSameAs(refusal);
      verify(payments, never()).bindReauthenticationContext(any(), any(), any(), any());
    } else {
      assertThat(request.get()).isEqualTo(evidenceId);
      verify(payments)
          .bindReauthenticationContext(
              invoice.ownerAccountId(), invoice.subscriptionId(), billingContext, evidence);
    }
    var ownerRequest =
        org.mockito.ArgumentCaptor.forClass(AccountRecentReauthenticationService.Request.class);
    verify(reauthentication)
        .reauthenticateAndBindBilling(
            ownerRequest.capture(), eq(actors), eq("bearer"), any(), any());
    assertThat(ownerRequest.getValue())
        .extracting("requestId", "accountId", "purpose", "creationOperationId", "billingContext")
        .containsExactly(
            evidenceRequestId,
            invoice.ownerAccountId(),
            AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
            authorization,
            billingContext);
    verify(payments, org.mockito.Mockito.times(exactReplay ? 0 : 1))
        .requireReauthenticationEligible(
            org.mockito.ArgumentMatchers.same(ownerBinding), eq(invoice.ownerAccountId()));
    verify(provider, never()).confirm(any(), any(), any());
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
    var deadlineRefusal = new IllegalStateException("Original token reached its deadline");
    org.mockito.Mockito.doThrow(deadlineRefusal).when(actors).requireCurrentOriginalToken(actor);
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
        .isSameAs(deadlineRefusal);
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
  @CsvSource({
    "false, false, signed", "false, true, signed", "true, false, signed", "true, true, signed",
    "false, false, proof", "false, true, proof", "true, false, proof", "true, true, proof",
    "false, false, consent", "false, true, consent", "true, false, consent", "true, true, consent"
  })
  void exactCheckoutRefusalKeepsItsCauseUnlessTheBearerExpired(
      boolean renewal, boolean expired, String refusalSite) throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
        authorization = UUID.randomUUID(),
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
    var evidence = mock(AccountRecentReauthenticationEvidence.class);
    if (!"proof".equals(refusalSite)) {
      when(evidence.recentAgeSeconds()).thenReturn(8L);
      when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(2));
    }
    UUID proofOperation = renewal ? authorization : requestId;
    RuntimeException refusal =
        switch (refusalSite) {
          case "signed" ->
              new AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained();
          case "proof" -> mock(AccountRecentReauthenticationService.BillingProofExpired.class);
          case "consent" -> new AccountHostingFirstInvoicePaymentRepository.BillingTimeExpired();
          default -> throw new AssertionError(refusalSite);
        };
    var proofLookup =
        when(
            reauthentication.requireCurrentBillingEvidenceLocked(
                evidenceId, account, proofOperation));
    if ("proof".equals(refusalSite)) {
      proofLookup.thenThrow(refusal);
    } else {
      proofLookup.thenReturn(evidence);
    }
    if (!"proof".equals(refusalSite) && renewal) {
      when(payments.renewAuthorization(
              account, requestId, authorization, subscription, 4, 1, "tuple", evidence))
          .thenThrow(refusal);
    } else if (!"proof".equals(refusalSite)) {
      when(payments.prepareConfirmation(account, requestId, subscription, 4, "tuple", evidence))
          .thenThrow(refusal);
    }
    if (expired) {
      org.mockito.Mockito.doThrow(
              mock(AccountControlUiActorService.OriginalAccountBearerTimeRefused.class))
          .when(actors)
          .requireCurrentOriginalToken(actor);
    }
    var failure =
        assertThatThrownBy(() -> {
          if (renewal) {
            service.renew(
                "bearer", subscription, requestId, authorization, 4, 1, evidenceId, "tuple");
          } else {
            service.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple");
          }
        });
    if (expired) {
      failure.isInstanceOf(VerificationException.class);
    } else {
      failure.isSameAs(refusal);
    }
    verify(actors).requireCurrentOriginalToken(actor);
    verify(payments, never()).readDispatch(any(), any());
    verify(provider, never()).confirm(any(), any(), any());
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "false, true"})
  void renewedProofIsConsumedForItsOwnIdentityAndClaimRechecksCurrentOwnerAfterProviderReads(
      boolean bearerExpiresDuringProviderRead, boolean bearerExpiresBeforeResponse)
      throws Exception {
    UUID account = UUID.randomUUID(),
        original = UUID.randomUUID(),
        authorization = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        evidenceId = UUID.randomUUID();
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
    if (bearerExpiresBeforeResponse) {
      org.mockito.Mockito.doNothing()
          .doThrow(mock(AccountControlUiActorService.OriginalAccountBearerTimeRefused.class))
          .when(actors)
          .requireCurrentOriginalToken(actor);
    }
    var proof = mock(AccountRecentReauthenticationEvidence.class);
    when(proof.billingContext())
        .thenReturn(mock(AccountRecentReauthenticationEvidence.BillingContext.class));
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
              service.renew(
                  "bearer", subscription, original, authorization, 3, 1, evidenceId, "tuple"))
          .isSameAs(bearerRefusal);
      verify(payments, never()).claimCommand(any(), any(), any(), any());
    } else if (bearerExpiresBeforeResponse) {
      assertThatThrownBy(() ->
              service.renew(
                  "bearer", subscription, original, authorization, 3, 1, evidenceId, "tuple"))
          .isInstanceOf(VerificationException.class);
      verify(payments).claimCommand(dispatch, account, transportBudget, bearerExpiry);
    } else {
      var result =
          service.renew("bearer", subscription, original, authorization, 3, 1, evidenceId, "tuple");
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
    verify(payments, never()).authorizeClaimedDispatch(any(), any(), any(), any(), any(), any());
    verify(payments, never()).validateHandoffAuthorization(dispatch, account, proof);
    verifyNoInteractions(inbox, lifecycle, verifier);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "success",
        "bearer expired after retention",
        "bearer expired after retention refusal",
        "delayed success",
        "clock wait exhausted",
        "resampled success",
        "transient",
        "transient budget exhausted",
        "permanent"
      })
  void expiredBeforePostReturnsHeldHandoffOnlyAfterExactRetention(String retentionOutcome)
      throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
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
    boolean bearerExpired = retentionOutcome.startsWith("bearer expired");
    boolean retentionRefused =
        "permanent".equals(retentionOutcome) || retentionOutcome.endsWith("retention refusal");
    var proof = mock(AccountRecentReauthenticationEvidence.class);
    when(proof.billingContext())
        .thenReturn(mock(AccountRecentReauthenticationEvidence.BillingContext.class));
    when(proof.recentAgeSeconds()).thenReturn(8L);
    when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, requestId))
        .thenReturn(proof);
    var dispatch = mock(ConfirmationDispatch.class);
    when(dispatch.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(dispatch.authorizationRequestId()).thenReturn(requestId);
    when(payments.prepareConfirmation(account, requestId, subscription, 4, "tuple", proof))
        .thenReturn(dispatch);
    when(payments.readDispatch(dispatch, account)).thenReturn(dispatch);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));
    var observation = mock(StripeHostingFirstInvoicePaymentClient.ExpiredBeforePost.class);
    when(provider.confirm(eq(dispatch), any(), any())).thenThrow(observation);
    boolean transientFailure = retentionOutcome.startsWith("transient");
    boolean expectRetry = "transient".equals(retentionOutcome);
    boolean clockWaitExhausted = "clock wait exhausted".equals(retentionOutcome);
    var clockReads = new java.util.concurrent.atomic.AtomicInteger();
    var time = new java.util.concurrent.atomic.AtomicLong();
    if ("resampled success".equals(retentionOutcome)) {
      when(payments.noSendObservationClockDelay(observation))
          .thenAnswer(call -> {
            time.set(Duration.ofMillis(600).toNanos());
            return Duration.ofMillis(800);
          })
          .thenReturn(Duration.ofMillis(1));
    } else if ("delayed success".equals(retentionOutcome) || clockWaitExhausted) {
      when(payments.noSendObservationClockDelay(observation))
          .thenAnswer(call -> {
            time.set(Duration.ofMillis(998).toNanos());
            return Duration.ofMillis(1);
          });
    } else {
      when(payments.noSendObservationClockDelay(observation)).thenReturn(Duration.ZERO);
    }
    var service =
        new AccountHostingFirstInvoicePaymentService(
            actors,
            reauthentication,
            payments,
            inbox,
            provider,
            verifier,
            lifecycle,
            transactions,
            Clock.systemUTC(),
            () -> {
              if (clockWaitExhausted && clockReads.incrementAndGet() >= 3) {
                return Duration.ofSeconds(1).toNanos();
              }
              return time.get();
            });
    int boundaryStart = transactions.boundaries.size();
    var firstRetentionTransaction = new AtomicReference<Object>();
    var retryRetentionTransaction = new AtomicReference<Object>();
    if (transientFailure) {
      org.mockito.Mockito.doAnswer(
              call -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                firstRetentionTransaction.set(transactions.currentTransaction);
                if (!expectRetry) time.addAndGet(Duration.ofSeconds(2).toNanos());
                throw new TransientDataAccessResourceException("observation store busy");
              })
          .doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            retryRetentionTransaction.set(transactions.currentTransaction);
            return null;
          })
          .when(payments)
          .retainNoSendBeforePost(observation);
    }
    if (bearerExpired || retentionRefused) {
      var retentionTransaction = new AtomicReference<Object>();
      doAnswer(
              call -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                retentionTransaction.set(transactions.currentTransaction);
                if (retentionRefused) throw new IllegalStateException("exact observation refused");
                return null;
              })
          .when(payments)
          .retainNoSendBeforePost(observation);
      if (bearerExpired) {
        doAnswer(call -> null)
            .doAnswer(call -> {
              assertThat(retentionTransaction.get()).isNotNull();
              assertThat(transactions.boundaries)
                  .containsSubsequence(
                      new TransactionBoundary(retentionTransaction.get(), "begin"),
                      new TransactionBoundary(
                          retentionTransaction.get(), retentionRefused ? "rollback" : "commit"));
              throw mock(AccountControlUiActorService.OriginalAccountBearerTimeRefused.class);
            })
            .when(actors)
            .requireCurrentOriginalToken(actor);
      }
    }
    if (bearerExpired) {
      assertThatThrownBy(
              () -> service.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple"))
          .isInstanceOf(VerificationException.class);
      var response = inOrder(payments, actors);
      response.verify(payments).retainNoSendBeforePost(observation);
      response.verify(actors).requireCurrentOriginalToken(actor);
    } else if (clockWaitExhausted || retentionRefused || (transientFailure && !expectRetry)) {
      assertThatThrownBy(
              () -> service.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple"))
          .isSameAs(observation);
    } else {
      var handoff = service.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple");
      assertThat(handoff.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
      assertThat(handoff.clientSecret()).isNull();
    }
    var retention = inOrder(provider, payments);
    retention.verify(provider).confirm(eq(dispatch), any(), any());
    if (clockWaitExhausted) {
      verify(payments, never()).retainNoSendBeforePost(observation);
    } else {
      retention.verify(payments, times(expectRetry ? 2 : 1)).retainNoSendBeforePost(observation);
    }
    if ("resampled success".equals(retentionOutcome)
        || "delayed success".equals(retentionOutcome)
        || clockWaitExhausted) {
      verify(payments, times("resampled success".equals(retentionOutcome) ? 2 : 1))
          .noSendObservationClockDelay(observation);
    }
    if (expectRetry) {
      assertThat(retryRetentionTransaction.get())
          .as("retention retry runs in a distinct transaction")
          .isNotSameAs(firstRetentionTransaction.get());
      assertThat(transactions.boundaries.subList(boundaryStart, transactions.boundaries.size()))
          .containsSubsequence(
              new TransactionBoundary(firstRetentionTransaction.get(), "begin"),
              new TransactionBoundary(firstRetentionTransaction.get(), "rollback"),
              new TransactionBoundary(retryRetentionTransaction.get(), "begin"),
              new TransactionBoundary(retryRetentionTransaction.get(), "commit"));
    }
    verify(provider, times(1)).confirm(any(), any(), any());
    verifyNoInteractions(inbox, lifecycle, verifier);
  }

  @ParameterizedTest
  @CsvSource({
    "authorized, false",
    "before_callback, false",
    "before_callback, true",
    "verification_refused, false",
    "verification_refused, true",
    "verification_unavailable, true",
    "registry_unavailable, true",
    "bearer_currentness_refused, true",
    "authority_unavailable, true",
    "source_evidence_unavailable, true",
    "authorization, false",
    "authorization, true",
    "authorization_at_bearer_cutoff, true",
    "final_bearer_check, false",
    "final_bearer_check, true"
  })
  void finalDispatchAuthorizationUsesExactClaimActorEvidenceAndBudgetBeforeHandoff(
      String refusalPoint, boolean provedClaimExpiry) throws Exception {
    boolean authorized = "authorized".equals(refusalPoint);
    boolean atBearerCutoff = "authorization_at_bearer_cutoff".equals(refusalPoint);
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
        evidenceId = UUID.randomUUID();
    long expectedRowVersion = 7;
    String acceptedTupleDigest = "sha256:" + "d".repeat(64);
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(account);
    var bearerExpiry = Instant.parse("2026-11-10T00:00:00Z");
    when(actor.expiresAt()).thenReturn(bearerExpiry);
    boolean verificationUnavailable = "verification_unavailable".equals(refusalPoint);
    boolean registryUnavailable = "registry_unavailable".equals(refusalPoint);
    boolean bearerCurrentnessRefused = "bearer_currentness_refused".equals(refusalPoint);
    boolean preserveAfterNoSend =
        "verification_refused".equals(refusalPoint)
            || verificationUnavailable
            || "authority_unavailable".equals(refusalPoint)
            || "source_evidence_unavailable".equals(refusalPoint)
            || registryUnavailable
            || bearerCurrentnessRefused;
    boolean beforeCallback = "before_callback".equals(refusalPoint) || preserveAfterNoSend;
    RuntimeException originalRefusal =
        switch (refusalPoint) {
          case "verification_refused" -> new VerificationException();
          case "verification_unavailable" -> new VerificationUnavailableException();
          case "authority_unavailable" -> mock(AccountAuthorityUnavailable.class);
          case "source_evidence_unavailable" ->
              new net.firedevops.firemud.accountservice.repository
                  .AccountAuthoritySourceEvidenceRepository.SourceEvidenceUnavailableException();
          case "registry_unavailable" ->
              mock(AccountControlUiRegistryReader.RegistryUnavailableException.class);
          case "bearer_currentness_refused" ->
              new AccountControlUiActorService.AccountBearerCurrentnessRefused();
          default -> new IllegalStateException("final dispatch authorization refused");
        };
    var actorReads = new java.util.concurrent.atomic.AtomicInteger();
    when(actors.withCurrentAccount(eq("bearer"), any()))
        .thenAnswer(call -> {
          if (actorReads.incrementAndGet() == 4 && beforeCallback) {
            throw originalRefusal;
          }
          java.util.function.Function<
                  AccountControlUiActorService.AccountAuthenticatedActor, Object>
              action = call.getArgument(1);
          return action.apply(actor);
        });
    var proof = mock(AccountRecentReauthenticationEvidence.class);
    when(proof.billingContext())
        .thenReturn(mock(AccountRecentReauthenticationEvidence.BillingContext.class));
    when(proof.recentAgeSeconds()).thenReturn(8L);
    var finalProof = mock(AccountRecentReauthenticationEvidence.class);
    when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, requestId))
        .thenReturn(proof, proof, proof, finalProof);
    var prepared = mock(ConfirmationDispatch.class);
    when(prepared.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(prepared.authorizationRequestId()).thenReturn(requestId);
    var dispatch = mock(ConfirmationDispatch.class);
    var invoice = mock(AccountHostingFirstInvoicePayment.class);
    when(invoice.ownerAccountId()).thenReturn(account);
    when(dispatch.invoice()).thenReturn(invoice);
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
    var exactRefusal = mock(ClaimTransportBudgetRefused.class);
    var billingRefusalSample = atBearerCutoff ? bearerExpiry : bearerExpiry.minusMillis(1);
    when(exactRefusal.observedAtFor(claim)).thenReturn(billingRefusalSample);
    when(payments.requireClaimTransportAvailable(dispatch, claim, account, transportBudget))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
          if (provedClaimExpiry) throw exactRefusal;
          return billingRefusalSample;
        });
    switch (refusalPoint) {
      case "authorized",
          "before_callback",
          "verification_refused",
          "verification_unavailable",
          "registry_unavailable",
          "authority_unavailable",
          "source_evidence_unavailable",
          "bearer_currentness_refused" -> {}
      case "final_bearer_check" ->
          org.mockito.Mockito.doNothing()
              .doThrow(originalRefusal)
              .doNothing()
              .when(actors)
              .requireCurrentOriginalToken(actor);
      case "authorization", "authorization_at_bearer_cutoff" ->
          org.mockito.Mockito.doThrow(originalRefusal)
              .when(payments)
              .authorizeClaimedDispatch(
                  dispatch, claim, account, finalProof, transportBudget, bearerExpiry);
      default -> throw new AssertionError(refusalPoint);
    }
    var handoff = mock(StripeHostingFirstInvoicePaymentClient.Handoff.class);
    var expiredBeforePost = mock(StripeHostingFirstInvoicePaymentClient.ExpiredBeforePost.class);
    var transportBudgetBeforePost =
        mock(StripeHostingFirstInvoicePaymentClient.TransportBudgetBeforePost.class);
    // The pre-authorization case hits the absolute deadline; the in-transaction refusals
    // exercise the insufficient-budget case while the billing window is still open.
    var validUntil = beforeCallback ? billingRefusalSample : billingRefusalSample.plusMillis(1);
    var retainedNoSend = beforeCallback ? expiredBeforePost : transportBudgetBeforePost;
    if (provedClaimExpiry) {
      when(dispatch.validUntil()).thenReturn(validUntil);
      when(dispatch.requestId()).thenReturn(requestId);
      when(retainedNoSend.requestId()).thenReturn(requestId);
      when(retainedNoSend.observedAt()).thenReturn(billingRefusalSample);
      when(payments.noSendObservationClockDelay(retainedNoSend)).thenReturn(Duration.ZERO);
    }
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
          try {
            assertThat(authorizeDispatch.apply(exactClaim)).isEqualTo(bearerExpiry);
          } catch (ClaimTransportBudgetRefused refusal) {
            assertThat(refusal).isSameAs(exactRefusal);
            Instant sample = refusal.observedAtFor(exactClaim);
            var observation =
                sample.isBefore(dispatch.validUntil())
                    ? transportBudgetBeforePost
                    : expiredBeforePost;
            assertThat(observation.requestId()).isEqualTo(dispatch.requestId());
            assertThat(observation.observedAt()).isEqualTo(sample);
            throw observation;
          }
          return handoff;
        });

    if (authorized || (provedClaimExpiry && !preserveAfterNoSend && !atBearerCutoff)) {
      var result =
          service.confirm(
              "bearer",
              subscription,
              requestId,
              expectedRowVersion,
              evidenceId,
              acceptedTupleDigest);
      if (authorized) {
        assertThat(result).isSameAs(handoff);
      } else {
        assertThat(result.status()).isEqualTo("AUTHORIZED_NOT_CONFIRMED");
        assertThat(result.clientSecret()).isNull();
      }
    } else {
      var refusal =
          assertThatThrownBy(() ->
              service.confirm(
                  "bearer",
                  subscription,
                  requestId,
                  expectedRowVersion,
                  evidenceId,
                  acceptedTupleDigest));
      if (atBearerCutoff) {
        refusal.isExactlyInstanceOf(VerificationException.class);
      } else {
        refusal.isSameAs(originalRefusal);
      }
    }

    verify(payments)
        .prepareConfirmation(
            account, requestId, subscription, expectedRowVersion, acceptedTupleDigest, proof);
    verify(payments).claimCommand(dispatch, account, transportBudget, bearerExpiry);
    var finalAuthorization = inOrder(payments, actors, reauthentication);
    finalAuthorization
        .verify(payments)
        .prepareConfirmation(
            account, requestId, subscription, expectedRowVersion, acceptedTupleDigest, proof);
    finalAuthorization.verify(actors).requireCurrentOriginalToken(actor);
    if (beforeCallback) {
      verify(payments, never()).authorizeClaimedDispatch(any(), any(), any(), any(), any(), any());
    } else {
      finalAuthorization
          .verify(payments)
          .claimCommand(dispatch, account, transportBudget, bearerExpiry);
      finalAuthorization
          .verify(reauthentication)
          .requireCurrentBillingEvidenceLocked(evidenceId, account, requestId);
      finalAuthorization
          .verify(payments)
          .authorizeClaimedDispatch(
              dispatch, claim, account, finalProof, transportBudget, bearerExpiry);
    }
    if (authorized || "final_bearer_check".equals(refusalPoint)) {
      finalAuthorization.verify(actors).requireCurrentOriginalToken(actor);
    } else {
      verify(actors, times(provedClaimExpiry && !preserveAfterNoSend && !atBearerCutoff ? 2 : 1))
          .requireCurrentOriginalToken(actor);
    }
    if (authorized) {
      verify(payments, never())
          .requireClaimTransportAvailable(dispatch, claim, account, transportBudget);
    } else {
      finalAuthorization
          .verify(payments)
          .requireClaimTransportAvailable(dispatch, claim, account, transportBudget);
    }
    if (provedClaimExpiry) {
      finalAuthorization.verify(payments).retainNoSendBeforePost(retainedNoSend);
    } else {
      verify(payments, never()).retainNoSendBeforePost(any());
    }
    verify(payments, never()).validateHandoffAuthorization(dispatch, account, proof);
    verifyNoInteractions(inbox, lifecycle, verifier);
  }

  @Test
  void secretHandoffIsWithheldWhenAuthorizationChangesDuringProviderRead() throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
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
    when(proof.evidenceId()).thenReturn(evidenceId);
    when(proof.billingContext())
        .thenReturn(mock(AccountRecentReauthenticationEvidence.BillingContext.class));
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
            () -> service.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("authorization superseded");

    var handoff = inOrder(payments, provider);
    handoff.verify(payments).readDispatch(dispatch, account);
    handoff.verify(provider).confirm(eq(dispatch), any(), any());
    handoff.verify(payments).validateHandoffAuthorization(dispatch, account, proof);
    verify(providerHandoff).clientSecret();
    verify(payments, never()).claimCommand(any(), any(), any(), any());
  }

  @ParameterizedTest
  @CsvSource({
    "0, 1, true, false, false",
    "1, 0, true, false, false",
    "1, 1, false, false, false",
    "0, 1, true, true, false",
    "0, 0, true, true, false",
    "0, 1, true, true, true",
    "0, 0, true, true, true"
  })
  void secretHandoffRequiresCurrentBearerAndInvoiceAfterDisclosureTransaction(
      long invoiceExpiryOffset,
      long bearerExpiryOffset,
      boolean expired,
      boolean databaseRefuses,
      boolean validationRefuses)
      throws Exception {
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
    var billingExpired = mock(AccountHostingFirstInvoicePaymentRepository.HandoffExpired.class);
    doAnswer(
            call -> {
              assertThat(now.get()).isBefore(validUntil).isBefore(bearerExpiry);
              if (validationRefuses) {
                now.set(transactionReturnedAt);
                throw billingExpired;
              }
              return null;
            })
        .when(payments)
        .validateHandoffAuthorization(dispatch, account, proof);
    var originalBearerExpired =
        mock(AccountControlUiActorService.OriginalAccountBearerTimeRefused.class);
    if (databaseRefuses && !validationRefuses) {
      doAnswer(
              call -> {
                now.set(transactionReturnedAt);
                throw billingExpired;
              })
          .when(payments)
          .requireUnexpiredHandoff(dispatch);
    }
    if (databaseRefuses) {
      doAnswer(
              call -> {
                if (!now.get().isBefore(bearerExpiry)) throw originalBearerExpired;
                return null;
              })
          .when(actors)
          .requireCurrentOriginalToken(actor);
    }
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
      var refusal =
          assertThatThrownBy(
              () -> checkout.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple"));
      if (databaseRefuses) {
        refusal.isSameAs(bearerExpiryOffset == 0 ? originalBearerExpired : billingExpired);
      } else if (bearerExpiryOffset == 0) {
        refusal.isInstanceOf(VerificationException.class);
      } else {
        refusal
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Exact current first-invoice owner/payment evidence refused");
      }
    } else {
      assertThat(
              checkout
                  .confirm("bearer", subscription, requestId, 4, evidenceId, "tuple")
                  .clientSecret())
          .isEqualTo("pi_exact_secret_controlled");
    }

    var disclosure = inOrder(payments, actors);
    disclosure
        .verify(payments)
        .prepareConfirmation(account, requestId, subscription, 4, "tuple", proof);
    disclosure.verify(actors).requireCurrentOriginalToken(actor);
    disclosure.verify(payments).validateHandoffAuthorization(dispatch, account, proof);
    disclosure
        .verify(actors, times(databaseRefuses && !validationRefuses ? 2 : 1))
        .requireCurrentOriginalToken(actor);
    assertThat(now.get()).isEqualTo(transactionReturnedAt);
  }

  @ParameterizedTest
  @CsvSource({
    "proof, false",
    "proof, true",
    "result, false",
    "result, true",
    "evidence, false",
    "evidence, true",
    "transport, false",
    "transport, true"
  })
  void finalProofAndProviderHandoffExpiryPreserveOriginalBearerRefusal(
      String refusalSite, boolean bearerElapsed) throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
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
    when(proof.recentAgeSeconds()).thenReturn(8L);
    var dispatch = mock(ConfirmationDispatch.class);
    when(dispatch.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(dispatch.authorizationRequestId()).thenReturn(requestId);
    when(payments.prepareConfirmation(account, requestId, subscription, 4, "tuple", proof))
        .thenReturn(dispatch);
    when(payments.readDispatch(dispatch, account)).thenReturn(dispatch);
    when(provider.confirmationTransportBudget()).thenReturn(Duration.ofSeconds(7));
    var bearerRefusal = mock(AccountControlUiActorService.OriginalAccountBearerTimeRefused.class);
    if (bearerElapsed) {
      org.mockito.Mockito.doNothing()
          .doThrow(bearerRefusal)
          .when(actors)
          .requireCurrentOriginalToken(actor);
    }
    Exception refusal;
    var evidenceRefused = "evidence".equals(refusalSite);
    var transportRefused = "transport".equals(refusalSite);
    if (!"proof".equals(refusalSite)) {
      refusal =
          evidenceRefused
              ? new StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused()
              : transportRefused
                  ? mock(com.stripe.exception.StripeException.class)
                  : mock(StripeHostingFirstInvoicePaymentClient.ProviderResultExpired.class);
      when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, requestId))
          .thenReturn(proof);
      when(provider.confirm(eq(dispatch), any(), any())).thenThrow(refusal);
    } else {
      refusal = mock(AccountRecentReauthenticationService.BillingProofExpired.class);
      when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, requestId))
          .thenReturn(proof, proof)
          .thenThrow(refusal);
      var handoff = mock(StripeHostingFirstInvoicePaymentClient.Handoff.class);
      when(handoff.clientSecret()).thenReturn("pi_exact_secret_controlled");
      when(provider.confirm(eq(dispatch), any(), any())).thenReturn(handoff);
    }
    var result =
        assertThatThrownBy(
            () -> service.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple"));
    if ((evidenceRefused || transportRefused) && bearerElapsed) {
      result.isExactlyInstanceOf(VerificationException.class);
    } else {
      result.isSameAs(bearerElapsed ? bearerRefusal : refusal);
    }
    verify(provider).confirm(eq(dispatch), any(), any());
    verify(payments, never()).retainNoSendBeforePost(any());
    verify(payments, never()).validateHandoffAuthorization(dispatch, account, proof);
  }

  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void preclaimBillingExpiryPrefersExpiredBearerWithoutAuthorizingDispatch(
      boolean invoiceExpired, boolean bearerElapsed) throws Exception {
    UUID account = UUID.randomUUID(),
        subscription = UUID.randomUUID(),
        requestId = UUID.randomUUID(),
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
    when(proof.recentAgeSeconds()).thenReturn(8L);
    var dispatch = mock(ConfirmationDispatch.class);
    when(dispatch.reauthenticationEvidenceId()).thenReturn(evidenceId);
    when(dispatch.authorizationRequestId()).thenReturn(requestId);
    when(payments.prepareConfirmation(account, requestId, subscription, 4, "tuple", proof))
        .thenReturn(dispatch);
    when(payments.readDispatch(dispatch, account)).thenReturn(dispatch);
    var transportBudget = Duration.ofSeconds(2);
    when(provider.confirmationTransportBudget()).thenReturn(transportBudget);

    RuntimeException refusal;
    var lockedProof =
        when(reauthentication.requireCurrentBillingEvidenceLocked(evidenceId, account, requestId));
    if (invoiceExpired) {
      refusal = mock(AccountHostingFirstInvoicePaymentRepository.HandoffExpired.class);
      lockedProof.thenReturn(proof);
      when(proof.billingContext())
          .thenReturn(mock(AccountRecentReauthenticationEvidence.BillingContext.class));
      Instant bearerExpiry = Instant.parse("2026-01-01T00:00:00Z");
      when(actor.expiresAt()).thenReturn(bearerExpiry);
      when(payments.claimCommand(dispatch, account, transportBudget, bearerExpiry))
          .thenThrow(refusal);
    } else {
      refusal = mock(AccountRecentReauthenticationService.BillingProofExpired.class);
      lockedProof.thenReturn(proof, proof).thenThrow(refusal);
    }
    if (bearerElapsed) {
      org.mockito.Mockito.doNothing()
          .doThrow(mock(AccountControlUiActorService.OriginalAccountBearerTimeRefused.class))
          .when(actors)
          .requireCurrentOriginalToken(actor);
    }
    when(provider.confirm(eq(dispatch), any(), any()))
        .thenAnswer(call -> {
          java.util.function.Supplier<AccountHostingFirstInvoicePaymentRepository.CommandClaim>
              claim = call.getArgument(1);
          claim.get();
          throw new AssertionError("expired billing evidence must not permit dispatch");
        });

    var failure =
        assertThatThrownBy(
            () -> service.confirm("bearer", subscription, requestId, 4, evidenceId, "tuple"));
    if (bearerElapsed) {
      failure.isExactlyInstanceOf(VerificationException.class);
    } else {
      failure.isSameAs(refusal);
    }
    verify(actors, times(2)).requireCurrentOriginalToken(actor);
    verify(payments, times(invoiceExpired ? 1 : 0)).claimCommand(any(), any(), any(), any());
    verify(payments, never()).authorizeClaimedDispatch(any(), any(), any(), any(), any(), any());
    verify(payments, never()).retainNoSendBeforePost(any());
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
    private final transient List<TransactionBoundary> boundaries = new ArrayList<>();
    private boolean signedSuccessPending;
    private boolean signedSuccessCommitted;

    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
      currentTransaction = transaction;
      boundaries.add(new TransactionBoundary(transaction, "begin"));
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
      currentTransaction = null;
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
      boundaries.add(new TransactionBoundary(currentTransaction, "commit"));
      if (signedSuccessPending) {
        signedSuccessCommitted = true;
        signedSuccessPending = false;
      }
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
      boundaries.add(new TransactionBoundary(currentTransaction, "rollback"));
      signedSuccessPending = false;
    }
  }

  private record TransactionBoundary(Object transaction, String outcome) {}
}
