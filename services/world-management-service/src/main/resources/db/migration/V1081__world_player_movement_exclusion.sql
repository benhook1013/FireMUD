-- A move that Game Session prepared but whose outcome it cannot know, usually because its process
-- ended. World decides once: either the retained receipt stands, or this row says that the effect
-- never happened and never will. Both decisions take the same character_location row lock.
CREATE TABLE world_player_movement_exclusion (
    canonical_tenant_id UUID NOT NULL,
    canonical_game_instance_id UUID NOT NULL,
    effect_id UUID NOT NULL CHECK (substring(effect_id::TEXT, 15, 1) = '7'),
    playable_state_namespace_id UUID NOT NULL,
    character_id UUID NOT NULL,
    request_digest VARCHAR(71) NOT NULL CHECK (request_digest COLLATE "C" ~ '^sha256:[0-9a-f]{64}$'),
    operational_region_id UUID NOT NULL
        CHECK (operational_region_id <> '00000000-0000-0000-0000-000000000000'::UUID),
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    executor_fence BIGINT NOT NULL CHECK (executor_fence > 0),
    from_room_instance_id BIGINT NOT NULL CHECK (from_room_instance_id > 0),
    to_room_instance_id BIGINT NOT NULL CHECK (to_room_instance_id > 0),
    from_location_version BIGINT NOT NULL CHECK (from_location_version >= 0),
    PRIMARY KEY (canonical_tenant_id, canonical_game_instance_id, effect_id),
    FOREIGN KEY (canonical_tenant_id, playable_state_namespace_id, canonical_game_instance_id,
                 character_id) REFERENCES character_location ON DELETE RESTRICT,
    CHECK (from_room_instance_id <> to_room_instance_id)
);

-- [jooq ignore start]
REVOKE ALL ON world_player_movement_exclusion FROM PUBLIC;
CREATE TRIGGER trg_world_player_movement_exclusion_immutable
    BEFORE UPDATE OR DELETE ON world_player_movement_exclusion
    FOR EACH ROW EXECUTE FUNCTION world_runtime_catalog_immutable();
CREATE TRIGGER trg_world_player_movement_exclusion_no_truncate
    BEFORE TRUNCATE ON world_player_movement_exclusion
    FOR EACH STATEMENT EXECUTE FUNCTION world_runtime_catalog_immutable();

-- Returns the retained receipt, or a row of NULLs once the effect is excluded for good. It needs no
-- current lifecycle or registration, because it can only prevent a move.
CREATE FUNCTION world_settle_player_movement(
    p_tenant UUID, p_instance UUID, p_namespace UUID, p_scope TEXT, p_character UUID,
    p_effect UUID, p_request_digest TEXT, p_region UUID, p_region_epoch BIGINT,
    p_executor_fence BIGINT, p_from BIGINT, p_to BIGINT, p_expected_version BIGINT
) RETURNS world_player_movement_receipt
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}"
AS $$
DECLARE
    movement world_player_movement_receipt%ROWTYPE;
    excluded world_player_movement_exclusion%ROWTYPE;
    asked CONSTANT RECORD := ROW(p_namespace, p_character, p_request_digest, p_region, p_region_epoch,
        p_executor_fence, p_from, p_to, p_expected_version);
