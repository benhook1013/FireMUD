-- Retain the first Account send boundary and exact region handoff custody.

-- Legacy null send states remain possible sends. Retained budgets and history stay immutable.

-- [jooq ignore start]
ALTER TABLE game_session_capacity_evidence_budget
    ADD CONSTRAINT gs_capacity_evidence_budget_retained_limit_required
    CHECK (maximum_retained_records IS NOT NULL) NOT VALID;
-- [jooq ignore stop]

ALTER TABLE game_session_capacity_evidence_charge
    ADD COLUMN account_send_state TEXT,
    ADD COLUMN account_send_evidence_expires_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN account_unsent_released_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN account_send_skipped_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN account_send_expiry_confirmed_at TIMESTAMP WITH TIME ZONE,
    ADD CONSTRAINT gs_capacity_evidence_send_state CHECK (
        (account_send_state IS NULL AND account_send_evidence_expires_at IS NULL
            AND account_unsent_released_at IS NULL)
        OR (account_send_state IS NOT NULL
            AND account_send_state IN ('UNCLAIMED','MAY_HAVE_SENT','RELEASED_UNSENT')
            AND account_send_evidence_expires_at IS NOT NULL AND isfinite(account_send_evidence_expires_at)
            AND (account_unsent_released_at IS NULL OR isfinite(account_unsent_released_at))
            AND (account_send_state <> 'UNCLAIMED' OR account_unsent_released_at IS NULL)
            AND (account_send_state <> 'RELEASED_UNSENT' OR account_unsent_released_at IS NOT NULL)
            AND (account_denial_id IS NULL OR account_send_state='MAY_HAVE_SENT'))
    );

DROP INDEX gs_capacity_evidence_charge_active;
CREATE INDEX gs_capacity_evidence_charge_active
    ON game_session_capacity_evidence_charge(tenant_id, admission_attempt_id)
    WHERE account_denial_id IS NULL AND account_send_state IS DISTINCT FROM 'RELEASED_UNSENT';
CREATE INDEX gs_capacity_evidence_charge_unclaimed_expiry
    ON game_session_capacity_evidence_charge(tenant_id, account_send_evidence_expires_at, admission_attempt_id)
    WHERE account_send_state='UNCLAIMED';

ALTER TABLE game_session_region_owner_transfer_item
    ADD COLUMN fence_prepare_ids UUID[],
    ADD COLUMN fence_prepare_seal UUID,
    ADD COLUMN fence_apply_issued BOOLEAN NOT NULL DEFAULT false;

-- [jooq ignore start]
-- PostgreSQL transaction identifiers and the matching constraint use the native schema.
ALTER TABLE game_session_region_owner_transfer_item
    ADD COLUMN fence_apply_issuance_xid xid8,
    ADD CONSTRAINT gs_region_dispatch_prepare_tuple CHECK (
        (fence_prepare_ids IS NULL AND fence_prepare_seal IS NULL AND NOT fence_apply_issued)
        OR (fence_prepare_ids IS NOT NULL AND fence_dispatch_id IS NOT NULL AND cardinality(fence_prepare_ids) BETWEEN 0 AND 16
            AND (fence_prepare_seal IS NULL OR fence_prepare_seal=ANY(fence_prepare_ids))
            AND (NOT fence_apply_issued OR fence_prepare_seal IS NOT NULL)));

CREATE FUNCTION require_gs_capacity_send_owner(
    p_tenant UUID, p_admission UUID, p_owner TEXT, p_fence BIGINT,
    p_allow_paused_skipped_settlement BOOLEAN DEFAULT false
) RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE scope RECORD; current_owner RECORD;
BEGIN
    BEGIN
        SELECT DISTINCT b.tenant_id,b.game_instance_id,b.region_id,b.region_epoch
            INTO STRICT scope
            FROM game_session_canonical_binding_region_bridge_obligation b
            WHERE b.transition_id=p_admission;
    EXCEPTION WHEN NO_DATA_FOUND OR TOO_MANY_ROWS THEN
        RAISE EXCEPTION 'Capacity send boundary requires the exact current selected owner' USING ERRCODE='23514';
    END;
    SELECT r.owner_instance_id,r.executor_fence,r.owner_service,r.paused
        INTO current_owner FROM game_session_region_runtime_status r
        WHERE r.tenant_id=scope.tenant_id AND r.game_instance_id=scope.game_instance_id
            AND r.region_id=scope.region_id AND r.region_epoch=scope.region_epoch
        FOR UPDATE;
    IF NOT FOUND OR scope.tenant_id IS DISTINCT FROM p_tenant
        OR current_owner.owner_service IS DISTINCT FROM 'game-session-service'
        OR (current_owner.paused IS DISTINCT FROM false
            AND NOT (p_allow_paused_skipped_settlement IS TRUE AND current_owner.paused IS TRUE))
        OR current_owner.owner_instance_id IS DISTINCT FROM p_owner
        OR current_owner.executor_fence IS DISTINCT FROM p_fence
        OR EXISTS (SELECT 1 FROM game_session_region_owner_transfer t
            WHERE t.tenant_id=scope.tenant_id AND t.game_instance_id=scope.game_instance_id
                AND t.region_id=scope.region_id AND (t.state='FROZEN'
                    OR (t.state='COMPLETED' AND t.old_owner_id=p_owner AND t.old_owner_fence=p_fence))) THEN
        RAISE EXCEPTION 'Capacity send boundary requires the exact current selected owner' USING ERRCODE='23514';
    END IF;
END;
$$;

CREATE FUNCTION has_gs_capacity_evidence_active_room(
    p_tenant UUID, p_records INTEGER, p_binding_bytes BIGINT, p_reserved_bytes INTEGER
) RETURNS BOOLEAN LANGUAGE plpgsql AS $$
DECLARE used_records BIGINT; record_limit BIGINT;
BEGIN
    record_limit := least(p_records,p_binding_bytes / p_reserved_bytes);
    SELECT count(*) INTO used_records FROM (
        SELECT 1 FROM game_session_capacity_evidence_charge
        WHERE tenant_id=p_tenant AND account_denial_id IS NULL
            AND account_send_state IS DISTINCT FROM 'RELEASED_UNSENT'
        LIMIT record_limit
    ) active;
    RETURN used_records < record_limit;
END;
$$;

