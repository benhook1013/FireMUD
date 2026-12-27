-- World's publication and preparation evidence names the Account binding, the APPLIED result and the
-- affected set by digest. World still keeps each of them once, in world_draft_graph_application and the
-- frozen topology, and checks the digests against those rows. Worlds published before this version are
-- not converted (ADR 0185).
ALTER TABLE world_design_publication_terminal
    DROP COLUMN original_account_binding_bytes,
    DROP COLUMN applied_result_bytes;

-- [jooq ignore start]
-- The digest that Java gives a complete World affected set: one tab-separated line per tuple.
CREATE FUNCTION world_affected_tuples_digest(tuples JSONB) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
    SELECT 'sha256:' || encode(sha256(convert_to(coalesce(string_agg(line, E'\n' ORDER BY line COLLATE "C"), ''), 'UTF8')), 'hex')
    FROM (SELECT concat_ws(E'\t', entry->>'owner', entry->>'aggregateType', entry->>'aggregateId',
        entry->>'scopeType', entry->>'scopeId', entry->>'expectedEpoch') AS line
        FROM jsonb_array_elements(tuples) entry) lines;
$$;
REVOKE ALL ON FUNCTION world_affected_tuples_digest(JSONB) FROM PUBLIC;

CREATE OR REPLACE FUNCTION world_require_preparation_start_location(input jsonb, binding jsonb, capture uuid)
 RETURNS void
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path = pg_catalog, "${serviceSchema}"
AS $$
DECLARE
    frozen "${serviceSchema}".world_canonical_frozen_topology%ROWTYPE;
    receipt "${serviceSchema}".world_draft_start_location_receipt%ROWTYPE;
    application "${serviceSchema}".world_draft_graph_application%ROWTYPE;
    graph "${serviceSchema}".world_topology_draft_commit%ROWTYPE;
    evidence JSONB;
    selected JSONB;
    publication_request JSONB;
    retained JSONB;
    retained_version_state_epoch BIGINT;
