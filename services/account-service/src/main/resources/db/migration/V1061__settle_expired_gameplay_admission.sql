-- One immutable row says that an expired original NEW admission attempt never was, and never will
-- be, admitted. Game Session names it over its own workload identity after it has durably excluded
-- FINAL, so no login credential is involved. Every later Account step of that attempt checks it.
-- An abort whose reply was lost keeps the cleanup identity it already had, beside this settlement's.
CREATE TABLE account_gameplay_admission_expiry_settlements (
    request_id UUID PRIMARY KEY REFERENCES account_gameplay_admission_lease_operations(request_id),
    settlement_id UUID NOT NULL UNIQUE,
    transition_id UUID NOT NULL UNIQUE,
    account_uuid UUID NOT NULL,
    lease_id UUID NOT NULL UNIQUE,
    lease_fence BIGINT NOT NULL CHECK (lease_fence > 0),
    lease_sha256 VARCHAR(64) NOT NULL CHECK (lease_sha256 ~ '^[0-9a-f]{64}$'),
    released_units BIGINT NOT NULL CHECK (released_units >= 0),
    settled_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- The expiry guard checks across tenants because the original lease binds the request and
-- transition, not a tenant column. Index only still-held or admitted capacity.
CREATE INDEX account_capacity_reservation_expiry_guard_idx
    ON account_tenant_capacity_reservations (request_id, admission_id)
    WHERE state IN ('RESERVED', 'FINALIZED');

-- [jooq ignore start]
CREATE FUNCTION account_gameplay_admission_expiry_settlement_guard() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE original account_gameplay_admission_lease_operations%ROWTYPE;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Expired admission settlement is retained' USING ERRCODE = '23514';
    END IF;
    PERFORM 1 FROM accounts WHERE account_uuid = NEW.account_uuid FOR UPDATE;
    SELECT * INTO original FROM account_gameplay_admission_lease_operations
        WHERE request_id = NEW.request_id FOR UPDATE;
    IF original.request_id IS NULL
        OR original.account_uuid <> NEW.account_uuid OR original.lease_id <> NEW.lease_id
        OR original.lease_fence <> NEW.lease_fence OR original.evidence_sha256 <> NEW.lease_sha256
        OR original.binding_decision_id IS DISTINCT FROM NEW.transition_id
        OR original.status = 'PENDING' THEN
        RAISE EXCEPTION 'Expired admission settlement requires its exact original lease'
            USING ERRCODE = '23514', CONSTRAINT = 'account_admission_expiry_settlement_source';
    END IF;
    IF original.expires_at_ms > floor(extract(epoch FROM clock_timestamp()) * 1000) THEN
        RAISE EXCEPTION 'Admission lease has not expired'
            USING ERRCODE = '23514', CONSTRAINT = 'account_admission_expiry_settlement_unexpired';
    END IF;
    IF EXISTS (SELECT 1 FROM account_original_new_bound_gameplay_issuances issued
            WHERE issued.lease_id = NEW.lease_id AND issued.confirmed_admission_at_ms IS NOT NULL)
        OR EXISTS (SELECT 1 FROM account_tenant_capacity_reservations held
            WHERE held.request_id = NEW.request_id AND held.admission_id = NEW.transition_id
              AND held.state IN ('RESERVED', 'FINALIZED')) THEN
        RAISE EXCEPTION 'An admitted or still held attempt cannot be settled as expired'
            USING ERRCODE = '23514', CONSTRAINT = 'account_admission_expiry_settlement_admitted';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_gameplay_admission_expiry_settlement_owner
    BEFORE INSERT OR UPDATE OR DELETE ON account_gameplay_admission_expiry_settlements
    FOR EACH ROW EXECUTE FUNCTION account_gameplay_admission_expiry_settlement_guard();
CREATE TRIGGER account_gameplay_admission_expiry_settlement_no_truncate
    BEFORE TRUNCATE ON account_gameplay_admission_expiry_settlements
    FOR EACH STATEMENT EXECUTE FUNCTION account_gameplay_admission_expiry_settlement_guard();

-- Credential issuance and FINAL confirmation already lock this Account row before they write.
CREATE FUNCTION account_settled_admission_issuance_guard() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM accounts WHERE account_uuid = NEW.account_uuid FOR UPDATE;
    IF EXISTS (SELECT 1 FROM account_gameplay_admission_expiry_settlements settled
        WHERE settled.lease_id = NEW.lease_id) THEN
        RAISE EXCEPTION 'A settled admission attempt can never be admitted' USING ERRCODE = '23514',
            CONSTRAINT = 'account_settled_admission_attempt';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_settled_admission_issuance
    BEFORE INSERT OR UPDATE ON account_original_new_bound_gameplay_issuances
    FOR EACH ROW EXECUTE FUNCTION account_settled_admission_issuance_guard();

-- Capacity is decided under the same Account row lock and SERIALIZABLE isolation as settlement.
CREATE FUNCTION account_settled_admission_capacity_guard() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM account_gameplay_admission_expiry_settlements settled
        WHERE settled.transition_id = NEW.admission_id OR settled.request_id = NEW.request_id) THEN
        RAISE EXCEPTION 'A settled admission attempt can never hold capacity' USING ERRCODE = '23514',
            CONSTRAINT = 'account_settled_admission_attempt';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_settled_admission_capacity
    BEFORE INSERT ON account_capacity_origin_decisions
    FOR EACH ROW EXECUTE FUNCTION account_settled_admission_capacity_guard();
-- [jooq ignore stop]
