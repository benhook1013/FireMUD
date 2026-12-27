-- A publication names its Draft commit, its World affected set, its HELP topics and World's APPLIED
-- result by digest, so its records no longer grow with the world. The commit itself is still kept once,
-- in game_design_draft_commit. Drafts already selected for publication are not converted (ADR 0185).
-- [jooq ignore start]
-- The digest that Java gives a commit's complete World affected set: one tab-separated line per tuple.
CREATE FUNCTION draft_commit_world_affected_digest(binding_json TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
    SELECT 'sha256:' || encode(sha256(convert_to(coalesce(string_agg(line, E'\n' ORDER BY line COLLATE "C"), ''), 'UTF8')), 'hex')
    FROM (SELECT concat_ws(E'\t', entry->>'owner', entry->>'aggregateType', entry->>'aggregateId',
        entry->>'scopeType', entry->>'scopeId', entry->>'expectedEpoch') AS line
        FROM jsonb_array_elements(binding_json::JSONB->'affectedUnits') entry
        WHERE entry->>'owner' = 'WORLD_MANAGEMENT') lines;
$$;
REVOKE ALL ON FUNCTION draft_commit_world_affected_digest(TEXT) FROM PUBLIC;

-- Match WorldHelpTopics.of: the first authored template in revision order, or empty topics.
-- JSON preserves the stored canonical bytes. JSONB would reorder keys and add whitespace.
CREATE FUNCTION draft_commit_help_topics_digest(binding_json TEXT) RETURNS TEXT LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE revision JSON; mutation JSON; topics JSON;
BEGIN
    FOR revision IN SELECT value FROM json_array_elements(binding_json::JSON->'revisions') LOOP
        CONTINUE WHEN revision->>'owner' IS DISTINCT FROM 'GAME_DESIGN_CONTROL_PLANE';
        mutation := (revision->>'payload')::JSON;
        CONTINUE WHEN mutation->>'revisionKind' IS DISTINCT FROM 'TEMPLATE_CONFIG';
        topics := (mutation->>'configJson')::JSON->'content'->'topics';
        EXIT WHEN topics IS NOT NULL;
    END LOOP;
    RETURN 'sha256:' || encode(sha256(convert_to('{"topics":' || coalesce(topics::TEXT, '{}') || '}', 'UTF8')), 'hex');
END;
$$;
REVOKE ALL ON FUNCTION draft_commit_help_topics_digest(TEXT) FROM PUBLIC;

CREATE OR REPLACE FUNCTION enforce_gd_authored_draft_publish_selection()
 RETURNS trigger
 LANGUAGE plpgsql
AS $$
DECLARE
    version_record RECORD;
    commit_record RECORD;
    current_fence RECORD;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Authored Draft publication selections are immutable and retained'
            USING ERRCODE = 'check_violation';
    END IF;

    IF NEW.selection_json::jsonb ->> 'schemaVersion' IS DISTINCT FROM '2'
        OR NEW.selection_json::jsonb -> 'intent' ->> 'canonicalTenantId'
            IS DISTINCT FROM NEW.canonical_tenant_id::text
        OR NEW.selection_json::jsonb -> 'intent' ->> 'canonicalVersionId'
            IS DISTINCT FROM NEW.canonical_version_id::text
        OR NEW.selection_json::jsonb -> 'intent' ->> 'publishRequestId'
            IS DISTINCT FROM NEW.publish_request_id
        OR NEW.selection_json::jsonb -> 'intent' ->> 'expectedVersionStateEpoch'
            IS DISTINCT FROM NEW.version_state_epoch::text
        OR NEW.selection_json::jsonb -> 'intent' ->> 'selectedCommitRequestId'
            IS DISTINCT FROM NEW.selected_commit_request_id::text
        OR NEW.selection_json::jsonb -> 'intent' ->> 'selectedCommitId'
            IS DISTINCT FROM NEW.selected_commit_id::text
        OR NEW.selection_json::jsonb -> 'intent' ->> 'selectedCommitDigest'
            IS DISTINCT FROM NEW.selected_commit_digest THEN
        RAISE EXCEPTION 'Stored authored Draft selection differs from its complete caller intent'
            USING ERRCODE = 'check_violation';
    END IF;

    IF NEW.selection_json::jsonb -> 'target' ->> 'canonicalTenantId'
            IS DISTINCT FROM NEW.canonical_tenant_id::text
        OR NEW.selection_json::jsonb -> 'target' ->> 'canonicalVersionId'
            IS DISTINCT FROM NEW.canonical_version_id::text
        OR NEW.selection_json::jsonb -> 'target' ->> 'gameDesignVersionRowId'
            IS DISTINCT FROM NEW.game_design_version_row_id::text
        OR NEW.selection_json::jsonb -> 'target' ->> 'gameDesignVersionTenantKey'
            IS DISTINCT FROM NEW.game_design_version_tenant_key
        OR NEW.selection_json::jsonb -> 'target' ->> 'sourceGameRowId'
            IS DISTINCT FROM NEW.source_game_row_id::text
        OR NEW.selection_json::jsonb -> 'target' ->> 'sourceGameTenantKey'
            IS DISTINCT FROM NEW.source_game_tenant_key
        OR NEW.selection_json::jsonb -> 'target' ->> 'sourceProvenanceKind'
            IS DISTINCT FROM NEW.source_provenance_kind THEN
        RAISE EXCEPTION 'Stored authored Draft selection differs from its private Version source proof'
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT v.version_state, v.version_state_epoch, v.is_script_only,
           v.script_patch_version, v.base_version_id
      INTO version_record
    FROM version v
    JOIN game g
      ON g.id = v.identity_source_game_row_id
     AND g.tenant_id = v.identity_source_game_tenant_key
     AND g.canonical_tenant_id = v.canonical_tenant_id
     AND g.tenant_identity_provenance_kind = v.identity_source_provenance_kind
     AND g.tenant_identity_source_game_id = g.id
     AND g.tenant_identity_source_legacy_tenant_id = g.tenant_id
    WHERE v.id = NEW.game_design_version_row_id
      AND v.tenant_id = NEW.game_design_version_tenant_key
      AND v.canonical_tenant_id = NEW.canonical_tenant_id
      AND v.canonical_version_id = NEW.canonical_version_id
      AND v.identity_source_game_row_id = NEW.source_game_row_id
      AND v.identity_source_game_tenant_key = NEW.source_game_tenant_key
      AND v.identity_source_provenance_kind = NEW.source_provenance_kind
      AND v.version_state = 'DRAFT'
      AND v.version_state_epoch = NEW.version_state_epoch
      AND v.version_state_epoch > 0
      AND v.is_script_only = FALSE
      AND v.script_patch_version IS NULL
      AND v.base_version_id IS NULL
    FOR UPDATE OF v;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Authored Draft publication selection lacks an exact current full Draft Version source'
            USING ERRCODE = 'foreign_key_violation';
    END IF;

    IF EXISTS (
        SELECT 1 FROM game_design_draft_commit_application_slot s
        WHERE s.canonical_tenant_id = NEW.canonical_tenant_id
          AND s.canonical_version_id = NEW.canonical_version_id
    ) THEN
        RAISE EXCEPTION 'Active or unresolved owner application prevents Draft publication selection'
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT c.commit_id, c.input_digest, c.binding_json, c.workflow_state
      INTO commit_record
    FROM game_design_draft_commit c
    WHERE c.canonical_tenant_id = NEW.canonical_tenant_id
      AND c.canonical_version_id = NEW.canonical_version_id
      AND c.request_id = NEW.selected_commit_request_id
      AND c.commit_id = NEW.selected_commit_id;
    IF NOT FOUND
        OR commit_record.workflow_state <> 'SYNCHRONIZED'
        OR commit_record.input_digest <> NEW.selected_commit_digest
        OR NEW.selection_json::jsonb ->> 'worldAffectedTuplesDigest' IS DISTINCT FROM
            draft_commit_world_affected_digest(commit_record.binding_json)
        OR coalesce(NEW.selection_json::jsonb ->> 'helpTopicsDigest', '') !~ '^sha256:[0-9a-f]{64}$'
        OR NEW.selection_json::jsonb ->> 'helpTopicsDigest' IS DISTINCT FROM
            draft_commit_help_topics_digest(commit_record.binding_json) THEN
        RAISE EXCEPTION 'Selected authored Draft commit is missing or differs from exact durable binding'
            USING ERRCODE = 'check_violation';
    END IF;

    IF NEW.selection_json::jsonb -> 'synchronizedFence' ->> 'requestId'
            IS DISTINCT FROM NEW.selected_commit_request_id::text
        OR NEW.selection_json::jsonb -> 'synchronizedFence' ->> 'commitId'
            IS DISTINCT FROM NEW.selected_commit_id::text
        OR NEW.selection_json::jsonb -> 'synchronizedFence' ->> 'inputDigest'
            IS DISTINCT FROM NEW.selected_commit_digest THEN
        RAISE EXCEPTION 'Stored authored Draft selection differs from exact synchronized fence identity'
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT f.input_digest, f.result_vector_json
      INTO current_fence
    FROM game_design_draft_commit_visibility_fence f
    WHERE f.canonical_tenant_id = NEW.canonical_tenant_id
      AND f.canonical_version_id = NEW.canonical_version_id
      AND f.request_id = NEW.selected_commit_request_id
      AND f.commit_id = NEW.selected_commit_id;
    IF NOT FOUND
        OR current_fence.input_digest <> NEW.selected_commit_digest
        OR NEW.selection_json::jsonb -> 'synchronizedFence' ->> 'resultVectorDigest'
            IS DISTINCT FROM 'sha256:' || encode(sha256(convert_to(current_fence.result_vector_json, 'UTF8')), 'hex') THEN
        RAISE EXCEPTION 'Stored authored Draft selection differs from the exact immutable result fence'
            USING ERRCODE = 'check_violation';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM game_design_draft_commit_visibility v
        WHERE v.canonical_tenant_id = NEW.canonical_tenant_id
          AND v.canonical_version_id = NEW.canonical_version_id
          AND v.request_id = NEW.selected_commit_request_id
          AND v.commit_id = NEW.selected_commit_id
          AND v.input_digest = NEW.selected_commit_digest
    ) THEN
        RAISE EXCEPTION 'Selected authored Draft commit is stale relative to current synchronized visibility'
            USING ERRCODE = 'check_violation';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM jsonb_array_elements_text(commit_record.binding_json::jsonb -> 'requiredOwners') required(owner)
        LEFT JOIN game_design_draft_commit_owner_result outcome
          ON outcome.canonical_tenant_id = NEW.canonical_tenant_id
         AND outcome.canonical_version_id = NEW.canonical_version_id
         AND outcome.request_id = NEW.selected_commit_request_id
         AND outcome.owner = required.owner
        WHERE outcome.status IS DISTINCT FROM 'APPLIED'
    ) THEN
        RAISE EXCEPTION 'Selected authored Draft commit lacks every required APPLIED owner outcome'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_realm_policy_source_write()
 RETURNS trigger
 LANGUAGE plpgsql
