-- LOOK, intake, sealing and finish all look up one character's commands. Without this index the
-- planner can choose any index of a nearly empty queue and then read the whole region's commands.
-- Tick selection uses the two region-led partial indexes, so this replaces the general waiting
-- index. Lead with the actor:
-- leading with the world would also tempt the planner to use it for lookups by command ID.

-- [jooq ignore start]
DROP INDEX gs_waiting_due;
CREATE INDEX gs_actor_work ON gs_region_command
    (actor_id, namespace_id, tenant_id, game_instance_id);

DO $migration$
DECLARE definition text; original text; replacement text;
BEGIN
    SELECT pg_get_functiondef('gs_runtime_family_catalog_installers()'::regprocedure) INTO STRICT definition;
    original := $needle$        ('1096','V1096__replace_unfinished_region_start.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1097','V1097__region_command_actor_index.sql');$entry$;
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
