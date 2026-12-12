-- [jooq ignore start]
CREATE TABLE game_session_movement_root (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    command_id VARCHAR(64) NOT NULL CHECK (command_id COLLATE "C" ~ '^[A-Za-z0-9_-]{1,64}$'),
    plan_ordinal INTEGER NOT NULL CHECK (plan_ordinal = 0),
    namespace_id UUID NOT NULL,
    playable_state_scope TEXT NOT NULL CHECK (playable_state_scope IN ('SHARED','ISOLATED')),
    character_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    executor_fence BIGINT NOT NULL CHECK (executor_fence > 0),
    effect_id UUID NOT NULL DEFAULT uuidv7() UNIQUE CHECK (substring(effect_id::TEXT,15,1) = '7'),
    manifest_version INTEGER NOT NULL CHECK (manifest_version = 1),
    serializer TEXT NOT NULL CHECK (serializer = 'firemud/world-move-plan/be-v1'),
    manifest_bytes BYTEA NOT NULL CHECK (octet_length(manifest_bytes) BETWEEN 1 AND 512),
    request_digest VARCHAR(71) NOT NULL
        CHECK (request_digest = 'sha256:' || encode(sha256(manifest_bytes),'hex')),
    applied_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, game_instance_id, command_id, plan_ordinal)
);

CREATE UNIQUE INDEX ux_game_session_movement_root_held_actor
    ON game_session_movement_root (tenant_id, game_instance_id, namespace_id, character_id)
    WHERE applied_at IS NULL;

CREATE FUNCTION gs_guard_movement_root()
RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = pg_catalog
AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.applied_at IS NULL AND NEW.applied_at IS NOT NULL
            AND (to_jsonb(OLD) - 'applied_at') = (to_jsonb(NEW) - 'applied_at') THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'Game Session movement root and settled outcome are retained'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER guard_game_session_movement_root_row
    BEFORE UPDATE OR DELETE ON game_session_movement_root
    FOR EACH ROW EXECUTE FUNCTION gs_guard_movement_root();
CREATE TRIGGER guard_game_session_movement_root_truncate
    BEFORE TRUNCATE ON game_session_movement_root
    FOR EACH STATEMENT EXECUTE FUNCTION gs_guard_movement_root();

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_movement_root','game_session_movement_root','PROVENANCE','NOT_PAYLOAD',
    'RUNTIME_EVIDENCE_BLOCKING','UNRESOLVED_RETAINED',
    'The exact archived MOVE plan and its actor barrier remain with the original Game Session timeline. World acknowledgement is required before release. Never copy unresolved work into a fresh instance.');

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installed()')::regprocedure)
        INTO STRICT definition;
    original := $needle$WHERE version='1074.1'
    ) AND ($needle$;
    replacement := $replacement$WHERE version='1074.1'
    ) AND (
        SELECT count(*)=1 AND coalesce(bool_and(type='SQL'
            AND script='V1075__canonical_movement_root.sql' AND success),false)
        FROM "${flyway:table}" WHERE version='1075'
    ) AND ($replacement$;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog installation clause'; END IF;
    EXECUTE replace(definition,original,replacement);

    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_bytes(bigint)')::regprocedure)
        INTO STRICT definition;
    original := $needle$AND version IS DISTINCT FROM '1074.1'$needle$;
    replacement := original||E'\n            AND version IS DISTINCT FROM ''1075''';
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor history exclusion'; END IF;
    definition := replace(definition,original,replacement);
    original := $needle$SELECT 'MIGRATION','catalog-installation:1074.1','V1074.1__index_gameplay_admission_pointer_event_tenant_lookup.sql'$needle$;
    replacement := original||E'\n        UNION ALL\n        SELECT ''MIGRATION'',''catalog-installation:1075'',''V1075__canonical_movement_root.sql''';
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
