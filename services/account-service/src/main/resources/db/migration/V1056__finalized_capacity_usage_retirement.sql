-- One exact Game Session terminal receipt retires the used units and lineage of one FINALIZED
-- reservation. The reservation, its result and its owner readback stay unchanged.
CREATE TABLE account_finalized_capacity_retirements (
    receipt_id UUID PRIMARY KEY,
    reservation_id UUID NOT NULL UNIQUE REFERENCES account_tenant_capacity_reservations(reservation_id),
    transition_id UUID NOT NULL UNIQUE,
    lease_id UUID NOT NULL UNIQUE REFERENCES account_gameplay_admission_lease_operations(lease_id),
    tenant_uuid UUID NOT NULL,
    owner_service VARCHAR(40) NOT NULL,
    retired_units BIGINT NOT NULL CHECK (retired_units > 0),
    receipt_digest VARCHAR(71) NOT NULL,
    canonical_receipt BYTEA NOT NULL CHECK (octet_length(canonical_receipt) BETWEEN 1 AND 1048576),
    retired_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (tenant_uuid, owner_service)
        REFERENCES account_tenant_capacity_usage(tenant_uuid, owner_service)
);

ALTER TABLE account_tenant_capacity_conservation
    ADD COLUMN retired_units BIGINT NOT NULL DEFAULT 0 CHECK (retired_units >= 0);

COMMENT ON TABLE account_tenant_capacity_conservation IS
    'Audited once, then trigger-maintained: held units, and used units as finalized minus retired.';

-- [jooq ignore start]
DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef(
        (quote_ident(current_schema()) || '.account_tenant_capacity_conservation_guard()')::regprocedure)
        INTO STRICT definition;
    original := $needle$        OR NEW.used_units < OLD.used_units
$needle$;
    replacement := $branch$        OR NEW.retired_units < OLD.retired_units
        OR (NEW.retired_units = OLD.retired_units AND NEW.used_units < OLD.used_units)
        OR (NEW.retired_units > OLD.retired_units AND (
            NEW.held_units <> OLD.held_units
            OR NEW.insert_batch_witness IS DISTINCT FROM OLD.insert_batch_witness
            OR OLD.used_units - NEW.used_units <> NEW.retired_units - OLD.retired_units))
$branch$;
    IF (length(definition) - length(replace(definition, original, ''))) / length(original) <> 1 THEN
        RAISE EXCEPTION 'Expected exact capacity conservation guard';
    END IF;
    definition := replace(definition, original, replacement);
    original := 'IF NEW.insert_batch_witness OR NEW.held_units <> 0';
    IF (length(definition) - length(replace(definition, original, ''))) / length(original) <> 1 THEN
        RAISE EXCEPTION 'Expected exact capacity conservation birth guard';
    END IF;
    EXECUTE replace(definition, original, original || ' OR NEW.retired_units <> 0');
END;
$migration$;

CREATE FUNCTION account_finalized_capacity_retirement_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Finalized capacity retirement receipts are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.receipt_digest IS DISTINCT FROM 'sha256:' || encode(sha256(NEW.canonical_receipt), 'hex')
        OR NOT EXISTS (
            SELECT 1 FROM account_tenant_capacity_reservations r
            JOIN account_gameplay_admission_lease_operations l ON l.lease_id = NEW.lease_id
            WHERE r.reservation_id = NEW.reservation_id AND r.state = 'FINALIZED'
              AND r.execution_status = 'COMMITTED' AND r.owner_service = 'game-session-service'
              AND r.tenant_uuid = NEW.tenant_uuid AND r.owner_service = NEW.owner_service
              AND r.capacity_delta = NEW.retired_units AND r.admission_id = NEW.transition_id
              AND l.status = 'COMMITTED' AND l.binding_decision_id = NEW.transition_id
              AND l.caller_workload = r.caller_workload
            FOR SHARE OF r, l) THEN
        RAISE EXCEPTION 'Retirement requires the exact finalized reservation and committed lineage'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_finalized_capacity_retirement_owner
    BEFORE INSERT OR UPDATE OR DELETE ON account_finalized_capacity_retirements
    FOR EACH ROW EXECUTE FUNCTION account_finalized_capacity_retirement_guard();
CREATE TRIGGER account_finalized_capacity_retirement_no_truncate
    BEFORE TRUNCATE ON account_finalized_capacity_retirements
    FOR EACH STATEMENT EXECUTE FUNCTION account_finalized_capacity_retirement_guard();

CREATE FUNCTION account_finalized_capacity_retirement_delta() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM account_tenant_capacity_usage
        WHERE tenant_uuid = NEW.tenant_uuid AND owner_service = NEW.owner_service FOR NO KEY UPDATE;
    UPDATE account_tenant_capacity_conservation
        SET used_units = used_units - NEW.retired_units,
            retired_units = retired_units + NEW.retired_units
        WHERE tenant_uuid = NEW.tenant_uuid AND owner_service = NEW.owner_service;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Capacity retirement requires its protected conservation baseline'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE TRIGGER account_finalized_capacity_retirement_aggregate
    AFTER INSERT ON account_finalized_capacity_retirements
    FOR EACH ROW EXECUTE FUNCTION account_finalized_capacity_retirement_delta();
-- The receipt and the usage decrement commit together or not at all.
CREATE CONSTRAINT TRIGGER account_finalized_capacity_retirement_complete
    AFTER INSERT ON account_finalized_capacity_retirements
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_tenant_capacity_exact_usage();

-- A retired lineage can never consume its rebind handle.
CREATE FUNCTION account_original_new_retired_lineage_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.handle_consumed_at_ms IS DISTINCT FROM OLD.handle_consumed_at_ms
        AND EXISTS (SELECT 1 FROM account_finalized_capacity_retirements r
            WHERE r.lease_id = OLD.lease_id) THEN
        RAISE EXCEPTION 'Retired original-new lineage cannot rebind' USING ERRCODE = '23514',
            CONSTRAINT = 'account_original_new_retired_lineage';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_original_new_retired_lineage_guard
    BEFORE UPDATE ON account_original_new_bound_gameplay_issuances
    FOR EACH ROW EXECUTE FUNCTION account_original_new_retired_lineage_guard();
-- [jooq ignore stop]
