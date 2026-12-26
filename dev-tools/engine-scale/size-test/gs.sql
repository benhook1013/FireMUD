-- Proposed Game Session DDL. Kept out of Flyway until the command path is installed.
-- Initialize once with database time minus the configured ID window. Intake
-- must fail closed if the row is missing. Cleanup locks it for update, writes
-- GREATEST(refuse_before, clock_timestamp() - window) and commits before deletion.
CREATE TABLE gs_command_cutoff (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    refuse_before TIMESTAMPTZ NOT NULL CHECK (isfinite(refuse_before))
);

-- The region is the serialization point. A new epoch does not replace its row.
CREATE TABLE gs_command_region (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, game_instance_id, region_id),
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    executor_fence TEXT NOT NULL CHECK (executor_fence <> ''),
    owner_count BIGINT NOT NULL CHECK (owner_count > 0),
    tick_interval_ms INTEGER NOT NULL CHECK (tick_interval_ms > 0),
    last_tick BIGINT NOT NULL DEFAULT -1 CHECK (last_tick >= -1),
    last_batch_tick BIGINT NOT NULL DEFAULT -1 CHECK (last_batch_tick BETWEEN -1 AND last_tick),
    world_work_tick BIGINT NOT NULL DEFAULT -1 CHECK (world_work_tick BETWEEN -1 AND last_batch_tick),
    entity_work_tick BIGINT NOT NULL DEFAULT -1 CHECK (entity_work_tick BETWEEN -1 AND last_batch_tick),
    open_batch_id UUID,
    state TEXT NOT NULL CHECK (state IN ('SETTLING', 'ACTIVE', 'PAUSED', 'STALLED'))
);

-- One current session slot per actor. Replace the binding in place under the
-- session lock, preserving saved work. Commands retain their original address.
CREATE TABLE gs_command_session (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    namespace_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, game_instance_id, namespace_id, actor_id),
    session_id UUID NOT NULL,
    subject_id UUID NOT NULL,
    binding_generation NUMERIC NOT NULL CHECK (binding_generation > 0 AND binding_generation = trunc(binding_generation) AND binding_generation < 'Infinity'),
    connection_server TEXT NOT NULL CHECK (connection_server <> ''),
    front_end_generation BIGINT NOT NULL CHECK (front_end_generation > 0),
    served_until TIMESTAMPTZ NOT NULL,
    end_reason TEXT CHECK (end_reason IN
        ('ENDED_BY_ACCOUNT', 'UNCONFIRMED', 'CONTINUITY_OVER', 'LOGOUT', 'DISCONNECTED')),
    capacity INTEGER NOT NULL CHECK (capacity > 0),
    places_used INTEGER NOT NULL DEFAULT 0 CHECK (places_used BETWEEN 0 AND capacity),
    UNIQUE (tenant_id, game_instance_id, session_id)
);

-- Survives an empty queue and connection replacement.
CREATE TABLE gs_command_actor (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    namespace_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, game_instance_id, namespace_id, actor_id),
    FOREIGN KEY (tenant_id, game_instance_id, region_id) REFERENCES gs_command_region,
    last_served_tick BIGINT NOT NULL DEFAULT -1 CHECK (last_served_tick >= -1),
    last_step_tick BIGINT CHECK (last_step_tick BETWEEN 0 AND last_served_tick),
    deficit BIGINT NOT NULL DEFAULT 0,
    last_actor_order BIGINT NOT NULL DEFAULT 0 CHECK (last_actor_order >= 0),
    open_binding_generation NUMERIC CHECK (open_binding_generation > 0
        AND open_binding_generation = trunc(open_binding_generation) AND open_binding_generation < 'Infinity'),
    last_settled_sequence BIGINT NOT NULL DEFAULT 0 CHECK (last_settled_sequence >= 0),
    last_path BIGINT NOT NULL DEFAULT 1 CHECK (last_path > 0),
    broken_path BIGINT NOT NULL DEFAULT 0 CHECK (broken_path BETWEEN 0 AND last_path)
);