BEGIN
    -- The commit takes the same lock before it looks for either decision.
    PERFORM 1 FROM character_location l
    WHERE l.canonical_tenant_id = p_tenant AND l.canonical_game_instance_id = p_instance
        AND l.playable_state_namespace_id = p_namespace AND l.playable_state_scope = p_scope
        AND l.character_id = p_character
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'World movement requires its character location' USING ERRCODE = 'P0002';
    END IF;

    SELECT * INTO movement FROM world_player_movement_receipt
    WHERE canonical_tenant_id = p_tenant AND canonical_game_instance_id = p_instance
        AND effect_id = p_effect;
    IF FOUND THEN
        IF ROW(movement.playable_state_namespace_id, movement.character_id,
                movement.request_digest::TEXT, movement.operational_region_id, movement.region_epoch,
                movement.executor_fence, movement.from_room_instance_id,
                movement.to_room_instance_id, movement.from_location_version)
            IS DISTINCT FROM asked THEN
            RAISE EXCEPTION 'World movement effect differs from its retained request'
                USING ERRCODE = '23514';
        END IF;
        RETURN movement;
    END IF;

    SELECT * INTO excluded FROM world_player_movement_exclusion
    WHERE canonical_tenant_id = p_tenant AND canonical_game_instance_id = p_instance
        AND effect_id = p_effect;
    IF FOUND THEN
        IF ROW(excluded.playable_state_namespace_id, excluded.character_id,
                excluded.request_digest::TEXT, excluded.operational_region_id, excluded.region_epoch,
                excluded.executor_fence, excluded.from_room_instance_id,
                excluded.to_room_instance_id, excluded.from_location_version)
            IS DISTINCT FROM asked THEN
            RAISE EXCEPTION 'World movement exclusion differs from its retained request'
                USING ERRCODE = '23514';
        END IF;
        RETURN NULL;
    END IF;

    INSERT INTO world_player_movement_exclusion (
        canonical_tenant_id, canonical_game_instance_id, effect_id, playable_state_namespace_id,
        character_id, request_digest, operational_region_id, region_epoch, executor_fence,
        from_room_instance_id, to_room_instance_id, from_location_version
    ) VALUES (
        p_tenant, p_instance, p_effect, p_namespace, p_character, p_request_digest, p_region,
        p_region_epoch, p_executor_fence, p_from, p_to, p_expected_version
    );
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION world_settle_player_movement(
    UUID, UUID, UUID, TEXT, UUID, UUID, TEXT, UUID, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT
) FROM PUBLIC;

DO $migration$
DECLARE
    original TEXT;
    anchor CONSTANT TEXT := $anchor$    IF (location.runtime_room_instance_id, location.row_version)$anchor$;
BEGIN
    SELECT pg_get_functiondef(
        '"${serviceSchema}".world_commit_player_movement(uuid,uuid,uuid,text,uuid,uuid,text,uuid,bigint,bigint,bigint,bigint,bigint)'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1078 movement commit';
    END IF;
    EXECUTE replace(original,anchor,$guard$    IF EXISTS (
        SELECT 1 FROM world_player_movement_exclusion
        WHERE canonical_tenant_id = p_tenant AND canonical_game_instance_id = p_instance
            AND effect_id = p_effect
    ) THEN
        RAISE EXCEPTION 'World movement effect was settled as not applied' USING ERRCODE = '23514';
    END IF;

$guard$ || anchor);
END;
$migration$;

INSERT INTO world_runtime_family_classification
    (family_id, relation_name, family_role, state_class, fresh_disposition)
VALUES ('world_player_movement_exclusion', 'world_player_movement_exclusion', 'AUDIT', 'NOT_PAYLOAD', 'AUDIT_ONLY');

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$AND script='V1080__world_first_walk_launch_tuple.sql' AND success);$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1080 catalog installation guard';
    END IF;
    EXECUTE replace(original,anchor,$replacement$AND script='V1080__world_first_walk_launch_tuple.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1081'
        AND script='V1081__world_player_movement_exclusion.sql' AND success);$replacement$);
END;
$migration$;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1080','V1080__world_first_walk_launch_tuple.sql'$anchor$;
    history TEXT := $history$AND version IS DISTINCT FROM '1080'$history$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1
        OR (length(original)-length(replace(original,history,'')))/length(history)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1080 catalog migration fact and history exclusion';
    END IF;
    original := replace(original,history,history || $replacement$ AND version IS DISTINCT FROM '1081'$replacement$);
    original := replace(original,anchor,anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1081','V1081__world_player_movement_exclusion.sql'$replacement$);
    EXECUTE original;
END;
$migration$;
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
