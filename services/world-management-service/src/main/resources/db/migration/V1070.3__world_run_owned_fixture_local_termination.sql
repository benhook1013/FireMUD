-- [jooq ignore start]
-- Private one-use authorizations are consumed by the existing canonical tenant guard.
CREATE TABLE world_fixture_topology_delete_execution (
    transaction_id XID8 NOT NULL,
    relation_name TEXT NOT NULL CHECK (relation_name IN
        ('room_instance_exit','room_instance','zone_instance','region_instance')),
    row_id BIGINT NOT NULL,
    row_image JSONB NOT NULL,
    PRIMARY KEY (transaction_id, relation_name, row_id)
);
REVOKE ALL ON world_fixture_topology_delete_execution FROM PUBLIC;
INSERT INTO world_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition)
VALUES ('world_fixture_topology_delete_execution','world_fixture_topology_delete_execution',
    'CONTROL','NOT_PAYLOAD','CONTROL_ONLY');

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$        RAISE EXCEPTION
            'World tenant key is reserved for a canonical authored source; no exact transaction execution manifest'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_claim_legacy_numeric_tenant_key()'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exact World canonical tenant denial guard';
    END IF;
    EXECUTE replace(original,anchor,$replacement$        IF TG_OP = 'DELETE' AND TG_TABLE_SCHEMA = '${serviceSchema}' AND
            TG_TABLE_NAME IN ('room_instance_exit','room_instance','zone_instance','region_instance') THEN
            DELETE FROM "${serviceSchema}".world_fixture_topology_delete_execution permit
            WHERE permit.transaction_id=pg_current_xact_id()
                AND permit.relation_name=TG_TABLE_NAME
                AND permit.row_id=(old_row->>'id')::BIGINT AND permit.row_image=old_row;
            IF FOUND THEN RETURN OLD; END IF;
        END IF;
$replacement$ || anchor);
END;
$migration$;

CREATE FUNCTION world_cleanup_run_owned_fixed_preset(
    p_instance UUID, p_namespace VARCHAR, p_tenant UUID, p_playable_namespace UUID,
    p_scope VARCHAR, p_epoch BIGINT, p_request VARCHAR, p_revision BIGINT,
    p_artifact_digest VARCHAR, p_world_row BIGINT, p_private_game_instance BIGINT
) RETURNS world_runtime_termination_owner_ack
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${serviceSchema}" AS $$
DECLARE
    association world_canonical_instance_association%ROWTYPE;
    lifecycle world_instance%ROWTYPE;
    frozen world_runtime_termination_owner_snapshot%ROWTYPE;
    retained world_runtime_termination_owner_ack%ROWTYPE;
    topology JSONB;
    evidence BYTEA;
    relation TEXT;
    expected_count INTEGER;
    actual_count INTEGER;
    world_owner CONSTANT TEXT := 'world-management-service';
