-- The fixture drain receipt and first-OPEN evidence survive the loss of admission authority.
-- [jooq ignore start]

-- The row trigger serializes runtime mutations against existing binding transitions.
-- Let the trigger owner take those locks while the runtime role keeps read-only
-- access to the transition table.
ALTER FUNCTION reject_runtime_row_mutation_during_lease_bound_binding() SECURITY DEFINER;
ALTER FUNCTION reject_runtime_row_mutation_during_lease_bound_binding()
    SET search_path = pg_catalog, "${serviceSchema}", pg_temp;
REVOKE ALL ON FUNCTION reject_runtime_row_mutation_during_lease_bound_binding() FROM PUBLIC;

CREATE TABLE game_session_run_owned_fixture_drain (
    target_namespace VARCHAR(63) NOT NULL,
    canonical_tenant_id UUID NOT NULL,
    realm_id UUID NOT NULL,
    canonical_game_instance_id UUID NOT NULL,
    game_session_tenant_id BIGINT NOT NULL,
    game_instance_id BIGINT NOT NULL,
    initial_admission_request_id VARCHAR(128) NOT NULL,
    termination_request_id VARCHAR(128) NOT NULL CHECK (
        btrim(termination_request_id) = termination_request_id AND termination_request_id <> ''
        AND termination_request_id !~ '[[:cntrl:]]'),
    active_lifecycle_epoch BIGINT NOT NULL CHECK (active_lifecycle_epoch > 0),
    expected_runtime_row_version BIGINT NOT NULL CHECK (expected_runtime_row_version >= 0),
    expected_pointer_version BIGINT NOT NULL CHECK (expected_pointer_version > 0),
    pointer_id BIGINT NOT NULL UNIQUE REFERENCES gameplay_admission_pointer(id),
    original_open_pointer JSONB NOT NULL,
    fixture_provenance_digest VARCHAR(71) NOT NULL CHECK (
        fixture_provenance_digest ~ '^sha256:[0-9a-f]{64}$'),
    started_at TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT (statement_timestamp() AT TIME ZONE 'UTC'),
    inserted_full_xid XID8 NOT NULL DEFAULT pg_current_xact_id(),
    PRIMARY KEY (target_namespace, canonical_game_instance_id),
    UNIQUE (game_session_tenant_id, game_instance_id),
    FOREIGN KEY (target_namespace, initial_admission_request_id)
        REFERENCES game_session_run_owned_fixture_runtime_completion
            (target_namespace, initial_admission_request_id),
    FOREIGN KEY (game_session_tenant_id, game_instance_id) REFERENCES game_instances(tenant_id,id)
);
REVOKE ALL ON game_session_run_owned_fixture_drain FROM PUBLIC;

CREATE TRIGGER gs_fixture_drain_immutable
    BEFORE UPDATE OR DELETE ON game_session_run_owned_fixture_drain
    FOR EACH ROW EXECUTE FUNCTION reject_gs_run_owned_fixture_runtime_completion_mutation();
CREATE TRIGGER gs_fixture_drain_no_truncate
    BEFORE TRUNCATE ON game_session_run_owned_fixture_drain
    FOR EACH STATEMENT EXECUTE FUNCTION reject_gs_run_owned_fixture_runtime_completion_mutation();

-- A closed route keeps its canonical realm, namespace and catalog reference. The frozen
-- OPEN tuple remains available as history, with no runtime target on the current route.
CREATE FUNCTION gs_fixture_closed_pointer(drain game_session_run_owned_fixture_drain)
RETURNS gameplay_admission_pointer LANGUAGE SQL IMMUTABLE
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
    SELECT jsonb_populate_record(NULL::gameplay_admission_pointer, drain.original_open_pointer
        || jsonb_build_object(
            'representation_version',4,'admission_state','CLOSED',
            'pointer_version',drain.expected_pointer_version+1,'updated_at',drain.started_at,
            'tenant_id',NULL,'game_instance_id',NULL,'canonical_game_instance_id',NULL,
            'canonical_version_id',NULL,'runtime_version_id',NULL,
            'initial_admission_request_id',NULL,'initial_admission_request_digest',NULL,
            'initial_admission_origin_kind',NULL,'initial_admission_prior_pointer_version',NULL,
            'initial_admission_active_epoch',NULL,'initial_admission_hold_id',NULL,
            'initial_admission_hold_fence',NULL,'initial_admission_hold_binding_digest',NULL,
            'last_updated_by','game-session-run-owned-fixture-draining',
            'last_update_reason','Run-owned fixture termination'));