CREATE FUNCTION require_gs_capacity_evidence_active_room(
    p_tenant UUID, p_records INTEGER, p_binding_bytes BIGINT, p_reserved_bytes INTEGER
) RETURNS VOID LANGUAGE plpgsql AS $$
BEGIN
    IF NOT has_gs_capacity_evidence_active_room(
        p_tenant,p_records,p_binding_bytes,p_reserved_bytes
    ) THEN
        RAISE EXCEPTION 'Capacity evidence budget is exhausted' USING ERRCODE='23514';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION guard_gs_capacity_evidence_charge() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE limits game_session_capacity_evidence_budget%ROWTYPE; used_records BIGINT; checked_at TIMESTAMP WITH TIME ZONE;
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed'
        OR NEW.reserved_binding_bytes IS DISTINCT FROM 1048576
        OR NEW.account_send_state IS DISTINCT FROM 'UNCLAIMED'
        OR NEW.account_unsent_released_at IS NOT NULL OR NEW.account_send_skipped_at IS NOT NULL
        OR NEW.account_send_expiry_confirmed_at IS NOT NULL
        OR NEW.account_denial_id IS NOT NULL THEN
        RAISE EXCEPTION 'Capacity evidence requires a fresh unclaimed charge and READ COMMITTED' USING ERRCODE='23514';
    END IF;
    PERFORM require_gs_capacity_send_owner(NEW.tenant_id,NEW.admission_id,NEW.selected_owner_id,NEW.selected_owner_fence,false);
    -- Lock the transition before the budget (region -> transition -> budget) so a concurrent
    -- abort cannot commit ABORTED between this PROVISIONAL check and the insert.
    PERFORM 1 FROM game_session_canonical_binding_transition
        WHERE transition_id=NEW.admission_id FOR SHARE;
    SELECT * INTO limits FROM game_session_capacity_evidence_budget
        WHERE tenant_id=NEW.tenant_id FOR UPDATE;
    IF NOT FOUND OR limits.maximum_retained_records IS NULL THEN
        RAISE EXCEPTION 'Active and retained capacity evidence budgets are required' USING ERRCODE='23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM game_session_canonical_binding_transition t
        WHERE t.transition_id=NEW.admission_id AND t.tenant_id=NEW.tenant_id
            AND t.admission_request_id=NEW.request_id
            AND t.status='PROVISIONAL' AND t.original_new_candidate_digest=NEW.candidate_digest) THEN
        RAISE EXCEPTION 'Capacity evidence source is unavailable' USING ERRCODE='23514';
    END IF;
    checked_at := clock_timestamp();
    IF NEW.account_send_evidence_expires_at IS NULL
        OR NEW.account_send_evidence_expires_at <= checked_at
        OR NEW.account_send_evidence_expires_at > checked_at + INTERVAL '15 seconds' THEN
        RAISE EXCEPTION 'Fresh capacity evidence expiry is outside its original freshness bound' USING ERRCODE='23514';
    END IF;
    PERFORM require_gs_capacity_evidence_active_room(
        NEW.tenant_id,limits.maximum_records,limits.maximum_binding_bytes,NEW.reserved_binding_bytes);
    SELECT count(*) INTO used_records FROM (
        SELECT 1 FROM game_session_capacity_evidence_charge
        WHERE tenant_id=NEW.tenant_id LIMIT limits.maximum_retained_records
    ) retained;
    IF used_records >= limits.maximum_retained_records THEN
        RAISE EXCEPTION 'Retained capacity evidence history is exhausted' USING ERRCODE='23514';
    END IF;
    IF NEW.account_send_evidence_expires_at <= clock_timestamp() THEN
        RAISE EXCEPTION 'Capacity evidence expired before its charge could be retained' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION require_gs_capacity_evidence_charge() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Capacity evidence dispatch requires READ COMMITTED' USING ERRCODE='23514';
    END IF;
    PERFORM 1 FROM game_session_capacity_evidence_budget WHERE tenant_id=NEW.tenant_id FOR UPDATE;
    IF NOT FOUND OR NOT EXISTS (
        SELECT 1 FROM game_session_capacity_evidence_charge c
        JOIN game_session_canonical_tenant_gameplay_tag t ON t.tenant_id=c.tenant_id
        WHERE c.admission_attempt_id=NEW.admission_attempt_id AND c.tenant_id=NEW.tenant_id
            AND c.request_id=NEW.request_id AND c.admission_id=NEW.admission_id
            AND NEW.transition_id=c.admission_id AND c.capacity_rearm_fence=NEW.capacity_rearm_fence
            AND c.mutation_digest=NEW.mutation_digest AND c.selected_owner_id=NEW.selected_owner_id
            AND c.selected_owner_fence=NEW.selected_owner_fence
            AND c.account_denial_id IS NULL AND t.tenant_gameplay_tag=NEW.tenant_gameplay_tag
            AND (c.account_send_state IS NULL OR c.account_send_state='MAY_HAVE_SENT')
            AND octet_length(NEW.canonical_execution)<=c.reserved_binding_bytes
            AND (convert_from(NEW.canonical_execution, 'UTF8')::jsonb)->>'candidateDigest'=c.candidate_digest
    ) THEN
        RAISE EXCEPTION 'Exact retained capacity evidence charge required' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION settle_gs_capacity_evidence_charge() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE limits game_session_capacity_evidence_budget%ROWTYPE; skipped_send BOOLEAN; claiming_send BOOLEAN;
    has_active_room BOOLEAN := true; checked_at TIMESTAMPTZ;
BEGIN
    IF TG_OP <> 'UPDATE' OR current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Capacity evidence charge history is retained' USING ERRCODE='23514';
    END IF;
    -- Only the trusted owner with a one-shot pre-invocation witness can request this CAS.
    skipped_send := OLD.account_send_state IS NOT DISTINCT FROM 'MAY_HAVE_SENT'
        AND NEW.account_send_state IS NOT DISTINCT FROM 'RELEASED_UNSENT'
        AND OLD.account_send_skipped_at IS NULL AND NEW.account_send_skipped_at IS NOT NULL
        AND NEW.account_denial_id IS NULL AND NEW.account_denial_kind IS NULL;
    IF OLD.account_denial_id IS NOT NULL OR OLD.account_send_skipped_at IS NOT NULL
        OR OLD.account_send_expiry_confirmed_at IS NOT NULL
        OR (NEW.account_send_skipped_at IS DISTINCT FROM OLD.account_send_skipped_at AND NOT skipped_send)
        OR NEW.account_unsent_released_at IS DISTINCT FROM OLD.account_unsent_released_at
        OR (to_jsonb(NEW) - 'account_send_state' - 'account_denial_id' - 'account_denial_kind' - 'account_send_skipped_at')
            IS DISTINCT FROM (to_jsonb(OLD) - 'account_send_state' - 'account_denial_id' - 'account_denial_kind' - 'account_send_skipped_at') THEN
        RAISE EXCEPTION 'Capacity evidence charge identity and settlement history are immutable' USING ERRCODE='23514';
    END IF;
    -- Once the original send window expires, the Game Session tenant budget can return a
    -- still-unclaimed slot even after its original region owner moved. No Account decision
    -- is inferred. The terminal expiry and exact SQL state exclude a first or concurrent send.
    IF OLD.account_send_state IN ('UNCLAIMED','RELEASED_UNSENT')
        AND NEW.account_send_state='RELEASED_UNSENT'
        AND (OLD.account_unsent_released_at IS NULL
            OR OLD.account_unsent_released_at < OLD.account_send_evidence_expires_at)
        AND NEW.account_denial_id IS NULL AND NEW.account_denial_kind IS NULL
        AND OLD.account_send_evidence_expires_at <= statement_timestamp() THEN
        PERFORM 1 FROM game_session_capacity_evidence_budget WHERE tenant_id=OLD.tenant_id FOR UPDATE;
        IF NOT FOUND OR EXISTS (
            SELECT 1 FROM game_session_original_new_capacity_execution
            WHERE admission_attempt_id=OLD.admission_attempt_id
        ) THEN
            RAISE EXCEPTION 'Execution custody prevents capacity evidence charge changes' USING ERRCODE='23514';
        END IF;
        -- Expiry established this release, so record it no earlier than that expiry even if the
        -- clock moved back during the budget wait; the release then stays terminal.
        IF OLD.account_send_state='UNCLAIMED' THEN
            NEW.account_unsent_released_at :=
                greatest(clock_timestamp(), OLD.account_send_evidence_expires_at);
        ELSE
            -- Keep the original early release receipt and record terminal expiry separately.
            NEW.account_send_expiry_confirmed_at :=
                greatest(clock_timestamp(), OLD.account_send_evidence_expires_at);
        END IF;
        RETURN NEW;
    END IF;
    -- Pausing denies dispatch. It does not prevent the current owner from recording its exact
    -- one-shot no-invocation witness without making a provider call.
    PERFORM require_gs_capacity_send_owner(OLD.tenant_id,OLD.admission_id,OLD.selected_owner_id,OLD.selected_owner_fence,skipped_send);
    claiming_send := OLD.account_send_state IN ('UNCLAIMED','RELEASED_UNSENT')
        AND NEW.account_send_state='MAY_HAVE_SENT';
    -- Installation and precharge both lock region -> transition -> tenant budget.
    IF skipped_send OR claiming_send THEN
        PERFORM 1 FROM game_session_canonical_binding_transition t
            WHERE t.tenant_id=OLD.tenant_id AND t.transition_id=OLD.admission_id
                AND t.admission_request_id=OLD.request_id
                AND t.status='PROVISIONAL' AND t.original_new_candidate_digest=OLD.candidate_digest
            FOR SHARE;
        IF NOT FOUND THEN
            IF skipped_send THEN
                RAISE EXCEPTION 'Skipped capacity send requires its exact original transition' USING ERRCODE='23514';
            END IF;
            RAISE EXCEPTION 'Capacity send requires still-current original evidence' USING ERRCODE='23514';
        END IF;
    END IF;
    SELECT * INTO limits FROM game_session_capacity_evidence_budget
        WHERE tenant_id=OLD.tenant_id FOR UPDATE;
    IF NOT FOUND OR EXISTS (
        SELECT 1 FROM game_session_original_new_capacity_execution
        WHERE admission_attempt_id=OLD.admission_attempt_id
    ) THEN
        RAISE EXCEPTION 'Execution custody prevents capacity evidence charge changes' USING ERRCODE='23514';
    END IF;

    IF NEW.account_denial_id IS NOT NULL
        AND NEW.account_denial_kind IN ('CAPACITY_QUOTA_EXCEEDED', 'CAPACITY_EVALUATION_EXPIRED')
        AND NEW.account_send_state IS NOT DISTINCT FROM OLD.account_send_state
        AND (OLD.account_send_state IS NULL OR OLD.account_send_state='MAY_HAVE_SENT') THEN
        -- Only the owner supplies an exact authenticated durable Account denial.
        RETURN NEW;
    END IF;
    IF NEW.account_denial_id IS NOT NULL OR NEW.account_denial_kind IS NOT NULL
        OR limits.maximum_retained_records IS NULL THEN
        RAISE EXCEPTION 'Invalid capacity evidence send transition' USING ERRCODE='23514';
    END IF;
    IF skipped_send THEN
        NEW.account_send_skipped_at := clock_timestamp();
        NEW.account_unsent_released_at :=
            coalesce(OLD.account_unsent_released_at, NEW.account_send_skipped_at);
        RETURN NEW;
    END IF;
    IF OLD.account_send_state='UNCLAIMED' AND NEW.account_send_state='RELEASED_UNSENT' THEN
        -- Winning this CAS excludes the first permission to invoke Account on this charge.
        NEW.account_unsent_released_at := clock_timestamp();
        RETURN NEW;
    END IF;
    IF claiming_send THEN
        -- A release made at or after expiry is permanent, even if the clock later steps back.
        IF OLD.account_send_state='RELEASED_UNSENT'
            AND OLD.account_unsent_released_at >= OLD.account_send_evidence_expires_at THEN
            RAISE EXCEPTION 'Capacity send requires still-current original evidence' USING ERRCODE='23514';
        END IF;
        IF OLD.account_send_state='RELEASED_UNSENT' THEN
            has_active_room := has_gs_capacity_evidence_active_room(
                OLD.tenant_id,limits.maximum_records,limits.maximum_binding_bytes,OLD.reserved_binding_bytes);
        END IF;
        -- The transition lock and active-budget check may outlast the original send window.
        checked_at := clock_timestamp();
        IF OLD.account_send_evidence_expires_at <= checked_at THEN
            NEW.account_send_state := 'RELEASED_UNSENT';
            IF OLD.account_send_state='UNCLAIMED' THEN
                -- The send window closed while authorization held the row. Persist its
                -- terminal release in the same statement so the owner cannot return a claim.
                NEW.account_unsent_released_at := checked_at;
            ELSE
                -- Preserve the earlier release and make the later expiry observation terminal.
                NEW.account_send_expiry_confirmed_at := checked_at;
            END IF;
            RETURN NEW;
        END IF;
        IF NOT has_active_room THEN
            RAISE EXCEPTION 'Capacity evidence budget is exhausted' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'Invalid capacity evidence send transition' USING ERRCODE='23514';
