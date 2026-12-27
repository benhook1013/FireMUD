-- A Settle records the installation. Later applies may replace only the latest answers.
CREATE TABLE entity_item_region (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, game_instance_id, region_id),
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    executor_fence TEXT NOT NULL CHECK (length(executor_fence) > 0),
    owner_count BIGINT NOT NULL CHECK (owner_count > 0),
    last_batch_tick BIGINT NOT NULL DEFAULT -1 CHECK (last_batch_tick >= -1),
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

-- The kind ID stays the same across game versions. Each version has its own definition.
CREATE TABLE entity_item_kind (
    tenant_id UUID NOT NULL,
    kind_id UUID NOT NULL,
    game_version_id UUID NOT NULL,
    name TEXT NOT NULL CHECK (length(name) > 0),
    plural TEXT NOT NULL CHECK (length(plural) > 0),
    words TEXT[] NOT NULL CHECK (cardinality(words) > 0),
    stacks BOOLEAN NOT NULL,
    can_carry BOOLEAN NOT NULL,
    holds INTEGER NOT NULL CHECK (holds BETWEEN 0 AND 200),
    worn_where TEXT CHECK (length(worn_where) > 0),
    PRIMARY KEY (tenant_id, kind_id, game_version_id),
    UNIQUE (tenant_id, kind_id, game_version_id, stacks),
    CHECK (NOT stacks OR (holds = 0 AND worn_where IS NULL))
);

CREATE TABLE entity_item (
    tenant_id UUID NOT NULL,
    item_id UUID NOT NULL CHECK (uuid_extract_version(item_id) IS NOT DISTINCT FROM 7),
    kind_id UUID NOT NULL,
    -- The definition it last changed under. Reads prefer the player's current version.
    kind_version_id UUID NOT NULL,
    stacks BOOLEAN NOT NULL,
    quantity INTEGER NOT NULL CHECK (quantity > 0 AND (stacks OR quantity = 1)),
    version BIGINT NOT NULL CHECK (version >= 0),
    namespace_id UUID,
    character_id UUID,
    worn_where TEXT CHECK (length(worn_where) > 0),
    game_instance_id UUID,
    room_instance_id BIGINT CHECK (room_instance_id > 0),
    container_id UUID,
    PRIMARY KEY (tenant_id, item_id),
    FOREIGN KEY (tenant_id, kind_id, kind_version_id, stacks)
        REFERENCES entity_item_kind(tenant_id, kind_id, game_version_id, stacks),
    FOREIGN KEY (tenant_id, container_id) REFERENCES entity_item(tenant_id, item_id),
    CHECK ((namespace_id IS NULL) = (character_id IS NULL)),
    CHECK ((game_instance_id IS NULL) = (room_instance_id IS NULL)),
    CHECK (num_nonnulls(character_id, room_instance_id, container_id) = 1),
    CHECK (worn_where IS NULL OR (character_id IS NOT NULL AND NOT stacks)),
    CHECK (container_id <> item_id)
);

-- Immutable input receipt, independent of the current holders of the starting items.
CREATE TABLE entity_item_setup (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    game_version_id UUID NOT NULL,
    setup_digest BYTEA NOT NULL CHECK (octet_length(setup_digest) = 32),
    PRIMARY KEY (tenant_id, game_instance_id)
);

-- The answer sets above decide retries. This short-lived log is for accounting only.
CREATE TABLE entity_item_change (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    effect_id UUID NOT NULL,
    character_id UUID NOT NULL,
    room_instance_id BIGINT NOT NULL CHECK (room_instance_id > 0),
    action TEXT NOT NULL CHECK (action IN ('GET','DROP','PUT','TAKE','WEAR','REMOVE','CREATE')),
    kind_id UUID NOT NULL,
    item_id UUID,
    container_id UUID,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    changed_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    PRIMARY KEY (tenant_id, game_instance_id, effect_id),
    CHECK ((action='CREATE') = (item_id IS NULL)),
    CHECK ((action IN ('PUT','TAKE')) = (container_id IS NOT NULL))
);
CREATE INDEX entity_item_change_expiry ON entity_item_change (changed_at);

-- [jooq ignore start]
CREATE INDEX entity_item_carried ON entity_item (tenant_id,namespace_id,character_id,item_id)
    WHERE character_id IS NOT NULL;
CREATE INDEX entity_item_ground ON entity_item (tenant_id,game_instance_id,room_instance_id,item_id)
    WHERE room_instance_id IS NOT NULL;
CREATE INDEX entity_item_contents ON entity_item (tenant_id,container_id,item_id)
    WHERE container_id IS NOT NULL;
CREATE UNIQUE INDEX entity_item_stack ON entity_item
    (tenant_id,namespace_id,character_id,game_instance_id,room_instance_id,container_id,kind_id)
    NULLS NOT DISTINCT WHERE stacks;
CREATE UNIQUE INDEX entity_item_slot ON entity_item (tenant_id,namespace_id,character_id,worn_where)
    WHERE worn_where IS NOT NULL;
REVOKE ALL ON entity_item_region, entity_item_kind, entity_item, entity_item_change, entity_item_setup FROM PUBLIC;
-- [jooq ignore stop]

-- The earlier ground sources are still exclusive to their own command path.
-- Proving their absence must be a point lookup even without planner statistics.
CREATE INDEX entity_legacy_ground_instance ON room_ground_inventory (game_instance_id);
CREATE INDEX entity_legacy_container_instance ON container_instances (game_instance_id);
CREATE INDEX entity_legacy_item_instance ON item_instances (game_instance_id);
CREATE INDEX entity_legacy_stack_instance ON item_stacks (game_instance_id);

INSERT INTO entity_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition)
VALUES
    ('entity_item_region','entity_item_region','CONTROL','NOT_PAYLOAD','CONTROL_ONLY'),
    ('entity_item_kind','entity_item_kind','SOURCE','NOT_PAYLOAD','AUTHORED_SOURCE_ONLY'),
    ('entity_item','entity_item','RUNTIME_PAYLOAD','CONDITIONAL_HOLDER','BLOCKING_HOLDER_CLOSURE'),
    ('entity_item_change','entity_item_change','AUDIT','NOT_PAYLOAD','AUDIT_ONLY'),
    ('entity_item_setup','entity_item_setup','CONTROL','NOT_PAYLOAD','CONTROL_ONLY');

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
        WHERE version='1031' AND script='V1031__region_items.sql' AND success);
$$;
DO $body$
DECLARE
    definition TEXT;
    marker CONSTANT TEXT := $marker$SELECT 'MIGRATION','catalog-installation:1030','V1030__unique_character_names.sql'$marker$;
    version_filter CONSTANT TEXT := $filter$AND version IS DISTINCT FROM '1030'$filter$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".entity_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT definition;
    IF length(definition) - length(replace(definition, marker, '')) <> length(marker)
        OR length(definition) - length(replace(definition, version_filter, '')) <> length(version_filter) THEN
        RAISE EXCEPTION 'Unexpected Entity catalog census function for regional items';
    END IF;
    definition := replace(definition, version_filter, version_filter || ' AND version IS DISTINCT FROM ''1031''');
    definition := replace(definition, marker, marker || $addition$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1031','V1031__region_items.sql'$addition$);
    EXECUTE definition;
END;
$body$;

INSERT INTO entity_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM entity_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT entity_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
