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
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.NoSendBeforePost;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.Observation;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier.VerifiedEvent;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProviderDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionIntentRepository.FenceRejectedException;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationEvidence;
import net.firedevops.firemud.accountservice.service.session.AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose;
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
    Instant databaseNow =
        dsl.fetchSingle("SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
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
    if (dsl.execute(
            "UPDATE subscription_provisioning_work SET phase = 'AWAITING_PAYMENT', row_version ="
                + " row_version + 1 WHERE request_id = ? AND phase = 'CLAIMED' AND last_attempt_id"
                + " = ? AND clock_timestamp() < ?::timestamptz",
            creation.requestId(),
            claim.attemptId(),
            utc(claim.expiresAt()))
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
    if (!isCurrentReservedInstrument(retained)) throw awaitingPaymentRefused();
    try {
      policies.requireUnchanged(retained, claim.creation().planQuote());
    } catch (AccountHostingBillingPolicyRepository.CurrentPolicyRefused refused) {
      throw awaitingPaymentRefused();
    }
    if (!now().isBefore(retained.expiresAt())) throw awaitingPaymentRefused();
    return retained;
  }

  /**
   * Read-only recovery of the exact invoice retained by this original provisioning claim. A
   * committed AWAITING_PAYMENT work row cannot be claimed or dispatched again; recovery only
   * returns its immutable invoice after rechecking the original claim, dispatch, owner and
   * reservation fences and provider history.
   */
  public AccountHostingFirstInvoicePayment findAwaitingPayment(ProvisioningClaim claim) {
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
        intents.lockForLifecycle(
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
    return confirmationRequestId != null
        && new AccountHostingFirstInvoicePaymentConflictRepository(dsl)
            .hasOwnerConflict(invoice, confirmationRequestId);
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

  public UUID openingRequestId(AccountHostingFirstInvoicePayment invoice, long rowVersion) {
    transaction();
    Record fence = operationFence(invoice.subscriptionId(), false);
    if (fence == null) return null;
    if (!invoice.ownerAccountId().equals(fence.get("account_uuid", UUID.class))
        || !invoice.digest().equals(fence.get("tuple_digest", String.class))
        || rowVersion != fence.get("expected_row_version", Long.class)
        || !invoice.expiresAt().equals(instant(fence, "invoice_expires_at"))) throw refused();
    return fence.get("request_id", UUID.class);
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
    var invoice = requireOwner(subscriptionId, actor);
    requireCheckoutCurrent(invoice);
    requireAwaitingPayment(invoice, context.expectedRowVersion());
    requireContext(invoice, actor, context, evidence);
    long currentAuthorizationVersion = authorizationVersion(subscriptionId);
    Record original =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE subscription_id = ? FOR UPDATE",
            subscriptionId);
    Record fence = operationFence(subscriptionId, true);
    if (context.authorizationPurpose() == BillingAuthorizationPurpose.INITIAL_CONFIRMATION) {
      if (context.expectedAuthorizationVersion() != 0L) throw refused();
      if (fence == null) {
        if (original != null || currentAuthorizationVersion != 0L) throw refused();
        dsl.execute(
            "INSERT INTO subscription_first_invoice_operation_fences (subscription_id, request_id, account_uuid, tuple_digest, "
                + "expected_row_version, invoice_expires_at, reauthentication_evidence_id, binding_digest) "
                + "VALUES (?, ?, ?, ?, ?, ?::timestamptz, ?, ?)",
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
                    "SELECT 1 FROM subscription_first_invoice_dispatches WHERE subscription_id = ? LIMIT 1",
                    subscriptionId)
                != null
            || dsl.fetchOne(
                    "SELECT 1 FROM subscription_first_invoice_command_claims WHERE subscription_id = ? LIMIT 1",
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
    transaction();
    return dsl.fetchOne(
            """
            SELECT 1 FROM subscription_lifecycle_terminal_resolutions resolution
            JOIN subscription s ON s.subscription_id = resolution.subscription_id
               AND s.creation_request_id = resolution.creation_request_id
               AND s.current_receipt_request_id = resolution.resolution_request_id
            JOIN subscription_lifecycle_receipts receipt
              ON receipt.request_id = resolution.resolution_request_id
             AND receipt.subscription_id = resolution.subscription_id
             AND receipt.receipt_digest = resolution.receipt_digest
             AND receipt.subscription_row_version = resolution.result_row_version
            WHERE resolution.failed_request_id = ? AND resolution.subscription_id = ?
              AND resolution.creation_request_id = ? AND resolution.tenant_id = ?
              AND resolution.state = 'COMMITTED' AND receipt.status = 'canceled'
              AND s.account_uuid = ? AND s.superseded_at IS NULL AND s.status = 'canceled'
              AND s.terminal_resolution_id IS NOT NULL
            """,
            failedRequestId,
            invoice.subscriptionId(),
            invoice.creationRequestId(),
            invoice.tenantId(),
            invoice.ownerAccountId())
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
    intents.lockForLifecycle(invoice.creationRequestId(), expectedVersion);
    Instant validUntil =
        earlier(
            invoice.expiresAt(),
            reauthentication
                .issuedAt()
                .plusSeconds(
                    reauthentication.recentAgeSeconds() - reauthentication.maxClockSkewSeconds()));
    if (!now().isBefore(validUntil)) throw refused();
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
        utc(now()),
        utc(validUntil));
    dsl.execute(
        "INSERT INTO subscription_first_invoice_dispatches (request_id, subscription_id,"
            + " authorized_at) VALUES (?, ?, ?::timestamptz)",
        requestId,
        subscriptionId,
        utc(now()));
    Record original =
        Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT * FROM subscription_first_invoice_confirmations WHERE request_id = ?",
                requestId));
    retainAuthorization(original, invoice, requestId, 1, reauthentication, validUntil);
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
    requireCheckoutCurrent(invoice);
    requireAwaitingPayment(invoice, expectedVersion);
    Record fence = operationFence(subscriptionId, true);
    Record original =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE subscription_id = ? FOR UPDATE",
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
    Instant validUntil =
        earlier(
            invoice.expiresAt(),
            reauthentication
                .issuedAt()
                .plusSeconds(
                    reauthentication.recentAgeSeconds() - reauthentication.maxClockSkewSeconds()));
    if (!now().isBefore(validUntil)) throw refused();

    if (original == null) {
      if (expectedAuthorizationVersion != 0L
          || context.authorizationPurpose() != BillingAuthorizationPurpose.PRE_ROW_RENEWAL) {
        throw refused();
      }
      requireFenceMatches(fence, invoice, actor, context, null);
      dsl.execute(
          "INSERT INTO subscription_first_invoice_confirmations (request_id, subscription_id, account_uuid, tuple_digest, expected_row_version, "
              + "reauthentication_evidence_id, provider_idempotency_id, lifecycle_request_id, audit_event_id, consented_at, valid_until) "
              + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz)",
          requestId,
          subscriptionId,
          actor,
          invoice.digest(),
          expectedVersion,
          reauthentication.evidenceId(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          utc(now()),
          utc(validUntil));
      dsl.execute(
          "INSERT INTO subscription_first_invoice_dispatches (request_id, subscription_id, authorized_at) VALUES (?, ?, ?::timestamptz)",
          requestId,
          subscriptionId,
          utc(now()));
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
        utc(now()),
        utc(validUntil));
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

  private CurrentDispatch requireCurrentDispatch(ConfirmationDispatch prepared, UUID actor) {
    transaction();
    UUID requestId = prepared.requestId();
    Record row =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE request_id = ?",
            requestId);
    if (row == null) throw refused();
    var invoice = requireOwner(row.get("subscription_id", UUID.class), actor);
    var creation = requireCheckoutCurrent(invoice);
    requireAwaitingPayment(invoice, row.get("expected_row_version", Long.class));
    Record authorization = authorization(prepared.authorizationRequestId());
    if (authorization == null) throw refused();
    Instant validUntil = instant(authorization, "valid_until");
    if (!actor.equals(row.get("account_uuid", UUID.class))
        || !requestId.equals(authorization.get("request_id", UUID.class))
        || authorization.get("authorization_version", Long.class)
            != authorizationVersion(invoice.subscriptionId())
        || authorization.get("created_transaction_id", Long.class) == transactionId()
        || !invoice.digest().equals(row.get("tuple_digest", String.class))
        || !now().isBefore(validUntil)) throw refused();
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
    requireCheckoutCurrent(invoice);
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
        || !dispatch.validUntil().equals(validUntil)
        || !now().isBefore(validUntil)) throw refused();
    // Preserve the consent clock for the journal and enforce the transport budget with database
    // wall time. A claim requires the same headroom under the original bearer before spending the
    // only command permission. Fresh authorization is still required at the final dispatch guard.
    int inserted =
        dsl.execute(
            """
            INSERT INTO subscription_first_invoice_command_claims
                (request_id, subscription_id, authorization_request_id, claimed_at, transport_budget_millis)
            SELECT ?, ?, ?, ?::timestamptz, ?
            WHERE clock_timestamp() + (?::bigint * interval '1 millisecond')
                < LEAST(?::timestamptz, ?::timestamptz)
            ON CONFLICT (request_id) DO NOTHING
            """,
            dispatch.requestId(),
            invoice.subscriptionId(),
            dispatch.authorizationRequestId(),
            utc(now()),
            budgetMillis,
            budgetMillis,
            utc(validUntil),
            utc(Objects.requireNonNull(bearerExpiresAt)));
    return inserted == 1 ? new CommandClaim(dispatch) : null;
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
    var delay =
        Duration.between(
            AccountTenantCapacityRepository.databaseNow(dsl),
            observedAt.truncatedTo(ChronoUnit.MICROS));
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
    Instant authorizedAt = requireClaimTransportAvailable(dispatch, claim, actor, transportBudget);
    if (!authorizedAt.plus(transportBudget).isBefore(bearerExpiresAt)) throw refused();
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

  private AccountSubscriptionCreationRecord requireCheckoutCurrent(
      AccountHostingFirstInvoicePayment invoice) {
    var creation = intents.findCreation(invoice.creationRequestId()).orElseThrow();
    policies.requireUnchanged(invoice, creation.planQuote());
    if (!now().isBefore(invoice.expiresAt())) throw refused();
    return creation;
  }

  /**
   * Classifies the exact first intake using the immutable captured invoice and original consent.
   */
  public SignedClassification classifySignedEvent(VerifiedEvent verified) {
    transaction();
    if (!"payment_intent.succeeded".equals(verified.eventType()))
      return new SignedClassification(null, false);
    String intent =
        JSON.readTree(verified.rawPayload()).path("data").path("object").path("id").asText();
    Record row =
        dsl.fetchOne(
            "SELECT c.*, i.subscription_id AS original_subscription_id, "
                + "i.captured_at AS original_captured_at, intake.received_at AS first_received_at, "
                + "(s.status = 'canceled' OR "
                + "(s.status = 'provisioning' AND EXISTS (SELECT 1 FROM subscription_provisioning_work w "
                + "WHERE w.subscription_id = i.subscription_id AND w.request_id = i.creation_request_id "
                + "AND w.phase = 'AWAITING_PAYMENT'))) AS original_checkout_held "
                + "FROM subscription_first_invoices i JOIN subscription s USING (subscription_id) "
                + "LEFT JOIN subscription_first_invoice_confirmations c USING (subscription_id) "
                + "LEFT JOIN stripe_event_inbox intake ON intake.provider_event_id = ? "
                + "WHERE i.payment_intent_id = ?",
            verified.providerEventId(),
            intent);
    if (row == null) return new SignedClassification(null, false);
    var invoice = Objects.requireNonNull(find(row.get("original_subscription_id", UUID.class)));
    var capturedAt = row.get("original_captured_at", OffsetDateTime.class).toInstant();
    var consent = row.get("consented_at", OffsetDateTime.class);
    var firstReceivedAt = row.get("first_received_at", OffsetDateTime.class);
    if (verified.eventCreatedAtEpochSeconds() < capturedAt.getEpochSecond()) {
      // An exact event predating capture remains non-admitting reconciliation evidence.
      requireSignedTuple(verified, invoice);
      return new SignedClassification(null, true);
    }
    if (consent != null
        && firstReceivedAt != null
        && !firstReceivedAt.isBefore(consent)
        && verified.eventCreatedAtEpochSeconds() >= consent.toEpochSecond()) {
      requireSignedTuple(verified, invoice);
      return new SignedClassification(dispatch(row, invoice, false, false), false);
    }
    if (!Boolean.TRUE.equals(row.get("original_checkout_held", Boolean.class)))
      return new SignedClassification(null, false);
    // Local capture time does not change the identity of an already-existing provider intent.
    requireSignedTuple(verified, invoice);
    return new SignedClassification(null, true);
  }

  public boolean hasSignedFirstInvoiceLinkage(VerifiedEvent verified) {
    transaction();
    if (!"payment_intent.succeeded".equals(verified.eventType())) return false;
    String intent =
        JSON.readTree(verified.rawPayload()).path("data").path("object").path("id").asText();
    Record row =
        dsl.fetchOne(
            "SELECT subscription_id, captured_at FROM subscription_first_invoices WHERE payment_intent_id = ?",
            intent);
    if (row == null) return false;
    var invoice = Objects.requireNonNull(find(row.get("subscription_id", UUID.class)));
    if (verified.eventCreatedAtEpochSeconds() >= instant(row, "captured_at").getEpochSecond()) {
      requireSignedTuple(verified, instant(row, "captured_at"), invoice);
    }
    return true;
  }

  public record SignedClassification(ConfirmationDispatch candidate, boolean reconciliationOnly) {}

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
    var object = JSON.readTree(verified.rawPayload()).path("data").path("object");
    Record row =
        dsl.fetchOne(
            "SELECT i.subscription_id, i.captured_at FROM subscription_first_invoices i "
                + "JOIN subscription s USING (subscription_id) "
                + "WHERE i.payment_intent_id = ? AND s.status <> 'canceled' "
                + "AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_confirmations c "
                + "WHERE c.subscription_id = i.subscription_id) "
                + "AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_completions c "
                + "WHERE c.subscription_id = i.subscription_id) FOR UPDATE OF s",
            object.path("id").asText());
    if (row == null) return null;
    var invoice = Objects.requireNonNull(find(row.get("subscription_id", UUID.class)));
    if (verified.eventCreatedAtEpochSeconds() < instant(row, "captured_at").getEpochSecond()) {
      return null;
    }
    requireSignedTuple(verified, instant(row, "captured_at"), invoice);
    var intake = new StripeEventInboxRepository(dsl).retainOrReplay(verified);
    dsl.execute(
        "INSERT INTO subscription_first_invoice_unconsented_paid_events "
            + "(provider_event_id, subscription_id, creation_request_id, tuple_digest, event_payload_digest) "
            + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (provider_event_id) DO NOTHING",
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
    var object = JSON.readTree(verified.rawPayload()).path("data").path("object");
    Record row =
        dsl.fetchOne(
            "SELECT i.subscription_id, i.captured_at FROM subscription_first_invoices i "
                + "JOIN subscription s USING (subscription_id) "
                + "WHERE i.payment_intent_id = ? AND s.status = 'canceled' "
                + "AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_confirmations c "
                + "WHERE c.subscription_id = i.subscription_id)",
            object.path("id").asText());
    if (row == null) return null;
    var invoice = Objects.requireNonNull(find(row.get("subscription_id", UUID.class)));
    if (verified.eventCreatedAtEpochSeconds() < instant(row, "captured_at").getEpochSecond()) {
      return null;
    }
    requireSignedTuple(verified, instant(row, "captured_at"), invoice);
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
    JsonNode object = JSON.readTree(verified.rawPayload()).path("data").path("object");
    Record subscription =
        dsl.fetchOne(
            "SELECT s.subscription_id FROM subscription s JOIN subscription_first_invoices i USING (subscription_id) "
                + "WHERE i.payment_intent_id = ? FOR UPDATE OF s",
            object.path("id").asText());
    if (subscription == null) throw refused();
    UUID subscriptionId = subscription.get("subscription_id", UUID.class);
    Record row =
        dsl.fetchOne(
            "SELECT * FROM subscription_first_invoice_confirmations WHERE subscription_id = ? FOR UPDATE",
            subscriptionId);
    var invoice = Objects.requireNonNull(find(subscriptionId));
    Instant consentedAt = null;
    if (row == null) {
      var canceled = unconsentedCanceledInvoice(verified);
      if (!invoice.equals(canceled)) throw refused();
    } else {
      requireSignedTuple(verified, row, invoice);
      consentedAt = instant(row, "consented_at");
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
        || observed.readStartedAt().isBefore(verified.receivedAt())
        || !isFreshObservation(observed, clock.instant())) throw refused();
    var dispatch = row == null ? null : dispatch(row, invoice, true, false);
    UUID conflict =
        new AccountHostingFirstInvoicePaymentConflictRepository(dsl)
            .retainIfCanceled(verified, invoice, dispatch, observed, consentedAt);
    if (conflict != null) {
      return new SignedOutcome(dispatch, conflict);
    }
    if (dispatch == null) throw refused();
    var intake = new StripeEventInboxRepository(dsl).retainOrReplay(verified);
    if (consentedAt == null
        || intake.receivedAt().isBefore(consentedAt)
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

  public record SignedOutcome(ConfirmationDispatch dispatch, UUID conflictRequestId) {
    public boolean latePaidConflict() {
      return conflictRequestId != null;
    }
  }

  private static void requireSignedTuple(
      VerifiedEvent verified, AccountHostingFirstInvoicePayment invoice) {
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
        || invoice.livemode() != verified.livemode()) throw refused();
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
    Instant consentFloor = consentedAt.toInstant();
    if (invoice.capturedAt().isAfter(consentFloor)) consentFloor = invoice.capturedAt();
    requireSignedTuple(verified, consentFloor, invoice);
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
