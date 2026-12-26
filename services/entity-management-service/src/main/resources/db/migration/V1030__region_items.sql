-- A Settle records the installation. Later applies may replace only the latest answers.
CREATE TABLE entity_item_region (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, game_instance_id, region_id),
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    executor_fence TEXT NOT NULL CHECK (executor_fence <> ''),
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

CREATE TABLE entity_item_kind (
    tenant_id UUID NOT NULL,
    kind_id UUID NOT NULL,
    game_version_id UUID NOT NULL,
    name TEXT NOT NULL CHECK (name <> ''),
    plural TEXT NOT NULL CHECK (plural <> ''),
    words TEXT[] NOT NULL CHECK (cardinality(words) > 0),
    stacks BOOLEAN NOT NULL,
    can_carry BOOLEAN NOT NULL,
    holds INTEGER NOT NULL CHECK (holds >= 0),
    worn_where TEXT CHECK (worn_where <> ''),
    PRIMARY KEY (tenant_id, kind_id),
    UNIQUE (tenant_id, kind_id, stacks),
    CHECK (NOT stacks OR (holds = 0 AND worn_where IS NULL))
);

CREATE TABLE entity_item (
    tenant_id UUID NOT NULL,
    item_id UUID NOT NULL CHECK (uuid_extract_version(item_id) IS NOT DISTINCT FROM 7),
    kind_id UUID NOT NULL,
    stacks BOOLEAN NOT NULL,
    quantity INTEGER NOT NULL CHECK (quantity > 0 AND (stacks OR quantity = 1)),
    version BIGINT NOT NULL CHECK (version >= 0),
    namespace_id UUID,
    character_id UUID,
    worn_where TEXT CHECK (worn_where <> ''),
    game_instance_id UUID,
    room_instance_id BIGINT CHECK (room_instance_id > 0),
    container_id UUID,
    PRIMARY KEY (tenant_id, item_id),
    FOREIGN KEY (tenant_id, kind_id, stacks) REFERENCES entity_item_kind(tenant_id, kind_id, stacks),
    FOREIGN KEY (tenant_id, container_id) REFERENCES entity_item,
    CHECK ((namespace_id IS NULL) = (character_id IS NULL)),
    CHECK ((game_instance_id IS NULL) = (room_instance_id IS NULL)),
    CHECK (num_nonnulls(character_id, room_instance_id, container_id) = 1),
    CHECK (worn_where IS NULL OR character_id IS NOT NULL),
    CHECK (container_id <> item_id)
);
