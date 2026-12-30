-- [jooq ignore start]
-- Initialize once with database time minus the configured ID window. Intake
-- must fail closed if the row is missing. Cleanup locks it for update, writes
-- GREATEST(refuse_before, clock_timestamp() - keep_for) and commits before deletion.
CREATE TABLE gs_command_cutoff (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    -- Set before starting Game Session on a restored database. Clear only after reconciliation.
    restore_pending BOOLEAN NOT NULL DEFAULT FALSE,
    keep_for INTERVAL NOT NULL DEFAULT interval '2 hours' CHECK (isfinite(keep_for) AND keep_for > interval '0'),
    result_keep_for INTERVAL NOT NULL DEFAULT interval '2 hours'
        CHECK (isfinite(result_keep_for) AND result_keep_for > interval '0'),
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
    owner_server TEXT NOT NULL CHECK (owner_server <> ''),
    lease_token_correlation VARCHAR(64) NOT NULL CHECK (lease_token_correlation COLLATE "C" ~ '^[0-9a-f]{64}$'),
    owner_count BIGINT NOT NULL CHECK (owner_count > 0),
    tick_interval_ms INTEGER NOT NULL CHECK (tick_interval_ms > 0),
    last_tick BIGINT NOT NULL DEFAULT -1 CHECK (last_tick >= -1),
    last_batch_tick BIGINT NOT NULL DEFAULT -1 CHECK (last_batch_tick BETWEEN -1 AND last_tick),
    world_work_tick BIGINT NOT NULL DEFAULT -1 CHECK (world_work_tick BETWEEN -1 AND last_batch_tick),
    entity_work_tick BIGINT NOT NULL DEFAULT -1 CHECK (entity_work_tick BETWEEN -1 AND last_batch_tick),
    open_batch_id UUID,
    -- This stays when seal replaces the finished header. Repeated finish writes nothing.
    last_finished_batch_id UUID,
    CHECK (open_batch_id IS DISTINCT FROM last_finished_batch_id OR open_batch_id IS NULL),
    -- CLOSING: a successor has shut out the prior owner, which is still the one recorded.
    state TEXT NOT NULL CHECK (state IN ('SETTLING', 'ACTIVE', 'CLOSING', 'PAUSED', 'STALLED'))
);

-- Open before intake. Transfer replaces a live binding in place. An ended
-- binding stays until drained and acknowledged by session ID and generation.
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
    end_reason TEXT CHECK (end_reason IN
        ('ENDED_BY_ACCOUNT', 'UNCONFIRMED', 'CONTINUITY_OVER', 'LOGOUT', 'DISCONNECTED')),
    capacity INTEGER NOT NULL CHECK (capacity > 0),
    places_used INTEGER NOT NULL DEFAULT 0 CHECK (places_used BETWEEN 0 AND capacity),
    -- Lead with the session. Leading with the world as the primary key does can make PostgreSQL
    -- pick this index for one actor's row, and then read every session in the world.
    UNIQUE (session_id, tenant_id, game_instance_id)
);

-- Check places_used in the drain query so each admission and finish can update it in place.
CREATE INDEX gs_teardown_owed ON gs_command_session (session_id, binding_generation)
    WHERE end_reason IS NOT NULL;

-- Survives an empty queue and connection replacement. When region_epoch
-- changes, reset last_served_tick to -1 and both step ticks to NULL.
-- Every break writes broken_path = GREATEST(broken_path, new_broken_path)
-- under this actor lock, which also serializes allocation of actor_order.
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
    next_step_tick BIGINT CHECK (next_step_tick > last_step_tick),
    CHECK ((last_step_tick IS NULL) = (next_step_tick IS NULL)),
    deficit BIGINT NOT NULL DEFAULT 0,
    last_actor_order BIGINT NOT NULL DEFAULT 0 CHECK (last_actor_order >= 0),
    open_binding_generation NUMERIC CHECK (open_binding_generation > 0
        AND open_binding_generation = trunc(open_binding_generation) AND open_binding_generation < 'Infinity'),
    last_settled_sequence BIGINT NOT NULL DEFAULT 0 CHECK (last_settled_sequence >= 0),
    last_path BIGINT NOT NULL DEFAULT 1 CHECK (last_path > 0),
    broken_path BIGINT NOT NULL DEFAULT 0 CHECK (broken_path BETWEEN 0 AND last_path)
);