END;
$$;

CREATE FUNCTION guard_gs_original_capacity_abort() RETURNS TRIGGER LANGUAGE plpgsql VOLATILE AS $$
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Original capacity abort requires READ COMMITTED' USING ERRCODE='23514';
    END IF;
    -- The transition update conflicts with the precharge and send-claim FOR SHARE locks.
    -- Read committed gives this check a fresh view after that wait, without locking charges.
    IF EXISTS (
        SELECT 1 FROM game_session_capacity_evidence_charge c
        WHERE c.admission_id=OLD.transition_id AND c.tenant_id=OLD.tenant_id
          AND c.request_id=OLD.admission_request_id AND c.candidate_digest=OLD.original_new_candidate_digest
          AND c.account_send_state IS DISTINCT FROM 'RELEASED_UNSENT'
          AND c.account_denial_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM game_session_original_new_capacity_execution e
              WHERE e.admission_attempt_id=c.admission_attempt_id)
    ) THEN
        RAISE EXCEPTION 'Original capacity abort requires settlement of its capacity charge' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER gs_original_capacity_abort_guard
    AFTER UPDATE ON game_session_canonical_binding_transition
    FOR EACH ROW WHEN (
        OLD.status='PROVISIONAL' AND NEW.status='ABORTED' AND OLD.original_new_candidate_digest IS NOT NULL
    )
    EXECUTE FUNCTION guard_gs_original_capacity_abort();

CREATE FUNCTION gs_region_has_unsettled_capacity_charge(
    p_tenant UUID, p_game UUID, p_region UUID)
RETURNS BOOLEAN LANGUAGE sql VOLATILE AS $$
    SELECT EXISTS (
        SELECT 1 FROM game_session_capacity_evidence_charge c
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=c.admission_id
        WHERE b.tenant_id=p_tenant AND b.game_instance_id=p_game AND b.region_id=p_region
          AND c.account_denial_id IS NULL
          AND NOT COALESCE(c.account_send_state='RELEASED_UNSENT'
              AND (c.account_unsent_released_at >= c.account_send_evidence_expires_at
                  OR c.account_send_skipped_at IS NOT NULL
                  OR c.account_send_expiry_confirmed_at IS NOT NULL), false)
          AND NOT EXISTS (
            SELECT 1 FROM game_session_original_new_capacity_execution e
            WHERE e.admission_attempt_id=c.admission_attempt_id));
$$;

CREATE OR REPLACE FUNCTION require_gs_frozen_region_owner_transfer_insert()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE current_owner RECORD;
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Region transfer freeze requires READ COMMITTED owner fencing' USING ERRCODE='23514';
    END IF;
    IF NEW.state IS DISTINCT FROM 'FROZEN'
        OR NEW.incarnation_digest IS NOT NULL OR NEW.verification_round IS NOT NULL
        OR NEW.verification_cursor IS DISTINCT FROM -1
        OR NEW.verification_complete IS DISTINCT FROM false
        OR NEW.new_owner_id IS NOT NULL OR NEW.new_owner_fence IS NOT NULL
        OR NEW.new_lease_correlation IS NOT NULL THEN
        RAISE EXCEPTION 'Region transfer must start as a clean frozen intent' USING ERRCODE='23514';
    END IF;
    SELECT r.region_epoch,r.owner_instance_id,r.executor_fence,r.lease_token_correlation,r.owner_service,r.paused
      INTO current_owner
      FROM game_session_region_runtime_status r
     WHERE r.tenant_id=NEW.tenant_id AND r.game_instance_id=NEW.game_instance_id AND r.region_id=NEW.region_id
       FOR UPDATE;
    IF NOT FOUND OR current_owner.region_epoch IS DISTINCT FROM NEW.region_epoch
        OR current_owner.owner_instance_id IS DISTINCT FROM NEW.old_owner_id
        OR current_owner.executor_fence IS DISTINCT FROM NEW.old_owner_fence
        OR current_owner.lease_token_correlation IS DISTINCT FROM NEW.old_lease_correlation
        OR current_owner.owner_service IS DISTINCT FROM 'game-session-service'
        OR current_owner.paused IS DISTINCT FROM false THEN
        RAISE EXCEPTION 'Region transfer freeze requires the exact current owner' USING ERRCODE='23514';
    END IF;
    -- Skip a charge already held by a writer. The independent custody check below still
    -- refuses freeze while any skipped charge lacks exact terminal evidence.
    PERFORM 1 FROM game_session_capacity_evidence_budget WHERE tenant_id=NEW.tenant_id FOR UPDATE;
    WITH releasable AS MATERIALIZED (
        SELECT c.admission_attempt_id
        FROM game_session_capacity_evidence_charge c
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=c.admission_id
        WHERE b.tenant_id=NEW.tenant_id AND b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id
          AND c.account_send_state IN ('UNCLAIMED','RELEASED_UNSENT')
          AND c.account_denial_id IS NULL AND c.account_send_skipped_at IS NULL
          AND c.account_send_expiry_confirmed_at IS NULL
          AND c.account_send_evidence_expires_at <= statement_timestamp()
          AND (c.account_unsent_released_at IS NULL
               OR c.account_unsent_released_at < c.account_send_evidence_expires_at)
          AND NOT EXISTS (SELECT 1 FROM game_session_original_new_capacity_execution e
                          WHERE e.admission_attempt_id=c.admission_attempt_id)
        FOR UPDATE OF c SKIP LOCKED
    )
    UPDATE game_session_capacity_evidence_charge c SET account_send_state='RELEASED_UNSENT'
    FROM releasable WHERE c.admission_attempt_id=releasable.admission_attempt_id;
    IF gs_region_has_unsettled_capacity_charge(NEW.tenant_id,NEW.game_instance_id,NEW.region_id) THEN
        RAISE EXCEPTION 'Undispatched capacity charge blocks region transfer freeze' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION preserve_gs_region_fence_dispatch() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent game_session_region_owner_transfer%ROWTYPE;
