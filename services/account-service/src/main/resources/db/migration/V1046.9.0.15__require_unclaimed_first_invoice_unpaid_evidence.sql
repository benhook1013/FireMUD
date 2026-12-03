-- A canceled subscription is insufficient to certify that its first invoice was unpaid.
CREATE TABLE subscription_first_invoice_unclaimed_unpaid_evidence (
    cancellation_request_id UUID PRIMARY KEY
        REFERENCES subscription_lifecycle_receipts(request_id) DEFERRABLE INITIALLY DEFERRED,
    attempt_id UUID NOT NULL,
    invoice_id VARCHAR(255) NOT NULL REFERENCES subscription_first_invoices(invoice_id),
    payment_intent_id VARCHAR(255) NOT NULL REFERENCES subscription_first_invoices(payment_intent_id),
    tuple_digest VARCHAR(71) NOT NULL CHECK (tuple_digest ~ '^sha256:[0-9a-f]{64}$'),
    read_started_at TIMESTAMPTZ NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_transaction_id BIGINT NOT NULL DEFAULT txid_current()
        CHECK (created_transaction_id > 0),
    FOREIGN KEY (cancellation_request_id, attempt_id)
        REFERENCES subscription_lifecycle_attempts(request_id, attempt_id),
    CHECK (read_started_at <= observed_at AND observed_at < expires_at)
);

-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_unclaimed_unpaid_evidence_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Unclaimed first-invoice unpaid evidence is retained' USING ERRCODE = '23514';
    END IF;
    NEW.created_transaction_id := txid_current();
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_unclaimed_unpaid_evidence_guard
    BEFORE INSERT OR UPDATE OR DELETE ON subscription_first_invoice_unclaimed_unpaid_evidence
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_unclaimed_unpaid_evidence_guard();
CREATE TRIGGER first_invoice_unclaimed_unpaid_evidence_no_truncate
    BEFORE TRUNCATE ON subscription_first_invoice_unclaimed_unpaid_evidence
    FOR EACH STATEMENT EXECUTE FUNCTION account_first_invoice_unclaimed_unpaid_evidence_guard();

CREATE FUNCTION account_first_invoice_require_unclaimed_unpaid_evidence()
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
            AND checked_at < unpaid.read_started_at + INTERVAL '20 seconds'
            AND unpaid.created_transaction_id = txid_current()
    ) THEN
        RAISE EXCEPTION 'Unclaimed first-invoice release requires exact fresh terminal unpaid evidence'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_unclaimed_unpaid_evidence_required
    AFTER UPDATE ON subscription_provisioning_work DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.phase = 'AWAITING_PAYMENT' AND NEW.phase = 'CANCELED')
    EXECUTE FUNCTION account_first_invoice_require_unclaimed_unpaid_evidence();
-- [jooq ignore stop]
