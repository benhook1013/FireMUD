-- A verified late payment can require operator work even without local confirmation.
ALTER TABLE subscription_first_invoice_late_paid_conflicts
    ALTER COLUMN request_id DROP NOT NULL;
ALTER TABLE subscription_first_invoice_late_paid_conflicts
    ALTER COLUMN lifecycle_request_id DROP NOT NULL;
ALTER TABLE subscription_first_invoice_late_paid_conflicts
    ADD CONSTRAINT first_invoice_late_conflict_confirmation_pair
        CHECK ((request_id IS NULL) = (lifecycle_request_id IS NULL));

-- [jooq ignore start]
DO $migration$
DECLARE
    definition TEXT;
    previous_clause TEXT;
    next_clause TEXT;
BEGIN
    SELECT pg_get_functiondef(
        (quote_ident(current_schema()) || '.account_first_invoice_late_paid_conflict_guard()')::regprocedure)
        INTO STRICT definition;

    previous_clause := $previous$
        SELECT * INTO STRICT confirmation FROM subscription_first_invoice_confirmations
            WHERE request_id = NEW.request_id AND subscription_id = NEW.subscription_id;
$previous$;
    next_clause := $next$
        IF NEW.request_id IS NULL THEN
            IF NEW.lifecycle_request_id IS NOT NULL OR EXISTS (
                SELECT 1 FROM subscription_first_invoice_confirmations
                WHERE subscription_id = NEW.subscription_id
            ) THEN
                RAISE EXCEPTION 'Late-payment conflict must preserve any retained confirmation' USING ERRCODE = '23514';
            END IF;
        ELSE
            SELECT * INTO STRICT confirmation FROM subscription_first_invoice_confirmations
                WHERE request_id = NEW.request_id AND subscription_id = NEW.subscription_id;
        END IF;
$next$;
    IF length(definition) - length(replace(definition, previous_clause, '')) <> length(previous_clause) THEN
        RAISE EXCEPTION 'Expected one late-payment confirmation lookup';
    END IF;
    definition := replace(definition, previous_clause, next_clause);

    previous_clause := $previous$
            OR (confirmation.lifecycle_request_id, confirmation.tuple_digest, confirmation.account_uuid)
                IS DISTINCT FROM (NEW.lifecycle_request_id, NEW.tuple_digest, first_invoice.account_uuid)
$previous$;
    next_clause := $next$
            OR (NEW.request_id IS NOT NULL
                AND (confirmation.lifecycle_request_id, confirmation.tuple_digest, confirmation.account_uuid)
                    IS DISTINCT FROM (NEW.lifecycle_request_id, NEW.tuple_digest, first_invoice.account_uuid))
$next$;
    IF length(definition) - length(replace(definition, previous_clause, '')) <> length(previous_clause) THEN
        RAISE EXCEPTION 'Expected one late-payment confirmation tuple guard';
    END IF;
    definition := replace(definition, previous_clause, next_clause);

    previous_clause := 'inbox.provider_created_at_epoch_seconds <= floor(EXTRACT(EPOCH FROM confirmation.consented_at))';
    next_clause := $next$
                (NEW.request_id IS NOT NULL
                    AND inbox.provider_created_at_epoch_seconds <= floor(EXTRACT(EPOCH FROM confirmation.consented_at)))
$next$;
    IF length(definition) - length(replace(definition, previous_clause, '')) <> length(previous_clause) THEN
        RAISE EXCEPTION 'Expected one late-payment chronology guard';
    END IF;
    definition := replace(definition, previous_clause, next_clause);

    previous_clause := $previous$RAISE EXCEPTION 'Late first-invoice payment observation expired before conflict insertion'
                USING ERRCODE = '23514';$previous$;
    next_clause := $next$RAISE EXCEPTION 'Late first-invoice payment observation expired before conflict insertion'
                USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_primary_paid_observation_expired';$next$;
    IF length(definition) - length(replace(definition, previous_clause, '')) <> length(previous_clause) THEN
        RAISE EXCEPTION 'Expected one primary late-payment expiry guard';
    END IF;
    EXECUTE replace(definition, previous_clause, next_clause);
END;
$migration$;

-- Preserve the same typed window refusal after the INSERT recheck.
CREATE OR REPLACE FUNCTION account_first_invoice_late_paid_observation_at_insert()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    checked_at TIMESTAMPTZ := clock_timestamp();
    paid_intent JSONB;
BEGIN
    IF NEW.observation_observed_at > checked_at THEN
        RAISE EXCEPTION 'Late first-invoice payment observation is ahead of the insertion clock'
            USING ERRCODE = '23514';
    END IF;
    IF checked_at >= NEW.observation_expires_at THEN
        RAISE EXCEPTION 'Late first-invoice payment observation expired at the insertion recheck'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_primary_paid_observation_expired';
    END IF;
    SELECT account_stripe_event_evidence(intake)::jsonb #> '{data,object}' INTO STRICT paid_intent
        FROM stripe_event_inbox intake WHERE provider_event_id = NEW.provider_event_id;
    IF jsonb_typeof(paid_intent->'amount') IS DISTINCT FROM 'number'
        OR jsonb_typeof(paid_intent->'amount_received') IS DISTINCT FROM 'number' THEN
        RAISE EXCEPTION 'Late first-invoice payment requires numeric signed amounts'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
-- [jooq ignore stop]
