ALTER TABLE game_session_capacity_evidence_charge
    ADD COLUMN account_send_skipped_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN account_send_expiry_confirmed_at TIMESTAMP WITH TIME ZONE;

-- [jooq ignore start]
ALTER TABLE game_session_region_owner_transfer_item
    ADD COLUMN fence_apply_issuance_xid xid8;

CREATE OR REPLACE FUNCTION preserve_gs_region_dispatch_apply() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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

-- Every execution requires its own exact charge on insert, and retained charges cannot
-- be deleted. Do not rescan the whole tenant while holding the budget on each precharge.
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
    PERFORM require_gs_capacity_send_owner(NEW.tenant_id,NEW.admission_id,NEW.selected_owner_id,NEW.selected_owner_fence);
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
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION settle_gs_capacity_evidence_charge() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE limits game_session_capacity_evidence_budget%ROWTYPE; skipped_send BOOLEAN; claiming_send BOOLEAN; checked_at TIMESTAMPTZ;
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
    PERFORM require_gs_capacity_send_owner(OLD.tenant_id,OLD.admission_id,OLD.selected_owner_id,OLD.selected_owner_fence);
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
            PERFORM require_gs_capacity_evidence_active_room(
                OLD.tenant_id,limits.maximum_records,limits.maximum_binding_bytes,OLD.reserved_binding_bytes);
        END IF;
        -- The transition lock and active-budget check may outlast the original send window.
        checked_at := clock_timestamp();
        IF OLD.account_send_evidence_expires_at <= checked_at THEN
            IF OLD.account_send_state='UNCLAIMED' THEN
                -- The send window closed while authorization held the row. Persist its
                -- terminal release in the same statement so the owner cannot return a claim.
                NEW.account_send_state := 'RELEASED_UNSENT';
                NEW.account_unsent_released_at := checked_at;
                RETURN NEW;
            END IF;
            RAISE EXCEPTION 'Capacity send requires still-current original evidence' USING ERRCODE='23514';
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
          AND (c.account_send_state IS NULL OR c.account_send_state='MAY_HAVE_SENT')
          AND c.account_denial_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM game_session_original_new_capacity_execution e
              WHERE e.admission_attempt_id=c.admission_attempt_id)
    ) THEN
        RAISE EXCEPTION 'Original capacity abort requires settlement of its possible send' USING ERRCODE='23514';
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

-- Transfer completion consumes durable terminal evidence, even if its clock differs
-- from the clock at the earlier freeze. A local skipped send is terminal immediately.
CREATE OR REPLACE FUNCTION gs_region_has_unsettled_capacity_charge(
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
    -- Use the same region -> tenant budget -> charge order as initial send authorization.
    -- The CAS trigger verifies the same statement's expiry and records terminal release.
    PERFORM 1 FROM game_session_capacity_evidence_budget WHERE tenant_id=NEW.tenant_id FOR UPDATE;
    UPDATE game_session_capacity_evidence_charge c SET account_send_state='RELEASED_UNSENT'
     FROM game_session_canonical_binding_region_bridge_obligation b
     WHERE b.transition_id=c.admission_id AND b.tenant_id=NEW.tenant_id
       AND b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id
       AND c.account_send_state IN ('UNCLAIMED','RELEASED_UNSENT')
       AND c.account_denial_id IS NULL AND c.account_send_skipped_at IS NULL
       AND c.account_send_expiry_confirmed_at IS NULL
       AND c.account_send_evidence_expires_at <= statement_timestamp()
       AND (c.account_unsent_released_at IS NULL
           OR c.account_unsent_released_at < c.account_send_evidence_expires_at)
       AND NOT EXISTS (SELECT 1 FROM game_session_original_new_capacity_execution e
                      WHERE e.admission_attempt_id=c.admission_attempt_id);
    IF gs_region_has_unsettled_capacity_charge(NEW.tenant_id,NEW.game_instance_id,NEW.region_id) THEN
        RAISE EXCEPTION 'Undispatched capacity charge blocks region transfer freeze' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

-- Runtime-family catalog registration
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
        ('1065.0.13','V1065.0.13__repair_frozen_required_member_projection.sql'),
        ('1065.0.14','V1065.0.14__seal_transfer_dispatch_preparation.sql'),
        ('1065.0.15','V1065.0.15__require_exact_region_transfer_successor.sql'),
        ('1065.0.17','V1065.0.17__retain_capacity_send_boundary.sql'),
        ('1065.0.18','V1065.0.18__require_exact_region_transfer_receipt_custody.sql'),
        ('1065.0.19','V1065.0.19__bind_region_transfer_workload_namespace.sql'),
        ('1065.0.20','V1065.0.20__combine_typed_capacity_denial_and_send_custody.sql'),
        ('1065.0.21','V1065.0.21__bind_capacity_evidence_charge_request.sql'),
        ('1065.0.22','V1065.0.22__serialize_capacity_send_and_owner_replacement.sql'),
        ('1065.0.23','V1065.0.23__check_capacity_send_expiry_at_use.sql');
$$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