-- One header per region. Replace a finished header at the next seal, even
-- across idle ticks. Keep the World manifest immutable until finish.
CREATE TABLE gs_command_batch (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    tick_id BIGINT NOT NULL CHECK (tick_id >= 0),
    batch_id UUID NOT NULL UNIQUE,
    PRIMARY KEY (tenant_id, game_instance_id, region_id),
    FOREIGN KEY (tenant_id, game_instance_id, region_id) REFERENCES gs_command_region,
    UNIQUE (tenant_id, game_instance_id, region_id, region_epoch, batch_id),
    executor_fence TEXT NOT NULL CHECK (executor_fence <> ''),
    owner_count BIGINT NOT NULL CHECK (owner_count > 0),
    member_count INTEGER NOT NULL CHECK (member_count > 0),
    world_count INTEGER NOT NULL CHECK (world_count BETWEEN 0 AND member_count),
    world_manifest BYTEA CHECK (octet_length(world_manifest) > 0),
    world_digest BYTEA CHECK (octet_length(world_digest) = 32),
    CHECK ((world_count > 0) = (world_digest IS NOT NULL)),
    sealed_at TIMESTAMPTZ NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    last_attempt_at TIMESTAMPTZ,
    retry_state TEXT CHECK (retry_state IN ('EXHAUSTED','MANUAL','SENT','CONFLICT')),
    finished_at TIMESTAMPTZ,
    CHECK (retry_state IS NULL OR retry_state = 'CONFLICT' OR world_count > 0),
    CHECK (finished_at IS NULL OR retry_state IS NULL OR retry_state = 'SENT'),
    CHECK (world_count = 0 OR world_manifest IS NOT NULL OR finished_at IS NOT NULL),
    CHECK (world_manifest IS NULL OR (world_count > 0 AND world_digest = sha256(world_manifest)))
);

ALTER TABLE gs_command_region ADD FOREIGN KEY
    (tenant_id, game_instance_id, region_id, region_epoch, open_batch_id)
    REFERENCES gs_command_batch (tenant_id, game_instance_id, region_id, region_epoch, batch_id);

-- The DBA provisions firemud_command_operator separately. It can update retry_state
-- and region state only. Game Session must never own that role or be able to assume it.
-- Compare the whole header so a permit cannot move to another batch or reset its age.
CREATE FUNCTION gs_guard_batch_retry() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
DECLARE
    expected gs_command_batch%ROWTYPE;
    region_state text;
