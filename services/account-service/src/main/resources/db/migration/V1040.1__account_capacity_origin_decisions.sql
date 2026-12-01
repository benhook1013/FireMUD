-- Retain the exact Account decision before a new reservation or rearm can commit.
CREATE TABLE account_capacity_origin_decisions (
  tenant_uuid uuid NOT NULL,
  request_id uuid NOT NULL,
  admission_id uuid NOT NULL,
  capacity_rearm_fence bigint NOT NULL CHECK (capacity_rearm_fence > 0),
  admission_attempt_id uuid NOT NULL,
  mutation_digest text NOT NULL CHECK (mutation_digest ~ '^[0-9a-f]{64}$'),
  canonical_payload bytea NOT NULL CHECK (octet_length(canonical_payload) BETWEEN 1 AND 524288),
  refusal_code text,
  evaluation_identity varchar(71) REFERENCES account_tenant_capacity_evaluations(evaluation_identity),
  decision text NOT NULL CHECK (decision IN ('ACCEPTED', 'NO_ACCEPT')),
  decision_id uuid NOT NULL UNIQUE CHECK (decision_id <> '00000000-0000-0000-0000-000000000000'),
  PRIMARY KEY (tenant_uuid, request_id, admission_id, capacity_rearm_fence),
  CHECK (decision <> 'NO_ACCEPT' OR capacity_rearm_fence = 1),
  CONSTRAINT account_capacity_origin_evaluation_required
      CHECK (decision <> 'ACCEPTED' OR evaluation_identity IS NOT NULL),
  CONSTRAINT account_capacity_origin_refusal_code_check CHECK (
      refusal_code IS NULL OR (
          decision = 'NO_ACCEPT'
          AND refusal_code IN ('CAPACITY_QUOTA_EXCEEDED', 'CAPACITY_EVALUATION_EXPIRED'))),
  CONSTRAINT account_capacity_origin_refusal_cause_required
      CHECK (decision <> 'NO_ACCEPT' OR refusal_code IS NOT NULL)
);

CREATE UNIQUE INDEX account_capacity_origin_attempt_unique
    ON account_capacity_origin_decisions (admission_attempt_id);

CREATE INDEX account_capacity_origin_refusals_by_tenant
    ON account_capacity_origin_decisions (tenant_uuid, request_id)
    WHERE decision = 'NO_ACCEPT';

-- Provision a finite refusal budget explicitly for each tenant.
CREATE TABLE account_capacity_origin_refusal_budget (
    tenant_uuid UUID PRIMARY KEY
        REFERENCES account_canonical_tenant_identity_claims(canonical_tenant_id),
    maximum_refusals INTEGER NOT NULL CHECK (maximum_refusals > 0)
);

CREATE TABLE account_capacity_origin_refusal_slots (
    tenant_uuid UUID NOT NULL,
    slot BIGINT NOT NULL CHECK (slot > 0),
    decision_id UUID NOT NULL UNIQUE REFERENCES account_capacity_origin_decisions(decision_id),
    PRIMARY KEY (tenant_uuid, slot)
);

-- [jooq ignore start]
CREATE FUNCTION account_capacity_origin_decision_immutable() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'Account capacity origin decisions are immutable';
END
$$;
CREATE TRIGGER account_capacity_origin_decision_immutable
BEFORE UPDATE OR DELETE ON account_capacity_origin_decisions
FOR EACH ROW EXECUTE FUNCTION account_capacity_origin_decision_immutable();
CREATE TRIGGER account_capacity_origin_decision_no_truncate
BEFORE TRUNCATE ON account_capacity_origin_decisions
FOR EACH STATEMENT EXECUTE FUNCTION account_capacity_origin_decision_immutable();

