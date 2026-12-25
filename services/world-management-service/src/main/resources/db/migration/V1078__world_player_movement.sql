-- Player occupancy is the indexed room projection of character_location. Keep the first
-- placement evidence unchanged and bind each subsequent location version to its MOVE receipt.
CREATE TABLE world_player_movement_receipt (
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
    to_location_version BIGINT NOT NULL CHECK (to_location_version = from_location_version + 1),
    PRIMARY KEY (canonical_tenant_id, canonical_game_instance_id, effect_id),
    UNIQUE (canonical_tenant_id, playable_state_namespace_id, canonical_game_instance_id,
            character_id, to_location_version),
    FOREIGN KEY (canonical_tenant_id, playable_state_namespace_id, canonical_game_instance_id,
                 character_id) REFERENCES character_location ON DELETE RESTRICT,
    CHECK (from_room_instance_id <> to_room_instance_id)
);

-- [jooq ignore start]
REVOKE ALL ON world_player_movement_receipt FROM PUBLIC;
CREATE TRIGGER trg_world_player_movement_receipt_immutable
    BEFORE UPDATE OR DELETE ON world_player_movement_receipt
    FOR EACH ROW EXECUTE FUNCTION world_runtime_catalog_immutable();
CREATE TRIGGER trg_world_player_movement_receipt_no_truncate
    BEFORE TRUNCATE ON world_player_movement_receipt
    FOR EACH STATEMENT EXECUTE FUNCTION world_runtime_catalog_immutable();

CREATE FUNCTION world_require_committed_player_movement() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}"
AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM character_location l
        WHERE l.canonical_tenant_id = NEW.canonical_tenant_id
            AND l.canonical_game_instance_id = NEW.canonical_game_instance_id
            AND l.playable_state_namespace_id = NEW.playable_state_namespace_id
            AND l.character_id = NEW.character_id
            AND l.row_version = NEW.to_location_version AND l.runtime_room_instance_id = NEW.to_room_instance_id
    ) THEN
        RAISE EXCEPTION 'World movement receipt requires its committed destination' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER trg_world_player_movement_requires_destination
    AFTER INSERT ON world_player_movement_receipt DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION world_require_committed_player_movement();

DROP TRIGGER trg_world_guard_initial_character_location ON character_location;
CREATE TRIGGER trg_world_guard_initial_character_location
    BEFORE INSERT ON character_location
    FOR EACH ROW EXECUTE FUNCTION world_guard_initial_character_location();

CREATE FUNCTION world_guard_character_movement() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}"
AS $$
BEGIN
    IF (to_jsonb(NEW) - ARRAY['runtime_room_instance_id', 'row_version'])
            IS DISTINCT FROM (to_jsonb(OLD) - ARRAY['runtime_room_instance_id', 'row_version'])
        OR NEW.row_version IS DISTINCT FROM OLD.row_version + 1
        OR NOT EXISTS (
            SELECT 1
            FROM world_player_movement_receipt receipt
            WHERE receipt.canonical_tenant_id = OLD.canonical_tenant_id
                AND receipt.canonical_game_instance_id = OLD.canonical_game_instance_id
                AND receipt.playable_state_namespace_id = OLD.playable_state_namespace_id
                AND receipt.character_id = OLD.character_id
                AND receipt.from_room_instance_id = OLD.runtime_room_instance_id
                AND receipt.to_room_instance_id = NEW.runtime_room_instance_id
                AND receipt.from_location_version = OLD.row_version
                AND receipt.to_location_version = NEW.row_version
        ) THEN
        RAISE EXCEPTION 'World location update requires its exact movement receipt'
            USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_world_guard_character_movement
    BEFORE UPDATE ON character_location
    FOR EACH ROW EXECUTE FUNCTION world_guard_character_movement();

