-- The run-owned fixture realm admits only preseeded characters, matching the canonical PLAY chain
-- (Account discovery, entitlement and Game Session admission accept PRESEEDED_ONLY). Pre-v1
-- fixture rows are throwaway, so retained rows are not revalidated.
-- [jooq ignore start]
ALTER TABLE game_session_canonical_realm_catalog
    DROP CONSTRAINT chk_gs_catalog_fixture_provenance;
ALTER TABLE game_session_canonical_realm_catalog
    ADD CONSTRAINT chk_gs_catalog_fixture_provenance CHECK (
        (fixture_policy_request_bytes IS NULL AND fixture_policy_seal_operation_id IS NULL
         AND fixture_policy_seal_request_digest IS NULL AND fixture_policy_seal_evidence_digest IS NULL)
        OR (complete_policy_set_evidence IS NULL AND fixture_policy_request_bytes IS NOT NULL
            AND octet_length(fixture_policy_request_bytes) > 0
            AND fixture_policy_seal_operation_id IS NOT NULL
            AND fixture_policy_seal_operation_id <> '00000000-0000-0000-0000-000000000000'::UUID
            AND fixture_policy_seal_request_digest IS NOT NULL
            AND fixture_policy_seal_request_digest ~ '^sha256:[0-9a-f]{64}$'
            AND fixture_policy_seal_evidence_digest IS NOT NULL
            AND fixture_policy_seal_evidence_digest ~ '^sha256:[0-9a-f]{64}$'
            AND visible AND public_production AND state_scope = 'SHARED'
            AND character_creation_policy = 'PRESEEDED_ONLY')) NOT VALID;

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    -- Both exact history verification and canonical catalog facts derive from this registry.
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    original := $needle$    VALUES
        ('1057','V1057__game_session_owner_runtime_family_catalog.sql'),
        ('1058','V1058__game_session_catalog_view_options.sql'),
        ('1059','V1059__private_lifecycle_preparation_after_catalog_allocation.sql'),
        ('1060','V1060__private_catalog_lifecycle_revisions.sql'),
        ('1061','V1061__private_fresh_runtime_identity_allocation.sql'),
        ('1062','V1062__private_preparation_source_protection.sql'),
        ('1063','V1063__original_new_tenant_capacity_execution.sql'),
        ('1065','V1065__original_new_capacity_owner_transfer_fencing.sql'),
        ('1065.0.13','V1065.0.13__qualify_capacity_send_and_region_transfer_custody.sql'),
        ('1065.1','V1065.1__original_new_capacity_origin_custody.sql'),
        ('1065.2','V1065.2__account_fence_historical_final_observation.sql'),
        ('1066','V1066__original_new_admitted_logout_intent.sql'),
        ('1066.1','V1066.1__transferred_capacity_origin_recovery.sql'),
        ('1066.2','V1066.2__retain_legacy_game_manifest_without_writers.sql'),
        ('1067','V1067__retain_ordinary_world_stop_dispatch.sql'),
        ('1070','V1070__game_session_run_owned_fixture_initial_admission.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1071','V1071__run_owned_fixture_preseeded_only_catalog.sql');$entry$;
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