BEGIN
    IF TG_OP = 'INSERT' THEN
        RAISE EXCEPTION 'A new batch cannot carry a retry state' USING ERRCODE = '23514';
    END IF;
    IF current_user = 'firemud_command_operator' AND NEW.retry_state IS DISTINCT FROM 'MANUAL' THEN
        RAISE EXCEPTION 'Operator may only grant one manual send' USING ERRCODE = '42501';
    ELSIF NEW.retry_state = 'MANUAL' AND current_user <> 'firemud_command_operator' THEN
        RAISE EXCEPTION 'Only the command operator may grant one manual send' USING ERRCODE = '42501';
    END IF;
    -- A new seal replaces a finished header, including a successful manual recovery.
    IF OLD.finished_at IS NOT NULL AND NEW.finished_at IS NULL AND NEW.batch_id <> OLD.batch_id
       AND NEW.retry_state IS NULL THEN
        RETURN NEW;
    END IF;
    SELECT state INTO region_state FROM gs_command_region
    WHERE (tenant_id,game_instance_id,region_id,region_epoch,open_batch_id) =
          (OLD.tenant_id,OLD.game_instance_id,OLD.region_id,OLD.region_epoch,OLD.batch_id)
    FOR NO KEY UPDATE;
    IF region_state IS NULL OR OLD.finished_at IS NOT NULL THEN
        RAISE EXCEPTION 'Retry requires the open batch' USING ERRCODE = '23514';
    END IF;
    expected := OLD;
    expected.retry_state := NEW.retry_state;
    IF NEW.retry_state = 'SENT' AND OLD.retry_state = 'MANUAL' AND region_state = 'SETTLING' THEN
        expected.attempts := OLD.attempts + 1;
    ELSIF NEW.retry_state = 'SENT' AND OLD.retry_state = 'SENT' AND NEW.finished_at IS NOT NULL THEN
        expected.finished_at := NEW.finished_at;
        expected.world_manifest := NULL;
    ELSIF NEW.retry_state IN ('EXHAUSTED','MANUAL') THEN
        IF NEW.retry_state = 'MANUAL' AND (OLD.retry_state IS DISTINCT FROM 'EXHAUSTED' OR region_state <> 'STALLED') THEN
            RAISE EXCEPTION 'Only an exhausted, stalled batch can be armed' USING ERRCODE = '23514';
        END IF;
        IF NEW.retry_state = 'EXHAUSTED' AND OLD.retry_state IS NOT NULL AND OLD.retry_state <> 'SENT' THEN
            RAISE EXCEPTION 'Invalid retry exhaustion' USING ERRCODE = '23514';
        END IF;
        IF OLD.attempts < 17284 AND OLD.sealed_at + interval '24 hours' > statement_timestamp() THEN
            RAISE EXCEPTION 'Batch retry limits have not been reached' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.retry_state IS DISTINCT FROM 'CONFLICT' THEN
        -- A conflict can supersede any open state and cannot be cleared by a retry.
        RAISE EXCEPTION 'Invalid batch retry transition' USING ERRCODE = '23514';
    END IF;
    IF NEW IS DISTINCT FROM expected THEN
        RAISE EXCEPTION 'Retry cannot change other batch fields' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_retry_insert BEFORE INSERT ON gs_command_batch
    FOR EACH ROW WHEN (NEW.retry_state IS NOT NULL) EXECUTE FUNCTION gs_guard_batch_retry();
CREATE TRIGGER gs_retry_update BEFORE UPDATE ON gs_command_batch
    FOR EACH ROW WHEN (OLD.retry_state IS NOT NULL OR NEW.retry_state IS NOT NULL)
    EXECUTE FUNCTION gs_guard_batch_retry();

CREATE FUNCTION gs_guard_manual_resume() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
BEGIN
    IF current_user <> 'firemud_command_operator' OR OLD.state <> 'STALLED' OR NEW.state <> 'SETTLING'
       OR NOT EXISTS (SELECT FROM gs_command_batch b WHERE b.batch_id = OLD.open_batch_id
                      AND b.retry_state = 'MANUAL' AND b.finished_at IS NULL) THEN
        RAISE EXCEPTION 'Resuming a stalled batch requires its manual permit' USING ERRCODE = '42501';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_manual_resume BEFORE UPDATE OF state ON gs_command_region
    FOR EACH ROW WHEN (current_user = 'firemud_command_operator'
        OR (OLD.state = 'STALLED' AND OLD.open_batch_id IS NOT NULL AND NEW.state <> OLD.state))
    EXECUTE FUNCTION gs_guard_manual_resume();

