-- New claims must supply the budget already bounded by the column's range check.
-- Historical claims predate the budget and retain their original expiry-only proof.
ALTER TABLE subscription_first_invoice_command_claims
    ADD CONSTRAINT first_invoice_command_claim_transport_budget_required
    CHECK (transport_budget_millis IS NOT NULL) /* [jooq ignore start] */ NOT VALID /* [jooq ignore stop] */;

-- Check the final linked work when either side of the awaiting-payment binding changes.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_awaiting_payment_first_invoice_consistency()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE work subscription_provisioning_work%ROWTYPE;
BEGIN
    IF TG_TABLE_NAME = 'subscription' THEN
        SELECT * INTO work FROM subscription_provisioning_work WHERE subscription_id = NEW.subscription_id;
    ELSE
        SELECT * INTO STRICT work FROM subscription_provisioning_work WHERE request_id = NEW.request_id;
    END IF;
    IF work.phase = 'AWAITING_PAYMENT' AND NOT account_awaiting_payment_first_invoice_linked(work) THEN
        RAISE EXCEPTION 'Awaiting payment requires its exact retained first invoice'
            USING ERRCODE = '23514', CONSTRAINT = 'subscription_provisioning_awaiting_payment_link';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER subscription_awaiting_payment_work_consistency
    AFTER UPDATE ON subscription
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN ((OLD.status, OLD.provider_subscription_id, OLD.superseded_at)
        IS DISTINCT FROM (NEW.status, NEW.provider_subscription_id, NEW.superseded_at))
    EXECUTE FUNCTION account_awaiting_payment_first_invoice_consistency();
-- [jooq ignore stop]