BEGIN
    IF input->>'schemaVersion' = '3' THEN
        IF binding->>'schemaVersion' IS DISTINCT FROM '1'
            OR binding ? 'worldStartLocationEvidence' OR input ? 'worldStartLocationEvidenceBase64' THEN
            RAISE EXCEPTION 'V1 preparation cannot acquire selector evidence' USING ERRCODE = '23514';
        END IF;
        RETURN;
    END IF;
    IF input->>'schemaVersion' IS DISTINCT FROM '4'
        OR binding->>'schemaVersion' IS NULL
        OR binding->>'schemaVersion' NOT IN ('2', '3', '4')
        OR input->>'worldStartLocationEvidenceBase64' IS NULL
        OR jsonb_typeof(binding->'worldStartLocationEvidence') IS DISTINCT FROM 'object' THEN
        RAISE EXCEPTION 'V2 preparation requires original complete World selector evidence' USING ERRCODE = '23514';
    END IF;
    evidence := convert_from(decode(input->>'worldStartLocationEvidenceBase64', 'base64'), 'UTF8')::JSONB;
    selected := evidence->'request';
    retained := binding->'worldStartLocationEvidence';
    IF jsonb_typeof(retained->'request') IS DISTINCT FROM 'object'
        OR jsonb_typeof(retained->'request'->'versionStateEpoch') IS DISTINCT FROM 'number'
        OR retained->'request'->>'versionStateEpoch' !~ '^[1-9][0-9]*$' THEN
        RAISE EXCEPTION 'Retained full release selector epoch must be a canonical positive JSON number'
            USING ERRCODE = '23514';
    END IF;
    retained_version_state_epoch := (retained->'request'->>'versionStateEpoch')::BIGINT;
    SELECT * INTO STRICT frozen FROM "${serviceSchema}".world_canonical_frozen_topology WHERE capture_id=capture;
    publication_request := frozen.freeze_request_json::JSONB;
    IF evidence->>'schema' IS DISTINCT FROM 'world-published-start-location-evidence/v2'
        OR (SELECT count(*) FROM jsonb_object_keys(evidence)) <> 4
        OR selected IS DISTINCT FROM jsonb_set(
            retained->'request', '{versionStateEpoch}', to_jsonb(retained_version_state_epoch::TEXT), FALSE)
        OR (SELECT count(*) FROM jsonb_object_keys(selected)) <> 13
        OR selected->>'targetNamespace' IS DISTINCT FROM publication_request->>'targetNamespace'
        OR selected->>'canonicalTenantId' IS DISTINCT FROM publication_request->>'canonicalTenantId'
        OR selected->>'canonicalVersionId' IS DISTINCT FROM publication_request->>'canonicalVersionId'
        OR selected->>'intakeRequestId' IS DISTINCT FROM publication_request->>'intakeRequestId'
        OR selected->>'publicationFence' IS DISTINCT FROM publication_request->>'publicationFence'
        OR selected->>'publicationRequestId' IS DISTINCT FROM publication_request->>'publicationRequestId'
        OR selected->>'requestDigest' IS DISTINCT FROM publication_request->>'requestDigest'
        OR selected->>'versionStateEpoch' IS DISTINCT FROM publication_request->>'versionStateEpoch'
        OR selected->>'publishWorkflowId' IS DISTINCT FROM publication_request->>'publishWorkflowId'
        OR selected->>'appliedCommitId' IS DISTINCT FROM publication_request->>'appliedCommitId'
        OR selected->>'contentDigest' IS DISTINCT FROM publication_request->>'contentDigest'
        OR selected->>'digestSchemaVersion' IS DISTINCT FROM (CASE binding->>'schemaVersion'
            WHEN '2' THEN '3' WHEN '3' THEN '4' WHEN '4' THEN '4' ELSE NULL END)
        OR selected->>'digestSchemaVersion' IS DISTINCT FROM publication_request->>'digestSchemaVersion'
        OR selected->>'worldAffectedTuplesDigest' IS DISTINCT FROM
            world_affected_tuples_digest(publication_request->'suppliedOwnedAffectedTuples')
        OR decode(evidence->>'selectorReceiptBytesBase64','base64') IS DISTINCT FROM decode(retained->>'selectorReceiptBytes','base64')
        OR evidence->>'appliedResultDigest' IS DISTINCT FROM retained->>'appliedResultDigest' THEN
        RAISE EXCEPTION 'Preparation selector differs from complete frozen request or retained release bytes' USING ERRCODE = '23514';
    END IF;
    SELECT * INTO STRICT receipt FROM "${serviceSchema}".world_draft_start_location_receipt
        WHERE request_id=frozen.request_id AND commit_id=frozen.commit_id;
    SELECT * INTO STRICT application FROM "${serviceSchema}".world_draft_graph_application
        WHERE operation_id=receipt.operation_id AND request_id=receipt.request_id AND commit_id=receipt.commit_id
            AND authorization_fence_id=receipt.authorization_fence_id;
    SELECT * INTO STRICT graph FROM "${serviceSchema}".world_topology_draft_commit
        WHERE request_id=frozen.request_id AND commit_id=frozen.commit_id;
    IF receipt.target_namespace IS DISTINCT FROM selected->>'targetNamespace'
        OR receipt.canonical_tenant_id::TEXT IS DISTINCT FROM selected->>'canonicalTenantId'
        OR receipt.canonical_version_id::TEXT IS DISTINCT FROM selected->>'canonicalVersionId'
        OR receipt.binding_digest IS DISTINCT FROM graph.binding_digest
        OR receipt.graph_digest IS DISTINCT FROM ('sha256:' || frozen.graph_sha256)
        OR graph.graph_bytes IS DISTINCT FROM frozen.graph_bytes
        OR graph.binding_json IS DISTINCT FROM frozen.binding_json
        OR graph.owner_binding_json IS DISTINCT FROM frozen.owner_binding_json
        OR receipt.account_binding_bytes IS DISTINCT FROM application.account_binding_bytes
        OR receipt.account_binding_digest IS DISTINCT FROM application.account_binding_digest
        OR receipt.receipt_bytes IS DISTINCT FROM decode(evidence->>'selectorReceiptBytesBase64','base64')
        OR receipt.account_binding_digest IS DISTINCT FROM 'sha256:' || encode(sha256(receipt.account_binding_bytes),'hex')
        OR evidence->>'appliedResultDigest' IS DISTINCT FROM 'sha256:' || encode(sha256(application.result_bytes),'hex')
        OR convert_from(application.result_bytes,'UTF8')::JSONB->>'schema' IS DISTINCT FROM 'world-draft-graph-applied/v2'
        OR convert_from(application.result_bytes,'UTF8')::JSONB->>'status' IS DISTINCT FROM 'APPLIED'
        OR NOT EXISTS (SELECT 1 FROM "${serviceSchema}".world_authored_topology_identity m
            JOIN "${serviceSchema}".room r ON r.id=m.private_row_key
            WHERE m.request_id=frozen.request_id AND m.commit_id=frozen.commit_id AND m.family='ROOM'
                AND m.template_id=receipt.room_template_id AND m.canonical_tenant_id=receipt.canonical_tenant_id
                AND m.canonical_version_id=receipt.canonical_version_id AND m.target_namespace=receipt.target_namespace
                AND r.tenant_id=graph.local_tenant_key AND r.version_id=graph.local_version_key
                AND m.tenant_id=r.tenant_id AND m.version_id=r.version_id) THEN
        RAISE EXCEPTION 'Preparation selector lacks exact original Account/APPLIED/graph/ROOM evidence' USING ERRCODE = '23514';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION world_validate_publication_terminal()
 RETURNS trigger
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path = pg_catalog, "${serviceSchema}"
AS $$
DECLARE
    attempt "${serviceSchema}".world_design_publication_fence_attempt%ROWTYPE;
    owner_row "${serviceSchema}".world_design_publication_fence_owner%ROWTYPE;
    frozen "${serviceSchema}".world_canonical_frozen_topology%ROWTYPE;
    receipt "${serviceSchema}".world_draft_start_location_receipt%ROWTYPE;
    application "${serviceSchema}".world_draft_graph_application%ROWTYPE;
    graph "${serviceSchema}".world_topology_draft_commit%ROWTYPE;
    identity_row "${serviceSchema}".world_authored_version_identity%ROWTYPE;
    intake_row "${serviceSchema}".world_authored_source_intake%ROWTYPE;
    world_request JSONB;
    world_evidence JSONB;
    freeze_request JSONB;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'World publication terminal evidence is immutable' USING ERRCODE = '55000';
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed'
        OR current_setting('transaction_read_only') <> 'off' THEN
        RAISE EXCEPTION 'World publication terminal requires writable READ COMMITTED'
            USING ERRCODE = '23514';
    END IF;
    SELECT * INTO STRICT attempt FROM "${serviceSchema}".world_design_publication_fence_attempt
        WHERE publication_fence=NEW.publication_fence;
    SELECT * INTO STRICT owner_row FROM "${serviceSchema}".world_design_publication_fence_owner
        WHERE target_namespace=attempt.target_namespace
            AND canonical_tenant_id=attempt.canonical_tenant_id
            AND local_tenant_key=attempt.local_tenant_key AND version_id=attempt.version_id
        FOR UPDATE;
    SELECT * INTO STRICT frozen FROM "${serviceSchema}".world_canonical_frozen_topology
        WHERE publication_fence=NEW.publication_fence;
    SELECT * INTO STRICT identity_row FROM "${serviceSchema}".world_authored_version_identity
        WHERE operation_id=attempt.version_identity_operation_id;
    SELECT * INTO STRICT intake_row FROM "${serviceSchema}".world_authored_source_intake
        WHERE operation_id=attempt.intake_operation_id;
    SELECT * INTO STRICT graph FROM "${serviceSchema}".world_topology_draft_commit
        WHERE request_id=frozen.request_id AND commit_id=frozen.commit_id;
    SELECT * INTO STRICT receipt FROM "${serviceSchema}".world_draft_start_location_receipt
        WHERE request_id=frozen.request_id AND commit_id=frozen.commit_id;
    SELECT * INTO STRICT application FROM "${serviceSchema}".world_draft_graph_application
        WHERE request_id=frozen.request_id AND commit_id=frozen.commit_id
            AND operation_id=receipt.operation_id;

    world_request := NEW.world_request_json::JSONB;
    IF NOT world_require_publication_operation_account_binding(
        NEW.operation_bytes, NEW.publication_fence, NEW.world_evidence_bytes) THEN
        RAISE EXCEPTION 'World terminal operation differs from the exact qualified Account publication binding'
            USING ERRCODE = '23514';
    END IF;
    world_evidence := convert_from(NEW.world_evidence_bytes, 'UTF8')::JSONB;
    freeze_request := frozen.freeze_request_json::JSONB;
    IF attempt.owner_binding_schema_version IS DISTINCT FROM 1
        OR owner_row.owner_freeze_phase IS DISTINCT FROM 'FROZEN'
        OR owner_row.current_publication_fence IS DISTINCT FROM NEW.publication_fence
        OR NEW.target_namespace IS DISTINCT FROM attempt.target_namespace
        OR NEW.canonical_tenant_id IS DISTINCT FROM attempt.canonical_tenant_id
        OR NEW.canonical_version_id IS DISTINCT FROM attempt.canonical_version_id
        OR NEW.publication_request_id IS DISTINCT FROM attempt.publication_request_id
        OR NEW.request_digest IS DISTINCT FROM attempt.request_digest
        OR NEW.publish_workflow_id IS DISTINCT FROM attempt.publish_workflow_id
        OR NEW.freeze_version_state_epoch IS DISTINCT FROM attempt.version_state_epoch
        OR NEW.applied_commit_id IS DISTINCT FROM attempt.applied_commit_id
        OR NEW.content_digest IS DISTINCT FROM attempt.content_digest
        OR NEW.digest_schema_version IS DISTINCT FROM attempt.digest_schema_version THEN
        RAISE EXCEPTION 'World terminal differs from exact current V25 publication owner'
            USING ERRCODE = '23514';
    END IF;

    IF encode(sha256(NEW.terminal_evidence_bytes), 'hex') IS DISTINCT FROM NEW.terminal_evidence_digest
        OR jsonb_typeof(world_request) IS DISTINCT FROM 'object'
        OR (SELECT count(*) FROM jsonb_object_keys(world_request)) <> 13
        OR jsonb_typeof(world_evidence) IS DISTINCT FROM 'object'
        OR (SELECT count(*) FROM jsonb_object_keys(world_evidence)) <> 4
        OR world_evidence->>'schema' IS DISTINCT FROM 'world-published-start-location-evidence/v2'
        OR world_evidence->'request' IS DISTINCT FROM world_request
        OR decode(world_evidence->>'selectorReceiptBytesBase64','base64') IS DISTINCT FROM NEW.selector_receipt_bytes
        OR world_request->>'targetNamespace' IS DISTINCT FROM attempt.target_namespace
        OR world_request->>'canonicalTenantId' IS DISTINCT FROM attempt.canonical_tenant_id::TEXT
        OR world_request->>'canonicalVersionId' IS DISTINCT FROM attempt.canonical_version_id::TEXT
        OR world_request->>'intakeRequestId' IS DISTINCT FROM attempt.intake_request_id::TEXT
        OR world_request->>'publicationFence' IS DISTINCT FROM attempt.publication_fence::TEXT
        OR world_request->>'publicationRequestId' IS DISTINCT FROM attempt.publication_request_id
        OR world_request->>'requestDigest' IS DISTINCT FROM attempt.request_digest
        OR world_request->>'versionStateEpoch' IS DISTINCT FROM attempt.version_state_epoch::TEXT
        OR world_request->>'publishWorkflowId' IS DISTINCT FROM attempt.publish_workflow_id
        OR world_request->>'appliedCommitId' IS DISTINCT FROM attempt.applied_commit_id
        OR world_request->>'contentDigest' IS DISTINCT FROM attempt.content_digest
        OR world_request->>'digestSchemaVersion' IS DISTINCT FROM attempt.digest_schema_version::TEXT
        OR world_request->>'worldAffectedTuplesDigest' IS DISTINCT FROM
            world_affected_tuples_digest(freeze_request->'suppliedOwnedAffectedTuples')
        OR freeze_request->>'targetNamespace' IS DISTINCT FROM attempt.target_namespace
        OR freeze_request->>'canonicalTenantId' IS DISTINCT FROM attempt.canonical_tenant_id::TEXT
        OR freeze_request->>'canonicalVersionId' IS DISTINCT FROM attempt.canonical_version_id::TEXT
        OR freeze_request->>'publicationFence' IS DISTINCT FROM attempt.publication_fence::TEXT
        OR freeze_request->>'publicationRequestId' IS DISTINCT FROM attempt.publication_request_id
        OR freeze_request->>'requestDigest' IS DISTINCT FROM attempt.request_digest
        OR freeze_request->>'versionStateEpoch' IS DISTINCT FROM attempt.version_state_epoch::TEXT
        OR freeze_request->>'publishWorkflowId' IS DISTINCT FROM attempt.publish_workflow_id
        OR freeze_request->>'appliedCommitId' IS DISTINCT FROM attempt.applied_commit_id
        OR freeze_request->>'contentDigest' IS DISTINCT FROM attempt.content_digest
        OR freeze_request->>'digestSchemaVersion' IS DISTINCT FROM attempt.digest_schema_version::TEXT
        OR identity_row.target_namespace IS DISTINCT FROM attempt.target_namespace
        OR identity_row.canonical_tenant_id IS DISTINCT FROM attempt.canonical_tenant_id
        OR identity_row.canonical_version_id IS DISTINCT FROM attempt.canonical_version_id
        OR identity_row.local_tenant_key IS DISTINCT FROM attempt.local_tenant_key
        OR identity_row.local_version_key IS DISTINCT FROM attempt.version_id
        OR identity_row.intake_operation_id IS DISTINCT FROM attempt.intake_operation_id
        OR identity_row.intake_request_id IS DISTINCT FROM attempt.intake_request_id
        OR identity_row.source_operation_id IS DISTINCT FROM attempt.source_operation_id
        OR identity_row.source_evidence_digest IS DISTINCT FROM attempt.source_evidence_digest
        OR identity_row.intake_receipt_digest IS DISTINCT FROM attempt.intake_receipt_digest
        OR intake_row.target_namespace IS DISTINCT FROM attempt.target_namespace
        OR intake_row.canonical_tenant_id IS DISTINCT FROM attempt.canonical_tenant_id
        OR intake_row.local_tenant_key IS DISTINCT FROM attempt.local_tenant_key
        OR intake_row.intake_request_id IS DISTINCT FROM attempt.intake_request_id
        OR intake_row.source_operation_id IS DISTINCT FROM attempt.source_operation_id
        OR intake_row.source_evidence_digest IS DISTINCT FROM attempt.source_evidence_digest
        OR intake_row.receipt_digest IS DISTINCT FROM attempt.intake_receipt_digest
        OR frozen.request_id IS DISTINCT FROM graph.request_id
        OR frozen.commit_id IS DISTINCT FROM graph.commit_id
        OR frozen.graph_bytes IS DISTINCT FROM graph.graph_bytes
        OR application.account_binding_bytes IS DISTINCT FROM receipt.account_binding_bytes
        OR receipt.account_binding_digest IS DISTINCT FROM 'sha256:' || encode(sha256(receipt.account_binding_bytes),'hex')
        OR receipt.receipt_bytes IS DISTINCT FROM NEW.selector_receipt_bytes
        OR world_evidence->>'appliedResultDigest'
            IS DISTINCT FROM 'sha256:' || encode(sha256(application.result_bytes),'hex')
        OR graph.binding_digest IS DISTINCT FROM receipt.binding_digest
        OR receipt.graph_digest IS DISTINCT FROM ('sha256:' || frozen.graph_sha256) THEN
        RAISE EXCEPTION 'World terminal does not bind the exact immutable source, selector, APPLIED result and freeze checkpoint'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.outcome='PUBLISHED'
        AND (NEW.publication_version_state_epoch IS DISTINCT FROM attempt.version_state_epoch + 1
            OR NEW.published_release_bundle_digest IS DISTINCT FROM
                ('sha256:' || encode(sha256(NEW.release_content_bytes), 'hex'))) THEN
        RAISE EXCEPTION 'PUBLISHED World terminal lacks the exact next Game Design publication epoch'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION require_selected_inventory_operation_v2(operation_bytes bytea)
 RETURNS void
 LANGUAGE plpgsql
