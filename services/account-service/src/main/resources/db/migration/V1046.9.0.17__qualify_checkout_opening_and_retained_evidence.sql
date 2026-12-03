-- Qualify new checkout and reconciliation evidence at the existing write boundaries.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_first_invoice_operation_fence_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    invoice subscription_first_invoices%ROWTYPE;
    evidence account_recent_reauthentication_evidence%ROWTYPE;
    current_row RECORD;
BEGIN
    SELECT * INTO STRICT invoice FROM subscription_first_invoices
        WHERE subscription_id = NEW.subscription_id FOR SHARE;
    SELECT s.status, s.row_version, s.provider_subscription_id, w.phase INTO STRICT current_row
        FROM subscription s JOIN subscription_provisioning_work w ON w.subscription_id = s.subscription_id
        WHERE s.subscription_id = NEW.subscription_id AND w.request_id = invoice.creation_request_id
            AND s.superseded_at IS NULL FOR UPDATE OF s;
    SELECT * INTO STRICT evidence FROM account_recent_reauthentication_evidence
        WHERE evidence_id = NEW.reauthentication_evidence_id FOR UPDATE;
    IF clock_timestamp() >= invoice.expires_at
        OR current_row.status <> 'provisioning' OR current_row.phase <> 'AWAITING_PAYMENT'
        OR current_row.row_version IS DISTINCT FROM NEW.expected_row_version
        OR current_row.provider_subscription_id IS DISTINCT FROM invoice.provider_subscription_id
        OR invoice.account_uuid IS DISTINCT FROM NEW.account_uuid
        OR invoice.tuple_digest IS DISTINCT FROM NEW.tuple_digest
        OR invoice.expires_at IS DISTINCT FROM NEW.invoice_expires_at
        OR NEW.request_id IS DISTINCT FROM evidence.creation_operation_id
        OR NEW.account_uuid IS DISTINCT FROM evidence.account_uuid
        OR evidence.purpose <> 'HOSTING_FIRST_INVOICE_PAYMENT'
        OR evidence.billing_context_authorization_purpose <> 'INITIAL_CONFIRMATION'
        OR evidence.billing_context_subscription_id IS DISTINCT FROM NEW.subscription_id
        OR evidence.billing_context_original_request_id IS DISTINCT FROM NEW.request_id
        OR evidence.billing_context_tuple_digest IS DISTINCT FROM NEW.tuple_digest
        OR evidence.billing_context_expected_row_version IS DISTINCT FROM NEW.expected_row_version
        OR evidence.billing_context_invoice_expires_at IS DISTINCT FROM NEW.invoice_expires_at
        OR evidence.billing_context_authorization_request_id IS DISTINCT FROM NEW.request_id
        OR evidence.billing_context_expected_authorization_version <> 0
        OR evidence.billing_context_digest IS DISTINCT FROM NEW.binding_digest
        OR EXISTS (SELECT 1 FROM account_recent_reauthentication_consumptions c
            WHERE c.evidence_id = evidence.evidence_id)
        OR EXISTS (SELECT 1 FROM subscription_first_invoice_confirmations c
            WHERE c.subscription_id = NEW.subscription_id)
        OR EXISTS (SELECT 1 FROM subscription_first_invoice_authorizations a
            WHERE a.subscription_id = NEW.subscription_id) THEN
        RAISE EXCEPTION 'First-invoice operation fence requires exact unconsumed opening proof and current invoice'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION account_first_invoice_require_unclaimed_unpaid_evidence()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE checked_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF EXISTS (
        SELECT 1 FROM subscription_first_invoice_command_claims claim
        WHERE claim.subscription_id = NEW.subscription_id
    ) THEN
        -- The existing claimed-payment guard requires separately proved no-send evidence.
        RETURN NULL;
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM subscription s
        JOIN subscription_first_invoices invoice USING (subscription_id)
        JOIN subscription_lifecycle_receipts receipt
            ON (receipt.subscription_id, receipt.request_id) =
                (s.subscription_id, s.current_receipt_request_id)
        JOIN subscription_lifecycle_operations operation
            ON (operation.request_id, operation.subscription_id) =
                (receipt.request_id, receipt.subscription_id)
        JOIN subscription_lifecycle_observations observation
            ON (observation.request_id, observation.attempt_id, observation.evidence_digest) =
                (receipt.request_id, receipt.attempt_id, receipt.observation_digest)
        JOIN subscription_first_invoice_unclaimed_unpaid_evidence unpaid
            ON (unpaid.cancellation_request_id, unpaid.attempt_id) =
                (receipt.request_id, receipt.attempt_id)
        WHERE s.subscription_id = NEW.subscription_id
            AND invoice.creation_request_id = NEW.request_id
            AND (unpaid.invoice_id, unpaid.payment_intent_id, unpaid.tuple_digest) =
                (invoice.invoice_id, invoice.payment_intent_id, invoice.tuple_digest)
            AND observation.observed_at <= unpaid.read_started_at
            AND unpaid.observed_at <= checked_at AND checked_at < unpaid.expires_at
            AND unpaid.expires_at = unpaid.read_started_at
                + operation.observation_age_millis * INTERVAL '1 millisecond'
            AND unpaid.created_transaction_id = txid_current()
    ) THEN
        RAISE EXCEPTION 'Unclaimed first-invoice release requires exact fresh terminal unpaid evidence'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE OR REPLACE FUNCTION account_first_invoice_late_paid_replay_consent_floor()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE original_consent TIMESTAMPTZ; event_created BIGINT; first_received_at TIMESTAMPTZ;
BEGIN
    SELECT confirmation.consented_at, inbox.provider_created_at_epoch_seconds, inbox.received_at
    INTO STRICT original_consent, event_created, first_received_at
    FROM subscription_first_invoice_late_paid_conflicts conflict
    JOIN subscription_first_invoice_confirmations confirmation
        ON confirmation.request_id = conflict.request_id
        AND confirmation.subscription_id = conflict.subscription_id
        AND confirmation.tuple_digest = conflict.tuple_digest
    JOIN stripe_event_inbox inbox ON inbox.provider_event_id = NEW.provider_event_id
    WHERE conflict.subscription_id = NEW.subscription_id;

    IF original_consent IS NULL
        OR event_created < floor(EXTRACT(EPOCH FROM original_consent))
        OR first_received_at < original_consent THEN
        RAISE EXCEPTION 'Late first-invoice payment event predates original consent' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
-- [jooq ignore stop]
