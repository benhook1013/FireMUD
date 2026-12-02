-- Awaiting payment is non-authorizing and requires the exact retained original provider linkage.
-- Refuse an inconsistent predecessor inventory without inferring or replacing payment evidence.
-- [jooq ignore start]
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '5s';
-- Match the owner order: subscription before provisioning work.
LOCK TABLE subscription, subscription_provisioning_work IN SHARE ROW EXCLUSIVE MODE;

CREATE FUNCTION account_awaiting_payment_first_invoice_linked(p_work subscription_provisioning_work)
RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
    SELECT (p_work).last_attempt_id IS NOT NULL AND EXISTS (
        SELECT 1 FROM subscription s
        JOIN subscription_first_invoices invoice ON invoice.subscription_id = s.subscription_id
        WHERE s.subscription_id = (p_work).subscription_id
            AND s.creation_request_id = (p_work).request_id
            AND s.status = 'provisioning' AND s.superseded_at IS NULL
            AND invoice.creation_request_id = (p_work).request_id
            AND invoice.provider_subscription_id = s.provider_subscription_id);
$$;

DO $$
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Awaiting-payment qualification requires READ COMMITTED migration isolation'
            USING ERRCODE = '23514';
    END IF;
    IF EXISTS (
        SELECT 1 FROM subscription_provisioning_work work
        WHERE work.phase = 'AWAITING_PAYMENT'
            AND NOT account_awaiting_payment_first_invoice_linked(work)
    ) THEN
        RAISE EXCEPTION 'Retained awaiting-payment work lacks its exact first invoice'
            USING ERRCODE = '23514';
    END IF;
END;
$$;

CREATE FUNCTION account_awaiting_payment_first_invoice_consistency()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE work subscription_provisioning_work%ROWTYPE;
BEGIN
    -- Check the final work row so the invoice and subscription linkage may be written first.
    SELECT * INTO STRICT work FROM subscription_provisioning_work WHERE request_id = NEW.request_id;
    IF work.phase = 'AWAITING_PAYMENT' AND NOT account_awaiting_payment_first_invoice_linked(work) THEN
        RAISE EXCEPTION 'Awaiting payment requires its exact retained first invoice'
            USING ERRCODE = '23514', CONSTRAINT = 'subscription_provisioning_awaiting_payment_link';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER subscription_provisioning_awaiting_payment_link
    AFTER INSERT OR UPDATE ON subscription_provisioning_work
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.phase = 'AWAITING_PAYMENT')
    EXECUTE FUNCTION account_awaiting_payment_first_invoice_consistency();
-- [jooq ignore stop]
