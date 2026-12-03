-- Keep initial canonical provider linkage and payment consent complete at commit.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_provider_link_custody() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    target_request_id UUID;
    target_subscription_id UUID;
    target_provider_subscription_id TEXT;
    current_row subscription%ROWTYPE;
    work_phase TEXT;
BEGIN
    IF TG_TABLE_NAME = 'subscription_provider_history' THEN
        IF NEW.operation_kind <> 'SUBSCRIPTION_PROVISIONING' OR NEW.role <> 'canonical' THEN
            RETURN NULL;
        END IF;
        target_request_id := NEW.request_id;
        target_subscription_id := NEW.subscription_id;
        target_provider_subscription_id := NEW.provider_subscription_id;
    ELSE
        IF NEW.provider_subscription_id IS NULL
            OR OLD.provider_subscription_id IS NOT DISTINCT FROM NEW.provider_subscription_id THEN
            RETURN NULL;
        END IF;
        target_request_id := NEW.creation_request_id;
        target_subscription_id := NEW.subscription_id;
        target_provider_subscription_id := NEW.provider_subscription_id;
    END IF;

    SELECT * INTO STRICT current_row
        FROM subscription WHERE subscription_id = target_subscription_id;
    IF current_row.status <> 'provisioning' THEN
        RETURN NULL;
    END IF;
    SELECT phase INTO work_phase
        FROM subscription_provisioning_work
        WHERE request_id = target_request_id AND subscription_id = target_subscription_id;
    IF NOT FOUND OR work_phase NOT IN ('CLAIMED','AWAITING_PAYMENT') THEN
        RETURN NULL;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM subscription_first_invoices invoice
        JOIN subscription_provisioning_work work
            ON (work.request_id, work.subscription_id)
                = (invoice.creation_request_id, invoice.subscription_id)
        JOIN subscription_provisioning_attempts attempt
            ON (attempt.attempt_id, attempt.request_id, attempt.subscription_id,
                attempt.claimed_row_version)
                = (work.last_attempt_id, work.request_id, work.subscription_id,
                    work.subscription_row_version)
        JOIN subscription_provider_history provider
            ON (provider.provider_subscription_id, provider.subscription_id, provider.request_id)
                = (invoice.provider_subscription_id, invoice.subscription_id, invoice.creation_request_id)
        JOIN subscription current_subscription
            ON (current_subscription.subscription_id, current_subscription.creation_request_id,
                current_subscription.provider_subscription_id)
                = (invoice.subscription_id, invoice.creation_request_id, invoice.provider_subscription_id)
        WHERE invoice.creation_request_id = target_request_id
            AND invoice.subscription_id = target_subscription_id
            AND invoice.provider_subscription_id = target_provider_subscription_id
            AND provider.operation_kind = 'SUBSCRIPTION_PROVISIONING'
            AND provider.role = 'canonical'
            AND provider.evidence_digest = invoice.tuple_digest
            AND work.phase = 'AWAITING_PAYMENT'
            AND work.last_attempt_id IS NOT NULL
            AND work.checkout_transaction_id = txid_current()
            AND invoice.checkout_transaction_id = txid_current()
            AND current_subscription.status = 'provisioning'
            AND current_subscription.superseded_at IS NULL
    ) THEN
        RAISE EXCEPTION 'Canonical provisioning provider linkage must commit with exact first-invoice checkout'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_provider_link_custody';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_provider_history_custody
    AFTER INSERT ON subscription_provider_history
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.operation_kind = 'SUBSCRIPTION_PROVISIONING' AND NEW.role = 'canonical')
    EXECUTE FUNCTION account_first_invoice_provider_link_custody();

CREATE CONSTRAINT TRIGGER first_invoice_subscription_link_custody
    AFTER UPDATE ON subscription
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.provider_subscription_id IS DISTINCT FROM NEW.provider_subscription_id
        AND NEW.provider_subscription_id IS NOT NULL)
    EXECUTE FUNCTION account_first_invoice_provider_link_custody();

CREATE FUNCTION account_first_invoice_initial_consent_custody() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM subscription_first_invoice_confirmations consent
        JOIN subscription_first_invoice_dispatches dispatch
            ON (dispatch.request_id, dispatch.subscription_id)
                = (consent.request_id, consent.subscription_id)
        JOIN subscription_first_invoice_authorizations auth
            ON (auth.authorization_request_id, auth.request_id, auth.subscription_id)
                = (consent.request_id, consent.request_id, consent.subscription_id)
        WHERE consent.request_id = NEW.request_id
            AND consent.subscription_id = NEW.subscription_id
            AND consent.created_transaction_id = txid_current()
            AND dispatch.created_transaction_id = txid_current()
            AND auth.authorization_version = 1
            AND auth.reauthentication_evidence_id = consent.reauthentication_evidence_id
            AND auth.created_transaction_id = txid_current()
    ) THEN
        RAISE EXCEPTION 'Initial first-invoice consent must commit with its exact dispatch and authorization version 1'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_initial_consent_custody';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_initial_consent_custody
    AFTER INSERT ON subscription_first_invoice_confirmations
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_initial_consent_custody();
-- [jooq ignore stop]
