-- Retain fixture placement in the same protected operation and location tables. The fixture
-- source binds the installed fixed preset instead of a Human capture and start-location proof.
-- [jooq ignore start]
CREATE FUNCTION world_validate_fixture_initial_location(
    placement JSONB, evidence_bytes BYTEA, instance_id BIGINT)
RETURNS JSONB LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}"
AS $$
DECLARE
    a world_canonical_instance_association%ROWTYPE;
    w world_instance%ROWTYPE;
    owner_evidence JSONB := convert_from(evidence_bytes, 'UTF8')::JSONB;
    lifecycle_request_bytes BYTEA := decode(owner_evidence->>'requestBytesBase64', 'base64');
    lifecycle_envelope JSONB := convert_from(lifecycle_request_bytes, 'UTF8')::JSONB;
    lifecycle_request JSONB := lifecycle_envelope->'request';
    starter_template CONSTANT UUID := 'c6058518-f9e0-3f26-9b05-2bc786095089';
    canonical_fields TEXT;
BEGIN
    SELECT owner.* INTO a
    FROM world_canonical_instance_association owner
    WHERE owner.world_instance_id = instance_id
        AND owner.canonical_game_instance_id::TEXT = placement->>'canonicalGameInstanceId'
        AND owner.schema_version = 3 AND owner.canonical_authority_kind = 'RUN_OWNED_FIXTURE'
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Fixture placement requires its exact retained World association' USING ERRCODE = '23514';
    END IF;
    SELECT instance.* INTO STRICT w FROM world_instance instance WHERE instance.id = a.world_instance_id FOR UPDATE;

    IF w.status IS DISTINCT FROM 'ACTIVE' OR w.canonical_authority_kind IS DISTINCT FROM 'RUN_OWNED_FIXTURE'
        OR w.canonical_game_instance_id IS DISTINCT FROM a.canonical_game_instance_id
        OR w.tenant_id IS DISTINCT FROM a.local_tenant_key
        OR w.game_instance_id IS DISTINCT FROM a.private_game_instance_key
        OR w.version_id IS DISTINCT FROM a.local_version_key
        OR w.fixture_provenance_digest IS DISTINCT FROM a.fixture_provenance_digest
        OR ('sha256:' || w.run_owned_fixture_binding_sha256) IS DISTINCT FROM a.preparation_input_digest
        OR placement->>'canonicalTenantId' IS DISTINCT FROM a.canonical_tenant_id::TEXT
        OR placement->>'realmId' IS DISTINCT FROM a.canonical_realm_id::TEXT
        OR placement->>'worldSlug' IS DISTINCT FROM a.canonical_world_slug
        OR placement->>'playableStateNamespaceId' IS DISTINCT FROM a.playable_state_namespace_id::TEXT
        OR placement->>'playableStateScope' IS DISTINCT FROM a.playable_state_scope
        OR placement->>'catalogRevision' IS DISTINCT FROM a.catalog_revision::TEXT
        OR placement->'fixturePolicySeal' IS DISTINCT FROM jsonb_build_object(
            'operationUuid', a.control_plane_request_id, 'evidenceDigest', a.fixture_provenance_digest)
        OR placement->'activeLifecycleEvidence' IS DISTINCT FROM owner_evidence
        OR owner_evidence IS DISTINCT FROM jsonb_build_object(
            'schema', 'world-run-owned-fixture-lifecycle-evidence/v1',
            'requestBytesBase64', replace(encode(lifecycle_request_bytes, 'base64'), E'\n', ''),
            'fixtureProvenanceDigest', a.fixture_provenance_digest,
            'preparationInputDigest', a.preparation_input_digest,
            'lifecycleStatus', w.status,
            'lifecycleEpoch', w.lifecycle_epoch::TEXT,
            'rowVersion', w.row_version::TEXT)
        OR lifecycle_envelope IS DISTINCT FROM jsonb_build_object(
            'schema', 'world-canonical-instance-lifecycle-read-request/v1',
            'request', jsonb_build_object(
                'schemaVersion', 1, 'readRequestId', lifecycle_request->>'readRequestId',
                'targetNamespace', a.canonical_target_namespace,
                'canonicalTenantId', a.canonical_tenant_id::TEXT,
                'worldSlug', a.canonical_world_slug,
                'canonicalGameInstanceId', a.canonical_game_instance_id::TEXT,
                'playableStateNamespaceId', a.playable_state_namespace_id::TEXT,
                'playableStateScope', a.playable_state_scope,
                'publicProduction', a.public_production,
                'controlPlaneRequestId', a.control_plane_request_id,
                'canonicalVersionId', a.canonical_version_id::TEXT,
                'expectedDescriptorRequestDigest', a.descriptor_request_digest,
                'expectedDescriptorResultDigest', a.descriptor_result_digest,
                'expectedReleaseAttestationDigest', a.fixture_provenance_digest))
        OR (lifecycle_request->>'readRequestId' ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
            AND lifecycle_request->>'readRequestId' <> '00000000-0000-0000-0000-000000000000') IS NOT TRUE THEN
        RAISE EXCEPTION 'Fixture placement differs from the retained ACTIVE lifecycle or policy seal' USING ERRCODE = '23514';
    END IF;

    -- Both closed objects have only flat JSON scalar fields. Compare the sorted, compact
    -- encoding with the retained bytes, including the inner lifecycle request.
    SELECT string_agg(to_jsonb(key)::TEXT || ':' || value::TEXT, ',' ORDER BY key COLLATE "C")
        INTO canonical_fields FROM jsonb_each(lifecycle_request);
    IF lifecycle_request_bytes IS DISTINCT FROM convert_to(
        '{"request":{' || canonical_fields || '},"schema":"world-canonical-instance-lifecycle-read-request/v1"}',
        'UTF8') THEN
        RAISE EXCEPTION 'Fixture placement lifecycle request bytes are not canonical' USING ERRCODE = '23514';
    END IF;
    SELECT string_agg(to_jsonb(key)::TEXT || ':' || value::TEXT, ',' ORDER BY key COLLATE "C")
        INTO canonical_fields FROM jsonb_each(owner_evidence);
    IF evidence_bytes IS DISTINCT FROM convert_to('{' || canonical_fields || '}', 'UTF8') THEN
        RAISE EXCEPTION 'Fixture placement lifecycle evidence bytes are not canonical' USING ERRCODE = '23514';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM world_run_owned_fixture_activation activation
        JOIN world_canonical_instance_preparation p
            ON p.world_instance_id = activation.world_instance_id
            AND p.canonical_game_instance_id = activation.canonical_game_instance_id
        JOIN world_canonical_instance_topology_identity m
            ON m.world_instance_id = p.world_instance_id
            AND m.canonical_game_instance_id = p.canonical_game_instance_id
            AND m.family = 'ROOM' AND m.template_id = starter_template
        JOIN room_instance r
            ON r.id = m.runtime_row_id AND r.room_instance_row_id = m.runtime_room_instance_id
            AND r.id = m.runtime_room_instance_id AND r.template_room_id = m.template_private_row_key
        JOIN region_instance ri ON ri.id = r.region_instance_id
        JOIN zone_instance zi ON zi.id = r.zone_instance_id AND zi.region_instance_id = ri.id
        JOIN world_canonical_instance_topology_identity zm
            ON zm.world_instance_id = m.world_instance_id
            AND zm.canonical_game_instance_id = m.canonical_game_instance_id
            AND zm.family = 'ZONE' AND zm.runtime_row_id = zi.id
            AND zm.runtime_identity = zi.canonical_zone_instance_id
            AND zm.template_private_row_key = zi.template_zone_id
        JOIN world_canonical_instance_topology_identity rm
            ON rm.world_instance_id = m.world_instance_id
            AND rm.canonical_game_instance_id = m.canonical_game_instance_id
            AND rm.family = 'REGION' AND rm.runtime_row_id = ri.id
            AND rm.runtime_identity = ri.canonical_region_instance_id
        WHERE activation.world_instance_id = w.id AND activation.canonical_game_instance_id = a.canonical_game_instance_id
            AND activation.fixture_binding_sha256 = w.run_owned_fixture_binding_sha256
            AND activation.result_lifecycle_epoch = w.lifecycle_epoch
            AND activation.result_row_version = w.row_version
            AND activation.activation_inserted_full_xid IS DISTINCT FROM pg_current_xact_id_if_assigned()
            AND p.fixed_preset_id = 'firemud-demo-topology-v1'
            AND p.input_json::JSONB->>'lifecycleBindingDigest' = a.preparation_input_digest
            AND p.input_json::JSONB->>'fixturePolicyEvidenceDigest' = a.fixture_provenance_digest
            AND r.tenant_id = w.tenant_id AND r.game_instance_id = w.game_instance_id
            AND zi.tenant_id = w.tenant_id AND zi.game_instance_id = w.game_instance_id
            AND ri.world_instance_id = w.id AND ri.tenant_id = w.tenant_id AND ri.game_instance_id = w.game_instance_id
            AND ri.operational_region_id <> ri.canonical_region_instance_id
            AND ri.operational_region_id <> '00000000-0000-0000-0000-000000000000'::UUID
            AND ri.canonical_region_instance_id <> '00000000-0000-0000-0000-000000000000'::UUID
            AND placement->'fixtureInitialRoom' = jsonb_build_object(
                'worldInstanceId', w.id::TEXT, 'roomTemplateId', starter_template::TEXT,
                'roomRowId', r.id::TEXT, 'runtimeRoomInstanceId', r.room_instance_row_id::TEXT,
                'canonicalRegionId', ri.canonical_region_instance_id::TEXT,
                'operationalRegionId', ri.operational_region_id::TEXT)
    ) THEN
        RAISE EXCEPTION 'Fixture placement lacks its exact activated starter ROOM, ZONE, and REGION'
            USING ERRCODE = '23514';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM initial_admission_bind_hold h
        WHERE h.hold_id::TEXT = placement->>'initialAdmissionHoldId'
            AND h.hold_fence::TEXT = placement->>'initialAdmissionHoldFence'
            AND h.tenant_id = w.tenant_id AND h.game_instance_id = w.game_instance_id
            AND h.version_id = w.version_id AND h.active_lifecycle_epoch = w.lifecycle_epoch
            AND h.realm_uuid = a.canonical_realm_id
            AND h.playable_state_namespace_uuid = a.playable_state_namespace_id
            AND h.playable_state_scope = a.playable_state_scope
            AND h.canonical_target_namespace = a.canonical_target_namespace
            AND h.canonical_tenant_id = a.canonical_tenant_id
            AND h.canonical_world_slug = a.canonical_world_slug
            AND h.canonical_game_instance_id = a.canonical_game_instance_id
            AND h.canonical_version_id = a.canonical_version_id
            AND h.status = 'COMMITTED'
            AND h.hold_binding_digest = 'sha256:' || encode(sha256(h.canonical_request_bytes), 'hex')
            AND h.canonical_owner_proof_digest = 'sha256:' || encode(sha256(h.canonical_owner_proof_bytes), 'hex')
            AND h.initial_admission_origin = placement->>'initialAdmissionOrigin'
            AND h.initial_admission_request_id = placement->>'initialAdmissionRequestId'
            AND h.request_digest = placement->>'initialAdmissionRequestDigest'
            AND h.expected_catalog_revision = a.catalog_revision
            AND h.owner_proof_id = placement->>'initialAdmissionOwnerProofId'
            AND h.owner_proof_digest = placement->>'initialAdmissionOwnerProofDigest'
            AND h.owner_pointer_audit_id = placement->>'pointerAuditId'
            AND h.owner_pointer_version::TEXT = placement->>'pointerVersion'
    ) THEN
        RAISE EXCEPTION 'Fixture placement lacks its exact retained COMMITTED hold and terminal'
            USING ERRCODE = '23514';
    END IF;

    RETURN owner_evidence || jsonb_build_object(
        'request', lifecycle_request,
        'startLocation', jsonb_build_object('tenantId', a.canonical_tenant_id::TEXT,
            'versionId', a.canonical_version_id::TEXT, 'roomTemplateId', starter_template::TEXT),
        'runtimeRoomInstanceId', placement->'fixtureInitialRoom'->>'runtimeRoomInstanceId');
