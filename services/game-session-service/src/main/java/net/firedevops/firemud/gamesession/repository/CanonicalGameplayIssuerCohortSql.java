package net.firedevops.firemud.gamesession.repository;

import java.math.BigDecimal;

/** Shared exact SQL and binding order for capturing and qualifying the issuer bootstrap cohort. */
final class CanonicalGameplayIssuerCohortSql {
  private static final String COHORT_SQL =
      "SELECT source_kind, source_key, source_revision, source_row_json FROM ("
          + "SELECT CASE WHEN i.issuer_id = ? THEN 'BINDING'"
          + " ELSE 'UNRESOLVED_LEGACY_BINDING' END AS source_kind,"
          + " encode(i.binding_ref, 'hex') AS source_key, i.inventory_revision AS source_revision,"
          + " to_jsonb(i)::text AS source_row_json FROM game_session_canonical_gameplay_binding_inventory i"
          + " WHERE i.inventory_revision <= ?"
          + " UNION ALL SELECT 'TRANSITION' AS source_kind, t.transition_id::text AS source_key,"
          + " t.inventory_revision AS source_revision,"
          // Preserve frozen pre-V1035 transition bytes for the absence-equivalent new NULL field.
          // A definitive abort UUID remains part of the full captured source.
          + " (CASE WHEN to_jsonb(t)->'admission_orphan_cleanup_id' = 'null'::jsonb"
          + " THEN to_jsonb(t) - 'admission_orphan_cleanup_id'"
          + " ELSE to_jsonb(t) END"
          // V1048 preserves old pending cohorts until an actual candidate dispatch is claimed.
          + " - CASE WHEN to_jsonb(t)->'original_new_candidate_bytes' = 'null'::jsonb"
          + " THEN ARRAY['original_new_candidate_bytes', 'original_new_candidate_digest',"
          + " 'original_new_candidate_state', 'original_new_candidate_readback_digest']"
          + " ELSE ARRAY[]::text[] END"
          // V1049's all-or-none CHECK makes an untouched final receipt absence-equivalent.
          // Every material receipt field remains part of the exact captured transition source.
          + " - CASE WHEN to_jsonb(t)->'original_new_final_session_sha256' = 'null'::jsonb"
          + " THEN ARRAY['original_new_final_session_sha256', 'original_new_admission_at_ms',"
          + " 'original_new_continuity_expires_at_ms', 'original_new_session_duration_ms']"
          + " ELSE ARRAY[]::text[] END"
          // V1050.2's untouched negative arm is absence-equivalent; selected evidence is retained.
          + " - CASE WHEN to_jsonb(t)->'original_new_abandonment_id' = 'null'::jsonb"
          + " THEN ARRAY['original_new_abandonment_id', 'original_new_abandonment_state',"
          + " 'original_new_abandonment_closure_digest', 'original_new_abandonment_orphan_cleanup_id',"
          + " 'original_new_abandonment_resolution_id']"
          + " ELSE ARRAY[]::text[] END"
          // V1063 leaves old cohorts unchanged until an actual capacity receipt exists.
          + " - CASE WHEN to_jsonb(t)->'original_new_capacity_execution_digest' = 'null'::jsonb"
          + " THEN ARRAY['original_new_capacity_execution_digest']"
          + " ELSE ARRAY[]::text[] END)::text AS source_row_json"
          + " FROM game_session_canonical_binding_transition t WHERE t.inventory_revision <= ?"
          + " UNION ALL SELECT CASE WHEN r.issuer_id = ? THEN 'RESERVATION'"
          + " ELSE 'UNRESOLVED_LEGACY_RESERVATION' END AS source_kind,"
          + " r.reservation_id::text AS source_key, r.inventory_revision AS source_revision,"
          + " to_jsonb(r)::text AS source_row_json FROM game_session_canonical_issuer_partition_reservation r"
          + " WHERE r.inventory_revision <= ?"
          + " UNION ALL SELECT 'ACCOUNT_OBLIGATION' AS source_kind,"
          + " a.transition_id::text || ':' || a.obligation_ordinal::text AS source_key,"
          + " a.inventory_revision AS source_revision, to_jsonb(a)::text AS source_row_json"
          + " FROM game_session_canonical_binding_account_index_obligation a"
          + " WHERE a.inventory_revision <= ?"
          + " UNION ALL SELECT 'ISSUER_OBLIGATION' AS source_kind,"
          + " encode(o.binding_ref, 'hex') || ':' || o.transition_id::text AS source_key,"
          + " o.inventory_revision AS source_revision,"
          // Preserve pre-V1036 frozen bytes only for the absence-equivalent new NULL linkage.
          // An actual release-operation identity remains significant captured source evidence.
          + " CASE WHEN to_jsonb(o)->'local_release_operation_id' = 'null'::jsonb"
          + " THEN (to_jsonb(o) - 'local_release_operation_id')::text"
          + " ELSE to_jsonb(o)::text END AS source_row_json"
          + " FROM game_session_canonical_binding_issuer_index_obligation o"
          + " WHERE o.inventory_revision <= ?"
          + " UNION ALL SELECT 'REGION_OBLIGATION' AS source_kind,"
          + " g.transition_id::text AS source_key, g.inventory_revision AS source_revision,"
          // V1042's untouched bridge extension is absence-equivalent to the old row shape.
          // Its CHECK makes every extension field NULL until a real bridge operation exists.
          // Once materialized, capture the entire bridge source, including all readback evidence.
          + " (CASE WHEN to_jsonb(g)->'bridge_operation_id' = 'null'::jsonb"
          + " AND (to_jsonb(g)->'entity_created_origin' IS NULL"
          + " OR to_jsonb(g)->'entity_created_origin' = 'null'::jsonb)"
          + " THEN (to_jsonb(g) - ARRAY['bridge_operation_id', 'bridge_preimage_state',"
          + " 'runtime_entity_id', 'entity_projection_generation', 'entity_projection_fence',"
          + " 'entity_workload_namespace', 'assignment_uuid', 'assignment_intent_digest',"
          + " 'entity_reference_digest', 'world_source_digest', 'canonical_region_id',"
          + " 'world_lifecycle_epoch', 'world_lifecycle_row_version', 'world_capture_id',"
          + " 'world_graph_sha256', 'world_preparation_input_digest', 'executor_fence',"
          + " 'lease_token_correlation', 'redis_readback_digest', 'acknowledged_at',"
          + " 'entity_created_origin'])"
          + " WHEN to_jsonb(g)->'entity_created_origin' = 'null'::jsonb"
          + " THEN to_jsonb(g) - 'entity_created_origin'"
          + " ELSE to_jsonb(g) END"
          // Before V1072 every region obligation used Human capture. Keep that frozen shape
          // and retain an explicit run-owned World source in every fixture cohort.
          + " - CASE WHEN to_jsonb(g)->>'world_source_kind' = 'HUMAN_CAPTURE'"
          + " THEN ARRAY['world_source_kind'] ELSE ARRAY[]::text[] END"
          // V1076's placement selector belongs to movement, outside the issuer cohort.
          + " - 'movement_placement_request')::text AS source_row_json"
          + " FROM game_session_canonical_binding_region_bridge_obligation g"
          + " WHERE g.inventory_revision <= ?"
          + ") captured_cohort ORDER BY source_kind COLLATE \"C\", source_key COLLATE \"C\"";