BEGIN
    -- The canonical writers lock association before lifecycle.
    SELECT * INTO association FROM world_canonical_instance_association a
    WHERE a.canonical_game_instance_id=p_instance AND a.canonical_authority_kind='RUN_OWNED_FIXTURE'
        AND a.canonical_target_namespace=p_namespace AND a.canonical_tenant_id=p_tenant
        AND a.playable_state_namespace_id=p_playable_namespace AND a.playable_state_scope=p_scope
        AND a.world_instance_id=p_world_row AND a.private_game_instance_key=p_private_game_instance
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Exact run-owned World association required for cleanup' USING ERRCODE='23514';
    END IF;
    SELECT * INTO lifecycle FROM world_instance w
    WHERE w.id=association.world_instance_id AND w.tenant_id=association.local_tenant_key
        AND w.game_instance_id=association.private_game_instance_key
        AND w.version_id=association.local_version_key AND w.canonical_game_instance_id=p_instance
        AND w.canonical_target_namespace=p_namespace AND w.canonical_tenant_id=p_tenant
        AND w.playable_state_namespace_id=p_playable_namespace AND w.playable_state_scope=p_scope
        AND w.canonical_authority_kind='RUN_OWNED_FIXTURE'
        AND 'sha256:' || w.run_owned_fixture_binding_sha256=association.preparation_input_digest
        AND w.status='TERMINATING' AND w.lifecycle_epoch=p_epoch AND w.termination_request_id=p_request
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Exact TERMINATING World lifecycle required for cleanup' USING ERRCODE='23514';
    END IF;
    SELECT s.* INTO frozen FROM world_runtime_termination_owner_snapshot s
    JOIN world_runtime_required_owner_snapshot launch USING (canonical_game_instance_id)
    JOIN world_runtime_installation_registration artifact ON artifact.revision=s.registry_revision
        AND artifact.artifact_digest=s.artifact_digest AND artifact.target_namespace=s.target_namespace
    WHERE s.canonical_game_instance_id=p_instance AND s.target_namespace=p_namespace
        AND s.canonical_tenant_id=p_tenant AND s.playable_state_namespace_id=p_playable_namespace
        AND s.playable_state_scope=p_scope AND s.lifecycle_epoch=p_epoch
        AND s.termination_request_id=p_request AND s.registry_revision=p_revision
        AND s.artifact_digest=p_artifact_digest AND s.xmin<>pg_current_xact_id()::xid
        AND launch.registry_revision=s.registry_revision
        AND launch.target_namespace=s.target_namespace AND launch.artifact_digest=s.artifact_digest
        AND launch.required_owners=s.required_owners
        AND s.required_owners=world_runtime_required_owners(artifact.artifact_bytes);

    IF NOT FOUND OR (SELECT count(*) FROM jsonb_array_elements(frozen.required_owners) member
        WHERE member->>'ownerId'=world_owner)<>1 OR NOT EXISTS (
        SELECT 1 FROM jsonb_array_elements(frozen.required_owners) member
        CROSS JOIN LATERAL jsonb_array_elements(member->'catalogSources') source
        JOIN world_runtime_family_catalog_epoch catalog ON catalog.catalog_epoch::TEXT=source->>'epoch'
            AND catalog.catalog_digest=source->>'digest'
        WHERE member->>'ownerId'=world_owner AND member->>'containerKind'='APPLICATION'
            AND member->>'workloadName'=world_owner AND member->>'containerName'=world_owner
            AND source->>'contract'='world-runtime-family-catalog/v1'
            AND (SELECT array_agg(family->>'familyId' ORDER BY family->>'familyId' COLLATE "C")
                FROM jsonb_array_elements(member->'families') family
                WHERE family->>'catalogSourceId'=source->>'sourceId'
                    AND family->>'replacementClass'='S3'
                    AND family->'cleanupContract'=jsonb_build_object(
                        'operation','world-cleanup-run-owned-fixed-preset/v1',
                        'requestIdentity','world-runtime-termination-snapshot/v1',
                        'acknowledgement','world-run-owned-fixed-preset-cleanup-ack/v1',
                        'retention','world-run-owned-fixed-preset-retain-provenance/v1'))
                = ARRAY['region_instance','room_instance','room_instance_exit','world_instance','zone_instance']
            AND jsonb_array_length(member->'families')=5
    ) THEN
        RAISE EXCEPTION 'Exact frozen registered World cleanup contract required' USING ERRCODE='23514';
    END IF;

    SELECT jsonb_agg(jsonb_build_array(t.family,t.runtime_row_id) ORDER BY t.family COLLATE "C",t.runtime_row_id)
    INTO topology FROM world_canonical_instance_topology_identity t
    WHERE t.canonical_game_instance_id=p_instance AND t.world_instance_id=p_world_row;
    IF topology IS NULL OR NOT EXISTS (
        SELECT 1 FROM world_canonical_instance_preparation p
        JOIN world_run_owned_fixture_activation a ON a.world_instance_id=p.world_instance_id
            AND a.canonical_game_instance_id=p.canonical_game_instance_id
        WHERE p.canonical_game_instance_id=p_instance AND p.world_instance_id=p_world_row
            AND a.fixture_binding_sha256=lifecycle.run_owned_fixture_binding_sha256
            AND a.result_lifecycle_epoch+1=p_epoch
    ) OR (SELECT count(*) FROM jsonb_array_elements(topology) entry WHERE entry->>0='REGION')<>1
        OR (SELECT count(*) FROM jsonb_array_elements(topology) entry WHERE entry->>0='ZONE')<>1
        OR (SELECT count(*) FROM jsonb_array_elements(topology) entry WHERE entry->>0='ROOM')<>2
        OR (SELECT count(*) FROM jsonb_array_elements(topology) entry WHERE entry->>0='ROOM_EXIT')<>2 THEN
        RAISE EXCEPTION 'Exact retained fixed-preset preparation required' USING ERRCODE='23514';
    END IF;
    evidence := convert_to(jsonb_build_object('schema','world-run-owned-fixed-preset-cleanup-ack/v1',
        'ownerId',world_owner,'canonicalInstanceId',p_instance,'namespace',p_namespace,
        'canonicalTenantId',p_tenant,'playableStateNamespaceId',p_playable_namespace,'scope',p_scope,
        'lifecycleEpoch',p_epoch,'terminationRequestId',p_request,'registryRevision',p_revision,
        'artifactDigest',p_artifact_digest,'worldRow',p_world_row,'privateGameInstance',p_private_game_instance,
        'retainedLifecycle',true,'deletedTopology',topology)::TEXT,'UTF8');

    SELECT * INTO retained FROM world_runtime_termination_owner_ack ack
    WHERE ack.canonical_game_instance_id=p_instance AND ack.owner_id=world_owner;
    IF FOUND THEN
        IF retained.evidence_bytes IS DISTINCT FROM evidence THEN
            RAISE EXCEPTION 'Retained World cleanup acknowledgement differs' USING ERRCODE='23514';
        END IF;
        RETURN retained;
    END IF;

    IF EXISTS (SELECT 1 FROM initial_admission_bind_hold h
        WHERE h.canonical_game_instance_id=p_instance
            AND h.status NOT IN ('COMMITTED','ABORTED'))
        OR EXISTS (SELECT 1 FROM character_location l
        WHERE l.world_instance_id=p_world_row OR l.canonical_game_instance_id=p_instance)
        OR EXISTS (SELECT 1 FROM world_canonical_initial_player_location_operation l
            WHERE l.world_instance_id=p_world_row OR l.canonical_game_instance_id=p_instance)
        OR EXISTS (SELECT 1 FROM world_event e WHERE e.tenant_id=lifecycle.tenant_id
            AND e.game_instance_id=p_private_game_instance)
        OR EXISTS (SELECT 1 FROM region_instance r WHERE r.world_instance_id=p_world_row
            AND (r.weather IS NOT NULL OR
                ROW(r.tenant_id,r.game_instance_id) IS DISTINCT FROM
                ROW(lifecycle.tenant_id,p_private_game_instance)))
        OR EXISTS (SELECT 1 FROM instance i
            JOIN world_canonical_instance_topology_identity t ON t.family='ZONE'
                AND t.template_private_row_key=i.zone_id
            WHERE t.world_instance_id=p_world_row) THEN
        RAISE EXCEPTION 'World fixture contains unsupported runtime state' USING ERRCODE='23514';
    END IF;

    FOR relation,expected_count IN SELECT * FROM (VALUES
        ('room_instance_exit',2),('room_instance',2),('zone_instance',1),('region_instance',1))
        AS families(relation_name,row_count)
    LOOP
        EXECUTE format(
            'SELECT count(*) FROM %I WHERE tenant_id=$1 AND game_instance_id=$2',relation)
        INTO actual_count USING lifecycle.tenant_id,p_private_game_instance;
        IF actual_count<>expected_count THEN
            RAISE EXCEPTION 'World fixed-preset topology count differs for %',relation USING ERRCODE='23514';
        END IF;
        EXECUTE format(
            'INSERT INTO world_fixture_topology_delete_execution
                SELECT pg_current_xact_id(),$1,r.id,to_jsonb(r) FROM %I r
                JOIN world_canonical_instance_topology_identity t ON t.runtime_row_id=r.id
                    AND t.family=upper(replace($1,''_instance'',''''))
                WHERE t.world_instance_id=$2 AND t.canonical_game_instance_id=$3 AND
                    r.tenant_id=$4 AND r.game_instance_id=$5 AND r.version=0 %s',relation,
            CASE relation
                WHEN 'region_instance' THEN 'AND r.world_instance_id=$2 AND r.canonical_region_instance_id=t.runtime_identity'
                WHEN 'zone_instance' THEN 'AND r.canonical_zone_instance_id=t.runtime_identity AND r.template_zone_id=t.template_private_row_key
                    AND EXISTS (SELECT 1 FROM world_canonical_instance_topology_identity parent
                        WHERE parent.world_instance_id=$2 AND parent.family=''REGION'' AND parent.runtime_row_id=r.region_instance_id)'
                WHEN 'room_instance' THEN 'AND r.room_instance_row_id=t.runtime_room_instance_id AND r.template_room_id=t.template_private_row_key
                    AND EXISTS (SELECT 1 FROM world_canonical_instance_topology_identity parent
                        WHERE parent.world_instance_id=$2 AND parent.family=''REGION'' AND parent.runtime_row_id=r.region_instance_id)
                    AND EXISTS (SELECT 1 FROM world_canonical_instance_topology_identity parent
                        WHERE parent.world_instance_id=$2 AND parent.family=''ZONE'' AND parent.runtime_row_id=r.zone_instance_id)'
                WHEN 'room_instance_exit' THEN 'AND EXISTS (SELECT 1 FROM world_canonical_instance_topology_identity parent
                        WHERE parent.world_instance_id=$2 AND parent.family=''ROOM'' AND parent.runtime_row_id=r.from_room_instance_record_id)
                    AND EXISTS (SELECT 1 FROM world_canonical_instance_topology_identity parent
                        WHERE parent.world_instance_id=$2 AND parent.family=''ROOM'' AND parent.runtime_row_id=r.to_room_instance_record_id)'
            END)
        USING relation,p_world_row,p_instance,lifecycle.tenant_id,p_private_game_instance;
        GET DIAGNOSTICS actual_count=ROW_COUNT;
        IF actual_count<>expected_count THEN
            RAISE EXCEPTION 'World fixed-preset topology identity differs for %',relation USING ERRCODE='23514';
        END IF;
        EXECUTE format(
            'DELETE FROM %I r USING world_fixture_topology_delete_execution permit
                WHERE permit.transaction_id=pg_current_xact_id() AND permit.relation_name=$1
                    AND r.id=permit.row_id AND to_jsonb(r)=permit.row_image',relation)
        USING relation;
        GET DIAGNOSTICS actual_count=ROW_COUNT;
        IF actual_count<>expected_count OR EXISTS (SELECT 1 FROM world_fixture_topology_delete_execution permit
            WHERE permit.transaction_id=pg_current_xact_id()) THEN
            RAISE EXCEPTION 'Exact World topology cleanup failed for %',relation USING ERRCODE='23514';
        END IF;
    END LOOP;
    RETURN world_runtime_record_termination_owner_ack(p_instance,p_namespace,p_tenant,
        p_playable_namespace,p_scope,p_epoch,p_request,p_revision,p_artifact_digest,world_owner,
        evidence,'sha256:'||encode(sha256(evidence),'hex'));
END;
$$;
REVOKE ALL ON FUNCTION world_cleanup_run_owned_fixed_preset(
    UUID,VARCHAR,UUID,UUID,VARCHAR,BIGINT,VARCHAR,BIGINT,VARCHAR,BIGINT,BIGINT) FROM PUBLIC;

-- Treat the successful post-commit Flyway history row as an installation marker.
DO $migration$
DECLARE
    installed_definition TEXT;
    catalog_definition TEXT;
    installed_anchor TEXT := $anchor$AND script='V1070.2__world_active_fixed_preset_physical_replay.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070.2'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070.2','V1070.2__world_active_fixed_preset_physical_replay.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World V1070.2 catalog installation marker and history predicate';
    END IF;

    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070.2__world_active_fixed_preset_physical_replay.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.3'
        AND script='V1070.3__world_run_owned_fixture_local_termination.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070.2' AND version IS DISTINCT FROM '1070.3'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.3','V1070.3__world_run_owned_fixture_local_termination.sql'$replacement$);
END;
$migration$;

-- The private cleanup owner advances the sealed World schema catalog epoch.
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
