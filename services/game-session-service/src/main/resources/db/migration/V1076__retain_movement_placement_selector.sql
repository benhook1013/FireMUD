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

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installed()')::regprocedure)
        INTO STRICT definition;
    original := $needle$WHERE version='1075'
    ) AND ($needle$;
    replacement := $replacement$WHERE version='1075'
    ) AND (
        SELECT count(*)=1 AND coalesce(bool_and(type='SQL'
            AND script='V1076__retain_movement_placement_selector.sql' AND success),false)
        FROM "${flyway:table}" WHERE version='1076'
    ) AND ($replacement$;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog installation clause'; END IF;
    EXECUTE replace(definition,original,replacement);

    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_bytes(bigint)')::regprocedure)
        INTO STRICT definition;
    original := $needle$AND version IS DISTINCT FROM '1075'$needle$;
    replacement := original||E'\n            AND version IS DISTINCT FROM ''1076''';
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor history exclusion'; END IF;
    definition := replace(definition,original,replacement);
    original := $needle$SELECT 'MIGRATION','catalog-installation:1075','V1075__canonical_movement_root.sql'$needle$;
    replacement := original||E'\n        UNION ALL\n        SELECT ''MIGRATION'',''catalog-installation:1076'',''V1076__retain_movement_placement_selector.sql''';
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog marker'; END IF;
    EXECUTE replace(definition,original,replacement);
END;
$migration$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
