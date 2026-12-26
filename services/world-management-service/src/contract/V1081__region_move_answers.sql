-- Proposed World DDL. Kept out of Flyway until the command path is installed.
-- Only Settle installs an owner. Preserve its exact request even after an
-- Apply by that owner, so a lost Settle response can still be recovered.
CREATE TABLE world_move_region (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, game_instance_id, region_id),
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    executor_fence TEXT NOT NULL CHECK (executor_fence <> ''),
    owner_count BIGINT NOT NULL CHECK (owner_count > 0),
    -- Installing a higher epoch resets this to -1 before tick zero.
    last_batch_tick BIGINT NOT NULL DEFAULT -1 CHECK (last_batch_tick >= -1),
    settled_batch_id UUID,
    settled_digest BYTEA CHECK (octet_length(settled_digest) = 32),
    CHECK ((settled_batch_id IS NULL) = (settled_digest IS NULL))
);

-- Store all answers, including REFUSED and NEVER, in the same transaction as
-- the location changes and the existing World receipts for applied effects.
CREATE TABLE world_move_batch (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    batch_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, game_instance_id, batch_id),
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    tick_id BIGINT NOT NULL CHECK (tick_id >= 0),
    executor_fence TEXT NOT NULL CHECK (executor_fence <> ''),
    owner_count BIGINT NOT NULL CHECK (owner_count > 0),
    answered_at TIMESTAMPTZ NOT NULL,
    digest BYTEA NOT NULL CHECK (octet_length(digest) = 32),
    member_count INTEGER NOT NULL CHECK (member_count > 0),
    FOREIGN KEY (tenant_id, game_instance_id, region_id) REFERENCES world_move_region,
    UNIQUE (tenant_id, game_instance_id, region_id, region_epoch, tick_id),
    UNIQUE (tenant_id, game_instance_id, region_id, region_epoch, batch_id, digest)
);

-- The current installation is a live reference even if a newer Apply
-- has moved last_batch_tick. Delete answers only with their eligible header.
ALTER TABLE world_move_region ADD FOREIGN KEY
    (tenant_id, game_instance_id, region_id, region_epoch, settled_batch_id, settled_digest)
    REFERENCES world_move_batch (tenant_id, game_instance_id, region_id, region_epoch, batch_id, digest);

CREATE TABLE world_move_answer (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    batch_id UUID NOT NULL,
    ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
    PRIMARY KEY (tenant_id, game_instance_id, batch_id, ordinal),
    FOREIGN KEY (tenant_id, game_instance_id, batch_id) REFERENCES world_move_batch,
    command_id UUID NOT NULL CHECK (uuid_extract_version(command_id) IS NOT DISTINCT FROM 7),
    UNIQUE (tenant_id, game_instance_id, command_id),
    actor_id UUID NOT NULL,
    UNIQUE (tenant_id, game_instance_id, batch_id, actor_id),
    effect_id UUID NOT NULL UNIQUE CHECK (uuid_extract_version(effect_id) IS NOT DISTINCT FROM 7),
    result TEXT NOT NULL CHECK (result IN ('APPLIED', 'REFUSED', 'NEVER')),
    new_version BIGINT CHECK (new_version > 0),
    reason TEXT CHECK (reason <> ''),
    CHECK ((result = 'APPLIED') = (new_version IS NOT NULL)),
    CHECK ((result = 'REFUSED') = (reason IS NOT NULL))
);
