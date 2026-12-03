-- Require the exact checkout for every canonical provider link when the subscription remains in provisioning.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_first_invoice_provider_link_custody() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    target_request_id UUID;
    target_subscription_id UUID;
    target_provider_subscription_id TEXT;
    current_row subscription%ROWTYPE;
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
-- [jooq ignore stop]
