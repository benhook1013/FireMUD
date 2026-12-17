-- [jooq ignore start]
-- Existing World owner read surface: exact locked ACTIVE replay uses the same physical
-- comparator as PREPARING. Keep its signature, SECURITY DEFINER owner, ACL, and the
-- separate PREPARING-only materializer and verifier unchanged.
DO $migration$
DECLARE
    original TEXT;
    comparator_oid OID;
    comparator_identity JSONB;
    anchor TEXT := $anchor$    PERFORM "${serviceSchema}".world_verify_run_owned_fixed_preset_plan(
        p, p_expected_content_digest, p_world_instance_id, p_private_game_instance_key);$anchor$;
    replacement TEXT := $replacement$    IF EXISTS (
        SELECT 1 FROM "${serviceSchema}".world_instance w
        WHERE w.id = p_world_instance_id AND w.status = 'ACTIVE'
    ) THEN
        IF current_setting('transaction_read_only') <> 'off'
            OR current_setting('transaction_isolation') <> 'read committed' THEN
            RAISE EXCEPTION 'Active fixture readback requires the writable World owner lock transaction'
                USING ERRCODE = '23514';
        END IF;
        -- Match the lifecycle writer's association -> World lock order. The original
        -- PREPARING plan was qualified and retained; do not requalify current publication.
        PERFORM 1 FROM "${serviceSchema}".world_canonical_instance_association a
        WHERE a.world_instance_id = p_world_instance_id
            AND a.canonical_game_instance_id = (p->>'gameSessionGameInstanceUuid')::UUID
            AND a.canonical_authority_kind = 'RUN_OWNED_FIXTURE'
            AND a.preparing_lifecycle_epoch = 1
            AND a.private_game_instance_key = p_private_game_instance_key
            AND a.preparation_input_digest = p->>'lifecycleBindingDigest'
        FOR UPDATE OF a;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Active fixture readback requires the exact retained association'
                USING ERRCODE = '23514';
        END IF;
        PERFORM 1 FROM "${serviceSchema}".world_instance w
        JOIN "${serviceSchema}".world_run_owned_fixture_activation a ON a.world_instance_id = w.id
        WHERE w.id = p_world_instance_id AND w.status = 'ACTIVE'
            AND w.canonical_authority_kind = 'RUN_OWNED_FIXTURE'
            AND w.canonical_game_instance_id = (p->>'gameSessionGameInstanceUuid')::UUID
            AND w.run_owned_fixture_preparing_lifecycle_epoch = 1
            AND w.lifecycle_epoch = 2 AND w.row_version = 1
            AND w.tenant_id = (p->>'worldLocalTenantKey')::BIGINT
            AND w.version_id = (p->>'worldLocalVersionKey')::BIGINT
            AND w.game_instance_id = p_private_game_instance_key
            AND 'sha256:' || w.run_owned_fixture_binding_sha256 = p->>'lifecycleBindingDigest'
            AND a.canonical_game_instance_id = w.canonical_game_instance_id
            AND a.fixture_binding_sha256 = w.run_owned_fixture_binding_sha256
            AND a.expected_lifecycle_epoch = 1 AND a.expected_row_version = 0
            AND a.result_lifecycle_epoch = w.lifecycle_epoch
            AND a.result_row_version = w.row_version
            AND a.activation_inserted_full_xid IS DISTINCT FROM pg_current_xact_id_if_assigned()
        FOR UPDATE OF w;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Active fixture readback requires the exact committed activation'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        PERFORM "${serviceSchema}".world_verify_run_owned_fixed_preset_plan(
            p, p_expected_content_digest, p_world_instance_id, p_private_game_instance_key);
    END IF;$replacement$;
BEGIN
    comparator_oid :=
        '"${serviceSchema}".world_read_run_owned_fixed_preset(text,text,bigint,bigint)'::REGPROCEDURE;
    SELECT pg_get_functiondef(p.oid),
        jsonb_build_array(p.proowner, p.prosecdef, p.proacl::TEXT, p.proconfig)
        INTO STRICT original, comparator_identity
    FROM pg_proc p
    WHERE p.oid=comparator_oid AND p.prosecdef
        AND NOT EXISTS (
            SELECT 1 FROM aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) acl
            WHERE acl.grantee=0 AND acl.privilege_type='EXECUTE'
        );
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one fixed-preset physical readback plan guard';
    END IF;
    EXECUTE replace(original, anchor, replacement);
    IF NOT EXISTS (
        SELECT 1 FROM pg_proc p
        WHERE p.oid=comparator_oid
            AND jsonb_build_array(p.proowner, p.prosecdef, p.proacl::TEXT, p.proconfig)
                = comparator_identity
    ) THEN
        RAISE EXCEPTION 'Fixed-preset reader owner, ACL or execution settings changed';
    END IF;
END;
$migration$;


-- Treat the successful post-commit Flyway history row as an installation marker.
DO $migration$
DECLARE
    installed_definition TEXT;
    catalog_definition TEXT;
    installed_anchor TEXT := $anchor$AND script='V1070.1__world_runtime_termination_owner_proof.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070.1'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070.1','V1070.1__world_runtime_termination_owner_proof.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World V1070.1 catalog installation marker and history predicate';
    END IF;

    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070.1__world_runtime_termination_owner_proof.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.2'
        AND script='V1070.2__world_active_fixed_preset_physical_replay.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070.1' AND version IS DISTINCT FROM '1070.2'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.2','V1070.2__world_active_fixed_preset_physical_replay.sql'$replacement$);
END;
$migration$;

-- The physical replay reader advances the sealed World schema catalog epoch.
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
