-- Require the reserved wallet version when first invoice custody is created.
-- Retained custody stays immutable after a later display refresh.
CREATE INDEX idx_first_invoice_wallet_checkout_transaction
    ON subscription_first_invoices (checkout_transaction_id, payment_instrument_id);
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_first_invoice_source_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE current_row subscription%ROWTYPE; creation subscription_create_operations%ROWTYPE; wallet payment_instrument%ROWTYPE; commercial account_hosting_billing_policy_values%ROWTYPE;
BEGIN
    SELECT * INTO STRICT current_row FROM subscription WHERE subscription_id = NEW.subscription_id FOR UPDATE;
    SELECT * INTO STRICT creation FROM subscription_create_operations WHERE request_id = current_row.creation_request_id;
    SELECT * INTO STRICT wallet FROM payment_instrument
        WHERE instrument_uuid = current_row.payment_instrument_id FOR SHARE;
    IF wallet.row_version IS DISTINCT FROM creation.reserved_instrument_version THEN
        RAISE EXCEPTION 'First invoice requires the exact current reserved instrument version'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_current_wallet_version';
    END IF;
    SELECT * INTO STRICT commercial FROM account_hosting_billing_policy_values WHERE provider_price_id = NEW.provider_price_id AND policy_version = NEW.billing_policy_version;
    IF current_row.status <> 'provisioning' OR current_row.superseded_at IS NOT NULL OR current_row.current_receipt_request_id IS NOT NULL
        OR (NEW.provider_price_id, NEW.provider_quantity) IS DISTINCT FROM (creation.provider_price_id, creation.provider_quantity)
        OR (NEW.provider_quantity, NEW.amount, NEW.currency) IS DISTINCT FROM (commercial.quantity, commercial.amount, commercial.currency)
        OR (NEW.creation_request_id, NEW.tenant_id, NEW.account_uuid, NEW.payment_instrument_id, NEW.instrument_version,
            NEW.provider_customer_id, NEW.provider_payment_method_id, NEW.quote_digest)
            IS DISTINCT FROM (creation.request_id, creation.tenant_id, creation.account_uuid, creation.payment_instrument_id,
                creation.reserved_instrument_version, creation.provider_customer_id, wallet.provider_payment_method_id, creation.plan_quote_digest) THEN
        RAISE EXCEPTION 'First invoice differs from exact reserved creation tuple' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

-- A wallet mutation in the custody-writing transaction can bypass its own row lock.
-- Check the transaction stamp directly so later observations may still advance the wallet.
CREATE FUNCTION account_first_invoice_wallet_update_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM subscription_first_invoices
        WHERE payment_instrument_id = OLD.instrument_uuid
          AND checkout_transaction_id = txid_current()
    ) THEN
        RAISE EXCEPTION 'Reserved instrument version cannot advance in the first-invoice custody transaction'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_current_wallet_version';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER first_invoice_wallet_update BEFORE UPDATE OF row_version ON payment_instrument
    FOR EACH ROW WHEN (OLD.row_version IS DISTINCT FROM NEW.row_version)
    EXECUTE FUNCTION account_first_invoice_wallet_update_guard();
-- [jooq ignore stop]
