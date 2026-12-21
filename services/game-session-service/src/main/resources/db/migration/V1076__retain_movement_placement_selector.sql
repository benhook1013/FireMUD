ALTER TABLE game_session_canonical_binding_region_bridge_obligation
    ADD COLUMN movement_placement_request bytea;

-- [jooq ignore start]
ALTER TABLE game_session_canonical_binding_region_bridge_obligation
    ADD CONSTRAINT ck_gs_movement_placement_request CHECK (
        movement_placement_request IS NULL
        OR (world_source_kind = 'HUMAN_CAPTURE'
            AND status = 'ACKNOWLEDGED'
            AND octet_length(movement_placement_request) BETWEEN 1 AND 16384)
    );

CREATE FUNCTION gs_guard_movement_placement_request() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF NEW.movement_placement_request IS NOT DISTINCT FROM OLD.movement_placement_request THEN
            RETURN NEW;
        END IF;
        IF OLD.movement_placement_request IS NULL
            AND NEW.movement_placement_request IS NOT NULL
            AND OLD.status = 'REQUIRED'
            AND NEW.status = 'ACKNOWLEDGED' THEN
            RETURN NEW;
        END IF;
    ELSIF NEW.movement_placement_request IS NULL THEN
        RETURN NEW;
    END IF;

    RAISE EXCEPTION 'Movement placement selector is retained by the original region acknowledgement'
        USING ERRCODE = '23514', CONSTRAINT = 'gs_movement_placement_request_retained';
END;
$$;

CREATE TRIGGER gs_movement_placement_request_retained
    BEFORE INSERT OR UPDATE OF movement_placement_request
    ON game_session_canonical_binding_region_bridge_obligation
    FOR EACH ROW EXECUTE FUNCTION gs_guard_movement_placement_request();
-- [jooq ignore stop]