BEGIN
    -- A first receipt follows this item's already recorded dispatch. Without one, only an
    -- earlier transfer's exact receipt for the same execution may be carried forward.
    IF NEW.fence_readback IS NOT NULL
       AND (TG_OP='INSERT' OR (OLD.fence_readback IS NULL AND OLD.fence_dispatch_id IS NULL))
       AND NOT EXISTS (SELECT 1 FROM game_session_region_owner_transfer_item i
           WHERE i.execution_digest=NEW.execution_digest AND i.transfer_id<>NEW.transfer_id
             AND i.fence_readback=NEW.fence_readback
             AND i.incarnation_digest=NEW.incarnation_digest
             AND i.before_payload_digest=NEW.before_payload_digest
             AND i.after_payload_digest=NEW.after_payload_digest) THEN
        RAISE EXCEPTION 'Region fence receipt requires a recorded dispatch or an earlier exact receipt' USING ERRCODE='23514';
    END IF;
    IF TG_OP='INSERT' THEN
        IF NEW.fence_dispatch_id IS NOT NULL THEN
            RAISE EXCEPTION 'Region fence dispatch requires a retained item' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF ROW(NEW.fence_dispatch_id,NEW.fence_dispatch_incarnation)
       IS NOT DISTINCT FROM ROW(OLD.fence_dispatch_id,OLD.fence_dispatch_incarnation) THEN
        RETURN NEW;
    END IF;
    IF OLD.fence_dispatch_id IS NOT NULL OR OLD.fence_readback IS NOT NULL
       OR NEW.fence_dispatch_id IS NULL OR NEW.fence_readback IS NOT NULL
       OR current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Region fence dispatch custody is immutable' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT parent FROM game_session_region_owner_transfer
        WHERE transfer_id=NEW.transfer_id FOR UPDATE;
    IF parent.state <> 'FROZEN'
       OR parent.incarnation_digest IS NULL
       OR parent.incarnation_digest IS DISTINCT FROM NEW.fence_dispatch_incarnation
       OR EXISTS (SELECT 1 FROM game_session_region_owner_transfer_item i
           WHERE i.execution_digest=NEW.execution_digest AND i.fence_readback IS NOT NULL) THEN
        RAISE EXCEPTION 'Region fence dispatch requires an unfenced frozen original with its exact bound incarnation' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION preserve_gs_region_dispatch_preparation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent game_session_region_owner_transfer%ROWTYPE; nonce UUID;
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.fence_prepare_ids IS NOT NULL OR NEW.fence_prepare_seal IS NOT NULL THEN
            RAISE EXCEPTION 'Preparation requires retained dispatch custody' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    -- Historical dispatches keep their unknown-effect state. Only first issuance is changed.
    IF OLD.fence_dispatch_id IS NULL AND NEW.fence_dispatch_id IS NOT NULL
       AND (NEW.fence_prepare_ids IS NULL OR cardinality(NEW.fence_prepare_ids) <> 0) THEN
        RAISE EXCEPTION 'First fence dispatch requires empty preparation custody' USING ERRCODE='23514';
    END IF;
    IF ROW(NEW.fence_prepare_ids,NEW.fence_prepare_seal)
       IS NOT DISTINCT FROM ROW(OLD.fence_prepare_ids,OLD.fence_prepare_seal) THEN
        IF NEW.fence_readback IS NOT NULL AND NEW.fence_prepare_ids IS NOT NULL
           AND NEW.fence_prepare_seal IS NULL THEN
            RAISE EXCEPTION 'Preparation must be sealed before retained effect' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed'
       OR OLD.fence_readback IS NOT NULL OR OLD.fence_prepare_seal IS NOT NULL
       OR (OLD.fence_dispatch_id IS NOT NULL AND OLD.fence_prepare_ids IS NULL)
       OR NEW.fence_prepare_ids IS NULL OR NEW.fence_dispatch_id IS NULL
       OR (cardinality(NEW.fence_prepare_ids)>0 AND array_lower(NEW.fence_prepare_ids,1)<>1)
       OR array_position(NEW.fence_prepare_ids,NULL) IS NOT NULL
       OR cardinality(NEW.fence_prepare_ids)>16
       OR (SELECT count(DISTINCT x) FROM unnest(NEW.fence_prepare_ids) x)<>cardinality(NEW.fence_prepare_ids) THEN
        RAISE EXCEPTION 'Historical or sealed dispatch cannot be rearmed' USING ERRCODE='23514';
    END IF;
    FOREACH nonce IN ARRAY NEW.fence_prepare_ids LOOP
        IF nonce='00000000-0000-0000-0000-000000000000'::uuid THEN
            RAISE EXCEPTION 'Preparation nonce must be nonzero' USING ERRCODE='23514';
        END IF;
    END LOOP;
    IF OLD.fence_prepare_ids IS NULL THEN
        IF cardinality(NEW.fence_prepare_ids)<>0 OR NEW.fence_prepare_seal IS NOT NULL THEN
            RAISE EXCEPTION 'Dispatch starts with no preparation submission' USING ERRCODE='23514';
        END IF;
    ELSIF NEW.fence_prepare_seal IS NOT NULL THEN
        IF NEW.fence_prepare_ids IS DISTINCT FROM OLD.fence_prepare_ids
           OR NOT (NEW.fence_prepare_seal=ANY(OLD.fence_prepare_ids)) THEN
            RAISE EXCEPTION 'Only an issued observed nonce can be sealed' USING ERRCODE='23514';
        END IF;
    ELSIF cardinality(NEW.fence_prepare_ids)<>cardinality(OLD.fence_prepare_ids)+1
       OR (cardinality(OLD.fence_prepare_ids)>0 AND
           NEW.fence_prepare_ids[1:cardinality(OLD.fence_prepare_ids)] IS DISTINCT FROM OLD.fence_prepare_ids) THEN
        RAISE EXCEPTION 'Preparation history is append-only and bounded' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT parent FROM game_session_region_owner_transfer
        WHERE transfer_id=NEW.transfer_id FOR UPDATE;
    IF parent.state <> 'FROZEN' OR NEW.fence_readback IS NOT NULL THEN
        RAISE EXCEPTION 'Dispatch preparation requires frozen unsettled transfer' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION preserve_gs_region_dispatch_apply() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent game_session_region_owner_transfer%ROWTYPE;
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.fence_apply_issued OR NEW.fence_apply_issuance_xid IS NOT NULL THEN
            RAISE EXCEPTION 'Apply requires acknowledged issuance' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.fence_apply_issued AND NOT NEW.fence_apply_issued THEN
        RAISE EXCEPTION 'Apply issuance cannot be reset' USING ERRCODE='23514';
    END IF;
    IF NEW.fence_apply_issuance_xid IS DISTINCT FROM OLD.fence_apply_issuance_xid THEN
        RAISE EXCEPTION 'Apply issuance transaction is SQL-owned and immutable' USING ERRCODE='23514';
    END IF;
    IF NOT OLD.fence_apply_issued AND NEW.fence_apply_issued THEN
        IF current_setting('transaction_isolation') <> 'read committed'
           OR OLD.fence_prepare_seal IS NULL OR OLD.fence_readback IS NOT NULL
           OR NEW.fence_readback IS NOT NULL
           OR ROW(NEW.fence_prepare_ids,NEW.fence_prepare_seal,NEW.fence_dispatch_id)
              IS DISTINCT FROM ROW(OLD.fence_prepare_ids,OLD.fence_prepare_seal,OLD.fence_dispatch_id) THEN
            RAISE EXCEPTION 'Apply requires exact sealed preparation' USING ERRCODE='23514';
        END IF;
        SELECT * INTO STRICT parent FROM game_session_region_owner_transfer
            WHERE transfer_id=NEW.transfer_id FOR UPDATE;
        IF parent.state <> 'FROZEN' THEN
            RAISE EXCEPTION 'Apply requires frozen transfer' USING ERRCODE='23514';
        END IF;
        -- Record the top-level transaction so savepoints cannot separate issuance from readback.
        NEW.fence_apply_issuance_xid := pg_current_xact_id();
    END IF;
    IF OLD.fence_readback IS NULL AND NEW.fence_readback IS NOT NULL
       AND NEW.fence_prepare_ids IS NOT NULL THEN
        -- Missing witnesses on earlier issued rows cannot qualify a first readback.
        IF NOT OLD.fence_apply_issued OR OLD.fence_apply_issuance_xid IS NULL
           OR OLD.fence_apply_issuance_xid = pg_current_xact_id() THEN
            RAISE EXCEPTION 'Effect retention requires previously committed apply issuance' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_gs_region_owner_transfer_item() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent game_session_region_owner_transfer%ROWTYPE;
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Region transfer item is retained' USING ERRCODE='23514';
    END IF;
    IF TG_OP='INSERT' OR NEW.fence_readback IS NOT NULL THEN
        SELECT * INTO STRICT parent FROM game_session_region_owner_transfer WHERE transfer_id=NEW.transfer_id FOR UPDATE;
    ELSE
        SELECT * INTO STRICT parent FROM game_session_region_owner_transfer WHERE transfer_id=NEW.transfer_id;
    END IF;
    IF parent.state<>'FROZEN' THEN
        RAISE EXCEPTION 'Completed transfer cannot acquire or change custody' USING ERRCODE='23514';
    END IF;
    -- Advance the parent tuple while holding its lock. A concurrent completion with an older
    -- REPEATABLE READ snapshot must fail serialization instead of completing over this child.
    IF TG_OP='INSERT' THEN
        UPDATE game_session_region_owner_transfer SET state=state
         WHERE transfer_id=NEW.transfer_id AND state='FROZEN';
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Completed transfer cannot acquire or change custody' USING ERRCODE='23514';
        END IF;
        PERFORM 1 FROM game_session_original_new_capacity_execution e
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=e.transition_id
        JOIN game_session_canonical_binding_transition t ON t.transition_id=e.transition_id
        JOIN game_session_canonical_tenant_gameplay_tag a ON a.tenant_id=e.tenant_id
        WHERE a.tenant_gameplay_tag=NEW.tenant_gameplay_tag AND a.allocation_version=NEW.allocation_version
          AND e.execution_digest=NEW.execution_digest AND e.canonical_execution=NEW.canonical_execution
          AND e.tenant_gameplay_tag=NEW.tenant_gameplay_tag AND t.original_new_candidate_digest=NEW.candidate_digest
          AND b.tenant_id=parent.tenant_id AND b.game_instance_id=parent.game_instance_id AND b.region_id=parent.region_id
          AND b.entity_workload_namespace=NEW.workload_namespace
          AND e.status IN ('INSTALL_DISPATCHED','AUTHORIZED')
        FOR SHARE OF e;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Transfer item differs from unresolved original region execution or tenant allocation' USING ERRCODE='23514';
        END IF;
    END IF;
    IF TG_OP='UPDATE' AND (
        ROW(NEW.transfer_id,NEW.target_ordinal,NEW.execution_digest,NEW.canonical_execution,NEW.candidate_digest,
            NEW.tenant_gameplay_tag,NEW.workload_namespace,NEW.allocation_version)
        IS DISTINCT FROM ROW(OLD.transfer_id,OLD.target_ordinal,OLD.execution_digest,OLD.canonical_execution,OLD.candidate_digest,
            OLD.tenant_gameplay_tag,OLD.workload_namespace,OLD.allocation_version)
        OR (OLD.fence_readback IS NOT NULL AND ROW(NEW.fence_readback,NEW.incarnation_digest,NEW.before_payload_digest,NEW.after_payload_digest)
            IS DISTINCT FROM ROW(OLD.fence_readback,OLD.incarnation_digest,OLD.before_payload_digest,OLD.after_payload_digest))
        OR (OLD.verified_round IS NOT NULL AND NEW.verified_round IS DISTINCT FROM OLD.verified_round)) THEN
        RAISE EXCEPTION 'Transfer original and retained fence receipt are immutable' USING ERRCODE='23514';
    END IF;
    -- Enrollment and receipt writes share the frozen parent lock with dispatch issuance
    -- and completion. Only one transfer for the region can be frozen at a time.
    IF NEW.fence_readback IS NOT NULL THEN
        IF parent.incarnation_digest IS NULL
           OR NEW.incarnation_digest IS DISTINCT FROM parent.incarnation_digest THEN
            RAISE EXCEPTION 'Transfer receipt differs from the bound parent incarnation' USING ERRCODE='23514';
        END IF;
        IF EXISTS (
            SELECT 1 FROM game_session_region_owner_transfer_item dispatched
            WHERE dispatched.execution_digest=NEW.execution_digest AND dispatched.fence_dispatch_id IS NOT NULL
              AND dispatched.fence_dispatch_incarnation IS DISTINCT FROM NEW.incarnation_digest
        ) THEN
            RAISE EXCEPTION 'Transfer receipt differs from the retained dispatch incarnation' USING ERRCODE='23514';
        END IF;
    END IF;
    IF NEW.verified_round IS NOT NULL AND NEW.verified_round IS DISTINCT FROM parent.verification_round THEN
        RAISE EXCEPTION 'Transfer verification round differs from current intent' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_gs_region_owner_transfer() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Region owner transfer custody is retained' USING ERRCODE='23514';
    END IF;
    IF ROW(NEW.transfer_id,NEW.tenant_id,NEW.game_instance_id,NEW.region_id,NEW.region_epoch,
        NEW.old_owner_id,NEW.old_owner_fence,NEW.old_lease_correlation,NEW.source_digest,NEW.intent_digest)
       IS DISTINCT FROM ROW(OLD.transfer_id,OLD.tenant_id,OLD.game_instance_id,OLD.region_id,OLD.region_epoch,
        OLD.old_owner_id,OLD.old_owner_fence,OLD.old_lease_correlation,OLD.source_digest,OLD.intent_digest)
       OR (OLD.state='COMPLETED' AND NEW IS DISTINCT FROM OLD)
       OR (OLD.incarnation_digest IS NOT NULL AND NEW.incarnation_digest IS DISTINCT FROM OLD.incarnation_digest)
       OR (OLD.verification_round IS NOT NULL AND NEW.verification_round IS DISTINCT FROM OLD.verification_round)
       OR NEW.verification_cursor<OLD.verification_cursor
       OR (OLD.verification_complete AND NOT NEW.verification_complete) THEN
        RAISE EXCEPTION 'Region transfer source and completed custody are immutable' USING ERRCODE='23514';
    END IF;
    IF NEW.state='COMPLETED' AND OLD.state='FROZEN' THEN
        IF current_setting('transaction_isolation') <> 'read committed' THEN
            RAISE EXCEPTION 'Region transfer completion requires READ COMMITTED' USING ERRCODE='23514';
        END IF;
        -- Enrollment also locks the parent. Take that lock before checking the complete
        -- item census, so the subsequent reads include enrollment that committed first.
        PERFORM 1 FROM game_session_region_owner_transfer
            WHERE transfer_id=NEW.transfer_id FOR UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Region transfer completion parent is unavailable' USING ERRCODE='23514';
        END IF;
    END IF;
    IF NEW.state='COMPLETED' AND OLD.state='FROZEN'
       AND EXISTS (SELECT 1 FROM game_session_region_owner_transfer_item i WHERE i.transfer_id=NEW.transfer_id) THEN
        IF NEW.verification_complete IS DISTINCT FROM true
           OR NEW.incarnation_digest IS NULL OR NEW.verification_round IS NULL THEN
            RAISE EXCEPTION 'Captured region transfer requires complete current verification' USING ERRCODE='23514';
        END IF;
        IF EXISTS (
            SELECT 1 FROM game_session_region_owner_transfer_item i
            LEFT JOIN game_session_original_new_capacity_execution e
              ON e.execution_digest=i.execution_digest
            LEFT JOIN game_session_canonical_binding_transition t
              ON t.transition_id=e.transition_id
            LEFT JOIN game_session_canonical_binding_region_bridge_obligation b
              ON b.transition_id=e.transition_id AND b.tenant_id=NEW.tenant_id
             AND b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id
            LEFT JOIN game_session_canonical_tenant_gameplay_tag a
              ON a.tenant_id=e.tenant_id
            WHERE i.transfer_id=NEW.transfer_id AND (
                e.execution_digest IS NULL
                OR i.canonical_execution IS DISTINCT FROM e.canonical_execution
                OR i.candidate_digest IS DISTINCT FROM t.original_new_candidate_digest
                OR i.tenant_gameplay_tag IS DISTINCT FROM e.tenant_gameplay_tag
                OR i.tenant_gameplay_tag IS DISTINCT FROM a.tenant_gameplay_tag
                OR i.allocation_version IS DISTINCT FROM a.allocation_version
                OR b.transition_id IS NULL
                OR i.workload_namespace IS DISTINCT FROM b.entity_workload_namespace
                OR i.fence_readback IS NULL
                OR i.incarnation_digest IS DISTINCT FROM NEW.incarnation_digest
                OR EXISTS (
                    SELECT 1 FROM game_session_region_owner_transfer_item dispatched
                    WHERE dispatched.execution_digest=i.execution_digest AND dispatched.fence_dispatch_id IS NOT NULL
                      AND dispatched.fence_dispatch_incarnation IS DISTINCT FROM i.incarnation_digest
                )
                OR i.before_payload_digest IS NULL
                OR i.after_payload_digest IS NULL
                OR i.verified_round IS DISTINCT FROM NEW.verification_round)) THEN
            RAISE EXCEPTION 'Captured region transfer item lacks its full exact current receipt' USING ERRCODE='23514';
        END IF;
    END IF;
    IF NEW.state='COMPLETED' AND EXISTS (
        SELECT 1 FROM game_session_original_new_capacity_execution e
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=e.transition_id
        WHERE b.tenant_id=NEW.tenant_id AND b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id
          AND e.status IN ('INSTALL_DISPATCHED','AUTHORIZED') AND NOT EXISTS (
            SELECT 1 FROM game_session_region_owner_transfer_item i
            WHERE i.transfer_id=NEW.transfer_id AND i.execution_digest=e.execution_digest
              AND i.canonical_execution=e.canonical_execution AND i.fence_readback IS NOT NULL
              AND i.incarnation_digest=NEW.incarnation_digest AND i.verified_round=NEW.verification_round
              AND NEW.verification_complete)) THEN
        RAISE EXCEPTION 'Unresolved original lacks complete current transfer custody' USING ERRCODE='23514';
    END IF;
    -- A charge without an execution is settled only under its selected owner, so keep that
    -- owner current until Account's exact denial is retained.
    IF NEW.state='COMPLETED'
        AND gs_region_has_unsettled_capacity_charge(NEW.tenant_id,NEW.game_instance_id,NEW.region_id) THEN
        RAISE EXCEPTION 'Unsettled capacity charge blocks region transfer completion' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION require_gs_region_owner_transfer_custody() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF ROW(NEW.executor_fence,NEW.owner_instance_id,NEW.lease_token_correlation,NEW.owner_service)
       IS NOT DISTINCT FROM ROW(OLD.executor_fence,OLD.owner_instance_id,OLD.lease_token_correlation,OLD.owner_service) THEN RETURN NEW; END IF;
    IF NEW.executor_fence <= OLD.executor_fence THEN
        RAISE EXCEPTION 'Region owner replacement requires an advancing executor fence' USING ERRCODE='23514';
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Region owner replacement requires READ COMMITTED owner fencing' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM game_session_region_owner_transfer t WHERE t.tenant_id=OLD.tenant_id
        AND t.game_instance_id=OLD.game_instance_id AND t.region_id=OLD.region_id AND t.state='FROZEN') THEN
        RAISE EXCEPTION 'Region transfer must complete with owner installation' USING ERRCODE='23514';
    END IF;
    -- Ordinary replacement may move a provably unsent charge. A possible send without an
    -- execution is not in the transfer inventory and needs the original owner to settle it.
    IF EXISTS (SELECT 1 FROM game_session_capacity_evidence_charge c
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=c.admission_id
        WHERE b.tenant_id=OLD.tenant_id AND b.game_instance_id=OLD.game_instance_id AND b.region_id=OLD.region_id
          AND c.account_denial_id IS NULL
          AND (c.account_send_state IS NULL OR c.account_send_state='MAY_HAVE_SENT')
          AND NOT EXISTS (SELECT 1 FROM game_session_original_new_capacity_execution e
              WHERE e.admission_attempt_id=c.admission_attempt_id)) THEN
        RAISE EXCEPTION 'Unsettled Account send prevents region owner replacement' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM game_session_original_new_capacity_execution e
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=e.transition_id
        WHERE b.tenant_id=OLD.tenant_id AND b.game_instance_id=OLD.game_instance_id AND b.region_id=OLD.region_id
          AND e.status IN ('INSTALL_DISPATCHED','AUTHORIZED')) AND NOT EXISTS (
        SELECT 1 FROM game_session_region_owner_transfer t WHERE t.tenant_id=OLD.tenant_id
          AND t.game_instance_id=OLD.game_instance_id AND t.region_id=OLD.region_id
          AND t.region_epoch=OLD.region_epoch AND t.old_owner_id=OLD.owner_instance_id AND t.old_owner_fence=OLD.executor_fence
          AND t.old_lease_correlation=OLD.lease_token_correlation AND t.state='COMPLETED'
          AND t.new_owner_id=NEW.owner_instance_id AND t.new_owner_fence=NEW.executor_fence
          AND t.new_lease_correlation=NEW.lease_token_correlation AND t.verification_complete
          AND OLD.owner_service='game-session-service' AND NEW.owner_service='game-session-service') THEN
        RAISE EXCEPTION 'Region owner replacement lacks exact transfer custody' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION require_gs_region_dispatch_active_predecessor() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- The canonical writer already holds the region and transfer locks before updating the item.
    -- A direct item writer must not wait back on the region while holding the item row.
    PERFORM 1
      FROM game_session_region_owner_transfer t
      JOIN game_session_region_runtime_status r
        ON (r.tenant_id,r.game_instance_id,r.region_id) = (t.tenant_id,t.game_instance_id,t.region_id)
     WHERE t.transfer_id=NEW.transfer_id AND t.state='FROZEN'
       AND r.region_epoch=t.region_epoch
       AND r.owner_instance_id=t.old_owner_id AND r.executor_fence=t.old_owner_fence
       AND r.lease_token_correlation=t.old_lease_correlation
       AND r.owner_service='game-session-service' AND NOT r.paused
     FOR SHARE OF r NOWAIT;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Region fence custody requires the exact unpaused predecessor'
            USING ERRCODE='23514', CONSTRAINT='gs_region_dispatch_active_predecessor';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER gs_region_dispatch_prepare_guard BEFORE INSERT OR UPDATE
    ON game_session_region_owner_transfer_item
    FOR EACH ROW EXECUTE FUNCTION preserve_gs_region_dispatch_preparation();

