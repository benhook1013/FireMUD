package net.firedevops.firemud.accountservice.repository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.Observation;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier.VerifiedEvent;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProviderDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionIntentRepository.FenceRejectedException;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationEvidence;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationPolicy;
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
    var creation = dispatch.claim().creation();
    AccountHostingFirstInvoicePayment retained = findPayableAwaitingPayment(dispatch.claim());
    if (retained != null) {
      if (!retained.providerSubscriptionId().equals(providerId)
          || !retained.invoiceId().equals(observation.invoiceId())
          || !retained.paymentIntentId().equals(observation.paymentIntentId()))
        throw awaitingPaymentRefused();
      return retained;
    }
    var current =
        intents.lockForLifecycle(creation.requestId(), dispatch.claim().subscriptionRowVersion());
    if (!isCurrentReservedInstrument(
        creation.owner().accountUuid(),
        creation.paymentInstrumentId(),
        creation.reservedInstrumentVersion(),
        creation.providerCustomerId(),
        dispatch.providerPaymentMethodId())) throw awaitingPaymentRefused();
    var policy = policies.requireCurrent(creation.planQuote());
    Instant databaseNow = databaseWallTime();
    Instant now = clock.instant();
    if (!dispatch.readyForProviderIo()
        || !"provisioning".equals(current.status())
        || current.providerSubscriptionId() != null
        || !databaseNow.isBefore(dispatch.claim().expiresAt())
        || !now.isBefore(observation.expiresAt())
        || !isFreshObservation(observation, now)
        || observation.readStartedAt().isBefore(dispatch.claim().claimedAt())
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
    if (dsl.execute(
            "UPDATE subscription_provisioning_work SET phase = 'AWAITING_PAYMENT', row_version ="
                + " row_version + 1 WHERE request_id = ? AND phase = 'CLAIMED' AND last_attempt_id"
                + " = ? AND clock_timestamp() < ?::timestamptz",
            creation.requestId(),
            dispatch.claim().attemptId(),
            utc(dispatch.claim().expiresAt()))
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
   * committed AWAITING_PAYMENT work row cannot be claimed or dispatched again; recovery returns its
   * immutable invoice only after rechecking the original claim, dispatch, owner and history.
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
    transaction();
    var invoice = find(subscriptionId);
    if (invoice == null) throw refused();
    var row =
        dsl.fetchOne(
            "SELECT row_version FROM subscription WHERE subscription_id = ? AND account_uuid = ?"
                + " AND superseded_at IS NULL",
            subscriptionId,
            actor);
    if (!invoice.ownerAccountId().equals(actor) || row == null) throw refused();
    intents.lockForLifecycle(invoice.creationRequestId(), row.get("row_version", Long.class));
    return invoice;
  }

  /** Rechecks a fresh billing reauthentication against the exact payable original checkout. */
  public void requireReauthenticationEligible(
      AccountHostingFirstInvoicePayment invoice, UUID actor) {
    transaction();
    Objects.requireNonNull(invoice);
    var retained = requireOwner(invoice.subscriptionId(), actor);
    if (!retained.equals(invoice)) throw refused();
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
      throw refused();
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
    if (!databaseWallTime().isBefore(retained.expiresAt())) throw refused();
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

  public UUID confirmationRequestId(UUID subscriptionId) {
    transaction();
    Record row =
        dsl.fetchOne(
            "SELECT request_id FROM subscription_first_invoice_confirmations WHERE subscription_id"
                + " = ?",
            subscriptionId);
    return row == null ? null : row.get("request_id", UUID.class);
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
    requireCheckoutCurrent(invoice);
    requireAwaitingPayment(invoice, expectedVersion);
    if (!invoice.digest().equals(acceptedTupleDigest)
        || !AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(reauthentication.purpose())
        || !requestId.equals(reauthentication.creationOperationId())
        || !actor.equals(reauthentication.accountId())) throw refused();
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
      return authorizedDispatch(existing, authorization(requestId), invoice, false, false);
    }
    requireCurrentReservedInstrument(invoice);
    intents.lockForLifecycle(invoice.creationRequestId(), expectedVersion);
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
    return authorizedDispatch(original, authorization(requestId), invoice, false, true);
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
    requireCheckoutCurrent(invoice);
    requireAwaitingPayment(invoice, expectedVersion);
    Record original =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE subscription_id = ?"
                + " FOR UPDATE",
            subscriptionId);
    if (original == null
        || !requestId.equals(original.get("request_id", UUID.class))
        || requestId.equals(authorizationRequestId)
        || !invoice.digest().equals(acceptedTupleDigest)
        || !acceptedTupleDigest.equals(original.get("tuple_digest", String.class))
        || expectedVersion != original.get("expected_row_version", Long.class)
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
      return authorizedDispatch(original, existing, invoice, false, false);
    }
    if (expectedAuthorizationVersion < 1
        || authorizationVersion(subscriptionId) != expectedAuthorizationVersion) throw refused();
    requireCurrentReservedInstrument(invoice);
    Instant validUntil =
        earlier(
            invoice.expiresAt(),
            reauthentication
                .issuedAt()
                .plusSeconds(
                    reauthentication.recentAgeSeconds() - reauthentication.maxClockSkewSeconds()));
    Instant consentedAt = currentConsentTime(reauthentication.issuedAt(), validUntil);
    retainAuthorization(
        original,
        invoice,
        authorizationRequestId,
        Math.addExact(expectedAuthorizationVersion, 1),
        reauthentication,
        consentedAt,
        validUntil);
    return authorizedDispatch(
        original, authorization(authorizationRequestId), invoice, false, true);
  }

  private Record authorization(UUID authorizationRequestId) {
    return dsl.fetchOne(
        "SELECT * FROM subscription_first_invoice_authorizations WHERE authorization_request_id ="
            + " ?",
        authorizationRequestId);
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
    if (observed.isBefore(issuedAt) || !observed.isBefore(validUntil)) throw refused();
    return observed;
  }

  private Instant databaseWallTime() {
    return dsl.fetchSingle("SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
  }

  /** A separate transaction and current owner/policy readback precede any provider confirmation. */
  public ConfirmationDispatch readDispatch(ConfirmationDispatch prepared, UUID actor) {
    transaction();
    UUID requestId = prepared.requestId();
    Record row =
        Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT * FROM subscription_first_invoice_confirmations WHERE request_id = ?",
                requestId));
    var invoice = requireOwner(row.get("subscription_id", UUID.class), actor);
    requireCheckoutCurrent(invoice);
    requireAwaitingPayment(invoice, row.get("expected_row_version", Long.class));
    Record authorization = Objects.requireNonNull(authorization(prepared.authorizationRequestId()));
    if (!actor.equals(row.get("account_uuid", UUID.class))
        || !requestId.equals(authorization.get("request_id", UUID.class))
        || authorization.get("authorization_version", Long.class)
            != authorizationVersion(invoice.subscriptionId())
        || authorization.get("created_transaction_id", Long.class) == transactionId()
        || !invoice.digest().equals(row.get("tuple_digest", String.class))
        || !now().isBefore(instant(authorization, "valid_until"))) throw refused();
    return authorizedDispatch(
        row, authorization, invoice, true, prepared.takeInitialCommandPermission());
  }

  /**
   * Read-only post-provider check for a secret-bearing handoff. A newer authorization revokes an
   * older disclosure even when the original read and Stripe observation both succeeded.
   */
  public void validateHandoffAuthorization(
      ConfirmationDispatch dispatch, UUID actor, AccountRecentReauthenticationEvidence evidence) {
    transaction();
    Objects.requireNonNull(evidence);
    var invoice = requireOwner(dispatch.invoice().subscriptionId(), actor);
    requireCurrentReservedInstrument(invoice);
    requireCheckoutCurrent(invoice);
    requireAwaitingPayment(invoice, dispatch.expectedRowVersion());
    Record confirmation =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE request_id = ?",
            dispatch.requestId());
    Record authorization = authorization(dispatch.authorizationRequestId());
    if (confirmation == null || authorization == null) throw refused();
    if (!dispatch.independentlyRead()
        || !invoice.equals(dispatch.invoice())
        || !actor.equals(confirmation.get("account_uuid", UUID.class))
        || !dispatch.requestId().equals(confirmation.get("request_id", UUID.class))
        || !invoice.subscriptionId().equals(confirmation.get("subscription_id", UUID.class))
        || !invoice.digest().equals(confirmation.get("tuple_digest", String.class))
        || dispatch.expectedRowVersion() != confirmation.get("expected_row_version", Long.class)
        || !dispatch.requestId().equals(authorization.get("request_id", UUID.class))
        || !dispatch
            .authorizationRequestId()
            .equals(authorization.get("authorization_request_id", UUID.class))
        || !invoice.subscriptionId().equals(authorization.get("subscription_id", UUID.class))
        || dispatch.authorizationVersion() != authorization.get("authorization_version", Long.class)
        || dispatch.authorizationVersion() != authorizationVersion(invoice.subscriptionId())
        || !dispatch
            .reauthenticationEvidenceId()
            .equals(authorization.get("reauthentication_evidence_id", UUID.class))
        || !dispatch.reauthenticationEvidenceId().equals(evidence.evidenceId())
        || !actor.equals(evidence.accountId())
        || !AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(evidence.purpose())
        || !dispatch.authorizationRequestId().equals(evidence.creationOperationId())
        || !dispatch.validUntil().equals(instant(authorization, "valid_until"))
        || authorization.get("created_transaction_id", Long.class) == transactionId()
        || !now().isBefore(dispatch.validUntil())) throw refused();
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
    requireCheckoutCurrent(invoice);
    requireAwaitingPayment(invoice, dispatch.expectedRowVersion());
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
    // Sample database wall time once under the owner fence. Use that exact instant for
    // both the claim journal and the authorization/bearer transport budget.
    // Fresh authorization is still required at the final dispatch guard.
    int inserted =
        dsl.execute(
            """
            WITH claim_time AS MATERIALIZED (SELECT clock_timestamp() AS claimed_at)
            INSERT INTO subscription_first_invoice_command_claims
                (request_id, subscription_id, authorization_request_id, claimed_at)
            SELECT ?, ?, ?, claim_time.claimed_at
            FROM claim_time
            WHERE claim_time.claimed_at + (?::bigint * interval '1 millisecond')
                < LEAST(?::timestamptz, ?::timestamptz)
            ON CONFLICT (request_id) DO NOTHING
            """,
            dispatch.requestId(),
            invoice.subscriptionId(),
            dispatch.authorizationRequestId(),
            budgetMillis,
            utc(validUntil),
            utc(Objects.requireNonNull(bearerExpiresAt)));
    return inserted == 1 ? new CommandClaim(dispatch) : null;
  }

  /** Final Account authorization ordered against renewal by the subscription lifecycle locks. */
  public void authorizeClaimedDispatch(
      ConfirmationDispatch dispatch,
      CommandClaim claim,
      UUID actor,
      AccountRecentReauthenticationEvidence evidence,
      Duration transportBudget,
      Instant bearerExpiresAt) {
    transaction();
    long budgetMillis = requireTransportBudgetMillis(transportBudget);
    if (claim.dispatch != dispatch || claim.available.get()) throw refused();
    validateHandoffAuthorization(dispatch, actor, evidence);
    Record currentClaim =
        dsl.fetchOne(
            """
            SELECT clock_timestamp() + (?::bigint * interval '1 millisecond')
                       < LEAST(?::timestamptz, ?::timestamptz) AS transport_time_available
            FROM subscription_first_invoice_command_claims
            WHERE request_id = ? AND subscription_id = ? AND authorization_request_id = ?
              AND created_transaction_id <> txid_current()
            """,
            budgetMillis,
            utc(dispatch.validUntil()),
            utc(bearerExpiresAt),
            dispatch.requestId(),
            dispatch.invoice().subscriptionId(),
            dispatch.authorizationRequestId());
    if (currentClaim == null) throw refused();
    if (!Boolean.TRUE.equals(currentClaim.get("transport_time_available", Boolean.class))) {
      throw new InsufficientDispatchBudgetException();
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

  private void requireCheckoutCurrent(AccountHostingFirstInvoicePayment invoice) {
    requireCurrentCheckoutPolicy(invoice);
    if (!now().isBefore(invoice.expiresAt())) throw refused();
  }

  private void requireCurrentCheckoutPolicy(AccountHostingFirstInvoicePayment invoice) {
    policies.requireUnchanged(
        invoice, intents.findCreation(invoice.creationRequestId()).orElseThrow().planQuote());
  }

  public Optional<ConfirmationDispatch> candidateForSignedEvent(VerifiedEvent verified) {
    transaction();
    // Other verified Stripe event types are valid inbox intake, but cannot identify a
    // first-invoice success candidate. Keep the success evidence writer strict below.
    if (!"payment_intent.succeeded".equals(verified.eventType())) return Optional.empty();
    String intent =
        JSON.readTree(verified.rawPayload()).path("data").path("object").path("id").asText();
    Record row =
        dsl.fetchOne(
            "SELECT c.* FROM subscription_first_invoice_confirmations c JOIN"
                + " subscription_first_invoices i USING (subscription_id) WHERE i.payment_intent_id"
                + " = ?",
            intent);
    if (row == null) return Optional.empty();
    var invoice = Objects.requireNonNull(find(row.get("subscription_id", UUID.class)));
    requireSignedTuple(verified, row, invoice);
    return Optional.of(dispatch(row, invoice, false, false));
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
    transaction();
    if (!"payment_intent.succeeded".equals(verified.eventType())) throw refused();
    JsonNode object = JSON.readTree(verified.rawPayload()).path("data").path("object");
    Record row =
        dsl.fetchOne(
            "SELECT c.* FROM subscription_first_invoice_confirmations c JOIN"
                + " subscription_first_invoices i USING (subscription_id) WHERE i.payment_intent_id"
                + " = ? FOR UPDATE OF c",
            object.path("id").asText());
    if (row == null) throw refused();
    var invoice = Objects.requireNonNull(find(row.get("subscription_id", UUID.class)));
    requireSignedTuple(verified, row, invoice);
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
        || observed.readStartedAt().isBefore(verified.receivedAt())
        || !isFreshObservation(observed, clock.instant())) throw refused();
    var intake = new StripeEventInboxRepository(dsl).retainOrReplay(verified);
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
    return dispatch(row, invoice, true, false);
  }

  private static void requireSignedTuple(
      VerifiedEvent verified, Record confirmation, AccountHostingFirstInvoicePayment invoice) {
    JsonNode object = JSON.readTree(verified.rawPayload()).path("data").path("object");
    if (!"payment_intent.succeeded".equals(verified.eventType())
        || !"payment_intent".equals(object.path("object").asText())
        || !"succeeded".equals(object.path("status").asText())
        || !invoice.paymentIntentId().equals(object.path("id").asText())
        || !invoice.providerCustomerId().equals(object.path("customer").asText())
        || !invoice.providerPaymentMethodId().equals(object.path("payment_method").asText())
        || !object.path("amount").isIntegralNumber()
        || !object.path("amount_received").isIntegralNumber()
        || !object.path("amount").canConvertToLong()
        || !object.path("amount_received").canConvertToLong()
        || invoice.amount() != object.path("amount").asLong()
        || invoice.amount() != object.path("amount_received").asLong()
        || !invoice.currency().equals(object.path("currency").asText())
        || !object.path("livemode").isBoolean()
        || invoice.livemode() != object.path("livemode").asBoolean()
        || invoice.livemode() != verified.livemode()
        || verified.eventCreatedAtEpochSeconds()
            < instant(confirmation, "consented_at").getEpochSecond()) throw refused();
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
        commandAllowed);
  }

  private static ConfirmationDispatch authorizedDispatch(
      Record original,
      Record authorization,
      AccountHostingFirstInvoicePayment invoice,
      boolean read,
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
        read,
        commandAllowed);
  }

  private long transactionId() {
    return Objects.requireNonNull(dsl.fetchOne("SELECT txid_current() AS id"))
        .get("id", Long.class);
  }

  private static boolean isFreshObservation(Observation observation, Instant now) {
    return !now.isBefore(observation.observedAt())
        && Duration.between(observation.readStartedAt(), now).compareTo(Duration.ofSeconds(20)) < 0;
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

  private static IllegalStateException refused() {
    return new IllegalStateException("Exact current first-invoice owner/payment evidence refused");
  }

  private static FenceRejectedException awaitingPaymentRefused() {
    return new FenceRejectedException("Exact retained awaiting-payment claim refused");
  }

  private static void transaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException("Writable Account owner transaction required");
    }
  }

  /** Final current authorization was valid, but a complete transport attempt no longer fits. */
  public static final class InsufficientDispatchBudgetException extends IllegalStateException {
    public InsufficientDispatchBudgetException() {
      super("First-invoice confirmation transport budget exhausted");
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

    public boolean takeInitialCommandPermission() {
      return initialCommandAllowed.getAndSet(false);
    }

    @Override
    public String toString() {
      return "HostingFirstInvoiceDispatch[redacted]";
    }
  }
}
