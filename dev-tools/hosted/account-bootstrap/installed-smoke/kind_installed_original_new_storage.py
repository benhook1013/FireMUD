"""Provision the disposable SQL owner for provisional original NEW and index acknowledgements."""

from kind_installed_initial_account_storage import ORIGINAL_ACTOR_VALIDATORS, provision_pinned_game_session_storage

ROLE = "game_session_fixture_original_new"
PASSWORD = "game-session/original-new-runtime.password"
_PREFIX = "game_session_canonical_"

# Named sources of the inventory owner, issuer projection and their SQL guards.
_CANONICAL_READS = (
    "account_coverage_control", "account_member_repair_control", "account_member_repair_operation",
    "binding_account_index_obligation", "binding_generation", "binding_inventory_clock",
    "binding_issuer_index_obligation", "binding_legacy_disposition", "binding_region_bridge_obligation",
    "binding_transition", "gameplay_binding_inventory", "human_runtime_completion",
    "initial_admission_attempt", "instance_launch", "issuer_admission_control",
    "issuer_admission_epoch_counter", "issuer_admission_operation", "issuer_binding_local_ack_gen_counter",
    "issuer_binding_local_acknowledgement", "issuer_binding_local_operation",
    "issuer_binding_local_release_operation", "issuer_binding_local_retirement",
    "issuer_bootstrap_coverage_counter", "issuer_bootstrap_member_op_counter",
    "issuer_bootstrap_member_operation", "issuer_bootstrap_partition_proof", "issuer_bootstrap_supersession",
    "issuer_current_local_operation", "issuer_installed_anchor", "issuer_layout_bootstrap_cohort_row",
    "issuer_layout_bootstrap_control", "issuer_layout_bootstrap_intent", "issuer_partition_build_blocker",
    "issuer_partition_build_cohort_row", "issuer_partition_build_member_work", "issuer_partition_build_plan",
    "issuer_partition_mutation", "issuer_partition_mutation_head", "issuer_partition_reservation",
    "realm_catalog", "tenant_gameplay_tag",
)
# On a run-owned fixture world the transition's runtime fence (V1073) proves the completed runtime as
# the calling role. It compares exactly these columns when a transition becomes provisional and again
# when it commits, so the final admission role needs the same read.
FIXTURE_RUNTIME_COMPLETION_SELECT = {
    "game_session_run_owned_fixture_runtime_completion": (
        "target_namespace", "initial_admission_request_id", "request_digest", "fixture_provenance_digest",
        "canonical_tenant_id", "world_slug", "realm_id", "playable_state_namespace_id", "playable_state_scope",
        "canonical_game_instance_id", "canonical_version_id", "expected_catalog_revision",
        "active_lifecycle_epoch", "origin_kind", "expected_prior_pointer_version", "hold_id", "hold_fence",
        "hold_binding_digest", "game_session_tenant_id", "game_instance_id", "control_plane_request_id",
        "captured_starting_row_version", "completed_running_row_version",
    ),
}
# PLAY asks whether its own attempt was already ended, through gs_admitted_teardown_id (V1091) and
# gs_settled_admission_id (V1092), and the guards on every transition and binding change ask the same.
# All of them run as the calling role, so both PLAY roles need these reads. Neither may write here.
ENDED_ATTEMPT_SELECT = {
    "game_session_original_new_admitted_logout_intent": ("logout_id", "transition_id"),
    "game_session_original_new_admitted_teardown": ("logout_id", "transition_id", "state"),
    "game_session_expired_admission_settlement": ("transition_id", "settlement_id", "account_settled_at"),
}
_TABLE_SELECT = (
    *(_PREFIX + name for name in _CANONICAL_READS),
    "game_instances",
    # The provisional owner also verifies the retained OPEN catalog under its transaction.
    "game_session_authored_world_source_intake",
    "game_session_authored_world_tenant_source_binding",
    "game_session_fresh_tenant_association",
    "game_session_region_runtime_status",
    "game_session_retained_tenant_association",
    "game_session_start_session_operator_attempt",
    "game_session_tenant_canonical_claim",
    "gameplay_admission_pointer",
    "gameplay_admission_pointer_event",
    "gameplay_tenant_shared_playable_state_namespace",
)

