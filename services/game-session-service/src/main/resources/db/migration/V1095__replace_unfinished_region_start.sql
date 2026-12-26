-- A region's first start belongs to one PLAY attempt. Until the region has an owner row, a later
-- attempt may take its place. The old row stays as evidence that its attempt may have reached Redis.

-- [jooq ignore start]
DO $migration$
DECLARE
    definition TEXT;
    replaced TEXT;
BEGIN
    -- What Redis held when a start was prepared: nothing, or an unfinished start's baseline.
    SELECT pg_get_constraintdef(oid) INTO STRICT definition FROM pg_constraint
     WHERE conrelid = 'game_session_region_timeline_preparation'::regclass
       AND conname = 'ck_game_session_region_timeline_preparation_source';
    replaced := regexp_replace(definition,
        '\(\(timeline_preimage_state\)::text = ''ABSENT''::text\)',
        '((timeline_preimage_state)::text IN (''ABSENT'', ''STARTED''))');
    IF replaced = definition THEN
        RAISE EXCEPTION 'Expected exact predecessor region start source check'; END IF;
    ALTER TABLE game_session_region_timeline_preparation
        DROP CONSTRAINT ck_game_session_region_timeline_preparation_source;
    EXECUTE 'ALTER TABLE game_session_region_timeline_preparation'
        || ' ADD CONSTRAINT ck_game_session_region_timeline_preparation_source ' || replaced;
END;
$migration$;

ALTER TABLE game_session_region_timeline_preparation
    DROP CONSTRAINT ck_game_session_region_timeline_preparation_phase;
ALTER TABLE game_session_region_timeline_preparation
    ADD CONSTRAINT ck_game_session_region_timeline_preparation_phase CHECK (
        (phase IN ('PREPARED', 'INITIALIZING')
            AND lease_token_correlation IS NULL
            AND executor_fence IS NULL
            AND redis_meta_digest IS NULL)
        OR
        (phase IN ('REDIS_INITIALIZED', 'INSTALLED')
            AND lease_token_correlation IS NOT NULL
            AND lease_token_correlation ~ '^[0-9a-f]{64}$'
            AND (executor_fence IS NOT NULL) = (phase = 'INSTALLED')
            AND coalesce(executor_fence, 1) > 0
            AND redis_meta_digest IS NOT NULL
            AND redis_meta_digest ~ '^[0-9a-f]{64}$')
        OR
        -- Keeps what was known: a recorded baseline that is now missing is lost data.
        (phase = 'SUPERSEDED'
            AND executor_fence IS NULL
            AND (lease_token_correlation IS NULL) = (redis_meta_digest IS NULL)));

ALTER TABLE game_session_region_timeline_preparation
    DROP CONSTRAINT ux_game_session_region_timeline_preparation_scope;
CREATE UNIQUE INDEX ux_game_session_region_timeline_preparation_scope
    ON game_session_region_timeline_preparation (tenant_id, game_instance_id, region_id)
    WHERE phase <> 'SUPERSEDED';
CREATE INDEX ix_game_session_region_timeline_preparation_starts
    ON game_session_region_timeline_preparation (tenant_id, game_instance_id, region_id);

CREATE FUNCTION gs_guard_region_start_supersession() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.phase = 'SUPERSEDED' AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'A superseded region start is final'
            USING ERRCODE = '23514', CONSTRAINT = 'gs_region_start_superseded_final';
    END IF;
    IF OLD.phase <> 'SUPERSEDED' AND NEW.phase = 'SUPERSEDED'
        AND (OLD.phase = 'INSTALLED' OR EXISTS (
            SELECT 1 FROM game_session_region_runtime_status status
             WHERE status.tenant_id = OLD.tenant_id
               AND status.game_instance_id = OLD.game_instance_id
               AND status.region_id = OLD.region_id)) THEN
        RAISE EXCEPTION 'A region with an owner keeps its start'
            USING ERRCODE = '23514', CONSTRAINT = 'gs_region_start_superseded_unowned';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_start_supersession
    BEFORE UPDATE ON game_session_region_timeline_preparation
    FOR EACH ROW EXECUTE FUNCTION gs_guard_region_start_supersession();

DO $migration$
DECLARE definition text; original text; replacement text;
BEGIN
    SELECT pg_get_functiondef('gs_runtime_family_catalog_installers()'::regprocedure) INTO STRICT definition;
    original := $needle$        ('1094','V1094__region_commands.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1095','V1095__replace_unfinished_region_start.sql');$entry$;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog installer registry'; END IF;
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