END;
$$;
REVOKE ALL ON FUNCTION world_validate_fixture_initial_location(JSONB, BYTEA, BIGINT) FROM PUBLIC;

-- Amend the exact existing guard expressions. The request/result digests, Human actor origins,
-- common hold checks, canonical result encoder, atomicity and immutable history remain enforced.
DO $migration$
DECLARE
    definition TEXT;
    patch RECORD;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_guard_initial_location_operation()'::REGPROCEDURE)
        INTO STRICT definition;
    FOR patch IN SELECT * FROM (VALUES
        ($anchor$    IF TG_OP = 'INSERT' AND EXISTS (
        SELECT 1 FROM "${serviceSchema}".world_canonical_instance_association a
        WHERE (a.world_instance_id = NEW.world_instance_id
            OR a.canonical_game_instance_id = NEW.canonical_game_instance_id)
            AND a.schema_version = 3
            AND a.canonical_authority_kind = 'RUN_OWNED_FIXTURE') THEN
        RAISE EXCEPTION 'Run-owned fixture initial-location placement is disabled'
            USING ERRCODE = '23514';
    END IF;
$anchor$, $replacement$$replacement$),
        ($anchor$    request JSONB;$anchor$, $replacement$    request JSONB;
    lifecycle JSONB;
    fixture BOOLEAN;
    fixture_request_bytes BYTEA;$replacement$),
        ($anchor$    result := convert_from(NEW.result_bytes, 'UTF8')::JSONB;$anchor$, $replacement$    result := convert_from(NEW.result_bytes, 'UTF8')::JSONB;
    fixture := request->>'schema' IS NOT DISTINCT FROM 'world-canonical-initial-player-location-request/v3';$replacement$),
        ($anchor$('world-canonical-initial-player-location-request/v1','world-canonical-initial-player-location-request/v2'))$anchor$, $replacement$('world-canonical-initial-player-location-request/v1','world-canonical-initial-player-location-request/v2',
            'world-canonical-initial-player-location-request/v3'))$replacement$),
        ($anchor$WHERE p.key <> 'activeLifecycleEvidence' AND p.key <> 'entityCreatedOrigin'$anchor$, $replacement$WHERE p.key <> 'activeLifecycleEvidence' AND p.key <> 'entityCreatedOrigin'
                AND (NOT fixture OR p.key NOT IN ('fixturePolicySeal', 'fixtureInitialRoom'))$replacement$),
        ($anchor$(request->>'schema' = 'world-canonical-initial-player-location-request/v1'
                AND (SELECT count(*) FROM jsonb_object_keys(request)) = 23$anchor$, $replacement$((fixture OR request->>'schema' = 'world-canonical-initial-player-location-request/v1')
                AND (SELECT count(*) FROM jsonb_object_keys(request)) = CASE WHEN fixture THEN 25 ELSE 23 END
                AND (NOT fixture OR request ?& ARRAY['fixturePolicySeal', 'fixtureInitialRoom'])$replacement$),
        ($anchor$    IF NOT EXISTS (
        SELECT 1 FROM "${serviceSchema}".world_canonical_instance_association a
        WHERE a.canonical_game_instance_id = NEW.canonical_game_instance_id
            AND a.world_instance_id = NEW.world_instance_id
            AND a.canonical_tenant_id = NEW.canonical_tenant_id
            AND a.playable_state_namespace_id = NEW.playable_state_namespace_id
    ) THEN$anchor$, $replacement$    lifecycle := request->'activeLifecycleEvidence';
    IF fixture THEN
        lifecycle := "${serviceSchema}".world_validate_fixture_initial_location(
            request, NEW.original_lifecycle_evidence_bytes, NEW.world_instance_id);
        SELECT convert_to('{' || string_agg(to_jsonb(field.key)::TEXT || ':' ||
            CASE WHEN jsonb_typeof(field.value) = 'object' THEN
                (SELECT '{' || string_agg(to_jsonb(child.key)::TEXT || ':' || child.value::TEXT,
                    ',' ORDER BY child.key COLLATE "C") || '}' FROM jsonb_each(field.value) child)
            ELSE field.value::TEXT END, ',' ORDER BY field.key COLLATE "C") || '}', 'UTF8')
        INTO fixture_request_bytes FROM jsonb_each(request) field;
        IF NEW.request_bytes IS DISTINCT FROM fixture_request_bytes THEN
            RAISE EXCEPTION 'Fixture placement request bytes are not canonical' USING ERRCODE = '23514';
        END IF;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM "${serviceSchema}".world_canonical_instance_association a
        WHERE a.canonical_game_instance_id = NEW.canonical_game_instance_id
            AND a.world_instance_id = NEW.world_instance_id
            AND a.canonical_tenant_id = NEW.canonical_tenant_id
            AND a.playable_state_namespace_id = NEW.playable_state_namespace_id
            AND (fixture OR a.canonical_authority_kind IS DISTINCT FROM 'RUN_OWNED_FIXTURE')
    ) THEN$replacement$),
        ($anchor$(request->'activeLifecycleEvidence'->'startLocation')$anchor$, $replacement$(lifecycle->'startLocation')$replacement$),
        ($anchor$request->'activeLifecycleEvidence'->>'runtimeRoomInstanceId' THEN$anchor$, $replacement$lifecycle->>'runtimeRoomInstanceId' THEN$replacement$)
    ) AS edits(anchor, replacement) LOOP
        IF (length(definition) - length(replace(definition, patch.anchor, ''))) / length(patch.anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact world_guard_initial_location_operation guard expression';
        END IF;
        definition := replace(definition, patch.anchor, patch.replacement);
    END LOOP;
    EXECUTE definition;
END;
$migration$;

DO $migration$
DECLARE
    definition TEXT;
    patch RECORD;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_guard_initial_character_location()'::REGPROCEDURE)
        INTO STRICT definition;
    FOR patch IN SELECT * FROM (VALUES
        ($anchor$    IF TG_OP = 'INSERT' AND EXISTS (
        SELECT 1 FROM "${serviceSchema}".world_canonical_instance_association a
        WHERE (a.world_instance_id = NEW.world_instance_id
            OR a.canonical_game_instance_id = NEW.canonical_game_instance_id)
            AND a.schema_version = 3
            AND a.canonical_authority_kind = 'RUN_OWNED_FIXTURE') THEN
        RAISE EXCEPTION 'Run-owned fixture initial-character placement is disabled'
            USING ERRCODE = '23514';
    END IF;
$anchor$, $replacement$$replacement$),
        ($anchor$    lifecycle JSONB;$anchor$, $replacement$    lifecycle JSONB;
    fixture BOOLEAN;$replacement$),
        ($anchor$    lifecycle := convert_from(NEW.initial_lifecycle_evidence_bytes, 'UTF8')::JSONB;$anchor$, $replacement$    fixture := request->>'schema' IS NOT DISTINCT FROM 'world-canonical-initial-player-location-request/v3';
    IF fixture THEN
        IF NEW.initial_lifecycle_evidence_bytes IS DISTINCT FROM operation_row.original_lifecycle_evidence_bytes THEN
            RAISE EXCEPTION 'Fixture location differs from its retained lifecycle bytes' USING ERRCODE = '23514';
        END IF;
        lifecycle := "${serviceSchema}".world_validate_fixture_initial_location(
            request, NEW.initial_lifecycle_evidence_bytes, NEW.world_instance_id);
    ELSE
        lifecycle := convert_from(NEW.initial_lifecycle_evidence_bytes, 'UTF8')::JSONB;
    END IF;$replacement$),
        ($anchor$OR (request->'activeLifecycleEvidence' #- '{request,readRequestId}')
            IS DISTINCT FROM (lifecycle #- '{request,readRequestId}')$anchor$, $replacement$OR (NOT fixture AND (request->'activeLifecycleEvidence' #- '{request,readRequestId}')
            IS DISTINCT FROM (lifecycle #- '{request,readRequestId}'))$replacement$),
        ($anchor$OR lifecycle->>'schema' IS DISTINCT FROM 'world-canonical-instance-lifecycle-evidence/v1'$anchor$, $replacement$OR (NOT fixture AND lifecycle->>'schema' IS DISTINCT FROM 'world-canonical-instance-lifecycle-evidence/v1')$replacement$),
        ($anchor$        JOIN "${serviceSchema}".world_canonical_preparation_start_location s$anchor$, $replacement$        LEFT JOIN "${serviceSchema}".world_canonical_preparation_start_location s$replacement$),
        ($anchor$            AND m.family = 'ROOM' AND m.template_id = s.room_template_id
            AND m.runtime_room_instance_id = s.runtime_room_instance_id
        JOIN "${serviceSchema}".room_instance r
            ON r.id = m.runtime_row_id AND r.room_instance_row_id = s.runtime_room_instance_id$anchor$, $replacement$            AND m.family = 'ROOM'
            AND m.template_id = NEW.initial_room_template_id
            AND m.runtime_room_instance_id = NEW.initial_runtime_room_instance_id
        JOIN "${serviceSchema}".room_instance r
            ON r.id = m.runtime_row_id AND r.room_instance_row_id = m.runtime_room_instance_id$replacement$),
        ($anchor$            AND s.canonical_tenant_id = NEW.canonical_tenant_id
            AND s.canonical_version_id = NEW.canonical_version_id
            AND s.room_template_id = NEW.initial_room_template_id
            AND s.runtime_room_instance_id = NEW.initial_runtime_room_instance_id$anchor$, $replacement$            AND (fixture OR (a.canonical_authority_kind IS DISTINCT FROM 'RUN_OWNED_FIXTURE'
                AND s.canonical_tenant_id = NEW.canonical_tenant_id
                AND s.canonical_version_id = NEW.canonical_version_id
                AND s.room_template_id = NEW.initial_room_template_id
                AND s.runtime_room_instance_id = NEW.initial_runtime_room_instance_id))$replacement$)
    ) AS edits(anchor, replacement) LOOP
        IF (length(definition) - length(replace(definition, patch.anchor, ''))) / length(patch.anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact world_guard_initial_character_location guard expression';
        END IF;
        definition := replace(definition, patch.anchor, patch.replacement);
    END LOOP;
    EXECUTE definition;
END;
$migration$;

DO $migration$
DECLARE
    definition TEXT;
    patch RECORD;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_require_initial_location_operation_result()'::REGPROCEDURE)
        INTO STRICT definition;
    FOR patch IN SELECT * FROM (VALUES
        ($anchor$    lifecycle := request->'activeLifecycleEvidence';$anchor$, $replacement$    lifecycle := request->'activeLifecycleEvidence';
    IF request->>'schema' = 'world-canonical-initial-player-location-request/v3' THEN
        -- The BEFORE guards already checked these bindings against retained owner rows.
        lifecycle := lifecycle || jsonb_build_object(
            'request', convert_from(decode(lifecycle->>'requestBytesBase64', 'base64'), 'UTF8')::JSONB->'request',
            'startLocation', jsonb_build_object(
                'roomTemplateId', request->'fixtureInitialRoom'->>'roomTemplateId',
                'tenantId', request->>'canonicalTenantId',
                'versionId', convert_from(decode(lifecycle->>'requestBytesBase64', 'base64'), 'UTF8')::JSONB
                    ->'request'->>'canonicalVersionId'),
            'runtimeRoomInstanceId', request->'fixtureInitialRoom'->>'runtimeRoomInstanceId');
    END IF;$replacement$)
    ) AS edits(anchor, replacement) LOOP
        IF (length(definition) - length(replace(definition, patch.anchor, ''))) / length(patch.anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact world_require_initial_location_operation_result guard expression';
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
    installed_anchor TEXT := $anchor$AND script='V1070.7__world_run_owned_fixed_preset_operational_region.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070.5' AND version IS DISTINCT FROM '1070.6' AND version IS DISTINCT FROM '1070.7'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070.7','V1070.7__world_run_owned_fixed_preset_operational_region.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World V1070.7 catalog installation marker and history predicate';
    END IF;
    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070.7__world_run_owned_fixed_preset_operational_region.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.8'
        AND script='V1070.8__run_owned_fixture_initial_player_location.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070.5' AND version IS DISTINCT FROM '1070.6' AND version IS DISTINCT FROM '1070.7' AND version IS DISTINCT FROM '1070.8'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.8','V1070.8__run_owned_fixture_initial_player_location.sql'$replacement$);
END;
$migration$;

INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
