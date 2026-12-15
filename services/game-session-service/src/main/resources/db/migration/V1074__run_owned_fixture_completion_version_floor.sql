-- Preserve the exact fixture completion as a floor for the current RUNNING row.
-- [jooq ignore start]
DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())
        ||'.gs_has_current_run_owned_fixture_binding_source(game_session_canonical_binding_transition,game_session_canonical_instance_launch,game_instances)')::regprocedure)
        INTO STRICT definition;
    original := 'completion.completed_running_row_version = runtime.row_version';
    replacement := 'completion.completed_running_row_version <= runtime.row_version';
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact fixture completion version clause';
    END IF;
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
        ('1070','V1070__game_session_run_owned_fixture_initial_admission.sql'),
        ('1071','V1071__run_owned_fixture_preseeded_only_catalog.sql'),
        ('1072','V1072__run_owned_fixture_region_world_source_kind.sql'),
        ('1073','V1073__run_owned_fixture_binding_runtime_fence.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1074','V1074__run_owned_fixture_completion_version_floor.sql');$entry$;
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