AS $$
DECLARE owner_version version%ROWTYPE; operation game_design_publication_operation%ROWTYPE;
    snapshot game_design_realm_policy_snapshot%ROWTYPE; selection game_design_authored_draft_publish_selection%ROWTYPE;
    expected BYTEA; payload BYTEA; policies JSONB; source_binding game_design_draft_commit%ROWTYPE;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'realm policy source history cannot be deleted' USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO STRICT owner_version FROM version
        WHERE canonical_tenant_id = NEW.canonical_tenant_id AND canonical_version_id = NEW.canonical_version_id FOR UPDATE;
    IF owner_version.version_state <> 'DRAFT' OR owner_version.is_script_only
        OR owner_version.script_patch_version IS NOT NULL OR owner_version.base_version_id IS NOT NULL THEN
        RAISE EXCEPTION 'realm policy source requires canonical full Draft owner' USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF TG_TABLE_NAME = 'game_design_realm_policy_application' THEN
            IF OLD.owner_result_bytes IS NOT NULL OR NEW.owner_result_bytes IS NULL
                OR (to_jsonb(NEW) - 'owner_result_bytes') IS DISTINCT FROM (to_jsonb(OLD) - 'owner_result_bytes') THEN
                RAISE EXCEPTION 'realm policy application permits only its one atomic complete owner result' USING ERRCODE = 'check_violation';
            END IF;
        ELSIF TG_TABLE_NAME <> 'game_design_realm_policy_source' THEN
            RAISE EXCEPTION 'realm policy history is immutable' USING ERRCODE = 'check_violation';
        ELSIF NEW.canonical_tenant_id IS DISTINCT FROM OLD.canonical_tenant_id
            OR NEW.canonical_version_id IS DISTINCT FROM OLD.canonical_version_id
            OR NEW.genesis_receipt_id IS DISTINCT FROM OLD.genesis_receipt_id THEN
            RAISE EXCEPTION 'realm policy history is immutable' USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    IF EXISTS (SELECT 1 FROM game_design_realm_policy_capture WHERE canonical_tenant_id = NEW.canonical_tenant_id
        AND canonical_version_id = NEW.canonical_version_id) THEN
        RAISE EXCEPTION 'realm policy source is frozen' USING ERRCODE = 'check_violation';
    END IF;
    IF TG_TABLE_NAME = 'game_design_realm_policy_source' THEN
      IF TG_OP = 'INSERT' AND NEW.genesis_receipt_id IS NOT NULL THEN
        IF NEW.source_epoch <> '0' OR NEW.visible_commit_id IS NOT NULL
            OR NOT EXISTS (SELECT 1 FROM game_design_realm_policy_genesis g WHERE g.receipt_id = NEW.genesis_receipt_id
                AND g.canonical_tenant_id = NEW.canonical_tenant_id AND g.canonical_version_id = NEW.canonical_version_id) THEN
            RAISE EXCEPTION 'genesis source must begin empty at its exact owner epoch zero' USING ERRCODE = 'check_violation';
        END IF;
      END IF;
    END IF;
    IF TG_TABLE_NAME IN ('game_design_realm_policy_snapshot', 'game_design_realm_policy_application') THEN
        SELECT * INTO STRICT source_binding FROM game_design_draft_commit
            WHERE canonical_tenant_id = NEW.canonical_tenant_id AND canonical_version_id = NEW.canonical_version_id
                AND request_id = NEW.request_id AND commit_id = NEW.commit_id;
        policies := NEW.snapshot_json::JSONB->'policies';
        IF NEW.snapshot_json::JSONB->>'bindingJson' IS DISTINCT FROM source_binding.binding_json
            OR NEW.snapshot_json::JSONB->>'bindingDigest' IS DISTINCT FROM source_binding.input_digest
            OR jsonb_typeof(policies) IS DISTINCT FROM 'array'
            OR jsonb_array_length(policies) NOT BETWEEN 0 AND 128
            OR (SELECT count(DISTINCT p->'policy'->>'realmSlug') FROM jsonb_array_elements(policies) p) <> jsonb_array_length(policies) THEN
            RAISE EXCEPTION 'realm policy snapshot lacks exact source binding or unique bounded selectors' USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    IF TG_TABLE_NAME = 'game_design_realm_policy_capture' THEN
        SELECT * INTO STRICT operation FROM game_design_publication_operation WHERE publish_workflow_id = NEW.publish_workflow_id FOR UPDATE;
        SELECT * INTO STRICT selection FROM game_design_authored_draft_publish_selection
            WHERE canonical_tenant_id = NEW.canonical_tenant_id AND canonical_version_id = NEW.canonical_version_id;
        SELECT * INTO STRICT snapshot FROM game_design_realm_policy_snapshot
            WHERE canonical_tenant_id = NEW.canonical_tenant_id AND canonical_version_id = NEW.canonical_version_id AND commit_id = NEW.commit_id;
        policies := snapshot.snapshot_json::JSONB->'policies';
        IF jsonb_array_length(policies) NOT BETWEEN 1 AND 128
            OR (SELECT count(*) FROM jsonb_array_elements(policies) p WHERE p->'policy'->'visible' = 'true'::JSONB
                AND p->'policy'->'publicProduction' = 'true'::JSONB) <> 1
            OR operation.outcome <> 'PENDING' OR operation.request_bytes IS DISTINCT FROM NEW.operation_bytes
            OR operation.version_id <> owner_version.id OR operation.tenant_id <> owner_version.tenant_id
            OR operation.selection_digest <> selection.selection_digest OR selection.selected_commit_id <> NEW.commit_id
            OR NOT EXISTS (SELECT 1 FROM game_design_realm_policy_source s WHERE s.canonical_tenant_id = NEW.canonical_tenant_id
                AND s.canonical_version_id = NEW.canonical_version_id AND s.visible_commit_id = NEW.commit_id
                AND s.source_epoch = snapshot.snapshot_json::JSONB->>'sourceEpoch')
            OR NOT EXISTS (SELECT 1 FROM game_design_draft_commit_visibility v WHERE v.canonical_tenant_id = NEW.canonical_tenant_id
                AND v.canonical_version_id = NEW.canonical_version_id AND v.commit_id = NEW.commit_id) THEN
            RAISE EXCEPTION 'realm policy capture differs from original synchronized publication' USING ERRCODE = 'check_violation';
        END IF;
        payload := convert_to('game-design-realm-policy-source-capture/v1', 'UTF8');
        expected := int4send(octet_length(payload)) || payload
            || int4send(octet_length(NEW.operation_bytes)) || NEW.operation_bytes;
        -- Frame PublishedRealmPolicySource in canonical key order, using only the immutable snapshot.
        payload := convert_to('{"bindingDigest":' || (snapshot.snapshot_json::JSON->'bindingDigest')::TEXT
            || ',"policies":' || (snapshot.snapshot_json::JSON->'policies')::TEXT
            || ',"schema":"game-design-published-realm-policy-source/v1","sourceEpoch":'
            || (snapshot.snapshot_json::JSON->'sourceEpoch')::TEXT || '}', 'UTF8');
        expected := expected || int4send(octet_length(payload)) || payload;
        IF expected IS DISTINCT FROM NEW.capture_bytes
            OR NOT (convert_from(payload, 'UTF8') IS JSON OBJECT WITH UNIQUE KEYS)
            OR convert_from(payload, 'UTF8')::JSONB IS DISTINCT FROM
                (snapshot.snapshot_json::JSONB - 'bindingJson')
                    || '{"schema":"game-design-published-realm-policy-source/v1"}'::JSONB THEN
            RAISE EXCEPTION 'realm policy capture bytes differ from immutable source' USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION enforce_published_world_start_location_evidence()
 RETURNS trigger
 LANGUAGE plpgsql