CREATE TRIGGER gs_region_dispatch_apply_guard BEFORE INSERT OR UPDATE
    ON game_session_region_owner_transfer_item
    FOR EACH ROW EXECUTE FUNCTION preserve_gs_region_dispatch_apply();

CREATE TRIGGER gs_region_active_predecessor_guard
    BEFORE UPDATE ON game_session_region_owner_transfer_item
    FOR EACH ROW WHEN (
        (OLD.fence_dispatch_id IS NULL AND NEW.fence_dispatch_id IS NOT NULL)
        OR NEW.fence_prepare_ids IS DISTINCT FROM OLD.fence_prepare_ids
        OR NEW.fence_prepare_seal IS DISTINCT FROM OLD.fence_prepare_seal
        OR (NOT OLD.fence_apply_issued AND NEW.fence_apply_issued)
    )
    EXECUTE FUNCTION require_gs_region_dispatch_active_predecessor();

-- Preserve an independently persisted exact PRESENT receipt across pending member repair.
-- The receipt must be newer than the frozen inventory snapshot and no later than repair completion.
-- Preserve an exact completed per-binding region bridge as abort source evidence.
-- The ACK remains unresolved cleanup input; it is not a cleanup or admission claim.
CREATE OR REPLACE FUNCTION require_first_new_abort_source_complete()
RETURNS trigger
LANGUAGE plpgsql
SET join_collapse_limit = 1
AS $$
DECLARE
    affected_transition_id uuid;
    initial_abort_transition boolean := false;
