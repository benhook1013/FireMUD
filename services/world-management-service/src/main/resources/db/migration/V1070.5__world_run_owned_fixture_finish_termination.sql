-- [jooq ignore start]
-- Freeze the exact owner acknowledgements used for the terminal lifecycle CAS.
CREATE TABLE world_fixture_termination_completion (
    world_instance_id BIGINT PRIMARY KEY
        REFERENCES world_fixture_termination_intent(world_instance_id) ON DELETE RESTRICT,
    canonical_game_instance_id UUID NOT NULL UNIQUE
        REFERENCES world_runtime_termination_owner_snapshot(canonical_game_instance_id) ON DELETE RESTRICT,
    termination_request_id VARCHAR(128) NOT NULL,
    terminating_lifecycle_epoch BIGINT NOT NULL CHECK (terminating_lifecycle_epoch > 0),
    terminating_row_version BIGINT NOT NULL CHECK (terminating_row_version > 0),
    owner_acknowledgements JSONB NOT NULL CHECK (jsonb_typeof(owner_acknowledgements)='object'),
    terminated_at TIMESTAMP NOT NULL,
    completion_xid XID8 NOT NULL DEFAULT pg_current_xact_id()
);
REVOKE ALL ON world_fixture_termination_completion FROM PUBLIC;
CREATE TRIGGER world_fixture_termination_completion_immutable
    BEFORE UPDATE OR DELETE ON world_fixture_termination_completion
    FOR EACH ROW EXECUTE FUNCTION world_runtime_registry_immutable();
CREATE TRIGGER world_fixture_termination_completion_no_truncate
    BEFORE TRUNCATE ON world_fixture_termination_completion
    FOR EACH STATEMENT EXECUTE FUNCTION world_runtime_registry_immutable();

CREATE OR REPLACE FUNCTION world_fixture_termination_transition_matches(old_row JSONB, new_row JSONB)
RETURNS BOOLEAN LANGUAGE SQL VOLATILE
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
    SELECT old_row->>'canonical_authority_kind' = 'RUN_OWNED_FIXTURE'
        AND (new_row->>'lifecycle_epoch')::BIGINT = (old_row->>'lifecycle_epoch')::BIGINT + 1
        AND (new_row->>'row_version')::BIGINT = (old_row->>'row_version')::BIGINT + 1
        AND (
            old_row->>'status' = 'ACTIVE' AND new_row->>'status' = 'TERMINATING'
            AND old_row->>'termination_request_id' IS NULL
            AND (old_row - ARRAY['status','lifecycle_epoch','row_version','termination_request_id'])
                = (new_row - ARRAY['status','lifecycle_epoch','row_version','termination_request_id'])
            AND NOT EXISTS (
                SELECT 1 FROM initial_admission_bind_hold h
                WHERE h.tenant_id=(old_row->>'tenant_id')::BIGINT
                    AND h.game_instance_id=(old_row->>'game_instance_id')::BIGINT
                    AND h.status IN ('PENDING','RECONCILIATION_REQUIRED')
            )
            AND EXISTS (
                SELECT 1 FROM world_fixture_termination_intent i
                WHERE i.world_instance_id=(old_row->>'id')::BIGINT
                    AND i.canonical_game_instance_id=(old_row->>'canonical_game_instance_id')::UUID
                    AND i.expected_lifecycle_epoch=(old_row->>'lifecycle_epoch')::BIGINT
                    AND i.expected_row_version=(old_row->>'row_version')::BIGINT
                    AND i.termination_request_id=new_row->>'termination_request_id'
                    AND i.evidence_inserted_full_xid=pg_current_xact_id()
            )
            OR
            old_row->>'status' = 'TERMINATING' AND new_row->>'status' = 'TERMINATED'
            AND (old_row - ARRAY['status','lifecycle_epoch','row_version','terminated_at'])
                = (new_row - ARRAY['status','lifecycle_epoch','row_version','terminated_at'])
            AND EXISTS (
                SELECT 1 FROM world_fixture_termination_completion c
                WHERE c.world_instance_id=(old_row->>'id')::BIGINT
                    AND c.canonical_game_instance_id=(old_row->>'canonical_game_instance_id')::UUID
                    AND c.terminating_lifecycle_epoch=(old_row->>'lifecycle_epoch')::BIGINT
                    AND c.terminating_row_version=(old_row->>'row_version')::BIGINT
                    AND c.termination_request_id=old_row->>'termination_request_id'
                    AND c.terminated_at=(new_row->>'terminated_at')::TIMESTAMP
                    AND c.completion_xid=pg_current_xact_id()
            )
        );
