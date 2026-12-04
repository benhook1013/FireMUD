-- Keep first invoice confirmation evidence tied to the exact original consent and checkout.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_first_invoice_authorization_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE consent subscription_first_invoice_confirmations%ROWTYPE; auth account_recent_reauthentication_evidence%ROWTYPE; invoice subscription_first_invoices%ROWTYPE; current_row RECORD; latest BIGINT;
BEGIN
    SELECT * INTO STRICT invoice FROM subscription_first_invoices WHERE subscription_id = NEW.subscription_id;
    SELECT s.status, s.row_version, s.provider_subscription_id, w.phase INTO STRICT current_row
        FROM subscription s JOIN subscription_provisioning_work w ON w.subscription_id = s.subscription_id
        WHERE s.subscription_id = NEW.subscription_id AND w.request_id = invoice.creation_request_id
            AND s.superseded_at IS NULL FOR UPDATE OF s FOR SHARE OF w;
    SELECT * INTO STRICT consent FROM subscription_first_invoice_confirmations WHERE request_id = NEW.request_id;
    SELECT * INTO STRICT auth FROM account_recent_reauthentication_evidence WHERE evidence_id = NEW.reauthentication_evidence_id;
    SELECT COALESCE(MAX(authorization_version), 0) INTO latest FROM subscription_first_invoice_authorizations WHERE subscription_id = NEW.subscription_id;
    IF consent.subscription_id <> NEW.subscription_id OR current_row.status <> 'provisioning' OR current_row.phase <> 'AWAITING_PAYMENT'
        OR current_row.row_version <> consent.expected_row_version
        OR current_row.provider_subscription_id IS DISTINCT FROM invoice.provider_subscription_id
        OR NEW.authorization_version <> latest + 1
        OR (NEW.authorization_version = 1 AND (NEW.authorization_request_id <> NEW.request_id
            OR NEW.reauthentication_evidence_id <> consent.reauthentication_evidence_id
            OR consent.created_transaction_id <> txid_current()
            OR NEW.valid_until > consent.valid_until))
        OR (NEW.authorization_version > 1 AND NEW.authorization_request_id = NEW.request_id)
        OR auth.account_uuid <> consent.account_uuid OR auth.purpose <> 'HOSTING_FIRST_INVOICE_PAYMENT'
        OR auth.creation_operation_id <> NEW.authorization_request_id
        OR NEW.consented_at < auth.issued_at OR NEW.consented_at >= NEW.valid_until
        OR NEW.valid_until > invoice.expires_at
        OR NEW.valid_until > auth.issued_at + (auth.recent_age_seconds - auth.max_clock_skew_seconds) * INTERVAL '1 second'
        OR NOT EXISTS (SELECT 1 FROM account_recent_reauthentication_consumptions c WHERE c.evidence_id = auth.evidence_id AND c.creation_operation_id = NEW.authorization_request_id AND c.account_uuid = consent.account_uuid AND c.purpose = auth.purpose) THEN
        RAISE EXCEPTION 'First-invoice authorization requires fresh exact consumed consent and current version' USING ERRCODE = '23514';
    END IF;
    NEW.created_transaction_id := txid_current();
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION account_subscription_provisioning_confirmed_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE work subscription_provisioning_work%ROWTYPE;
BEGIN
    SELECT * INTO STRICT work FROM subscription_provisioning_work WHERE request_id = NEW.request_id;
    IF work.phase = 'CONFIRMED' AND NOT EXISTS (
        SELECT 1 FROM subscription_lifecycle_operations operation
        JOIN subscription_lifecycle_receipts receipt USING (request_id, subscription_id)
        WHERE operation.creation_request_id = work.request_id AND operation.subscription_id = work.subscription_id
            AND operation.provisioning_attempt_id = work.last_attempt_id AND operation.state = 'COMMITTED'
            AND NOT EXISTS (
                SELECT 1 FROM subscription_first_invoices invoice
                WHERE invoice.creation_request_id = work.request_id AND invoice.subscription_id = work.subscription_id))
        AND NOT EXISTS (
            SELECT 1 FROM subscription_first_invoices invoice
            JOIN subscription_first_invoice_confirmations consent
                ON consent.subscription_id = invoice.subscription_id AND consent.tuple_digest = invoice.tuple_digest
            JOIN subscription_first_invoice_success_evidence success
                ON (success.request_id, success.subscription_id, success.tuple_digest)
                    = (consent.request_id, consent.subscription_id, consent.tuple_digest)
            JOIN subscription_first_invoice_completions completion
                ON (completion.request_id, completion.subscription_id, completion.lifecycle_request_id,
                    completion.tuple_digest, completion.audit_event_id)
                    = (consent.request_id, consent.subscription_id, consent.lifecycle_request_id,
                        consent.tuple_digest, consent.audit_event_id)
            JOIN subscription_lifecycle_operations operation
                ON operation.request_id = completion.lifecycle_request_id
                    AND operation.subscription_id = completion.subscription_id
            JOIN subscription_lifecycle_receipts receipt
                ON receipt.request_id = operation.request_id AND receipt.subscription_id = operation.subscription_id
            WHERE invoice.creation_request_id = work.request_id AND invoice.subscription_id = work.subscription_id
                AND operation.creation_request_id = work.request_id AND operation.state = 'COMMITTED'
                AND operation.provisioning_attempt_id IS NULL
                AND operation.provider_subscription_id = invoice.provider_subscription_id
                AND receipt.provider_subscription_id = invoice.provider_subscription_id
                AND receipt.status IN ('trialing','active','past_due','grace')
                AND receipt.receipt_digest = completion.receipt_digest
                AND completion.committed_transaction_id = receipt.committed_transaction_id
                AND completion.committed_transaction_id = txid_current()) THEN
        RAISE EXCEPTION 'Provisioning confirmation lacks its exact lifecycle receipt' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
-- [jooq ignore stop]
