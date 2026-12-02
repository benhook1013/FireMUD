-- [jooq ignore start]
CREATE OR REPLACE FUNCTION settle_gs_capacity_evidence_charge() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE limits game_session_capacity_evidence_budget%ROWTYPE;
BEGIN
    IF TG_OP <> 'UPDATE' OR current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Capacity evidence charge history is retained' USING ERRCODE='23514';
    END IF;
    IF OLD.account_denial_id IS NOT NULL
        OR NEW.account_unsent_released_at IS DISTINCT FROM OLD.account_unsent_released_at
        OR (to_jsonb(NEW) - 'account_send_state' - 'account_denial_id' - 'account_denial_kind')
            IS DISTINCT FROM (to_jsonb(OLD) - 'account_send_state' - 'account_denial_id' - 'account_denial_kind') THEN
        RAISE EXCEPTION 'Capacity evidence charge identity and settlement history are immutable' USING ERRCODE='23514';
    END IF;
    -- Once the original send window expires, the Game Session tenant budget can return a
    -- still-unclaimed slot even after its original region owner moved. No Account decision
    -- is inferred. The terminal expiry and exact SQL state exclude a first or concurrent send.
    IF OLD.account_send_state='UNCLAIMED' AND NEW.account_send_state='RELEASED_UNSENT'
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
        NEW.account_unsent_released_at :=
            greatest(clock_timestamp(), OLD.account_send_evidence_expires_at);
        RETURN NEW;
    END IF;
    PERFORM require_gs_capacity_send_owner(OLD.tenant_id,OLD.admission_id,OLD.selected_owner_id,OLD.selected_owner_fence);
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
    IF OLD.account_send_state='UNCLAIMED' AND NEW.account_send_state='RELEASED_UNSENT' THEN
        -- Winning this CAS excludes the first permission to invoke Account on this charge.
        NEW.account_unsent_released_at := clock_timestamp();
        RETURN NEW;
    END IF;
    IF OLD.account_send_state IN ('UNCLAIMED','RELEASED_UNSENT') AND NEW.account_send_state='MAY_HAVE_SENT' THEN
        -- A release made at or after expiry is permanent, even if the clock later steps back.
        IF OLD.account_send_evidence_expires_at <= clock_timestamp()
            OR (OLD.account_send_state='RELEASED_UNSENT'
                AND OLD.account_unsent_released_at >= OLD.account_send_evidence_expires_at)
            OR NOT EXISTS (SELECT 1 FROM game_session_canonical_binding_transition t
            WHERE t.tenant_id=OLD.tenant_id AND t.transition_id=OLD.admission_id
                AND t.admission_request_id=OLD.request_id
                AND t.status='PROVISIONAL' AND t.original_new_candidate_digest=OLD.candidate_digest
            FOR SHARE) THEN
            RAISE EXCEPTION 'Capacity send requires still-current original evidence' USING ERRCODE='23514';
        END IF;
        IF OLD.account_send_state='RELEASED_UNSENT' THEN
            PERFORM require_gs_capacity_evidence_active_room(
                OLD.tenant_id,limits.maximum_records,limits.maximum_binding_bytes,OLD.reserved_binding_bytes);
        END IF;
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'Invalid capacity evidence send transition' USING ERRCODE='23514';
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

CREATE OR REPLACE FUNCTION preserve_gs_region_dispatch_apply() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent game_session_region_owner_transfer%ROWTYPE;
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.fence_apply_issued THEN
            RAISE EXCEPTION 'Apply requires acknowledged issuance' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.fence_apply_issued AND NOT NEW.fence_apply_issued THEN
        RAISE EXCEPTION 'Apply issuance cannot be reset' USING ERRCODE='23514';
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
    END IF;
    IF NEW.fence_readback IS NOT NULL AND NEW.fence_prepare_ids IS NOT NULL AND NOT NEW.fence_apply_issued THEN
        RAISE EXCEPTION 'Effect retention requires issued apply' USING ERRCODE='23514';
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
        ('1065.0.22','V1065.0.22__serialize_capacity_send_and_owner_replacement.sql');
$$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