$$;

-- The authenticated runtime owner adapter makes acknowledgements durable before finalization.
CREATE FUNCTION world_finish_run_owned_fixture_termination(
    p_instance UUID, p_terminating_epoch BIGINT, p_request VARCHAR, p_revision BIGINT, p_artifact_digest VARCHAR
) RETURNS world_instance
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
DECLARE
    association world_canonical_instance_association%ROWTYPE;
    lifecycle world_instance%ROWTYPE;
    frozen world_runtime_termination_owner_snapshot%ROWTYPE;
    intent world_fixture_termination_intent%ROWTYPE;
    previous world_fixture_termination_completion%ROWTYPE;
    required_owner_ids TEXT[];
    observed_owner_ids TEXT[];
    acknowledgements JSONB;
    terminal_time TIMESTAMP;
BEGIN
    SELECT * INTO STRICT association FROM world_canonical_instance_association
        WHERE canonical_game_instance_id=p_instance AND canonical_authority_kind='RUN_OWNED_FIXTURE'
        FOR UPDATE;
    SELECT * INTO STRICT lifecycle FROM world_instance
        WHERE id=association.world_instance_id AND canonical_game_instance_id=p_instance
            AND canonical_authority_kind='RUN_OWNED_FIXTURE' FOR UPDATE;
    SELECT s.* INTO STRICT frozen FROM world_runtime_termination_owner_snapshot s
        JOIN world_runtime_required_owner_snapshot l USING (canonical_game_instance_id)
        JOIN world_runtime_installation_registration r ON r.revision=s.registry_revision
            AND r.target_namespace=s.target_namespace AND r.artifact_digest=s.artifact_digest
        WHERE s.canonical_game_instance_id=p_instance AND s.lifecycle_epoch=p_terminating_epoch
            AND s.termination_request_id=p_request AND s.registry_revision=p_revision
            AND s.artifact_digest=p_artifact_digest
            AND s.target_namespace=association.canonical_target_namespace
            AND s.canonical_tenant_id=association.canonical_tenant_id
            AND s.playable_state_namespace_id=association.playable_state_namespace_id
            AND s.playable_state_scope=association.playable_state_scope
            AND l.registry_revision=s.registry_revision AND l.artifact_digest=s.artifact_digest
            AND l.required_owners=s.required_owners AND s.required_owners=world_runtime_required_owners(r.artifact_bytes);
    SELECT * INTO STRICT intent FROM world_fixture_termination_intent
        WHERE world_instance_id=lifecycle.id AND canonical_game_instance_id=p_instance
            AND termination_request_id=p_request AND expected_lifecycle_epoch+1=p_terminating_epoch
            AND registry_revision=p_revision AND artifact_digest=p_artifact_digest;
    SELECT array_agg(owner->>'ownerId' ORDER BY owner->>'ownerId' COLLATE "C")
        INTO required_owner_ids FROM jsonb_array_elements(frozen.required_owners) owner;
    SELECT array_agg(owner_id::TEXT ORDER BY owner_id COLLATE "C"), jsonb_object_agg(owner_id,evidence_digest)
        INTO observed_owner_ids, acknowledgements FROM world_runtime_termination_owner_ack
        WHERE canonical_game_instance_id=p_instance AND lifecycle_epoch=p_terminating_epoch
            AND termination_request_id=p_request AND registry_revision=p_revision AND artifact_digest=p_artifact_digest
            AND xmin<>pg_current_xact_id()::xid;
    IF required_owner_ids IS NULL OR array_position(required_owner_ids,'world-management-service') IS NULL
        OR observed_owner_ids IS DISTINCT FROM required_owner_ids THEN
        RAISE EXCEPTION 'Fixture termination requires every exact committed owner acknowledgement' USING ERRCODE='23514';
    END IF;
    SELECT * INTO previous FROM world_fixture_termination_completion WHERE world_instance_id=lifecycle.id;
    IF FOUND THEN
        IF lifecycle.status <> 'TERMINATED' OR lifecycle.lifecycle_epoch <> p_terminating_epoch+1
            OR lifecycle.row_version <> previous.terminating_row_version+1
            OR lifecycle.termination_request_id IS DISTINCT FROM p_request
            OR lifecycle.terminated_at IS DISTINCT FROM previous.terminated_at
            OR previous.owner_acknowledgements IS DISTINCT FROM acknowledgements THEN
            RAISE EXCEPTION 'Fixture terminal replay conflicts with the retained result' USING ERRCODE='23514';
        END IF;
        RETURN lifecycle;
    END IF;
    IF lifecycle.status <> 'TERMINATING' OR lifecycle.lifecycle_epoch <> p_terminating_epoch
        OR lifecycle.row_version <> intent.expected_row_version+1 OR lifecycle.termination_request_id IS DISTINCT FROM p_request
        OR EXISTS (
            SELECT 1 FROM initial_admission_bind_hold h
            WHERE h.tenant_id=lifecycle.tenant_id AND h.game_instance_id=lifecycle.game_instance_id
                AND h.status IN ('PENDING','RECONCILIATION_REQUIRED')
        ) THEN
        RAISE EXCEPTION 'Exact non-admitting TERMINATING fixture lifecycle required' USING ERRCODE='23514';
    END IF;

    terminal_time := clock_timestamp() AT TIME ZONE 'UTC';
    INSERT INTO world_fixture_termination_completion(world_instance_id,canonical_game_instance_id,
        termination_request_id,terminating_lifecycle_epoch,terminating_row_version,owner_acknowledgements,terminated_at)
    VALUES(lifecycle.id,p_instance,p_request,p_terminating_epoch,lifecycle.row_version,acknowledgements,terminal_time);
    UPDATE world_instance SET status='TERMINATED', lifecycle_epoch=lifecycle_epoch+1,
        row_version=row_version+1, terminated_at=terminal_time
        WHERE id=lifecycle.id AND status='TERMINATING' AND lifecycle_epoch=p_terminating_epoch
            AND row_version=lifecycle.row_version
        RETURNING * INTO STRICT lifecycle;
    RETURN lifecycle;
