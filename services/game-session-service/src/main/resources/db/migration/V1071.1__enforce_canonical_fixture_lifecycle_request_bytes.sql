-- Preserve the installed V1070 history and tighten new fixture intent writes.
-- [jooq ignore start]
LOCK TABLE game_session_canonical_initial_admission_intent IN ACCESS EXCLUSIVE MODE;

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())
        ||'.require_game_session_canonical_initial_admission_account_terminal_evidence()')::regprocedure)
        INTO STRICT definition;

    original := $needle$                               'expectedReleaseAttestationDigest', selected_launch.fixture_policy_seal_evidence_digest))
                    THEN$needle$;
    -- Request.canonicalBytes() emits RFC 8785 JSON. All values here are scalars;
    -- quote strings as JSON and fix field order and the two schema literals.
    replacement := $replacement$                               'expectedReleaseAttestationDigest', selected_launch.fixture_policy_seal_evidence_digest))
                       OR NEW.canonical_lifecycle_request_bytes IS DISTINCT FROM convert_to(
                           '{"request":{"canonicalGameInstanceId":' || to_json(NEW.canonical_game_instance_id::TEXT)
                           || ',"canonicalTenantId":' || to_json(NEW.canonical_tenant_id::TEXT)
                           || ',"canonicalVersionId":' || to_json(NEW.canonical_version_id::TEXT)
                           || ',"controlPlaneRequestId":' || to_json(NEW.control_plane_request_id)
                           || ',"expectedDescriptorRequestDigest":' || to_json(NEW.descriptor_request_digest)
                           || ',"expectedDescriptorResultDigest":' || to_json(NEW.descriptor_result_digest)
                           || ',"expectedReleaseAttestationDigest":' || to_json(selected_launch.fixture_policy_seal_evidence_digest)
                           || ',"playableStateNamespaceId":' || to_json(NEW.playable_state_namespace_id::TEXT)
                           || ',"playableStateScope":' || to_json(NEW.playable_state_scope)
                           || ',"publicProduction":true,"readRequestId":' || to_json(lifecycle_read_request_id)
                           || ',"schemaVersion":1,"targetNamespace":' || to_json(NEW.target_namespace)
                           || ',"worldSlug":' || to_json(NEW.world_slug)
                           || '},"schema":"world-canonical-instance-lifecycle-read-request/v1"}', 'UTF8')
                    THEN$replacement$;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact fixture intent lifecycle selector clause'; END IF;
    EXECUTE replace(definition,original,replacement);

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
        ('1070','V1070__game_session_run_owned_fixture_initial_admission.sql'),
        ('1071','V1071__run_owned_fixture_preseeded_only_catalog.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1071.1','V1071.1__enforce_canonical_fixture_lifecycle_request_bytes.sql');$entry$;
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
