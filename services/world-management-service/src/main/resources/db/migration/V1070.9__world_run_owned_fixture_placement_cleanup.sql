-- The installed placement variant explicitly owns character_location. Fence and retain its
-- exact initial-location history while removing the original fixed-preset topology.
-- [jooq ignore start]
CREATE FUNCTION world_fixture_placement_cleanup_disposition(
    association world_canonical_instance_association,
    lifecycle world_instance,
    frozen world_runtime_termination_owner_snapshot
) RETURNS JSONB
LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}", pg_temp
SET TimeZone = 'UTC'
AS $$
DECLARE
    h initial_admission_bind_hold%ROWTYPE;
    operation_row world_canonical_initial_player_location_operation%ROWTYPE;
    location_row character_location%ROWTYPE;
    intent world_fixture_termination_intent%ROWTYPE;
    gs_ack world_runtime_termination_owner_ack%ROWTYPE;
    installation JSONB;
    request JSONB;
    result JSONB;
    drain JSONB;
    session_ack JSONB;
    snapshot_bytes BYTEA;
    location_count BIGINT;
    operation_count BIGINT;
BEGIN
    IF association.canonical_target_namespace IS DISTINCT FROM 'dev'
        OR association.canonical_authority_kind IS DISTINCT FROM 'RUN_OWNED_FIXTURE'
        OR association.playable_state_scope IS DISTINCT FROM 'SHARED'
        OR lifecycle.status IS DISTINCT FROM 'TERMINATING' THEN
        RAISE EXCEPTION 'Placement cleanup requires a fenced installed run-owned fixture'
            USING ERRCODE = '23514';
    END IF;

    SELECT convert_from(registration.artifact_bytes, 'UTF8')::JSONB INTO STRICT installation
    FROM world_runtime_installation_registration registration
    WHERE registration.target_namespace = frozen.target_namespace
        AND registration.revision = frozen.registry_revision
        AND registration.artifact_digest = frozen.artifact_digest;
    IF installation->>'environment' IS DISTINCT FROM 'local-dev'
        OR installation->>'namespace' IS DISTINCT FROM 'dev'
        OR installation->'executor'->>'identity' IS DISTINCT FROM 'local-kind-fixture-owner/v1'
        OR ((installation->>'generation') COLLATE "C" ~ '^firemud-play-[0-9a-f]{8}$') IS NOT TRUE THEN
        RAISE EXCEPTION 'Placement cleanup requires the exact installed Kind runtime artifact'
            USING ERRCODE = '23514';
    END IF;

    SELECT i.* INTO STRICT intent
    FROM world_fixture_termination_intent i
    WHERE i.world_instance_id = lifecycle.id
        AND i.canonical_game_instance_id = association.canonical_game_instance_id
        AND i.termination_request_id = frozen.termination_request_id
        AND i.registry_revision = frozen.registry_revision AND i.artifact_digest = frozen.artifact_digest
        AND i.expected_lifecycle_epoch + 1 = lifecycle.lifecycle_epoch
        AND i.expected_row_version + 1 = lifecycle.row_version
        AND i.evidence_inserted_full_xid <> pg_current_xact_id();
    drain := convert_from(intent.draining_evidence, 'UTF8')::JSONB;
    IF drain IS DISTINCT FROM jsonb_build_object(
        'schema', 'firemud.game-session-run-owned-fixture-draining/v1',
        'namespace', association.canonical_target_namespace,
        'canonicalTenantId', association.canonical_tenant_id,
        'canonicalGameInstanceId', association.canonical_game_instance_id,
        'gameSessionTenantId', association.game_session_tenant_id,
        'gameSessionGameInstanceId', association.game_session_game_instance_id,
        'terminationRequestId', frozen.termination_request_id,
        'status', 'STOPPING',
        'worldLifecycleEpoch', intent.expected_lifecycle_epoch,
        'fixtureProvenanceDigest', association.fixture_provenance_digest)
        OR intent.draining_evidence IS DISTINCT FROM convert_to(drain::TEXT, 'UTF8') THEN
        RAISE EXCEPTION 'Placement cleanup requires the exact committed fixture drain'
            USING ERRCODE = '23514';
    END IF;

    SELECT hold.* INTO STRICT h
    FROM initial_admission_bind_hold hold
    WHERE hold.canonical_game_instance_id = association.canonical_game_instance_id
        AND hold.tenant_id = lifecycle.tenant_id AND hold.game_instance_id = lifecycle.game_instance_id
        AND hold.version_id = lifecycle.version_id
        AND hold.canonical_target_namespace = association.canonical_target_namespace
        AND hold.canonical_tenant_id = association.canonical_tenant_id
        AND hold.realm_uuid = association.canonical_realm_id
        AND hold.canonical_world_slug = association.canonical_world_slug
        AND hold.canonical_version_id = association.canonical_version_id
        AND hold.playable_state_namespace_uuid = association.playable_state_namespace_id
        AND hold.playable_state_scope = association.playable_state_scope
        AND hold.expected_catalog_revision = association.catalog_revision
        AND hold.active_lifecycle_epoch = intent.expected_lifecycle_epoch
        AND hold.initial_admission_request_id = 'run-owned-fixture-' || association.control_plane_request_id
        AND hold.initial_admission_origin = 'NO_PRIOR_POINTER'
        AND hold.expected_no_prior_pointer IS TRUE AND hold.expected_prior_pointer_version IS NULL
        AND hold.owner_pointer_version = 1
        AND hold.status = 'COMMITTED' AND hold.terminal_at IS NOT NULL
        AND hold.hold_binding_digest = 'sha256:' || encode(sha256(hold.canonical_request_bytes), 'hex')
        AND hold.canonical_owner_proof_digest = 'sha256:' || encode(sha256(hold.canonical_owner_proof_bytes), 'hex');

    -- The installed run owner independently authenticates Game Session, reads its original
    -- acknowledgement and records those exact committed bytes before asking World to clean up.
    SELECT a.* INTO STRICT gs_ack
    FROM world_runtime_termination_owner_ack a
    WHERE a.owner_id = 'game-session-service'
        AND a.canonical_game_instance_id = association.canonical_game_instance_id
        AND a.canonical_tenant_id = frozen.canonical_tenant_id
        AND a.target_namespace = frozen.target_namespace
        AND a.playable_state_namespace_id = frozen.playable_state_namespace_id
        AND a.playable_state_scope = frozen.playable_state_scope
        AND a.lifecycle_epoch = frozen.lifecycle_epoch
        AND a.termination_request_id = frozen.termination_request_id
        AND a.registry_revision = frozen.registry_revision AND a.artifact_digest = frozen.artifact_digest
        AND a.xmin <> pg_current_xact_id()::xid;
    snapshot_bytes := convert_to(jsonb_build_object(
        'schema', 'firemud.world-fixture-termination-owner-snapshot/v1',
        'namespace', frozen.target_namespace,
        'canonicalTenantId', frozen.canonical_tenant_id,
        'canonicalGameInstanceId', frozen.canonical_game_instance_id,
        'playableStateNamespaceId', frozen.playable_state_namespace_id,
        'playableStateScope', frozen.playable_state_scope,
        'lifecycleEpoch', frozen.lifecycle_epoch,
        'terminationRequestId', frozen.termination_request_id,
        'registryRevision', frozen.registry_revision,
        'artifactDigest', frozen.artifact_digest,
        'requiredOwners', frozen.required_owners)::TEXT, 'UTF8');
    session_ack := convert_from(gs_ack.evidence_bytes, 'UTF8')::JSONB;
    IF session_ack IS DISTINCT FROM jsonb_build_object(
        'schema', 'gs-run-owned-first-open-cleanup-ack/v1',
        'namespace', association.canonical_target_namespace,
        'canonicalGameInstanceId', association.canonical_game_instance_id,
        'terminationRequestId', frozen.termination_request_id,
        'worldSnapshotDigest', 'sha256:' || encode(sha256(snapshot_bytes), 'hex'),
        'closedPointerId', session_ack->'closedPointerId',
        'closedPointerVersion', h.owner_pointer_version + 1,
        'drainedRuntimeVersion', session_ack->'drainedRuntimeVersion',
        'fixtureProvenanceDigest', association.fixture_provenance_digest)
        OR (jsonb_typeof(session_ack->'closedPointerId') = 'number'
            AND session_ack->>'closedPointerId' ~ '^[1-9][0-9]{0,18}$'
            AND jsonb_typeof(session_ack->'drainedRuntimeVersion') = 'number'
            AND session_ack->>'drainedRuntimeVersion' ~ '^[1-9][0-9]{0,18}$') IS NOT TRUE
        OR gs_ack.evidence_bytes IS DISTINCT FROM convert_to(session_ack::TEXT, 'UTF8')
        OR gs_ack.evidence_digest IS DISTINCT FROM 'sha256:' || encode(sha256(gs_ack.evidence_bytes), 'hex') THEN
        RAISE EXCEPTION 'Placement cleanup requires the exact committed Game Session cleanup acknowledgement'
            USING ERRCODE = '23514';
    END IF;

    SELECT count(*) INTO location_count FROM character_location l
    WHERE l.world_instance_id = lifecycle.id
        OR l.canonical_game_instance_id = association.canonical_game_instance_id;
    SELECT count(*) INTO operation_count FROM world_canonical_initial_player_location_operation o
    WHERE o.world_instance_id = lifecycle.id
        OR o.canonical_game_instance_id = association.canonical_game_instance_id;
    IF location_count = 0 AND operation_count = 0 THEN
        RETURN jsonb_build_object('disposition', 'ABSENT');
    END IF;
    IF location_count <> 1 OR operation_count <> 1 THEN
        RAISE EXCEPTION 'Fixture placement cleanup found additional or incomplete location state'
            USING ERRCODE = '23514';
    END IF;

    SELECT l.* INTO STRICT location_row FROM character_location l
    WHERE l.world_instance_id = lifecycle.id
        AND l.canonical_game_instance_id = association.canonical_game_instance_id;
    SELECT o.* INTO STRICT operation_row FROM world_canonical_initial_player_location_operation o
    WHERE o.world_instance_id = lifecycle.id
        AND o.canonical_game_instance_id = association.canonical_game_instance_id
        AND o.operation_id = location_row.initial_location_operation_id;
    request := convert_from(operation_row.request_bytes, 'UTF8')::JSONB;
    result := convert_from(operation_row.result_bytes, 'UTF8')::JSONB;
    IF operation_row.outcome IS DISTINCT FROM 'APPLIED'
        OR operation_row.canonical_tenant_id IS DISTINCT FROM association.canonical_tenant_id
        OR operation_row.playable_state_namespace_id IS DISTINCT FROM association.playable_state_namespace_id
        OR request->>'schema' IS DISTINCT FROM 'world-canonical-initial-player-location-request/v3'
        OR request->'fixturePolicySeal' IS DISTINCT FROM jsonb_build_object(
            'operationUuid', association.control_plane_request_id,
            'evidenceDigest', association.fixture_provenance_digest)
        OR request->'activeLifecycleEvidence' IS DISTINCT FROM
            convert_from(operation_row.original_lifecycle_evidence_bytes, 'UTF8')::JSONB
        OR request->'activeLifecycleEvidence'->>'lifecycleStatus' IS DISTINCT FROM 'ACTIVE'
        OR request->'activeLifecycleEvidence'->>'preparationInputDigest' IS DISTINCT FROM association.preparation_input_digest
        OR request->'activeLifecycleEvidence'->>'lifecycleEpoch' IS DISTINCT FROM intent.expected_lifecycle_epoch::TEXT
        OR request->'activeLifecycleEvidence'->>'rowVersion' IS DISTINCT FROM intent.expected_row_version::TEXT
        OR request->'fixtureInitialRoom'->>'worldInstanceId' IS DISTINCT FROM lifecycle.id::TEXT
        OR request->'fixtureInitialRoom'->>'roomTemplateId' IS DISTINCT FROM location_row.initial_room_template_id::TEXT
        OR request->'fixtureInitialRoom'->>'runtimeRoomInstanceId' IS DISTINCT FROM location_row.runtime_room_instance_id::TEXT
        OR result->>'schema' IS DISTINCT FROM 'world-canonical-initial-player-location-result/v1'
        OR result->>'requestBytesBase64' IS DISTINCT FROM replace(encode(operation_row.request_bytes, 'base64'), E'\n', '')
        OR result->>'runtimeRoomInstanceId' IS DISTINCT FROM location_row.runtime_room_instance_id::TEXT
        OR result->'startLocation' IS DISTINCT FROM jsonb_build_object(
            'tenantId', association.canonical_tenant_id::TEXT,
            'versionId', association.canonical_version_id::TEXT,
            'roomTemplateId', location_row.initial_room_template_id::TEXT)
        OR operation_row.request_digest IS DISTINCT FROM 'sha256:' || encode(sha256(operation_row.request_bytes), 'hex')
        OR operation_row.result_digest IS DISTINCT FROM 'sha256:' || encode(sha256(operation_row.result_bytes), 'hex')
        OR location_row.initial_location_request_digest IS DISTINCT FROM operation_row.request_digest
        OR location_row.canonical_account_id::TEXT IS DISTINCT FROM request->>'canonicalAccountId'
        OR location_row.character_id::TEXT IS DISTINCT FROM request->>'characterId'
        OR location_row.entity_assignment_operation_id::TEXT IS DISTINCT FROM request->>'entityAssignmentOperationId'
        OR location_row.entity_assignment_digest::TEXT IS DISTINCT FROM request->>'entityAssignmentDigest'
        OR location_row.entity_created_origin IS NOT NULL
        OR location_row.initial_lifecycle_evidence_bytes IS DISTINCT FROM operation_row.original_lifecycle_evidence_bytes
        OR location_row.initial_lifecycle_evidence_digest IS DISTINCT FROM
            'sha256:' || encode(sha256(location_row.initial_lifecycle_evidence_bytes), 'hex')
        OR location_row.active_lifecycle_epoch IS DISTINCT FROM intent.expected_lifecycle_epoch
        OR location_row.row_version <> 0
        OR location_row.runtime_room_instance_id IS DISTINCT FROM location_row.initial_runtime_room_instance_id
        OR location_row.initial_admission_hold_id IS DISTINCT FROM h.hold_id
        OR location_row.initial_admission_hold_fence IS DISTINCT FROM h.hold_fence
        OR location_row.initial_admission_request_id IS DISTINCT FROM h.initial_admission_request_id
        OR location_row.initial_admission_request_digest IS DISTINCT FROM h.request_digest
        OR location_row.initial_admission_owner_proof_id IS DISTINCT FROM h.owner_proof_id
        OR location_row.initial_admission_owner_proof_digest IS DISTINCT FROM h.owner_proof_digest
        OR location_row.pointer_audit_id IS DISTINCT FROM h.owner_pointer_audit_id
        OR location_row.pointer_version IS DISTINCT FROM h.owner_pointer_version THEN
        RAISE EXCEPTION 'Fixture placement cleanup requires the exact original APPLIED v3 location and first OPEN'
            USING ERRCODE = '23514';
    END IF;

    RETURN jsonb_build_object(
        'disposition', 'RETAINED_FENCED_INITIAL_LOCATION',
        'operationId', operation_row.operation_id,
        'requestDigest', operation_row.request_digest,
        'resultDigest', operation_row.result_digest,
        'locationRowDigest', 'sha256:' || encode(sha256(convert_to(to_jsonb(location_row)::TEXT, 'UTF8')), 'hex'));
