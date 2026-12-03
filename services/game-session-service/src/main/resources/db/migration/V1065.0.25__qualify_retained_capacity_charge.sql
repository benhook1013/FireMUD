-- [jooq ignore start]
-- Recheck freshness after budget counts, before consuming retained history.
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
    IF NEW.account_send_evidence_expires_at <= clock_timestamp() THEN
        RAISE EXCEPTION 'Capacity evidence expired before its charge could be retained' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_gs_original_capacity_abort() RETURNS TRIGGER LANGUAGE plpgsql VOLATILE AS $$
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
        ('1065.0.23','V1065.0.23__check_capacity_send_expiry_at_use.sql'),
        ('1065.0.24','V1065.0.24__require_region_fence_dispatch_preparation.sql'),
        ('1065.0.25','V1065.0.25__qualify_retained_capacity_charge.sql');
$$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
