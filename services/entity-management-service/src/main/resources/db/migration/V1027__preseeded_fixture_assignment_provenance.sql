-- Preserve historical publication rows and require exactly one purpose-specific provenance branch.
ALTER TABLE entity_preseeded_actor_assignment_operations
    ALTER COLUMN published_owner_proof_digest DROP NOT NULL;
ALTER TABLE entity_preseeded_actor_assignment_operations
    ALTER COLUMN published_release_bundle_ref DROP NOT NULL;
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD COLUMN fixture_source_bytes BYTEA;
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD COLUMN fixture_owner_proof_digest VARCHAR(71);
ALTER TABLE entity_preseeded_actor_assignment_operations
    DROP CONSTRAINT ck_entity_preseeded_assignment_publication_evidence;
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD CONSTRAINT ck_entity_preseeded_assignment_publication_evidence CHECK (
        catalog_revision > 0 AND (
            (publication_evidence_format = 'LEGACY_NUMERIC'
                AND canonical_version_uuid IS NULL
                AND published_version_id > 0 AND published_version_number > 0)
            OR (publication_evidence_format IN ('CANONICAL_UUID', 'RUN_OWNED_FIXTURE')
                AND canonical_version_uuid IS NOT NULL
                AND canonical_version_uuid <> '00000000-0000-0000-0000-000000000000'::UUID
                AND published_version_id IS NULL AND published_version_number IS NULL)
        )
    );
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD CONSTRAINT ck_entity_preseeded_assignment_source_kind CHECK (
        (publication_evidence_format = 'RUN_OWNED_FIXTURE'
            AND published_owner_proof_digest IS NULL AND published_release_bundle_ref IS NULL
            AND fixture_source_bytes IS NOT NULL AND octet_length(fixture_source_bytes) BETWEEN 1 AND 65536
            AND fixture_owner_proof_digest IS NOT NULL
            AND fixture_owner_proof_digest ~ '^sha256:[0-9a-f]{64}$')
        OR (publication_evidence_format <> 'RUN_OWNED_FIXTURE'
            AND published_owner_proof_digest IS NOT NULL AND published_release_bundle_ref IS NOT NULL
            AND fixture_source_bytes IS NULL AND fixture_owner_proof_digest IS NULL)
    );

ALTER TABLE entity_preseeded_actor_runtime_projections
    ALTER COLUMN published_owner_proof_digest DROP NOT NULL;
ALTER TABLE entity_preseeded_actor_runtime_projections
    ADD COLUMN fixture_owner_proof_digest VARCHAR(71);
ALTER TABLE entity_preseeded_actor_runtime_projections
    ADD CONSTRAINT ck_entity_preseeded_projection_source_kind CHECK (
        (published_owner_proof_digest IS NOT NULL AND fixture_owner_proof_digest IS NULL)
        OR (published_owner_proof_digest IS NULL AND fixture_owner_proof_digest IS NOT NULL
            AND fixture_owner_proof_digest ~ '^sha256:[0-9a-f]{64}$')
    );

-- [jooq ignore start]
CREATE FUNCTION require_current_entity_assignment_source() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.publication_evidence_format NOT IN ('CANONICAL_UUID', 'RUN_OWNED_FIXTURE') THEN
        RAISE EXCEPTION 'new Entity assignment requires a current source' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER trg_entity_preseeded_assignment_current_publication
    ON entity_preseeded_actor_assignment_operations;
CREATE TRIGGER trg_entity_preseeded_assignment_current_publication
    BEFORE INSERT ON entity_preseeded_actor_assignment_operations
    FOR EACH ROW EXECUTE FUNCTION require_current_entity_assignment_source();

CREATE FUNCTION protect_entity_preseeded_fixture_source() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.fixture_source_bytes IS DISTINCT FROM OLD.fixture_source_bytes
        OR NEW.fixture_owner_proof_digest IS DISTINCT FROM OLD.fixture_owner_proof_digest THEN
        RAISE EXCEPTION 'Entity fixture assignment source is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_entity_preseeded_fixture_source_immutable
    BEFORE UPDATE ON entity_preseeded_actor_assignment_operations
    FOR EACH ROW EXECUTE FUNCTION protect_entity_preseeded_fixture_source();

CREATE OR REPLACE FUNCTION validate_entity_preseeded_runtime_projection() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM entity_preseeded_actor_assignment_operations a
        WHERE a.assignment_uuid = NEW.assignment_uuid AND a.status = 'ASSIGNED'
          AND a.completed_at IS NOT NULL
          AND a.publication_evidence_format IN ('CANONICAL_UUID', 'RUN_OWNED_FIXTURE')
          AND a.tenant_uuid = NEW.tenant_uuid
          AND a.playable_state_namespace_id = NEW.playable_state_namespace_id
          AND a.game_instance_id = NEW.game_instance_id AND a.character_uuid = NEW.character_uuid
          AND a.intent_digest = NEW.intent_digest
          AND a.published_owner_proof_digest IS NOT DISTINCT FROM NEW.published_owner_proof_digest
          AND a.fixture_owner_proof_digest IS NOT DISTINCT FROM NEW.fixture_owner_proof_digest
    ) THEN
        RAISE EXCEPTION 'Runtime projection requires exact committed assignment provenance';
    END IF;
    RETURN NEW;
END;
$$;
-- Seal the changed schema census without editing either previous catalog epoch.
CREATE OR REPLACE FUNCTION entity_runtime_family_catalog_installed() RETURNS BOOLEAN LANGUAGE SQL STABLE
SET search_path = "${serviceSchema}", pg_catalog AS $$
    SELECT EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1025' AND script='V1025__entity_owner_runtime_family_catalog.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1026' AND script='V1026__entity_catalog_snapshot_exact_frames.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1027' AND script='V1027__preseeded_fixture_assignment_provenance.sql' AND success);
$$;


DO $body$
DECLARE
    definition TEXT;
    marker CONSTANT TEXT := $marker$SELECT 'MIGRATION','catalog-installation:1026','V1026__entity_catalog_snapshot_exact_frames.sql'$marker$;
    version_filter CONSTANT TEXT := $filter$WHERE version IS DISTINCT FROM '1025' AND version IS DISTINCT FROM '1026'$filter$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".entity_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT definition;
    IF length(definition) - length(replace(definition, marker, '')) <> length(marker)
        OR length(definition) - length(replace(definition, version_filter, '')) <> length(version_filter) THEN
        RAISE EXCEPTION 'Unexpected Entity catalog census function for fixture assignment';
    END IF;
    definition := replace(definition, version_filter, version_filter || ' AND version IS DISTINCT FROM ''1027''');
    definition := replace(definition, marker, marker || $addition$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1027','V1027__preseeded_fixture_assignment_provenance.sql'$addition$);
    EXECUTE definition;
END;
$body$;

INSERT INTO entity_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM entity_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT entity_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
