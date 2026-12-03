-- Linked checkout work can settle through exact payment completion or exact unpaid cancellation.
-- A provisioning deadline or attempt budget cannot settle an already linked first invoice.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_subscription_provisioning_work_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Provisioning work is retained' USING ERRCODE = '23514';
    ELSIF TG_OP = 'INSERT' THEN
        IF NEW.phase <> 'RECONCILING' OR NEW.attempt_count <> 0 OR NEW.row_version <> 1
            OR NEW.failure_reason IS NOT NULL OR NEW.terminal_at IS NOT NULL THEN
            RAISE EXCEPTION 'Provisioning work must start unclaimed' USING ERRCODE = '23514';
        END IF;
    ELSE
        IF OLD.phase IN ('CONFIRMED','CANCELED','BILLING_RECONCILIATION_TERMINAL_FAILURE')
            OR (OLD.phase = 'AWAITING_PAYMENT' AND NEW.phase NOT IN ('CONFIRMED','CANCELED'))
            OR (NEW.phase = 'CANCELED' AND OLD.phase <> 'AWAITING_PAYMENT')
            OR (NEW.request_id, NEW.subscription_id, NEW.max_attempts, NEW.max_stalled_attempts,
                NEW.lease_millis, NEW.backoff_millis, NEW.deadline_at)
                IS DISTINCT FROM (OLD.request_id, OLD.subscription_id, OLD.max_attempts, OLD.max_stalled_attempts,
                    OLD.lease_millis, OLD.backoff_millis, OLD.deadline_at)
            OR NEW.row_version <> OLD.row_version + 1 THEN
            RAISE EXCEPTION 'Provisioning identity, limits or terminal fence rejected' USING ERRCODE = '23514';
        END IF;
        IF NEW.phase = 'CLAIMED' THEN
            IF NEW.attempt_count <> OLD.attempt_count + 1 OR NEW.last_attempt_id IS NOT DISTINCT FROM OLD.last_attempt_id
                OR NEW.attempt_count > NEW.max_attempts OR NEW.attempt_count > NEW.max_stalled_attempts THEN
                RAISE EXCEPTION 'Provisioning claim count or attempt fence rejected' USING ERRCODE = '23514';
            END IF;
        ELSIF (NEW.attempt_count, NEW.last_attempt_id, NEW.subscription_row_version, NEW.lease_expires_at)
            IS DISTINCT FROM (OLD.attempt_count, OLD.last_attempt_id, OLD.subscription_row_version, OLD.lease_expires_at) THEN
            RAISE EXCEPTION 'Provisioning settlement cannot replace its attempt' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
-- [jooq ignore stop]
