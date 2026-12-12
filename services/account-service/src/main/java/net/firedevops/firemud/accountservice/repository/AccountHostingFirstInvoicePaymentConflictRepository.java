package net.firedevops.firemud.accountservice.repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.Observation;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier.VerifiedEvent;
import net.firedevops.firemud.accountservice.client.StripeVerifiedPaymentIntent;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Account-owned immutable record of a verified payment succeeding after retained cancellation. */
final class AccountHostingFirstInvoicePaymentConflictRepository {
  private static final String TABLE = "subscription_first_invoice_late_paid_conflicts";
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final DSLContext dsl;

  AccountHostingFirstInvoicePaymentConflictRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl, "DSLContext is required");
  }

  boolean hasOwnerConflict(AccountHostingFirstInvoicePayment invoice, UUID confirmationRequestId) {
    requireTransaction();
    return dsl.fetchExists(
        dsl.selectOne()
            .from(TABLE + " conflict")
            .join("subscription s")
            .on("s.subscription_id = conflict.subscription_id")
            .where(
                """
                s.subscription_id = ? AND s.account_uuid = ? AND s.status = 'canceled'
                  AND s.superseded_at IS NULL
                  AND conflict.request_id IS NOT DISTINCT FROM CAST(? AS uuid)
                  AND conflict.tuple_digest = ?
                  AND EXISTS (
                    SELECT 1
                    FROM subscription_provider_terminal_resolutions terminal
                    JOIN subscription_lifecycle_observations observation
                      ON observation.evidence_digest = terminal.evidence_digest
                    JOIN subscription_lifecycle_receipts original_receipt
                      ON (original_receipt.request_id, original_receipt.attempt_id,
                          original_receipt.observation_digest)
                       = (observation.request_id, observation.attempt_id, observation.evidence_digest)
                    WHERE terminal.resolution_id = s.terminal_resolution_id
                      AND terminal.subscription_id = s.subscription_id
                      AND terminal.request_id = conflict.creation_request_id
                      AND terminal.outcome = 'CANCELED'
                      AND terminal.provider_subscription_id = conflict.provider_subscription_id
                      AND original_receipt.subscription_id = s.subscription_id
                      AND original_receipt.status = 'canceled'
                      AND original_receipt.provider_subscription_id = conflict.provider_subscription_id
                      AND original_receipt.request_id = conflict.cancellation_request_id
                      AND original_receipt.receipt_digest = conflict.cancellation_receipt_digest
                      AND original_receipt.subscription_row_version = conflict.cancellation_row_version
                      AND original_receipt.committed_transaction_id
                          = conflict.cancellation_committed_transaction_id
                  )
                  AND EXISTS (
                    SELECT 1
                    FROM subscription_lifecycle_operations current_operation
                    JOIN subscription_lifecycle_receipts current_receipt
                      ON current_receipt.request_id = current_operation.request_id
                      AND current_receipt.subscription_id = current_operation.subscription_id
                    WHERE current_operation.request_id = s.current_receipt_request_id
                      AND current_operation.subscription_id = s.subscription_id
                      AND current_operation.state = 'COMMITTED'
                      AND current_receipt.status = 'canceled'
                      AND current_receipt.subscription_row_version = s.row_version
                      AND current_receipt.subscription_row_version >= conflict.cancellation_row_version
                      AND current_operation.provider_subscription_id = conflict.provider_subscription_id
                      AND current_receipt.provider_subscription_id = conflict.provider_subscription_id
                  )
                """,
                invoice.subscriptionId(),
                invoice.ownerAccountId(),
                confirmationRequestId,
                invoice.digest()));
  }

  /**
   * Returns the retained operator request for an exact event replay or an event linked to that
   * conflict. The cancellation record remains addressable after its subscription row is superseded.
   */
  UUID retainedConflictRequestId(VerifiedEvent verified) {
    requireTransaction();
    Objects.requireNonNull(verified, "verified Stripe event is required");
    Record preCancellation =
        dsl.fetchOne(
            "SELECT conflict.creation_request_id AS request_id, conflict.event_payload_digest, "
                + "account_stripe_event_evidence(inbox)::text AS signed_evidence, inbox.payload_sha256, inbox.event_type, "
                + "inbox.provider_created_at_epoch_seconds, inbox.provider_api_version, inbox.livemode "
                + "FROM subscription_first_invoice_unconsented_paid_events conflict "
                + "JOIN stripe_event_inbox inbox USING (provider_event_id) WHERE provider_event_id = ?",
            verified.providerEventId());
    if (preCancellation != null) {
      requireExactEvent(verified, preCancellation);
      return preCancellation.get("request_id", UUID.class);
    }
    Record row =
        dsl.fetchOne(
            "SELECT COALESCE(conflict.request_id, conflict.cancellation_request_id) AS request_id, "
                + "conflict.event_payload_digest, account_stripe_event_evidence(inbox)::text AS signed_evidence, "
                + "inbox.payload_sha256, inbox.event_type, inbox.provider_created_at_epoch_seconds, "
                + "inbox.provider_api_version, inbox.livemode, inbox.received_at, "
                + "confirmation.consented_at FROM "
                + TABLE
                + " conflict JOIN stripe_event_inbox inbox USING (provider_event_id) "
                + "LEFT JOIN subscription_first_invoice_confirmations confirmation "
                + "ON (confirmation.request_id, confirmation.subscription_id) = "
                + "(conflict.request_id, conflict.subscription_id) "
                + "WHERE conflict.provider_event_id = ?",
            verified.providerEventId());
    if (row != null) {
      requireExactEvent(verified, row);
      return predatesConsent(verified, row) ? null : row.get("request_id", UUID.class);
    }
    Record related =
        dsl.fetchOne(
            "SELECT COALESCE(conflict.request_id, conflict.cancellation_request_id) AS request_id, "
                + "related.event_payload_digest, account_stripe_event_evidence(inbox)::text AS signed_evidence, inbox.payload_sha256, inbox.event_type, "
                + "inbox.provider_created_at_epoch_seconds, inbox.provider_api_version, inbox.livemode, "
                + "inbox.received_at, confirmation.consented_at, "
                + "account_stripe_event_evidence(original_inbox)::text AS original_signed_evidence "
                + "FROM subscription_first_invoice_late_paid_conflict_events related "
                + "JOIN "
                + TABLE
                + " conflict ON conflict.provider_event_id = related.conflict_provider_event_id "
                + "JOIN stripe_event_inbox inbox ON inbox.provider_event_id = related.provider_event_id "
                + "JOIN stripe_event_inbox original_inbox ON original_inbox.provider_event_id = conflict.provider_event_id "
                + "LEFT JOIN subscription_first_invoice_confirmations confirmation "
                + "ON (confirmation.request_id, confirmation.subscription_id) = "
                + "(conflict.request_id, conflict.subscription_id) "
                + "WHERE related.provider_event_id = ?",
            verified.providerEventId());
    if (related != null) {
      requireExactEvent(verified, related);
      if (!samePaidIntentTuple(related.get("original_signed_evidence", String.class), verified))
        throw refused();
      return predatesConsent(verified, related) ? null : related.get("request_id", UUID.class);
    }
    Record linkedReplay = linkedReplay(verified);
    if (linkedReplay == null) return null;
    requireExactEvent(verified, linkedReplay);
    if (predatesConsent(verified, linkedReplay)) {
      // A replay link is not a substitute for consent; leave historical pre-consent events
      // pending for read-only reconciliation.
      return null;
    }
    if (!samePaidIntentTuple(
        linkedReplay.get("original_signed_evidence", String.class), verified)) {
      throw refused();
    }
    return linkedReplay.get("request_id", UUID.class);
  }

  boolean hasPreConsentReplay(VerifiedEvent verified) {
    requireTransaction();
    Record linkedReplay = linkedReplay(verified);
    if (linkedReplay == null) return false;
    requireExactEvent(verified, linkedReplay);
    if (!samePaidIntentTuple(
        linkedReplay.get("original_signed_evidence", String.class), verified)) {
      throw refused();
    }
    return predatesConsent(verified, linkedReplay);
  }

  private static boolean predatesConsent(VerifiedEvent verified, Record retained) {
    OffsetDateTime consent = retained.get("consented_at", OffsetDateTime.class);
    return consent != null
        && (verified.eventCreatedAtEpochSeconds() <= consent.toEpochSecond()
            || retained.get("received_at", OffsetDateTime.class).isBefore(consent));
  }

  private Record linkedReplay(VerifiedEvent verified) {
    return dsl.fetchOne(
        "SELECT COALESCE(conflict.request_id, conflict.cancellation_request_id) AS request_id, "
            + "replay.event_payload_digest, account_stripe_event_evidence(inbox)::text AS signed_evidence, inbox.payload_sha256, "
            + "inbox.event_type, inbox.provider_created_at_epoch_seconds, "
            + "inbox.provider_api_version, inbox.livemode, inbox.received_at, confirmation.consented_at, "
            + "account_stripe_event_evidence(original_inbox)::text AS original_signed_evidence "
            + "FROM subscription_first_invoice_late_paid_event_replays replay "
            + "JOIN "
            + TABLE
            + " conflict USING (subscription_id) "
            + "JOIN stripe_event_inbox inbox ON inbox.provider_event_id = replay.provider_event_id "
            + "LEFT JOIN subscription_first_invoice_confirmations confirmation "
            + "ON confirmation.request_id = conflict.request_id "
            + "AND confirmation.subscription_id = conflict.subscription_id "
            + "JOIN stripe_event_inbox original_inbox "
            + "ON original_inbox.provider_event_id = conflict.provider_event_id "
            + "WHERE replay.provider_event_id = ?",
        verified.providerEventId());
  }

  /** Checks an exact retained cancellation result while the caller holds the subscription lock. */
  UUID retainedConflictForInvoice(
      VerifiedEvent verified,
      AccountHostingFirstInvoicePayment invoice,
      ConfirmationDispatch candidate) {
    requireWritableTransaction();
    UUID replayRequestId = retainedConflictRequestId(verified);
    if (replayRequestId != null) {
      if (!retainedEventBelongsToInvoice(verified.providerEventId(), invoice.subscriptionId())
          || (candidate != null
              && (!candidate.requestId().equals(replayRequestId)
                  || !candidate.invoice().subscriptionId().equals(invoice.subscriptionId())
                  || !candidate.invoice().digest().equals(invoice.digest())))) throw refused();
      return replayRequestId;
    }
    return null;
  }

  /**
   * Retains a paid conflict only when the same Account subscription is already canceled by its
   * exact committed unpaid-first-invoice receipt. The payment owner has already verified the signed
   * tuple and provider readback. Null leaves its existing fulfillment path in charge.
   */
  UUID retainIfCanceled(
      VerifiedEvent verified,
      AccountHostingFirstInvoicePayment invoice,
      ConfirmationDispatch candidate,
      Observation observed,
      Instant consentedAt,
      boolean observationFresh) {
    requireWritableTransaction();
    Objects.requireNonNull(verified, "verified Stripe event is required");
    Objects.requireNonNull(invoice, "retained first invoice is required");

    Record current =
        dsl.fetchOne(
            "SELECT status, provider_subscription_id, current_receipt_request_id, "
                + "lifecycle_inflight_request_id "
                + "FROM subscription WHERE subscription_id = ? FOR UPDATE",
            invoice.subscriptionId());
    if (current == null) throw refused();
    if (!"canceled".equals(current.get("status", String.class))) return null;
    if (current.get("current_receipt_request_id", UUID.class) == null
        || current.get("lifecycle_inflight_request_id", UUID.class) != null
        || !invoice
            .providerSubscriptionId()
            .equals(current.get("provider_subscription_id", String.class))) throw refused();

    Record cancellation = exactCommittedCancellation(invoice);
    if (cancellation == null) return null;

    String originalConflictEventId = existingConflictEventId(invoice.subscriptionId());
    if (!observationFresh && (candidate == null || originalConflictEventId == null))
      throw refused();

    // The signed event has already been retained by webhook intake in the usual path. Retaining
    // here as well keeps this owner safe when called directly, while an altered duplicate payload
    // cannot be rebound to the first immutable inbox receipt.
    StripeEventInboxRecord intake = new StripeEventInboxRepository(dsl).retainOrReplay(verified);
    if ((consentedAt != null && intake.receivedAt().isBefore(consentedAt))
        || !Objects.equals(intake.successfulPaymentIntent(), verified.successfulPaymentIntent()))
      throw refused();

    int inserted;
    if (originalConflictEventId != null) {
      requireMatchingSubscriptionConflict(
          findSubscriptionConflict(invoice.subscriptionId()),
          invoice,
          candidate,
          cancellation,
          verified);
      if (candidate != null) {
        if (!observationFresh) {
          throw new AccountHostingFirstInvoicePaymentRepository
              .LatePaidReplayObservationUnavailable();
        }
        // Recheck the same payment observation at the new-link statement after intake
        // and conflict matching. An exact retained link still replays without fresh evidence.
        boolean observationUsable =
            Boolean.TRUE.equals(
                dsl.fetchSingle(
                        """
                        WITH observation_clock AS MATERIALIZED (
                          SELECT clock_timestamp() AS checked_at
                        ), usable AS (
                          SELECT checked_at >= ?::timestamptz AND checked_at < ?::timestamptz AS valid
                          FROM observation_clock
                        ), linked AS (
                          INSERT INTO subscription_first_invoice_late_paid_event_replays
                              (provider_event_id, subscription_id, event_payload_digest)
                          SELECT ?::text, ?::uuid, ?::text FROM usable WHERE valid
                          ON CONFLICT (provider_event_id) DO NOTHING
                        )
                        SELECT valid FROM usable
                        """,
                        utcMicros(observed.observedAt()),
                        utcMicros(observed.readStartedAt().plusSeconds(20)),
                        intake.providerEventId(),
                        invoice.subscriptionId(),
                        intake.payloadSha256())
                    .get(0, Boolean.class));
        UUID retainedRequestId = retainedConflictRequestId(verified);
        if (!candidate.requestId().equals(retainedRequestId)) {
          if (retainedRequestId == null && !observationUsable) {
            throw new AccountHostingFirstInvoicePaymentRepository
                .LatePaidReplayObservationUnavailable();
          }
          throw refused();
        }
        return candidate.requestId();
      }
      inserted =
          dsl.execute(
              "INSERT INTO subscription_first_invoice_late_paid_conflict_events "
                  + "(provider_event_id, conflict_provider_event_id, event_payload_digest, "
                  + "provider_subscription_id, provider_customer_id, provider_payment_method_id, "
                  + "provider_price_id, provider_quantity, amount, currency, livemode, observed_status, "
                  + "observation_read_started_at, observation_observed_at, observation_expires_at) "
                  + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz, "
                  + "?::timestamptz) ON CONFLICT DO NOTHING",
              intake.providerEventId(),
              originalConflictEventId,
              intake.payloadSha256(),
              observed.providerSubscriptionId(),
              observed.providerCustomerId(),
              observed.providerPaymentMethodId(),
              observed.providerPriceId(),
              observed.providerQuantity(),
              observed.amount(),
              observed.currency(),
              observed.livemode(),
              observed.status(),
              utcMicros(observed.readStartedAt()),
              utcMicros(observed.observedAt()),
              utcMicros(observed.readStartedAt().plusSeconds(20)));
      if (inserted == 0
          && !retainedEventBelongsToInvoice(intake.providerEventId(), invoice.subscriptionId())) {
        throw refused();
      }
      if (inserted == 0) {
        requireMatchingRelatedEvent(
            intake.providerEventId(),
            originalConflictEventId,
            intake.payloadSha256(),
            invoice,
            observed);
      }
    } else {
      inserted =
          dsl.execute(
              "INSERT INTO "
                  + TABLE
                  + " (subscription_id, request_id, lifecycle_request_id, creation_request_id, tuple_digest, "
                  + "invoice_id, payment_intent_id, provider_event_id, event_payload_digest, provider_subscription_id, "
                  + "provider_customer_id, provider_payment_method_id, provider_price_id, provider_quantity, amount, "
                  + "currency, livemode, observed_status, observation_read_started_at, observation_observed_at, "
                  + "observation_expires_at, cancellation_request_id, cancellation_receipt_digest, "
                  + "cancellation_row_version, cancellation_committed_transaction_id) "
                  + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, "
                  + "?::timestamptz, ?::timestamptz, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
              invoice.subscriptionId(),
              candidate == null ? null : candidate.requestId(),
              candidate == null ? null : candidate.lifecycleRequestId(),
              invoice.creationRequestId(),
              invoice.digest(),
              invoice.invoiceId(),
              invoice.paymentIntentId(),
              intake.providerEventId(),
              intake.payloadSha256(),
              observed.providerSubscriptionId(),
              observed.providerCustomerId(),
              observed.providerPaymentMethodId(),
              observed.providerPriceId(),
              observed.providerQuantity(),
              observed.amount(),
              observed.currency(),
              observed.livemode(),
              observed.status(),
              utcMicros(observed.readStartedAt()),
              utcMicros(observed.observedAt()),
              utcMicros(observed.readStartedAt().plusSeconds(20)),
              cancellation.get("cancellation_request_id", UUID.class),
              cancellation.get("cancellation_receipt_digest", String.class),
              cancellation.get("cancellation_row_version", Long.class),
              cancellation.get("cancellation_committed_transaction_id", Long.class));
      if (inserted == 0) {
        requireMatchingSubscriptionConflict(
            findSubscriptionConflict(invoice.subscriptionId()),
            invoice,
            candidate,
            cancellation,
            verified);
      }
    }
    UUID retainedRequestId = retainedConflictRequestId(verified);
    UUID expectedRequestId =
        candidate != null
            ? candidate.requestId()
            : originalConflictEventId == null
                ? cancellation.get("cancellation_request_id", UUID.class)
                : retainedRequestId;
    if ((inserted != 0 && inserted != 1)
        || retainedRequestId == null
        || !expectedRequestId.equals(retainedRequestId)) throw refused();
    return retainedRequestId;
  }

  private String existingConflictEventId(UUID subscriptionId) {
    Record row =
        dsl.fetchOne(
            "SELECT provider_event_id FROM " + TABLE + " WHERE subscription_id = ?",
            subscriptionId);
    return row == null ? null : row.get("provider_event_id", String.class);
  }

  private boolean retainedEventBelongsToInvoice(String providerEventId, UUID subscriptionId) {
    return dsl.fetchOne(
            "SELECT retained.subscription_id FROM ("
                + "SELECT subscription_id FROM "
                + TABLE
                + " WHERE provider_event_id = ? UNION ALL "
                + "SELECT subscription_id FROM subscription_first_invoice_late_paid_event_replays "
                + "WHERE provider_event_id = ? UNION ALL "
                + "SELECT conflict.subscription_id FROM subscription_first_invoice_late_paid_conflict_events related "
                + "JOIN "
                + TABLE
                + " conflict ON conflict.provider_event_id = related.conflict_provider_event_id "
                + "WHERE related.provider_event_id = ?) retained WHERE retained.subscription_id = ?",
            providerEventId,
            providerEventId,
            providerEventId,
            subscriptionId)
        != null;
  }

  private void requireMatchingRelatedEvent(
      String providerEventId,
      String conflictProviderEventId,
      String payloadDigest,
      AccountHostingFirstInvoicePayment invoice,
      Observation observed) {
    Record retained =
        dsl.fetchOne(
            "SELECT related.conflict_provider_event_id, related.event_payload_digest, "
                + "related.provider_subscription_id, related.provider_customer_id, "
                + "related.provider_payment_method_id, related.provider_price_id, "
                + "related.provider_quantity, related.amount, related.currency, related.livemode, "
                + "related.observed_status, related.observation_read_started_at, "
                + "related.observation_observed_at, related.observation_expires_at, "
                + "conflict.subscription_id, conflict.creation_request_id, conflict.tuple_digest "
                + "FROM subscription_first_invoice_late_paid_conflict_events related JOIN "
                + TABLE
                + " conflict ON conflict.provider_event_id = related.conflict_provider_event_id "
                + "WHERE related.provider_event_id = ?",
            providerEventId);
    if (retained == null
        || !conflictProviderEventId.equals(retained.get("conflict_provider_event_id", String.class))
        || !payloadDigest.equals(retained.get("event_payload_digest", String.class))
        || !invoice.subscriptionId().equals(retained.get("subscription_id", UUID.class))
        || !invoice.creationRequestId().equals(retained.get("creation_request_id", UUID.class))
        || !invoice.digest().equals(retained.get("tuple_digest", String.class))
        || !observed
            .providerSubscriptionId()
            .equals(retained.get("provider_subscription_id", String.class))
        || !observed.providerCustomerId().equals(retained.get("provider_customer_id", String.class))
        || !observed
            .providerPaymentMethodId()
            .equals(retained.get("provider_payment_method_id", String.class))
        || !observed.providerPriceId().equals(retained.get("provider_price_id", String.class))
        || observed.providerQuantity() != retained.get("provider_quantity", Integer.class)
        || observed.amount() != retained.get("amount", Long.class)
        || !observed.currency().equals(retained.get("currency", String.class))
        || observed.livemode() != retained.get("livemode", Boolean.class)
        || !observed.status().equals(retained.get("observed_status", String.class))
        || !utcMicros(observed.readStartedAt())
            .equals(retained.get("observation_read_started_at", OffsetDateTime.class))
        || !utcMicros(observed.observedAt())
            .equals(retained.get("observation_observed_at", OffsetDateTime.class))
        || !utcMicros(observed.readStartedAt().plusSeconds(20))
            .equals(retained.get("observation_expires_at", OffsetDateTime.class))) throw refused();
  }

  private Record findSubscriptionConflict(UUID subscriptionId) {
    return dsl.fetchOne(
        "SELECT conflict.request_id, conflict.lifecycle_request_id, conflict.creation_request_id, "
            + "conflict.tuple_digest, conflict.cancellation_request_id, "
            + "conflict.cancellation_receipt_digest, conflict.cancellation_row_version, "
            + "conflict.cancellation_committed_transaction_id, conflict.event_payload_digest, "
            + "account_stripe_event_evidence(inbox)::text AS signed_evidence, "
            + "inbox.payload_sha256 FROM "
            + TABLE
            + " conflict LEFT JOIN stripe_event_inbox inbox USING (provider_event_id) "
            + "WHERE conflict.subscription_id = ?",
        subscriptionId);
  }

  private static void requireMatchingSubscriptionConflict(
      Record winner,
      AccountHostingFirstInvoicePayment invoice,
      ConfirmationDispatch candidate,
      Record cancellation,
      VerifiedEvent verified) {
    if (winner == null
        || !Objects.equals(
            candidate == null ? null : candidate.requestId(), winner.get("request_id", UUID.class))
        || !Objects.equals(
            candidate == null ? null : candidate.lifecycleRequestId(),
            winner.get("lifecycle_request_id", UUID.class))
        || !invoice.creationRequestId().equals(winner.get("creation_request_id", UUID.class))
        || !invoice.digest().equals(winner.get("tuple_digest", String.class))
        || !Objects.equals(
            cancellation.get("cancellation_request_id", UUID.class),
            winner.get("cancellation_request_id", UUID.class))
        || !Objects.equals(
            cancellation.get("cancellation_receipt_digest", String.class),
            winner.get("cancellation_receipt_digest", String.class))
        || !Objects.equals(
            cancellation.get("cancellation_row_version", Long.class),
            winner.get("cancellation_row_version", Long.class))
        || !Objects.equals(
            cancellation.get("cancellation_committed_transaction_id", Long.class),
            winner.get("cancellation_committed_transaction_id", Long.class))) throw refused();
    String retainedEvidence = winner.get("signed_evidence", String.class);
    String digest = winner.get("payload_sha256", String.class);
    if (retainedEvidence == null
        || !digest.equals(winner.get("event_payload_digest", String.class))
        || !signedSuccessTuple(retainedEvidence)
            .payment()
            .equals(signedSuccessTuple(verified).payment())) throw refused();
  }

  private Record exactCommittedCancellation(AccountHostingFirstInvoicePayment invoice) {
    return dsl.fetchOne(
        "SELECT operation.request_id AS cancellation_request_id, receipt.receipt_digest AS cancellation_receipt_digest, "
            + "receipt.subscription_row_version AS cancellation_row_version, "
            + "receipt.committed_transaction_id AS cancellation_committed_transaction_id "
            + "FROM subscription s "
            + "JOIN subscription_provisioning_work work ON work.request_id = ? AND work.subscription_id = s.subscription_id "
            + "JOIN subscription_first_invoices first_invoice ON first_invoice.subscription_id = s.subscription_id "
            + "JOIN subscription_provider_terminal_resolutions terminal ON terminal.resolution_id = s.terminal_resolution_id "
            + "AND terminal.subscription_id = s.subscription_id "
            + "JOIN subscription_lifecycle_observations observation ON observation.evidence_digest = terminal.evidence_digest "
            + "JOIN subscription_lifecycle_receipts receipt ON receipt.request_id = observation.request_id "
            + "AND receipt.attempt_id = observation.attempt_id AND receipt.observation_digest = observation.evidence_digest "
            + "JOIN subscription_lifecycle_operations operation ON operation.request_id = receipt.request_id "
            + "AND operation.subscription_id = receipt.subscription_id "
            + "WHERE s.subscription_id = ? AND s.status = 'canceled' "
            + "AND (first_invoice.creation_request_id, first_invoice.tenant_id, first_invoice.tuple_digest, "
            + "first_invoice.invoice_id, first_invoice.payment_intent_id, first_invoice.provider_subscription_id, "
            + "first_invoice.provider_customer_id, first_invoice.provider_payment_method_id, first_invoice.provider_price_id, "
            + "first_invoice.provider_quantity, first_invoice.amount, first_invoice.currency, first_invoice.quote_digest, first_invoice.livemode) "
            + "= (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "AND operation.state = 'COMMITTED' AND operation.provisioning_attempt_id IS NULL "
            + "AND operation.creation_request_id = first_invoice.creation_request_id "
            + "AND operation.tenant_id = first_invoice.tenant_id "
            + "AND operation.provider_subscription_id = first_invoice.provider_subscription_id "
            + "AND receipt.status = 'canceled' AND receipt.provider_subscription_id = first_invoice.provider_subscription_id "
            + "AND receipt.subscription_row_version <= s.row_version "
            + "AND EXISTS (SELECT 1 FROM subscription_lifecycle_operations current_operation "
            + "JOIN subscription_lifecycle_receipts current_receipt ON current_receipt.request_id = current_operation.request_id "
            + "AND current_receipt.subscription_id = current_operation.subscription_id "
            + "WHERE current_operation.request_id = s.current_receipt_request_id "
            + "AND current_operation.subscription_id = s.subscription_id AND current_operation.state = 'COMMITTED' "
            + "AND current_operation.provider_subscription_id = first_invoice.provider_subscription_id "
            + "AND current_receipt.status = 'canceled' AND current_receipt.provider_subscription_id = first_invoice.provider_subscription_id "
            + "AND current_receipt.subscription_row_version >= receipt.subscription_row_version "
            + "AND current_receipt.subscription_row_version <= s.row_version "
            + "AND (s.superseded_at IS NOT NULL OR current_receipt.subscription_row_version = s.row_version) "
            + "AND current_receipt.committed_transaction_id <> txid_current()) "
            + "AND work.phase = 'CANCELED' AND work.last_attempt_id IS NOT NULL "
            + "AND terminal.request_id = first_invoice.creation_request_id AND terminal.outcome = 'CANCELED' "
            + "AND terminal.provider_subscription_id = first_invoice.provider_subscription_id "
            + "AND observation.raw_status IN ('canceled', 'incomplete_expired') "
            + "AND EXISTS (SELECT 1 FROM subscription_instrument_reservations reservation "
            + "WHERE reservation.subscription_id = s.subscription_id AND reservation.request_id = first_invoice.creation_request_id "
            + "AND reservation.terminal_resolution_id = terminal.resolution_id AND reservation.released_at IS NOT NULL) "
            + "AND convert_from(operation.request_payload, 'UTF8')::jsonb->>'schemaVersion' = ? "
            + "AND receipt.committed_transaction_id <> txid_current()",
        invoice.creationRequestId(),
        invoice.subscriptionId(),
        invoice.creationRequestId(),
        invoice.tenantId(),
        invoice.digest(),
        invoice.invoiceId(),
        invoice.paymentIntentId(),
        invoice.providerSubscriptionId(),
        invoice.providerCustomerId(),
        invoice.providerPaymentMethodId(),
        invoice.providerPriceId(),
        invoice.providerQuantity(),
        invoice.amount(),
        invoice.currency(),
        invoice.quoteDigest(),
        invoice.livemode(),
        "account-hosting-unpaid-first-invoice-cancellation/v1");
  }

  private static void requireExactEvent(VerifiedEvent verified, Record row) {
    String retainedEvidence = row.get("signed_evidence", String.class);
    if (!"payment_intent.succeeded".equals(verified.eventType())
        || !row.get("payload_sha256", String.class)
            .equals(row.get("event_payload_digest", String.class))
        || !verified.eventType().equals(row.get("event_type", String.class))
        || verified.eventCreatedAtEpochSeconds()
            != row.get("provider_created_at_epoch_seconds", Long.class)
        || !Objects.equals(
            verified.providerApiVersion(), row.get("provider_api_version", String.class))
        || verified.livemode() != row.get("livemode", Boolean.class)
        || retainedEvidence == null
        || !signedSuccessTuple(retainedEvidence).equals(signedSuccessTuple(verified)))
      throw refused();
  }

  private static SignedSuccessTuple signedSuccessTuple(VerifiedEvent verified) {
    if (!"payment_intent.succeeded".equals(verified.eventType())) throw refused();
    return new SignedSuccessTuple(
        verified.providerEventId(),
        verified.eventCreatedAtEpochSeconds(),
        verified.providerApiVersion(),
        signedPaymentTuple(verified.livemode(), verified.successfulPaymentIntent()));
  }

  private static SignedPaymentTuple signedPaymentTuple(
      boolean eventLivemode, StripeVerifiedPaymentIntent payment) {
    if (payment == null
        || !"payment_intent".equals(payment.object())
        || !"succeeded".equals(payment.status())
        || !nonblank(payment.id())
        || !nonblank(payment.customer())
        || !nonblank(payment.paymentMethod())
        || !(payment.amount() instanceof Long amount)
        || !(payment.amountReceived() instanceof Long amountReceived)
        || !nonblank(payment.currency())
        || payment.livemode() == null) throw refused();
    return new SignedPaymentTuple(
        eventLivemode,
        payment.id(),
        payment.customer(),
        payment.paymentMethod(),
        amount,
        amountReceived,
        payment.currency(),
        payment.livemode());
  }

  private static boolean nonblank(String value) {
    return value != null && !value.isBlank();
  }

  private static boolean samePaidIntentTuple(String retainedEvidence, VerifiedEvent incoming) {
    return retainedEvidence != null
        && signedSuccessTuple(retainedEvidence)
            .payment()
            .equals(signedSuccessTuple(incoming).payment());
  }

  private static SignedSuccessTuple signedSuccessTuple(String payload) {
    try {
      JsonNode event = JSON.readTree(payload);
      if (event == null || !event.isObject() || !event.path("data").isObject()) throw refused();
      JsonNode object = event.path("data").path("object");
      if (!object.isObject()) throw refused();
      JsonNode eventId = event.path("id");
      JsonNode eventType = event.path("type");
      JsonNode created = event.path("created");
      JsonNode apiVersion = event.path("api_version");
      JsonNode eventLivemode = event.path("livemode");
      if (!text(eventId)
          || !"payment_intent.succeeded".equals(eventType.asText())
          || !created.isIntegralNumber()
          || !created.canConvertToLong()
          || !(apiVersion.isMissingNode() || apiVersion.isNull() || apiVersion.isTextual())
          || !eventLivemode.isBoolean()) throw refused();
      return new SignedSuccessTuple(
          eventId.asText(),
          created.asLong(),
          apiVersion.isTextual() ? apiVersion.asText() : null,
          signedPaymentTuple(
              eventLivemode.asBoolean(), StripeVerifiedPaymentIntent.fromJson(object.toString())));
    } catch (JacksonException | IllegalArgumentException malformed) {
      throw refused();
    }
  }

  private static boolean text(JsonNode value) {
    return value.isTextual() && !value.asText().isBlank();
  }

  private record SignedSuccessTuple(
      String eventId,
      long eventCreatedAtEpochSeconds,
      String providerApiVersion,
      SignedPaymentTuple payment) {}

  private record SignedPaymentTuple(
      boolean eventLivemode,
      String paymentIntentId,
      String customerId,
      String paymentMethodId,
      long amount,
      long amountReceived,
      String currency,
      boolean livemode) {}

  private static OffsetDateTime utcMicros(java.time.Instant instant) {
    return OffsetDateTime.ofInstant(
        Objects.requireNonNull(instant).truncatedTo(java.time.temporal.ChronoUnit.MICROS),
        ZoneOffset.UTC);
  }

  private static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Late first-invoice conflict lookup requires an Account transaction");
    }
  }

  private static void requireWritableTransaction() {
    requireTransaction();
    if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException(
          "Late first-invoice conflict retention requires a writable Account transaction");
    }
  }

  private static IllegalStateException refused() {
    return new IllegalStateException("Exact late first-invoice payment conflict refused");
  }
}
