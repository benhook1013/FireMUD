-- The existing guards bind the exact amount values. Check their original JSON token form
-- separately, before JSONB normalization, for new conflict evidence and replay links.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_late_paid_integral_amounts()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    paid_intent JSON;
BEGIN
    SELECT convert_from(raw_payload, 'UTF8')::json #> '{data,object}' INTO STRICT paid_intent
        FROM stripe_event_inbox WHERE provider_event_id = NEW.provider_event_id;
    IF (btrim((paid_intent->'amount')::TEXT, E' \t\r\n') ~ '^-?(0|[1-9][0-9]*)$') IS NOT TRUE
        OR (btrim((paid_intent->'amount_received')::TEXT, E' \t\r\n') ~ '^-?(0|[1-9][0-9]*)$') IS NOT TRUE THEN
        RAISE EXCEPTION 'Late first-invoice payment requires integral signed amount tokens'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_integral_amounts
    AFTER INSERT ON subscription_first_invoice_late_paid_conflicts
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_integral_amounts();

CREATE TRIGGER account_first_invoice_late_paid_replay_integral_amounts
    AFTER INSERT ON subscription_first_invoice_late_paid_event_replays
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_integral_amounts();
-- [jooq ignore stop]