CREATE FUNCTION account_capacity_origin_reservation_guard() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
  -- Existing reservation recovery does not need invented historical origin evidence.
  -- The reservation state guard independently keeps the evaluation immutable within an attempt.
  IF TG_OP = 'UPDATE' AND NEW.tenant_uuid = OLD.tenant_uuid
      AND NEW.request_id = OLD.request_id AND NEW.admission_id = OLD.admission_id
      AND NEW.mutation_digest = OLD.mutation_digest
      AND NEW.admission_attempt_id = OLD.admission_attempt_id
      AND NEW.capacity_rearm_fence = OLD.capacity_rearm_fence
      AND NEW.canonical_payload = OLD.canonical_payload THEN
    RETURN NEW;
  END IF;
  IF EXISTS (
      SELECT 1 FROM account_capacity_origin_decisions d
      WHERE d.tenant_uuid = NEW.tenant_uuid AND d.request_id = NEW.request_id
        AND d.admission_id = NEW.admission_id AND d.decision = 'NO_ACCEPT') THEN
    RAISE EXCEPTION 'Retained Account refusal excludes reservation creation or rearm';
  END IF;
  IF NOT EXISTS (
      SELECT 1 FROM account_capacity_origin_decisions d
      WHERE d.tenant_uuid = NEW.tenant_uuid AND d.request_id = NEW.request_id
        AND d.admission_id = NEW.admission_id
        AND d.capacity_rearm_fence = NEW.capacity_rearm_fence
        AND d.admission_attempt_id = NEW.admission_attempt_id
        AND d.mutation_digest = NEW.mutation_digest
        AND d.canonical_payload = NEW.canonical_payload
        AND d.evaluation_identity = NEW.evaluation_identity AND d.decision = 'ACCEPTED') THEN
    RAISE EXCEPTION 'Exact Account ACCEPTED origin decision required';
  END IF;
  RETURN NEW;
END
$$;
CREATE TRIGGER account_capacity_origin_reservation_guard
BEFORE INSERT OR UPDATE ON account_tenant_capacity_reservations
FOR EACH ROW EXECUTE FUNCTION account_capacity_origin_reservation_guard();

CREATE FUNCTION account_capacity_origin_decision_completion_guard() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.decision = 'ACCEPTED' AND NOT EXISTS (
      SELECT 1 FROM account_tenant_capacity_reservations r
      WHERE r.tenant_uuid = NEW.tenant_uuid AND r.request_id = NEW.request_id
        AND r.admission_id = NEW.admission_id
        AND r.capacity_rearm_fence = NEW.capacity_rearm_fence
        AND r.admission_attempt_id = NEW.admission_attempt_id
        AND r.mutation_digest = NEW.mutation_digest
        AND r.canonical_payload = NEW.canonical_payload
        AND r.evaluation_identity = NEW.evaluation_identity) THEN
    RAISE EXCEPTION 'ACCEPTED origin decision must commit with exact reservation';
  END IF;
  IF NEW.decision = 'NO_ACCEPT' AND EXISTS (
      SELECT 1 FROM account_tenant_capacity_reservations r
      WHERE r.tenant_uuid = NEW.tenant_uuid AND r.request_id = NEW.request_id
        AND r.admission_id = NEW.admission_id) THEN
    RAISE EXCEPTION 'NO_ACCEPT cannot contradict retained reservation';
  END IF;
  RETURN NULL;
END
$$;
CREATE CONSTRAINT TRIGGER account_capacity_origin_decision_completion_guard
AFTER INSERT ON account_capacity_origin_decisions
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION account_capacity_origin_decision_completion_guard();

CREATE FUNCTION guard_account_capacity_origin_refusal_budget() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    -- A same-value update serializes competing refusal writers under SERIALIZABLE.
    IF TG_OP = 'UPDATE' AND NEW IS NOT DISTINCT FROM OLD THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'Capacity refusal budget is immutable' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER account_capacity_origin_refusal_budget_guard
    BEFORE UPDATE OR DELETE ON account_capacity_origin_refusal_budget
    FOR EACH ROW EXECUTE FUNCTION guard_account_capacity_origin_refusal_budget();
CREATE TRIGGER account_capacity_origin_refusal_budget_no_truncate
    BEFORE TRUNCATE ON account_capacity_origin_refusal_budget
    FOR EACH STATEMENT EXECUTE FUNCTION account_capacity_origin_decision_immutable();

CREATE FUNCTION guard_account_capacity_origin_refusal_slot_source() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM account_capacity_origin_decisions
        WHERE decision_id = NEW.decision_id AND tenant_uuid = NEW.tenant_uuid AND decision = 'NO_ACCEPT'
    ) THEN
        RAISE EXCEPTION 'Capacity refusal slot requires its original tenant refusal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER account_capacity_origin_refusal_slot_source
    BEFORE INSERT ON account_capacity_origin_refusal_slots
    FOR EACH ROW EXECUTE FUNCTION guard_account_capacity_origin_refusal_slot_source();

CREATE TRIGGER account_capacity_origin_refusal_slot_immutable
    BEFORE UPDATE OR DELETE ON account_capacity_origin_refusal_slots
    FOR EACH ROW EXECUTE FUNCTION account_capacity_origin_decision_immutable();

CREATE TRIGGER account_capacity_origin_refusal_slots_no_truncate
    BEFORE TRUNCATE ON account_capacity_origin_refusal_slots
    FOR EACH STATEMENT EXECUTE FUNCTION account_capacity_origin_decision_immutable();

