-- Fresh late-paid conflicts use the original signed intake chronology, as replay links already do.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_late_paid_conflict_intake_floor()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_first_invoice_confirmations consent
        JOIN stripe_event_inbox inbox ON inbox.provider_event_id = NEW.provider_event_id
        WHERE (consent.request_id, consent.subscription_id, consent.tuple_digest)
            = (NEW.request_id, NEW.subscription_id, NEW.tuple_digest)
            AND inbox.received_at >= consent.consented_at
    ) THEN
        RAISE EXCEPTION 'Late first-invoice payment intake predates original consent' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_conflict_intake_floor
    BEFORE INSERT ON subscription_first_invoice_late_paid_conflicts
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_conflict_intake_floor();

-- Claimed checkout uses the original operation's age, as unclaimed custody does.
CREATE FUNCTION account_first_invoice_claimed_unpaid_commit_cutoff()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE checked_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_lifecycle_operations operation
        WHERE operation.request_id = NEW.cancellation_request_id
            AND NEW.observed_at <= checked_at
            AND checked_at < NEW.read_started_at
                + operation.observation_age_millis * INTERVAL '1 millisecond'
    ) THEN
        RAISE EXCEPTION 'Claimed first-invoice unpaid observation expired before database commit'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_claimed_unpaid_commit_cutoff
    AFTER INSERT ON subscription_first_invoice_no_send_cancellations
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_claimed_unpaid_commit_cutoff();
-- [jooq ignore stop]