AS $$
DECLARE frames BYTEA[] := ARRAY[]::BYTEA[]; value BYTEA; offset_bytes INTEGER := 0;
    account_bytes BYTEA; input_bytes BYTEA; selector JSONB; inventory JSONB; selected JSONB;
    receipt JSONB;
    owner JSONB; application JSONB; account_order JSONB; frozen JSONB; checkpoint JSONB;
    model JSONB; i INTEGER;
BEGIN
    IF operation_bytes IS NULL OR octet_length(operation_bytes) NOT BETWEEN 1 AND 4194304 THEN
        RAISE EXCEPTION 'Complete bounded v2 publication operation required' USING ERRCODE = '23514'; END IF;
    FOR i IN 0..4 LOOP
        value := selected_inventory_operation_frame(operation_bytes, offset_bytes);
        offset_bytes := offset_bytes + 4 + octet_length(value);
        frames := array_append(frames, value);
    END LOOP;
    IF offset_bytes <> octet_length(operation_bytes) OR frames[1] <> convert_to('game-design-publication-operation/v2', 'UTF8')
        OR frames[5] IS DISTINCT FROM convert_to('sha256:' || encode(sha256(frames[4]), 'hex'), 'UTF8') THEN
        RAISE EXCEPTION 'Publication v2 schema, exact frame count or inventory digest invalid' USING ERRCODE = '23514'; END IF;
    account_bytes := frames[2];
    input_bytes := selected_inventory_operation_nth(account_bytes, 3);
    selected := convert_from(selected_inventory_operation_nth(input_bytes, 2), 'UTF8')::JSONB;
    selector := convert_from(frames[3], 'UTF8')::JSONB;
    inventory := convert_from(frames[4], 'UTF8')::JSONB;
    receipt := convert_from(decode(selector->>'selectorReceiptBytesBase64', 'base64'), 'UTF8')::JSONB;
    owner := inventory->'ownerScope'; application := inventory->'selectedApplication';
    account_order := inventory->'accountOrder'; frozen := inventory->'freeze';
    checkpoint := inventory->'checkpoint'; model := inventory->'sourceModel';
    IF ((
            (inventory->>'schema' = 'world-selected-publication-artifact-inventory/v1'
                AND inventory->'schemaVersion' = '1'::JSONB
                AND model->>'modelId' = 'WORLD_LOGICAL_ROOM_EXIT_ADJACENCY_V1'
                AND model->'graphSchemaVersion' = '2'::JSONB
                AND checkpoint->'digestSchemaVersion' = '3'::JSONB
                AND selector->'request'->'digestSchemaVersion' = '3'::JSONB
                AND NOT (model ? 'inboundSourceClosure')
                AND (SELECT count(*) FROM jsonb_object_keys(
                    CASE WHEN jsonb_typeof(model) = 'object' THEN model ELSE '{}'::JSONB END)) = 16)
            OR
            (inventory->>'schema' = 'world-selected-publication-artifact-inventory/v2'
                AND inventory->'schemaVersion' = '2'::JSONB
                AND model->>'modelId' = 'WORLD_LOGICAL_ROOM_EXIT_ADJACENCY_INBOUND_EMPTY_V1'
                AND model->'graphSchemaVersion' = '3'::JSONB
                AND checkpoint->'digestSchemaVersion' = '4'::JSONB
                AND selector->'request'->'digestSchemaVersion' = '4'::JSONB
                AND (SELECT count(*) FROM jsonb_object_keys(
                    CASE WHEN jsonb_typeof(model) = 'object' THEN model ELSE '{}'::JSONB END)) = 17
                AND model ?& ARRAY['modelId', 'graphSchemaVersion', 'graphDigest',
                    'topologyResultDigest', 'familyCounts', 'regionGeneratorInputs',
                    'generationRuleFields', 'regionFields', 'zoneFields', 'roomFields',
                    'roomExitFields', 'spawnBindingFields', 'spawnBindingInputs',
                    'generationRuleInputCount', 'spawnBindingCount', 'worldAffectedTuplesDigest',
                    'inboundSourceClosure']
                AND model->'inboundSourceClosure' IS NOT DISTINCT FROM
                    '{"schemaVersion":1,"familyCounts":[{"family":"WORLD_INBOUND_SOURCE_FAMILY_LOOT_REFERENCE_ROOT","count":0},{"family":"WORLD_INBOUND_SOURCE_FAMILY_LOOT_REFERENCE_ATTACHMENT","count":0},{"family":"WORLD_INBOUND_SOURCE_FAMILY_BEHAVIOR_SELECTION","count":0},{"family":"WORLD_INBOUND_SOURCE_FAMILY_BEHAVIOR_BINDING","count":0},{"family":"WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_HOOK","count":0},{"family":"WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_SCRIPT_REFERENCE","count":0},{"family":"WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_TARGET_BINDING","count":0}]}'::JSONB)
        ) IS NOT TRUE) OR inventory->>'completeness' IS DISTINCT FROM 'COMPLETE'
        OR (SELECT count(*) FROM jsonb_object_keys(inventory)) <> 10
        OR selector->'request'->>'worldAffectedTuplesDigest' IS DISTINCT FROM selected->>'worldAffectedTuplesDigest'
        OR owner->>'targetNamespace' IS DISTINCT FROM selector->'request'->>'targetNamespace'
        OR owner->>'canonicalTenantId' IS DISTINCT FROM selector->'request'->>'canonicalTenantId'
        OR owner->>'canonicalVersionId' IS DISTINCT FROM selector->'request'->>'canonicalVersionId'
        OR owner->>'intakeRequestId' IS DISTINCT FROM selector->'request'->>'intakeRequestId'
        OR application->>'applicationOperationId' IS DISTINCT FROM receipt->>'operationId'
        OR application->>'applicationRequestId' IS DISTINCT FROM selected->'intent'->>'selectedCommitRequestId'
        OR receipt->>'requestId' IS DISTINCT FROM selected->'intent'->>'selectedCommitRequestId'
        OR application->>'appliedCommitId' IS DISTINCT FROM selector->'request'->>'appliedCommitId'
        OR application->>'bindingDigest' IS DISTINCT FROM selected->'intent'->>'selectedCommitDigest'
        OR application->>'appliedResultDigest' IS DISTINCT FROM selector->>'appliedResultDigest'
        OR account_order->>'operationId' IS DISTINCT FROM convert_from(selected_inventory_operation_nth(account_bytes, 1), 'UTF8')
        OR account_order->>'fenceId' IS DISTINCT FROM convert_from(selected_inventory_operation_nth(account_bytes, 2), 'UTF8')
        OR account_order->>'actorAccountId' IS DISTINCT FROM convert_from(selected_inventory_operation_nth(input_bytes, 1), 'UTF8')
        OR account_order->>'publicationRequestId' IS DISTINCT FROM selected->'intent'->>'publishRequestId'
        OR account_order->>'selectionDigest' IS DISTINCT FROM convert_from(selected_inventory_operation_nth(input_bytes, 3), 'UTF8')
        OR account_order->>'selectedCommitId' IS DISTINCT FROM selected->'intent'->>'selectedCommitId'
        OR account_order->>'bindingDigest' IS DISTINCT FROM 'sha256:' || encode(sha256(account_bytes), 'hex')
        OR frozen->>'publicationFence' IS DISTINCT FROM selector->'request'->>'publicationFence'
        OR frozen->>'publicationRequestId' IS DISTINCT FROM selector->'request'->>'publicationRequestId'
        OR frozen->>'requestDigest' IS DISTINCT FROM selector->'request'->>'requestDigest'
        OR frozen->>'versionStateEpoch' IS DISTINCT FROM selector->'request'->>'versionStateEpoch'
        OR frozen->>'publishWorkflowId' IS DISTINCT FROM selector->'request'->>'publishWorkflowId'
        OR checkpoint->>'appliedCommitId' IS DISTINCT FROM selector->'request'->>'appliedCommitId'
        OR checkpoint->>'contentDigest' IS DISTINCT FROM selector->'request'->>'contentDigest'
        OR checkpoint->'digestSchemaVersion' IS DISTINCT FROM selector->'request'->'digestSchemaVersion'
        OR model->>'graphDigest' IS DISTINCT FROM receipt->>'graphDigest'
        OR receipt->>'bindingDigest' IS DISTINCT FROM selected->'intent'->>'selectedCommitDigest'
        OR selected->>'worldAffectedTuplesDigest' IS NOT DISTINCT FROM 'sha256:' || encode(sha256(''::BYTEA),'hex')
        OR model->>'worldAffectedTuplesDigest' IS DISTINCT FROM selected->>'worldAffectedTuplesDigest'

        OR model->'generationRuleInputCount' IS DISTINCT FROM '0'::JSONB
        OR inventory->'artifactDecisions' IS DISTINCT FROM
            '[{"artifactKind":"NAVMESH","state":"NOT_REQUIRED","rule":"ROOM_LOGICAL_TOPOLOGY_HAS_NO_SPATIAL_NAVMESH_INPUT"},{"artifactKind":"PATH_GRAPH","state":"NOT_REQUIRED","rule":"AUTHORED_ROOM_EXIT_EDGES_ARE_THE_SUPPORTED_TRAVERSAL_GRAPH"}]'::JSONB THEN
        RAISE EXCEPTION 'Inventory differs from exact original selected Account, APPLIED graph or freeze' USING ERRCODE = '23514'; END IF;
