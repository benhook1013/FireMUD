package net.firedevops.firemud.accountservice.service.session;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountAuthorityUnavailable;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountRestrictionRefused;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.BearerExpiredBeforePost;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.Handoff;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.NoSendBeforePost;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.SignedPaymentRead;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository.SourceEvidenceUnavailableException;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.BillingTimeExpired;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ClaimBearerBudgetRefused;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ClaimTransportBudgetRefused;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.FreshReauthenticationInvoiceBusy;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.LatePaidReplayObservationUnavailable;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.UnconsentedObservationExpired;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Outcome;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository.RestrictionProjectionUnavailableException;
import net.firedevops.firemud.accountservice.repository.StripeEventInboxRepository;
import net.firedevops.firemud.accountservice.service.AccountHostingSubscriptionLifecycleService;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService.AccountBearerCurrentnessRefused;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiRegistryReader.RegistryRefusedException;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiRegistryReader.RegistryUnavailableException;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiSignerOwner.SignerReceiptRefusedException;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiSignerOwner.SignerSourceUnavailableException;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationException;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationUnavailableException;
import net.firedevops.firemud.common.security.AccountPublicJwksCache.SourceUnavailableException;
import org.postgresql.util.PSQLException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Held owner composition. Provider IO follows durable consent and independent current readback. */
public final class AccountHostingFirstInvoicePaymentService {
  private static final Duration MAX_OBSERVATION_CLOCK_WAIT = Duration.ofSeconds(1);
  private final AccountControlUiActorService actors;
  private final AccountRecentReauthenticationService reauthentication;
  private final AccountHostingFirstInvoicePaymentRepository payments;
  private final StripeEventInboxRepository inbox;
  private final StripeHostingFirstInvoicePaymentClient provider;
  private final StripeHostingWebhookVerifier verifier;
  private final AccountHostingSubscriptionLifecycleService lifecycle;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final LongSupplier monotonicTime;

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
    this(
        actors,
        reauthentication,
        payments,
        inbox,
        provider,
        verifier,
        lifecycle,
        transactions,
        clock,
        System::nanoTime);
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
      Clock clock,
      LongSupplier monotonicTime) {
    this.actors = Objects.requireNonNull(actors);
    this.reauthentication = Objects.requireNonNull(reauthentication);
    this.payments = Objects.requireNonNull(payments);
    this.inbox = Objects.requireNonNull(inbox);
    this.provider = Objects.requireNonNull(provider);
    this.verifier = Objects.requireNonNull(verifier);
    this.lifecycle = Objects.requireNonNull(lifecycle);
    this.clock = Objects.requireNonNull(clock);
    this.monotonicTime = Objects.requireNonNull(monotonicTime);
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public OwnerView describeOwner(String bearer, UUID subscriptionId) {
    outsideSql();
    return actors.withCurrentAccount(
        bearer,
        actor -> {
          var invoice = payments.requireOwner(subscriptionId, actor.accountId());
          long rowVersion = payments.ownerRowVersion(subscriptionId, actor.accountId());
          UUID confirmationRequestId = payments.confirmationRequestId(subscriptionId);
          boolean completed = payments.hasCompleted(subscriptionId);
          boolean canceled = !completed && payments.hasCanceledCheckout(invoice);
          String state;
          if (completed) {
            state = "COMMITTED";
          } else if (canceled
              ? payments.hasRetainedLatePaidConflict(invoice, confirmationRequestId)
              : payments.hasRetainedUnconsentedPaidOwnerConflict(invoice)) {
            state = "OPERATOR_RECONCILIATION_REQUIRED";
          } else {
            state = uncompletedOwnerState(invoice, confirmationRequestId, canceled);
          }
          var view =
              new OwnerView(
                  invoice.subscriptionId(),
                  invoice.invoiceId(),
                  invoice.paymentIntentId(),
                  invoice.paymentInstrumentId(),
                  Long.toString(invoice.amount()),
                  invoice.currency(),
                  invoice.digest(),
                  rowVersion,
                  state,
                  invoice.expiresAt(),
                  confirmationRequestId,
                  confirmationRequestId == null && "AWAITING_PAYMENT".equals(state)
                      ? payments.preRowOriginalRequestId(subscriptionId, actor.accountId())
                      : null,
                  payments.authorizationVersion(subscriptionId));
          actors.requireCurrentOriginalToken(actor);
          return view;
        });
  }

  private String uncompletedOwnerState(
      AccountHostingFirstInvoicePayment invoice, UUID confirmationRequestId, boolean canceled) {
    return payments
        .retainedSuccess(invoice.subscriptionId())
        .map(success -> {
          if (!success.terminalFailure()) return "RECONCILING";
          if (canceled
              && payments.hasCommittedCancellationForPaidFailure(
                  invoice, success.lifecycleRequestId())) {
            return "CANCELED";
          }
          return "OPERATOR_RECONCILIATION_REQUIRED";
        })
        .orElseGet(() -> {
          // A canceled invoice can receive a later exact paid event while its operator record
          // is still being reconciled. An unproven pre-consent replay is not such an event.
          if ((confirmationRequestId != null
                  && payments.hasQualifyingSignedSuccessIntake(invoice, confirmationRequestId))
              || ((!canceled || confirmationRequestId == null)
                  && payments.hasReconciliationOnlySignedSuccessIntake(invoice))) {
            return "RECONCILING";
          }
          return canceled ? "CANCELED" : "AWAITING_PAYMENT";
        });
  }

  /** Genuine reauthentication bound to one exact invoice and its intended authorization attempt. */
  public UUID reauthenticate(
      String bearer,
      UUID subscriptionId,
      UUID reauthenticationRequestId,
      UUID authorizationRequestId,
      UUID originalRequestId,
      long expectedRowVersion,
      long expectedAuthorizationVersion,
      String acceptedTupleDigest,
      java.time.Instant invoiceExpiresAt,
      AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose authorizationPurpose,
      String email,
      String secret) {
    outsideSql();
    try {
      var snapshot =
          actors.withCurrentAccount(
              bearer,
              actor -> {
                var binding =
                    payments.readReauthenticationOwnerBinding(subscriptionId, actor.accountId());
                var invoice = binding.invoice();
                if (expectedRowVersion != binding.rowVersion()
                    || !Objects.equals(acceptedTupleDigest, invoice.digest())
                    || !Objects.equals(invoiceExpiresAt, invoice.expiresAt())) {
                  throw new IllegalStateException(
                      "Exact current first-invoice reauthentication binding refused");
                }
                try {
                  payments.requireBillingInvoiceUnexpired(invoice);
                } catch (BillingTimeExpired expired) {
                  requireCurrentCheckoutBearer(actor);
                  throw expired;
                }
                return new OwnerReauthenticationSnapshot(actor.accountId(), binding);
              });
      var context =
          new AccountRecentReauthenticationEvidence.BillingContext(
              snapshot.accountId(),
              subscriptionId,
              originalRequestId,
              acceptedTupleDigest,
              expectedRowVersion,
              invoiceExpiresAt,
              authorizationRequestId,
              expectedAuthorizationVersion,
              authorizationPurpose);
      var evidence =
          reauthentication.reauthenticateAndBindBilling(
              new AccountRecentReauthenticationService.Request(
                  reauthenticationRequestId,
                  snapshot.accountId(),
                  AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
                  authorizationRequestId,
                  context,
                  email,
                  secret),
              actors,
              bearer,
              policy -> {
                // The owner invokes this callback only for a new proof; exact request replay
                // returns its retained evidence before the fresh-state check. The eligibility check
                // fences signed-success retention through the fresh proof transaction.
                requireCompatibleBillingWindow(
                    policy.recentAgeSeconds(), policy.maxClockSkewSeconds());
                payments.requireReauthenticationEligible(snapshot.binding(), snapshot.accountId());
              },
              current ->
                  payments.bindReauthenticationContext(
                      snapshot.accountId(), subscriptionId, context, current));
      return evidence.evidenceId();
    } catch (FreshReauthenticationInvoiceBusy busy) {
      // The owner transaction has unwound; a busy invoice is not a credential refusal.
      throw new CannotAcquireLockException("First-invoice billing proof is temporarily busy", busy);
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
              AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch consent;
              try {
                var evidence =
                    reauthentication.requireCurrentBillingEvidenceLocked(
                        reauthenticationEvidenceId, actor.accountId(), requestId);
                requireCompatibleBillingWindow(evidence);
                reauthentication.validateAndConsumeLocked(
                    evidence,
                    actor.accountId(),
                    AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
                    requestId);
                consent =
                    payments.prepareConfirmation(
                        actor.accountId(),
                        requestId,
                        subscriptionId,
                        expectedRowVersion,
                        acceptedTupleDigest,
                        evidence);
              } catch (SignedSuccessAlreadyRetained
                  | AccountRecentReauthenticationService.BillingProofExpired
                  | BillingTimeExpired refused) {
                requireCurrentCheckoutBearer(actor);
                throw refused;
              }
              // The owner transaction must not retain consent under a bearer that elapsed while
              // waiting for the billing locks.
              requireCurrentCheckoutBearer(actor);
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
              AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch consent;
              try {
                var evidence =
                    reauthentication.requireCurrentBillingEvidenceLocked(
                        reauthenticationEvidenceId, actor.accountId(), authorizationRequestId);
                requireCompatibleBillingWindow(evidence);
                reauthentication.validateAndConsumeLocked(
                    evidence,
                    actor.accountId(),
                    AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
                    authorizationRequestId);
                consent =
                    payments.renewAuthorization(
                        actor.accountId(),
                        requestId,
                        authorizationRequestId,
                        subscriptionId,
                        expectedRowVersion,
                        expectedAuthorizationVersion,
                        acceptedTupleDigest,
                        evidence);
              } catch (SignedSuccessAlreadyRetained
                  | AccountRecentReauthenticationService.BillingProofExpired
                  | BillingTimeExpired refused) {
                requireCurrentCheckoutBearer(actor);
                throw refused;
              }
              // The owner transaction must not retain consent under a bearer that elapsed while
              // waiting for the billing locks.
              requireCurrentCheckoutBearer(actor);
              return consent;
            });
    return dispatch(bearer, prepared);
  }

  private void requireCurrentCheckoutBearer(
      AccountControlUiActorService.AccountAuthenticatedActor actor) {
    try {
      actors.requireCurrentOriginalToken(actor);
    } catch (AccountControlUiActorService.OriginalAccountBearerTimeRefused expired) {
      throw new VerificationException();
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
          "Effective billing reauthentication window must exceed the confirmation transport"
              + " budget");
    }
  }

  private Handoff dispatch(
      String bearer, AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch prepared)
      throws StripeException {
    var dispatch =
        actors.withCurrentAccount(
            bearer,
            actor -> {
              try {
                reauthentication.requireCurrentBillingEvidenceLocked(
                    prepared.reauthenticationEvidenceId(),
                    actor.accountId(),
                    prepared.authorizationRequestId());
                return payments.readDispatch(prepared, actor.accountId());
              } catch (AccountRecentReauthenticationService.BillingProofExpired
                  | AccountHostingFirstInvoicePaymentRepository.HandoffExpired expired) {
                requireCurrentCheckoutBearer(actor);
                throw expired;
              }
            });
    outsideSql();
    // The provider callback may translate a same-claim billing refusal into a
    // no-send witness. Preserve the bearer failure for this invocation only.
    var concurrentBearerRefusal = new AtomicReference<RuntimeException>();
    try {
      Handoff handoff =
          provider.confirm(
              dispatch,
              () ->
                  actors.withCurrentAccount(
                      bearer,
                      actor -> {
                        try {
                          var evidence =
                              reauthentication.requireCurrentBillingEvidenceLocked(
                                  dispatch.reauthenticationEvidenceId(),
                                  actor.accountId(),
                                  dispatch.authorizationRequestId());
                          if (evidence.billingContext() == null) {
                            throw new IllegalStateException(
                                "Exact first-invoice billing binding required");
                          }
                          return payments.claimCommand(
                              dispatch,
                              actor.accountId(),
                              provider.confirmationTransportBudget(),
                              actor.expiresAt());
                        } catch (AccountRecentReauthenticationService.BillingProofExpired
                            | AccountHostingFirstInvoicePaymentRepository.HandoffExpired expired) {
                          // No claim committed. Keep billing-only refusal and never create a
                          // no-send observation.
                          requireCurrentCheckoutBearer(actor);
                          throw expired;
                        }
                      }),
              claim -> authorizeDispatch(bearer, dispatch, claim, concurrentBearerRefusal));
      if (handoff.clientSecret() != null) {
        Instant bearerExpiry =
            actors.withCurrentAccount(
                bearer,
                actor -> {
                  try {
                    var evidence =
                        reauthentication.requireCurrentBillingEvidenceLocked(
                            dispatch.reauthenticationEvidenceId(),
                            actor.accountId(),
                            dispatch.authorizationRequestId());
                    payments.validateHandoffAuthorization(dispatch, actor.accountId(), evidence);
                    actors.requireCurrentOriginalToken(actor);
                    payments.requireUnexpiredHandoff(dispatch);
                  } catch (AccountRecentReauthenticationService.BillingProofExpired
                      | AccountHostingFirstInvoicePaymentRepository.HandoffExpired expired) {
                    // Prefer the reauthentication response when both final clocks elapsed.
                    actors.requireCurrentOriginalToken(actor);
                    throw expired;
                  }
                  return actor.expiresAt();
                });
        Instant now = clock.instant();
        if (!now.isBefore(bearerExpiry)) throw new VerificationException();
        if (!now.isBefore(dispatch.validUntil())) {
          throw new IllegalStateException(
              "Exact current first-invoice owner/payment evidence refused");
        }
      } else {
        requireCurrentCheckoutBearer(bearer);
      }
      return handoff;
    } catch (StripeHostingFirstInvoicePaymentClient.ConsentRefusedBeforeProviderRead
        | ProviderEvidenceRefused refusal) {
      // An evidence refusal may follow read-only provider I/O and proves nothing about a send.
      requireCurrentCheckoutBearer(bearer);
      throw refusal;
    } catch (StripeException providerFailure) {
      // Dispatch may already have run. Keep its claim held; rechecking authority does not prove no
      // send.
      requireCurrentCheckoutBearer(bearer);
      throw providerFailure;
    } catch (StripeHostingFirstInvoicePaymentClient.ProviderResultExpired expired) {
      // The provider response is already observed. Never retain a no-send marker or retry.
      actors.withCurrentAccount(
          bearer,
          actor -> {
            actors.requireCurrentOriginalToken(actor);
            return null;
          });
      throw expired;
    } catch (BearerExpiredBeforePost expired) {
      NoSendBeforePost billingNoSend = expired.billingNoSend();
      if (billingNoSend != null) {
        retainOriginalNoSendObservation(billingNoSend);
      }
      throw new VerificationException();
    } catch (NoSendBeforePost observation) {
      boolean retained = retainOriginalNoSendObservation(observation);
      var bearerRefusal = concurrentBearerRefusal.get();
      if (bearerRefusal != null) throw bearerRefusal;
      requireCurrentCheckoutBearer(bearer);
      if (retained) {
        return Handoff.authorizedNotConfirmed();
      }
      throw observation;
    }
  }

  private void requireCurrentCheckoutBearer(String bearer) {
    actors.withCurrentAccount(
        bearer,
        actor -> {
          requireCurrentCheckoutBearer(actor);
          return null;
        });
  }

  private Instant authorizeDispatch(
      String bearer,
      AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch dispatch,
      AccountHostingFirstInvoicePaymentRepository.CommandClaim claim,
      AtomicReference<RuntimeException> concurrentBearerRefusal) {
    var transportBudget = provider.confirmationTransportBudget();
    var authenticatedExpiry = new AtomicReference<Instant>();
    try {
      return actors.withCurrentAccount(
          bearer,
          actor -> {
            authenticatedExpiry.set(actor.expiresAt());
            var evidence =
                reauthentication.requireCurrentBillingEvidenceLocked(
                    dispatch.reauthenticationEvidenceId(),
                    actor.accountId(),
                    dispatch.authorizationRequestId());
            try {
              payments.authorizeClaimedDispatch(
                  dispatch, claim, actor.accountId(), evidence, transportBudget, actor.expiresAt());
            } catch (ClaimTransportBudgetRefused billingRefusal) {
              // Keep the exact billing witness when both deadlines were reached at its sample.
              if (!billingRefusal.observedAtFor(claim).isBefore(actor.expiresAt())) {
                concurrentBearerRefusal.set(new VerificationException());
              }
              throw billingRefusal;
            }
            actors.requireCurrentOriginalToken(actor);
            return actor.expiresAt();
          });
    } catch (ClaimTransportBudgetRefused | ClaimBearerBudgetRefused exactRefusal) {
      throw exactRefusal;
    } catch (IllegalStateException
        | SourceUnavailableException
        | VerificationException
        | VerificationUnavailableException authorizationRefusal) {
      RuntimeException surfacedRefusal =
          authorizationRefusal
                  instanceof AccountControlUiActorService.OriginalAccountBearerTimeRefused
              ? new VerificationException()
              : authorizationRefusal;
      // The pre-send callback owns the consumed claim even if authentication refused before
      // entering the owner transaction. Only a matching retained claim and database cutoff can
      // produce a no-send observation. This read cannot authorize dispatch.
      try {
        outsideSql();
        Instant observedAt =
            transaction.execute(status ->
                payments.requireClaimTransportAvailable(
                    dispatch, claim, dispatch.invoice().ownerAccountId(), transportBudget));
        Instant bearerExpiresAt = authenticatedExpiry.get();
        if (!isAuthenticationRefusal(surfacedRefusal)
            && observedAt != null
            && bearerExpiresAt != null
            && !observedAt.isBefore(bearerExpiresAt)) {
          surfacedRefusal = new VerificationException();
        }
      } catch (ClaimTransportBudgetRefused exactRefusal) {
        if (isAuthenticationRefusal(surfacedRefusal)) {
          concurrentBearerRefusal.set(surfacedRefusal);
        } else if (authenticatedExpiry.get() != null
            && !exactRefusal.observedAtFor(claim).isBefore(authenticatedExpiry.get())) {
          concurrentBearerRefusal.set(new VerificationException());
        }
        throw exactRefusal;
      } catch (RuntimeException unprovenExpiry) {
        surfacedRefusal.addSuppressed(unprovenExpiry);
      }
      throw surfacedRefusal;
    }
  }

  private static boolean isAuthenticationRefusal(RuntimeException failure) {
    return failure instanceof AccountBearerCurrentnessRefused
        || failure instanceof AccountAuthorityUnavailable
        || failure instanceof SourceEvidenceUnavailableException
        || failure instanceof AccountRestrictionRefused
        || failure instanceof RestrictionProjectionUnavailableException
        || failure instanceof RegistryRefusedException
        || failure instanceof RegistryUnavailableException
        || failure instanceof SignerReceiptRefusedException
        || failure instanceof SignerSourceUnavailableException
        || failure instanceof SourceUnavailableException
        || failure instanceof VerificationException
        || failure instanceof VerificationUnavailableException;
  }

  private boolean retainOriginalNoSendObservation(NoSendBeforePost observation) {
    long startedAt = monotonicTime.getAsLong();
    for (int attempt = 0; attempt < 2; ++attempt) {
      try {
        Duration delay =
            Objects.requireNonNull(
                transaction.execute(status -> {
                  Duration pending = payments.noSendObservationClockDelay(observation);
                  if (pending.isZero()) payments.retainNoSendBeforePost(observation);
                  return pending;
                }));
        if (delay.isZero()) return true;
        delay =
            boundedObservationClockDelay(
                delay,
                startedAt,
                () ->
                    transaction.execute(
                        status -> payments.noSendObservationClockDelay(observation)),
                "The original no-send observation is ahead of PostgreSQL");
        // The claim is already committed. Preserve that observation through the clock wait.
        Thread.sleep(delay);
        if (monotonicTime.getAsLong() - startedAt >= MAX_OBSERVATION_CLOCK_WAIT.toNanos()) {
          throw new IllegalStateException(
              "The original no-send observation is ahead of PostgreSQL");
        }
        transaction.executeWithoutResult(status -> payments.retainNoSendBeforePost(observation));
        return true;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        observation.addSuppressed(interrupted);
        return false;
      } catch (RuntimeException retentionFailure) {
        observation.addSuppressed(retentionFailure);
        if (!isTransientNoSendRetentionFailure(retentionFailure)
            || Thread.currentThread().isInterrupted()
            || monotonicTime.getAsLong() - startedAt >= MAX_OBSERVATION_CLOCK_WAIT.toNanos())
          return false;
      }
    }
    return false;
  }

  private static boolean isLatePaidObservationExpired(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof PSQLException postgresFailure
          && "23514".equals(postgresFailure.getSQLState())) {
        var serverError = postgresFailure.getServerErrorMessage();
        return serverError != null
            && ("first_invoice_primary_paid_observation_expired".equals(serverError.getConstraint())
                || "first_invoice_related_paid_observation_expired"
                    .equals(serverError.getConstraint()));
      }
    }
    return false;
  }

  private static boolean isTransientNoSendRetentionFailure(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof PSQLException postgresFailure
          && "23514".equals(postgresFailure.getSQLState())) {
        var serverError = postgresFailure.getServerErrorMessage();
        return serverError != null
            && "first_invoice_no_send_observation_future".equals(serverError.getConstraint());
      }
      if (cause instanceof TransientDataAccessException
          || cause instanceof SQLTransientException
          || cause instanceof SQLRecoverableException) return true;
      String sqlState =
          cause instanceof SQLException jdbc
              ? jdbc.getSQLState()
              : cause instanceof org.jooq.exception.DataAccessException jooq
                  ? jooq.sqlState()
                  : null;
      if (sqlState != null
          && (sqlState.startsWith("08") || "40001".equals(sqlState) || "40P01".equals(sqlState))) {
        return true;
      }
    }
    return false;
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
    UUID retainedConflict =
        transaction.execute(status -> payments.retainedSignedConflictRequestId(event));
    if (retainedConflict != null) {
      return new Completion("OPERATOR_RECONCILIATION_REQUIRED", retainedConflict);
    }
    var classification =
        Objects.requireNonNull(transaction.execute(status -> payments.classifySignedEvent(event)));
    if (classification.vetoOnly()) return new Completion("RECONCILING", null);
    var candidate = classification.candidate();
    if (candidate == null) {
      if (!classification.reconciliationOnly()) return new Completion("IGNORED", null);
      boolean preConsentReplay =
          Boolean.TRUE.equals(
              transaction.execute(status -> payments.hasPreConsentLatePaidReplay(event)));
      if (preConsentReplay) return new Completion("RECONCILING", null);
      UUID unconsented =
          transaction.execute(status -> payments.retainUnconsentedSignedSuccess(event));
      if (unconsented != null) {
        return new Completion("OPERATOR_RECONCILIATION_REQUIRED", unconsented);
      }
      var invoice = transaction.execute(status -> payments.unconsentedCanceledInvoice(event));
      if (invoice == null) {
        boolean linked =
            Boolean.TRUE.equals(
                transaction.execute(status -> payments.hasSignedFirstInvoiceLinkage(event)));
        return new Completion(linked ? "RECONCILING" : "IGNORED", null);
      }
      SignedPaymentRead read;
      try {
        read = provider.observeSignedPayment(invoice);
      } catch (StripeException | ProviderEvidenceRefused readFailure) {
        var recovered = recoverSignedConflictAfterFailure(event, readFailure);
        if (recovered != null) return recovered;
        throw readFailure;
      }
      if (read == SignedPaymentRead.Pending.OPEN_INVOICE) {
        return new Completion("RECONCILING", null, "FIRST_INVOICE_STILL_OPEN");
      }
      var paid = (SignedPaymentRead.Paid) read;
      AccountHostingFirstInvoicePaymentRepository.SignedOutcome outcome;
      try {
        outcome = retainOriginalSignedObservation(event, paid.observation());
      } catch (RuntimeException failure) {
        if (!(failure instanceof UnconsentedObservationExpired)
            && !isLatePaidObservationExpired(failure)) throw failure;
        return new Completion("RECONCILING", null, "FIRST_INVOICE_OBSERVATION_EXPIRED");
      }
      if (!outcome.latePaidConflict()) {
        throw new IllegalStateException("Exact late-payment operator conflict is required");
      }
      return new Completion("OPERATOR_RECONCILIATION_REQUIRED", outcome.conflictRequestId());
    }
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
        SignedPaymentRead read;
        try {
          read = provider.observeSignedPayment(candidate.invoice());
        } catch (StripeException | ProviderEvidenceRefused readFailure) {
          var recovered = recoverSignedConflictAfterFailure(event, readFailure);
          if (recovered != null) return recovered;
          throw readFailure;
        }
        if (read == SignedPaymentRead.Pending.OPEN_INVOICE) {
          return new Completion("RECONCILING", candidate.requestId(), "FIRST_INVOICE_STILL_OPEN");
        }
        var paid = (SignedPaymentRead.Paid) read;
        AccountHostingFirstInvoicePaymentRepository.SignedOutcome signed;
        try {
          signed = retainOriginalSignedObservation(event, paid.observation());
        } catch (RuntimeException unavailable) {
          if (!(unavailable instanceof LatePaidReplayObservationUnavailable)
              && !isLatePaidObservationExpired(unavailable)) throw unavailable;
          return new Completion(
              "RECONCILING", candidate.requestId(), "FIRST_INVOICE_OBSERVATION_EXPIRED");
        }
        if (signed.latePaidConflict()) {
          return new Completion("OPERATOR_RECONCILIATION_REQUIRED", signed.conflictRequestId());
        }
      }
      var transition =
          lifecycle.reconcile(
              lifecycleRequestId,
              candidate.invoice().creationRequestId(),
              candidate.expectedRowVersion(),
              candidate.invoice().providerSubscriptionId(),
              null);
      if (transition.outcome() == Outcome.TERMINAL_FAILURE) {
        boolean canceled =
            Boolean.TRUE.equals(
                transaction.execute(status ->
                    payments.hasRetainedCancellationForPaidFailure(
                        candidate.invoice(), lifecycleRequestId)));
        return new Completion(
            canceled ? "CANCELED" : "OPERATOR_RECONCILIATION_REQUIRED",
            candidate.requestId(),
            transition.reason());
      }
      if (transition.outcome() != Outcome.COMMITTED)
        return new Completion("RECONCILING", candidate.requestId(), transition.reason());
    }
    // Read the exact immutable receipt and completion even if current authority has advanced.
    if (!Boolean.TRUE.equals(
        transaction.execute(status -> payments.completed(subscriptionId, lifecycleRequestId)))) {
      throw new IllegalStateException("Independent first-invoice fulfillment readback refused");
    }
    return new Completion("COMMITTED", candidate.requestId());
  }

  private Completion recoverSignedConflictAfterFailure(
      StripeHostingWebhookVerifier.VerifiedEvent event, Throwable failure) {
    UUID retained;
    try {
      retained = transaction.execute(status -> payments.retainedSignedConflictRequestId(event));
    } catch (RuntimeException recoveryFailure) {
      failure.addSuppressed(recoveryFailure);
      return null;
    }
    return retained == null ? null : new Completion("OPERATOR_RECONCILIATION_REQUIRED", retained);
  }

  private AccountHostingFirstInvoicePaymentRepository.SignedOutcome retainOriginalSignedObservation(
      StripeHostingWebhookVerifier.VerifiedEvent event,
      StripeHostingFirstInvoicePaymentClient.Observation observed) {
    try {
      waitForSignedObservationClock(observed);
    } catch (RuntimeException waitFailure) {
      boolean interrupted = Thread.interrupted();
      try {
        var recovered = recoverSignedConflictAfterFailure(event, waitFailure);
        if (recovered == null) throw waitFailure;
        return new AccountHostingFirstInvoicePaymentRepository.SignedOutcome(
            null, recovered.requestId());
      } finally {
        if (interrupted) Thread.currentThread().interrupt();
      }
    }
    return Objects.requireNonNull(
        transaction.execute(status -> payments.retainSignedOutcome(event, observed)));
  }

  private void waitForSignedObservationClock(
      StripeHostingFirstInvoicePaymentClient.Observation observed) {
    long startedAt = monotonicTime.getAsLong();
    var delay =
        Objects.requireNonNull(
            transaction.execute(status -> payments.signedSuccessObservationClockDelay(observed)));
    if (!delay.isZero()) {
      delay =
          boundedObservationClockDelay(
              delay,
              startedAt,
              () ->
                  transaction.execute(
                      status -> payments.signedSuccessObservationClockDelay(observed)),
              "The original signed observation is ahead of PostgreSQL");
      try {
        Thread.sleep(delay);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Signed observation clock wait interrupted", interrupted);
      }
      if (monotonicTime.getAsLong() - startedAt >= MAX_OBSERVATION_CLOCK_WAIT.toNanos()) {
        throw new IllegalStateException("Signed observation clock wait expired");
      }
    }
  }

  private Duration boundedObservationClockDelay(
      Duration delay,
      long startedAt,
      java.util.function.Supplier<Duration> resample,
      String message) {
    Duration remaining =
        MAX_OBSERVATION_CLOCK_WAIT.minusNanos(monotonicTime.getAsLong() - startedAt);
    if (remaining.isPositive() && delay.compareTo(remaining) >= 0) {
      // The database sampled before its transaction returned. Refresh the same observation
      // once before refusing, without assuming its clock advanced like the monotonic clock.
      delay = Objects.requireNonNull(resample.get());
      remaining = MAX_OBSERVATION_CLOCK_WAIT.minusNanos(monotonicTime.getAsLong() - startedAt);
    }
    if (!remaining.isPositive() || delay.compareTo(remaining) >= 0) {
      throw new IllegalStateException(message);
    }
    return delay;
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
      UUID preRowOriginalRequestId,
      long authorizationVersion) {}

  public record Completion(String state, UUID requestId, String reason) {
    public Completion(String state, UUID requestId) {
      this(state, requestId, null);
    }
  }

  private record OwnerReauthenticationSnapshot(
      UUID accountId,
      AccountHostingFirstInvoicePaymentRepository.ReauthenticationOwnerBinding binding) {}
}
