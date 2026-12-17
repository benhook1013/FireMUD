ALTER TABLE game_instances
    ADD COLUMN stop_request_id UUID,
    ADD COLUMN stop_expected_active_epoch BIGINT,
    ADD CONSTRAINT chk_game_instance_ordinary_stop_dispatch CHECK (
        (stop_request_id IS NULL AND stop_expected_active_epoch IS NULL)
        OR (stop_request_id IS NOT NULL AND status = 'STOPPING'
            AND (stop_expected_active_epoch IS NULL OR stop_expected_active_epoch > 0))
    );

-- Bind the new dispatch columns and constraint to the current owner catalog.
-- [jooq ignore start]
DO $migration$
DECLARE
    definition TEXT;
    original TEXT := $needle$        ('1066.2','V1066.2__retain_legacy_game_manifest_without_writers.sql');$needle$;
    replacement TEXT := left(original,-1)||E',\n'||
        $entry$        ('1067','V1067__retain_ordinary_world_stop_dispatch.sql');$entry$;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog installer registry';
    END IF;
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
