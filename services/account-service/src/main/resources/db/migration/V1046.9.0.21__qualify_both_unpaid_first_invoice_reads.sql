-- Recheck both exact provider reads at the deferred settlement boundary.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_first_invoice_claimed_unpaid_commit_cutoff()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE checked_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_lifecycle_operations operation
        JOIN subscription_lifecycle_receipts receipt
            ON (receipt.request_id, receipt.subscription_id) =
                (operation.request_id, operation.subscription_id)
        JOIN subscription_lifecycle_observations observation
            ON (observation.request_id, observation.attempt_id, observation.evidence_digest) =
                (receipt.request_id, receipt.attempt_id, receipt.observation_digest)
        JOIN subscription_first_invoice_command_claims claim
            ON (claim.request_id, claim.subscription_id) =
                (NEW.confirmation_request_id, operation.subscription_id)
        JOIN subscription_first_invoice_authorizations auth
            ON (auth.authorization_request_id, auth.request_id, auth.subscription_id) =
                (claim.authorization_request_id, claim.request_id, claim.subscription_id)
        JOIN subscription_first_invoice_expired_before_post marker ON marker.request_id = claim.request_id
        WHERE operation.request_id = NEW.cancellation_request_id
            AND observation.read_started_at >= GREATEST(marker.observed_at, auth.valid_until)
            AND observation.observed_at <= checked_at
            AND checked_at < observation.read_started_at
                + operation.observation_age_millis * INTERVAL '1 millisecond'
            AND NEW.observed_at <= checked_at
            AND checked_at < NEW.read_started_at
                + operation.observation_age_millis * INTERVAL '1 millisecond'
    ) THEN
        RAISE EXCEPTION 'Claimed first-invoice unpaid observation expired before database commit or predates its exact no-send cutoff'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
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
            AND checked_at < observation.read_started_at
                + operation.observation_age_millis * INTERVAL '1 millisecond'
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
-- [jooq ignore stop]
