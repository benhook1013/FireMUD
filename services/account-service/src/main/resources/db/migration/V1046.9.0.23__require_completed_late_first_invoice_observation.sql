-- The existing before-insert guard locks the subscription and verifies the retained witness.
-- Signed intake retains evidence under the exact PaymentIntent advisory lock without a subscription lock.
-- Invoice capture and unpaid settlement take the subscription lock before the PaymentIntent lock.
-- Check both ends of the observation window with one wall-time sample after that lock wait.
-- Require numeric JSON amounts in addition to the exact amount checks in the earlier guard.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_late_paid_observation_at_insert()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    checked_at TIMESTAMPTZ := clock_timestamp();
    paid_intent JSONB;
BEGIN
    IF NEW.observation_observed_at > checked_at OR checked_at >= NEW.observation_expires_at THEN
        RAISE EXCEPTION 'Late first-invoice payment observation is outside its insertion window'
            USING ERRCODE = '23514';
    END IF;
    SELECT convert_from(raw_payload, 'UTF8')::jsonb #> '{data,object}' INTO STRICT paid_intent
        FROM stripe_event_inbox WHERE provider_event_id = NEW.provider_event_id;
    IF jsonb_typeof(paid_intent->'amount') IS DISTINCT FROM 'number'
        OR jsonb_typeof(paid_intent->'amount_received') IS DISTINCT FROM 'number' THEN
        RAISE EXCEPTION 'Late first-invoice payment requires numeric signed amounts'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_observation_at_insert
    AFTER INSERT ON subscription_first_invoice_late_paid_conflicts
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_observation_at_insert();
-- Read the exact work phase after acquiring its lock in subscription-to-work order.
CREATE OR REPLACE FUNCTION account_first_invoice_operation_fence_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    invoice subscription_first_invoices%ROWTYPE;
    evidence account_recent_reauthentication_evidence%ROWTYPE;
    current_row RECORD;
    current_phase TEXT;
BEGIN
    SELECT * INTO STRICT invoice FROM subscription_first_invoices
        WHERE subscription_id = NEW.subscription_id FOR SHARE;
    SELECT status, row_version, provider_subscription_id INTO STRICT current_row
        FROM subscription WHERE subscription_id = NEW.subscription_id AND superseded_at IS NULL
        FOR UPDATE;
    SELECT phase INTO STRICT current_phase FROM subscription_provisioning_work
        WHERE subscription_id = NEW.subscription_id AND request_id = invoice.creation_request_id
        FOR UPDATE;
    SELECT * INTO STRICT evidence FROM account_recent_reauthentication_evidence
        WHERE evidence_id = NEW.reauthentication_evidence_id FOR UPDATE;
    IF clock_timestamp() >= invoice.expires_at
        OR current_row.status <> 'provisioning' OR current_phase <> 'AWAITING_PAYMENT'
        OR current_row.row_version IS DISTINCT FROM NEW.expected_row_version
        OR current_row.provider_subscription_id IS DISTINCT FROM invoice.provider_subscription_id
        OR invoice.account_uuid IS DISTINCT FROM NEW.account_uuid
        OR invoice.tuple_digest IS DISTINCT FROM NEW.tuple_digest
        OR invoice.expires_at IS DISTINCT FROM NEW.invoice_expires_at
        OR NEW.request_id IS DISTINCT FROM evidence.creation_operation_id
        OR NEW.account_uuid IS DISTINCT FROM evidence.account_uuid
        OR evidence.purpose <> 'HOSTING_FIRST_INVOICE_PAYMENT'
        OR evidence.billing_context_authorization_purpose <> 'INITIAL_CONFIRMATION'
        OR evidence.billing_context_subscription_id IS DISTINCT FROM NEW.subscription_id
        OR evidence.billing_context_original_request_id IS DISTINCT FROM NEW.request_id
        OR evidence.billing_context_tuple_digest IS DISTINCT FROM NEW.tuple_digest
        OR evidence.billing_context_expected_row_version IS DISTINCT FROM NEW.expected_row_version
        OR evidence.billing_context_invoice_expires_at IS DISTINCT FROM NEW.invoice_expires_at
        OR evidence.billing_context_authorization_request_id IS DISTINCT FROM NEW.request_id
        OR evidence.billing_context_expected_authorization_version <> 0
        OR evidence.billing_context_digest IS DISTINCT FROM NEW.binding_digest
        OR EXISTS (SELECT 1 FROM account_recent_reauthentication_consumptions c
            WHERE c.evidence_id = evidence.evidence_id)
        OR EXISTS (SELECT 1 FROM subscription_first_invoice_confirmations c
            WHERE c.subscription_id = NEW.subscription_id)
        OR EXISTS (SELECT 1 FROM subscription_first_invoice_authorizations a
            WHERE a.subscription_id = NEW.subscription_id) THEN
        RAISE EXCEPTION 'First-invoice operation fence requires exact unconsumed opening proof and current invoice'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
-- [jooq ignore stop]
