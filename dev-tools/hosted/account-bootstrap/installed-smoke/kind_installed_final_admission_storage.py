"""SQL privileges for the installed ordinary first original-NEW admission owner."""

from kind_installed_initial_account_storage import ORIGINAL_ACTOR_VALIDATORS, provision_pinned_game_session_storage
from kind_installed_original_new_storage import ENDED_ATTEMPT_SELECT, FIXTURE_RUNTIME_COMPLETION_SELECT

ROLE = "game_session_fixture_final_admission"
PASSWORD = "game-session/final-admission-runtime.password"
_PREFIX = "game_session_canonical_"
_REGION = "game_session_region_runtime_status"
_TIMELINE = "game_session_region_timeline_preparation"
_CAPACITY_BUDGET = "game_session_capacity_evidence_budget"
_CAPACITY_CHARGE = "game_session_capacity_evidence_charge"
_CAPACITY_EXECUTION = "game_session_original_new_capacity_execution"
_CAPACITY_ORIGIN = "game_session_original_new_capacity_origin"
_ISSUER_INITIALIZER = _PREFIX + "issuer_admission_initializer"
_ISSUER_INITIALIZER_RECEIPT = _PREFIX + "issuer_admission_initializer_receipt"

# Direct Game Session inventory, currentness, and final receipt reads.
_CANONICAL_READS = (
    "account_coverage_control",
    "account_member_repair_operation",
    "binding_account_index_obligation",
    "binding_inventory_clock",
    "binding_issuer_index_obligation",
    "binding_legacy_disposition",
    "binding_region_bridge_obligation",
    "binding_transition",
    "gameplay_binding_inventory",
    "instance_launch",
    "issuer_binding_local_acknowledgement",
    "issuer_partition_reservation",
    "tenant_gameplay_tag",
    # Tenant issuer OPEN requalifies the retained bootstrap without mutating it.
    "issuer_admission_control",
    "issuer_admission_epoch_counter",
    "issuer_admission_initializer",
    "issuer_admission_initializer_receipt",
    "issuer_admission_operation",
    "issuer_bootstrap_member_operation",
    "issuer_bootstrap_partition_proof",
    "issuer_bootstrap_supersession",
    "issuer_layout_bootstrap_cohort_row",
    "issuer_layout_bootstrap_control",
    "issuer_layout_bootstrap_intent",
    "issuer_partition_build_blocker",
    "issuer_partition_build_member_work",
    "issuer_partition_build_plan",
    "issuer_partition_mutation_head",
    # Lease-bound runtime source guard and reservation membership constraint reads.
    "human_runtime_completion",
    "initial_admission_attempt",
    "issuer_binding_local_operation",
    "issuer_binding_local_release_operation",
    "issuer_binding_local_retirement",
    "issuer_current_local_operation",
    "issuer_installed_anchor",
    "issuer_partition_build_cohort_row",
    "issuer_partition_mutation",
    "realm_catalog",
)
_TABLE_SELECT = (
    *(_PREFIX + name for name in _CANONICAL_READS),
    _REGION,
    _TIMELINE,
    _CAPACITY_BUDGET,
    _CAPACITY_CHARGE,
    _CAPACITY_EXECUTION,
    _CAPACITY_ORIGIN,
    "game_instances",
    "game_session_region_owner_transfer",
    "game_session_start_session_operator_attempt",
    "gameplay_admission_pointer",
    "gameplay_admission_pointer_event",
)

_INSERT = {
    _ISSUER_INITIALIZER: (
        "operation_id", "issuer_id", "tenant_id", "playable_state_namespace_id", "tenant_gameplay_tag",
        "live_barrier_epoch", "initialization_state", "initializer_exact_bytes", "initializer_digest",
        "open_payload_bytes", "open_payload_digest",
    ),
    _ISSUER_INITIALIZER_RECEIPT: (
        "operation_id", "issuer_id", "exact_open_payload_bytes", "exact_open_payload_digest", "script_outcome",
    ),
    _TIMELINE: (
        "initialization_operation_id", "transition_id", "account_id", "tenant_id",
        "playable_state_namespace_id", "character_id", "playable_state_scope", "game_instance_id",
        "runtime_game_instance_id", "binding_ref", "session_id", "binding_generation", "canonical_region_id",
        "region_id", "tenant_region_tag", "lifecycle_epoch", "lifecycle_row_version", "capture_id",
        "lifecycle_request_bytes", "graph_sha256", "preparation_input_digest", "assignment_uuid",
        "assignment_intent_digest", "world_source_digest", "preparation_digest", "stable_incarnation_scope_bytes",
        "stable_incarnation_source_bytes", "stable_incarnation_qualification_bytes", "stable_incarnation_digest",
        "timeline_preimage_state", "timeline_absence_proof_digest", "region_epoch", "last_committed_tick_id",
        "phase", "created_at", "updated_at", "entity_created_origin", "world_source_kind",
    ),
    _REGION: (
        "tenant_id", "game_instance_id", "canonical_region_id", "region_id", "tenant_region_tag",
        "lifecycle_epoch", "lifecycle_row_version", "capture_id", "lifecycle_request_bytes", "graph_sha256",
        "preparation_input_digest", "region_epoch", "executor_fence", "lease_token_correlation",
        "owner_service", "owner_instance_id", "paused", "last_committed_tick_id", "updated_at", "world_source_kind",
    ),
    _CAPACITY_CHARGE: (
        "admission_attempt_id", "tenant_id", "request_id", "admission_id", "capacity_rearm_fence",
        "mutation_digest", "candidate_digest", "selected_owner_id", "selected_owner_fence",
        "reserved_binding_bytes", "account_send_state", "account_send_evidence_expires_at",
    ),
    _CAPACITY_ORIGIN: (
        "tenant_id", "request_id", "admission_id", "admission_attempt_id", "capacity_rearm_fence",
        "transition_id", "game_instance_id", "region_id", "mutation_digest", "canonical_request",
        "canonical_candidate", "canonical_origin", "origin_digest", "candidate_digest", "tenant_gameplay_tag",
        "selected_owner_id", "selected_owner_fence", "custody_owner_id", "custody_owner_fence",
        "recovery_deadline", "recovery_max_observations", "state",
    ),
    _CAPACITY_EXECUTION: (
        "tenant_id", "request_id", "admission_id", "admission_attempt_id", "transition_id", "capacity_rearm_fence",
        "reservation_id", "reservation_fence", "mutation_digest", "execution_digest", "canonical_execution",
        "selected_owner_id", "selected_owner_fence", "tenant_gameplay_tag", "status",
    ),
}