CREATE FUNCTION require_account_capacity_origin_refusal_budget() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE refusal_limit INTEGER; last_slot BIGINT;
BEGIN
    IF NEW.decision <> 'NO_ACCEPT' THEN RETURN NEW; END IF;

    -- Keep the same serializable tenant guard and immutable provisioned limit.
    UPDATE account_capacity_origin_refusal_budget
       SET maximum_refusals = maximum_refusals
     WHERE tenant_uuid = NEW.tenant_uuid
     RETURNING maximum_refusals INTO refusal_limit;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Capacity refusal budget is unavailable' USING ERRCODE = '23514';
    END IF;

    SELECT COALESCE((
        SELECT slot
        FROM account_capacity_origin_refusal_slots
        WHERE tenant_uuid = NEW.tenant_uuid
        ORDER BY slot DESC
        LIMIT 1
    ), 0) INTO last_slot;
    IF last_slot >= refusal_limit THEN
        RAISE EXCEPTION 'Capacity refusal budget is exhausted' USING ERRCODE = '23514';
    END IF;

    INSERT INTO account_capacity_origin_refusal_slots (tenant_uuid, slot, decision_id)
    VALUES (NEW.tenant_uuid, last_slot + 1, NEW.decision_id);
    RETURN NEW;
END;
$$;

-- Charge only an inserted refusal after PostgreSQL arbitrates the attempt identity.
CREATE TRIGGER account_capacity_origin_refusal_budget_required
    AFTER INSERT ON account_capacity_origin_decisions
    FOR EACH ROW EXECUTE FUNCTION require_account_capacity_origin_refusal_budget();

CREATE OR REPLACE FUNCTION account_tenant_capacity_exact_usage() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE held NUMERIC; used NUMERIC; actual account_tenant_capacity_usage%ROWTYPE; observed TIMESTAMPTZ;
BEGIN
    SELECT * INTO actual FROM account_tenant_capacity_usage
        WHERE tenant_uuid = NEW.tenant_uuid AND owner_service = NEW.owner_service FOR UPDATE;
    SELECT COALESCE(sum(capacity_delta) FILTER (WHERE state IN ('RESERVED', 'QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION')), 0),
           COALESCE(sum(capacity_delta) FILTER (WHERE state = 'FINALIZED'), 0)
      INTO held, used FROM account_tenant_capacity_reservations
      WHERE tenant_uuid = NEW.tenant_uuid AND owner_service = NEW.owner_service;
    IF actual.tenant_uuid IS NULL OR held <> actual.held_units OR used <> actual.used_units THEN
        RAISE EXCEPTION 'Capacity usage differs from its complete durable reservation inventory' USING ERRCODE = '23514';
    END IF;
    -- This runs after inventory validation for a new reservation attempt. PostgreSQL time
    -- is the sole lifetime authority. Later recovery or settlement of the same retained
    -- attempt may occur after expiry.
    IF TG_TABLE_NAME = 'account_tenant_capacity_reservations' THEN
        IF TG_OP = 'INSERT' OR NEW.admission_attempt_id IS DISTINCT FROM OLD.admission_attempt_id THEN
            observed := clock_timestamp();
            IF NOT EXISTS (
                SELECT 1 FROM account_capacity_origin_decisions origin
                JOIN account_tenant_capacity_evaluations evaluation
                  ON evaluation.evaluation_identity = origin.evaluation_identity
                WHERE origin.tenant_uuid = NEW.tenant_uuid AND origin.request_id = NEW.request_id
                  AND origin.admission_id = NEW.admission_id
                  AND origin.capacity_rearm_fence = NEW.capacity_rearm_fence
                  AND origin.admission_attempt_id = NEW.admission_attempt_id
                  AND origin.mutation_digest = NEW.mutation_digest
                  AND origin.canonical_payload = NEW.canonical_payload
                  AND origin.decision = 'ACCEPTED'
                  AND origin.evaluation_identity = NEW.evaluation_identity
                  AND evaluation.evaluated_at <= observed AND observed < evaluation.expires_at
                  AND NEW.expires_at > evaluation.evaluated_at
                  AND NEW.expires_at <= evaluation.expires_at
            ) THEN
                RAISE EXCEPTION 'Retained capacity evaluation is outside its lifetime at deferred reservation validation'
                    USING ERRCODE = 'P1040';
            END IF;
        END IF;
    END IF;
    RETURN NULL;
END;
$$;
-- [jooq ignore stop]
