-- Immutable per-instance projection of published definitions onto World's prepared rooms.
CREATE TABLE entity_room_population (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    game_version_id UUID NOT NULL,
    room_instance_id BIGINT NOT NULL CHECK (room_instance_id > 0),
    is_person BOOLEAN NOT NULL,
    source_key VARCHAR(64) NOT NULL,
    definition JSONB NOT NULL,
    part_digest TEXT NOT NULL CHECK (part_digest ~ '^sha256:[a-f0-9]{64}$'),
    PRIMARY KEY (tenant_id, game_instance_id, is_person, source_key),
    FOREIGN KEY (tenant_id, game_instance_id) REFERENCES entity_item_setup(tenant_id, game_instance_id)
);
CREATE INDEX entity_room_population_by_room ON entity_room_population(tenant_id, game_instance_id, room_instance_id);
-- [jooq ignore start]
REVOKE ALL ON entity_room_population FROM PUBLIC;
-- [jooq ignore stop]

INSERT INTO entity_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition)
VALUES ('entity_room_population','entity_room_population','PROJECTION','S3','PROJECTION_S3_RETAIN_LINEAGE');

-- [jooq ignore start]
CREATE OR REPLACE FUNCTION entity_runtime_family_catalog_installed() RETURNS BOOLEAN LANGUAGE SQL STABLE
SET search_path = "${serviceSchema}", pg_catalog AS $$
    SELECT EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1025' AND script='V1025__entity_owner_runtime_family_catalog.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1026' AND script='V1026__entity_catalog_snapshot_exact_frames.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1027' AND script='V1027__preseeded_fixture_assignment_provenance.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1028' AND script='V1028__ordinary_dev_assignment_grant.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1029' AND script='V1029__entity_mutation_request_digest.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1030' AND script='V1030__unique_character_names.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1031' AND script='V1031__region_items.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1032' AND script='V1032__room_population.sql' AND success);
$$;
DO $body$
DECLARE
    definition TEXT;
    marker CONSTANT TEXT := $marker$SELECT 'MIGRATION','catalog-installation:1031','V1031__region_items.sql'$marker$;
    version_filter CONSTANT TEXT := $filter$AND version IS DISTINCT FROM '1031'$filter$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".entity_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT definition;
    IF length(definition) - length(replace(definition, marker, '')) <> length(marker)
        OR length(definition) - length(replace(definition, version_filter, '')) <> length(version_filter) THEN
        RAISE EXCEPTION 'Unexpected Entity catalog census function for room population';
    END IF;
    definition := replace(definition, version_filter, version_filter || ' AND version IS DISTINCT FROM ''1032''');
    definition := replace(definition, marker, marker || $addition$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1032','V1032__room_population.sql'$addition$);
    EXECUTE definition;
END;
$body$;

INSERT INTO entity_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM entity_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT entity_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
