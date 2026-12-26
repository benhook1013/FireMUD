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