-- The waiting queue becomes the ordered member list. World enforces effect
-- uniqueness. A local refusal allocates no effect. Keep fixed-width values
-- together to avoid padding each command between variable-width fields.
CREATE TABLE gs_region_command (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    command_id UUID NOT NULL CHECK (uuid_extract_version(command_id) IS NOT DISTINCT FROM 7),
    PRIMARY KEY (tenant_id, game_instance_id, command_id),
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    namespace_id UUID NOT NULL,
    subject_id UUID,
    actor_id UUID NOT NULL,
    realm_id UUID,
    session_id UUID,
    front_end_generation BIGINT CHECK (front_end_generation > 0),
    session_sequence BIGINT CHECK (session_sequence > 0),
    command_revision BIGINT NOT NULL CHECK (command_revision > 0),
    actor_order BIGINT NOT NULL CHECK (actor_order > 0),
    due_tick_id BIGINT NOT NULL CHECK (due_tick_id >= 0),
    first_tick BIGINT NOT NULL CHECK (first_tick >= due_tick_id),
    path_number BIGINT CHECK (path_number > 0),
    accepted_at TIMESTAMPTZ NOT NULL,
    batch_id UUID,
    step_delay_ms BIGINT CHECK (step_delay_ms >= 0),
    effect_id UUID CHECK (effect_id IS NULL OR uuid_extract_version(effect_id) IS NOT DISTINCT FROM 7),
    priority INTEGER NOT NULL,
    cost INTEGER NOT NULL CHECK (cost > 0),
    ordinal INTEGER CHECK (ordinal >= 0),
    plan_cost INTEGER CHECK (plan_cost > 0),
    plan_ordinal INTEGER CHECK (plan_ordinal = 0),
    depends_on_place BOOLEAN NOT NULL,
    is_step BOOLEAN NOT NULL CHECK (NOT is_step OR depends_on_place),
    connection_server TEXT CHECK (connection_server <> ''),
    playable_state_scope TEXT NOT NULL CHECK (playable_state_scope IN ('SHARED', 'ISOLATED')),
    binding_generation NUMERIC CHECK (binding_generation > 0 AND binding_generation = trunc(binding_generation) AND binding_generation < 'Infinity'),
    content_fingerprint BYTEA NOT NULL CHECK (octet_length(content_fingerprint) = 32),
    normalized_request BYTEA NOT NULL CHECK (octet_length(normalized_request) > 0),
    source_kind TEXT NOT NULL CHECK (source_kind <> ''),
    lane TEXT NOT NULL CHECK (lane IN ('ACTION', 'EFFECT')),
    group_key TEXT,
    state TEXT NOT NULL CHECK (state IN ('WAITING', 'IN_BATCH')),
    plan_refusal TEXT CHECK (plan_refusal <> ''),
    FOREIGN KEY (tenant_id, game_instance_id, region_id) REFERENCES gs_command_region,
    FOREIGN KEY (tenant_id, game_instance_id, region_id, region_epoch, batch_id)
        REFERENCES gs_command_batch (tenant_id, game_instance_id, region_id, region_epoch, batch_id),
    CHECK (CASE WHEN source_kind = 'PLAYER' THEN
        ROW(subject_id, session_id, front_end_generation, session_sequence,
            binding_generation, connection_server, path_number) IS NOT NULL
        ELSE ROW(subject_id, session_id, front_end_generation, session_sequence,
            binding_generation, connection_server, path_number) IS NULL END),
    CHECK (content_fingerprint = sha256(normalized_request)),
    CHECK ((state = 'IN_BATCH') = (batch_id IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (ordinal IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (plan_cost IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (step_delay_ms IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (plan_refusal IS NOT NULL OR effect_id IS NOT NULL)),
    CHECK (plan_refusal IS NULL OR effect_id IS NULL),
    CHECK ((effect_id IS NOT NULL) = (plan_ordinal IS NOT NULL))
);
CREATE UNIQUE INDEX gs_batch_members ON gs_region_command (batch_id, ordinal) WHERE batch_id IS NOT NULL;
-- Select the typed head before testing first_tick. Priority cannot bypass it.
CREATE INDEX gs_waiting_heads ON gs_region_command
    (tenant_id, game_instance_id, region_id, region_epoch, namespace_id, actor_id, actor_order)
    WHERE state = 'WAITING' AND depends_on_place;
CREATE INDEX gs_waiting_independent ON gs_region_command
    (tenant_id, game_instance_id, region_id, region_epoch, namespace_id, actor_id, lane,
     priority, due_tick_id, actor_order, source_kind, command_id)
    WHERE state = 'WAITING' AND NOT depends_on_place;
CREATE INDEX gs_waiting_due ON gs_region_command
    (tenant_id, game_instance_id, region_id, region_epoch, first_tick) WHERE state = 'WAITING';
CREATE INDEX gs_unfinished_binding ON gs_region_command
    (tenant_id, game_instance_id, session_id, binding_generation) WHERE session_id IS NOT NULL;

-- Move every terminal command here once, atomically with removal from
-- gs_region_command. No foreign keys in either direction. Create 15-minute
-- partitions ahead of time using half-open UUIDv7 millisecond boundaries.
-- Drop only below the committed cutoff with no possible working insert,
-- recent finish (result_keep_for from finished_at), recovery or hold.
-- The sealed inventory verifies attached partitions with gs_history_piece_valid.
CREATE TABLE gs_command_history (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    command_id UUID NOT NULL CHECK (uuid_extract_version(command_id) IS NOT DISTINCT FROM 7),
    PRIMARY KEY (tenant_id, game_instance_id, command_id),
    subject_id UUID,
    actor_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    tick_id BIGINT CHECK (tick_id >= 0),
    batch_id UUID,
    effect_id UUID CHECK (effect_id IS NULL OR uuid_extract_version(effect_id) IS NOT DISTINCT FROM 7),
    result_version BIGINT CHECK (result_version > 0),
    finished_at TIMESTAMPTZ NOT NULL,
    ordinal INTEGER CHECK (ordinal >= 0),
    content_fingerprint BYTEA NOT NULL CHECK (octet_length(content_fingerprint) = 32),
    state TEXT NOT NULL CHECK (state IN ('APPLIED', 'REFUSED', 'NEVER', 'NOT_APPLIED', 'LOST_BEFORE_STAGING')),
    reason TEXT CHECK (reason <> ''),
    CHECK ((state IN ('APPLIED', 'REFUSED', 'NEVER')) = (batch_id IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (ordinal IS NOT NULL)),
    CHECK ((batch_id IS NOT NULL) = (tick_id IS NOT NULL)),
    CHECK (state = 'REFUSED' OR (batch_id IS NOT NULL) = (effect_id IS NOT NULL)),
    -- Finish requires a version for an applied step before discarding is_step.
    CHECK (result_version IS NULL OR state = 'APPLIED'),
    CHECK ((state IN ('REFUSED', 'NOT_APPLIED', 'LOST_BEFORE_STAGING')) = (reason IS NOT NULL))
) PARTITION BY RANGE (command_id);
CREATE INDEX gs_history_members ON gs_command_history (batch_id, ordinal) WHERE batch_id IS NOT NULL;

-- One self-contained TickNoticePayload per recipient in
-- the transaction that ends commands. A pending notice never pins history.
CREATE TABLE gs_tick_notice (
    notice_id UUID PRIMARY KEY CHECK (uuid_extract_version(notice_id) IS NOT DISTINCT FROM 7),
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    tick_id BIGINT CHECK (tick_id >= 0),
    recipient_kind TEXT NOT NULL CHECK (recipient_kind IN ('CONNECTION', 'SERVICE')),
    -- CONNECTION uses the original connection server. SERVICE uses the receiving
    -- service's workload name as text, for example automation-scripting-service.
    recipient TEXT NOT NULL CHECK (recipient <> ''),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    payload BYTEA NOT NULL CHECK (octet_length(payload) > 0)
);

INSERT INTO gs_command_cutoff(refuse_before) VALUES (clock_timestamp()-interval '2 hours');

-- History partitions have deterministic names and UTC bounds. Both creation and
-- removal run in the owning schema under the same short lock budget as intake.
CREATE FUNCTION gs_history_bound(ms bigint) RETURNS uuid LANGUAGE sql IMMUTABLE STRICT
SET search_path = pg_catalog AS $$
    SELECT (lpad(to_hex(ms),12,'0') || '70008000000000000000')::uuid
$$;

CREATE FUNCTION gs_history_piece_valid(piece oid) RETURNS boolean LANGUAGE sql STABLE
SET search_path = "${serviceSchema}", pg_catalog AS $$
    WITH parent AS (SELECT 'gs_command_history'::regclass AS id),
    candidate AS (
        SELECT c.*, substring(c.relname FROM '^gs_history_([0-9]{1,15})$')::bigint AS ms
        FROM pg_class c JOIN pg_namespace n ON c.relnamespace=n.oid
        WHERE c.oid=piece AND n.nspname='${serviceSchema}'
    )
    SELECT coalesce((
        SELECT c.relispartition AND c.relkind='r' AND c.relpersistence='p'
          AND NOT c.relrowsecurity AND NOT c.relforcerowsecurity AND c.reloptions IS NULL
          AND c.relname='gs_history_'||c.ms AND c.ms%900000=0 AND c.ms+900000 < 281474976710656
          AND pg_get_expr(c.relpartbound,c.oid) = format('FOR VALUES FROM (%L) TO (%L)',
              gs_history_bound(c.ms),gs_history_bound(c.ms+900000))
          AND EXISTS (SELECT FROM pg_inherits WHERE inhrelid=piece AND inhparent=p.id AND NOT inhdetachpending)
          AND NOT EXISTS (
              SELECT FROM (SELECT * FROM pg_attribute WHERE attrelid=piece AND attnum>0) a
              FULL JOIN (SELECT * FROM pg_attribute WHERE attrelid=p.id AND attnum>0) b USING(attnum)
              WHERE a.attname IS NULL OR b.attname IS NULL OR a.attisdropped
                OR (a.attname,a.atttypid,a.atttypmod,a.attnotnull,a.attcollation,a.attidentity,a.attgenerated,a.atthasdef)
                IS DISTINCT FROM
                   (b.attname,b.atttypid,b.atttypmod,b.attnotnull,b.attcollation,b.attidentity,b.attgenerated,b.atthasdef))
          AND NOT EXISTS (
              SELECT pg_get_constraintdef(oid),convalidated FROM pg_constraint WHERE conrelid=piece
              EXCEPT ALL SELECT pg_get_constraintdef(oid),convalidated FROM pg_constraint WHERE conrelid=p.id)
          AND NOT EXISTS (
              SELECT pg_get_constraintdef(oid),convalidated FROM pg_constraint WHERE conrelid=p.id
              EXCEPT ALL SELECT pg_get_constraintdef(oid),convalidated FROM pg_constraint WHERE conrelid=piece)
          AND NOT EXISTS (
              SELECT FROM pg_index i WHERE i.indrelid=piece AND (NOT i.indisvalid OR NOT i.indisready
                OR NOT EXISTS (SELECT FROM pg_inherits h JOIN pg_index j ON j.indexrelid=h.inhparent
                    WHERE h.inhrelid=i.indexrelid AND j.indrelid=p.id)))
          AND (SELECT count(*) FROM pg_index WHERE indrelid=piece)=(SELECT count(*) FROM pg_index WHERE indrelid=p.id)
          AND NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid=piece AND NOT tgisinternal)
          AND NOT EXISTS (SELECT FROM pg_rewrite WHERE ev_class=piece)
          AND NOT EXISTS (SELECT FROM pg_policy WHERE polrelid=piece)
        FROM candidate c CROSS JOIN parent p
    ),false)
$$;

CREATE FUNCTION gs_prepare_command_piece(ms bigint) RETURNS void LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog AS $$
DECLARE child text := 'gs_history_'||ms;
BEGIN
    IF ms IS NULL OR ms < 0 OR ms%900000<>0 OR ms+900000>=281474976710656 THEN
        RAISE EXCEPTION 'Invalid history interval';
    END IF;
    IF to_regclass(child) IS NULL THEN
        EXECUTE format('CREATE TABLE %I PARTITION OF gs_command_history FOR VALUES FROM (%L) TO (%L)',
            child,gs_history_bound(ms),gs_history_bound(ms+900000));
    END IF;
    IF NOT gs_history_piece_valid(to_regclass(child)) THEN
        RAISE EXCEPTION 'Invalid history partition';
    END IF;
END;
$$;

-- The caller first commits the cutoff and then locks it for update with all
-- external recovery and hold checks. Entries that could still write into a
-- piece and its newest completion are checked in the same snapshot.
CREATE FUNCTION gs_drop_command_piece(ms bigint) RETURNS boolean LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog AS $$
DECLARE child text := 'gs_history_'||ms; eligible boolean;
BEGIN
    IF NOT gs_history_piece_valid(to_regclass(child)) THEN
        RAISE EXCEPTION 'Invalid history partition';
    END IF;
    SELECT NOT k.restore_pending
      AND gs_history_bound(ms+900000)<=gs_history_bound(floor(extract(epoch FROM refuse_before)*1000)::bigint)
      AND NOT EXISTS (SELECT FROM gs_region_command
          WHERE command_id>=gs_history_bound(ms) AND command_id<gs_history_bound(ms+900000))
      AND NOT EXISTS (
          SELECT FROM gs_command_history h
          WHERE h.command_id>=gs_history_bound(ms) AND h.command_id<gs_history_bound(ms+900000)
            AND h.finished_at>statement_timestamp()-k.result_keep_for)
      INTO STRICT eligible FROM gs_command_cutoff k WHERE singleton FOR UPDATE;
    IF eligible THEN EXECUTE format('DROP TABLE %I',child); END IF;
    RETURN eligible;
END;
$$;

-- Opening a command session takes SHARE on the exact inventory row before the region lock.
-- V1091 takes NO KEY UPDATE on that row before the logout intent closes the same session.
CREATE INDEX gs_regional_admission ON game_session_canonical_gameplay_binding_inventory
    (session_id, tenant_id, game_instance_id, binding_generation);

CREATE FUNCTION gs_admitted_command_session(admitted_transition UUID)
RETURNS SETOF gs_command_session LANGUAGE sql STABLE
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
    SELECT s.* FROM game_session_canonical_gameplay_binding_inventory b
    JOIN gs_command_session s
      ON (s.tenant_id,s.game_instance_id,s.namespace_id,s.actor_id,s.subject_id,s.session_id,s.binding_generation)
       = (b.tenant_id,b.game_instance_id,b.playable_state_namespace_id,b.character_id,b.account_id,b.session_id::uuid,b.binding_generation)
    WHERE b.transition_id=admitted_transition
$$;

-- Preserve the narrower read exception for an already selected canonical movement.
ALTER FUNCTION gs_admitted_effects_unsettled(UUID) RENAME TO gs_admitted_canonical_effects_unsettled;
CREATE FUNCTION gs_admitted_effects_unsettled(admitted_transition UUID) RETURNS BOOLEAN
LANGUAGE sql STABLE SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
    SELECT gs_admitted_canonical_effects_unsettled(admitted_transition)
        OR EXISTS (SELECT FROM gs_admitted_command_session(admitted_transition)
                   WHERE end_reason IS NULL OR places_used > 0)
        -- Transfer moves the charge to the successor, but preserves the original command address.
        OR EXISTS (
            SELECT FROM game_session_canonical_gameplay_binding_inventory b
            JOIN gs_region_command c
              ON (c.tenant_id,c.game_instance_id,c.session_id,c.binding_generation)
               = (b.tenant_id,b.game_instance_id,b.session_id::uuid,b.binding_generation)
            WHERE b.transition_id=admitted_transition
              AND (c.namespace_id,c.actor_id,c.subject_id)
                = (b.playable_state_namespace_id,b.character_id,b.account_id))
$$;

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
SELECT family,family,'PROVENANCE','NOT_PAYLOAD','RUNTIME_EVIDENCE_BLOCKING','UNRESOLVED_RETAINED',
    'Regional commands belong to one runtime. Reconcile open work and holds before retiring evidence.'
FROM unnest(ARRAY['gs_command_region','gs_command_actor','gs_command_session','gs_command_batch',
                  'gs_region_command','gs_command_history','gs_tick_notice','gs_command_cutoff']) AS family;

-- Exclude only verified attached pieces, their child indexes and their implicit
-- composite and array types. All ordinary and detached tables remain sealed.
DO $migration$
DECLARE definition text; edit record;
BEGIN
    SELECT pg_get_functiondef('gs_runtime_family_catalog_bytes(bigint)'::regprocedure) INTO STRICT definition;
    FOR edit IN SELECT * FROM (VALUES
      ($a$EXCEPT SELECT relation_name FROM game_session_runtime_family_classification WHERE component_name=''$a$,
       $b$AND NOT (c.relispartition AND gs_history_piece_valid(c.oid))
        EXCEPT SELECT relation_name FROM game_session_runtime_family_classification WHERE component_name=''$b$),
      ($a$WITH relations AS ($a$,
       $b$WITH pieces AS MATERIALIZED (
          SELECT c.oid,c.reltype,t.typarray FROM pg_class c JOIN pg_type t ON c.reltype=t.oid
          JOIN pg_inherits h ON h.inhrelid=c.oid WHERE h.inhparent='gs_command_history'::regclass
        ), relations AS ($b$),
      ($a$), definitions(kind,identity,definition) AS ($a$,
       $b$  AND c.oid NOT IN (SELECT oid FROM pieces)
          AND NOT EXISTS (SELECT FROM pg_index i JOIN pieces p ON p.oid=i.indrelid WHERE i.indexrelid=c.oid)
        ), definitions(kind,identity,definition) AS ($b$),
      ($a$FROM pg_type t JOIN pg_namespace n ON n.oid=t.typnamespace WHERE n.nspname='${serviceSchema}'$a$,
       $b$FROM pg_type t JOIN pg_namespace n ON n.oid=t.typnamespace WHERE n.nspname='${serviceSchema}'
          AND NOT EXISTS (SELECT FROM pieces p WHERE t.oid IN (p.reltype,p.typarray))$b$),
      ($a$IF p_epoch IS NULL OR p_epoch<=0 THEN$a$,
       $b$IF EXISTS (SELECT FROM pg_inherits WHERE inhparent='gs_command_history'::regclass
                   AND NOT gs_history_piece_valid(inhrelid)) THEN
          RAISE EXCEPTION 'Invalid Game Session history partition' USING ERRCODE='23514';
        END IF;
        IF p_epoch IS NULL OR p_epoch<=0 THEN$b$)
    ) AS changes(original,replacement) LOOP
        IF (length(definition)-length(replace(definition,edit.original,'')))/length(edit.original)<>1 THEN
            RAISE EXCEPTION 'Expected exact Game Session catalog definition (%)',edit.original;
        END IF;
        definition := replace(definition,edit.original,edit.replacement);
    END LOOP;
    EXECUTE definition;
END;
$migration$;

DO $migration$
DECLARE definition text; original text; replacement text;
BEGIN
    SELECT pg_get_functiondef('gs_runtime_family_catalog_installers()'::regprocedure) INTO STRICT definition;
    original := $needle$        ('1093','V1093__retire_finished_login_journals.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1094','V1094__region_commands.sql');$entry$;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog installer registry'; END IF;
    EXECUTE replace(definition,original,replacement);
END;
$migration$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
