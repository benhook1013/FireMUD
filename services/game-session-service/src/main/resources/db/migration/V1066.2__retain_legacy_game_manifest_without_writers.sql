-- Preserve all existing legacy source rows while retiring the unsupported writer.
-- [jooq ignore start]
CREATE FUNCTION reject_gs_legacy_game_manifest_mutation() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION 'Legacy Game Session manifests are retained read-only'
        USING ERRCODE='23514';
END;
$$;

CREATE TRIGGER gs_legacy_manifest_retention BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
    ON game_manifest FOR EACH STATEMENT EXECUTE FUNCTION reject_gs_legacy_game_manifest_mutation();

DO $migration$
DECLARE
    definition TEXT;
    original TEXT := $needle$        ('1066.1','V1066.1__transferred_capacity_origin_recovery.sql');$needle$;
    replacement TEXT := left(original,-1)||E',\n'||
        $entry$        ('1066.2','V1066.2__retain_legacy_game_manifest_without_writers.sql');$entry$;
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
