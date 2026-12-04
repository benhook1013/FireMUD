-- Preserve the first signed receipt floor for both types of late-paid operator work.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_first_invoice_late_paid_conflict_intake_floor()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    retained_conflict subscription_first_invoice_late_paid_conflicts%ROWTYPE;
BEGIN
    IF TG_TABLE_NAME = 'subscription_first_invoice_late_paid_conflict_events' THEN
        SELECT * INTO STRICT retained_conflict
        FROM subscription_first_invoice_late_paid_conflicts
        WHERE provider_event_id = NEW.conflict_provider_event_id;
    ELSE
        retained_conflict := NEW;
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_first_invoices invoice
        JOIN stripe_event_inbox inbox ON inbox.provider_event_id = NEW.provider_event_id
        LEFT JOIN subscription_first_invoice_confirmations consent
            ON consent.subscription_id = invoice.subscription_id
        WHERE (invoice.subscription_id, invoice.tuple_digest)
            = (retained_conflict.subscription_id, retained_conflict.tuple_digest)
            AND (
                ((consent.request_id, consent.tuple_digest)
                    = (retained_conflict.request_id, retained_conflict.tuple_digest)
                    AND inbox.received_at >= consent.consented_at
                    AND inbox.provider_created_at_epoch_seconds >= floor(EXTRACT(EPOCH FROM consent.consented_at)))
                OR (retained_conflict.request_id IS NULL
                    AND retained_conflict.lifecycle_request_id IS NULL
                    AND consent.request_id IS NULL
                    AND inbox.received_at >= invoice.captured_at
                    AND inbox.provider_created_at_epoch_seconds >= floor(EXTRACT(EPOCH FROM invoice.captured_at)))
            )
    ) THEN
        RAISE EXCEPTION 'Late first-invoice payment intake predates its original capture or consent'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_related_intake_floor
    BEFORE INSERT ON subscription_first_invoice_late_paid_conflict_events
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_conflict_intake_floor();

CREATE TRIGGER account_first_invoice_late_paid_related_integral_amounts
    AFTER INSERT ON subscription_first_invoice_late_paid_conflict_events
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_integral_amounts();
-- [jooq ignore stop]