END;
$$;

-- A character's position keeps only the digest of the lifecycle evidence it was first placed with. The
-- evidence itself is already kept once, in the placement's operation row, and is checked there. Moving a
-- character no longer rewrites a copy of it.
DO $migration$
DECLARE
    definition TEXT;
    patch RECORD;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_guard_initial_character_location()'::REGPROCEDURE)
        INTO STRICT definition;
    FOR patch IN SELECT * FROM (VALUES
        ($anchor$        IF NEW.initial_lifecycle_evidence_bytes IS DISTINCT FROM operation_row.original_lifecycle_evidence_bytes THEN
            RAISE EXCEPTION 'Fixture location differs from its retained lifecycle bytes' USING ERRCODE = '23514';
        END IF;
$anchor$, $replacement$$replacement$),
        ($anchor$            request, NEW.initial_lifecycle_evidence_bytes, NEW.world_instance_id);$anchor$, $replacement$            request, operation_row.original_lifecycle_evidence_bytes, NEW.world_instance_id);$replacement$),
        ($anchor$lifecycle := convert_from(NEW.initial_lifecycle_evidence_bytes, 'UTF8')::JSONB;$anchor$, $replacement$lifecycle := convert_from(operation_row.original_lifecycle_evidence_bytes, 'UTF8')::JSONB;$replacement$),
        ($anchor$encode(sha256(NEW.initial_lifecycle_evidence_bytes), 'hex')$anchor$, $replacement$encode(sha256(operation_row.original_lifecycle_evidence_bytes), 'hex')$replacement$)
    ) AS edits(anchor, replacement) LOOP
        IF (length(definition) - length(replace(definition, patch.anchor, ''))) / length(patch.anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact world_guard_initial_character_location evidence expression';
        END IF;
        definition := replace(definition, patch.anchor, patch.replacement);
    END LOOP;
    EXECUTE definition;

    SELECT pg_get_functiondef(p.oid) INTO STRICT definition
    FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = '${serviceSchema}' AND p.proname = 'world_fixture_placement_cleanup_disposition';
    FOR patch IN SELECT * FROM (VALUES
        ($anchor$        OR location_row.initial_lifecycle_evidence_bytes IS DISTINCT FROM operation_row.original_lifecycle_evidence_bytes
$anchor$, $replacement$$replacement$),
        ($anchor$encode(sha256(location_row.initial_lifecycle_evidence_bytes), 'hex')$anchor$, $replacement$encode(sha256(operation_row.original_lifecycle_evidence_bytes), 'hex')$replacement$)
    ) AS edits(anchor, replacement) LOOP
        IF (length(definition) - length(replace(definition, patch.anchor, ''))) / length(patch.anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact world_fixture_placement_cleanup_disposition evidence expression';
        END IF;
        definition := replace(definition, patch.anchor, patch.replacement);
    END LOOP;
    EXECUTE definition;

    -- Moving a character still may not change its evidence digest.
    SELECT pg_get_functiondef('"${serviceSchema}".world_guard_character_movement()'::REGPROCEDURE)
        INTO STRICT definition;
    FOR patch IN SELECT * FROM (VALUES
        ($anchor$            NEW.initial_lifecycle_evidence_bytes,
$anchor$, $replacement$$replacement$),
        ($anchor$            OLD.initial_lifecycle_evidence_bytes,
$anchor$, $replacement$$replacement$)
    ) AS edits(anchor, replacement) LOOP
        IF (length(definition) - length(replace(definition, patch.anchor, ''))) / length(patch.anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact world_guard_character_movement evidence expression';
        END IF;
        definition := replace(definition, patch.anchor, patch.replacement);
    END LOOP;
    EXECUTE definition;
END;
$migration$;
-- [jooq ignore stop]

ALTER TABLE character_location DROP COLUMN initial_lifecycle_evidence_bytes;

-- [jooq ignore start]
DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$AND script='V1081__region_move_answers.sql' AND success);$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1081 catalog installation guard';
    END IF;
    EXECUTE replace(original,anchor,$replacement$AND script='V1081__region_move_answers.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1082'
        AND script='V1082__records_name_the_world_by_digest.sql' AND success);$replacement$);
END;
$migration$;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1081','V1081__region_move_answers.sql'$anchor$;
    history TEXT := $history$AND version IS DISTINCT FROM '1081'$history$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1
        OR (length(original)-length(replace(original,history,'')))/length(history)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1081 catalog migration fact and history exclusion';
    END IF;
    original := replace(original,history,history || $replacement$ AND version IS DISTINCT FROM '1082'$replacement$);
    original := replace(original,anchor,anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1082','V1082__records_name_the_world_by_digest.sql'$replacement$);
    EXECUTE original;
END;
$migration$;
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
