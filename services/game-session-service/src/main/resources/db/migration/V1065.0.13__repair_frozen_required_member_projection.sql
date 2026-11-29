-- The old ACK writer retained a concurrent intermediate PRESENT stamp with COALESCE.
-- The frozen REQUIRED operation instead owns the completed readback revision.
-- Repair only that mutable projection on still-provisional exact first-NEW rows.
-- Never rewrite the frozen operation, readback, completion, fences, or abort evidence.
-- Data-only PostgreSQL UPDATE FROM cannot be emulated by the jOOQ H2 exporter.
-- [jooq ignore start]
UPDATE game_session_canonical_binding_account_index_obligation AS obligation
SET projection_inventory_revision = repair.completed_inventory_revision
FROM game_session_canonical_account_member_repair_operation AS repair,
     game_session_canonical_binding_transition AS transition
WHERE obligation.transition_id = repair.transition_id
  AND obligation.obligation_ordinal = repair.obligation_ordinal
  AND transition.transition_id = repair.transition_id
  AND transition.status = 'PROVISIONAL'
  AND transition.expected_prior_binding_ref IS NULL
  AND transition.expected_prior_binding_generation IS NULL
  AND transition.candidate_binding_ref = repair.binding_ref
  AND transition.candidate_binding_generation = repair.binding_generation
  AND transition.candidate_account_index_fence = repair.account_index_fence
  AND transition.admission_orphan_cleanup_id IS NULL
  AND obligation.binding_ref = repair.binding_ref
  AND obligation.account_id = repair.account_id
  AND obligation.tenant_id = repair.tenant_id
  AND obligation.binding_generation = repair.binding_generation
  AND obligation.account_index_fence = repair.account_index_fence
  AND obligation.action = repair.original_action
  AND obligation.expected_prior_generation IS NULL
  AND obligation.execution_phase = repair.original_execution_phase
  AND obligation.status = 'ACKNOWLEDGED'
  AND obligation.projection_state = 'PRESENT_AWAITING_COVERAGE'
  AND obligation.projection_member = repair.member
  AND obligation.inventory_revision = transition.inventory_revision
  AND repair.status = 'ACKNOWLEDGED'
  AND repair.original_projection_state = 'REQUIRED'
  AND repair.original_projection_member IS NULL
  AND repair.original_projection_inventory_revision IS NULL
  AND repair.readback_state = 'PRESENT'
  AND repair.readback_member = repair.member
  AND repair.completed_inventory_revision > repair.inventory_snapshot_revision
  AND repair.completed_inventory_revision <= obligation.inventory_revision
  AND obligation.projection_inventory_revision > repair.inventory_snapshot_revision
  AND obligation.projection_inventory_revision < repair.completed_inventory_revision;

-- [jooq ignore stop]

-- Runtime-family catalog registration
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
        ('1065.0.12','V1065.0.12__align_capacity_runtime_owner_identity.sql'),
        ('1065.0.13','V1065.0.13__repair_frozen_required_member_projection.sql');
$$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
