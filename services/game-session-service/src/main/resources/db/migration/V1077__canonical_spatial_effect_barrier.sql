-- [jooq ignore start]
CREATE TABLE game_session_pickup_barrier (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    effect_id UUID NOT NULL CHECK (substring(effect_id::TEXT,15,1) = '7'
        AND substring(effect_id::TEXT,20,1) IN ('8','9','a','b')),
    request_digest VARCHAR(71) NOT NULL CHECK (request_digest COLLATE "C" ~ '^sha256:[0-9a-f]{64}$'),
    namespace_id UUID NOT NULL,
    playable_state_scope TEXT NOT NULL CHECK (playable_state_scope IN ('SHARED','ISOLATED')),
    character_id UUID NOT NULL,
    actor_entity_id BIGINT NOT NULL CHECK (actor_entity_id > 0),
    room_instance_id BIGINT NOT NULL CHECK (room_instance_id > 0),
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    executor_fence BIGINT NOT NULL CHECK (executor_fence > 0),
    settled_at TIMESTAMPTZ,
    outcome TEXT,
    entity_receipt_digest VARCHAR(71),
    PRIMARY KEY (tenant_id, game_instance_id, effect_id),
    CHECK ('00000000-0000-0000-0000-000000000000'::UUID
        NOT IN (tenant_id, game_instance_id, namespace_id, character_id, region_id)),
    CHECK (
        (settled_at IS NULL AND outcome IS NULL AND entity_receipt_digest IS NULL)
        OR (settled_at IS NOT NULL AND outcome IS NOT NULL AND outcome IN ('APPLIED','NOT_APPLIED')
            AND entity_receipt_digest IS NOT NULL
            AND entity_receipt_digest COLLATE "C" ~ '^sha256:[0-9a-f]{64}$')
    )
);

CREATE UNIQUE INDEX ux_game_session_pickup_barrier_held_actor
    ON game_session_pickup_barrier (tenant_id, game_instance_id, namespace_id, character_id)
    WHERE settled_at IS NULL;

CREATE FUNCTION gs_guard_pickup_barrier()
RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = pg_catalog
AS $$
BEGIN
    IF TG_OP = 'INSERT' AND NEW.settled_at IS NULL THEN
        RETURN NEW;
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.settled_at IS NULL AND NEW.settled_at IS NOT NULL
            AND (to_jsonb(OLD) - ARRAY['settled_at','outcome','entity_receipt_digest'])
                = (to_jsonb(NEW) - ARRAY['settled_at','outcome','entity_receipt_digest']) THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'Game Session PICKUP reservation and terminal evidence are retained'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER gs_guard_pickup_barrier_row
    BEFORE INSERT OR UPDATE OR DELETE ON game_session_pickup_barrier
    FOR EACH ROW EXECUTE FUNCTION gs_guard_pickup_barrier();
CREATE TRIGGER gs_guard_pickup_barrier_truncate
    BEFORE TRUNCATE ON game_session_pickup_barrier
    FOR EACH STATEMENT EXECUTE FUNCTION gs_guard_pickup_barrier();

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_pickup_barrier','game_session_pickup_barrier','PROVENANCE','NOT_PAYLOAD',
    'RUNTIME_EVIDENCE_BLOCKING','UNRESOLVED_RETAINED',
    'Retain the original PICKUP root binding and actor reservation until exact Entity terminal evidence; never copy unresolved work into a fresh instance.');

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installed()')::regprocedure)
        INTO STRICT definition;
    original := $needle$WHERE version='1076'
    ) AND ($needle$;
    replacement := $replacement$WHERE version='1076'
    ) AND (
        SELECT count(*)=1 AND coalesce(bool_and(type='SQL'
            AND script='V1077__canonical_spatial_effect_barrier.sql' AND success),false)
        FROM "${flyway:table}" WHERE version='1077'
    ) AND ($replacement$;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog installation clause'; END IF;
    EXECUTE replace(definition,original,replacement);

    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_bytes(bigint)')::regprocedure)
        INTO STRICT definition;
    original := $needle$AND version IS DISTINCT FROM '1076'$needle$;
    replacement := original||E'\n            AND version IS DISTINCT FROM ''1077''';
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor history exclusion'; END IF;
    definition := replace(definition,original,replacement);
    original := $needle$SELECT 'MIGRATION','catalog-installation:1076','V1076__retain_movement_placement_selector.sql'$needle$;
    replacement := original||E'\n        UNION ALL\n        SELECT ''MIGRATION'',''catalog-installation:1077'',''V1077__canonical_spatial_effect_barrier.sql''';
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
