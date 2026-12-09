package net.firedevops.firemud.accountservice.service.session;

import static net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.PAID_FIRST_INVOICE_PROVIDER_CANCELED;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.Handoff;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.InsufficientDispatchBudgetException;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Outcome;
import net.firedevops.firemud.accountservice.repository.StripeEventInboxRepository;
import net.firedevops.firemud.accountservice.service.AccountHostingSubscriptionLifecycleService;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Held owner composition. Provider IO follows durable consent and independent current readback. */
public final class AccountHostingFirstInvoicePaymentService {
  private final AccountControlUiActorService actors;
  private final AccountRecentReauthenticationService reauthentication;
  private final AccountHostingFirstInvoicePaymentRepository payments;
  private final StripeEventInboxRepository inbox;
  private final StripeHostingFirstInvoicePaymentClient provider;
  private final StripeHostingWebhookVerifier verifier;
  private final AccountHostingSubscriptionLifecycleService lifecycle;
  private final TransactionTemplate transaction;
  private final Clock clock;

  public AccountHostingFirstInvoicePaymentService(
      AccountControlUiActorService actors,
      AccountRecentReauthenticationService reauthentication,
      AccountHostingFirstInvoicePaymentRepository payments,
      StripeEventInboxRepository inbox,
      StripeHostingFirstInvoicePaymentClient provider,
      StripeHostingWebhookVerifier verifier,
      AccountHostingSubscriptionLifecycleService lifecycle,
      PlatformTransactionManager transactions) {
    this(
        actors,
        reauthentication,
        payments,
        inbox,
        provider,
        verifier,
        lifecycle,
        transactions,
        Clock.systemUTC());
  }

