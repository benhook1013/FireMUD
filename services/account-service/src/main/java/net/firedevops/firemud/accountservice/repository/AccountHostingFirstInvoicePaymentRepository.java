package net.firedevops.firemud.accountservice.repository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.NoSendBeforePost;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.Observation;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier.VerifiedEvent;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProviderDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionIntentRepository.FenceRejectedException;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationEvidence;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationPolicy;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationException;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Held Account checkout journal, separate from immutable webhook intake and hosting authority. */
public final class AccountHostingFirstInvoicePaymentRepository {
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  static final String AWAITING_PAYMENT_SQL =
      "SELECT s.status, s.row_version, s.provider_subscription_id, w.phase FROM subscription s JOIN"
          + " subscription_provisioning_work w ON w.subscription_id = s.subscription_id WHERE"
          + " s.subscription_id = ? AND w.request_id = ? AND s.superseded_at IS NULL";
  static final String CURRENT_RESERVED_INSTRUMENT_SQL =
      "SELECT 1 FROM payment_instrument WHERE account_uuid = ? AND instrument_uuid = ?"
          + " AND row_version = ? AND state = 'ATTACHABLE' AND provider_customer_id = ?"
          + " AND provider_payment_method_id = ?";
  private static final Duration FIRST_INVOICE_OBSERVATION_FRESHNESS = Duration.ofSeconds(20);
  private final DSLContext dsl;
  private final AccountSubscriptionIntentRepository intents;
  private final AccountHostingBillingPolicyRepository policies;
  private final Clock clock;

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Private injected transaction collaborators must preserve the Account owner transaction"
              + " boundary and are never exposed.")
  public AccountHostingFirstInvoicePaymentRepository(
      DSLContext dsl, AccountSubscriptionIntentRepository intents, Clock clock) {
    this.dsl = Objects.requireNonNull(dsl);
    this.intents = Objects.requireNonNull(intents);
    this.clock = Objects.requireNonNull(clock);
    policies = new AccountHostingBillingPolicyRepository(dsl);
  }

  /** Retains linkage while status stays non-authorizing provisioning. No confirmation is sent. */
  public AccountHostingFirstInvoicePayment retainAwaitingPayment(
      ProviderDispatch dispatch, String providerId, Observation observation) {
    transaction();
    if (!dispatch.readyForProviderIo()) throw awaitingPaymentRefused();
    var claim = dispatch.claim();
    var creation = claim.creation();
    AccountHostingFirstInvoicePayment retained = findPayableAwaitingPayment(claim);
    if (retained != null) {
      if (!retained.providerSubscriptionId().equals(providerId)
          || !retained.invoiceId().equals(observation.invoiceId())
          || !retained.paymentIntentId().equals(observation.paymentIntentId()))
        throw awaitingPaymentRefused();
      return retained;
    }
    var current = intents.lockForLifecycle(creation.requestId(), claim.subscriptionRowVersion());
    if (!isCurrentReservedInstrument(
        creation.owner().accountUuid(),
        creation.paymentInstrumentId(),
        creation.reservedInstrumentVersion(),
        creation.providerCustomerId(),
        dispatch.providerPaymentMethodId())) throw awaitingPaymentRefused();
    var policy = policies.requireCurrent(creation.planQuote());
    Instant databaseNow = databaseWallTime();
    Instant now = clock.instant();
    if (!"provisioning".equals(current.status())
        || current.providerSubscriptionId() != null
        || !databaseNow.isBefore(claim.expiresAt())
        || !now.isBefore(observation.expiresAt())
        || !isFreshObservation(observation, now)
        || observation.readStartedAt().isBefore(claim.claimedAt())
        || !providerId.equals(observation.providerSubscriptionId())
        || !creation.providerCustomerId().equals(observation.providerCustomerId())
        || !dispatch.providerPaymentMethodId().equals(observation.providerPaymentMethodId())
        || dispatch.expectedBinding(providerId).livemode() != observation.livemode()
        || !creation.planQuote().providerPriceId().equals(observation.providerPriceId())
        || creation.planQuote().providerQuantity() != observation.providerQuantity()
        || policy.amount() != observation.amount()
        || !policy.currency().equals(observation.currency())) throw awaitingPaymentRefused();
    var invoice =
        new AccountHostingFirstInvoicePayment(
            creation.subscriptionId(),
            creation.requestId(),
            creation.tenantId(),
            creation.owner().accountUuid(),
            creation.paymentInstrumentId(),
            creation.reservedInstrumentVersion(),
            providerId,
            creation.providerCustomerId(),
            dispatch.providerPaymentMethodId(),
            observation.invoiceId(),
            observation.paymentIntentId(),
            observation.amount(),
            observation.currency(),
            creation.planQuote().digest(),
            observation.providerPriceId(),
            observation.providerQuantity(),
            policy.version(),
            policy.digest(),
            dispatch.expectedBinding(providerId).livemode(),
            now,
            observation.expiresAt());
    dsl.execute(
        "INSERT INTO subscription_provider_history (provider_subscription_id, subscription_id,"
            + " operation_kind, request_id, provider_operation_id, role, effective_at,"
            + " evidence_digest) VALUES (?, ?, 'SUBSCRIPTION_PROVISIONING', ?, ?, 'canonical',"
            + " ?::timestamptz, ?)",
        providerId,
        creation.subscriptionId(),
        creation.requestId(),
        creation.subscriptionProvisioningRequestId(),
        utc(invoice.capturedAt()),
        invoice.digest());
    dsl.execute(
        "INSERT INTO subscription_first_invoices (subscription_id, creation_request_id, tenant_id,"
            + " account_uuid, payment_instrument_id, instrument_version, provider_subscription_id,"
            + " provider_customer_id, provider_payment_method_id, invoice_id, payment_intent_id,"
            + " amount, currency, quote_digest, provider_price_id, provider_quantity,"
            + " billing_policy_version, billing_policy_digest, livemode, captured_at, expires_at,"
            + " tuple_digest) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
            + " ?::timestamptz, ?::timestamptz, ?)",
        invoice.subscriptionId(),
        invoice.creationRequestId(),
        invoice.tenantId(),
        invoice.ownerAccountId(),
        invoice.paymentInstrumentId(),
        invoice.instrumentVersion(),
        invoice.providerSubscriptionId(),
        invoice.providerCustomerId(),
        invoice.providerPaymentMethodId(),
        invoice.invoiceId(),
        invoice.paymentIntentId(),
        invoice.amount(),
        invoice.currency(),
        invoice.quoteDigest(),
        invoice.providerPriceId(),
        invoice.providerQuantity(),
        invoice.billingPolicyVersion(),
        invoice.billingPolicyDigest(),
        invoice.livemode(),
        utc(invoice.capturedAt()),
        utc(invoice.expiresAt()),
        invoice.digest());
    if (dsl.execute(
            "UPDATE subscription SET provider_subscription_id = ?, row_version = row_version + 1"
                + " WHERE subscription_id = ? AND row_version = ? AND provider_subscription_id IS"
                + " NULL AND status = 'provisioning' AND superseded_at IS NULL",
            providerId,
            creation.subscriptionId(),
            current.rowVersion())
        != 1) throw awaitingPaymentRefused();
    // The invoice INSERT can wait on signed intake's intent lock. Use the database clock
    // at the final work transition, not the earlier pre-insert freshness sample.
    Instant observationDeadline =
        earlier(
            observation.expiresAt(),
            observation
                .readStartedAt()
                .plus(FIRST_INVOICE_OBSERVATION_FRESHNESS)
                .truncatedTo(ChronoUnit.MICROS));
    if (dsl.execute(
            "UPDATE subscription_provisioning_work SET phase = 'AWAITING_PAYMENT', row_version ="
                + " row_version + 1 WHERE request_id = ? AND phase = 'CLAIMED' AND last_attempt_id"
                + " = ? AND clock_timestamp() < ?::timestamptz",
            creation.requestId(),
            claim.attemptId(),
            utc(earlier(claim.expiresAt(), observationDeadline)))
        != 1) throw awaitingPaymentRefused();
    return Objects.requireNonNull(find(invoice.subscriptionId()));
  }

  /**
   * Projects a retained invoice as payable only before its original expiry and with the same
   * reserved wallet and commercial policy fences as confirmation.
   */
  public AccountHostingFirstInvoicePayment findPayableAwaitingPayment(ProvisioningClaim claim) {
    var retained = findAwaitingPayment(claim);
    if (retained == null) return null;
    // The retained-claim read holds the subscription binding. Use the same
    // confirmation lock as signed success retention before projecting payable.
    var confirmation =
        dsl.fetchOne(
            "SELECT request_id FROM subscription_first_invoice_confirmations WHERE subscription_id"
                + " = ? FOR UPDATE",
            retained.subscriptionId());
    if (confirmation != null && retainedSuccess(retained.subscriptionId()).isPresent())
      throw awaitingPaymentRefused();
    if (!isCurrentReservedInstrument(retained)) throw awaitingPaymentRefused();
    try {
      policies.requireUnchanged(retained, claim.creation().planQuote());
    } catch (AccountHostingBillingPolicyRepository.CurrentPolicyRefused refused) {
      throw awaitingPaymentRefused();
    }
    if (!databaseWallTime().isBefore(retained.expiresAt())) throw awaitingPaymentRefused();
    return retained;
  }

  /**
   * Read-only recovery of the exact invoice retained by this original provisioning claim. A
   * committed AWAITING_PAYMENT work row cannot be claimed or dispatched again; recovery only
   * returns its immutable invoice after rechecking the original claim, dispatch, owner and
   * reservation fences and provider history.
   */
  public AccountHostingFirstInvoicePayment findAwaitingPayment(ProvisioningClaim claim) {
    return validateAwaitingPayment(claim, null);
  }

  // Only lifecycle's WAITING-only replay may supply its separately locked pending fence.
  AccountHostingFirstInvoicePayment findAwaitingPaymentForLifecycleReplay(
      ProvisioningClaim claim, AccountSubscriptionCurrentRecord current) {
    Objects.requireNonNull(current, "Locked lifecycle replay fence is required");
    if (current.rowVersion() != Math.addExact(claim.subscriptionRowVersion(), 2L))
      throw awaitingPaymentRefused();
    return validateAwaitingPayment(claim, current);
  }

  private AccountHostingFirstInvoicePayment validateAwaitingPayment(
      ProvisioningClaim claim, AccountSubscriptionCurrentRecord lockedLifecycleReplay) {
    transaction();
    Objects.requireNonNull(claim, "Original retained provisioning claim is required");
    var creation = claim.creation();
    var invoice = find(creation.subscriptionId());
    if (invoice == null) return null;
    if (!creation.equals(intents.findCreation(creation.requestId()).orElse(null)))
      throw awaitingPaymentRefused();

    Record attempt =
        dsl.fetchOne(
            "SELECT * FROM subscription_provisioning_attempts WHERE attempt_id = ?",
            claim.attemptId());
    if (attempt == null
        || !creation.requestId().equals(attempt.get("request_id", UUID.class))
        || !creation.subscriptionId().equals(attempt.get("subscription_id", UUID.class))
        || claim.attemptNumber() != attempt.get("attempt_number", Integer.class)
        || claim.subscriptionRowVersion() != attempt.get("claimed_row_version", Long.class)
        || claim.subscriptionRowVersion() - 1L != attempt.get("expected_row_version", Long.class)
        || !claim.claimedAt().equals(instant(attempt, "claimed_at"))
        || !claim.expiresAt().equals(instant(attempt, "expires_at")))
      throw awaitingPaymentRefused();

    var current =
        lockedLifecycleReplay != null
            ? lockedLifecycleReplay
            : intents.lockForLifecycle(
                creation.requestId(), Math.addExact(claim.subscriptionRowVersion(), 1L));
    if (!"provisioning".equals(current.status())
        || current.supersededAt() != null
        || !creation.subscriptionId().equals(current.subscriptionId())
        || !creation.requestId().equals(current.creationRequestId())
        || !invoice.providerSubscriptionId().equals(current.providerSubscriptionId())
        || !invoice.subscriptionId().equals(creation.subscriptionId())
        || !invoice.creationRequestId().equals(creation.requestId())
        || !invoice.tenantId().equals(creation.tenantId())
        || !invoice.ownerAccountId().equals(creation.owner().accountUuid())
        || !invoice.paymentInstrumentId().equals(creation.paymentInstrumentId())
        || invoice.instrumentVersion() != creation.reservedInstrumentVersion()
        || !invoice.providerCustomerId().equals(creation.providerCustomerId())
        || !invoice.quoteDigest().equals(creation.planQuote().digest())
        || !invoice.providerPriceId().equals(creation.planQuote().providerPriceId())
        || invoice.providerQuantity() != creation.planQuote().providerQuantity())
      throw awaitingPaymentRefused();

    Record work =
        dsl.fetchOne(
            "SELECT * FROM subscription_provisioning_work WHERE request_id = ?",
            creation.requestId());
    if (work == null
        || !creation.subscriptionId().equals(work.get("subscription_id", UUID.class))
        || !"AWAITING_PAYMENT".equals(work.get("phase", String.class))
        || !claim.attemptId().equals(work.get("last_attempt_id", UUID.class))
        || claim.subscriptionRowVersion() != work.get("subscription_row_version", Long.class))
      throw awaitingPaymentRefused();

    Record dispatch =
        dsl.fetchOne(
            "SELECT * FROM subscription_provider_dispatch_claim WHERE creation_request_id = ?",
            creation.requestId());
    if (dispatch == null
        || !creation.subscriptionId().equals(dispatch.get("subscription_id", UUID.class))
        || !creation
            .subscriptionProvisioningRequestId()
            .equals(dispatch.get("provider_operation_id", UUID.class)))
      throw awaitingPaymentRefused();

    Record history =
        dsl.fetchOne(
            "SELECT * FROM subscription_provider_history WHERE provider_subscription_id = ?",
            invoice.providerSubscriptionId());
    if (history == null
        || !creation.subscriptionId().equals(history.get("subscription_id", UUID.class))
        || !"SUBSCRIPTION_PROVISIONING".equals(history.get("operation_kind", String.class))
        || !creation.requestId().equals(history.get("request_id", UUID.class))
        || !creation
            .subscriptionProvisioningRequestId()
            .equals(history.get("provider_operation_id", UUID.class))
        || !"canonical".equals(history.get("role", String.class))
        || !invoice.digest().equals(history.get("evidence_digest", String.class)))
      throw awaitingPaymentRefused();
    return invoice;
  }

  public AccountHostingFirstInvoicePayment requireOwner(UUID subscriptionId, UUID actor) {
    var owner = readOwnerInvoice(subscriptionId, actor);
    if (owner == null) throw refused();
    intents.lockForLifecycle(owner.invoice().creationRequestId(), owner.rowVersion());
    return owner.invoice();
  }

  /** Advisory only: fresh proof must revalidate after taking the exact lifecycle binding. */
  public ReauthenticationOwnerBinding readReauthenticationOwnerBinding(
      UUID subscriptionId, UUID actor) {
    var owner = readOwnerInvoice(subscriptionId, actor);
    if (owner == null) throw refused();
    return checkoutBinding(
        owner,
        intents.observeCheckoutBinding(owner.invoice().creationRequestId(), owner.rowVersion()));
  }

  public record ReauthenticationOwnerBinding(
      AccountHostingFirstInvoicePayment invoice,
      long rowVersion,
      AccountSubscriptionCreateRequest.OwnerFence owner,
      long instrumentVersion,
      AccountPaymentInstrumentRecord.State instrumentState) {}

  private record OwnerInvoice(AccountHostingFirstInvoicePayment invoice, long rowVersion) {}

  private static ReauthenticationOwnerBinding checkoutBinding(
      OwnerInvoice observed, AccountSubscriptionIntentRepository.CheckoutBinding binding) {
    return new ReauthenticationOwnerBinding(
        observed.invoice(),
        observed.rowVersion(),
        binding.subscription().owner(),
        binding.instrumentVersion(),
        binding.instrumentState());
  }

  private OwnerInvoice readOwnerInvoice(UUID subscriptionId, UUID actor) {
    transaction();
    var invoice = find(subscriptionId);
    if (invoice == null) return null;
    var row =
        dsl.fetchOne(
            "SELECT row_version FROM subscription WHERE subscription_id = ? AND account_uuid = ?"
                + " AND superseded_at IS NULL",
            subscriptionId,
            actor);
    if (!invoice.ownerAccountId().equals(actor) || row == null) return null;
    return new OwnerInvoice(invoice, row.get("row_version", Long.class));
  }

  /** Rechecks a fresh billing reauthentication against the exact payable original checkout. */
  public void requireReauthenticationEligible(ReauthenticationOwnerBinding observed, UUID actor) {
    transaction();
    Objects.requireNonNull(observed);
    var owner = readOwnerInvoice(observed.invoice().subscriptionId(), actor);
    if (owner == null
        || owner.rowVersion() != observed.rowVersion()
        || !owner.invoice().equals(observed.invoice())) {
      throw new FreshReauthenticationInvoiceBusy();
    }
    AccountSubscriptionIntentRepository.CheckoutBinding locked;
    try {
      locked =
          intents.lockForFreshCheckoutProof(
              owner.invoice().creationRequestId(), owner.rowVersion());
    } catch (AccountSubscriptionIntentRepository.FenceRejectedException changed) {
      throw new FreshReauthenticationInvoiceBusy();
    }
    if (!checkoutBinding(owner, locked).equals(observed)) {
      throw new FreshReauthenticationInvoiceBusy();
    }
    var retained = owner.invoice();
    // Owner binding already locks the subscription, fencing a first confirmation insert.
    // An existing confirmation uses the same row lock as signed-success retention.
    var confirmation =
        dsl.fetchOne(
            "SELECT request_id FROM subscription_first_invoice_confirmations WHERE subscription_id"
                + " = ? FOR UPDATE",
            retained.subscriptionId());
    // Read success only after acquiring its writer's lock. Under READ COMMITTED this
    // subsequent statement can see the success committed by a writer we waited for.
    if (confirmation != null && retainedSuccess(retained.subscriptionId()).isPresent())
      throw new SignedSuccessAlreadyRetained();
    requireCurrentReservedInstrument(retained);
    requireCurrentCheckoutPolicy(retained);
    Record row =
        dsl.fetchOne(AWAITING_PAYMENT_SQL, retained.subscriptionId(), retained.creationRequestId());
    if (row == null
        || !"provisioning".equals(row.get("status", String.class))
        || !"AWAITING_PAYMENT".equals(row.get("phase", String.class))
        || !retained
            .providerSubscriptionId()
            .equals(row.get("provider_subscription_id", String.class))) throw refused();
    Boolean intentLocked =
        dsl.fetchSingle(
                "SELECT account_try_lock_first_invoice_intent(?, ?)",
                retained.paymentIntentId(),
                retained.livemode())
            .get(0, Boolean.class);
    if (Boolean.FALSE.equals(intentLocked)) throw new FreshReauthenticationInvoiceBusy();
    if (!Boolean.TRUE.equals(intentLocked)) throw refused();
    // The volatile veto still reads after the exact lock is held by this transaction.
    requireNoRetainedSignedSuccess(retained);
    requireBillingInvoiceUnexpired(retained);
  }

  /** Checks the original invoice deadline while the authenticated owner transaction is held. */
  public void requireBillingInvoiceUnexpired(AccountHostingFirstInvoicePayment invoice) {
    transaction();
    if (!databaseWallTime().isBefore(invoice.expiresAt())) {
      throw new BillingTimeExpired();
    }
  }

  public long ownerRowVersion(UUID subscriptionId, UUID actor) {
    requireOwner(subscriptionId, actor);
    return Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT row_version FROM subscription WHERE subscription_id = ? AND superseded_at"
                    + " IS NULL",
                subscriptionId))
        .get("row_version", Long.class);
  }

  public boolean hasCanceledCheckout(AccountHostingFirstInvoicePayment invoice) {
    transaction();
    return dsl.fetchOne(
            "SELECT 1 FROM subscription WHERE subscription_id = ?"
                + " AND account_uuid = ? AND status = 'canceled' AND superseded_at IS NULL",
            invoice.subscriptionId(),
            invoice.ownerAccountId())
        != null;
  }

  public boolean hasRetainedLatePaidConflict(
      AccountHostingFirstInvoicePayment invoice, UUID confirmationRequestId) {
    transaction();
    return new AccountHostingFirstInvoicePaymentConflictRepository(dsl)
        .hasOwnerConflict(invoice, confirmationRequestId);
  }

  /** Read-only owner view of an exact retained operator obligation, not inbox intake alone. */
  public boolean hasRetainedUnconsentedPaidOwnerConflict(
      AccountHostingFirstInvoicePayment invoice) {
    transaction();
    return dsl.fetchOne(
            """
            SELECT 1 FROM subscription_first_invoice_unconsented_paid_events obligation
            JOIN subscription s ON s.subscription_id = obligation.subscription_id
            JOIN stripe_event_inbox inbox ON inbox.provider_event_id = obligation.provider_event_id
              AND inbox.payload_sha256 = obligation.event_payload_digest
            WHERE s.subscription_id = ? AND s.account_uuid = ? AND s.superseded_at IS NULL
              AND s.status <> 'canceled'
              AND obligation.creation_request_id = ? AND obligation.tuple_digest = ?
              AND inbox.event_type = 'payment_intent.succeeded'
            LIMIT 1
            """,
            invoice.subscriptionId(),
            invoice.ownerAccountId(),
            invoice.creationRequestId(),
            invoice.digest())
        != null;
  }

  public UUID confirmationRequestId(UUID subscriptionId) {
    transaction();
    Record row =
        dsl.fetchOne(
            "SELECT request_id FROM subscription_first_invoice_confirmations WHERE subscription_id"
                + " = ?",
            subscriptionId);
    return row == null ? null : row.get("request_id", UUID.class);
  }

  /** Observational recovery identity only; never restores consent, proof or command permission. */
  public UUID preRowOriginalRequestId(UUID subscriptionId, UUID actor) {
    transaction();
    var invoice = requireOwner(subscriptionId, actor);
    // Existing confirmations own their scoped recovery, including historical rows without a fence.
    if (confirmationRequestId(subscriptionId) != null) return null;
    Record fence = operationFence(subscriptionId, true);
    if (authorizationVersion(subscriptionId) != 0L
        || dsl.fetchOne(
                "SELECT 1 FROM subscription_first_invoice_dispatches WHERE subscription_id = ?"
                    + " LIMIT 1",
                subscriptionId)
            != null
        || dsl.fetchOne(
                "SELECT 1 FROM subscription_first_invoice_command_claims WHERE subscription_id = ?"
                    + " LIMIT 1",
                subscriptionId)
            != null) throw refused();
    if (fence == null) return null;
    long rowVersion = ownerRowVersion(subscriptionId, actor);
    UUID originalRequestId = fence.get("request_id", UUID.class);
    OffsetDateTime fenceExpiry = fence.get("invoice_expires_at", OffsetDateTime.class);
    AccountBillingCustomerRecord.requireUuid(originalRequestId);
    if (!subscriptionId.equals(fence.get("subscription_id", UUID.class))
        || !actor.equals(fence.get("account_uuid", UUID.class))
        || !invoice.digest().equals(fence.get("tuple_digest", String.class))
        || !Long.valueOf(rowVersion).equals(fence.get("expected_row_version", Long.class))
        || fenceExpiry == null
        || !invoice.expiresAt().equals(fenceExpiry.toInstant())) throw refused();
    requireAwaitingPayment(invoice, rowVersion);
    // Expired invoices may still be inspected; mutation owners independently enforce expiry.
    return originalRequestId;
  }

  public long authorizationVersion(UUID subscriptionId) {
    transaction();
    return Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT COALESCE(MAX(authorization_version), 0) AS version FROM"
                    + " subscription_first_invoice_authorizations WHERE subscription_id = ?",
                subscriptionId))
        .get("version", Long.class);
  }

  /**
   * Stores the original reauthentication as a durable, exact operation fence, or validates a
   * separately bound renewal attempt against that fence or an already retained confirmation. The
   * caller holds the current authenticated Account and exact reauthentication evidence locks.
   */
  public void bindReauthenticationContext(
      UUID actor,
      UUID subscriptionId,
      AccountRecentReauthenticationEvidence.BillingContext context,
      AccountRecentReauthenticationEvidence evidence) {
    transaction();
    Objects.requireNonNull(context);
    Objects.requireNonNull(evidence);
    // Exact evidence replay skips new-proof eligibility, so this may be its first wallet lock.
    var owner = readOwnerInvoice(subscriptionId, actor);
    if (owner == null) throw refused();
    var invoice = owner.invoice();
    intents.lockForFreshCheckoutProof(invoice.creationRequestId(), owner.rowVersion());
    requireCurrentCheckoutPolicy(invoice);
    requireAwaitingPayment(invoice, context.expectedRowVersion());
    requireContext(invoice, actor, context, evidence);
    long currentAuthorizationVersion = authorizationVersion(subscriptionId);
    Record original =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE subscription_id = ? FOR"
                + " UPDATE",
            subscriptionId);
    Record fence = operationFence(subscriptionId, true);
    // A binding must retain proof issued before the original expiry, even if the database
    // clock moved backwards since issuing it.
    if (!evidence.issuedAt().isBefore(invoice.expiresAt())) throw refused();
    requireBillingInvoiceUnexpired(invoice);
    if (context.authorizationPurpose() == BillingAuthorizationPurpose.INITIAL_CONFIRMATION) {
      if (context.expectedAuthorizationVersion() != 0L) throw refused();
      if (fence == null) {
        if (original != null || currentAuthorizationVersion != 0L) throw refused();
        requireNoRetainedSignedSuccess(invoice);
        dsl.execute(
            "INSERT INTO subscription_first_invoice_operation_fences (subscription_id, request_id,"
                + " account_uuid, tuple_digest, expected_row_version, invoice_expires_at,"
                + " reauthentication_evidence_id, binding_digest) VALUES (?, ?, ?, ?, ?,"
                + " ?::timestamptz, ?, ?)",
            subscriptionId,
            context.originalRequestId(),
            actor,
            invoice.digest(),
            context.expectedRowVersion(),
            utc(context.invoiceExpiresAt()),
            evidence.evidenceId(),
            context.digest());
        fence = operationFence(subscriptionId, true);
      }
      requireFenceMatches(fence, invoice, actor, context, evidence.evidenceId());
      return;
    }

    if (context.authorizationPurpose() == BillingAuthorizationPurpose.PRE_ROW_RENEWAL) {
      requireFenceMatches(fence, invoice, actor, context, null);
      if (context.expectedAuthorizationVersion() != 0L) throw refused();
      if (original == null) {
        if (currentAuthorizationVersion != 0L
            || dsl.fetchOne(
                    "SELECT 1 FROM subscription_first_invoice_dispatches WHERE subscription_id = ?"
                        + " LIMIT 1",
                    subscriptionId)
                != null
            || dsl.fetchOne(
                    "SELECT 1 FROM subscription_first_invoice_command_claims WHERE subscription_id"
                        + " = ? LIMIT 1",
                    subscriptionId)
                != null) throw refused();
      } else {
        Record winner = authorization(context.authorizationRequestId());
        if (!context.originalRequestId().equals(original.get("request_id", UUID.class))
            || winner == null
            || winner.get("authorization_version", Long.class) != 1L
            || !evidence
                .evidenceId()
                .equals(winner.get("reauthentication_evidence_id", UUID.class))) throw refused();
      }
      return;
    }
    if (original == null
        || !context.originalRequestId().equals(original.get("request_id", UUID.class))
        || !context.tupleDigest().equals(original.get("tuple_digest", String.class))
        || context.expectedRowVersion() != original.get("expected_row_version", Long.class)
        || !actor.equals(original.get("account_uuid", UUID.class))) throw refused();
    requireFenceMatches(fence, invoice, actor, context, null);
    Record priorAttempt = authorization(context.authorizationRequestId());
    if (priorAttempt != null) {
      if (priorAttempt.get("authorization_version", Long.class)
              != context.expectedAuthorizationVersion() + 1L
          || !evidence
              .evidenceId()
              .equals(priorAttempt.get("reauthentication_evidence_id", UUID.class)))
        throw refused();
    } else if (currentAuthorizationVersion != context.expectedAuthorizationVersion()) {
      throw refused();
    }
  }

  public boolean hasCompleted(UUID subscriptionId) {
    transaction();
    Record row =
        dsl.fetchOne(
            "SELECT lifecycle_request_id FROM subscription_first_invoice_completions WHERE"
                + " subscription_id = ?",
            subscriptionId);
    return row != null && completed(subscriptionId, row.get("lifecycle_request_id", UUID.class));
  }

  /** Reads cancellation following the exact paid failure while the current owner fence is held. */
  public boolean hasCommittedCancellationForPaidFailure(
      AccountHostingFirstInvoicePayment invoice, UUID failedRequestId) {
    return cancellationResolutionExists(invoice, failedRequestId, true);
  }

  /** Replays the exact settled provider operation even after its subscription is replaced. */
  public boolean hasRetainedCancellationForPaidFailure(
      AccountHostingFirstInvoicePayment invoice, UUID failedRequestId) {
    return cancellationResolutionExists(invoice, failedRequestId, false);
  }

  private boolean cancellationResolutionExists(
      AccountHostingFirstInvoicePayment invoice, UUID failedRequestId, boolean requireCurrent) {
    transaction();
    return dsl.fetchOne(
            """
            SELECT 1 FROM subscription_lifecycle_terminal_resolutions resolution
            JOIN subscription s ON s.subscription_id = resolution.subscription_id
               AND s.creation_request_id = resolution.creation_request_id
            JOIN subscription_lifecycle_receipts receipt
              ON receipt.request_id = resolution.resolution_request_id
             AND receipt.subscription_id = resolution.subscription_id
             AND receipt.receipt_digest = resolution.receipt_digest
             AND receipt.subscription_row_version = resolution.result_row_version
            JOIN subscription_first_invoices invoice
              ON invoice.subscription_id = resolution.subscription_id
             AND invoice.creation_request_id = resolution.creation_request_id
             AND invoice.tenant_id = resolution.tenant_id
            JOIN subscription_lifecycle_operations failed
              ON failed.request_id = resolution.failed_request_id
             AND failed.subscription_id = invoice.subscription_id
             AND failed.creation_request_id = invoice.creation_request_id
             AND failed.provider_subscription_id = invoice.provider_subscription_id
             AND failed.provisioning_attempt_id IS NULL
            JOIN subscription_first_invoice_confirmations confirmation
              ON confirmation.lifecycle_request_id = failed.request_id
             AND confirmation.subscription_id = invoice.subscription_id
             AND confirmation.expected_row_version = failed.expected_row_version
             AND confirmation.tuple_digest = invoice.tuple_digest
            JOIN subscription_first_invoice_success_evidence success
              ON (success.request_id, success.subscription_id, success.tuple_digest) =
                 (confirmation.request_id, confirmation.subscription_id, confirmation.tuple_digest)
            WHERE resolution.failed_request_id = ? AND resolution.subscription_id = ?
              AND resolution.creation_request_id = ? AND resolution.tenant_id = ?
              AND resolution.state = 'COMMITTED' AND receipt.status = 'canceled'
              AND s.account_uuid = ?
              AND (NOT ? OR (s.superseded_at IS NULL AND s.status = 'canceled'
                  AND s.current_receipt_request_id = resolution.resolution_request_id
                  AND s.terminal_resolution_id IS NOT NULL))
            """,
            failedRequestId,
            invoice.subscriptionId(),
            invoice.creationRequestId(),
            invoice.tenantId(),
            invoice.ownerAccountId(),
            requireCurrent)
        != null;
  }

  /** Durable payment evidence for the original confirmation and its exact lifecycle operation. */
  public Optional<RetainedSuccess> retainedSuccess(UUID subscriptionId) {
    transaction();
    Record row =
        dsl.fetchOne(
            """
            SELECT c.request_id, c.lifecycle_request_id, o.state, o.failure_reason
            FROM subscription_first_invoice_confirmations c
            JOIN subscription_first_invoice_success_evidence e
              ON e.request_id = c.request_id AND e.subscription_id = c.subscription_id
              AND e.tuple_digest = c.tuple_digest
            JOIN subscription_first_invoices i
              ON i.subscription_id = c.subscription_id AND i.tuple_digest = c.tuple_digest
            LEFT JOIN subscription_lifecycle_operations o
              ON o.request_id = c.lifecycle_request_id AND o.subscription_id = c.subscription_id
              AND o.creation_request_id = i.creation_request_id
              AND o.provider_subscription_id = i.provider_subscription_id
              AND o.expected_row_version = c.expected_row_version
              AND o.provisioning_attempt_id IS NULL
            WHERE c.subscription_id = ?
            """,
            subscriptionId);
    if (row == null) return Optional.empty();
    return Optional.of(
        new RetainedSuccess(
            row.get("request_id", UUID.class),
            row.get("lifecycle_request_id", UUID.class),
            "BILLING_RECONCILIATION_TERMINAL_FAILURE".equals(row.get("state", String.class)),
            row.get("failure_reason", String.class)));
  }

  public record RetainedSuccess(
      UUID requestId, UUID lifecycleRequestId, boolean terminalFailure, String failureReason) {}

  /**
   * First dispatch permission is durable consent plus real purpose-bound consumed reauthentication.
   */
  public ConfirmationDispatch prepareConfirmation(
      UUID actor,
      UUID requestId,
      UUID subscriptionId,
      long expectedVersion,
      String acceptedTupleDigest,
      AccountRecentReauthenticationEvidence reauthentication) {
    transaction();
    AccountBillingCustomerRecord.requireUuid(requestId);
    var invoice = requireOwner(subscriptionId, actor);
    requireCheckoutCurrentForConsent(invoice);
    requireAwaitingPayment(invoice, expectedVersion);
    if (!invoice.digest().equals(acceptedTupleDigest)
        || !AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(reauthentication.purpose())
        || !requestId.equals(reauthentication.creationOperationId())
        || !actor.equals(reauthentication.accountId())) throw refused();
    Record fence = operationFence(subscriptionId, true);
    Record existing =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE subscription_id = ? FOR"
                + " UPDATE",
            subscriptionId);
    if (existing != null) {
      if (!requestId.equals(existing.get("request_id", UUID.class))
          || !acceptedTupleDigest.equals(existing.get("tuple_digest", String.class))
          || !reauthentication
              .evidenceId()
              .equals(existing.get("reauthentication_evidence_id", UUID.class))
          || expectedVersion != existing.get("expected_row_version", Long.class)) throw refused();
      return authorizedDispatch(existing, authorization(requestId), invoice, null, false);
    }
    var context = reauthentication.billingContext();
    if (context == null
        || context.authorizationPurpose() != BillingAuthorizationPurpose.INITIAL_CONFIRMATION
        || !requestId.equals(context.originalRequestId())
        || context.expectedAuthorizationVersion() != 0L
        || context.expectedRowVersion() != expectedVersion
        || !context.tupleDigest().equals(acceptedTupleDigest)) throw refused();
    requireContext(invoice, actor, context, reauthentication);
    requireFenceMatches(fence, invoice, actor, context, reauthentication.evidenceId());
    if (authorizationVersion(subscriptionId) != 0L) throw refused();
    requireCurrentReservedInstrument(invoice);
    intents.lockForLifecycle(invoice.creationRequestId(), expectedVersion);
    requireNoRetainedSignedSuccess(invoice);
    Instant validUntil =
        earlier(
            invoice.expiresAt(),
            reauthentication
                .issuedAt()
                .plusSeconds(
                    reauthentication.recentAgeSeconds() - reauthentication.maxClockSkewSeconds()));
    Instant consentedAt = currentConsentTime(reauthentication.issuedAt(), validUntil);
    dsl.execute(
        "INSERT INTO subscription_first_invoice_confirmations (request_id, subscription_id,"
            + " account_uuid, tuple_digest, expected_row_version, reauthentication_evidence_id,"
            + " provider_idempotency_id, lifecycle_request_id, audit_event_id, consented_at,"
            + " valid_until) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz)",
        requestId,
        subscriptionId,
        actor,
        invoice.digest(),
        expectedVersion,
        reauthentication.evidenceId(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        utc(consentedAt),
        utc(validUntil));
    dsl.execute(
        "INSERT INTO subscription_first_invoice_dispatches (request_id, subscription_id,"
            + " authorized_at) VALUES (?, ?, ?::timestamptz)",
        requestId,
        subscriptionId,
        utc(consentedAt));
    Record original =
        Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT * FROM subscription_first_invoice_confirmations WHERE request_id = ?",
                requestId));
    retainAuthorization(original, invoice, requestId, 1, reauthentication, consentedAt, validUntil);
    return authorizedDispatch(original, authorization(requestId), invoice, null, true);
  }

  /** Fresh consent renews only authorization. It never replaces the immutable payment operation. */
  public ConfirmationDispatch renewAuthorization(
      UUID actor,
      UUID requestId,
      UUID authorizationRequestId,
      UUID subscriptionId,
      long expectedVersion,
      long expectedAuthorizationVersion,
      String acceptedTupleDigest,
      AccountRecentReauthenticationEvidence reauthentication) {
    transaction();
    AccountBillingCustomerRecord.requireUuid(requestId);
    AccountBillingCustomerRecord.requireUuid(authorizationRequestId);
    var invoice = requireOwner(subscriptionId, actor);
    requireCheckoutCurrentForConsent(invoice);
    requireAwaitingPayment(invoice, expectedVersion);
    Record fence = operationFence(subscriptionId, true);
    Record original =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE subscription_id = ? FOR"
                + " UPDATE",
            subscriptionId);
    if ((original == null && expectedAuthorizationVersion > 0L)
        || requestId.equals(authorizationRequestId)
        || !invoice.digest().equals(acceptedTupleDigest)
        || !actor.equals(reauthentication.accountId())
        || !AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(reauthentication.purpose())
        || !authorizationRequestId.equals(reauthentication.creationOperationId())) throw refused();
    Record existing = authorization(authorizationRequestId);
    if (existing != null) {
      if (!requestId.equals(existing.get("request_id", UUID.class))
          || !subscriptionId.equals(existing.get("subscription_id", UUID.class))
          || !reauthentication
              .evidenceId()
              .equals(existing.get("reauthentication_evidence_id", UUID.class))
          || existing.get("authorization_version", Long.class) != expectedAuthorizationVersion + 1)
        throw refused();
      if (original == null
          || !requestId.equals(original.get("request_id", UUID.class))
          || !acceptedTupleDigest.equals(original.get("tuple_digest", String.class))
          || expectedVersion != original.get("expected_row_version", Long.class)) throw refused();
      var context = reauthentication.billingContext();
      if (context == null) throw refused();
      requireContext(invoice, actor, context, reauthentication);
      if (!requestId.equals(context.originalRequestId())
          || !authorizationRequestId.equals(context.authorizationRequestId())
          || context.expectedAuthorizationVersion() != expectedAuthorizationVersion
          || context.expectedRowVersion() != expectedVersion
          || !context.tupleDigest().equals(acceptedTupleDigest)
          || (expectedAuthorizationVersion == 0L
              && context.authorizationPurpose() != BillingAuthorizationPurpose.PRE_ROW_RENEWAL)
          || (expectedAuthorizationVersion > 0L
              && context.authorizationPurpose() != BillingAuthorizationPurpose.FOLLOWUP_RENEWAL))
        throw refused();
      requireFenceMatches(fence, invoice, actor, context, null);
      return authorizedDispatch(original, existing, invoice, null, false);
    }
    if (expectedAuthorizationVersion < 0L
        || authorizationVersion(subscriptionId) != expectedAuthorizationVersion) throw refused();
    var context = reauthentication.billingContext();
    if (context == null) throw refused();
    requireContext(invoice, actor, context, reauthentication);
    if (!requestId.equals(context.originalRequestId())
        || !authorizationRequestId.equals(context.authorizationRequestId())
        || context.expectedAuthorizationVersion() != expectedAuthorizationVersion
        || context.expectedRowVersion() != expectedVersion
        || !context.tupleDigest().equals(acceptedTupleDigest)) throw refused();
    requireCurrentReservedInstrument(invoice);
    requireNoRetainedSignedSuccess(invoice);
    Instant validUntil =
        earlier(
            invoice.expiresAt(),
            reauthentication
                .issuedAt()
                .plusSeconds(
                    reauthentication.recentAgeSeconds() - reauthentication.maxClockSkewSeconds()));
    Instant consentedAt = currentConsentTime(reauthentication.issuedAt(), validUntil);

    if (original == null) {
      if (expectedAuthorizationVersion != 0L
          || context.authorizationPurpose() != BillingAuthorizationPurpose.PRE_ROW_RENEWAL) {
        throw refused();
      }
      requireFenceMatches(fence, invoice, actor, context, null);
      dsl.execute(
          "INSERT INTO subscription_first_invoice_confirmations (request_id, subscription_id,"
              + " account_uuid, tuple_digest, expected_row_version, reauthentication_evidence_id,"
              + " provider_idempotency_id, lifecycle_request_id, audit_event_id, consented_at,"
              + " valid_until) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz)",
          requestId,
          subscriptionId,
          actor,
          invoice.digest(),
          expectedVersion,
          reauthentication.evidenceId(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          utc(consentedAt),
          utc(validUntil));
      dsl.execute(
          "INSERT INTO subscription_first_invoice_dispatches (request_id, subscription_id,"
              + " authorized_at) VALUES (?, ?, ?::timestamptz)",
          requestId,
          subscriptionId,
          utc(consentedAt));
      original =
          Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT * FROM subscription_first_invoice_confirmations WHERE request_id = ?",
                  requestId));
    } else {
      if (!requestId.equals(original.get("request_id", UUID.class))
          || !acceptedTupleDigest.equals(original.get("tuple_digest", String.class))
          || expectedVersion != original.get("expected_row_version", Long.class)
          || !actor.equals(original.get("account_uuid", UUID.class))
          || expectedAuthorizationVersion < 1L
          || context.authorizationPurpose() != BillingAuthorizationPurpose.FOLLOWUP_RENEWAL)
        throw refused();
      requireFenceMatches(fence, invoice, actor, context, null);
    }
    retainAuthorization(
        original,
        invoice,
        authorizationRequestId,
        Math.addExact(expectedAuthorizationVersion, 1),
        reauthentication,
        consentedAt,
        validUntil);
    return authorizedDispatch(original, authorization(authorizationRequestId), invoice, null, true);
  }

  private Record authorization(UUID authorizationRequestId) {
    return dsl.fetchOne(
        "SELECT * FROM subscription_first_invoice_authorizations WHERE authorization_request_id ="
            + " ?",
        authorizationRequestId);
  }

  private Record operationFence(UUID subscriptionId, boolean lock) {
    return dsl.fetchOne(
        "SELECT * FROM subscription_first_invoice_operation_fences WHERE subscription_id = ?"
            + (lock ? " FOR UPDATE" : ""),
        subscriptionId);
  }

  private static void requireContext(
      AccountHostingFirstInvoicePayment invoice,
      UUID actor,
      AccountRecentReauthenticationEvidence.BillingContext context,
      AccountRecentReauthenticationEvidence evidence) {
    if (!actor.equals(context.accountId())
        || !invoice.subscriptionId().equals(context.subscriptionId())
        || !invoice.digest().equals(context.tupleDigest())
        || !invoice.expiresAt().equals(context.invoiceExpiresAt())
        || !AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(evidence.purpose())
        || !context.authorizationRequestId().equals(evidence.creationOperationId())
        || !context.equals(evidence.billingContext())) throw refused();
  }

  private static void requireFenceMatches(
      Record fence,
      AccountHostingFirstInvoicePayment invoice,
      UUID actor,
      AccountRecentReauthenticationEvidence.BillingContext context,
      UUID expectedEvidenceId) {
    if (fence == null
        || !invoice.subscriptionId().equals(fence.get("subscription_id", UUID.class))
        || !context.originalRequestId().equals(fence.get("request_id", UUID.class))
        || !actor.equals(fence.get("account_uuid", UUID.class))
        || !invoice.digest().equals(fence.get("tuple_digest", String.class))
        || context.expectedRowVersion() != fence.get("expected_row_version", Long.class)
        || !context.invoiceExpiresAt().equals(instant(fence, "invoice_expires_at"))
        || (expectedEvidenceId != null
            && !context.digest().equals(fence.get("binding_digest", String.class)))
        || (expectedEvidenceId != null
            && !expectedEvidenceId.equals(fence.get("reauthentication_evidence_id", UUID.class))))
      throw refused();
  }

  private void retainAuthorization(
      Record original,
      AccountHostingFirstInvoicePayment invoice,
      UUID authorizationRequestId,
      long version,
      AccountRecentReauthenticationEvidence evidence,
      Instant consentedAt,
      Instant validUntil) {
    dsl.execute(
        "INSERT INTO subscription_first_invoice_authorizations (authorization_request_id,"
            + " request_id, subscription_id, authorization_version, reauthentication_evidence_id,"
            + " consented_at, valid_until) VALUES (?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz)",
        authorizationRequestId,
        original.get("request_id"),
        invoice.subscriptionId(),
        version,
        evidence.evidenceId(),
        utc(consentedAt),
        utc(validUntil));
  }

  private Instant currentConsentTime(Instant issuedAt, Instant validUntil) {
    Instant observed = databaseWallTime();
    if (observed.isBefore(issuedAt)) throw refused();
    if (!observed.isBefore(validUntil)) throw new BillingTimeExpired();
    return observed;
  }

  /** An exact owner billing window elapsed at its authoritative clock. */
  public static final class BillingTimeExpired extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public BillingTimeExpired() {
      super("Exact current first-invoice billing window expired");
    }
  }

  private Instant databaseWallTime() {
    var sampled = dsl.fetchSingle("SELECT clock_timestamp()").get(0, OffsetDateTime.class);
    if (sampled == null) throw refused();
    return sampled.toInstant();
  }

  /** A separate transaction and current owner/policy readback precede any provider confirmation. */
  public ConfirmationDispatch readDispatch(ConfirmationDispatch prepared, UUID actor) {
    var current = requireCurrentDispatch(prepared, actor);
    var provisioningOperationId = current.creation().subscriptionProvisioningRequestId();
    AccountBillingCustomerRecord.requireUuid(provisioningOperationId);
    return authorizedDispatch(
        current.confirmation(),
        current.authorization(),
        current.invoice(),
        provisioningOperationId,
        prepared.takeInitialCommandPermission());
  }

  /**
   * Rechecks a secret-bearing provider handoff under the current Account and owner locks. This path
   * is read-only: it neither consumes the one-shot command permission nor opens a claim.
   */
  public void validateHandoffAuthorization(
      ConfirmationDispatch dispatch, UUID actor, AccountRecentReauthenticationEvidence evidence) {
    Objects.requireNonNull(evidence);
    var current = requireCurrentDispatch(dispatch, actor);
    requireCurrentReservedInstrument(current.invoice());
    var context = evidence.billingContext();
    if (context == null) throw refused();
    requireContext(current.invoice(), actor, context, evidence);
    long expectedAuthorizationVersion = dispatch.authorizationVersion() - 1;
    BillingAuthorizationPurpose expectedPurpose =
        dispatch.authorizationVersion() == 1L
            ? dispatch.requestId().equals(dispatch.authorizationRequestId())
                ? BillingAuthorizationPurpose.INITIAL_CONFIRMATION
                : BillingAuthorizationPurpose.PRE_ROW_RENEWAL
            : BillingAuthorizationPurpose.FOLLOWUP_RENEWAL;
    if (!dispatch.independentlyRead()
        || !dispatch.invoice().equals(current.invoice())
        || !dispatch.requestId().equals(current.confirmation().get("request_id", UUID.class))
        || !dispatch
            .invoice()
            .subscriptionId()
            .equals(current.confirmation().get("subscription_id", UUID.class))
        || dispatch.expectedRowVersion()
            != current.confirmation().get("expected_row_version", Long.class)
        || !dispatch
            .authorizationRequestId()
            .equals(current.authorization().get("authorization_request_id", UUID.class))
        || !dispatch
            .invoice()
            .subscriptionId()
            .equals(current.authorization().get("subscription_id", UUID.class))
        || dispatch.authorizationVersion()
            != current.authorization().get("authorization_version", Long.class)
        || !dispatch
            .reauthenticationEvidenceId()
            .equals(current.authorization().get("reauthentication_evidence_id", UUID.class))
        || !dispatch.validUntil().equals(instant(current.authorization(), "valid_until"))
        || !evidence.evidenceId().equals(dispatch.reauthenticationEvidenceId())
        || !actor.equals(evidence.accountId())
        || !dispatch.requestId().equals(context.originalRequestId())
        || dispatch.expectedRowVersion() != context.expectedRowVersion()
        || !dispatch.authorizationRequestId().equals(context.authorizationRequestId())
        || expectedAuthorizationVersion != context.expectedAuthorizationVersion()
        || context.authorizationPurpose() != expectedPurpose) {
      throw refused();
    }
  }

  /** Final database wall-clock gate after the owner has locked and validated the handoff. */
  public void requireUnexpiredHandoff(ConfirmationDispatch dispatch) {
    transaction();
    if (!databaseWallTime().isBefore(dispatch.validUntil())) throw new HandoffExpired();
  }

  /** The billing clock gate expired, distinct from other owner or handoff refusals. */
  public static final class HandoffExpired extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private HandoffExpired() {
      super("Exact current first-invoice owner/payment evidence refused");
    }
  }

  private CurrentDispatch requireCurrentDispatch(ConfirmationDispatch prepared, UUID actor) {
    transaction();
    UUID requestId = prepared.requestId();
    Record row =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE request_id = ?",
            requestId);
    if (row == null) throw refused();
    var invoice = requireOwner(row.get("subscription_id", UUID.class), actor);
    var creation = requireCurrentCheckoutPolicy(invoice);
    requireAwaitingPayment(invoice, row.get("expected_row_version", Long.class));
    Record authorization = authorization(prepared.authorizationRequestId());
    if (authorization == null) throw refused();
    Instant validUntil = instant(authorization, "valid_until");
    if (!actor.equals(row.get("account_uuid", UUID.class))
        || !requestId.equals(authorization.get("request_id", UUID.class))
        || authorization.get("authorization_version", Long.class)
            != authorizationVersion(invoice.subscriptionId())
        || authorization.get("created_transaction_id", Long.class) == transactionId()
        || !invoice.digest().equals(row.get("tuple_digest", String.class))) throw refused();
    Instant observedAt = now();
    if (!observedAt.isBefore(invoice.expiresAt()) || !observedAt.isBefore(validUntil)) {
      throw new HandoffExpired();
    }
    return new CurrentDispatch(row, authorization, invoice, creation);
  }

  /**
   * Commits before provider POST. Any lost response, including a crash after this claim, fences all
   * later POSTs permanently; provider observation/signed completion must resolve that outcome.
   */
  public CommandClaim claimCommand(
      ConfirmationDispatch dispatch,
      UUID actor,
      Duration transportBudget,
      Instant bearerExpiresAt) {
    transaction();
    long budgetMillis = requireTransportBudgetMillis(transportBudget);
    var invoice = requireOwner(dispatch.invoice().subscriptionId(), actor);
    requireCurrentReservedInstrument(invoice);
    requireCurrentCheckoutPolicy(invoice);
    if (!now().isBefore(invoice.expiresAt())) throw new HandoffExpired();
    requireAwaitingPayment(invoice, dispatch.expectedRowVersion());
    intents.lockForFirstInvoiceCommand(invoice.creationRequestId(), dispatch.expectedRowVersion());
    Record auth = Objects.requireNonNull(authorization(dispatch.authorizationRequestId()));
    Instant validUntil = instant(auth, "valid_until");
    if (!dispatch.independentlyRead()
        || !dispatch.requestId().equals(auth.get("request_id", UUID.class))
        || !dispatch
            .reauthenticationEvidenceId()
            .equals(auth.get("reauthentication_evidence_id", UUID.class))
        || dispatch.authorizationVersion() != auth.get("authorization_version", Long.class)
        || dispatch.authorizationVersion() != authorizationVersion(invoice.subscriptionId())
        || !dispatch.validUntil().equals(validUntil)) throw refused();
    requireNoRetainedSignedSuccess(invoice, Objects.requireNonNull(bearerExpiresAt));
    // Sample database wall time once under the owner fence. Use that exact instant for
    // both the claim journal and the authorization/bearer transport budget.
    // Fresh authorization is still required at the final dispatch guard.
    Record outcome =
        dsl.fetchOne(
            """
            WITH claim_time AS MATERIALIZED (SELECT clock_timestamp() AS claimed_at),
                 inserted_claim AS (
                    INSERT INTO subscription_first_invoice_command_claims
                        (request_id, subscription_id, authorization_request_id, claimed_at,
                         transport_budget_millis)
                    SELECT ?, ?, ?, claim_time.claimed_at, ?
                    FROM claim_time
                    WHERE claim_time.claimed_at + (?::bigint * interval '1 millisecond')
                        < LEAST(?::timestamptz, ?::timestamptz)
                    ON CONFLICT (request_id) DO NOTHING
                    RETURNING 1
                 )
            SELECT claimed_at, EXISTS (SELECT 1 FROM inserted_claim) AS inserted
            FROM claim_time
            """,
            dispatch.requestId(),
            invoice.subscriptionId(),
            dispatch.authorizationRequestId(),
            budgetMillis,
            budgetMillis,
            utc(validUntil),
            utc(bearerExpiresAt));
    if (outcome == null) throw refused();
    if (!instant(outcome, "claimed_at").isBefore(bearerExpiresAt))
      throw new VerificationException();
    return Boolean.TRUE.equals(outcome.get("inserted", Boolean.class))
        ? new CommandClaim(dispatch)
        : null;
  }

  /** Retains the exact no-send observation without altering the original command claim. */
  public void retainNoSendBeforePost(NoSendBeforePost observation) {
    transaction();
    Instant observedAt = observation.observedAt().truncatedTo(ChronoUnit.MICROS);
    dsl.execute(
        "INSERT INTO subscription_first_invoice_expired_before_post "
            + "(request_id, observed_at, transport_budget_exhausted) "
            + "VALUES (?, ?::timestamptz, ?) ON CONFLICT (request_id) DO NOTHING",
        observation.requestId(),
        utc(observedAt),
        observation.transportBudgetExhausted());
    Record retained =
        dsl.fetchOne(
            "SELECT observed_at, transport_budget_exhausted "
                + "FROM subscription_first_invoice_expired_before_post WHERE request_id = ?",
            observation.requestId());
    if (retained == null
        || !observedAt.equals(instant(retained, "observed_at"))
        || !Boolean.valueOf(observation.transportBudgetExhausted())
            .equals(retained.get("transport_budget_exhausted", Boolean.class))) throw refused();
  }

  /** The exact observation cannot be inserted until it is current on the database clock. */
  public Duration noSendObservationClockDelay(NoSendBeforePost observation) {
    return observationClockDelay(observation.observedAt());
  }

  public Duration signedSuccessObservationClockDelay(Observation observation) {
    if (!"succeeded".equals(observation.status())) throw refused();
    return observationClockDelay(observation.observedAt());
  }

  private Duration observationClockDelay(Instant observedAt) {
    transaction();
    var delay = Duration.between(databaseWallTime(), observedAt.truncatedTo(ChronoUnit.MICROS));
    return delay.isNegative() ? Duration.ZERO : delay;
  }

  /** Final Account authorization ordered against renewal and the current wallet binding. */
  public void authorizeClaimedDispatch(
      ConfirmationDispatch dispatch,
      CommandClaim claim,
      UUID actor,
      AccountRecentReauthenticationEvidence evidence,
      Duration transportBudget,
      Instant bearerExpiresAt) {
    transaction();
    requireExactCommandInvocation(dispatch, claim, actor);
    validateHandoffAuthorization(dispatch, actor, evidence);
    intents.lockForFirstInvoiceCommand(
        dispatch.invoice().creationRequestId(), dispatch.expectedRowVersion());
    requireNoRetainedSignedSuccess(dispatch.invoice(), Objects.requireNonNull(bearerExpiresAt));
    Instant authorizedAt = requireClaimTransportAvailable(dispatch, claim, actor, transportBudget);
    if (!authorizedAt.isBefore(bearerExpiresAt)) throw new VerificationException();
    if (!authorizedAt.plus(transportBudget).isBefore(bearerExpiresAt)) {
      throw new ClaimBearerBudgetRefused(claim);
    }
  }

  private static void requireExactCommandInvocation(
      ConfirmationDispatch dispatch, CommandClaim claim, UUID actor) {
    if (claim.dispatch != dispatch
        || claim.available.get()
        || !dispatch.invoice().ownerAccountId().equals(actor)) throw refused();
  }

  /** Reads only the exact irrevocable command authorization for this still-local invocation. */
  public Instant requireClaimTransportAvailable(
      ConfirmationDispatch dispatch, CommandClaim claim, UUID actor, Duration transportBudget) {
    transaction();
    requireExactCommandInvocation(dispatch, claim, actor);
    long budgetMillis = requireTransportBudgetMillis(transportBudget);
    Record currentClaim =
        dsl.fetchOne(
            """
            WITH sampled AS MATERIALIZED (SELECT clock_timestamp() AS observed_at)
            SELECT observed_at,
                   observed_at + (?::bigint * interval '1 millisecond') < ?::timestamptz
                       AS transport_available
            FROM subscription_first_invoice_command_claims CROSS JOIN sampled
            WHERE request_id = ? AND subscription_id = ? AND authorization_request_id = ?
              AND created_transaction_id <> txid_current()
              AND transport_budget_millis = ?
            """,
            budgetMillis,
            utc(dispatch.validUntil()),
            dispatch.requestId(),
            dispatch.invoice().subscriptionId(),
            dispatch.authorizationRequestId(),
            budgetMillis);
    if (currentClaim == null) throw refused();
    Boolean transportAvailable = currentClaim.get("transport_available", Boolean.class);
    if (transportAvailable == null) throw refused();
    Instant observedAt = instant(currentClaim, "observed_at");
    if (!transportAvailable) throw new ClaimTransportBudgetRefused(claim, observedAt);
    return observedAt;
  }

  /** Authoritative time sample for a transport refusal on the exact committed command claim. */
  public static final class ClaimTransportBudgetRefused extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final transient CommandClaim claim;
    private final Instant observedAt;

    private ClaimTransportBudgetRefused(CommandClaim claim, Instant observedAt) {
      super("The retained first-invoice transport budget is unavailable");
      this.claim = claim;
      this.observedAt = observedAt;
    }

    public Instant observedAtFor(CommandClaim expected) {
      if (claim != expected) throw refused();
      return observedAt;
    }
  }

  /** The exact invocation lacked bearer headroom. The retained billing claim stays held. */
  public static final class ClaimBearerBudgetRefused extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final transient CommandClaim claim;

    private ClaimBearerBudgetRefused(CommandClaim claim) {
      super("The original bearer lacks the required confirmation transport window");
      this.claim = claim;
    }

    public void requireClaim(CommandClaim expected) {
      if (claim != expected) throw refused();
    }
  }

  /** The lifecycle owner read already holds the wallet lock for this original reservation. */
  private void requireCurrentReservedInstrument(AccountHostingFirstInvoicePayment invoice) {
    if (!isCurrentReservedInstrument(invoice)) throw refused();
  }

  private boolean isCurrentReservedInstrument(AccountHostingFirstInvoicePayment invoice) {
    return isCurrentReservedInstrument(
        invoice.ownerAccountId(),
        invoice.paymentInstrumentId(),
        invoice.instrumentVersion(),
        invoice.providerCustomerId(),
        invoice.providerPaymentMethodId());
  }

  private boolean isCurrentReservedInstrument(
      UUID owner, UUID instrument, long version, String customer, String method) {
    return dsl.fetchOne(
            CURRENT_RESERVED_INSTRUMENT_SQL, owner, instrument, version, customer, method)
        != null;
  }

  private static long requireTransportBudgetMillis(Duration transportBudget) {
    long budgetMillis = transportBudget.toMillis();
    if (budgetMillis <= 0
        || budgetMillis > 2L * Integer.MAX_VALUE
        || !transportBudget.equals(Duration.ofMillis(budgetMillis))) {
      throw new IllegalArgumentException("Bounded whole-millisecond transport budget required");
    }
    return budgetMillis;
  }

  void requireAwaitingPayment(AccountHostingFirstInvoicePayment invoice, long expectedVersion) {
    transaction();
    Record row =
        dsl.fetchOne(AWAITING_PAYMENT_SQL, invoice.subscriptionId(), invoice.creationRequestId());
    if (row == null
        || !"provisioning".equals(row.get("status", String.class))
        || !"AWAITING_PAYMENT".equals(row.get("phase", String.class))
        || !Long.valueOf(expectedVersion).equals(row.get("row_version", Long.class))
        || !invoice
            .providerSubscriptionId()
            .equals(row.get("provider_subscription_id", String.class))) throw refused();
  }

  private void requireCheckoutCurrentForConsent(AccountHostingFirstInvoicePayment invoice) {
    requireCurrentCheckoutPolicy(invoice);
    if (!now().isBefore(invoice.expiresAt())) throw new BillingTimeExpired();
  }

  private AccountSubscriptionCreationRecord requireCheckoutCurrent(
      AccountHostingFirstInvoicePayment invoice) {
    var creation = requireCurrentCheckoutPolicy(invoice);
    if (!now().isBefore(invoice.expiresAt())) throw refused();
    return creation;
  }

  private AccountSubscriptionCreationRecord requireCurrentCheckoutPolicy(
      AccountHostingFirstInvoicePayment invoice) {
    var creation = intents.findCreation(invoice.creationRequestId()).orElseThrow();
    policies.requireUnchanged(invoice, creation.planQuote());
    return creation;
  }

  /**
   * Classifies the exact first intake using the immutable captured invoice and original consent.
   */
  public SignedClassification classifySignedEvent(VerifiedEvent verified) {
    transaction();
    // Other verified events can enter the inbox without identifying a first-invoice success.
    if (!"payment_intent.succeeded".equals(verified.eventType()))
      return new SignedClassification(null, false);
    var payment = verified.successfulPaymentIntent();
    if (payment == null || payment.id() == null) return new SignedClassification(null, false);
    Record row =
        dsl.fetchOne(
            "SELECT c.*, i.subscription_id AS original_subscription_id, intake.received_at AS"
                + " first_received_at, ((s.status = 'canceled' OR (s.status = 'provisioning' AND"
                + " EXISTS (SELECT 1 FROM subscription_provisioning_work w WHERE w.subscription_id"
                + " = i.subscription_id AND w.request_id = i.creation_request_id AND w.phase ="
                + " 'AWAITING_PAYMENT'))) AND NOT EXISTS (SELECT 1 FROM"
                + " subscription_first_invoice_completions completed WHERE"
                + " completed.subscription_id = i.subscription_id)) AS original_checkout_held FROM"
                + " subscription_first_invoices i JOIN subscription s USING (subscription_id) LEFT"
                + " JOIN subscription_first_invoice_confirmations c USING (subscription_id) LEFT"
                + " JOIN stripe_event_inbox intake ON intake.provider_event_id = ? WHERE"
                + " i.payment_intent_id = ?",
            verified.providerEventId(),
            payment.id());
    if (row == null) return new SignedClassification(null, false);
    var invoice = Objects.requireNonNull(find(row.get("original_subscription_id", UUID.class)));
    if (Boolean.TRUE.equals(row.get("original_checkout_held", Boolean.class))
        && (!Objects.equals(invoice.amount(), payment.amount())
            || !Objects.equals(invoice.amount(), payment.amountReceived()))
        && matchesSignedTuple(verified, invoice, true)) {
      return new SignedClassification(null, true, true);
    }
    var consent = row.get("consented_at", OffsetDateTime.class);
    var firstReceivedAt = row.get("first_received_at", OffsetDateTime.class);
    if (consent != null
        && firstReceivedAt != null
        && !firstReceivedAt.isBefore(consent)
        && verified.eventCreatedAtEpochSeconds() > consent.toEpochSecond()) {
      requireSignedTuple(verified, invoice);
      return new SignedClassification(dispatch(row, invoice, false, false), false);
    }
    if (!Boolean.TRUE.equals(row.get("original_checkout_held", Boolean.class)))
      return new SignedClassification(null, false);
    // Held and canceled invoices can still require reconciliation even when provider
    // success predates local capture. A completed checkout cannot reenter that path.
    requireSignedTuple(verified, invoice);
    return new SignedClassification(null, true);
  }

  /** Verifies retained first-invoice linkage without establishing consent or payment authority. */
  public boolean hasSignedFirstInvoiceLinkage(VerifiedEvent verified) {
    transaction();
    if (!"payment_intent.succeeded".equals(verified.eventType())) return false;
    String intent =
        verified.successfulPaymentIntent() == null ? null : verified.successfulPaymentIntent().id();
    if (intent == null) return false;
    Record row =
        dsl.fetchOne(
            "SELECT subscription_id, captured_at FROM subscription_first_invoices WHERE"
                + " payment_intent_id = ?",
            intent);
    if (row == null) return false;
    var invoice = Objects.requireNonNull(find(row.get("subscription_id", UUID.class)));
    if (verified.eventCreatedAtEpochSeconds() >= instant(row, "captured_at").getEpochSecond()) {
      requireSignedTuple(verified, instant(row, "captured_at"), invoice);
    }
    return true;
  }

  public record SignedClassification(
      ConfirmationDispatch candidate, boolean reconciliationOnly, boolean vetoOnly) {
    public SignedClassification(ConfirmationDispatch candidate, boolean reconciliationOnly) {
      this(candidate, reconciliationOnly, false);
    }
  }

  /**
   * Keeps fresh local authority behind signed intake. Call only after locking the owner. The
   * volatile database function takes the exact intent lock, then checks the retained success under
   * a fresh READ COMMITTED snapshot; intake takes that same intent lock.
   */
  private void requireNoRetainedSignedSuccess(AccountHostingFirstInvoicePayment invoice) {
    requireNoRetainedSignedSuccess(invoice, null);
  }

  private void requireNoRetainedSignedSuccess(
      AccountHostingFirstInvoicePayment invoice, Instant bearerExpiresAt) {
    Boolean retained =
        dsl.fetchSingle(
                "SELECT account_first_invoice_signed_success_retained(?, ?)",
                invoice.paymentIntentId(),
                invoice.livemode())
            .get(0, Boolean.class);
    if (Boolean.TRUE.equals(retained)
        && bearerExpiresAt != null
        && !databaseWallTime().isBefore(bearerExpiresAt)) {
      throw new VerificationException();
    }
    if (Boolean.TRUE.equals(retained)) throw new SignedSuccessAlreadyRetained();
    if (!Boolean.FALSE.equals(retained)) throw refused();
  }

  /** Internal fresh proof contention; it must unwind the owner transaction before translation. */
  public static final class FreshReauthenticationInvoiceBusy extends RuntimeException {
    private static final long serialVersionUID = 1L;

    FreshReauthenticationInvoiceBusy() {
      super("First-invoice billing proof is temporarily busy");
    }
  }

  /** Known exact signed intake veto, distinct from unavailable or contradictory evidence. */
  public static final class SignedSuccessAlreadyRetained extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public SignedSuccessAlreadyRetained() {
      super("Exact current first-invoice owner/payment evidence refused");
    }
  }

  /** Read-only status evidence; does not establish paid provider readback or fulfillment. */
  public boolean hasQualifyingSignedSuccessIntake(
      AccountHostingFirstInvoicePayment invoice, UUID confirmationRequestId) {
    return hasSignedSuccessIntake(invoice, Objects.requireNonNull(confirmationRequestId), false);
  }

  /**
   * Exact held-checkout status only, including verified success without proven order after consent.
   */
  public boolean hasReconciliationOnlySignedSuccessIntake(
      AccountHostingFirstInvoicePayment invoice) {
    return hasSignedSuccessIntake(invoice, null, true);
  }

  private boolean hasSignedSuccessIntake(
      AccountHostingFirstInvoicePayment invoice,
      UUID confirmationRequestId,
      boolean reconciliationOnly) {
    transaction();
    String classification =
        reconciliationOnly
            ? """
            AND (
              (subscription.status = 'canceled' AND subscription.superseded_at IS NULL)
              OR (subscription.status = 'provisioning' AND EXISTS (
                SELECT 1 FROM subscription_provisioning_work work
                WHERE work.subscription_id = invoice.subscription_id
                  AND work.request_id = invoice.creation_request_id
                  AND work.phase = 'AWAITING_PAYMENT'
              ))
            )
            AND NOT EXISTS (
              SELECT 1 FROM subscription_first_invoice_completions completed
              WHERE completed.subscription_id = invoice.subscription_id
            )
            AND (subscription.status <> 'canceled' OR
              (consent.request_id IS NULL
                AND intake.received_at >= invoice.captured_at
                AND btrim((payment.intent->'amount')::text, E' \t\r\n') = invoice.amount::text
                AND btrim((payment.intent->'amount_received')::text, E' \t\r\n') = invoice.amount::text))
            AND (consent.request_id IS NULL OR intake.received_at < consent.consented_at
              OR intake.provider_created_at_epoch_seconds <= floor(EXTRACT(EPOCH FROM consent.consented_at))
              OR btrim((payment.intent->'amount')::text, E' \t\r\n') IS DISTINCT FROM invoice.amount::text
              OR btrim((payment.intent->'amount_received')::text, E' \t\r\n') IS DISTINCT FROM invoice.amount::text)
            """
            : """
            AND consent.request_id = ?
            AND intake.received_at >= consent.consented_at
            AND intake.provider_created_at_epoch_seconds > floor(EXTRACT(EPOCH FROM consent.consented_at))
            """;
    // The held owner view matches the payment veto's JSON numeric equality. The positive
    // qualification and the canceled-work status still require canonical integer tokens.
    String amounts =
        reconciliationOnly
            ? """
            AND (payment.intent->'amount')::jsonb = to_jsonb(invoice.amount)
            AND (payment.intent->'amount_received')::jsonb = to_jsonb(invoice.amount)
            """
            : """
            AND btrim((payment.intent->'amount')::text, E' \t\r\n') = invoice.amount::text
            AND btrim((payment.intent->'amount_received')::text, E' \t\r\n') = invoice.amount::text
            """;
    Object[] args =
        reconciliationOnly
            ? new Object[] {invoice.subscriptionId(), invoice.digest()}
            : new Object[] {invoice.subscriptionId(), invoice.digest(), confirmationRequestId};
    return Boolean.TRUE.equals(
        dsl.fetchSingle(
                """
                SELECT EXISTS (
                  SELECT 1
                  FROM subscription_first_invoices invoice
                  JOIN subscription ON subscription.subscription_id = invoice.subscription_id
                  LEFT JOIN subscription_first_invoice_confirmations consent
                    ON (consent.subscription_id, consent.tuple_digest) =
                       (invoice.subscription_id, invoice.tuple_digest)
                  JOIN stripe_first_invoice_success_lookup lookup
                    ON (lookup.livemode, lookup.payment_intent_id) =
                       (invoice.livemode, invoice.payment_intent_id)
                  JOIN stripe_event_inbox intake ON intake.provider_event_id = lookup.provider_event_id
                  CROSS JOIN LATERAL (SELECT account_stripe_event_evidence(intake) AS event) evidence
                  CROSS JOIN LATERAL (SELECT evidence.event #> '{data,object}' AS intent) payment
                  WHERE invoice.subscription_id = ? AND invoice.tuple_digest = ?
                    AND intake.event_type = 'payment_intent.succeeded'
                    AND intake.livemode = invoice.livemode
                    AND (evidence.event->'id')::jsonb = to_jsonb(intake.provider_event_id)
                    AND (evidence.event->'type')::jsonb = to_jsonb(intake.event_type)
                    AND (evidence.event->'created')::jsonb = to_jsonb(intake.provider_created_at_epoch_seconds)
                    AND (evidence.event->'livemode')::jsonb = to_jsonb(invoice.livemode)
                    AND (payment.intent->'object')::jsonb = to_jsonb('payment_intent'::text)
                    AND (payment.intent->'status')::jsonb = to_jsonb('succeeded'::text)
                    AND (payment.intent->'id')::jsonb = to_jsonb(invoice.payment_intent_id)
                    AND (payment.intent->'customer')::jsonb = to_jsonb(invoice.provider_customer_id)
                    AND (payment.intent->'payment_method')::jsonb = to_jsonb(invoice.provider_payment_method_id)
                    AND (payment.intent->'currency')::jsonb = to_jsonb(invoice.currency)
                    AND (payment.intent->'livemode')::jsonb = to_jsonb(invoice.livemode)
                """
                    + amounts
                    + classification
                    + ")",
                args)
            .get(0, Boolean.class));
  }

  public UUID retainedSignedConflictRequestId(VerifiedEvent verified) {
    transaction();
    return new AccountHostingFirstInvoicePaymentConflictRepository(dsl)
        .retainedConflictRequestId(verified);
  }

  /**
   * Identifies an exact historical replay that predates the retained confirmation. These rows
   * remain read-only compatibility evidence and must not be converted into a new operator claim.
   */
  public boolean hasPreConsentLatePaidReplay(VerifiedEvent verified) {
    transaction();
    return new AccountHostingFirstInvoicePaymentConflictRepository(dsl)
        .hasPreConsentReplay(verified);
  }

  /** Routes exact signed success before consent to durable operator work, never fulfillment. */
  public UUID retainUnconsentedSignedSuccess(VerifiedEvent verified) {
    transaction();
    UUID replay = retainedSignedConflictRequestId(verified);
    if (replay != null) return replay;
    if (!"payment_intent.succeeded".equals(verified.eventType())) return null;
    var payment = verified.successfulPaymentIntent();
    if (payment == null || payment.id() == null) return null;
    Record row =
        dsl.fetchOne(
            "SELECT i.subscription_id, i.captured_at FROM subscription_first_invoices i "
                + "JOIN subscription s USING (subscription_id) "
                + "WHERE i.payment_intent_id = ? AND s.status <> 'canceled' "
                + "AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_confirmations c "
                + "WHERE c.subscription_id = i.subscription_id) "
                + "AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_completions c "
                + "WHERE c.subscription_id = i.subscription_id) FOR UPDATE OF s",
            payment.id());
    if (row == null) return null;
    UUID subscriptionId = row.get("subscription_id", UUID.class);
    // Check again in a fresh statement after acquiring the subscription lock.
    if (dsl.fetchOne(
            "SELECT 1 FROM subscription_first_invoice_confirmations WHERE subscription_id = ? "
                + "UNION ALL SELECT 1 FROM subscription_first_invoice_completions "
                + "WHERE subscription_id = ? LIMIT 1",
            subscriptionId,
            subscriptionId)
        != null) {
      return null;
    }
    var invoice = Objects.requireNonNull(find(subscriptionId));
    requireSignedTuple(verified, invoice);
    var intake = new StripeEventInboxRepository(dsl).retainOrReplay(verified);
    // Operator-only custody uses the local inbox clock, not the provider event clock.
    if (intake.receivedAt().isBefore(instant(row, "captured_at"))) return null;
    dsl.execute(
        "INSERT INTO subscription_first_invoice_unconsented_paid_events (provider_event_id,"
            + " subscription_id, creation_request_id, tuple_digest, event_payload_digest) VALUES"
            + " (?, ?, ?, ?, ?) ON CONFLICT (provider_event_id) DO NOTHING",
        verified.providerEventId(),
        invoice.subscriptionId(),
        invoice.creationRequestId(),
        invoice.digest(),
        intake.payloadSha256());
    UUID retained = retainedSignedConflictRequestId(verified);
    if (!invoice.creationRequestId().equals(retained)) throw refused();
    return retained;
  }

  /** Selects operator-only work for an exact canceled invoice with no local confirmation. */
  public AccountHostingFirstInvoicePayment unconsentedCanceledInvoice(VerifiedEvent verified) {
    transaction();
    if (!"payment_intent.succeeded".equals(verified.eventType())) return null;
    var payment = verified.successfulPaymentIntent();
    if (payment == null || payment.id() == null) return null;
    Record row =
        dsl.fetchOne(
            "SELECT i.subscription_id FROM subscription_first_invoices i "
                + "JOIN subscription s USING (subscription_id) "
                + "JOIN stripe_event_inbox intake ON intake.provider_event_id = ? "
                + "WHERE i.payment_intent_id = ? AND s.status = 'canceled' "
                + "AND intake.received_at >= i.captured_at "
                + "AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_confirmations c "
                + "WHERE c.subscription_id = i.subscription_id)",
            verified.providerEventId(),
            payment.id());
    if (row == null) return null;
    var invoice = Objects.requireNonNull(find(row.get("subscription_id", UUID.class)));
    // Provider success may predate local capture; exact paid readback and the committed
    // cancellation are still required before operator custody is written.
    requireSignedTuple(verified, invoice);
    return invoice;
  }

  public boolean completed(UUID subscriptionId, UUID lifecycleRequestId) {
    transaction();
    Record row =
        dsl.fetchOne(
            """
            SELECT c.receipt_digest AS completed_digest, r.receipt_digest AS actual_digest,
                   r.receipt_payload, c.tuple_digest, a.payload AS audit_payload,
                   a.payload_digest AS audit_digest, f.request_id, i.invoice_id, i.payment_intent_id
              FROM subscription_first_invoice_completions c
              JOIN subscription_lifecycle_receipts r ON r.request_id = c.lifecycle_request_id
              JOIN account_audit_outbox a ON a.audit_event_id = c.audit_event_id
              JOIN subscription_first_invoice_confirmations f
                ON (f.request_id, f.subscription_id, f.tuple_digest) =
                   (c.request_id, c.subscription_id, c.tuple_digest)
              JOIN subscription_first_invoices i
                ON (i.subscription_id, i.tuple_digest) = (f.subscription_id, f.tuple_digest)
             WHERE c.subscription_id = ? AND c.lifecycle_request_id = ?
            """,
            subscriptionId,
            lifecycleRequestId);
    if (row == null) return false;
    if (!row.get("completed_digest", String.class).equals(row.get("actual_digest", String.class))
        || !AccountHostingSubscriptionLifecycleEvidence.digest(
                row.get("receipt_payload", byte[].class))
            .equals(row.get("actual_digest", String.class))) throw refused();
    String auditPayload = row.get("audit_payload", String.class);
    JsonNode audit = JSON.readTree(auditPayload);
    if (!net.firedevops.firemud.accountservice.dto.AccountAuditDigest.ofPayload(auditPayload)
            .equals(row.get("audit_digest", String.class))
        || !row.get("tuple_digest", String.class).equals(audit.path("tupleDigest").textValue())
        || !row.get("actual_digest", String.class).equals(audit.path("receiptDigest").textValue())
        || !row.get("request_id", UUID.class)
            .toString()
            .equals(audit.path("checkoutRequestId").textValue())
        || !subscriptionId.toString().equals(audit.path("subscriptionId").textValue())
        || !row.get("invoice_id", String.class).equals(audit.path("invoiceId").textValue())
        || !row.get("payment_intent_id", String.class)
            .equals(audit.path("paymentIntentId").textValue())) throw refused();
    return true;
  }

  /** The verified payload, not a browser result or invoice.paid, establishes success evidence. */
  public ConfirmationDispatch retainSignedSuccess(VerifiedEvent verified, Observation observed) {
    var retained = retainSignedOutcome(verified, observed);
    if (retained.latePaidConflict()) throw refused();
    return retained.dispatch();
  }

  /** Separately retains a verified paid conflict without changing a committed cancellation. */
  public SignedOutcome retainSignedOutcome(VerifiedEvent verified, Observation observed) {
    transaction();
    if (!"payment_intent.succeeded".equals(verified.eventType())) throw refused();
    var payment = verified.successfulPaymentIntent();
    if (payment == null || payment.id() == null) throw refused();
    Record subscription =
        dsl.fetchOne(
            "SELECT s.subscription_id FROM subscription s JOIN subscription_first_invoices i USING"
                + " (subscription_id) WHERE i.payment_intent_id = ? FOR UPDATE OF s",
            payment.id());
    if (subscription == null) throw refused();
    UUID subscriptionId = subscription.get("subscription_id", UUID.class);
    Record row =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE subscription_id = ? FOR"
                + " UPDATE",
            subscriptionId);
    var invoice = Objects.requireNonNull(find(subscriptionId));
    Instant consentedAt = null;
    if (row == null) {
      var canceled = unconsentedCanceledInvoice(verified);
      if (!invoice.equals(canceled)) throw refused();
    } else {
      requireSignedTuple(verified, row, invoice);
      consentedAt = instant(row, "consented_at");
      if (verified.eventCreatedAtEpochSeconds() <= consentedAt.getEpochSecond()) throw refused();
    }
    if (!"succeeded".equals(observed.status())
        || !invoice.invoiceId().equals(observed.invoiceId())
        || !invoice.paymentIntentId().equals(observed.paymentIntentId())
        || !invoice.providerSubscriptionId().equals(observed.providerSubscriptionId())
        || !invoice.providerCustomerId().equals(observed.providerCustomerId())
        || !invoice.providerPaymentMethodId().equals(observed.providerPaymentMethodId())
        || invoice.livemode() != observed.livemode()
        || !invoice.providerPriceId().equals(observed.providerPriceId())
        || invoice.providerQuantity() != observed.providerQuantity()
        || invoice.amount() != observed.amount()
        || !invoice.currency().equals(observed.currency())
        || observed.readStartedAt().isBefore(verified.receivedAt())) throw refused();
    var dispatch = row == null ? null : dispatch(row, invoice, true, false);
    var conflicts = new AccountHostingFirstInvoicePaymentConflictRepository(dsl);
    // The subscription lock also serializes exact conflict retention. A winner's durable
    // result needs no fresh observation, but a new conflict or related link still does.
    UUID replay = conflicts.retainedConflictForInvoice(verified, invoice, dispatch);
    if (replay != null) return new SignedOutcome(dispatch, replay);
    boolean observationFresh = isFreshObservation(observed, clock.instant());
    if (!observationFresh && dispatch == null) throw new UnconsentedObservationExpired();
    UUID conflict =
        conflicts.retainIfCanceled(
            verified, invoice, dispatch, observed, consentedAt, observationFresh);
    if (conflict != null) {
      return new SignedOutcome(dispatch, conflict);
    }
    if (dispatch == null || !observationFresh) throw refused();
    var intake = new StripeEventInboxRepository(dsl).retainOrReplay(verified);
    if (consentedAt == null
        || intake.receivedAt().isBefore(consentedAt)
        || !payment.equals(intake.successfulPaymentIntent())
        || !isFreshObservation(observed, clock.instant())) throw refused();
    dsl.execute(
        "INSERT INTO subscription_first_invoice_success_evidence (request_id, subscription_id,"
            + " provider_event_id, event_payload_digest, tuple_digest, observed_at) VALUES (?, ?,"
            + " ?, ?, ?, ?::timestamptz) ON CONFLICT (request_id) DO NOTHING",
        row.get("request_id"),
        invoice.subscriptionId(),
        intake.providerEventId(),
        intake.payloadSha256(),
        invoice.digest(),
        utc(observed.observedAt().truncatedTo(ChronoUnit.MICROS)));
    return new SignedOutcome(dispatch, null);
  }

  private record CurrentDispatch(
      Record confirmation,
      Record authorization,
      AccountHostingFirstInvoicePayment invoice,
      AccountSubscriptionCreationRecord creation) {}

  public static final class LatePaidReplayObservationUnavailable extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    LatePaidReplayObservationUnavailable() {
      super("The original signed observation is outside the late-payment replay link window");
    }
  }

  public static final class UnconsentedObservationExpired extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private UnconsentedObservationExpired() {
      super(
          "The original signed paid observation expired before operator evidence could be"
              + " recorded");
    }
  }

  public record SignedOutcome(ConfirmationDispatch dispatch, UUID conflictRequestId) {
    public boolean latePaidConflict() {
      return conflictRequestId != null;
    }
  }

  private static void requireSignedTuple(
      VerifiedEvent verified, AccountHostingFirstInvoicePayment invoice) {
    if (!matchesSignedTuple(verified, invoice, false)) throw refused();
  }

  private static boolean matchesSignedTuple(
      VerifiedEvent verified, AccountHostingFirstInvoicePayment invoice, boolean numericVeto) {
    var payment = verified.successfulPaymentIntent();
    return "payment_intent.succeeded".equals(verified.eventType())
        && payment != null
        && "payment_intent".equals(payment.object())
        && "succeeded".equals(payment.status())
        && invoice.paymentIntentId().equals(payment.id())
        && invoice.providerCustomerId().equals(payment.customer())
        && invoice.providerPaymentMethodId().equals(payment.paymentMethod())
        && amountMatches(invoice.amount(), payment.amount(), numericVeto)
        && amountMatches(invoice.amount(), payment.amountReceived(), numericVeto)
        && invoice.currency().equals(payment.currency())
        && Objects.equals(invoice.livemode(), payment.livemode())
        && invoice.livemode() == verified.livemode();
  }

  private static boolean amountMatches(long expected, Number actual, boolean numericVeto) {
    return Objects.equals(expected, actual)
        || numericVeto
            && actual instanceof BigDecimal decimal
            && decimal.compareTo(BigDecimal.valueOf(expected)) == 0;
  }

  private static void requireSignedTuple(
      VerifiedEvent verified, Instant capturedAt, AccountHostingFirstInvoicePayment invoice) {
    Objects.requireNonNull(capturedAt, "original invoice capture time is required");
    if (verified.eventCreatedAtEpochSeconds() < capturedAt.getEpochSecond()) throw refused();
    requireSignedTuple(verified, invoice);
  }

  private static void requireSignedTuple(
      VerifiedEvent verified, Record confirmation, AccountHostingFirstInvoicePayment invoice) {
    if (!invoice.subscriptionId().equals(confirmation.get("subscription_id", UUID.class))
        || !invoice.digest().equals(confirmation.get("tuple_digest", String.class)))
      throw refused();
    OffsetDateTime consentedAt = confirmation.get("consented_at", OffsetDateTime.class);
    if (consentedAt == null) throw refused();
    requireSignedTuple(verified, consentedAt.toInstant(), invoice);
  }

  public AccountHostingFirstInvoicePayment find(UUID subscriptionId) {
    transaction();
    Record row =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoices WHERE subscription_id = ?", subscriptionId);
    if (row == null) return null;
    var invoice =
        new AccountHostingFirstInvoicePayment(
            row.get("subscription_id", UUID.class),
            row.get("creation_request_id", UUID.class),
            row.get("tenant_id", UUID.class),
            row.get("account_uuid", UUID.class),
            row.get("payment_instrument_id", UUID.class),
            row.get("instrument_version", Long.class),
            row.get("provider_subscription_id", String.class),
            row.get("provider_customer_id", String.class),
            row.get("provider_payment_method_id", String.class),
            row.get("invoice_id", String.class),
            row.get("payment_intent_id", String.class),
            row.get("amount", Long.class),
            row.get("currency", String.class),
            row.get("quote_digest", String.class),
            row.get("provider_price_id", String.class),
            row.get("provider_quantity", Long.class),
            row.get("billing_policy_version", Long.class),
            row.get("billing_policy_digest", String.class),
            row.get("livemode", Boolean.class),
            instant(row, "captured_at"),
            instant(row, "expires_at"));
    if (!invoice.digest().equals(row.get("tuple_digest", String.class))) throw refused();
    return invoice;
  }

  private static ConfirmationDispatch dispatch(
      Record row, AccountHostingFirstInvoicePayment invoice, boolean read, boolean commandAllowed) {
    return new ConfirmationDispatch(
        invoice,
        row.get("request_id", UUID.class),
        row.get("provider_idempotency_id", UUID.class),
        row.get("lifecycle_request_id", UUID.class),
        row.get("reauthentication_evidence_id", UUID.class),
        row.get("request_id", UUID.class),
        1,
        row.get("expected_row_version", Long.class),
        instant(row, "valid_until"),
        read,
        null,
        commandAllowed);
  }

  private static ConfirmationDispatch authorizedDispatch(
      Record original,
      Record authorization,
      AccountHostingFirstInvoicePayment invoice,
      UUID provisioningOperationId,
      boolean commandAllowed) {
    return new ConfirmationDispatch(
        invoice,
        original.get("request_id", UUID.class),
        original.get("provider_idempotency_id", UUID.class),
        original.get("lifecycle_request_id", UUID.class),
        authorization.get("reauthentication_evidence_id", UUID.class),
        authorization.get("authorization_request_id", UUID.class),
        authorization.get("authorization_version", Long.class),
        original.get("expected_row_version", Long.class),
        instant(authorization, "valid_until"),
        provisioningOperationId != null,
        provisioningOperationId,
        commandAllowed);
  }

  private long transactionId() {
    return Objects.requireNonNull(dsl.fetchOne("SELECT txid_current() AS id"))
        .get("id", Long.class);
  }

  private static boolean isFreshObservation(Observation observation, Instant now) {
    return !now.isBefore(observation.observedAt())
        && Duration.between(observation.readStartedAt(), now)
                .compareTo(FIRST_INVOICE_OBSERVATION_FRESHNESS)
            < 0;
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private static Instant instant(Record row, String field) {
    return row.get(field, OffsetDateTime.class).toInstant();
  }

  private static OffsetDateTime utc(Instant value) {
    return OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
  }

  private static Instant earlier(Instant left, Instant right) {
    return left.isBefore(right) ? left : right;
  }

  private static FenceRejectedException awaitingPaymentRefused() {
    return new FenceRejectedException("Exact retained awaiting-payment claim refused");
  }

  private static IllegalStateException refused() {
    return new IllegalStateException("Exact current first-invoice owner/payment evidence refused");
  }

  private static void transaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException("Writable Account owner transaction required");
    }
  }

  /** Closed durable dispatch evidence, not constructible from request booleans or provider IDs. */
  public static final class CommandClaim {
    private final ConfirmationDispatch dispatch;
    private final java.util.concurrent.atomic.AtomicBoolean available =
        new java.util.concurrent.atomic.AtomicBoolean(true);

    private CommandClaim(ConfirmationDispatch dispatch) {
      this.dispatch = dispatch;
    }

    public boolean takePermission(ConfirmationDispatch expected) {
      return dispatch == expected && available.compareAndSet(true, false);
    }

    @Override
    public String toString() {
      return "HostingFirstInvoiceCommandClaim[redacted]";
    }
  }

  /** Closed durable dispatch evidence, not constructible from request booleans or provider IDs. */
  public static final class ConfirmationDispatch {
    private final AccountHostingFirstInvoicePayment invoice;
    private final UUID requestId,
        providerIdempotencyId,
        lifecycleRequestId,
        reauthenticationEvidenceId,
        authorizationRequestId;
    private final long expectedRowVersion, authorizationVersion;
    private final Instant validUntil;
    private final boolean independentlyRead;
    private final UUID provisioningOperationId;
    private final java.util.concurrent.atomic.AtomicBoolean initialCommandAllowed;

    private ConfirmationDispatch(
        AccountHostingFirstInvoicePayment invoice,
        UUID requestId,
        UUID providerIdempotencyId,
        UUID lifecycleRequestId,
        UUID reauthenticationEvidenceId,
        UUID authorizationRequestId,
        long authorizationVersion,
        long expectedRowVersion,
        Instant validUntil,
        boolean independentlyRead,
        UUID provisioningOperationId,
        boolean initialCommandAllowed) {
      this.invoice = invoice;
      this.requestId = requestId;
      this.providerIdempotencyId = providerIdempotencyId;
      this.lifecycleRequestId = lifecycleRequestId;
      this.reauthenticationEvidenceId = reauthenticationEvidenceId;
      this.authorizationRequestId = authorizationRequestId;
      this.authorizationVersion = authorizationVersion;
      this.expectedRowVersion = expectedRowVersion;
      this.validUntil = validUntil;
      this.independentlyRead = independentlyRead;
      this.provisioningOperationId = provisioningOperationId;
      this.initialCommandAllowed =
          new java.util.concurrent.atomic.AtomicBoolean(initialCommandAllowed);
    }

    public AccountHostingFirstInvoicePayment invoice() {
      return invoice;
    }

    public UUID requestId() {
      return requestId;
    }

    public UUID providerIdempotencyId() {
      return providerIdempotencyId;
    }

    public UUID lifecycleRequestId() {
      return lifecycleRequestId;
    }

    public UUID reauthenticationEvidenceId() {
      return reauthenticationEvidenceId;
    }

    public long expectedRowVersion() {
      return expectedRowVersion;
    }

    public UUID authorizationRequestId() {
      return authorizationRequestId;
    }

    public long authorizationVersion() {
      return authorizationVersion;
    }

    public Instant validUntil() {
      return validUntil;
    }

    public boolean independentlyRead() {
      return independentlyRead;
    }

    public UUID provisioningOperationId() {
      return provisioningOperationId;
    }

    /**
     * Read-only hint for pre-confirmation evidence; only the claim can authorize a provider call.
     */
    public boolean initialCommandAvailable() {
      return initialCommandAllowed.get();
    }

    public boolean takeInitialCommandPermission() {
      return initialCommandAllowed.getAndSet(false);
    }

    @Override
    public String toString() {
      return "HostingFirstInvoiceDispatch[redacted]";
    }
  }
}