_INSERT = {
    "account_coverage_control": ("account_id", "state", "last_operation_fence"),
    "account_member_repair_control": ("account_id", "last_operation_fence"),
    "account_member_repair_operation": (
        "operation_id", "transition_id", "obligation_ordinal", "operation_fence", "coverage_fence",
        "inventory_snapshot_revision", "binding_ref", "account_id", "tenant_id", "binding_generation",
        "account_index_fence", "original_action", "original_expected_prior_generation",
        "original_execution_phase", "original_status", "original_inventory_revision",
        "original_projection_state", "original_projection_member", "original_projection_inventory_revision",
        "desired_action", "member", "account_control_state", "account_control_epoch", "status",
    ),
    "binding_account_index_obligation": (
        "transition_id", "obligation_ordinal", "binding_ref", "account_id", "tenant_id", "action",
        "binding_generation", "expected_prior_generation", "account_index_fence", "execution_phase",
        "status", "inventory_revision",
    ),
    "binding_generation": ("tenant_id", "playable_state_namespace_id", "character_id", "last_issued_generation"),
    "binding_issuer_index_obligation": (
        "transition_id", "binding_ref", "binding_generation", "reservation_id", "status", "inventory_revision",
    ),
    "binding_region_bridge_obligation": (
        "transition_id", "binding_ref", "binding_generation", "account_id", "tenant_id",
        "game_instance_id", "runtime_game_instance_id", "session_id", "region_id", "region_epoch",
        "status", "inventory_revision",
    ),
    "binding_transition": (
        "transition_id", "tenant_id", "playable_state_namespace_id", "character_id",
        "expected_prior_binding_ref", "expected_prior_binding_generation", "candidate_binding_ref",
        "candidate_binding_generation", "candidate_account_index_fence", "issuer_reservation_id",
        "status", "inventory_revision", "account_coverage_state", "account_coverage_operation_id",
        "account_coverage_lifecycle", "account_coverage_operation_fence", "account_admission_fence_kind",
        "account_admission_fence", "historical_account_admission_fence_kind", "historical_account_admission_fence",
        "resolved_scope_kind", "resolved_scope_account_id", "account_coverage_fence", "account_coverage_generation",
        "account_inventory_snapshot_revision",
    ),
    "gameplay_binding_inventory": (
        "binding_ref", "account_id", "tenant_id", "playable_state_namespace_id", "character_id",
        "playable_state_scope", "game_instance_id", "runtime_game_instance_id", "session_id",
        "binding_generation", "region_id", "region_epoch", "issuer_id", "issuer_auth_generation",
        "issuer_index_layout_version", "issuer_index_partition_count", "issuer_index_partition_capacity",
        "issuer_partition_id", "account_index_fence", "issuer_reservation_id", "transition_id", "lifecycle",
        "account_index_state", "issuer_index_state", "inventory_revision",
    ),
    "issuer_binding_local_ack_gen_counter": (
        "issuer_id", "last_issued_binding_local_acknowledgement_generation", "counter_version",
    ),
    "issuer_binding_local_acknowledgement": (
        "operation_id", "acknowledgement_generation", "issuer_id", "request_id", "transition_id", "binding_ref",
        "binding_generation", "reservation_id", "reservation_fence", "original_issuer_coverage_operation_id",
        "original_issuer_coverage_operation_fence", "original_coverage_fence", "original_inventory_snapshot_revision",
        "original_inventory_revision", "anchor_bootstrap_operation_id", "anchor_issuer_coverage_operation_id",
        "anchor_operation_fence", "anchor_coverage_fence", "anchor_inventory_snapshot_revision",
        "anchor_global_coverage_generation", "issuer_control_epoch", "local_member_operation_id",
        "local_member_operation_fence", "local_member_generation", "physical_partition_id",
        "physical_field_set_digest", "sql_currentness_digest", "acknowledgement_schema_version",
        "acknowledgement_bytes", "acknowledgement_digest",
    ),
    "issuer_binding_local_operation": (
        "operation_id", "request_id", "transition_id", "issuer_id", "candidate_account_index_fence",
        "binding_ref", "binding_generation", "reservation_id", "reservation_fence", "partition_id",
        "local_inventory_snapshot_revision", "expected_prior_binding_ref", "expected_prior_binding_generation",
        "original_issuer_coverage_operation_id", "original_issuer_coverage_operation_fence",
        "original_coverage_fence", "original_inventory_snapshot_revision",
        "anchor_bootstrap_operation_id", "anchor_bootstrap_request_id", "anchor_build_operation_id",
        "anchor_build_plan_digest", "anchor_control_epoch", "anchor_issuer_coverage_operation_id",
        "anchor_operation_fence", "anchor_coverage_fence", "anchor_issuer_inventory_snapshot_revision",
        "anchor_layout_version", "anchor_partition_count", "anchor_partition_capacity", "anchor_mapping_identity",
        "anchor_layout_descriptor_bytes", "anchor_layout_descriptor_digest", "anchor_issuer_auth_generation",
        "anchor_source_checkpoint_bytes", "anchor_source_checkpoint_digest", "anchor_source_event_bytes",
        "anchor_source_event_digest", "anchor_incarnation_bytes", "anchor_incarnation_digest",
        "exact_anchor_bytes", "exact_anchor_digest", "baseline_partition_id", "baseline_field_set_bytes",
        "baseline_field_set_digest", "baseline_counted_capacity", "baseline_reservation_count", "baseline_binding_count",
        "account_control_state", "account_control_epoch", "account_current_operation_id",
        "account_current_fence_intent_id", "account_current_operation_fence", "account_admission_fence",
        "account_historical_admission_fence", "account_coverage_fence", "account_inventory_snapshot_revision",
        "account_coverage_generation", "operation_fence", "local_member_generation", "expected_old_member_state",
        "expected_old_capacity_state", "member_status", "member_schema_version", "member_value_bytes", "member_value_digest",
    ),
    "issuer_bootstrap_member_op_counter": (
        "issuer_id", "last_issued_operation_fence", "last_issued_member_generation", "counter_version",
    ),
    # The installed V1040.5 AFTER INSERT trigger registers membership as the caller.
    "issuer_current_local_operation": ("operation_id", "issuer_id", "anchor_bootstrap_operation_id", "partition_id"),
    "issuer_partition_mutation": (
        "mutation_id", "issuer_id", "bootstrap_operation_id", "partition_id", "mutation_kind", "owner_operation_id",
        "expected_revision", "successor_revision", "exact_intended_change_bytes", "exact_intended_change_digest", "status",
    ),
    "issuer_partition_reservation": (
        "reservation_id", "binding_ref", "account_id", "tenant_id", "game_instance_id",
        "runtime_game_instance_id", "session_id", "binding_generation", "transition_id", "issuer_id",
        "issuer_auth_generation", "partition_id", "playable_state_namespace_id", "character_id",
        "playable_state_scope", "region_id", "region_epoch", "issuer_index_layout_version",
        "issuer_index_partition_count", "issuer_index_partition_capacity", "lifecycle", "reservation_fence",
        "issuer_coverage_operation_id", "issuer_coverage_operation_fence", "coverage_fence",
        "inventory_snapshot_revision", "inventory_revision",
    ),
    "tenant_gameplay_tag": ("tenant_id", "allocation_version", "tenant_gameplay_tag"),
}
_UPDATE = {
    "account_member_repair_control": ("last_operation_fence", "last_coverage_generation"),
    "account_member_repair_operation": (
        "status", "coverage_generation", "readback_state", "readback_member", "completed_inventory_revision", "updated_at",
    ),
    "binding_account_index_obligation": (
        "status", "projection_state", "projection_member", "projection_inventory_revision", "inventory_revision",
    ),
    "binding_generation": ("last_issued_generation",),
    "binding_inventory_clock": ("inventory_revision",),
    "binding_issuer_index_obligation": ("inventory_revision",),
    "binding_region_bridge_obligation": ("inventory_revision",),
    "binding_transition": (
        "inventory_revision", "original_new_candidate_bytes", "original_new_candidate_digest",
        "original_new_candidate_state", "original_new_candidate_readback_digest", "status",
        "admission_request_id", "admission_lease_id", "admission_lease_fence", "admission_lease_kind",
        "admission_lease_digest", "admission_lease_evidence", "admission_resume_episode_id",
        "admission_expected_old_binding_generation", "admission_lease_expires_at", "admission_target_namespace",
        "admission_target_tenant_slug", "admission_target_tenant_id", "admission_target_world_slug",
        "admission_target_world_display_name", "admission_target_realm_id", "admission_target_realm_slug",
        "admission_target_realm_display_name", "admission_target_game_session_tenant_id",
        "admission_target_game_instance_id", "admission_target_playable_state_namespace_id",
        "admission_target_playable_state_scope", "admission_target_canonical_game_instance_id",
        "admission_target_canonical_version_id", "admission_target_runtime_version_id",
        "admission_target_catalog_revision", "admission_target_pointer_version",
        "admission_target_pointer_snapshot_digest", "admission_target_active_world_epoch",
        "admission_target_initial_admission_request_id", "admission_target_initial_admission_request_digest",
        "admission_target_origin_kind", "admission_target_expected_prior_pointer_version",
        "admission_target_hold_id", "admission_target_hold_fence", "admission_target_hold_binding_digest",
        "admission_target_audit_event_id", "admission_target_owner_proof_digest",
        "admission_target_owner_proof_outcome", "admission_target_positive_durable_abort",
        "admission_target_terminal_at", "admission_target_character_creation_policy",
    ),
    "gameplay_binding_inventory": ("inventory_revision", "lifecycle", "account_index_state"),
    "issuer_binding_local_ack_gen_counter": (
        "last_issued_binding_local_acknowledgement_generation", "counter_version", "updated_at",
    ),
    "issuer_bootstrap_member_op_counter": (
        "last_issued_operation_fence", "last_issued_member_generation", "counter_version",
    ),
    "issuer_partition_mutation": (
        "status", "exact_readback_field_set_bytes", "exact_readback_field_set_digest", "completed_at",
    ),
    "issuer_partition_mutation_head": ("pending_mutation_id", "current_revision"),
    "issuer_partition_reservation": ("inventory_revision",),
}
# PostgreSQL row locks require UPDATE on at least one column. Use identity columns when the
# canonical owner does not issue UPDATE against the relation in this path.
_LOCK_COLUMNS = {
    "account_coverage_control": "account_id",
    "binding_legacy_disposition": "singleton_id",
    "initial_admission_attempt": "initial_admission_request_id",
    "issuer_admission_control": "issuer_id",
    "issuer_admission_epoch_counter": "issuer_id",
    "issuer_admission_operation": "operation_id",
    "issuer_binding_local_acknowledgement": "operation_id",
    "issuer_binding_local_operation": "operation_id",
    "issuer_bootstrap_supersession": "old_operation_id",
    "issuer_installed_anchor": "issuer_id",
    "issuer_layout_bootstrap_control": "issuer_id",
    "issuer_layout_bootstrap_intent": "operation_id",
    "issuer_partition_build_plan": "bootstrap_operation_id",
    "realm_catalog": "realm_id",
    "tenant_gameplay_tag": "tenant_id",
}


def provision_original_new_storage(scope):
    """Authorize original NEW preparation, physical readback retention and index ACK persistence."""
    return provision_pinned_game_session_storage(
        scope,
        role=ROLE,
        password_path=PASSWORD,
        receipt_path="game-session/original-new-runtime-role.json",
        table_select=_TABLE_SELECT,
        function_execute=ORIGINAL_ACTOR_VALIDATORS,
        column_grants={
            "SELECT": {
                "game_session_tenant_scope_reservation": ("game_session_tenant_id", "reservation_kind"),
                **FIXTURE_RUNTIME_COMPLETION_SELECT,
                **ENDED_ATTEMPT_SELECT,
            },
            "INSERT": {_PREFIX + name: columns for name, columns in _INSERT.items()},
            "UPDATE": {
                **{_PREFIX + name: columns for name, columns in _UPDATE.items()},
                **{_PREFIX + name: (column,) for name, column in _LOCK_COLUMNS.items()},
                "game_instances": ("id",),
                "gameplay_admission_pointer": ("realm_id",),
            },
        },
    )
