-- [jooq ignore start]
-- The World owner adapter supplies the independently authenticated Game Session draining receipt.
-- Retain the exact operation before the lifecycle CAS so raw World row mutations still refuse.
CREATE TABLE world_fixture_termination_intent (
    world_instance_id BIGINT PRIMARY KEY REFERENCES world_instance(id) ON DELETE RESTRICT,
    canonical_game_instance_id UUID NOT NULL UNIQUE,
    termination_request_id VARCHAR(128) NOT NULL CHECK (btrim(termination_request_id) <> ''),
    expected_lifecycle_epoch BIGINT NOT NULL CHECK (expected_lifecycle_epoch > 0),
    expected_row_version BIGINT NOT NULL CHECK (expected_row_version >= 0),
    registry_revision BIGINT NOT NULL CHECK (registry_revision > 0),
    artifact_digest VARCHAR(71) NOT NULL CHECK (artifact_digest ~ '^sha256:[0-9a-f]{64}$'),
    draining_evidence BYTEA NOT NULL CHECK (octet_length(draining_evidence) BETWEEN 1 AND 16384),
    evidence_inserted_full_xid XID8 NOT NULL DEFAULT pg_current_xact_id(),
    FOREIGN KEY (canonical_game_instance_id)
        REFERENCES world_runtime_required_owner_snapshot(canonical_game_instance_id) ON DELETE RESTRICT
);
REVOKE ALL ON world_fixture_termination_intent FROM PUBLIC;
CREATE TRIGGER world_fixture_termination_intent_immutable
    BEFORE UPDATE OR DELETE ON world_fixture_termination_intent
    FOR EACH ROW EXECUTE FUNCTION world_runtime_registry_immutable();
CREATE TRIGGER world_fixture_termination_intent_no_truncate
    BEFORE TRUNCATE ON world_fixture_termination_intent
    FOR EACH STATEMENT EXECUTE FUNCTION world_runtime_registry_immutable();

CREATE FUNCTION world_fixture_termination_transition_matches(old_row JSONB, new_row JSONB)
RETURNS BOOLEAN LANGUAGE SQL VOLATILE
SET search_path = pg_catalog, "${serviceSchema}" AS $$
    SELECT old_row->>'canonical_authority_kind' = 'RUN_OWNED_FIXTURE'
        AND old_row->>'status' = 'ACTIVE' AND new_row->>'status' = 'TERMINATING'
        AND old_row->>'termination_request_id' IS NULL
        AND (new_row->>'lifecycle_epoch')::BIGINT = (old_row->>'lifecycle_epoch')::BIGINT + 1
        AND (new_row->>'row_version')::BIGINT = (old_row->>'row_version')::BIGINT + 1
        AND (old_row - ARRAY['status','lifecycle_epoch','row_version','termination_request_id'])
            = (new_row - ARRAY['status','lifecycle_epoch','row_version','termination_request_id'])
        AND EXISTS (
            SELECT 1 FROM world_fixture_termination_intent i
            WHERE i.world_instance_id=(old_row->>'id')::BIGINT
                AND i.canonical_game_instance_id=(old_row->>'canonical_game_instance_id')::UUID
                AND i.expected_lifecycle_epoch=(old_row->>'lifecycle_epoch')::BIGINT
                AND i.expected_row_version=(old_row->>'row_version')::BIGINT
                AND i.termination_request_id=new_row->>'termination_request_id'
                AND i.evidence_inserted_full_xid=pg_current_xact_id()
        );
$$;
REVOKE ALL ON FUNCTION world_fixture_termination_transition_matches(JSONB,JSONB) FROM PUBLIC;

DO $migration$
DECLARE
    definition TEXT;
    refusal TEXT := $anchor$        RAISE EXCEPTION 'Run-owned fixture World row mutations are disabled'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_guard_canonical_activation_transition()'::REGPROCEDURE)
        INTO STRICT definition;
    IF (length(definition)-length(replace(definition,refusal,'')))/length(refusal) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one fixture lifecycle denial anchor';
    END IF;
    EXECUTE replace(definition,refusal,$allow$        IF "${serviceSchema}".world_fixture_termination_transition_matches(to_jsonb(OLD),to_jsonb(NEW)) THEN
            RETURN NEW;
        END IF;
$allow$ || refusal);

    refusal := $anchor$        RAISE EXCEPTION
            'World tenant key is reserved for a canonical authored source; no exact transaction execution manifest'$anchor$;
    SELECT pg_get_functiondef('"${serviceSchema}".world_claim_legacy_numeric_tenant_key()'::REGPROCEDURE)
        INTO STRICT definition;
    IF (length(definition)-length(replace(definition,refusal,'')))/length(refusal) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World canonical tenant denial guard';
    END IF;
    EXECUTE replace(definition,refusal,$allow$        IF TG_OP = 'UPDATE' AND TG_TABLE_SCHEMA = '${serviceSchema}'
            AND TG_TABLE_NAME = 'world_instance'
            AND "${serviceSchema}".world_fixture_termination_transition_matches(old_row,new_row) THEN
            RETURN NEW;
        END IF;
$allow$ || refusal);
END;
$migration$;

