-- Record when each side entered checkout custody. Retained rows keep unknown transaction provenance.
ALTER TABLE subscription_first_invoices ADD COLUMN checkout_transaction_id BIGINT;
ALTER TABLE subscription_provisioning_work ADD COLUMN checkout_transaction_id BIGINT;

-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_checkout_stamp() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'subscription_first_invoices' THEN
        NEW.checkout_transaction_id := txid_current();
    ELSIF TG_OP = 'INSERT' THEN
        NEW.checkout_transaction_id := NULL;
    ELSIF OLD.phase <> 'AWAITING_PAYMENT' AND NEW.phase = 'AWAITING_PAYMENT' THEN
        NEW.checkout_transaction_id := txid_current();
    ELSE
        NEW.checkout_transaction_id := OLD.checkout_transaction_id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_checkout_stamp
    BEFORE INSERT ON subscription_first_invoices
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_checkout_stamp();

CREATE TRIGGER provisioning_checkout_stamp
    BEFORE INSERT OR UPDATE ON subscription_provisioning_work
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_checkout_stamp();

-- The invoice source trigger already checks the full reserved creation and billing tuple.
-- Validate its exact work and provider binding when both writes are visible.
CREATE FUNCTION account_first_invoice_checkout_custody() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE checkout_request_id UUID;
BEGIN
    IF TG_TABLE_NAME = 'subscription_first_invoices' THEN
        checkout_request_id := NEW.creation_request_id;
    ELSE
        checkout_request_id := NEW.request_id;
        IF OLD.phase <> 'CLAIMED' THEN
            RAISE EXCEPTION 'Checkout custody requires claimed provisioning work'
                USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_checkout_custody';
        END IF;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM subscription_first_invoices invoice
        JOIN subscription_provisioning_work work
            ON (work.request_id, work.subscription_id) = (invoice.creation_request_id, invoice.subscription_id)
        JOIN subscription current_subscription
            ON (current_subscription.subscription_id, current_subscription.creation_request_id,
                current_subscription.provider_subscription_id)
                = (invoice.subscription_id, invoice.creation_request_id, invoice.provider_subscription_id)
        JOIN subscription_provider_history provider
            ON (provider.provider_subscription_id, provider.subscription_id, provider.request_id)
                = (invoice.provider_subscription_id, invoice.subscription_id, invoice.creation_request_id)
        WHERE invoice.subscription_id = NEW.subscription_id
            AND invoice.creation_request_id = checkout_request_id
            AND invoice.checkout_transaction_id = txid_current()
            AND work.checkout_transaction_id = txid_current()
            AND work.phase = 'AWAITING_PAYMENT'
            AND work.last_attempt_id IS NOT NULL
            AND current_subscription.status = 'provisioning'
            AND current_subscription.superseded_at IS NULL
            AND current_subscription.current_receipt_request_id IS NULL
            AND provider.role = 'canonical'
            AND provider.evidence_digest = invoice.tuple_digest
    ) THEN
        RAISE EXCEPTION 'First invoice and exact awaiting-payment custody must commit together'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_checkout_custody';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_checkout_custody
    AFTER INSERT ON subscription_first_invoices
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_checkout_custody();

CREATE CONSTRAINT TRIGGER provisioning_checkout_custody
    AFTER UPDATE ON subscription_provisioning_work
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.phase <> 'AWAITING_PAYMENT' AND NEW.phase = 'AWAITING_PAYMENT')
    EXECUTE FUNCTION account_first_invoice_checkout_custody();
-- [jooq ignore stop]
