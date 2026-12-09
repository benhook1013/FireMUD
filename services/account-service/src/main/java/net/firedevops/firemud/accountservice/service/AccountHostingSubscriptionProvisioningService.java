package net.firedevops.firemud.accountservice.service;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.ProviderEvidenceRefused;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionObserver.ObservedSubscription;
import net.firedevops.firemud.accountservice.client.StripeHostingSubscriptionProvisioner;
import net.firedevops.firemud.accountservice.repository.AccountHostingBillingPolicyRepository.CurrentPolicyRefused;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Disposition;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Outcome;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Preparation;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProviderDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.TransitionResult;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionIntentRepository.FenceRejectedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Held owner composition for an existing genuine private provisioning claim. This does not admit
 * CreateSubscription callers or register any bean/route/worker. The authenticated create producer,
 * production custody and deployment remain held. Dispatch commits and independent owner readback
 * precede provider IO; provider output cannot directly write status or confer entitlement. Existing
 * lifecycle reconciliation requires its own SDK read and fenced commit.
 */
public final class AccountHostingSubscriptionProvisioningService {
  private final AccountHostingSubscriptionLifecycleRepository repository;
  private final StripeHostingSubscriptionProvisioner provider;
  private final StripeHostingFirstInvoicePaymentClient firstInvoiceProvider;
  private final AccountHostingFirstInvoicePaymentRepository firstInvoices;
  private final TransactionTemplate transaction;