-- Private World-local write. The enclosing owner service must independently validate the
-- Game Session barrier and executor authority before entering this transaction.
CREATE FUNCTION world_commit_player_movement(
    p_tenant UUID, p_instance UUID, p_namespace UUID, p_scope TEXT, p_character UUID,
    p_effect UUID, p_request_digest TEXT, p_region UUID, p_region_epoch BIGINT,
    p_executor_fence BIGINT, p_from BIGINT, p_to BIGINT, p_expected_version BIGINT
) RETURNS world_player_movement_receipt
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}"
AS $$
DECLARE
    movement world_player_movement_receipt%ROWTYPE;
    location character_location%ROWTYPE;
    instance world_instance%ROWTYPE;
BEGIN
    -- A retained effect is immutable and may replay without current lifecycle authority.
    -- Fresh effects follow placement's lifecycle-before-character serialization order.
    IF NOT EXISTS (
        SELECT 1 FROM world_player_movement_receipt
        WHERE canonical_tenant_id = p_tenant AND canonical_game_instance_id = p_instance
            AND effect_id = p_effect
    ) THEN
        SELECT w.* INTO STRICT instance
        FROM world_instance w
        JOIN world_canonical_instance_association a ON a.world_instance_id = w.id
        JOIN character_location l ON l.world_instance_id = w.id
        WHERE l.canonical_tenant_id = p_tenant AND l.canonical_game_instance_id = p_instance
            AND l.playable_state_namespace_id = p_namespace AND l.playable_state_scope = p_scope
            AND l.character_id = p_character
            AND a.canonical_tenant_id = p_tenant AND a.canonical_game_instance_id = p_instance
            AND a.playable_state_namespace_id = p_namespace AND a.playable_state_scope = p_scope
            AND a.canonical_version_id = l.canonical_version_id
        FOR SHARE OF w;
    END IF;

    SELECT l.* INTO STRICT location
    FROM character_location l
    WHERE l.canonical_tenant_id = p_tenant AND l.canonical_game_instance_id = p_instance
        AND l.playable_state_namespace_id = p_namespace AND l.playable_state_scope = p_scope
        AND l.character_id = p_character
    FOR UPDATE;

    SELECT * INTO movement FROM world_player_movement_receipt
    WHERE canonical_tenant_id = p_tenant AND canonical_game_instance_id = p_instance
        AND effect_id = p_effect;
    IF FOUND THEN
        IF (movement.playable_state_namespace_id, movement.character_id, movement.request_digest,
            movement.operational_region_id, movement.region_epoch, movement.executor_fence,
            movement.from_room_instance_id, movement.to_room_instance_id, movement.from_location_version)
            IS DISTINCT FROM (p_namespace, p_character, p_request_digest, p_region, p_region_epoch,
                p_executor_fence, p_from, p_to, p_expected_version) THEN
            RAISE EXCEPTION 'World movement effect differs from its retained request'
                USING ERRCODE = '23514';
        END IF;
        RETURN movement;
    END IF;

    IF (location.runtime_room_instance_id, location.row_version)
            IS DISTINCT FROM (p_from, p_expected_version) THEN
        RAISE EXCEPTION 'World movement source location is stale' USING ERRCODE = '23514';
    END IF;

    -- Recheck the source identity now that both rows are locked. A concurrent
    -- exact receipt, checked above, does not depend on this current lifecycle.
    IF instance.id IS DISTINCT FROM location.world_instance_id
        OR instance.status IS DISTINCT FROM 'ACTIVE'
        OR instance.lifecycle_epoch IS DISTINCT FROM location.active_lifecycle_epoch
        OR NOT EXISTS (
            SELECT 1 FROM world_canonical_instance_association a
            WHERE a.world_instance_id = instance.id
                AND a.canonical_tenant_id = p_tenant AND a.canonical_game_instance_id = p_instance
                AND a.playable_state_namespace_id = p_namespace AND a.playable_state_scope = p_scope
                AND a.canonical_version_id = location.canonical_version_id
        ) THEN
        RAISE EXCEPTION 'World movement requires its current active lifecycle' USING ERRCODE = 'P0002';
    END IF;

    -- This local move owner accepts an edge wholly within the current operational region.
    -- Cross-region moves require the documented origin/target effect flow.
    IF NOT EXISTS (
        SELECT 1
        FROM world_canonical_instance_topology_identity src_map
        JOIN world_canonical_instance_topology_identity dst_map
            ON dst_map.world_instance_id = src_map.world_instance_id
            AND dst_map.canonical_game_instance_id = p_instance AND dst_map.family = 'ROOM'
            AND dst_map.runtime_room_instance_id = p_to
        JOIN room_instance src ON src.id = src_map.runtime_row_id
            AND src.room_instance_row_id = p_from AND src.tenant_id = instance.tenant_id
            AND src.game_instance_id = instance.game_instance_id
        JOIN room_instance dst ON dst.id = dst_map.runtime_row_id
            AND dst.room_instance_row_id = p_to AND dst.tenant_id = instance.tenant_id
            AND dst.game_instance_id = instance.game_instance_id
        JOIN region_instance r ON r.id = src.region_instance_id AND r.id = dst.region_instance_id
            AND r.world_instance_id = instance.id AND r.operational_region_id = p_region
        JOIN room_instance_exit e
            ON e.from_room_instance_record_id = src.id AND e.to_room_instance_record_id = dst.id
            AND e.tenant_id = instance.tenant_id AND e.game_instance_id = instance.game_instance_id
        JOIN world_canonical_instance_topology_identity edge
            ON edge.world_instance_id = instance.id AND edge.canonical_game_instance_id = p_instance
            AND edge.family = 'ROOM_EXIT' AND edge.runtime_row_id = e.id
        WHERE src_map.world_instance_id = instance.id
            AND src_map.canonical_game_instance_id = p_instance AND src_map.family = 'ROOM'
            AND src_map.runtime_room_instance_id = p_from
    ) THEN
        RAISE EXCEPTION 'World movement requires a canonical edge in the authorized region'
            USING ERRCODE = '23514';
    END IF;

    INSERT INTO world_player_movement_receipt (
        canonical_tenant_id, canonical_game_instance_id, effect_id, playable_state_namespace_id,
        character_id, request_digest, operational_region_id, region_epoch, executor_fence,
        from_room_instance_id, to_room_instance_id, from_location_version, to_location_version
    ) VALUES (
        p_tenant, p_instance, p_effect, p_namespace, p_character, p_request_digest, p_region,
        p_region_epoch, p_executor_fence, p_from, p_to, p_expected_version, p_expected_version + 1
    ) RETURNING * INTO movement;

    UPDATE character_location SET runtime_room_instance_id = p_to, row_version = p_expected_version + 1
    WHERE canonical_tenant_id = p_tenant AND canonical_game_instance_id = p_instance
        AND playable_state_namespace_id = p_namespace AND character_id = p_character;
    RETURN movement;