END;
$$;
REVOKE ALL ON FUNCTION world_finish_run_owned_fixture_termination(UUID,BIGINT,VARCHAR,BIGINT,VARCHAR) FROM PUBLIC;
ALTER FUNCTION world_begin_run_owned_fixture_termination(UUID,BIGINT,VARCHAR,BYTEA)
    SET search_path TO pg_catalog, "${serviceSchema}", pg_temp;
ALTER FUNCTION world_cleanup_run_owned_fixed_preset(UUID,VARCHAR,UUID,UUID,VARCHAR,BIGINT,VARCHAR,BIGINT,VARCHAR,BIGINT,BIGINT)
    SET search_path TO pg_catalog, "${serviceSchema}", pg_temp;

INSERT INTO world_runtime_family_classification
    (family_id, relation_name, family_role, state_class, fresh_disposition)
VALUES ('world_fixture_termination_completion','world_fixture_termination_completion','PROVENANCE','NOT_PAYLOAD','PROVENANCE_ONLY');

DO $migration$
DECLARE
    installed_definition TEXT;
    catalog_definition TEXT;
    installed_anchor TEXT := $anchor$AND script='V1070.4__world_run_owned_fixture_begin_termination.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070.4'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070.4','V1070.4__world_run_owned_fixture_begin_termination.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World V1070.4 catalog installation marker and history predicate';
    END IF;
    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070.4__world_run_owned_fixture_begin_termination.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.5'
        AND script='V1070.5__world_run_owned_fixture_finish_termination.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070.4' AND version IS DISTINCT FROM '1070.5'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.5','V1070.5__world_run_owned_fixture_finish_termination.sql'$replacement$);
END;
$migration$;

INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