  public AccountHostingSubscriptionProvisioningService(
      AccountHostingSubscriptionLifecycleRepository repository,
      StripeHostingSubscriptionProvisioner provider,
      StripeHostingFirstInvoicePaymentClient firstInvoiceProvider,
      AccountHostingFirstInvoicePaymentRepository firstInvoices,
      PlatformTransactionManager transactions) {
    this.repository = Objects.requireNonNull(repository);
    this.provider = Objects.requireNonNull(provider);
    this.firstInvoiceProvider = Objects.requireNonNull(firstInvoiceProvider);
    this.firstInvoices = Objects.requireNonNull(firstInvoices);
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public Result provision(ProvisioningClaim claim, UUID dispatchId, UUID lifecycleRequestId) {
    Objects.requireNonNull(claim, "Existing genuine owner provisioning claim is required");
    requireUuid(dispatchId);
    requireUuid(lifecycleRequestId);
    requireNoAmbientTransaction();
    AccountHostingFirstInvoicePayment existing;
    try {
      existing = readRetained(claim);
    } catch (FenceRejectedException refused) {
      return new Pending(
          Disposition.WAITING,
          new StripeHostingSubscriptionProvisioner.Pending(
              "FIRST_INVOICE_READBACK_UNCONFIRMED", null));
    }
    if (existing != null) return new AwaitingPayment(existing);
    ProviderDispatch dispatch;
    try {
      var prepared =
          Objects.requireNonNull(
              transaction.execute(status -> repository.prepareProviderDispatch(claim, dispatchId)));
      dispatch =
          Objects.requireNonNull(
              transaction.execute(status -> repository.readProviderDispatch(prepared)));
    } catch (FenceRejectedException refused) {
      // A winner may have committed the exact result while this claimant waited on its fence.
      return recoverDispatchFence(claim, lifecycleRequestId);
    }
    requireNoAmbientTransaction();
    var located = provider.provision(dispatch);
    if (!(located instanceof StripeHostingSubscriptionProvisioner.Located actual)) {
      return deferOrRecover(dispatch.claim(), located);
    }
    if (actual.observation().providerStatusIsCanceled()) {
      return reconcileCancellation(
          dispatch.claim(), lifecycleRequestId, actual.providerSubscriptionId());
    }
    // DEFAULT_INCOMPLETE only locates an existing invoice. Provisioning never confirms or grants.
    try {
      String providerId = actual.providerSubscriptionId();
      var observed = firstInvoiceProvider.capture(dispatch, providerId);
      AccountHostingFirstInvoicePayment retained = null;
      String pendingReason = "FIRST_INVOICE_READBACK_UNCONFIRMED";
      try {
        retained =
            Objects.requireNonNull(
                transaction.execute(
                    status -> firstInvoices.retainAwaitingPayment(dispatch, providerId, observed)));
      } catch (FenceRejectedException refused) {
        // The exact claim may already have mapped the provider invoice. Check before deferring.
      } catch (CurrentPolicyRefused refused) {
        // Retention rolled back. Check for an exact winner before deferring on this claim.
        pendingReason = "FIRST_INVOICE_BILLING_POLICY_UNAVAILABLE";
      } catch (RuntimeException refused) {
        if (!isExpiredCheckoutCustodyConstraint(refused)) throw refused;
        // The deferred checkout guard rejected expired custody at commit. TransactionTemplate
        // has rolled back; qualifyFirstInvoice performs exact readback before any deferral.
      }
      return qualifyFirstInvoice(dispatch.claim(), providerId, observed, retained, pendingReason);
    } catch (StripeHostingFirstInvoicePaymentClient.ProviderSubscriptionCanceled canceled) {
      return reconcileCancellation(
          dispatch.claim(), lifecycleRequestId, actual.providerSubscriptionId());
    } catch (ProviderEvidenceRefused unresolved) {
      return deferFirstInvoice(dispatch, null);
    } catch (com.stripe.exception.StripeException unresolved) {
      return deferFirstInvoice(dispatch, unresolved);
    }
  }

  private Result recoverDispatchFence(ProvisioningClaim claim, UUID lifecycleRequestId) {
    var pending = new StripeHostingSubscriptionProvisioner.Pending("DISPATCH_FENCE_REJECTED", null);
    DispatchFenceReadback readback;
    try {
      readback =
          Objects.requireNonNull(
              transaction.execute(status -> {
                var invoice = firstInvoices.findPayableAwaitingPayment(claim);
                return invoice != null
                    ? new DispatchFenceReadback(invoice, null)
                    : new DispatchFenceReadback(
                        null, repository.resumeProvisioningCancellation(claim, lifecycleRequestId));
              }));
    } catch (FenceRejectedException refused) {
      return new Pending(Disposition.WAITING, pending);
    }
    if (readback.invoice() != null) return new AwaitingPayment(readback.invoice());
    if (readback.cancellation() == null) return deferOrRecover(claim, pending);
    try {
      return observeCancellation(readback.cancellation());
    } catch (FenceRejectedException refused) {
      return cancellationFenceRejected();
    }
  }

  private record DispatchFenceReadback(
      AccountHostingFirstInvoicePayment invoice, Preparation cancellation) {}

  /** Resumes an already reserved cancellation without preparing a create dispatch. */
  public Result resumeCancellation(UUID creationId) {
    requireUuid(creationId);
    requireNoAmbientTransaction();
    try {
      var prepared =
          transaction.execute(status -> repository.resumeProvisioningCancellation(creationId));
      return prepared == null ? cancellationFenceRejected() : observeCancellation(prepared);
    } catch (FenceRejectedException refused) {
      return cancellationFenceRejected();
    }
  }

  private Result reconcileCancellation(
      ProvisioningClaim claim, UUID lifecycleRequestId, String providerSubscriptionId) {
    try {
      var prepared =
          Objects.requireNonNull(
              transaction.execute(status ->
                  repository.prepare(
                      lifecycleRequestId,
                      claim.creation().requestId(),
                      claim.subscriptionRowVersion(),
                      providerSubscriptionId,
                      claim.attemptId())));
      return observeCancellation(prepared);
    } catch (FenceRejectedException refused) {
      return cancellationFenceRejected();
    }
  }

  private CancellationReconciliation observeCancellation(Preparation prepared) {
    if (prepared.outcome() != Outcome.READY) {
      return new CancellationReconciliation(prepared.result());
    }
    requireNoAmbientTransaction();
    var fresh = firstInvoiceProvider.observeSubscription(prepared.binding());
    var transition =
        Objects.requireNonNull(
            transaction.execute(status ->
                fresh instanceof ObservedSubscription observed
                        && !observed.providerStatusIsCanceled()
                    ? repository.recordUnconfirmedProvisioningCancellation(prepared, observed)
                    : repository.apply(prepared, fresh)));
    return new CancellationReconciliation(transition);
  }

  private static Pending cancellationFenceRejected() {
    // A competing invoice or lifecycle commit may have taken ownership of this exact claim.
    return new Pending(
        Disposition.WAITING,
        new StripeHostingSubscriptionProvisioner.Pending("CANCELLATION_FENCE_REJECTED", null));
  }

  private Result qualifyFirstInvoice(
      ProvisioningClaim claim,
      String providerId,
      StripeHostingFirstInvoicePaymentClient.Observation observed,
      AccountHostingFirstInvoicePayment retained,
      String pendingReason) {
    var unconfirmed = new StripeHostingSubscriptionProvisioner.Pending(pendingReason, null);
    AccountHostingFirstInvoicePayment readback;
    try {
      readback = readRetained(claim);
    } catch (FenceRejectedException refused) {
      return new Pending(Disposition.WAITING, unconfirmed);
    }
    if (retained == null && readback == null) {
      var deferred = deferOrRecover(claim, unconfirmed);
      if (!(deferred instanceof AwaitingPayment recovered)
          || sameProviderInvoice(recovered.invoice(), providerId, observed)) return deferred;
    } else if (sameProviderInvoice(readback, providerId, observed)
        && (retained == null || retained.equals(readback))) {
      return new AwaitingPayment(readback);
    }
    // A mapped or conflicting commitment remains held for independent observation.
    return new Pending(Disposition.WAITING, unconfirmed);
  }

  private Result deferFirstInvoice(
      ProviderDispatch dispatch, com.stripe.exception.StripeException failure) {
    return recoverOrDefer(
        dispatch.claim(),
        new StripeHostingSubscriptionProvisioner.Pending("FIRST_INVOICE_UNRESOLVED", failure));
  }

  private AccountHostingFirstInvoicePayment readRetained(ProvisioningClaim claim) {
    return transaction.execute(status -> firstInvoices.findPayableAwaitingPayment(claim));
  }

  private Result recoverOrDefer(
      ProvisioningClaim claim, StripeHostingSubscriptionProvisioner.Result pendingResult) {
    AccountHostingFirstInvoicePayment retained;
    try {
      retained = readRetained(claim);
    } catch (FenceRejectedException refused) {
      return new Pending(Disposition.WAITING, pendingResult);
    }
    if (retained != null) return new AwaitingPayment(retained);
    return deferOrRecover(claim, pendingResult);
  }

  private Result deferOrRecover(
      ProvisioningClaim claim, StripeHostingSubscriptionProvisioner.Result pendingResult) {
    try {
      Disposition disposition =
          Objects.requireNonNull(transaction.execute(status -> repository.deferUnresolved(claim)));
      return new Pending(disposition, pendingResult);
    } catch (FenceRejectedException fenced) {
      AccountHostingFirstInvoicePayment retained;
      try {
        retained = readRetained(claim);
      } catch (FenceRejectedException refused) {
        return new Pending(Disposition.WAITING, pendingResult);
      }
      if (retained != null) return new AwaitingPayment(retained);
      try {
        var cancellation =
            transaction.execute(status -> repository.resumePendingProvisioningCancellation(claim));
        if (cancellation != null) return observeCancellation(cancellation);
      } catch (FenceRejectedException refused) {
        return cancellationFenceRejected();
      }
      // Cancellation may have committed while this claimant was losing the deferral fence. A
      // missing pending row is not evidence that the provider operation is safe to repeat.
      return new Pending(Disposition.WAITING, pendingResult);
    }
  }

  private static boolean sameProviderInvoice(
      AccountHostingFirstInvoicePayment invoice,
      String providerId,
      StripeHostingFirstInvoicePaymentClient.Observation observed) {
    return invoice != null
        && providerId.equals(invoice.providerSubscriptionId())
        && observed.invoiceId().equals(invoice.invoiceId())
        && observed.paymentIntentId().equals(invoice.paymentIntentId())
        && observed.amount() == invoice.amount()
        && observed.currency().equals(invoice.currency());
  }

  private static boolean isExpiredCheckoutCustodyConstraint(RuntimeException failure) {
    Throwable cause = failure;
    while (cause != null) {
      if (cause instanceof org.postgresql.util.PSQLException postgresFailure) {
        var serverError = postgresFailure.getServerErrorMessage();
        return "23514".equals(postgresFailure.getSQLState())
            && serverError != null
            && ("provisioning_checkout_claim_live".equals(serverError.getConstraint())
                || "first_invoice_checkout_invoice_live".equals(serverError.getConstraint()));
      }
      cause = cause.getCause();
    }
    return false;
  }

  private static void requireUuid(UUID value) {
    if (value == null || value.equals(new UUID(0, 0))) {
      throw new IllegalArgumentException("Non-nil hosting operation identity is required");
    }
  }

  private static void requireNoAmbientTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Hosting provisioner refuses an ambient SQL transaction");
    }
  }

  public sealed interface Result permits Pending, AwaitingPayment, CancellationReconciliation {}

  public record Pending(
      Disposition disposition, StripeHostingSubscriptionProvisioner.Result providerResult)
      implements Result {}

  /** Outcome of the existing cancellation-only lifecycle reconciliation. */
  public record CancellationReconciliation(TransitionResult transition) implements Result {}

  /** Provider linkage is non-authorizing and still reserves the exact selected instrument. */
  public record AwaitingPayment(AccountHostingFirstInvoicePayment invoice) implements Result {}
}
