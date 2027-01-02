CREATE TABLE entity_player_fact (
    tenant_id UUID NOT NULL,
    namespace_id UUID NOT NULL,
    character_id UUID NOT NULL,
    fact_key VARCHAR(64) NOT NULL CHECK (fact_key ~ '^[a-z0-9-]+$'),
    expires_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, namespace_id, character_id, fact_key)
);

ALTER TABLE entity_item_kind ADD COLUMN examine_lines JSONB;
UPDATE entity_item_kind
SET examine_lines=jsonb_build_array(jsonb_build_object('say',examine_description))
WHERE examine_description<>'';
ALTER TABLE entity_item_kind DROP COLUMN examine_description;

INSERT INTO entity_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition)
VALUES ('entity_player_fact','entity_player_fact','RUNTIME_PAYLOAD','S1','PROVISIONAL_NAMESPACE');

-- [jooq ignore start]
REVOKE ALL ON entity_player_fact FROM PUBLIC;
DO $body$
DECLARE
    definition TEXT;
    marker CONSTANT TEXT := $marker$SELECT 'MIGRATION','catalog-installation:1034','V1034__regional_health.sql'$marker$;
    version_filter CONSTANT TEXT := $filter$AND version IS DISTINCT FROM '1034'$filter$;
    prerequisite CONSTANT TEXT := $prereq$WHERE version='1034' AND script='V1034__regional_health.sql' AND success)$prereq$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".entity_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT definition;
    IF length(definition) - length(replace(definition, prerequisite, '')) <> length(prerequisite) THEN
        RAISE EXCEPTION 'Unexpected Entity catalog installation function for player facts';
    END IF;
    EXECUTE replace(definition, prerequisite, prerequisite || $addition$
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1035' AND script='V1035__regional_player_facts.sql' AND success)$addition$);
    SELECT pg_get_functiondef('"${serviceSchema}".entity_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT definition;
    IF length(definition) - length(replace(definition, marker, '')) <> length(marker)
        OR length(definition) - length(replace(definition, version_filter, '')) <> length(version_filter) THEN
        RAISE EXCEPTION 'Unexpected Entity catalog census function for player facts';
    END IF;
    definition := replace(definition, version_filter, version_filter || ' AND version IS DISTINCT FROM ''1035''');
    definition := replace(definition, marker, marker || $addition$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1035','V1035__regional_player_facts.sql'$addition$);
    EXECUTE definition;
END;
$body$;

INSERT INTO entity_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM entity_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT entity_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