  AccountHostingFirstInvoicePaymentService(
      AccountControlUiActorService actors,
      AccountRecentReauthenticationService reauthentication,
      AccountHostingFirstInvoicePaymentRepository payments,
      StripeEventInboxRepository inbox,
      StripeHostingFirstInvoicePaymentClient provider,
      StripeHostingWebhookVerifier verifier,
      AccountHostingSubscriptionLifecycleService lifecycle,
      PlatformTransactionManager transactions,
      Clock clock) {
    this.actors = Objects.requireNonNull(actors);
    this.reauthentication = Objects.requireNonNull(reauthentication);
    this.payments = Objects.requireNonNull(payments);
    this.inbox = Objects.requireNonNull(inbox);
    this.provider = Objects.requireNonNull(provider);
    this.verifier = Objects.requireNonNull(verifier);
    this.lifecycle = Objects.requireNonNull(lifecycle);
    this.clock = Objects.requireNonNull(clock);
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** The authenticated subject, not a body account field, selects billing ownership. */
  public AccountHostingFirstInvoicePayment readOwner(String bearer, UUID subscriptionId) {
    outsideSql();
    return actors.withCurrentAccount(
        bearer, actor -> payments.requireOwner(subscriptionId, actor.accountId()));
  }

  public OwnerView describeOwner(String bearer, UUID subscriptionId) {
    outsideSql();
    return actors.withCurrentAccount(
        bearer,
        actor -> {
          var invoice = payments.requireOwner(subscriptionId, actor.accountId());
          return new OwnerView(
              invoice.subscriptionId(),
              invoice.invoiceId(),
              invoice.paymentIntentId(),
              invoice.paymentInstrumentId(),
              Long.toString(invoice.amount()),
              invoice.currency(),
              invoice.digest(),
              payments.ownerRowVersion(subscriptionId, actor.accountId()),
              ownerState(invoice),
              invoice.expiresAt(),
              payments.confirmationRequestId(subscriptionId),
              payments.authorizationVersion(subscriptionId));
        });
  }

  private String ownerState(AccountHostingFirstInvoicePayment invoice) {
    UUID subscriptionId = invoice.subscriptionId();
    if (payments.hasCompleted(subscriptionId)) return "COMMITTED";
    return payments
        .retainedSuccess(subscriptionId)
        .map(success -> {
          if (!success.terminalFailure()) return "RECONCILING";
          if (payments.hasCommittedCancellationForPaidFailure(
              invoice, success.lifecycleRequestId())) {
            return "CANCELED";
          }
          return terminalState(success.failureReason());
        })
        .orElse("AWAITING_PAYMENT");
  }

  public UUID reauthenticate(
      String bearer,
      UUID subscriptionId,
      UUID reauthenticationRequestId,
      UUID confirmationRequestId,
      String email,
      String secret) {
    outsideSql();
    var invoice = readOwner(bearer, subscriptionId);
    var evidence =
        reauthentication.reauthenticate(
            new AccountRecentReauthenticationService.Request(
                reauthenticationRequestId,
                invoice.ownerAccountId(),
                AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
                confirmationRequestId,
                email,
                secret),
            policy -> {
              // The owner invokes this callback only for a new proof; exact request replay
              // returns its retained evidence before the fresh-state check. The eligibility check
              // fences signed-success retention through the fresh proof transaction.
              requireCompatibleBillingWindow(
                  policy.recentAgeSeconds(), policy.maxClockSkewSeconds());
              payments.requireReauthenticationEligible(invoice, invoice.ownerAccountId());
            },
            issuedAt -> requireReauthenticationBefore(invoice, issuedAt));
    return evidence.evidenceId();
  }

  private static void requireReauthenticationBefore(
      AccountHostingFirstInvoicePayment invoice, Instant time) {
    if (!time.isBefore(invoice.expiresAt())) {
      throw new IllegalStateException("First invoice expired before billing reauthentication");
    }
  }

  /**
   * Explicit consent names the immutable tuple shown to the owner; browser success grants nothing.
   */
  public Handoff confirm(
      String bearer,
      UUID subscriptionId,
      UUID requestId,
      long expectedRowVersion,
      UUID reauthenticationEvidenceId,
      String acceptedTupleDigest)
      throws StripeException {
    outsideSql();
    var prepared =
        actors.withCurrentAccount(
            bearer,
            actor -> {
              var evidence =
                  reauthentication.requireCurrentBillingEvidenceLocked(
                      reauthenticationEvidenceId, actor.accountId(), requestId);
              requireCompatibleBillingWindow(evidence);
              reauthentication.validateAndConsumeLocked(
                  evidence,
                  actor.accountId(),
                  AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
                  requestId);
              var consent =
                  payments.prepareConfirmation(
                      actor.accountId(),
                      requestId,
                      subscriptionId,
                      expectedRowVersion,
                      acceptedTupleDigest,
                      evidence);
              requireUnexpiredConsentBearer(actor.expiresAt());
              return consent;
            });
    return dispatch(bearer, prepared);
  }

  /** Explicit new primary proof and consent, fenced against any concurrent authorization. */
  public Handoff renew(
      String bearer,
      UUID subscriptionId,
      UUID requestId,
      UUID authorizationRequestId,
      long expectedRowVersion,
      long expectedAuthorizationVersion,
      UUID reauthenticationEvidenceId,
      String acceptedTupleDigest)
      throws StripeException {
    outsideSql();
    var prepared =
        actors.withCurrentAccount(
            bearer,
            actor -> {
              var evidence =
                  reauthentication.requireCurrentBillingEvidenceLocked(
                      reauthenticationEvidenceId, actor.accountId(), authorizationRequestId);
              requireCompatibleBillingWindow(evidence);
              reauthentication.validateAndConsumeLocked(
                  evidence,
                  actor.accountId(),
                  AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
                  authorizationRequestId);
              var consent =
                  payments.renewAuthorization(
                      actor.accountId(),
                      requestId,
                      authorizationRequestId,
                      subscriptionId,
                      expectedRowVersion,
                      expectedAuthorizationVersion,
                      acceptedTupleDigest,
                      evidence);
              requireUnexpiredConsentBearer(actor.expiresAt());
              return consent;
            });
    return dispatch(bearer, prepared);
  }

  private void requireUnexpiredConsentBearer(Instant expiresAt) {
    // Account still owns the writable transaction. An elapsed bearer must roll back consent
    // and proof consumption together, including when an owner lock delayed this action.
    if (expiresAt == null || !clock.instant().isBefore(expiresAt)) {
      throw new IllegalStateException("Original bearer expired during first-invoice consent");
    }
  }

  private void requireCompatibleBillingWindow(AccountRecentReauthenticationEvidence evidence) {
    // The evidence values have already been checked against the locked effective billing policy.
    requireCompatibleBillingWindow(evidence.recentAgeSeconds(), evidence.maxClockSkewSeconds());
  }

  private void requireCompatibleBillingWindow(long recentAgeSeconds, long maxClockSkewSeconds) {
    Duration billingWindow = Duration.ofSeconds(recentAgeSeconds - maxClockSkewSeconds);
    if (billingWindow.compareTo(provider.confirmationTransportBudget()) <= 0) {
      throw new IllegalStateException(
          "Effective billing reauthentication window must exceed the confirmation transport budget");
    }
  }

  private Handoff dispatch(
      String bearer, AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch prepared)
      throws StripeException {
    var dispatch =
        actors.withCurrentAccount(
            bearer,
            actor -> {
              reauthentication.requireCurrentBillingEvidenceLocked(
                  prepared.reauthenticationEvidenceId(),
                  actor.accountId(),
                  prepared.authorizationRequestId());
              return payments.readDispatch(prepared, actor.accountId());
            });
    outsideSql();
    Handoff handoff;
    try {
      handoff =
          provider.confirm(
              dispatch,
              () ->
                  actors.withCurrentAccount(
                      bearer,
                      actor -> {
                        reauthentication.requireCurrentBillingEvidenceLocked(
                            dispatch.reauthenticationEvidenceId(),
                            actor.accountId(),
                            dispatch.authorizationRequestId());
                        return payments.claimCommand(
                            dispatch,
                            actor.accountId(),
                            provider.confirmationTransportBudget(),
                            actor.expiresAt());
                      }),
              claim ->
                  actors.withCurrentAccount(
                      bearer,
                      actor -> {
                        var evidence =
                            reauthentication.requireCurrentBillingEvidenceLocked(
                                dispatch.reauthenticationEvidenceId(),
                                actor.accountId(),
                                dispatch.authorizationRequestId());
                        payments.authorizeClaimedDispatch(
                            dispatch,
                            claim,
                            actor.accountId(),
                            evidence,
                            provider.confirmationTransportBudget(),
                            actor.expiresAt());
                        return actor.expiresAt();
                      }));
    } catch (InsufficientDispatchBudgetException noSend) {
      return Handoff.authorizedNotConfirmed();
    }
    if (handoff.clientSecret() != null) {
      Instant bearerExpiry =
          actors.withCurrentAccount(
              bearer,
              actor -> {
                var evidence =
                    reauthentication.requireCurrentBillingEvidenceLocked(
                        dispatch.reauthenticationEvidenceId(),
                        actor.accountId(),
                        dispatch.authorizationRequestId());
                payments.validateHandoffAuthorization(dispatch, actor.accountId(), evidence);
                return actor.expiresAt();
              });
      Instant now = clock.instant();
      if (!now.isBefore(dispatch.validUntil()) || !now.isBefore(bearerExpiry)) {
        throw new IllegalStateException(
            "Exact current first-invoice owner/payment evidence refused");
      }
    }
    return handoff;
  }

  /**
   * Immutable intake commits separately. A receiver must retain retry responsibility for
   * RECONCILING and resume this exact completion after lifecycle backoff.
   */
  public Completion completeSigned(String payload, String signature)
      throws SignatureVerificationException, StripeException {
    outsideSql();
    var event = verifier.verify(payload, signature);
    transaction.executeWithoutResult(status -> inbox.retainOrReplay(event));
    var matching =
        Objects.requireNonNull(
            transaction.execute(status -> payments.candidateForSignedEvent(event)));
    if (matching.isEmpty()) return new Completion("IGNORED", null, null);
    var candidate = matching.orElseThrow();
    UUID subscriptionId = candidate.invoice().subscriptionId();
    UUID lifecycleRequestId = candidate.lifecycleRequestId();
    boolean alreadyCompleted =
        Boolean.TRUE.equals(
            transaction.execute(status -> payments.completed(subscriptionId, lifecycleRequestId)));
    if (!alreadyCompleted) {
      boolean retained =
          Boolean.TRUE.equals(
              transaction.execute(status ->
                  payments
                      .retainedSuccess(subscriptionId)
                      .filter(success -> success.requestId().equals(candidate.requestId()))
                      .filter(success -> success.lifecycleRequestId().equals(lifecycleRequestId))
                      .isPresent()));
      if (!retained) {
        var observed = provider.observe(candidate.invoice());
        transaction.executeWithoutResult(status -> payments.retainSignedSuccess(event, observed));
      }
      var transition =
          lifecycle.reconcile(
              lifecycleRequestId,
              candidate.invoice().creationRequestId(),
              candidate.expectedRowVersion(),
              candidate.invoice().providerSubscriptionId(),
              null);
      if (transition.outcome() == Outcome.TERMINAL_FAILURE) {
        String state = terminalState(transition.reason());
        if (Boolean.TRUE.equals(
            transaction.execute(status ->
                payments.hasRetainedCancellationForPaidFailure(
                    candidate.invoice(), lifecycleRequestId)))) {
          state = "CANCELED";
        }
        return new Completion(state, candidate.requestId(), transition.reason());
      }
      if (transition.outcome() != Outcome.COMMITTED) {
        return new Completion("RECONCILING", candidate.requestId(), transition.reason());
      }
    }
    // Read the exact immutable receipt and completion even if current authority has advanced.
    if (!Boolean.TRUE.equals(
        transaction.execute(status -> payments.completed(subscriptionId, lifecycleRequestId)))) {
      throw new IllegalStateException("Independent first-invoice fulfillment readback refused");
    }
    return new Completion("COMMITTED", candidate.requestId(), null);
  }

  private static String terminalState(String reason) {
    return PAID_FIRST_INVOICE_PROVIDER_CANCELED.equals(reason)
        ? "OPERATOR_RECONCILIATION_REQUIRED"
        : "TERMINAL_FAILURE";
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("First-invoice checkout refuses ambient SQL");
    }
  }

  public record OwnerView(
      UUID subscriptionId,
      String invoiceId,
      String paymentIntentId,
      UUID paymentInstrumentId,
      String amount,
      String currency,
      String tupleDigest,
      long expectedRowVersion,
      String state,
      java.time.Instant expiresAt,
      UUID confirmationRequestId,
      long authorizationVersion) {}

  public record Completion(String state, UUID requestId, String reason) {}
}