END;
$$;
REVOKE ALL ON FUNCTION world_commit_player_movement(
    UUID, UUID, UUID, TEXT, UUID, UUID, TEXT, UUID, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT
) FROM PUBLIC;

INSERT INTO world_runtime_family_classification
    (family_id, relation_name, family_role, state_class, fresh_disposition)
VALUES ('world_player_movement_receipt', 'world_player_movement_receipt', 'AUDIT', 'NOT_PAYLOAD', 'AUDIT_ONLY');

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$AND script='V1077__world_fixture_activation_savepoint_commit.sql' AND success);$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1077 catalog installation guard';
    END IF;
    EXECUTE replace(original,anchor,$replacement$AND script='V1077__world_fixture_activation_savepoint_commit.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1078'
        AND script='V1078__world_player_movement.sql' AND success);$replacement$);
END;
$migration$;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1077','V1077__world_fixture_activation_savepoint_commit.sql'$anchor$;
    history TEXT := $history$AND version IS DISTINCT FROM '1077'$history$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1
        OR (length(original)-length(replace(original,history,'')))/length(history)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1077 catalog migration fact and history exclusion';
    END IF;
    original := replace(original,history,history || $replacement$ AND version IS DISTINCT FROM '1078'$replacement$);
    original := replace(original,anchor,anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1078','V1078__world_player_movement.sql'$replacement$);
    EXECUTE original;
END;
$migration$;
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