_SELECT = {
    **FIXTURE_RUNTIME_COMPLETION_SELECT,
    **ENDED_ATTEMPT_SELECT,
    _PREFIX + "issuer_bootstrap_coverage_counter": ("issuer_id", "last_issued_coverage_generation"),
    # Every final-source read checks the retained issuer acknowledgement against its counter.
    _PREFIX + "issuer_binding_local_ack_gen_counter": (
        "issuer_id", "last_issued_binding_local_acknowledgement_generation",
    ),
    "game_session_tenant_canonical_claim": (
        "target_namespace", "canonical_tenant_id", "association_kind", "association_operation_id",
        "association_request_id",
    ),
    "game_session_fresh_tenant_association": (
        "target_namespace", "canonical_tenant_id", "association_kind", "association_operation_id",
        "association_request_id",
    ),
    "game_session_retained_tenant_association": (
        "target_namespace", "canonical_tenant_id", "operation_id", "association_request_id",
    ),
}

_UPDATE = {
    _ISSUER_INITIALIZER: ("initialization_state",),
    _PREFIX + "binding_inventory_clock": ("inventory_revision",),
    _PREFIX + "binding_transition": (
        "inventory_revision", "status", "original_new_final_session_sha256", "original_new_admission_at_ms",
        "original_new_continuity_expires_at_ms", "original_new_session_duration_ms",
        "original_new_capacity_execution_digest",
    ),
    _PREFIX + "gameplay_binding_inventory": ("inventory_revision", "lifecycle", "issuer_index_state"),
    _PREFIX + "binding_account_index_obligation": ("inventory_revision",),
    _PREFIX + "binding_issuer_index_obligation": ("inventory_revision", "status"),
    _PREFIX + "binding_region_bridge_obligation": (
        "inventory_revision", "bridge_operation_id", "bridge_preimage_state", "runtime_entity_id",
        "entity_projection_generation", "entity_projection_fence", "entity_workload_namespace", "assignment_uuid",
        "assignment_intent_digest", "entity_created_origin", "entity_reference_digest", "world_source_digest",
        "canonical_region_id", "world_lifecycle_epoch", "world_lifecycle_row_version", "world_capture_id",
        "world_graph_sha256", "world_source_kind", "world_preparation_input_digest", "executor_fence",
        "lease_token_correlation", "status", "redis_readback_digest", "acknowledged_at",
        "movement_placement_request",
    ),
    _PREFIX + "issuer_partition_reservation": ("inventory_revision", "lifecycle"),
    _TIMELINE: (
        "phase", "initialization_claim_generation", "updated_at", "lease_token_correlation", "executor_fence",
        "redis_meta_digest",
    ),
    _CAPACITY_CHARGE: ("account_send_state", "account_send_skipped_at", "account_denial_id", "account_denial_kind"),
    _CAPACITY_ORIGIN: ("physical_marker_installed", "state", "account_resolution_bytes", "account_resolution_digest"),
    _CAPACITY_EXECUTION: ("status", "terminal_readback"),
    # Lock-only privileges. Recovery transfers and executor-fence updates use separate owners.
    _REGION: ("tenant_id",),
    _CAPACITY_BUDGET: ("tenant_id",),
    _PREFIX + "account_coverage_control": ("account_id",),
    _PREFIX + "binding_legacy_disposition": ("singleton_id",),
    _PREFIX + "issuer_binding_local_acknowledgement": ("operation_id",),
    _PREFIX + "issuer_binding_local_operation": ("operation_id",),
    _PREFIX + "issuer_admission_control": ("issuer_id",),
    _PREFIX + "issuer_admission_epoch_counter": ("issuer_id",),
    _PREFIX + "issuer_admission_operation": ("operation_id",),
    _ISSUER_INITIALIZER_RECEIPT: ("operation_id",),
    _PREFIX + "issuer_bootstrap_supersession": ("old_operation_id",),
    _PREFIX + "issuer_installed_anchor": ("issuer_id",),
    _PREFIX + "issuer_layout_bootstrap_control": ("issuer_id",),
    _PREFIX + "issuer_layout_bootstrap_intent": ("operation_id",),
    _PREFIX + "issuer_partition_build_plan": ("bootstrap_operation_id",),
    _PREFIX + "tenant_gameplay_tag": ("tenant_id",),
    "game_instances": ("id",),
}


def provision_final_admission_storage(scope):
    """Provision Game Session's SQL identity for first-region install and ordinary finalization."""
    return provision_pinned_game_session_storage(
        scope,
        role=ROLE,
        password_path=PASSWORD,
        receipt_path="game-session/final-admission-runtime-role.json",
        table_select=_TABLE_SELECT,
        column_grants={"SELECT": _SELECT, "INSERT": _INSERT, "UPDATE": _UPDATE},
        sequence_usage=("game_session_region_executor_fence_seq",),
        function_execute=ORIGINAL_ACTOR_VALIDATORS,
    )
