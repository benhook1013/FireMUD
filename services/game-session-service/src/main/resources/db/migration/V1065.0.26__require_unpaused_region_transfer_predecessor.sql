-- Order new transfer-fence custody against the same canonical pause row used by the owner.
-- [jooq ignore start]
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
CREATE TRIGGER gs_region_active_predecessor_guard
    BEFORE UPDATE ON game_session_region_owner_transfer_item
    FOR EACH ROW WHEN (
        (OLD.fence_dispatch_id IS NULL AND NEW.fence_dispatch_id IS NOT NULL)
        OR NEW.fence_prepare_ids IS DISTINCT FROM OLD.fence_prepare_ids
        OR NEW.fence_prepare_seal IS DISTINCT FROM OLD.fence_prepare_seal
        OR (NOT OLD.fence_apply_issued AND NEW.fence_apply_issued)
    )
    EXECUTE FUNCTION require_gs_region_dispatch_active_predecessor();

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
        ('1065.0.25','V1065.0.25__qualify_retained_capacity_charge.sql'),
        ('1065.0.26','V1065.0.26__require_unpaused_region_transfer_predecessor.sql');
$$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