  static final String FUTURE_REVISION_SQL =
      "SELECT EXISTS (SELECT 1 FROM game_session_canonical_gameplay_binding_inventory"
          + " WHERE inventory_revision > ?)"
          + " OR EXISTS (SELECT 1 FROM game_session_canonical_binding_transition"
          + " WHERE inventory_revision > ?)"
          + " OR EXISTS (SELECT 1 FROM game_session_canonical_issuer_partition_reservation"
          + " WHERE inventory_revision > ?)"
          + " OR EXISTS (SELECT 1 FROM game_session_canonical_binding_account_index_obligation"
          + " WHERE inventory_revision > ?)"
          + " OR EXISTS (SELECT 1 FROM game_session_canonical_binding_issuer_index_obligation"
          + " WHERE inventory_revision > ?)"
          + " OR EXISTS (SELECT 1 FROM game_session_canonical_binding_region_bridge_obligation"
          + " WHERE inventory_revision > ?) AS has_future_revision";

  private CanonicalGameplayIssuerCohortSql() {}

  static String cohortSql() {
    return COHORT_SQL;
  }

  static Object[] cohortBindings(String issuerId, BigDecimal inventoryRevision) {
    return new Object[] {
      issuerId,
      inventoryRevision,
      inventoryRevision,
      issuerId,
      inventoryRevision,
      inventoryRevision,
      inventoryRevision,
      inventoryRevision
    };
  }

  static Object[] futureRevisionBindings(BigDecimal inventoryRevision) {
    return new Object[] {
      inventoryRevision,
      inventoryRevision,
      inventoryRevision,
      inventoryRevision,
      inventoryRevision,
      inventoryRevision
    };
  }
}
