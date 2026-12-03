-- Apply the exact audit identity requirement to new completions without rewriting audit history.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_completion_audit_identity_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    audit_identity JSONB;
    expected_identity JSONB;
BEGIN
    SELECT jsonb_build_object(
               'checkoutRequestId', payload.value->'checkoutRequestId',
               'subscriptionId', payload.value->'subscriptionId',
               'invoiceId', payload.value->'invoiceId',
               'paymentIntentId', payload.value->'paymentIntentId'),
           jsonb_build_object(
               'checkoutRequestId', consent.request_id::TEXT,
               'subscriptionId', consent.subscription_id::TEXT,
               'invoiceId', invoice.invoice_id,
               'paymentIntentId', invoice.payment_intent_id)
      INTO audit_identity, expected_identity
      FROM subscription_first_invoice_confirmations consent
      JOIN subscription_first_invoices invoice
        ON (invoice.subscription_id, invoice.tuple_digest) = (consent.subscription_id, consent.tuple_digest)
      JOIN account_audit_outbox audit ON audit.audit_event_id = NEW.audit_event_id
      CROSS JOIN LATERAL (SELECT audit.payload::JSONB AS value) payload
     WHERE consent.request_id = NEW.request_id
       AND consent.subscription_id = NEW.subscription_id;
    IF NOT FOUND OR audit_identity IS DISTINCT FROM expected_identity THEN
        RAISE EXCEPTION 'First-invoice completion audit requires exact checkout and provider identifiers'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_completion_audit_identity';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_completion_audit_identity
    BEFORE INSERT ON subscription_first_invoice_completions
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_completion_audit_identity_guard();
-- [jooq ignore stop]