-- The header and member fields freeze at seal. Only recovery bookkeeping
-- and finished_at can change. A finish also writes the tick notice.
CREATE TABLE gs_command_batch (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    tick_id BIGINT NOT NULL CHECK (tick_id >= 0),
    batch_id UUID NOT NULL UNIQUE,
    PRIMARY KEY (tenant_id, game_instance_id, region_id, region_epoch, tick_id),
    FOREIGN KEY (tenant_id, game_instance_id, region_id) REFERENCES gs_command_region,
    UNIQUE (tenant_id, game_instance_id, region_id, region_epoch, batch_id),
    executor_fence TEXT NOT NULL CHECK (executor_fence <> ''),
    owner_count BIGINT NOT NULL CHECK (owner_count > 0),
    member_count INTEGER NOT NULL CHECK (member_count > 0),
    world_count INTEGER NOT NULL CHECK (world_count BETWEEN 0 AND member_count),
    world_manifest BYTEA CHECK (octet_length(world_manifest) > 0),
    world_digest BYTEA CHECK (world_digest = sha256(world_manifest)),
    CHECK ((world_count > 0) = (world_manifest IS NOT NULL)),
    CHECK ((world_count > 0) = (world_digest IS NOT NULL)),
    sealed_at TIMESTAMPTZ NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    last_attempt_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX gs_one_open_batch ON gs_command_batch (tenant_id, game_instance_id, region_id)
    WHERE finished_at IS NULL;

ALTER TABLE gs_command_region ADD FOREIGN KEY
    (tenant_id, game_instance_id, region_id, region_epoch, open_batch_id)
    REFERENCES gs_command_batch (tenant_id, game_instance_id, region_id, region_epoch, batch_id);

-- This is both the waiting queue and the ordered manifest. No independent
-- queue pointer or second status record. A local refusal allocates no effect.
CREATE TABLE gs_region_command (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    command_id UUID NOT NULL CHECK (uuid_extract_version(command_id) IS NOT DISTINCT FROM 7),
    PRIMARY KEY (tenant_id, game_instance_id, command_id),
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    namespace_id UUID NOT NULL,
    playable_state_scope TEXT NOT NULL CHECK (playable_state_scope IN ('SHARED', 'ISOLATED')),
    subject_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    session_id UUID NOT NULL,
    binding_generation NUMERIC NOT NULL CHECK (binding_generation > 0 AND binding_generation = trunc(binding_generation) AND binding_generation < 'Infinity'),
    front_end_generation BIGINT NOT NULL CHECK (front_end_generation > 0),
    session_sequence BIGINT NOT NULL CHECK (session_sequence > 0),
    content_fingerprint TEXT NOT NULL CHECK (content_fingerprint <> ''),
    normalized_request BYTEA NOT NULL CHECK (octet_length(normalized_request) > 0),
    command_revision BIGINT NOT NULL CHECK (command_revision > 0),
    actor_order BIGINT NOT NULL CHECK (actor_order > 0),
    UNIQUE (tenant_id, game_instance_id, namespace_id, actor_id, actor_order),
    priority INTEGER NOT NULL,
    due_tick_id BIGINT NOT NULL CHECK (due_tick_id >= 0),
    source_kind TEXT NOT NULL CHECK (source_kind <> ''),
    lane TEXT NOT NULL CHECK (lane IN ('ACTION', 'EFFECT')),
    cost INTEGER NOT NULL CHECK (cost > 0),
    first_tick BIGINT NOT NULL CHECK (first_tick >= due_tick_id),
    depends_on_place BOOLEAN NOT NULL,
    is_step BOOLEAN NOT NULL CHECK (NOT is_step OR depends_on_place),
    path_number BIGINT NOT NULL CHECK (path_number > 0),
    group_key TEXT,
    accepted_at TIMESTAMPTZ NOT NULL,
    state TEXT NOT NULL CHECK (state IN
        ('WAITING', 'IN_BATCH', 'APPLIED', 'REFUSED', 'NEVER', 'NOT_APPLIED', 'LOST_BEFORE_STAGING')),
    batch_id UUID,
    FOREIGN KEY (tenant_id, game_instance_id, region_id) REFERENCES gs_command_region,
    FOREIGN KEY (tenant_id, game_instance_id, region_id, region_epoch, batch_id)
        REFERENCES gs_command_batch (tenant_id, game_instance_id, region_id, region_epoch, batch_id),
    ordinal INTEGER CHECK (ordinal >= 0),
    UNIQUE (batch_id, ordinal),
    plan_cost INTEGER CHECK (plan_cost > 0),
    step_delay_ms BIGINT CHECK (step_delay_ms >= 0),
    plan_refusal TEXT CHECK (plan_refusal <> ''),
    -- One root per MOVE. The member ordinal in the batch is independent of plan_ordinal.
    plan_ordinal INTEGER CHECK (plan_ordinal = 0),
    effect_id UUID UNIQUE CHECK (effect_id IS NULL OR uuid_extract_version(effect_id) IS NOT DISTINCT FROM 7),
    manifest_version INTEGER CHECK (manifest_version = 1),
    serializer TEXT CHECK (serializer = 'firemud/move-member/be-v1'),
    manifest_bytes BYTEA CHECK (octet_length(manifest_bytes) > 0),
    request_digest BYTEA CHECK (request_digest = sha256(manifest_bytes)),
    result_version BIGINT CHECK (result_version > 0),
    reason TEXT CHECK (reason <> ''),
    finished_at TIMESTAMPTZ,
    CHECK ((state IN ('IN_BATCH', 'APPLIED', 'REFUSED', 'NEVER')) = (batch_id IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (ordinal IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (plan_cost IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (step_delay_ms IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (plan_refusal IS NOT NULL OR effect_id IS NOT NULL)),
    CHECK (plan_refusal IS NULL OR (effect_id IS NULL AND
        (state = 'IN_BATCH' OR (state = 'REFUSED' AND reason = plan_refusal)))),
    CHECK ((effect_id IS NOT NULL) = (plan_ordinal IS NOT NULL)),
    CHECK ((effect_id IS NOT NULL) = (manifest_version IS NOT NULL)),
    CHECK ((effect_id IS NOT NULL) = (serializer IS NOT NULL)),
    CHECK ((effect_id IS NOT NULL) = (manifest_bytes IS NOT NULL)),
    CHECK ((effect_id IS NOT NULL) = (request_digest IS NOT NULL)),
    CHECK ((state = 'APPLIED') = (result_version IS NOT NULL)),
    CHECK ((state IN ('REFUSED', 'NOT_APPLIED', 'LOST_BEFORE_STAGING')) = (reason IS NOT NULL)),
    CHECK ((state IN ('WAITING', 'IN_BATCH')) = (finished_at IS NULL))
);
CREATE INDEX gs_waiting_heads ON gs_region_command
    (tenant_id, game_instance_id, region_id, region_epoch, actor_id, lane, depends_on_place,
     priority, due_tick_id, actor_order, source_kind, command_id) WHERE state = 'WAITING';
CREATE INDEX gs_waiting_due ON gs_region_command
    (tenant_id, game_instance_id, region_id, region_epoch, first_tick) WHERE state = 'WAITING';
CREATE INDEX gs_unfinished_binding ON gs_region_command
    (tenant_id, game_instance_id, session_id, binding_generation) WHERE finished_at IS NULL;

CREATE TABLE gs_tick_notice (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL,
    tick_id BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, game_instance_id, region_id, region_epoch, tick_id),
    FOREIGN KEY (tenant_id, game_instance_id, region_id, region_epoch, tick_id)
        REFERENCES gs_command_batch
);
