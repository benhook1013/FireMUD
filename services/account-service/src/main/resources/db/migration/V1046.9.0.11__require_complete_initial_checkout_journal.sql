-- Enforce completeness of new journals without changing retained rows.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_initial_checkout_complete()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- The existing BEFORE triggers assign the transaction ID and check exact billing proof.
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_first_invoice_dispatches dispatch
        JOIN subscription_first_invoice_authorizations auth
            USING (request_id, subscription_id, created_transaction_id)
        WHERE dispatch.request_id = NEW.request_id
            AND dispatch.subscription_id = NEW.subscription_id
            AND dispatch.created_transaction_id = NEW.created_transaction_id
            AND auth.authorization_version = 1
            AND auth.reauthentication_evidence_id = NEW.reauthentication_evidence_id
    ) THEN
        RAISE EXCEPTION 'First-invoice consent requires its initial dispatch and authorization at commit'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_initial_checkout_complete';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_initial_checkout_complete
    AFTER INSERT ON subscription_first_invoice_confirmations
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    EXECUTE FUNCTION account_first_invoice_initial_checkout_complete();
-- [jooq ignore stop]
