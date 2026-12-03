-- Restore the original-consent deadline check for new version-one authorizations.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_initial_authorization_deadline()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_first_invoice_confirmations consent
        WHERE consent.request_id = NEW.request_id
            AND consent.subscription_id = NEW.subscription_id
            AND NEW.valid_until <= consent.valid_until
    ) THEN
        RAISE EXCEPTION 'Initial first-invoice authorization must expire within its exact original consent'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_initial_authorization_deadline';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_initial_authorization_deadline
    BEFORE INSERT ON subscription_first_invoice_authorizations
    FOR EACH ROW WHEN (NEW.authorization_version = 1)
    EXECUTE FUNCTION account_first_invoice_initial_authorization_deadline();
-- [jooq ignore stop]
