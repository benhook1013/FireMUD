-- Complete the guarded UPDATE deltas before any immediate AFTER ROW conservation check.
-- Keep INSERT deltas AFTER ROW because ON CONFLICT can skip inserting a candidate row.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_tenant_capacity_conservation_delta() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE held_delta BIGINT; used_delta BIGINT;
BEGIN
    held_delta := CASE WHEN NEW.state IN ('RESERVED', 'QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION')
        THEN NEW.capacity_delta ELSE 0 END;
    used_delta := CASE WHEN NEW.state = 'FINALIZED' THEN NEW.capacity_delta ELSE 0 END;
    IF TG_OP = 'UPDATE' THEN
        held_delta := held_delta - CASE WHEN OLD.state IN
            ('RESERVED', 'QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION') THEN OLD.capacity_delta ELSE 0 END;
        used_delta := used_delta - CASE WHEN OLD.state = 'FINALIZED' THEN OLD.capacity_delta ELSE 0 END;
    END IF;

    PERFORM 1 FROM account_tenant_capacity_usage
        WHERE tenant_uuid = NEW.tenant_uuid AND owner_service = NEW.owner_service FOR NO KEY UPDATE;
    IF held_delta <> 0 OR used_delta <> 0 THEN
        UPDATE account_tenant_capacity_conservation
            SET held_units = held_units + held_delta, used_units = used_units + used_delta
            WHERE tenant_uuid = NEW.tenant_uuid AND owner_service = NEW.owner_service;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Capacity reservation requires its protected conservation baseline'
                USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER account_tenant_capacity_reservation_aggregate_update
    ON account_tenant_capacity_reservations;

-- PostgreSQL orders same-event BEFORE ROW triggers by name. Apply the delta only
-- after the origin and reservation fence guards accept the row. A rejected write
-- rolls back its aggregate changes with the rest of the statement.
CREATE TRIGGER account_tenant_capacity_reservation_z_aggregate_update
    BEFORE UPDATE ON account_tenant_capacity_reservations
    FOR EACH ROW WHEN (OLD.state IS DISTINCT FROM NEW.state)
    EXECUTE FUNCTION account_tenant_capacity_conservation_delta();
-- [jooq ignore stop]
