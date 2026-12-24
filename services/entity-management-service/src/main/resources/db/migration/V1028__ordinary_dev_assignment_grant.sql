-- The original Account order that authorized one ordinary developer assignment. Rows written by any
-- other assignment path keep both columns empty.
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD COLUMN original_grant_digest VARCHAR(71);
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD COLUMN original_grant_valid_before_epoch_millis BIGINT;
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD CONSTRAINT ck_entity_preseeded_assignment_original_grant CHECK (
        (original_grant_digest IS NULL AND original_grant_valid_before_epoch_millis IS NULL)
        OR (original_grant_digest IS NOT NULL
            AND original_grant_valid_before_epoch_millis IS NOT NULL
            AND original_grant_digest ~ '^sha256:[0-9a-f]{64}$'
            AND original_grant_valid_before_epoch_millis > 0
            AND publication_evidence_format = 'CANONICAL_UUID'
            AND account_identity_target_namespace = 'playable-dev')
    );

-- [jooq ignore start]
CREATE FUNCTION protect_entity_preseeded_original_grant() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.original_grant_valid_before_epoch_millis IS NOT NULL
            AND NEW.original_grant_valid_before_epoch_millis
                <= floor(extract(epoch FROM clock_timestamp()) * 1000) THEN
            RAISE EXCEPTION 'Entity assignment grant has expired' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.original_grant_digest IS DISTINCT FROM OLD.original_grant_digest
        OR NEW.original_grant_valid_before_epoch_millis
            IS DISTINCT FROM OLD.original_grant_valid_before_epoch_millis THEN
        RAISE EXCEPTION 'Entity assignment grant is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_entity_preseeded_original_grant
    BEFORE INSERT OR UPDATE ON entity_preseeded_actor_assignment_operations
    FOR EACH ROW EXECUTE FUNCTION protect_entity_preseeded_original_grant();

-- Seal the changed schema census without editing any previous catalog epoch.
CREATE OR REPLACE FUNCTION entity_runtime_family_catalog_installed() RETURNS BOOLEAN LANGUAGE SQL STABLE
SET search_path = "${serviceSchema}", pg_catalog AS $$
    SELECT EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1025' AND script='V1025__entity_owner_runtime_family_catalog.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1026' AND script='V1026__entity_catalog_snapshot_exact_frames.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1027' AND script='V1027__preseeded_fixture_assignment_provenance.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1028' AND script='V1028__ordinary_dev_assignment_grant.sql' AND success);
$$;

DO $body$
DECLARE
    definition TEXT;
    marker CONSTANT TEXT := $marker$SELECT 'MIGRATION','catalog-installation:1027','V1027__preseeded_fixture_assignment_provenance.sql'$marker$;
    version_filter CONSTANT TEXT := $filter$AND version IS DISTINCT FROM '1027'$filter$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".entity_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT definition;
    IF length(definition) - length(replace(definition, marker, '')) <> length(marker)
        OR length(definition) - length(replace(definition, version_filter, '')) <> length(version_filter) THEN
        RAISE EXCEPTION 'Unexpected Entity catalog census function for ordinary assignment grant';
    END IF;
    definition := replace(definition, version_filter, version_filter || ' AND version IS DISTINCT FROM ''1028''');
    definition := replace(definition, marker, marker || $addition$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1028','V1028__ordinary_dev_assignment_grant.sql'$addition$);
    EXECUTE definition;
END;
$body$;

INSERT INTO entity_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM entity_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT entity_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
