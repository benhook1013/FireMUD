CREATE TABLE entity_region_health_state (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    namespace_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    region_id UUID NOT NULL,
    minimum_hp INT NOT NULL CHECK (minimum_hp >= 0),
    current_hp INT NOT NULL CHECK (current_hp >= minimum_hp),
    maximum_hp INT NOT NULL CHECK (maximum_hp > 0 AND current_hp <= maximum_hp),
    revision BIGINT NOT NULL CHECK (revision >= 0),
    PRIMARY KEY (tenant_id, game_instance_id, namespace_id, actor_id)
);

-- The plan and its effect IDs are allocated once before any mutation.
CREATE TABLE entity_region_health_plan (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    batch_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    tick_id BIGINT NOT NULL CHECK (tick_id >= 0),
    plan BYTEA NOT NULL CHECK (octet_length(plan) > 0),
    plan_digest BYTEA NOT NULL CHECK (octet_length(plan_digest) = 32),
    PRIMARY KEY (tenant_id, game_instance_id, region_id, batch_id),
    UNIQUE (tenant_id, game_instance_id, region_id, region_epoch, tick_id)
);

CREATE TABLE entity_region_health_effect (
    effect_id UUID PRIMARY KEY CHECK (uuid_extract_version(effect_id) IS NOT DISTINCT FROM 7),
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    batch_id UUID NOT NULL,
    ordinal INT NOT NULL CHECK (ordinal BETWEEN 0 AND 127),
    answer BYTEA CHECK (octet_length(answer) > 0),
    FOREIGN KEY (tenant_id, game_instance_id, region_id, batch_id)
        REFERENCES entity_region_health_plan (tenant_id, game_instance_id, region_id, batch_id),
    UNIQUE (tenant_id, game_instance_id, region_id, batch_id, ordinal)
);

-- This guard and the matching effect answer commit with the HP update, even for zero net HP.
CREATE TABLE entity_region_health_tick_guard (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    tick_id BIGINT NOT NULL CHECK (tick_id >= 0),
    namespace_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    effect_id UUID NOT NULL UNIQUE REFERENCES entity_region_health_effect (effect_id),
    PRIMARY KEY (tenant_id, game_instance_id, region_id, region_epoch, tick_id, namespace_id, actor_id)
);

-- [jooq ignore start]
REVOKE ALL ON entity_region_health_state, entity_region_health_plan, entity_region_health_effect,
    entity_region_health_tick_guard FROM PUBLIC;
-- [jooq ignore stop]

INSERT INTO entity_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition)
VALUES
    ('entity_region_health_state','entity_region_health_state','RUNTIME_PAYLOAD','CONDITIONAL_S1_S2','BLOCKING_NAMESPACE_REMAP'),
    ('entity_region_health_plan','entity_region_health_plan','CONTROL','NOT_PAYLOAD','CONTROL_ONLY'),
    ('entity_region_health_effect','entity_region_health_effect','CONTROL','NOT_PAYLOAD','CONTROL_ONLY'),
    ('entity_region_health_tick_guard','entity_region_health_tick_guard','CONTROL','NOT_PAYLOAD','CONTROL_ONLY');

-- [jooq ignore start]
DO $body$
DECLARE
    definition TEXT;
    marker CONSTANT TEXT := $marker$SELECT 'MIGRATION','catalog-installation:1033','V1033__item_examine_description.sql'$marker$;
    version_filter CONSTANT TEXT := $filter$AND version IS DISTINCT FROM '1033'$filter$;
    prerequisite CONSTANT TEXT := $prereq$WHERE version='1033' AND script='V1033__item_examine_description.sql' AND success)$prereq$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".entity_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT definition;
    IF length(definition) - length(replace(definition, prerequisite, '')) <> length(prerequisite) THEN
        RAISE EXCEPTION 'Unexpected Entity catalog installation function for regional health';
    END IF;
    EXECUTE replace(definition, prerequisite, prerequisite || $addition$
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1034' AND script='V1034__regional_health.sql' AND success)$addition$);
    SELECT pg_get_functiondef('"${serviceSchema}".entity_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT definition;
    IF length(definition) - length(replace(definition, marker, '')) <> length(marker)
        OR length(definition) - length(replace(definition, version_filter, '')) <> length(version_filter) THEN
        RAISE EXCEPTION 'Unexpected Entity catalog census function for regional health';
    END IF;
    definition := replace(definition, version_filter, version_filter || ' AND version IS DISTINCT FROM ''1034''');
    definition := replace(definition, marker, marker || $addition$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1034','V1034__regional_health.sql'$addition$);
    EXECUTE definition;
END;
$body$;

INSERT INTO entity_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM entity_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT entity_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