$$;
REVOKE ALL ON FUNCTION gs_fixture_closed_pointer(game_session_run_owned_fixture_drain) FROM PUBLIC;

DO $migration$
DECLARE
    original_check TEXT;
    guard_definition TEXT;
    anchor TEXT := $anchor$            RAISE EXCEPTION 'Canonical OPEN pointer is immutable outside the initial owner operation'$anchor$;
BEGIN
    SELECT pg_get_expr(conbin,conrelid) INTO STRICT original_check FROM pg_constraint
    WHERE conrelid='"${serviceSchema}".gameplay_admission_pointer'::regclass
        AND conname='chk_gameplay_admission_pointer_representation';
    ALTER TABLE gameplay_admission_pointer DROP CONSTRAINT chk_gameplay_admission_pointer_representation,
        DROP CONSTRAINT gameplay_admission_pointer_identity_pair_complete;
    EXECUTE 'ALTER TABLE gameplay_admission_pointer ADD CONSTRAINT chk_gameplay_admission_pointer_representation '
        || 'CHECK ((' || original_check || $closed$) OR (
            representation_version=4 AND admission_state IS NOT DISTINCT FROM 'CLOSED'
            AND target_namespace IS NOT NULL AND canonical_tenant_id IS NOT NULL
            AND realm_id IS NOT NULL AND playable_state_namespace_id IS NOT NULL
            AND tenant_id IS NULL AND game_instance_id IS NULL AND canonical_game_instance_id IS NULL
            AND canonical_version_id IS NULL AND runtime_version_id IS NULL
            AND initial_admission_request_id IS NULL AND initial_admission_request_digest IS NULL
            AND initial_admission_origin_kind IS NULL AND initial_admission_prior_pointer_version IS NULL
            AND initial_admission_active_epoch IS NULL AND initial_admission_hold_id IS NULL
            AND initial_admission_hold_fence IS NULL AND initial_admission_hold_binding_digest IS NULL
            AND pointer_version>1 AND catalog_revision>0))$closed$;
    ALTER TABLE gameplay_admission_pointer
        ADD CONSTRAINT gameplay_admission_pointer_identity_pair_complete CHECK (
            (representation_version=1 AND ((realm_id IS NULL)=(playable_state_namespace_id IS NULL)))
            OR (representation_version=2 AND realm_id IS NOT NULL AND playable_state_namespace_id IS NULL)
            OR (representation_version IN (3,4) AND realm_id IS NOT NULL AND playable_state_namespace_id IS NOT NULL));

    SELECT pg_get_functiondef('"${serviceSchema}".reject_game_session_canonical_closed_pointer_mutation()'::regprocedure)
        INTO STRICT guard_definition;
    IF (length(guard_definition)-length(replace(guard_definition,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected exact canonical OPEN immutability guard';
    END IF;
    EXECUTE replace(guard_definition,anchor,$allow$            IF NEW.representation_version=4 AND EXISTS (
                SELECT 1 FROM "${serviceSchema}".game_session_run_owned_fixture_drain drain
                WHERE drain.pointer_id=OLD.id AND drain.inserted_full_xid=pg_current_xact_id()
                    AND drain.original_open_pointer=to_jsonb(OLD)
                    AND to_jsonb("${serviceSchema}".gs_fixture_closed_pointer(drain))=to_jsonb(NEW)
            ) THEN
                RETURN NEW;
            END IF;
$allow$ || anchor);
END;
$migration$;

CREATE FUNCTION gs_guard_fixture_closed_pointer()
RETURNS TRIGGER LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
BEGIN
    IF TG_OP='TRUNCATE' THEN
        IF EXISTS (SELECT 1 FROM game_session_run_owned_fixture_drain) THEN
            RAISE EXCEPTION 'Fixture CLOSED pointer is durable' USING ERRCODE='23514';
        END IF;
        RETURN NULL;
    END IF;
    IF (TG_OP='INSERT' AND NEW.representation_version=4)
        OR (TG_OP IN ('UPDATE','DELETE') AND OLD.representation_version=4)
        OR (TG_OP='UPDATE' AND NEW.representation_version=4 AND OLD.representation_version<>3) THEN
        RAISE EXCEPTION 'Fixture CLOSED pointer only follows its exact OPEN drain' USING ERRCODE='23514';
    END IF;
    IF TG_OP='DELETE' THEN
        RETURN OLD;
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION gs_guard_fixture_closed_pointer() FROM PUBLIC;
CREATE TRIGGER gs_fixture_closed_pointer_guard
    BEFORE INSERT OR UPDATE OR DELETE ON gameplay_admission_pointer
    FOR EACH ROW EXECUTE FUNCTION gs_guard_fixture_closed_pointer();
CREATE TRIGGER gs_fixture_closed_pointer_no_truncate
    BEFORE TRUNCATE ON gameplay_admission_pointer
    FOR EACH STATEMENT EXECUTE FUNCTION gs_guard_fixture_closed_pointer();

CREATE FUNCTION gs_guard_fixture_draining_runtime()
RETURNS TRIGGER LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
DECLARE
    drain game_session_run_owned_fixture_drain%ROWTYPE;
BEGIN
    SELECT * INTO drain FROM game_session_run_owned_fixture_drain
    WHERE game_session_tenant_id=OLD.tenant_id AND game_instance_id=OLD.id;
    IF NOT FOUND THEN
        IF TG_OP='DELETE' THEN
            RETURN OLD;
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP='UPDATE' AND drain.inserted_full_xid=pg_current_xact_id()
        AND OLD.status='RUNNING' AND OLD.row_version=drain.expected_runtime_row_version
        AND OLD.game_instance_uuid=drain.canonical_game_instance_id
        AND NEW.status='STOPPING' AND NEW.row_version=OLD.row_version+1
        AND (to_jsonb(NEW)-ARRAY['status','row_version'])=(to_jsonb(OLD)-ARRAY['status','row_version']) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'Frozen fixture drain cannot be changed or compensated' USING ERRCODE='23514';
END;
$$;
REVOKE ALL ON FUNCTION gs_guard_fixture_draining_runtime() FROM PUBLIC;
CREATE TRIGGER gs_fixture_draining_runtime_guard
    BEFORE UPDATE OR DELETE ON game_instances
    FOR EACH ROW EXECUTE FUNCTION gs_guard_fixture_draining_runtime();

CREATE FUNCTION gs_require_fixture_drain_origin()
RETURNS TRIGGER LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
BEGIN
    IF NEW.inserted_full_xid IS DISTINCT FROM pg_current_xact_id() OR NOT EXISTS (
        SELECT 1 FROM gameplay_admission_pointer pointer
        JOIN game_session_run_owned_fixture_runtime_completion completion
            ON completion.target_namespace=pointer.target_namespace
            AND completion.initial_admission_request_id=pointer.initial_admission_request_id
        JOIN game_session_canonical_initial_admission_attempt attempt
            ON attempt.target_namespace=completion.target_namespace
            AND attempt.initial_admission_request_id=completion.initial_admission_request_id
            AND attempt.status='COMMITTED' AND attempt.pointer_id=pointer.id
            AND attempt.pointer_version=pointer.pointer_version
            AND attempt.fixture_provenance_digest=completion.fixture_provenance_digest
        JOIN game_session_canonical_initial_admission_intent intent
            ON intent.target_namespace=completion.target_namespace
            AND intent.initial_admission_request_id=completion.initial_admission_request_id
            AND intent.state='TERMINAL'
        JOIN game_session_canonical_instance_launch launch
            ON launch.target_namespace=completion.target_namespace
            AND launch.game_instance_uuid=completion.canonical_game_instance_id
            AND launch.game_session_tenant_id=completion.game_session_tenant_id
            AND launch.game_instance_id=completion.game_instance_id
            AND launch.control_plane_request_id=completion.control_plane_request_id
            AND launch.fixture_policy_request_bytes IS NOT NULL
            AND launch.fixture_policy_seal_evidence_digest=completion.fixture_provenance_digest
        JOIN game_instances runtime ON runtime.tenant_id=completion.game_session_tenant_id
            AND runtime.id=completion.game_instance_id
            AND runtime.game_instance_uuid=completion.canonical_game_instance_id
            AND runtime.version_id=attempt.runtime_version_id
            AND runtime.run_owned_start_request_id=completion.control_plane_request_id
        WHERE pointer.id=NEW.pointer_id AND pointer.representation_version=3 AND pointer.admission_state='OPEN'
            AND pointer.pointer_version=NEW.expected_pointer_version AND to_jsonb(pointer)=NEW.original_open_pointer
            AND pointer.canonical_game_instance_id=NEW.canonical_game_instance_id
            AND pointer.initial_admission_active_epoch=NEW.active_lifecycle_epoch
            AND completion.target_namespace=NEW.target_namespace AND completion.canonical_tenant_id=NEW.canonical_tenant_id
            AND completion.realm_id=NEW.realm_id AND completion.canonical_game_instance_id=NEW.canonical_game_instance_id
            AND completion.game_session_tenant_id=NEW.game_session_tenant_id AND completion.game_instance_id=NEW.game_instance_id
            AND completion.initial_admission_request_id=NEW.initial_admission_request_id
            AND completion.active_lifecycle_epoch=NEW.active_lifecycle_epoch
            AND completion.fixture_provenance_digest=NEW.fixture_provenance_digest
            AND runtime.status='RUNNING' AND runtime.row_version=NEW.expected_runtime_row_version
            AND runtime.row_version>=completion.completed_running_row_version
        FOR UPDATE OF pointer,runtime FOR SHARE OF attempt
    ) THEN
        RAISE EXCEPTION 'Fixture drain requires its exact completed RUNNING and OPEN compare-and-set'
            USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION gs_require_fixture_drain_origin() FROM PUBLIC;
CREATE TRIGGER gs_fixture_drain_requires_exact_origin
    BEFORE INSERT ON game_session_run_owned_fixture_drain
    FOR EACH ROW EXECUTE FUNCTION gs_require_fixture_drain_origin();

CREATE FUNCTION gs_require_fixture_drain_committed_state()
RETURNS TRIGGER LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM gameplay_admission_pointer pointer WHERE pointer.id=NEW.pointer_id
            AND to_jsonb(pointer)=to_jsonb(gs_fixture_closed_pointer(NEW))
    ) OR NOT EXISTS (
        SELECT 1 FROM game_instances runtime
        WHERE runtime.tenant_id=NEW.game_session_tenant_id AND runtime.id=NEW.game_instance_id
            AND runtime.game_instance_uuid=NEW.canonical_game_instance_id
            AND runtime.status='STOPPING' AND runtime.row_version=NEW.expected_runtime_row_version+1
    ) THEN
        RAISE EXCEPTION 'Fixture drain requires an atomic CLOSED pointer and STOPPING runtime' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION gs_require_fixture_drain_committed_state() FROM PUBLIC;
CREATE CONSTRAINT TRIGGER gs_fixture_drain_requires_atomic_state
    AFTER INSERT ON game_session_run_owned_fixture_drain DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION gs_require_fixture_drain_committed_state();

CREATE FUNCTION gs_begin_run_owned_fixture_draining(
    p_namespace VARCHAR, p_tenant UUID, p_realm UUID, p_instance UUID, p_expected_epoch BIGINT,
    p_expected_runtime_row_version BIGINT, p_expected_pointer_version BIGINT, p_request VARCHAR
) RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
DECLARE
    pointer gameplay_admission_pointer%ROWTYPE;
    completion game_session_run_owned_fixture_runtime_completion%ROWTYPE;
    runtime game_instances%ROWTYPE;
    drain game_session_run_owned_fixture_drain%ROWTYPE;
    closed_pointer gameplay_admission_pointer%ROWTYPE;
BEGIN
    IF p_request IS NULL OR length(p_request) NOT BETWEEN 1 AND 128 OR btrim(p_request) <> p_request
        OR p_request ~ '[[:cntrl:]]' THEN
        RAISE EXCEPTION 'Exact fixture termination request is required' USING ERRCODE='23514';
    END IF;

    -- Hold the same route lock used by final admission and serialize concurrent fixture drains.
    PERFORM 1 FROM game_session_canonical_realm_catalog
    WHERE target_namespace=p_namespace AND canonical_tenant_id=p_tenant AND realm_id=p_realm FOR SHARE;
    SELECT * INTO STRICT pointer FROM gameplay_admission_pointer
    WHERE target_namespace=p_namespace AND canonical_tenant_id=p_tenant AND realm_id=p_realm FOR UPDATE;

    SELECT * INTO drain FROM game_session_run_owned_fixture_drain WHERE pointer_id=pointer.id;
    IF FOUND THEN
        IF ROW(drain.target_namespace,drain.canonical_tenant_id,drain.realm_id,
            drain.canonical_game_instance_id,drain.active_lifecycle_epoch,drain.expected_runtime_row_version,
            drain.expected_pointer_version,drain.termination_request_id)
            IS DISTINCT FROM ROW(p_namespace,p_tenant,p_realm,p_instance,p_expected_epoch,
                p_expected_runtime_row_version,p_expected_pointer_version,p_request)
            OR to_jsonb(pointer) IS DISTINCT FROM to_jsonb(gs_fixture_closed_pointer(drain)) THEN
            RAISE EXCEPTION 'Fixture drain conflicts with the retained operation' USING ERRCODE='23514';
        END IF;
        RETURN FALSE;
    END IF;

    SELECT * INTO STRICT completion FROM game_session_run_owned_fixture_runtime_completion
    WHERE target_namespace=p_namespace AND canonical_tenant_id=p_tenant AND realm_id=p_realm
        AND canonical_game_instance_id=p_instance AND active_lifecycle_epoch=p_expected_epoch;

    INSERT INTO game_session_run_owned_fixture_drain (
        target_namespace,canonical_tenant_id,realm_id,canonical_game_instance_id,game_session_tenant_id,
        game_instance_id,initial_admission_request_id,termination_request_id,active_lifecycle_epoch,
        expected_runtime_row_version,expected_pointer_version,pointer_id,original_open_pointer,fixture_provenance_digest)
    VALUES (p_namespace,p_tenant,p_realm,p_instance,completion.game_session_tenant_id,completion.game_instance_id,
        completion.initial_admission_request_id,p_request,p_expected_epoch,p_expected_runtime_row_version,
        p_expected_pointer_version,pointer.id,to_jsonb(pointer),completion.fixture_provenance_digest)
    RETURNING * INTO STRICT drain;
    closed_pointer := gs_fixture_closed_pointer(drain);
    UPDATE gameplay_admission_pointer SET
        representation_version=closed_pointer.representation_version,admission_state=closed_pointer.admission_state,
        pointer_version=closed_pointer.pointer_version,updated_at=closed_pointer.updated_at,
        tenant_id=NULL,game_instance_id=NULL,canonical_game_instance_id=NULL,canonical_version_id=NULL,
        runtime_version_id=NULL,initial_admission_request_id=NULL,initial_admission_request_digest=NULL,
        initial_admission_origin_kind=NULL,initial_admission_prior_pointer_version=NULL,initial_admission_active_epoch=NULL,
        initial_admission_hold_id=NULL,initial_admission_hold_fence=NULL,initial_admission_hold_binding_digest=NULL,
        last_updated_by=closed_pointer.last_updated_by,last_update_reason=closed_pointer.last_update_reason
    WHERE id=pointer.id AND pointer_version=p_expected_pointer_version
    RETURNING * INTO STRICT pointer;
    UPDATE game_instances SET status='STOPPING',row_version=row_version+1
    WHERE id=drain.game_instance_id AND tenant_id=drain.game_session_tenant_id
        AND row_version=p_expected_runtime_row_version
        AND status='RUNNING' RETURNING * INTO STRICT runtime;
    RETURN TRUE;
END;
$$;
REVOKE ALL ON FUNCTION gs_begin_run_owned_fixture_draining(VARCHAR,UUID,UUID,UUID,BIGINT,BIGINT,BIGINT,VARCHAR) FROM PUBLIC;

CREATE FUNCTION gs_read_run_owned_fixture_draining(
    p_namespace VARCHAR, p_tenant UUID, p_realm UUID, p_instance UUID, p_expected_epoch BIGINT,
    p_expected_runtime_row_version BIGINT, p_expected_pointer_version BIGINT, p_request VARCHAR
) RETURNS BYTEA LANGUAGE SQL STABLE SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
    SELECT convert_to(jsonb_build_object(
        'schema','firemud.game-session-run-owned-fixture-draining/v1',
        'namespace',drain.target_namespace,
        'canonicalTenantId',drain.canonical_tenant_id,
        'canonicalGameInstanceId',drain.canonical_game_instance_id,
        'gameSessionTenantId',drain.game_session_tenant_id,
        'gameSessionGameInstanceId',drain.game_instance_id,
        'terminationRequestId',drain.termination_request_id,
        'status','STOPPING',
        'worldLifecycleEpoch',drain.active_lifecycle_epoch,
        'fixtureProvenanceDigest',drain.fixture_provenance_digest)::TEXT,'UTF8')
    FROM game_session_run_owned_fixture_drain drain
    JOIN gameplay_admission_pointer pointer ON pointer.id=drain.pointer_id
    JOIN game_instances runtime ON runtime.tenant_id=drain.game_session_tenant_id AND runtime.id=drain.game_instance_id
    WHERE drain.target_namespace=p_namespace AND drain.canonical_tenant_id=p_tenant AND drain.realm_id=p_realm
        AND drain.canonical_game_instance_id=p_instance AND drain.active_lifecycle_epoch=p_expected_epoch
        AND drain.expected_runtime_row_version=p_expected_runtime_row_version
        AND drain.expected_pointer_version=p_expected_pointer_version AND drain.termination_request_id=p_request
        AND drain.inserted_full_xid IS DISTINCT FROM pg_current_xact_id_if_assigned()
        AND to_jsonb(pointer)=to_jsonb(gs_fixture_closed_pointer(drain))
        AND runtime.game_instance_uuid=p_instance AND runtime.status='STOPPING'
        AND runtime.row_version=drain.expected_runtime_row_version+1;
$$;
REVOKE ALL ON FUNCTION gs_read_run_owned_fixture_draining(VARCHAR,UUID,UUID,UUID,BIGINT,BIGINT,BIGINT,VARCHAR) FROM PUBLIC;

CREATE TABLE game_session_run_owned_fixture_cleanup_ack (
    target_namespace VARCHAR(63) NOT NULL,
    canonical_game_instance_id UUID NOT NULL,
    world_snapshot BYTEA NOT NULL CHECK (octet_length(world_snapshot) BETWEEN 1 AND 262144),
    acknowledgement BYTEA NOT NULL CHECK (octet_length(acknowledgement) BETWEEN 1 AND 16384),
    inserted_full_xid XID8 NOT NULL DEFAULT pg_current_xact_id(),
    PRIMARY KEY (target_namespace,canonical_game_instance_id),
    FOREIGN KEY (target_namespace,canonical_game_instance_id)
        REFERENCES game_session_run_owned_fixture_drain(target_namespace,canonical_game_instance_id)
);
REVOKE ALL ON game_session_run_owned_fixture_cleanup_ack FROM PUBLIC;
CREATE TRIGGER gs_fixture_cleanup_ack_immutable
    BEFORE UPDATE OR DELETE ON game_session_run_owned_fixture_cleanup_ack
    FOR EACH ROW EXECUTE FUNCTION reject_gs_run_owned_fixture_runtime_completion_mutation();
CREATE TRIGGER gs_fixture_cleanup_ack_no_truncate
    BEFORE TRUNCATE ON game_session_run_owned_fixture_cleanup_ack
    FOR EACH STATEMENT EXECUTE FUNCTION reject_gs_run_owned_fixture_runtime_completion_mutation();

-- The run owner authenticates World and the first-OPEN-only workload before calling this function.
-- Namespace-backed state and original OPEN evidence survive; STOPPING has no current runtime target.
CREATE FUNCTION gs_ack_run_owned_first_open_cleanup(p_namespace VARCHAR, p_instance UUID, p_world_snapshot BYTEA)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
DECLARE
    drain game_session_run_owned_fixture_drain%ROWTYPE;
    completion game_session_run_owned_fixture_runtime_completion%ROWTYPE;
    prior game_session_run_owned_fixture_cleanup_ack%ROWTYPE;
    snapshot JSONB;
    owner_record JSONB;
    owner_count BIGINT;
    cleanup_spec JSONB := jsonb_build_object(
        'operation','gs-cleanup-run-owned-first-open/v1',
        'requestIdentity','world-runtime-termination-snapshot/v1',
        'acknowledgement','gs-run-owned-first-open-cleanup-ack/v1',
        'retention','gs-run-owned-first-open-retain-namespace-and-history/v1');
BEGIN
    IF p_world_snapshot IS NULL OR octet_length(p_world_snapshot) NOT BETWEEN 1 AND 262144 THEN
        RAISE EXCEPTION 'Exact committed World termination snapshot is required' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT drain FROM game_session_run_owned_fixture_drain
        WHERE target_namespace=p_namespace AND canonical_game_instance_id=p_instance FOR SHARE;
    SELECT * INTO STRICT completion FROM game_session_run_owned_fixture_runtime_completion
        WHERE target_namespace=p_namespace AND initial_admission_request_id=drain.initial_admission_request_id;
    IF gs_read_run_owned_fixture_draining(p_namespace,drain.canonical_tenant_id,drain.realm_id,p_instance,
        drain.active_lifecycle_epoch,drain.expected_runtime_row_version,drain.expected_pointer_version,
        drain.termination_request_id) IS NULL THEN
        RAISE EXCEPTION 'Exact committed fixture drain is required' USING ERRCODE='23514';
    END IF;
    snapshot := convert_from(p_world_snapshot,'UTF8')::JSONB;
    IF convert_to(snapshot::TEXT,'UTF8')<>p_world_snapshot OR snapshot IS DISTINCT FROM jsonb_build_object(
        'schema','firemud.world-fixture-termination-owner-snapshot/v1',
        'namespace',p_namespace,'canonicalTenantId',drain.canonical_tenant_id,
        'canonicalGameInstanceId',p_instance,'playableStateNamespaceId',completion.playable_state_namespace_id,
        'playableStateScope',completion.playable_state_scope,'lifecycleEpoch',drain.active_lifecycle_epoch+1,
        'terminationRequestId',drain.termination_request_id,'registryRevision',snapshot->'registryRevision',
        'artifactDigest',snapshot->'artifactDigest','requiredOwners',snapshot->'requiredOwners')
        OR jsonb_typeof(snapshot->'registryRevision') IS DISTINCT FROM 'number'
        OR coalesce(snapshot->>'registryRevision','') !~ '^[1-9][0-9]{0,18}$'
        OR coalesce(snapshot->>'artifactDigest','') !~ '^sha256:[0-9a-f]{64}$'
        OR jsonb_typeof(snapshot->'requiredOwners') IS DISTINCT FROM 'array' THEN
        RAISE EXCEPTION 'World termination snapshot conflicts with the retained fixture' USING ERRCODE='23514';
    END IF;

    SELECT count(*) INTO owner_count FROM jsonb_array_elements(snapshot->'requiredOwners') member
        WHERE member->>'ownerId'='game-session-service';
    IF owner_count<>1 THEN
        RAISE EXCEPTION 'Expected one frozen Game Session runtime owner' USING ERRCODE='23514';
    END IF;
    SELECT member INTO STRICT owner_record FROM jsonb_array_elements(snapshot->'requiredOwners') member
        WHERE member->>'ownerId'='game-session-service' AND member->>'containerKind'='APPLICATION'
            AND member->>'workloadName'='game-session-service' AND member->>'containerName'='game-session-service';
    IF NOT EXISTS (
        SELECT 1 FROM jsonb_array_elements(owner_record->'catalogSources') source
        JOIN game_session_runtime_family_catalog_epoch catalog
            ON catalog.catalog_epoch::TEXT=source->>'epoch' AND catalog.catalog_digest=source->>'digest'
        WHERE source->>'contract'='game-session-runtime-family-catalog/v1'
            AND jsonb_array_length(owner_record->'families')=4
            AND (SELECT array_agg(family->>'familyId' ORDER BY family->>'familyId' COLLATE "C")
                FROM jsonb_array_elements(owner_record->'families') family
                WHERE family->>'catalogSourceId'=source->>'sourceId'
                    AND family->'cleanupContract'=cleanup_spec
                    AND (family->>'replacementClass'=CASE family->>'familyId'
                        WHEN 'game_instances' THEN 'S3' ELSE 'S1' END))
                = ARRAY['game_instances','game_session_canonical_realm_catalog',
                    'gameplay_admission_pointer','gameplay_tenant_shared_playable_state_namespace']
    ) OR NOT EXISTS (
        SELECT 1 FROM game_instances runtime WHERE runtime.tenant_id=drain.game_session_tenant_id
            AND runtime.id=drain.game_instance_id AND runtime.game_instance_uuid=p_instance
            AND runtime.status='STOPPING' AND runtime.script_pin_epoch IS NULL
            AND runtime.script_patch_pinned_control_plane_request_id IS NULL
            AND runtime.script_patch_pinned_at IS NULL
            AND runtime.script_patch_version IS NULL
    ) THEN
        RAISE EXCEPTION 'First-OPEN cleanup requires exact frozen families and an unpinned drained runtime'
            USING ERRCODE='23514';
    END IF;

    INSERT INTO game_session_run_owned_fixture_cleanup_ack(
        target_namespace,canonical_game_instance_id,world_snapshot,acknowledgement)
    VALUES (p_namespace,p_instance,p_world_snapshot,convert_to(jsonb_build_object(
        'schema','gs-run-owned-first-open-cleanup-ack/v1','namespace',p_namespace,
        'canonicalGameInstanceId',p_instance,'terminationRequestId',drain.termination_request_id,
        'worldSnapshotDigest','sha256:'||encode(sha256(p_world_snapshot),'hex'),
        'closedPointerId',drain.pointer_id,'closedPointerVersion',drain.expected_pointer_version+1,
        'drainedRuntimeVersion',drain.expected_runtime_row_version+1,
        'fixtureProvenanceDigest',drain.fixture_provenance_digest)::TEXT,'UTF8'))
    ON CONFLICT DO NOTHING;
    IF FOUND THEN RETURN TRUE; END IF;
    SELECT * INTO STRICT prior FROM game_session_run_owned_fixture_cleanup_ack
        WHERE target_namespace=p_namespace AND canonical_game_instance_id=p_instance;
    IF prior.world_snapshot IS DISTINCT FROM p_world_snapshot THEN
        RAISE EXCEPTION 'Game Session cleanup conflicts with its retained World snapshot' USING ERRCODE='23514';
    END IF;
    RETURN FALSE;
END;
$$;
REVOKE ALL ON FUNCTION gs_ack_run_owned_first_open_cleanup(VARCHAR,UUID,BYTEA) FROM PUBLIC;

CREATE FUNCTION gs_read_run_owned_first_open_cleanup_ack(p_namespace VARCHAR, p_instance UUID, p_world_snapshot BYTEA)
RETURNS BYTEA LANGUAGE SQL STABLE SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
    SELECT acknowledgement FROM game_session_run_owned_fixture_cleanup_ack
        WHERE target_namespace=p_namespace AND canonical_game_instance_id=p_instance AND world_snapshot=p_world_snapshot
            AND inserted_full_xid IS DISTINCT FROM pg_current_xact_id_if_assigned();
$$;
REVOKE ALL ON FUNCTION gs_read_run_owned_first_open_cleanup_ack(VARCHAR,UUID,BYTEA) FROM PUBLIC;

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_run_owned_fixture_drain','game_session_run_owned_fixture_drain',
    'PROVENANCE','NOT_PAYLOAD','PROVENANCE_ONLY','OWNER_POLICY_RETAINED',
    'Retains the exact fixture drain, former OPEN pointer and committed STOPPING receipt inputs.'),
    ('game_session_run_owned_fixture_cleanup_ack','game_session_run_owned_fixture_cleanup_ack',
    'PROVENANCE','NOT_PAYLOAD','PROVENANCE_ONLY','OWNER_POLICY_RETAINED',
    'Retains the exact World snapshot and committed cleanup result of a restricted first-OPEN fixture.');

DO $migration$
DECLARE
    definition TEXT;
    original TEXT := $needle$        ('1071.2','V1071.2__protect_remote_followup_result_receipts.sql');$needle$;
    replacement TEXT := left(original,-1)||E',\n'||$entry$        ('1071.3','V1071.3__game_session_run_owned_fixture_draining.sql');$entry$;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog installer registry';
    END IF;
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
