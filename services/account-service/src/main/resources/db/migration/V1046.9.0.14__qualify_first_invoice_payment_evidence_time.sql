-- Retain the existing journals and guard new writes with the original intake chronology.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_first_invoice_success_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    intake stripe_event_inbox%ROWTYPE;
    invoice subscription_first_invoices%ROWTYPE;
    consented_at TIMESTAMPTZ;
    envelope JSONB;
    payload JSONB;
BEGIN
    SELECT * INTO STRICT intake FROM stripe_event_inbox WHERE provider_event_id = NEW.provider_event_id;
    SELECT * INTO STRICT invoice FROM subscription_first_invoices WHERE subscription_id = NEW.subscription_id;
    envelope := convert_from(intake.raw_payload, 'UTF8')::JSONB;
    payload := envelope #> '{data,object}';
    IF intake.event_type <> 'payment_intent.succeeded' OR intake.payload_sha256 <> NEW.event_payload_digest
        OR intake.livemode <> invoice.livemode OR NEW.tuple_digest <> invoice.tuple_digest
        OR payload->>'object' IS DISTINCT FROM 'payment_intent' OR payload->>'status' IS DISTINCT FROM 'succeeded'
        OR payload->>'id' IS DISTINCT FROM invoice.payment_intent_id OR payload->>'customer' IS DISTINCT FROM invoice.provider_customer_id
        OR payload->>'payment_method' IS DISTINCT FROM invoice.provider_payment_method_id OR payload->>'currency' IS DISTINCT FROM invoice.currency
        OR payload->'amount' IS DISTINCT FROM to_jsonb(invoice.amount) OR payload->'amount_received' IS DISTINCT FROM to_jsonb(invoice.amount)
        OR payload->'livemode' IS DISTINCT FROM to_jsonb(invoice.livemode) THEN
        RAISE EXCEPTION 'First invoice requires exact signed successful payment tuple, not invoice.paid' USING ERRCODE = '23514';
    END IF;
    SELECT consent.consented_at INTO STRICT consented_at
    FROM subscription_first_invoice_confirmations consent
    WHERE (consent.request_id, consent.subscription_id, consent.tuple_digest)
        = (NEW.request_id, NEW.subscription_id, NEW.tuple_digest);
    IF envelope->'created' IS DISTINCT FROM to_jsonb(intake.provider_created_at_epoch_seconds)
        OR intake.provider_created_at_epoch_seconds < floor(EXTRACT(EPOCH FROM consented_at))
        OR intake.received_at < consented_at THEN
        RAISE EXCEPTION 'First-invoice signed success requires a verified event at or after original consent'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

-- The existing BEFORE guard locks the subscription. Check the complete observation again
-- at insert, using one database sample for both ends of its freshness window.
CREATE FUNCTION account_first_invoice_late_paid_observation_clock_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE observed_on_database TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF NEW.observation_observed_at > observed_on_database
        OR NEW.observation_expires_at <= observed_on_database THEN
        RAISE EXCEPTION 'Late first-invoice payment observation is outside the database freshness window'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_observation_clock
    AFTER INSERT ON subscription_first_invoice_late_paid_conflicts
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_observation_clock_guard();
-- [jooq ignore stop]