END;
$$;
REVOKE ALL ON FUNCTION world_fixture_placement_cleanup_disposition(
    world_canonical_instance_association, world_instance, world_runtime_termination_owner_snapshot) FROM PUBLIC;

-- Keep the existing writer, immutable acknowledgements, exact topology permits and v1
-- manifest behavior. Change only the World frozen-family selection and v2 disposition.
DO $migration$
DECLARE
    definition TEXT;
    patch RECORD;
BEGIN
    SELECT pg_get_functiondef(
        '"${serviceSchema}".world_cleanup_run_owned_fixed_preset(uuid,varchar,uuid,uuid,varchar,bigint,varchar,bigint,varchar,bigint,bigint)'::REGPROCEDURE)
        INTO STRICT definition;
    FOR patch IN SELECT * FROM (VALUES
        ($anchor$    evidence BYTEA;$anchor$, $replacement$    evidence BYTEA;
    placement_cleanup BOOLEAN;
    placement_disposition JSONB;$replacement$),
        ($anchor$    IF NOT FOUND OR (SELECT count(*) FROM jsonb_array_elements(frozen.required_owners) member$anchor$,
         $replacement$    IF NOT FOUND THEN
        RAISE EXCEPTION 'Exact frozen registered World cleanup contract required' USING ERRCODE='23514';
    END IF;
    placement_cleanup := EXISTS (
        SELECT 1 FROM jsonb_array_elements(frozen.required_owners) member
        CROSS JOIN LATERAL jsonb_array_elements(member->'families') family
        WHERE member->>'ownerId'=world_owner AND family->>'familyId'='character_location'
    );
    IF (SELECT count(*) FROM jsonb_array_elements(frozen.required_owners) member$replacement$),
        ($anchor$                        'operation','world-cleanup-run-owned-fixed-preset/v1',
                        'requestIdentity','world-runtime-termination-snapshot/v1',
                        'acknowledgement','world-run-owned-fixed-preset-cleanup-ack/v1',
                        'retention','world-run-owned-fixed-preset-retain-provenance/v1'))
                = ARRAY['region_instance','room_instance','room_instance_exit','world_instance','zone_instance']
            AND jsonb_array_length(member->'families')=5$anchor$,
         $replacement$                        'operation', CASE WHEN placement_cleanup THEN 'world-cleanup-run-owned-fixed-preset/v2'
                            ELSE 'world-cleanup-run-owned-fixed-preset/v1' END,
                        'requestIdentity','world-runtime-termination-snapshot/v1',
                        'acknowledgement', CASE WHEN placement_cleanup THEN 'world-run-owned-fixed-preset-cleanup-ack/v2'
                            ELSE 'world-run-owned-fixed-preset-cleanup-ack/v1' END,
                        'retention', CASE WHEN placement_cleanup THEN 'world-run-owned-fixed-preset-retain-fenced-placement/v2'
                            ELSE 'world-run-owned-fixed-preset-retain-provenance/v1' END))
                = CASE WHEN placement_cleanup THEN
                    ARRAY['character_location','region_instance','room_instance','room_instance_exit','world_instance','zone_instance']
                    ELSE ARRAY['region_instance','room_instance','room_instance_exit','world_instance','zone_instance'] END
            AND jsonb_array_length(member->'families') = CASE WHEN placement_cleanup THEN 6 ELSE 5 END$replacement$),
        ($anchor$    evidence := convert_to(jsonb_build_object('schema','world-run-owned-fixed-preset-cleanup-ack/v1',$anchor$,
         $replacement$    IF placement_cleanup THEN
        placement_disposition := world_fixture_placement_cleanup_disposition(association, lifecycle, frozen);
    END IF;
    evidence := convert_to((jsonb_build_object('schema', CASE WHEN placement_cleanup
        THEN 'world-run-owned-fixed-preset-cleanup-ack/v2' ELSE 'world-run-owned-fixed-preset-cleanup-ack/v1' END,$replacement$),
        ($anchor$        'retainedLifecycle',true,'deletedTopology',topology)::TEXT,'UTF8');$anchor$,
         $replacement$        'retainedLifecycle',true,'deletedTopology',topology)
        || CASE WHEN placement_cleanup THEN jsonb_build_object('characterLocation', placement_disposition)
            ELSE '{}'::JSONB END)::TEXT,'UTF8');$replacement$),
        ($anchor$        OR EXISTS (SELECT 1 FROM character_location l
        WHERE l.world_instance_id=p_world_row OR l.canonical_game_instance_id=p_instance)
        OR EXISTS (SELECT 1 FROM world_canonical_initial_player_location_operation l
            WHERE l.world_instance_id=p_world_row OR l.canonical_game_instance_id=p_instance)$anchor$,
         $replacement$        OR (NOT placement_cleanup AND (EXISTS (SELECT 1 FROM character_location l
            WHERE l.world_instance_id=p_world_row OR l.canonical_game_instance_id=p_instance)
            OR EXISTS (SELECT 1 FROM world_canonical_initial_player_location_operation l
                WHERE l.world_instance_id=p_world_row OR l.canonical_game_instance_id=p_instance)))$replacement$)
    ) AS edits(anchor, replacement) LOOP
        IF (length(definition) - length(replace(definition, patch.anchor, ''))) / length(patch.anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact World fixture cleanup guard expression';
        END IF;
        definition := replace(definition, patch.anchor, patch.replacement);
    END LOOP;
    EXECUTE definition;
END;
$migration$;

DO $migration$
DECLARE
    installed_definition TEXT;
    catalog_definition TEXT;
    installed_anchor TEXT := $anchor$AND script='V1070.8__run_owned_fixture_initial_player_location.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070.5' AND version IS DISTINCT FROM '1070.6' AND version IS DISTINCT FROM '1070.7' AND version IS DISTINCT FROM '1070.8'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070.8','V1070.8__run_owned_fixture_initial_player_location.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World V1070.8 catalog installation marker and history predicate';
    END IF;
    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070.8__run_owned_fixture_initial_player_location.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.9'
        AND script='V1070.9__world_run_owned_fixture_placement_cleanup.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070.5' AND version IS DISTINCT FROM '1070.6' AND version IS DISTINCT FROM '1070.7' AND version IS DISTINCT FROM '1070.8' AND version IS DISTINCT FROM '1070.9'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.9','V1070.9__world_run_owned_fixture_placement_cleanup.sql'$replacement$);
END;
$migration$;

INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
