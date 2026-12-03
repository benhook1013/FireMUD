-- Require the first authorizing receipt to finish the exact checkout in its transaction.
-- The existing receipt, completion, audit and source triggers validate their individual bindings.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_receipt_completion_consistency() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status IN ('trialing', 'active', 'past_due', 'grace') AND EXISTS (
        SELECT 1 FROM subscription_first_invoice_confirmations c
        WHERE c.subscription_id = NEW.subscription_id AND c.lifecycle_request_id = NEW.request_id
    ) AND NOT EXISTS (
        SELECT 1 FROM subscription_first_invoice_completions c
        JOIN subscription_first_invoices i USING (subscription_id)
        JOIN subscription_provisioning_work w
            ON w.request_id = i.creation_request_id AND w.subscription_id = i.subscription_id
        WHERE c.subscription_id = NEW.subscription_id AND c.lifecycle_request_id = NEW.request_id
            AND c.receipt_digest = NEW.receipt_digest
            AND c.committed_transaction_id = NEW.committed_transaction_id
            AND w.phase = 'CONFIRMED'
    ) THEN
        RAISE EXCEPTION 'First authorizing hosting receipt requires same-transaction checkout completion'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_receipt_completion_consistency';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER first_invoice_receipt_completion_consistency
    AFTER INSERT ON subscription_lifecycle_receipts
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_receipt_completion_consistency();
-- [jooq ignore stop]
