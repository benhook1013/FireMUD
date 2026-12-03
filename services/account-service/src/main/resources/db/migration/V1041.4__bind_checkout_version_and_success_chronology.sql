-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_checkout_version() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM subscription current_subscription
        WHERE current_subscription.subscription_id = NEW.subscription_id
            AND current_subscription.creation_request_id = NEW.request_id
            AND current_subscription.row_version - 1 = NEW.subscription_row_version
    ) THEN
        RAISE EXCEPTION 'First invoice checkout requires the exact claim successor version'
            USING ERRCODE = '23514', CONSTRAINT = 'provisioning_checkout_exact_version';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER provisioning_checkout_exact_version
    AFTER UPDATE ON subscription_provisioning_work
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.phase <> 'AWAITING_PAYMENT' AND NEW.phase = 'AWAITING_PAYMENT')
    EXECUTE FUNCTION account_first_invoice_checkout_version();

CREATE FUNCTION account_first_invoice_success_chronology() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- Stripe's signed creation time has second precision, as does the owner comparison.
    IF NOT EXISTS (
        SELECT 1 FROM stripe_event_inbox intake
        JOIN subscription_first_invoice_confirmations consent
            ON (consent.request_id, consent.subscription_id, consent.tuple_digest)
                = (NEW.request_id, NEW.subscription_id, NEW.tuple_digest)
        WHERE intake.provider_event_id = NEW.provider_event_id
            AND intake.provider_created_at_epoch_seconds >= floor(extract(epoch FROM consent.consented_at))
    ) THEN
        RAISE EXCEPTION 'First invoice success requires signed payment at or after exact checkout consent'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_success_chronology';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_success_chronology
    BEFORE INSERT ON subscription_first_invoice_success_evidence
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_success_chronology();
-- [jooq ignore stop]
