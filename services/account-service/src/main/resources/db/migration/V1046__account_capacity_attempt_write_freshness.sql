-- The existing evaluation guard makes this column immutable with the canonical evidence.
-- Earlier evaluations keep NULL and cannot authorize fresh paid capacity mutations.
ALTER TABLE account_tenant_capacity_evaluations
    ADD COLUMN original_paid_cutoff TIMESTAMPTZ,
    ADD CONSTRAINT account_tenant_capacity_original_paid_cutoff_check
        CHECK (original_paid_cutoff >= expires_at);

-- Add a write-time fence without rewriting retained reservations, evaluations or prior guards.
-- Expiry never releases a hold. Existing attempt replay and recovery remain valid after expiry.
-- [jooq ignore start]
CREATE FUNCTION account_tenant_capacity_attempt_freshness_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    evaluation account_tenant_capacity_evaluations%ROWTYPE;
    canonical_text TEXT;
    source_kind TEXT;
    observed_at TIMESTAMPTZ;
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.admission_attempt_id IS NOT DISTINCT FROM OLD.admission_attempt_id THEN
        RETURN NEW;
    END IF;
    SELECT * INTO evaluation FROM account_tenant_capacity_evaluations
        WHERE evaluation_identity = NEW.evaluation_identity FOR SHARE;
    -- Capture only after the evaluation lock. CURRENT_TIMESTAMP is frozen before lock waits.
    observed_at := clock_timestamp();
    IF NOT FOUND OR evaluation.evaluated_at > observed_at
        OR evaluation.expires_at <= observed_at OR NEW.expires_at <= observed_at
        OR NEW.expires_at > evaluation.expires_at THEN
        RAISE EXCEPTION 'Capacity admission attempt is stale at the reservation write boundary'
            USING ERRCODE = '23514', CONSTRAINT = 'account_tenant_capacity_attempt_freshness';
    END IF;
    IF evaluation.owner_service = 'game-session-service' THEN
        canonical_text := convert_from(evaluation.canonical_evidence, 'UTF8');
        source_kind := CASE WHEN canonical_text IS JSON OBJECT THEN canonical_text::jsonb->>'sourceKind' END;
        IF source_kind = 'PAID_HOSTING' AND evaluation.original_paid_cutoff IS NULL THEN
            RAISE EXCEPTION 'Fresh paid capacity needs its original provider cutoff'
                USING ERRCODE = '23514', CONSTRAINT = 'account_tenant_capacity_attempt_freshness';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER account_tenant_capacity_attempt_freshness
    AFTER INSERT OR UPDATE ON account_tenant_capacity_reservations
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_tenant_capacity_attempt_freshness_guard();
-- [jooq ignore stop]
