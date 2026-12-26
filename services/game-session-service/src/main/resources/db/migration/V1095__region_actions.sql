-- [jooq ignore start]
-- V1094 and its PostgreSQL-only tables are outside the code generator.
-- Only PLAY and a successful step finish install World evidence. An actor
-- without a placement cannot submit an item action or appear in a room.
ALTER TABLE gs_command_actor
    ADD COLUMN place_stale BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN display_name TEXT CHECK (length(display_name) > 0),
    ADD COLUMN room_instance_id BIGINT CHECK (room_instance_id > 0),
    ADD COLUMN location_version BIGINT CHECK (location_version >= 0),
    ADD COLUMN lifecycle_epoch BIGINT CHECK (lifecycle_epoch > 0),
    ADD CHECK (num_nonnulls(room_instance_id,location_version,lifecycle_epoch) IN (0,3));

-- Reset on every installation. An unresolved Entity subset blocks activation.
-- Without one, walking and talking may start before Entity answers.
ALTER TABLE gs_command_region ADD COLUMN entity_ready BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE gs_command_session ADD COLUMN away BOOLEAN NOT NULL DEFAULT FALSE;
-- Put the actor key first so a room probe cannot scan every session in the world.
CREATE INDEX gs_command_session_open ON gs_command_session
    (namespace_id,actor_id,tenant_id,game_instance_id) WHERE end_reason IS NULL;
-- Characters who left keep their row and place. Only connected ones belong in these lookups.
CREATE INDEX gs_command_room ON gs_command_actor
    (tenant_id,game_instance_id,region_id,region_epoch,room_instance_id,actor_id)
    WHERE open_binding_generation IS NOT NULL;
CREATE INDEX gs_command_named ON gs_command_actor
    (tenant_id,game_instance_id,lower(display_name),actor_id)
    WHERE open_binding_generation IS NOT NULL;

ALTER TABLE gs_command_batch
    ADD COLUMN entity_count INTEGER NOT NULL DEFAULT 0 CHECK (entity_count >= 0),
    ADD COLUMN entity_manifest BYTEA CHECK (octet_length(entity_manifest) > 0),
    ADD COLUMN entity_digest BYTEA CHECK (octet_length(entity_digest) = 32),
    ADD CHECK (entity_count <= member_count - world_count),
    ADD CHECK ((entity_count > 0) = (entity_digest IS NOT NULL)),
    ADD CHECK (entity_count = 0 OR entity_manifest IS NOT NULL OR finished_at IS NOT NULL),
    ADD CHECK (entity_manifest IS NULL OR (entity_count > 0 AND entity_digest = sha256(entity_manifest)));
ALTER TABLE gs_command_batch DROP CONSTRAINT gs_command_batch_check2;
ALTER TABLE gs_command_batch ADD CHECK (retry_state IS NULL OR retry_state = 'CONFLICT' OR world_count > 0 OR entity_count > 0);

-- Sealed non-steps retain their typed plan only while the command is live.
ALTER TABLE gs_region_command
    ADD COLUMN is_item BOOLEAN NOT NULL DEFAULT FALSE CHECK (NOT is_item OR NOT is_step),
    ADD COLUMN action_plan BYTEA CHECK (octet_length(action_plan) > 0),
    ADD COLUMN speech BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE gs_region_command DROP CONSTRAINT gs_region_command_check7;
ALTER TABLE gs_region_command DROP CONSTRAINT gs_region_command_check8;
ALTER TABLE gs_region_command ADD CHECK ((batch_id IS NOT NULL AND is_step) = (step_delay_ms IS NOT NULL)),
    ADD CHECK ((batch_id IS NOT NULL AND NOT is_step) = (action_plan IS NOT NULL)),
    ADD CHECK (NOT speech OR (action_plan IS NOT NULL AND NOT is_item AND effect_id IS NULL)),
    ADD CHECK (batch_id IS NULL OR is_step OR is_item OR speech),
    ADD CHECK ((batch_id IS NOT NULL) = (plan_refusal IS NOT NULL OR effect_id IS NOT NULL OR speech));

ALTER TABLE gs_command_history
    ADD COLUMN speech BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE gs_command_history DROP CONSTRAINT gs_command_history_check3;
ALTER TABLE gs_command_history ADD CHECK (NOT speech OR (state IN ('APPLIED','REFUSED') AND effect_id IS NULL AND result_version IS NULL)),
    ADD CHECK (state = 'REFUSED' OR (batch_id IS NOT NULL) = (effect_id IS NOT NULL OR speech));

DO $migration$
DECLARE definition text; original text := 'expected.world_manifest := NULL;';
BEGIN
    SELECT pg_get_functiondef('gs_guard_batch_retry()'::regprocedure) INTO STRICT definition;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor retry guard'; END IF;
    EXECUTE replace(definition,original,original||' expected.entity_manifest := NULL;');
END;
$migration$;

DO $migration$
DECLARE definition text; original text; replacement text;
BEGIN
    SELECT pg_get_functiondef('gs_runtime_family_catalog_installers()'::regprocedure) INTO STRICT definition;
    original := $needle$        ('1094','V1094__region_commands.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1095','V1095__region_actions.sql');$entry$;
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