AS $$
DECLARE
    evidence JSONB;
    selection JSONB;
    receipt JSONB;
    participants JSONB;
    item JSONB;
    owner_key TEXT;
    required_schema INTEGER;
    required_world_schema INTEGER;
    required_entity_schema INTEGER;
    required_automation_schema INTEGER;
    field_name TEXT;
BEGIN
    IF NEW.attestation_schema_version NOT IN ('v2', 'v3', 'v4') THEN
        IF NEW.world_published_start_location_evidence_json IS NOT NULL THEN
            RAISE EXCEPTION 'historical release schemas cannot carry a World selector'
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    required_world_schema := CASE NEW.attestation_schema_version WHEN 'v2' THEN 3 ELSE 4 END;
    required_entity_schema := CASE NEW.attestation_schema_version WHEN 'v4' THEN 3 ELSE 2 END;
    required_automation_schema := CASE NEW.attestation_schema_version WHEN 'v4' THEN 6 ELSE 5 END;

    IF NEW.world_published_start_location_evidence_json IS NULL
        OR NEW.script_only OR NEW.script_patch_version IS NOT NULL
        OR NEW.canonical_tenant_id IS NULL OR NEW.canonical_version_id IS NULL
        OR NEW.manifest_schema_version IS NULL OR NEW.artifact_digests_json IS NULL THEN
        RAISE EXCEPTION 'selected release requires complete full-Version selector evidence'
            USING ERRCODE = 'check_violation';
    END IF;
    evidence := NEW.world_published_start_location_evidence_json::JSONB;
    selection := evidence->'request';
    FOR field_name IN SELECT unnest(ARRAY['targetNamespace','canonicalTenantId','canonicalVersionId',
        'intakeRequestId','publicationFence','publicationRequestId','requestDigest',
        'publishWorkflowId','appliedCommitId','contentDigest'])
    LOOP
        IF jsonb_typeof(selection->field_name) IS DISTINCT FROM 'string'
            OR coalesce(selection->>field_name,'') = '' THEN
            RAISE EXCEPTION 'selected release has missing selection text binding' USING ERRCODE = 'check_violation';
        END IF;
    END LOOP;
    IF jsonb_typeof(evidence) IS DISTINCT FROM 'object'
        OR (SELECT count(*) FROM jsonb_object_keys(evidence)) <> 4
        OR NOT evidence ?& ARRAY['schema','request','selectorReceiptBytesBase64','appliedResultDigest']
        OR evidence->>'schema' IS DISTINCT FROM 'world-published-start-location-evidence/v2'
        OR jsonb_typeof(selection) IS DISTINCT FROM 'object'
        OR (SELECT count(*) FROM jsonb_object_keys(selection)) <> 13
        OR NOT selection ?& ARRAY['targetNamespace','canonicalTenantId','canonicalVersionId',
            'intakeRequestId','publicationFence','publicationRequestId','requestDigest',
            'versionStateEpoch','publishWorkflowId','appliedCommitId','contentDigest',
            'digestSchemaVersion','worldAffectedTuplesDigest']
        OR selection->>'canonicalTenantId' IS DISTINCT FROM NEW.canonical_tenant_id::TEXT
        OR selection->>'canonicalVersionId' IS DISTINCT FROM NEW.canonical_version_id::TEXT
        OR selection->>'publishWorkflowId' IS DISTINCT FROM NEW.publish_workflow_id
        OR selection->>'targetNamespace' !~ '^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$'
        OR selection->>'intakeRequestId' !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        OR (selection->>'intakeRequestId')::UUID = '00000000-0000-0000-0000-000000000000'::UUID
        OR selection->>'publicationFence' !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        OR (selection->>'publicationFence')::UUID = '00000000-0000-0000-0000-000000000000'::UUID
        OR selection->>'appliedCommitId' !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        OR (selection->>'appliedCommitId')::UUID = '00000000-0000-0000-0000-000000000000'::UUID
        OR coalesce(selection->>'publicationRequestId','') = ''
        OR selection->>'requestDigest' !~ '^[0-9a-f]{64}$'
        OR selection->>'contentDigest' !~ '^[0-9a-f]{64}$'
        OR selection->>'versionStateEpoch' !~ '^[1-9][0-9]*$'
        OR jsonb_typeof(selection->'versionStateEpoch') IS DISTINCT FROM 'string'
        OR length(selection->>'versionStateEpoch') > 19
        OR (length(selection->>'versionStateEpoch') = 19
            AND selection->>'versionStateEpoch' > '9223372036854775807')
        OR jsonb_typeof(selection->'digestSchemaVersion') IS DISTINCT FROM 'number'
        OR selection->>'digestSchemaVersion' IS DISTINCT FROM required_world_schema::TEXT
        OR jsonb_typeof(selection->'worldAffectedTuplesDigest') IS DISTINCT FROM 'string'
        OR selection->>'worldAffectedTuplesDigest' !~ '^sha256:[0-9a-f]{64}$' THEN
        RAISE EXCEPTION 'selected World selection has missing, unsupported or mismatched bindings'
            USING ERRCODE = 'check_violation';
    END IF;
    IF selection->>'worldAffectedTuplesDigest' = 'sha256:' || encode(sha256(''::BYTEA),'hex') THEN
        RAISE EXCEPTION 'selected release requires the complete World affected set' USING ERRCODE = 'check_violation';
    END IF;
    IF jsonb_typeof(evidence->'selectorReceiptBytesBase64') IS DISTINCT FROM 'string'
        OR evidence->>'appliedResultDigest' !~ '^sha256:[0-9a-f]{64}$'
        OR jsonb_typeof(evidence->'appliedResultDigest') IS DISTINCT FROM 'string' THEN
        RAISE EXCEPTION 'selected release requires the original selector receipt and APPLIED result digest'
            USING ERRCODE = 'check_violation';
    END IF;
    IF replace(encode(decode(evidence->>'selectorReceiptBytesBase64','base64'),'base64'), E'\n','')
        IS DISTINCT FROM evidence->>'selectorReceiptBytesBase64' THEN
        RAISE EXCEPTION 'selected release owner bytes are not canonical base64' USING ERRCODE = 'check_violation';
    END IF;
    -- Java checks World's complete original bytes when they arrive; only their digests are retained.
    receipt := convert_from(decode(evidence->>'selectorReceiptBytesBase64','base64'),'UTF8')::JSONB;
    FOR field_name IN SELECT unnest(ARRAY['schema','targetNamespace','operationId','requestId','commitId',
        'authorizationFenceId','accountBindingDigest','bindingDigest','graphDigest','receiptDigest'])
    LOOP
        IF jsonb_typeof(receipt->field_name) IS DISTINCT FROM 'string'
            OR coalesce(receipt->>field_name,'') = '' THEN
            RAISE EXCEPTION 'selected release selector receipt has missing bindings' USING ERRCODE = 'check_violation';
        END IF;
    END LOOP;
    IF receipt->>'schema' IS DISTINCT FROM 'world-draft-start-location-receipt/v1'
        OR receipt->>'targetNamespace' IS DISTINCT FROM selection->>'targetNamespace'
        OR receipt->>'commitId' IS DISTINCT FROM selection->>'appliedCommitId'
        OR receipt->'startLocation'->>'tenantId' IS DISTINCT FROM NEW.canonical_tenant_id::TEXT
        OR receipt->'startLocation'->>'versionId' IS DISTINCT FROM NEW.canonical_version_id::TEXT
        OR jsonb_typeof(receipt) IS DISTINCT FROM 'object'
        OR (SELECT count(*) FROM jsonb_object_keys(receipt)) <> 11
        OR NOT receipt ?& ARRAY['schema','targetNamespace','operationId','requestId','commitId',
            'authorizationFenceId','accountBindingDigest','bindingDigest','startLocation','graphDigest','receiptDigest']
        OR jsonb_typeof(receipt->'startLocation') IS DISTINCT FROM 'object'
        OR (SELECT count(*) FROM jsonb_object_keys(receipt->'startLocation')) <> 3
        OR NOT (receipt->'startLocation') ?& ARRAY['tenantId','versionId','roomTemplateId']
        OR receipt->'startLocation'->>'roomTemplateId' IS NULL THEN
        RAISE EXCEPTION 'selected selector differs from original APPLIED receipt'
            USING ERRCODE = 'check_violation';
    END IF;
    participants := NEW.participant_digests_json::JSONB;
    IF jsonb_typeof(participants) IS DISTINCT FROM 'array' OR jsonb_array_length(participants) <> 5 THEN
        RAISE EXCEPTION 'selected release requires all five participant owners' USING ERRCODE = 'check_violation';
    END IF;
    FOR owner_key, required_schema IN SELECT * FROM (VALUES
        ('WORLD_MANAGEMENT',required_world_schema),('ENTITY_MANAGEMENT',required_entity_schema),('GAME_LOGIC',1),
        ('AUTOMATION_SCRIPTING',required_automation_schema),('GAME_DESIGN_CONTROL_PLANE',2)) owners(owner_key, required_schema)
    LOOP
        IF (SELECT count(*) FROM jsonb_array_elements(participants) p
                WHERE p->>'participantKey' = owner_key) <> 1 THEN
            RAISE EXCEPTION 'selected release has missing or duplicate participant owner' USING ERRCODE = 'check_violation';
        END IF;
        SELECT p INTO item FROM jsonb_array_elements(participants) p WHERE p->>'participantKey' = owner_key;
        IF item->>'scopeValue' IS DISTINCT FROM NEW.version_id::TEXT
            OR item->>'baseVersionId' IS NOT NULL
            OR item->>'appliedCommitId' IS DISTINCT FROM selection->>'appliedCommitId'
            OR item->>'digestSchemaVersion' IS DISTINCT FROM required_schema::TEXT
            OR coalesce(item->>'contentDigest','') !~ '^[0-9a-f]{64}$'
            OR coalesce(item->>'errorCode','') <> ''
            OR (owner_key = 'WORLD_MANAGEMENT' AND item->>'contentDigest' IS DISTINCT FROM selection->>'contentDigest')
            OR (owner_key = 'GAME_LOGIC' AND coalesce(item->>'abilitySchemaDigest','') !~ '^sha256:[0-9a-f]{64}$') THEN
            RAISE EXCEPTION 'selected participant differs from commit/digest/schema'
                USING ERRCODE = 'check_violation';
        END IF;
    END LOOP;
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
    model JSONB; i INTEGER; shape RECORD; member RECORD;
    item JSONB; previous_key TEXT; counts INTEGER[] := ARRAY[]::INTEGER[];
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
    IF NOT (convert_from(frames[4], 'UTF8') IS JSON OBJECT WITH UNIQUE KEYS) THEN
        RAISE EXCEPTION 'Inventory requires unique closed JSON members' USING ERRCODE = '23514'; END IF;
    inventory := convert_from(frames[4], 'UTF8')::JSONB;
    receipt := convert_from(decode(selector->>'selectorReceiptBytesBase64', 'base64'), 'UTF8')::JSONB;
    owner := inventory->'ownerScope'; application := inventory->'selectedApplication';
    account_order := inventory->'accountOrder'; frozen := inventory->'freeze';
    checkpoint := inventory->'checkpoint'; model := inventory->'sourceModel';
    -- Closed public structure is mandatory even for direct SQL callers. This checks structure,
    -- not producer authentication; GD cannot independently reconstruct World's private inputs.
    FOR shape IN SELECT * FROM (VALUES
        (inventory, ARRAY['schema','schemaVersion','completeness','ownerScope','selectedApplication','accountOrder','freeze','checkpoint','sourceModel','artifactDecisions']),
        (owner, ARRAY['targetNamespace','canonicalTenantId','canonicalVersionId','versionIdentityOperationId','intakeRequestId','intakeOperationId','intakeRequestDigest','sourceOperationId','sourceEvidenceDigest','intakeReceiptDigest']),
        (application, ARRAY['applicationOperationId','applicationRequestId','appliedCommitId','bindingDigest','appliedResultDigest']),
        (account_order, ARRAY['operationId','fenceId','actorAccountId','publicationRequestId','selectionDigest','selectedCommitId','bindingDigest']),
        (frozen, ARRAY['publicationFence','publicationRequestId','requestDigest','versionStateEpoch','publishWorkflowId']),
        (checkpoint, ARRAY['appliedCommitId','contentDigest','digestSchemaVersion']),
        (model, CASE
            WHEN inventory->>'schema' = 'world-selected-publication-artifact-inventory/v2'
                AND inventory->'schemaVersion' = '2'::JSONB
            THEN ARRAY['modelId','graphSchemaVersion','graphDigest','topologyResultDigest','familyCounts','regionGeneratorInputs','generationRuleFields','regionFields','zoneFields','roomFields','roomExitFields','spawnBindingFields','spawnBindingInputs','generationRuleInputCount','spawnBindingCount','worldAffectedTuplesDigest','inboundSourceClosure']
            ELSE ARRAY['modelId','graphSchemaVersion','graphDigest','topologyResultDigest','familyCounts','regionGeneratorInputs','generationRuleFields','regionFields','zoneFields','roomFields','roomExitFields','spawnBindingFields','spawnBindingInputs','generationRuleInputCount','spawnBindingCount','worldAffectedTuplesDigest']
        END)
        ) AS shapes(value, keys) LOOP
        IF jsonb_typeof(shape.value) IS DISTINCT FROM 'object'
            OR NOT shape.value ?& shape.keys
            OR (SELECT count(*) FROM jsonb_object_keys(shape.value)) <> cardinality(shape.keys)
            OR EXISTS (SELECT 1 FROM jsonb_each(shape.value) e WHERE e.value = 'null'::JSONB) THEN
            RAISE EXCEPTION 'Incomplete or unknown public inventory members' USING ERRCODE = '23514'; END IF;
    END LOOP;
    FOR shape IN SELECT * FROM (VALUES (owner), (application), (account_order), (frozen), (checkpoint)) AS shapes(value) LOOP
        FOR member IN SELECT * FROM jsonb_each(shape.value) LOOP
            IF member.key <> 'digestSchemaVersion' AND jsonb_typeof(member.value) IS DISTINCT FROM 'string' THEN
                RAISE EXCEPTION 'Inventory binding members require exact string types' USING ERRCODE = '23514'; END IF;
            IF member.key IN ('canonicalTenantId','canonicalVersionId','versionIdentityOperationId','intakeRequestId','intakeOperationId','sourceOperationId','applicationOperationId','applicationRequestId','appliedCommitId','operationId','fenceId','actorAccountId','selectedCommitId','publicationFence')
                AND (member.value #>> '{}') !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                OR member.key IN ('canonicalTenantId','canonicalVersionId','versionIdentityOperationId','intakeRequestId','intakeOperationId','sourceOperationId','applicationOperationId','applicationRequestId','appliedCommitId','operationId','fenceId','actorAccountId','selectedCommitId','publicationFence')
                AND (member.value #>> '{}') = '00000000-0000-0000-0000-000000000000' THEN
                RAISE EXCEPTION 'Canonical nonzero inventory UUID required' USING ERRCODE = '23514'; END IF;
            IF member.key IN ('intakeRequestDigest','sourceEvidenceDigest','intakeReceiptDigest','bindingDigest','appliedResultDigest','selectionDigest')
                AND (member.value #>> '{}') !~ '^sha256:[0-9a-f]{64}$' THEN
                RAISE EXCEPTION 'Canonical inventory digest required' USING ERRCODE = '23514'; END IF;
        END LOOP;
    END LOOP;
    IF owner->>'targetNamespace' !~ '^[a-z0-9]([a-z0-9-]*[a-z0-9])?$' OR length(owner->>'targetNamespace') > 63
        OR frozen->>'versionStateEpoch' !~ '^[1-9][0-9]*$' OR (frozen->>'versionStateEpoch')::NUMERIC > 9223372036854775807
        OR frozen->>'requestDigest' !~ '^[0-9a-f]{64}$' OR checkpoint->>'contentDigest' !~ '^[0-9a-f]{64}$'
        OR jsonb_typeof(checkpoint->'digestSchemaVersion') <> 'number' OR checkpoint->>'digestSchemaVersion' !~ '^[1-9][0-9]*$'
        OR (checkpoint->>'digestSchemaVersion')::NUMERIC > 2147483647
        OR btrim(account_order->>'publicationRequestId') = '' OR btrim(account_order->>'publicationRequestId') <> account_order->>'publicationRequestId'
        OR btrim(frozen->>'publicationRequestId') = '' OR btrim(frozen->>'publicationRequestId') <> frozen->>'publicationRequestId'
        OR btrim(frozen->>'publishWorkflowId') = '' OR btrim(frozen->>'publishWorkflowId') <> frozen->>'publishWorkflowId'
        OR model->>'graphDigest' !~ '^sha256:[0-9a-f]{64}$' OR model->>'topologyResultDigest' !~ '^sha256:[0-9a-f]{64}$'
        OR jsonb_typeof(model->'modelId') <> 'string' OR jsonb_typeof(model->'graphDigest') <> 'string'
        OR jsonb_typeof(model->'topologyResultDigest') <> 'string'
        OR model->'generationRuleFields' <> '["id","name","scopeType","scopeId","value"]'::JSONB
        OR model->'regionFields' <> '["id","shardId","name","weather","generationSeed","generatorType","generatorParams","spacingMultiplier"]'::JSONB
        OR model->'zoneFields' <> '["id","regionId","name"]'::JSONB
        OR model->'roomFields' <> '["id","zoneId","name","description","nameLocalizedVariantsJson","descriptionLocalizedVariantsJson"]'::JSONB
        OR model->'roomExitFields' <> '["id","fromRoomId","toRoomId","direction","cost"]'::JSONB
        OR model->'spawnBindingFields' <> '["id","roomId","entityTemplateType","entityReference.kind","entityReference.tenantId","entityReference.versionId","entityReference.templateId","spawnCount","respawnDelaySeconds"]'::JSONB
        OR jsonb_typeof(model->'familyCounts') <> 'array' OR jsonb_array_length(model->'familyCounts') <> 6
        OR jsonb_typeof(model->'regionGeneratorInputs') <> 'array' OR jsonb_typeof(model->'spawnBindingInputs') <> 'array'
        OR jsonb_typeof(model->'spawnBindingCount') <> 'number' OR model->>'spawnBindingCount' !~ '^(0|[1-9][0-9]*)$'
        OR (model->>'spawnBindingCount')::NUMERIC > 2147483647 THEN
        RAISE EXCEPTION 'Unsupported public inventory source profile' USING ERRCODE = '23514'; END IF;
    FOR i IN 0..5 LOOP
        item := model->'familyCounts'->i;
        IF jsonb_typeof(item) <> 'object' OR NOT item ?& ARRAY['family','rowCount']
            OR (SELECT count(*) FROM jsonb_object_keys(item)) <> 2
            OR item->'family' IS DISTINCT FROM to_jsonb((ARRAY['REGION','ZONE','ROOM','ROOM_EXIT','GENERATION_RULE','WORLD_ENTITY_SPAWN_BINDING'])[i+1])
            OR jsonb_typeof(item->'rowCount') IS DISTINCT FROM 'number' OR item->>'rowCount' !~ '^(0|[1-9][0-9]*)$'
            OR (item->>'rowCount')::NUMERIC > 2147483647 THEN
            RAISE EXCEPTION 'Incomplete source family enumeration' USING ERRCODE = '23514'; END IF;
        counts := array_append(counts, (item->>'rowCount')::INTEGER);
    END LOOP;
    IF counts[3] < 1 OR counts[5] <> 0 OR counts[1] <> jsonb_array_length(model->'regionGeneratorInputs')
        OR counts[6] <> jsonb_array_length(model->'spawnBindingInputs') OR counts[6] <> (model->>'spawnBindingCount')::INTEGER THEN
        RAISE EXCEPTION 'Source inventory counts differ from explicit inputs' USING ERRCODE = '23514'; END IF;
    previous_key := NULL;
    FOR item IN SELECT * FROM jsonb_array_elements(model->'regionGeneratorInputs') LOOP
        IF jsonb_typeof(item) <> 'object' OR NOT item ?& ARRAY['regionTemplateId','generatorType','generatorParams']
            OR (SELECT count(*) FROM jsonb_object_keys(item)) <> 3
            OR jsonb_typeof(item->'regionTemplateId') IS DISTINCT FROM 'string'
            OR item->>'regionTemplateId' !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
            OR item->>'regionTemplateId' = '00000000-0000-0000-0000-000000000000'
            OR previous_key COLLATE "C" >= (item->>'regionTemplateId') COLLATE "C"
            OR item->'generatorType' IS DISTINCT FROM '""'::JSONB OR item->'generatorParams' IS DISTINCT FROM '""'::JSONB THEN
            RAISE EXCEPTION 'Unsupported or unordered region generator input' USING ERRCODE = '23514'; END IF;
        previous_key := item->>'regionTemplateId';
    END LOOP;
    previous_key := NULL;
    FOR item IN SELECT * FROM jsonb_array_elements(model->'spawnBindingInputs') LOOP
        IF jsonb_typeof(item) <> 'object' OR NOT item ?& ARRAY['bindingTemplateId','roomTemplateId','entityTemplateType','entityReferenceKind','entityTenantId','entityVersionId','entityTemplateId','spawnCount','respawnDelaySeconds']
            OR (SELECT count(*) FROM jsonb_object_keys(item)) <> 9 THEN
            RAISE EXCEPTION 'Incomplete spawn input' USING ERRCODE = '23514'; END IF;
        FOR member IN SELECT * FROM jsonb_each(item) LOOP
            IF member.key NOT IN ('spawnCount','respawnDelaySeconds') AND jsonb_typeof(member.value) IS DISTINCT FROM 'string' THEN
                RAISE EXCEPTION 'Spawn reference exact string required' USING ERRCODE = '23514'; END IF;
            IF member.key IN ('bindingTemplateId','roomTemplateId','entityTenantId','entityVersionId','entityTemplateId')
                AND ((member.value #>> '{}') !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    OR (member.value #>> '{}') = '00000000-0000-0000-0000-000000000000') THEN
                RAISE EXCEPTION 'Canonical spawn UUID required' USING ERRCODE = '23514'; END IF;
        END LOOP;
        IF item->>'entityReferenceKind' <> 'ENTITY_TEMPLATE_REFERENCE_TYPE_CANONICAL_UUID'
            OR item->>'entityTenantId' <> owner->>'canonicalTenantId' OR item->>'entityVersionId' <> owner->>'canonicalVersionId'
            OR item->>'entityTemplateType' NOT IN ('ITEM','NPC')
            OR jsonb_typeof(item->'spawnCount') IS DISTINCT FROM 'number' OR item->>'spawnCount' !~ '^[1-9][0-9]*$'
            OR (item->>'spawnCount')::NUMERIC > 2147483647
            OR jsonb_typeof(item->'respawnDelaySeconds') IS DISTINCT FROM 'number' OR item->>'respawnDelaySeconds' !~ '^(0|[1-9][0-9]*)$'
            OR (item->>'respawnDelaySeconds')::NUMERIC > 2147483647
            OR previous_key COLLATE "C" >= (item->>'bindingTemplateId') COLLATE "C" THEN
            RAISE EXCEPTION 'Unsupported or unordered scoped spawn input' USING ERRCODE = '23514'; END IF;
        previous_key := item->>'bindingTemplateId';
    END LOOP;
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
-- [jooq ignore stop]
