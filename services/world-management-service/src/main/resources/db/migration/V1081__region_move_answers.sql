-- The unique (tenant, game, room) key also covers its two-column prefix.
-- With stale statistics the shorter index can scan the world for each move.
DROP INDEX idx_room_instance_tenant_game;

-- Keep the room lookup, but do not give character lookups a second path
-- through every occupant in the same tenant, namespace and game.
DROP INDEX idx_world_character_location_occupants;
CREATE INDEX idx_world_character_location_occupants
    ON character_location (runtime_room_instance_id, canonical_tenant_id,
                           playable_state_namespace_id, canonical_game_instance_id);

-- Only Settle installs an owner. Preserve its exact request even after an
-- Apply by that owner, so a lost Settle response can still be recovered.
CREATE TABLE world_move_region (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, game_instance_id, region_id),
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    executor_fence TEXT NOT NULL CHECK (length(executor_fence) > 0),
    owner_count BIGINT NOT NULL CHECK (owner_count > 0),
    -- Installing a higher epoch resets this to -1 before tick zero.
    last_batch_tick BIGINT NOT NULL DEFAULT -1 CHECK (last_batch_tick >= -1),
    -- Each value is one complete MoveBatchAnswers, validated against the
    -- manifest before commit. The latest slot advances on Apply or Settle.
    -- Only a new installation replaces or clears the settled slot.
    latest_batch_id UUID,
    latest_answers BYTEA CHECK (octet_length(latest_answers) > 0),
    settled_batch_id UUID,
    settled_answers BYTEA CHECK (octet_length(settled_answers) > 0),
    CHECK ((latest_batch_id IS NULL) = (latest_answers IS NULL)),
    CHECK ((settled_batch_id IS NULL) = (settled_answers IS NULL)),
    CHECK (last_batch_tick = -1 OR latest_batch_id IS NOT NULL),
    CHECK (settled_batch_id IS NULL OR last_batch_tick >= 0),
    CHECK (latest_batch_id <> settled_batch_id OR latest_answers = settled_answers)
);

-- Keep existing movement receipts for applied effects in the same transaction.
-- No per-member or per-batch history here. Look up by region and batch ID in
-- both slots and compare the digest inside the answer before any live checks.

-- [jooq ignore start]
REVOKE ALL ON world_move_region FROM PUBLIC;

-- Keep the admission evidence in its native types. Only the current room and
-- location version can change. The deferred destination trigger still runs.
CREATE OR REPLACE FUNCTION world_guard_character_movement() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}"
AS $$
BEGIN
    IF ROW(
            NEW.canonical_tenant_id,
            NEW.realm_id,
            NEW.world_slug,
            NEW.playable_state_namespace_id,
            NEW.playable_state_scope,
            NEW.canonical_game_instance_id,
            NEW.world_instance_id,
            NEW.canonical_account_id,
            NEW.character_id,
            NEW.entity_assignment_operation_id,
            NEW.entity_assignment_digest,
            NEW.canonical_version_id,
            NEW.active_lifecycle_epoch,
            NEW.initial_room_template_id,
            NEW.initial_runtime_room_instance_id,
            NEW.initial_admission_hold_id,
            NEW.initial_admission_hold_fence,
            NEW.initial_admission_request_id,
            NEW.initial_admission_request_digest,
            NEW.catalog_revision,
            NEW.initial_admission_owner_proof_id,
            NEW.initial_admission_owner_proof_digest,
            NEW.pointer_audit_id,
            NEW.pointer_version,
            NEW.initial_location_operation_id,
            NEW.initial_location_request_digest,
            NEW.initial_lifecycle_evidence_bytes,
            NEW.initial_lifecycle_evidence_digest,
            NEW.created_at,
            NEW.entity_created_origin
        ) IS DISTINCT FROM ROW(
            OLD.canonical_tenant_id,
            OLD.realm_id,
            OLD.world_slug,
            OLD.playable_state_namespace_id,
            OLD.playable_state_scope,
            OLD.canonical_game_instance_id,
            OLD.world_instance_id,
            OLD.canonical_account_id,
            OLD.character_id,
            OLD.entity_assignment_operation_id,
            OLD.entity_assignment_digest,
            OLD.canonical_version_id,
            OLD.active_lifecycle_epoch,
            OLD.initial_room_template_id,
            OLD.initial_runtime_room_instance_id,
            OLD.initial_admission_hold_id,
            OLD.initial_admission_hold_fence,
            OLD.initial_admission_request_id,
            OLD.initial_admission_request_digest,
            OLD.catalog_revision,
            OLD.initial_admission_owner_proof_id,
            OLD.initial_admission_owner_proof_digest,
            OLD.pointer_audit_id,
            OLD.pointer_version,
            OLD.initial_location_operation_id,
            OLD.initial_location_request_digest,
            OLD.initial_lifecycle_evidence_bytes,
            OLD.initial_lifecycle_evidence_digest,
            OLD.created_at,
            OLD.entity_created_origin
        )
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
INSERT INTO world_runtime_family_classification
    (family_id, relation_name, family_role, state_class, fresh_disposition)
VALUES ('world_move_region', 'world_move_region', 'CONTROL', 'NOT_PAYLOAD', 'CONTROL_ONLY');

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
        AND script='V1081__region_move_answers.sql' AND success);$replacement$);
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
        SELECT 'MIGRATION','catalog-installation:1081','V1081__region_move_answers.sql'$replacement$);
    EXECUTE original;
END;
$migration$;
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
