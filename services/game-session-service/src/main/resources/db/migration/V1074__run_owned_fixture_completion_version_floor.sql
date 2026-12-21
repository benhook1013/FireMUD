-- Preserve the exact fixture completion as a floor for the current RUNNING row.
-- [jooq ignore start]
DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())
        ||'.gs_has_current_run_owned_fixture_binding_source(game_session_canonical_binding_transition,game_session_canonical_instance_launch,game_instances)')::regprocedure)
        INTO STRICT definition;
    original := 'completion.completed_running_row_version = runtime.row_version';
    replacement := 'completion.completed_running_row_version <= runtime.row_version';
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact fixture completion version clause';
    END IF;
    EXECUTE replace(definition,original,replacement);

    -- Both exact history verification and canonical catalog facts derive from this registry.
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    original := $needle$        ('1073','V1073__run_owned_fixture_binding_runtime_fence.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1074','V1074__run_owned_fixture_completion_version_floor.sql');$entry$;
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