CREATE FUNCTION world_begin_run_owned_fixture_termination(
    p_instance UUID, p_expected_epoch BIGINT, p_request VARCHAR, p_draining_evidence BYTEA
) RETURNS world_instance
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${serviceSchema}" AS $$
DECLARE
    association world_canonical_instance_association%ROWTYPE;
    lifecycle world_instance%ROWTYPE;
    frozen world_runtime_required_owner_snapshot%ROWTYPE;
    previous world_fixture_termination_intent%ROWTYPE;
    draining JSONB;
BEGIN
    IF p_request IS NULL OR length(p_request) NOT BETWEEN 1 AND 128 OR btrim(p_request) <> p_request
        OR p_draining_evidence IS NULL OR octet_length(p_draining_evidence) NOT BETWEEN 1 AND 16384 THEN
        RAISE EXCEPTION 'Exact authenticated fixture draining operation required' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT association FROM world_canonical_instance_association
    WHERE canonical_game_instance_id=p_instance AND canonical_authority_kind='RUN_OWNED_FIXTURE' FOR UPDATE;
    SELECT * INTO STRICT lifecycle FROM world_instance
    WHERE id=association.world_instance_id AND canonical_game_instance_id=p_instance
        AND canonical_authority_kind='RUN_OWNED_FIXTURE' FOR UPDATE;
    SELECT * INTO STRICT frozen FROM world_runtime_required_owner_snapshot
    WHERE canonical_game_instance_id=p_instance AND target_namespace=association.canonical_target_namespace;
    SELECT * INTO previous FROM world_fixture_termination_intent WHERE world_instance_id=lifecycle.id;
    IF FOUND THEN
        IF ROW(previous.canonical_game_instance_id,previous.termination_request_id,previous.expected_lifecycle_epoch,
            previous.registry_revision,previous.artifact_digest,previous.draining_evidence)
            IS DISTINCT FROM ROW(p_instance,p_request,p_expected_epoch,frozen.registry_revision,
                frozen.artifact_digest,p_draining_evidence)
            OR lifecycle.termination_request_id IS DISTINCT FROM p_request
            OR lifecycle.status NOT IN ('TERMINATING','TERMINATED') THEN
            RAISE EXCEPTION 'Fixture termination conflicts with the retained operation' USING ERRCODE='23514';
        END IF;
        RETURN lifecycle;
    END IF;
    draining := convert_from(p_draining_evidence,'UTF8')::JSONB;
    IF lifecycle.status <> 'ACTIVE' OR lifecycle.lifecycle_epoch IS DISTINCT FROM p_expected_epoch
        OR draining IS DISTINCT FROM jsonb_build_object(
            'schema','firemud.game-session-run-owned-fixture-draining/v1',
            'namespace',association.canonical_target_namespace,
            'canonicalTenantId',association.canonical_tenant_id,
            'canonicalGameInstanceId',p_instance,
            'gameSessionTenantId',association.game_session_tenant_id,
            'gameSessionGameInstanceId',association.game_session_game_instance_id,
            'terminationRequestId',p_request,
            'status','STOPPING',
            'worldLifecycleEpoch',p_expected_epoch,
            'fixtureProvenanceDigest',association.fixture_provenance_digest)
        OR convert_to(draining::TEXT,'UTF8') <> p_draining_evidence THEN
        RAISE EXCEPTION 'Game Session draining evidence does not match the World lifecycle' USING ERRCODE='23514';
    END IF;
    INSERT INTO world_fixture_termination_intent(world_instance_id,canonical_game_instance_id,termination_request_id,
        expected_lifecycle_epoch,expected_row_version,registry_revision,artifact_digest,draining_evidence)
    VALUES(lifecycle.id,p_instance,p_request,p_expected_epoch,lifecycle.row_version,
        frozen.registry_revision,frozen.artifact_digest,p_draining_evidence);
    UPDATE world_instance SET status='TERMINATING', termination_request_id=p_request,
        lifecycle_epoch=lifecycle.lifecycle_epoch+1, row_version=lifecycle.row_version+1
    WHERE id=lifecycle.id AND status='ACTIVE' AND lifecycle_epoch=p_expected_epoch
        AND row_version=lifecycle.row_version
    RETURNING * INTO STRICT lifecycle;
    RETURN lifecycle;
END;
$$;
REVOKE ALL ON FUNCTION world_begin_run_owned_fixture_termination(UUID,BIGINT,VARCHAR,BYTEA) FROM PUBLIC;

INSERT INTO world_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition)
VALUES ('world_fixture_termination_intent','world_fixture_termination_intent','PROVENANCE','NOT_PAYLOAD','PROVENANCE_ONLY');

DO $migration$
DECLARE
    installed_definition TEXT;
    catalog_definition TEXT;
    installed_anchor TEXT := $anchor$AND script='V1070.3__world_run_owned_fixture_local_termination.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070.3'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070.3','V1070.3__world_run_owned_fixture_local_termination.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World V1070.3 catalog installation marker and history predicate';
    END IF;
    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070.3__world_run_owned_fixture_local_termination.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.4'
        AND script='V1070.4__world_run_owned_fixture_begin_termination.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070.3' AND version IS DISTINCT FROM '1070.4'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.4','V1070.4__world_run_owned_fixture_begin_termination.sql'$replacement$);
END;
$migration$;

INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