BEGIN
    IF TG_OP = 'DELETE' THEN affected_transition_id := OLD.transition_id;
    ELSE affected_transition_id := NEW.transition_id;
    END IF;
    IF TG_TABLE_NAME = 'game_session_canonical_binding_transition'
       AND TG_OP = 'UPDATE' THEN
        IF OLD.status = 'PROVISIONAL' AND NEW.status = 'ABORTED' THEN
            initial_abort_transition := true;
        END IF;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM game_session_canonical_binding_transition
        WHERE transition_id = affected_transition_id AND status = 'ABORTED'
          AND admission_orphan_cleanup_id IS NOT NULL) THEN
        RETURN NULL;
    END IF;
    IF NOT EXISTS (
        SELECT 1
          FROM game_session_canonical_binding_transition transition
          JOIN game_session_canonical_gameplay_binding_inventory candidate
            ON candidate.binding_ref = transition.candidate_binding_ref
          JOIN game_session_canonical_issuer_partition_reservation reservation
            ON reservation.reservation_id = transition.issuer_reservation_id
          JOIN game_session_canonical_binding_account_index_obligation account_obligation
            ON account_obligation.transition_id = transition.transition_id
           AND account_obligation.obligation_ordinal = 0
          JOIN game_session_canonical_binding_issuer_index_obligation issuer_obligation
            ON issuer_obligation.transition_id = transition.transition_id
           AND issuer_obligation.binding_ref = transition.candidate_binding_ref
          JOIN game_session_canonical_binding_region_bridge_obligation region_obligation
            ON region_obligation.transition_id = transition.transition_id
         WHERE transition.transition_id = affected_transition_id
           AND transition.status = 'ABORTED'
           AND transition.admission_lease_id IS NOT NULL
           AND transition.admission_lease_kind = 'NEW_BINDING'
           AND transition.admission_lease_evidence IS NOT NULL
           AND transition.admission_lease_digest IS NOT NULL
           AND transition.expected_prior_binding_ref IS NULL
           AND transition.expected_prior_binding_generation IS NULL
           AND transition.admission_orphan_cleanup_id IS NOT NULL
           AND transition.admission_orphan_cleanup_id <>
               '00000000-0000-0000-0000-000000000000'::uuid
           AND transition.inventory_revision = candidate.inventory_revision
           AND transition.inventory_revision = reservation.inventory_revision
           AND transition.inventory_revision = account_obligation.inventory_revision
           AND transition.inventory_revision = issuer_obligation.inventory_revision
           AND transition.inventory_revision = region_obligation.inventory_revision
           AND transition.candidate_binding_ref = candidate.binding_ref
           AND transition.candidate_binding_generation = candidate.binding_generation
           AND transition.candidate_account_index_fence = candidate.account_index_fence
           AND transition.issuer_reservation_id = candidate.issuer_reservation_id
           AND transition.tenant_id = candidate.tenant_id
           AND transition.playable_state_namespace_id = candidate.playable_state_namespace_id
           AND transition.character_id = candidate.character_id
           AND candidate.lifecycle = 'TERMINAL_UNRESOLVED'
           AND reservation.lifecycle IN ('RELEASE_PENDING', 'RELEASED')
           AND reservation.transition_id = transition.transition_id
           AND reservation.binding_ref = candidate.binding_ref
           AND reservation.binding_generation = candidate.binding_generation
           AND reservation.reservation_fence IS NOT NULL
           AND reservation.account_id = candidate.account_id
           AND reservation.tenant_id = candidate.tenant_id
           AND reservation.playable_state_namespace_id = candidate.playable_state_namespace_id
           AND reservation.character_id = candidate.character_id
           AND reservation.game_instance_id = candidate.game_instance_id
           AND reservation.runtime_game_instance_id = candidate.runtime_game_instance_id
           AND reservation.session_id = candidate.session_id
           AND reservation.region_id = candidate.region_id
           AND reservation.region_epoch = candidate.region_epoch
           AND reservation.issuer_id = candidate.issuer_id
           AND reservation.issuer_auth_generation = candidate.issuer_auth_generation
           AND reservation.issuer_index_layout_version = candidate.issuer_index_layout_version
           AND reservation.issuer_index_partition_count = candidate.issuer_index_partition_count
           AND reservation.issuer_index_partition_capacity = candidate.issuer_index_partition_capacity
           AND account_obligation.binding_ref = candidate.binding_ref
           AND account_obligation.account_id = candidate.account_id
           AND account_obligation.tenant_id = candidate.tenant_id
           AND account_obligation.action = 'ADD_OR_RETAIN'
           AND account_obligation.binding_generation = candidate.binding_generation
           AND account_obligation.expected_prior_generation IS NULL
           AND account_obligation.account_index_fence = candidate.account_index_fence
           AND account_obligation.execution_phase = 'BEFORE_FINAL_CAS'
           AND (
               (account_obligation.status = 'REQUIRED' AND candidate.account_index_state = 'REPAIR_REQUIRED')
               OR (account_obligation.status = 'ACKNOWLEDGED'
                   AND candidate.account_index_state = 'ACKNOWLEDGED'
                   AND account_obligation.projection_state = 'PRESENT_AWAITING_COVERAGE'
                   AND EXISTS (
                       SELECT 1 FROM game_session_canonical_account_member_repair_operation repair
                      WHERE repair.transition_id = transition.transition_id
                        AND repair.obligation_ordinal = 0
                        AND repair.status = 'ACKNOWLEDGED'
                        AND repair.binding_ref = candidate.binding_ref
                        AND repair.account_id = candidate.account_id
                        AND repair.tenant_id = candidate.tenant_id
                        AND repair.binding_generation = candidate.binding_generation
                        AND repair.account_index_fence = candidate.account_index_fence
                        AND repair.original_action = 'ADD_OR_RETAIN'
                        AND repair.original_expected_prior_generation IS NULL
                        AND repair.original_execution_phase = 'BEFORE_FINAL_CAS'
                        AND repair.original_status = 'REQUIRED'
                        AND repair.desired_action = 'ADD_OR_RETAIN'
                        AND repair.account_control_state = 'NO_ACTIVE_ACCOUNT_WIDE_FLOW'
                        AND (
                            NOT initial_abort_transition
                            OR EXISTS (
                                SELECT 1
                                  FROM game_session_canonical_account_coverage_control control
                                 WHERE control.account_id = repair.account_id
                                   AND control.state = 'NO_ACTIVE_ACCOUNT_WIDE_FLOW'
                                   AND control.last_operation_fence = repair.account_control_epoch))
                        AND repair.coverage_generation > repair.inventory_snapshot_revision
                        AND repair.completed_inventory_revision > repair.inventory_snapshot_revision
                        AND repair.completed_inventory_revision < transition.inventory_revision
                        AND repair.readback_state = 'PRESENT'
                        AND repair.readback_member = repair.member
                        AND repair.member = account_obligation.projection_member
                        AND repair.member = 'accountIndexMember/v1:'
                            || rtrim(translate(replace(encode(candidate.binding_ref, 'base64'), E'\n', ''), '+/', '-_'), '=')
                            || ':' || candidate.binding_generation::text || ':' || candidate.account_index_fence::text
                        AND ((repair.original_projection_state = 'REQUIRED'
                              AND account_obligation.projection_inventory_revision > repair.inventory_snapshot_revision
                              AND account_obligation.projection_inventory_revision <= repair.completed_inventory_revision)
                            OR (repair.original_projection_state = 'PRESENT_AWAITING_COVERAGE'
                                AND repair.original_projection_member = repair.member
                                AND account_obligation.projection_inventory_revision = repair.original_projection_inventory_revision))
                   ))
           )
           AND (SELECT count(*)
                  FROM game_session_canonical_binding_account_index_obligation extra_account
                 WHERE extra_account.transition_id = transition.transition_id) = 1
           AND issuer_obligation.reservation_id = reservation.reservation_id
           AND issuer_obligation.binding_ref = candidate.binding_ref
           AND issuer_obligation.binding_generation = candidate.binding_generation
           AND (
               (issuer_obligation.status = 'REQUIRED'
                   AND issuer_obligation.local_release_operation_id IS NULL
                   AND reservation.lifecycle = 'RELEASE_PENDING'
                   AND NOT EXISTS (
                       SELECT 1 FROM game_session_canonical_issuer_binding_local_release_operation pending_release
                        WHERE pending_release.transition_id = transition.transition_id
                          AND pending_release.status <> 'PENDING_PHYSICAL_PROOF'))
               OR (issuer_obligation.status = 'RELEASED'
                   AND issuer_obligation.local_release_operation_id IS NOT NULL
                   AND reservation.lifecycle = 'RELEASED'
                   AND EXISTS (
                       SELECT 1 FROM game_session_canonical_issuer_binding_local_release_operation released
                        WHERE released.operation_id = issuer_obligation.local_release_operation_id
                          AND released.transition_id = transition.transition_id
                          AND released.orphan_cleanup_id = transition.admission_orphan_cleanup_id
                          AND released.reservation_id = reservation.reservation_id
                          AND released.binding_ref = candidate.binding_ref
                          AND released.binding_generation = candidate.binding_generation
                          AND released.status = 'RELEASED'
                          AND released.source_inventory_revision < transition.inventory_revision
                          AND released.completion_inventory_revision = transition.inventory_revision
                          AND released.physical_readback_field_set_bytes IS NOT NULL
                          AND released.physical_readback_field_set_digest ~ '^sha256:[0-9a-f]{64}$'
                          AND released.released_member_value_bytes IS NOT NULL
                          AND released.released_member_value_digest ~ '^sha256:[0-9a-f]{64}$'))
           )
           AND (SELECT count(*)
                  FROM game_session_canonical_binding_issuer_index_obligation extra_issuer
                 WHERE extra_issuer.transition_id = transition.transition_id) = 1
           AND region_obligation.binding_ref = candidate.binding_ref
           AND region_obligation.binding_generation = candidate.binding_generation
           AND region_obligation.account_id = candidate.account_id
           AND region_obligation.tenant_id = candidate.tenant_id
           AND region_obligation.game_instance_id = candidate.game_instance_id
           AND region_obligation.runtime_game_instance_id = candidate.runtime_game_instance_id
           AND region_obligation.session_id = candidate.session_id
           AND region_obligation.region_id = candidate.region_id
           AND region_obligation.region_epoch = candidate.region_epoch
           AND (
               region_obligation.status = 'REQUIRED'
               OR (region_obligation.status = 'ACKNOWLEDGED'
                   AND region_obligation.bridge_operation_id IS NOT NULL
                   AND region_obligation.bridge_preimage_state = 'ABSENT'
                   AND region_obligation.runtime_entity_id > 0
                   AND region_obligation.entity_projection_generation > 0
                   AND region_obligation.entity_projection_fence > 0
                   AND region_obligation.entity_workload_namespace IS NOT NULL
                   AND region_obligation.entity_workload_namespace <> ''
                   AND region_obligation.entity_workload_namespace =
                       btrim(region_obligation.entity_workload_namespace)
                   AND region_obligation.entity_workload_namespace !~ '[[:cntrl:]]'
                   AND "${flyway:defaultSchema}".gs_original_actor_origin_valid(
                       region_obligation.assignment_uuid,
                       region_obligation.assignment_intent_digest,
                       region_obligation.entity_created_origin)
                   AND "${flyway:defaultSchema}".gs_region_bridge_original_preparation_matches(region_obligation)
                   AND region_obligation.entity_reference_digest ~ '^[0-9a-f]{64}$'
                   AND region_obligation.world_source_digest ~ '^[0-9a-f]{64}$'
                   AND region_obligation.canonical_region_id IS NOT NULL
                   AND region_obligation.canonical_region_id <>
                       '00000000-0000-0000-0000-000000000000'::uuid
                   AND region_obligation.world_lifecycle_epoch > 0
                   AND region_obligation.world_lifecycle_row_version >= 0
                   AND region_obligation.world_capture_id IS NOT NULL
                   AND region_obligation.world_capture_id <>
                       '00000000-0000-0000-0000-000000000000'::uuid
                   AND region_obligation.world_graph_sha256 ~ '^[0-9a-f]{64}$'
                   AND region_obligation.world_preparation_input_digest ~ '^sha256:[0-9a-f]{64}$'
                   AND region_obligation.executor_fence > 0
                   AND region_obligation.lease_token_correlation ~ '^[0-9a-f]{64}$'
                   AND region_obligation.redis_readback_digest ~ '^[0-9a-f]{64}$'
                   AND region_obligation.acknowledged_at IS NOT NULL)
           )
           AND NOT EXISTS (
               SELECT 1
                 FROM game_session_canonical_gameplay_binding_inventory active
                WHERE active.tenant_id = candidate.tenant_id
                  AND active.playable_state_namespace_id = candidate.playable_state_namespace_id
                  AND active.character_id = candidate.character_id
                  AND active.lifecycle = 'ACTIVE')
    ) THEN
        RAISE EXCEPTION 'First-NEW Account abort requires its exact retained candidate, reservation, and unresolved obligations'
            USING ERRCODE = '23514',
                  CONSTRAINT = 'gs_first_new_abort_source_incomplete';
    END IF;
    RETURN NULL;
END;
$$;
-- [jooq ignore stop]

-- Seal the completed postimage once with the canonical Flyway installer marker.
-- This follows the final routine replacement so the epoch hashes the exact migration result.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION gs_runtime_family_catalog_installers()
RETURNS TABLE (version TEXT, script TEXT)
LANGUAGE SQL IMMUTABLE SET search_path = pg_catalog AS $$
    VALUES
        ('1057','V1057__game_session_owner_runtime_family_catalog.sql'),
        ('1058','V1058__game_session_catalog_view_options.sql'),
        ('1059','V1059__private_lifecycle_preparation_after_catalog_allocation.sql'),
        ('1060','V1060__private_catalog_lifecycle_revisions.sql'),
        ('1061','V1061__private_fresh_runtime_identity_allocation.sql'),
        ('1062','V1062__private_preparation_source_protection.sql'),
        ('1063','V1063__original_new_tenant_capacity_execution.sql'),
        ('1065','V1065__original_new_capacity_owner_transfer_fencing.sql'),
        ('1065.0.13','V1065.0.13__qualify_capacity_send_and_region_transfer_custody.sql');
$$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
