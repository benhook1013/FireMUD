-- Tighten newly written first-invoice custody without rewriting retained rows.
-- A provider mapping for the original provisioning operation must have its immutable dispatch
-- receipt, and first-invoice custody may only commit from that dispatched operation.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_subscription_provider_history_source_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    current_row subscription%ROWTYPE;
BEGIN
    SELECT * INTO STRICT current_row FROM subscription WHERE subscription_id = NEW.subscription_id FOR UPDATE;
    IF current_row.status = 'canceled' OR current_row.superseded_at IS NOT NULL
        OR EXISTS (SELECT 1 FROM subscription_provider_terminal_resolutions WHERE subscription_id = NEW.subscription_id) THEN
        RAISE EXCEPTION 'Terminal subscription cannot acquire a new provider mapping' USING ERRCODE = '23514';
    END IF;

    IF NEW.operation_kind = 'SUBSCRIPTION_PROVISIONING' AND NEW.role = 'canonical' THEN
        IF current_row.status <> 'provisioning' OR NOT EXISTS (
                SELECT 1
                FROM subscription_provider_dispatch_claim dispatch
                WHERE dispatch.creation_request_id = NEW.request_id
                    AND dispatch.subscription_id = NEW.subscription_id
                    AND dispatch.provider_operation_id = NEW.provider_operation_id
                    AND dispatch.first_attempt_id IS NOT NULL
            ) THEN
            RAISE EXCEPTION 'Canonical provisioning provider mapping requires the exact live dispatch claim'
                USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_provider_link_custody';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

-- V1032 binds the dispatch to the exact creation, provider operation and first attempt.
-- Existing checkout constraint triggers retain their independent same-transaction custody checks.
CREATE FUNCTION account_first_invoice_dispatch_checkout_custody() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM subscription_provider_dispatch_claim dispatch
        WHERE dispatch.creation_request_id = NEW.creation_request_id
            AND dispatch.subscription_id = NEW.subscription_id
            AND dispatch.first_attempt_id IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'First invoice custody requires the exact original provider dispatch claim'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_provider_link_custody';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_dispatch_checkout_custody
    BEFORE INSERT ON subscription_first_invoices
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_dispatch_checkout_custody();
-- [jooq ignore stop]
