-- Recover work from the original retained signed receipt, even if HTTP acknowledged
-- it before the immutable first-invoice link existed. No processing state or charge
-- authority is written here. The operator reads through existing Account DB access.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_operator_recovery(after_event_id TEXT, page_size INTEGER)
RETURNS TABLE (next_event_id TEXT, items JSONB)
LANGUAGE plpgsql STABLE SECURITY INVOKER AS $$
BEGIN
    -- Continuation keys come from the unbounded TEXT lookup and must round-trip unchanged.
    IF page_size IS NULL OR page_size NOT BETWEEN 1 AND 64
        OR (after_event_id IS NOT NULL AND char_length(after_event_id) < 1) THEN
        RAISE EXCEPTION 'Invalid first-invoice operator recovery cursor or page size'
            USING ERRCODE = '22023';
    END IF;

    RETURN QUERY
    WITH scan AS MATERIALIZED (
        -- Page the durable lookup before joining/filtering. An empty filtered page
        -- may still have a continuation. Start later sweeps from the beginning so
        -- a mapping committed after an earlier sweep remains discoverable.
        SELECT lookup.provider_event_id, lookup.livemode, lookup.payment_intent_id
        FROM stripe_first_invoice_success_lookup lookup
        WHERE lookup.provider_event_id > COALESCE(after_event_id, '')
        ORDER BY lookup.provider_event_id
        LIMIT (page_size + 1)
    ), page AS MATERIALIZED (
        SELECT * FROM scan ORDER BY provider_event_id LIMIT page_size
    ), candidates AS MATERIALIZED (
        SELECT inbox.provider_event_id, inbox.payload_sha256, inbox.received_at,
            inbox.provider_created_at_epoch_seconds, inbox.event_type,
            invoice.subscription_id, invoice.creation_request_id, invoice.tuple_digest,
            invoice.payment_intent_id, invoice.provider_customer_id,
            invoice.provider_payment_method_id, invoice.amount, invoice.currency,
            invoice.livemode, account_stripe_event_evidence(inbox)::JSONB AS event
        FROM page
        JOIN subscription_first_invoices invoice
            ON (invoice.payment_intent_id, invoice.livemode)
                = (page.payment_intent_id, page.livemode)
        JOIN stripe_event_inbox inbox
            ON inbox.provider_event_id = page.provider_event_id
                AND inbox.livemode = invoice.livemode
                AND inbox.event_type = 'payment_intent.succeeded'
        WHERE NOT EXISTS (
            SELECT 1 FROM subscription_first_invoice_success_evidence success
            WHERE success.subscription_id = invoice.subscription_id
                AND success.tuple_digest = invoice.tuple_digest
        ) AND NOT EXISTS (
            SELECT 1 FROM subscription_first_invoice_late_paid_conflicts conflict
            WHERE conflict.provider_event_id = inbox.provider_event_id
        ) AND NOT EXISTS (
            SELECT 1 FROM subscription_first_invoice_late_paid_conflict_events related
            WHERE related.provider_event_id = inbox.provider_event_id
        ) AND NOT EXISTS (
            SELECT 1 FROM subscription_first_invoice_unconsented_paid_events obligation
            WHERE obligation.provider_event_id = inbox.provider_event_id
        )
    )
    SELECT (
        SELECT max(provider_event_id)::TEXT FROM page
        WHERE (SELECT count(*) FROM scan) > page_size
    ), COALESCE((
        SELECT jsonb_agg(jsonb_build_object(
            'providerEventId', c.provider_event_id,
            'eventPayloadDigest', c.payload_sha256,
            'receivedAt', c.received_at,
            'subscriptionId', c.subscription_id,
            'creationRequestId', c.creation_request_id,
            'tupleDigest', c.tuple_digest,
            'disposition', 'RECONCILIATION_REQUIRED'
        ) ORDER BY c.provider_event_id)
        FROM candidates c
        CROSS JOIN LATERAL (SELECT c.event #> '{data,object}' AS intent) payment
        WHERE c.event->>'id' = c.provider_event_id
            AND c.event->>'type' = c.event_type
            AND c.event->'created' = to_jsonb(c.provider_created_at_epoch_seconds)
            AND c.event->'livemode' = to_jsonb(c.livemode)
            AND payment.intent->>'object' = 'payment_intent'
            AND payment.intent->>'status' = 'succeeded'
            AND payment.intent->>'id' = c.payment_intent_id
            AND payment.intent->>'customer' = c.provider_customer_id
            AND payment.intent->>'payment_method' = c.provider_payment_method_id
            AND payment.intent->'amount' = to_jsonb(c.amount)
            AND payment.intent->'amount_received' = to_jsonb(c.amount)
            AND payment.intent->>'currency' = c.currency
            AND payment.intent->'livemode' = to_jsonb(c.livemode)
    ), '[]'::JSONB);
END;
$$;
-- Use the migration owner or separately authorize an existing Account operator.
REVOKE EXECUTE ON FUNCTION account_first_invoice_operator_recovery(TEXT, INTEGER) FROM PUBLIC;
-- [jooq ignore stop]
