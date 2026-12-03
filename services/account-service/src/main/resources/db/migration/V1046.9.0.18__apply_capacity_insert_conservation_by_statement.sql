-- Reserve conservation changes from actual INSERT winners before their named completeness check.
-- Freeze the reservation writers while replacing the two INSERT triggers.
-- [jooq ignore start]
LOCK TABLE account_tenant_capacity_usage, account_tenant_capacity_reservations
    IN SHARE ROW EXCLUSIVE MODE;
-- [jooq ignore stop]

ALTER TABLE account_tenant_capacity_conservation
    ADD COLUMN insert_batch_witness BOOLEAN NOT NULL DEFAULT FALSE;

-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_tenant_capacity_conservation_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- Within the existing DML boundary only the usage-birth and reservation-delta triggers
    -- below write this table. Direct DML cannot supply trigger nesting. DDL/disabled triggers
    -- are not an alternate owner API. A bootstrap update nests birth at depth three.
    IF TG_OP IN ('DELETE', 'TRUNCATE') OR pg_trigger_depth() < 2 THEN
        RAISE EXCEPTION 'Capacity conservation is writable only by its nested owner triggers'
            USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.insert_batch_witness OR NEW.held_units <> 0 OR NEW.used_units <> 0 OR NOT EXISTS (
            SELECT 1 FROM account_tenant_capacity_usage usage
            JOIN account_tenant_creation_bootstrap_operations bootstrap
                ON bootstrap.request_id = usage.bootstrap_request_id
                AND bootstrap.tenant_uuid = usage.tenant_uuid
            JOIN account_fresh_tenant_identity_associations birth
                ON birth.canonical_tenant_id = usage.tenant_uuid
            WHERE usage.tenant_uuid = NEW.tenant_uuid AND usage.owner_service = NEW.owner_service
                AND usage.held_units = 0 AND usage.used_units = 0 AND usage.usage_revision = 1
                AND bootstrap.status = 'COMMITTED' AND bootstrap.gameplay_admission_allowed IS FALSE
                AND bootstrap.baseline_event_sequence = 0
                AND bootstrap.creation_operation_id = birth.operation_id
                AND birth.evidence_digest = usage.creation_evidence_digest
                AND birth.capacity_birth_transaction = pg_current_xact_id()::TEXT) THEN
            RAISE EXCEPTION 'Capacity conservation birth requires exact same-transaction zero usage'
                USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.tenant_uuid IS DISTINCT FROM OLD.tenant_uuid
        OR NEW.owner_service IS DISTINCT FROM OLD.owner_service
        OR NEW.used_units < OLD.used_units
        OR (NEW.insert_batch_witness IS DISTINCT FROM OLD.insert_batch_witness
            AND (NEW.held_units < OLD.held_units OR NEW.used_units IS DISTINCT FROM OLD.used_units))
        OR (NEW.held_units > OLD.held_units AND NEW.used_units <> OLD.used_units)
        OR (NEW.used_units > OLD.used_units
            AND OLD.held_units::NUMERIC - NEW.held_units <> NEW.used_units::NUMERIC - OLD.used_units) THEN
        RAISE EXCEPTION 'Capacity conservation permits only immutable-key reservation deltas'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION account_tenant_capacity_conservation_insert_batch()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE batch RECORD;
BEGIN
    -- All admitted INSERTs start RESERVED. The transition table omits ON CONFLICT losers.
    FOR batch IN
        SELECT tenant_uuid, owner_service, sum(capacity_delta)::BIGINT AS held_delta
        FROM inserted_capacity_reservations
        GROUP BY tenant_uuid, owner_service
        ORDER BY tenant_uuid, owner_service
    LOOP
        PERFORM 1 FROM account_tenant_capacity_usage
            WHERE tenant_uuid = batch.tenant_uuid AND owner_service = batch.owner_service
            FOR NO KEY UPDATE;
        UPDATE account_tenant_capacity_conservation
            SET held_units = held_units + batch.held_delta,
                insert_batch_witness = NOT insert_batch_witness
            WHERE tenant_uuid = batch.tenant_uuid AND owner_service = batch.owner_service;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Capacity reservation requires its protected conservation baseline'
                USING ERRCODE = '23514';
        END IF;
    END LOOP;
    RETURN NULL;
END;
$$;

DROP TRIGGER account_tenant_capacity_reservation_aggregate_insert
    ON account_tenant_capacity_reservations;
DROP TRIGGER account_tenant_capacity_reservation_complete_insert
    ON account_tenant_capacity_reservations;

CREATE TRIGGER account_tenant_capacity_reservation_aggregate_insert
    AFTER INSERT ON account_tenant_capacity_reservations
    REFERENCING NEW TABLE AS inserted_capacity_reservations
    FOR EACH STATEMENT EXECUTE FUNCTION account_tenant_capacity_conservation_insert_batch();

-- Advance this witness once per affected key even for a zero-unit batch. The same named
-- constraint now observes completed INSERT arithmetic; UPDATE deltas never advance it.
CREATE CONSTRAINT TRIGGER account_tenant_capacity_reservation_complete_insert
    AFTER UPDATE ON account_tenant_capacity_conservation
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (OLD.insert_batch_witness IS DISTINCT FROM NEW.insert_batch_witness)
    EXECUTE FUNCTION account_tenant_capacity_exact_usage();
-- [jooq ignore stop]
