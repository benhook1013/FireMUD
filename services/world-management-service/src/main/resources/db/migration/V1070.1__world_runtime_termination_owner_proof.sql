-- Retain the launch owner set with the lifecycle request and its eventual owner receipts.
-- [jooq ignore start]
CREATE TABLE world_runtime_termination_owner_snapshot (
    canonical_game_instance_id UUID PRIMARY KEY
        REFERENCES world_instance(canonical_game_instance_id) ON DELETE RESTRICT,
    target_namespace VARCHAR(63) NOT NULL,
    canonical_tenant_id UUID NOT NULL,
    playable_state_namespace_id UUID NOT NULL,
    playable_state_scope VARCHAR(16) NOT NULL,
    lifecycle_epoch BIGINT NOT NULL CHECK (lifecycle_epoch > 0),
    -- Match Java String.isBlank without rewriting the retained request ID.
    termination_request_id VARCHAR(128) NOT NULL CHECK (btrim(termination_request_id, U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\1680\2000\2001\2002\2003\2004\2005\2006\2008\2009\200A\2028\2029\205F\3000') <> ''),
    registry_revision BIGINT NOT NULL,
    artifact_digest VARCHAR(71) NOT NULL,
    required_owners JSONB NOT NULL,
    frozen_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (canonical_game_instance_id)
        REFERENCES world_runtime_required_owner_snapshot(canonical_game_instance_id) ON DELETE RESTRICT,
    UNIQUE (canonical_game_instance_id, target_namespace, canonical_tenant_id, playable_state_namespace_id,
        playable_state_scope, lifecycle_epoch, termination_request_id, registry_revision, artifact_digest)
);

CREATE TABLE world_runtime_termination_owner_ack (
    canonical_game_instance_id UUID NOT NULL,
    target_namespace VARCHAR(63) NOT NULL,
    canonical_tenant_id UUID NOT NULL,
    playable_state_namespace_id UUID NOT NULL,
    playable_state_scope VARCHAR(16) NOT NULL,
    lifecycle_epoch BIGINT NOT NULL,
    -- Match Java String.isBlank without rewriting the retained request ID.
    termination_request_id VARCHAR(128) NOT NULL,
    registry_revision BIGINT NOT NULL,
    artifact_digest VARCHAR(71) NOT NULL,
    owner_id VARCHAR(256) NOT NULL,
    evidence_bytes BYTEA NOT NULL CHECK (octet_length(evidence_bytes) BETWEEN 1 AND 4194304),
    evidence_digest VARCHAR(71) NOT NULL
        CHECK (evidence_digest = 'sha256:' || encode(sha256(evidence_bytes),'hex')),
    acknowledged_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (canonical_game_instance_id, owner_id),
    FOREIGN KEY (canonical_game_instance_id, target_namespace, canonical_tenant_id, playable_state_namespace_id,
        playable_state_scope, lifecycle_epoch, termination_request_id, registry_revision, artifact_digest)
        REFERENCES world_runtime_termination_owner_snapshot(canonical_game_instance_id, target_namespace,
            canonical_tenant_id, playable_state_namespace_id, playable_state_scope, lifecycle_epoch, termination_request_id,
            registry_revision, artifact_digest)
);

INSERT INTO world_runtime_family_classification
    (family_id, relation_name, family_role, state_class, fresh_disposition)
VALUES
    ('world_runtime_termination_owner_snapshot','world_runtime_termination_owner_snapshot','PROVENANCE','NOT_PAYLOAD','PROVENANCE_ONLY'),
    ('world_runtime_termination_owner_ack','world_runtime_termination_owner_ack','PROVENANCE','NOT_PAYLOAD','PROVENANCE_ONLY');

CREATE FUNCTION world_runtime_guard_termination_owner_snapshot() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = "${serviceSchema}", pg_catalog AS $$
BEGIN
    -- This read sees the lifecycle write in its own transaction and fences independent writers.
    PERFORM 1 FROM world_instance i
        JOIN world_runtime_required_owner_snapshot s USING (canonical_game_instance_id)
        WHERE i.canonical_game_instance_id=NEW.canonical_game_instance_id AND i.status='TERMINATING'
            AND i.canonical_target_namespace=NEW.target_namespace AND s.target_namespace=NEW.target_namespace
            AND i.canonical_tenant_id=NEW.canonical_tenant_id
            AND i.playable_state_namespace_id=NEW.playable_state_namespace_id
            AND i.playable_state_scope=NEW.playable_state_scope
            AND i.lifecycle_epoch=NEW.lifecycle_epoch AND i.termination_request_id=NEW.termination_request_id
            AND s.registry_revision=NEW.registry_revision AND s.artifact_digest=NEW.artifact_digest
            AND s.required_owners=NEW.required_owners
        FOR SHARE OF i;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Termination snapshot requires exact lifecycle request and frozen launch owners'
            USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER world_runtime_termination_snapshot_exact
    BEFORE INSERT ON world_runtime_termination_owner_snapshot
    FOR EACH ROW EXECUTE FUNCTION world_runtime_guard_termination_owner_snapshot();

CREATE FUNCTION world_runtime_capture_termination_owners() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = "${serviceSchema}", pg_catalog AS $$
BEGIN
    IF NEW.canonical_game_instance_id IS NULL THEN
        RETURN NULL;
    END IF;
    IF NEW.lifecycle_epoch IS NULL OR NEW.lifecycle_epoch <= 0
        OR NEW.termination_request_id IS NULL OR btrim(NEW.termination_request_id, U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\1680\2000\2001\2002\2003\2004\2005\2006\2008\2009\200A\2028\2029\205F\3000') = '' THEN
        RAISE EXCEPTION 'Canonical termination requires a positive lifecycle epoch and stable request'
            USING ERRCODE='23514';
    END IF;
    INSERT INTO world_runtime_termination_owner_snapshot (
        canonical_game_instance_id, target_namespace, canonical_tenant_id, playable_state_namespace_id,
        playable_state_scope, lifecycle_epoch, termination_request_id, registry_revision, artifact_digest, required_owners)
    SELECT s.canonical_game_instance_id, s.target_namespace, NEW.canonical_tenant_id,
        NEW.playable_state_namespace_id, NEW.playable_state_scope, NEW.lifecycle_epoch, NEW.termination_request_id,
        s.registry_revision, s.artifact_digest, s.required_owners
    FROM world_runtime_required_owner_snapshot s
    WHERE s.canonical_game_instance_id=NEW.canonical_game_instance_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Canonical termination requires frozen launch owners'
            USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER world_runtime_capture_termination_owners
    AFTER UPDATE OF status ON world_instance
    FOR EACH ROW WHEN (NEW.status='TERMINATING' AND OLD.status IS DISTINCT FROM NEW.status)
    EXECUTE FUNCTION world_runtime_capture_termination_owners();

CREATE FUNCTION world_runtime_guard_termination_owner_ack() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = "${serviceSchema}", pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM world_runtime_termination_owner_snapshot s
        CROSS JOIN LATERAL jsonb_array_elements(s.required_owners) owner(member)
        WHERE s.canonical_game_instance_id=NEW.canonical_game_instance_id
            AND owner.member->>'ownerId'=NEW.owner_id
    ) THEN
        RAISE EXCEPTION 'Termination acknowledgement requires a frozen owner'
            USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER world_runtime_termination_ack_exact
    BEFORE INSERT ON world_runtime_termination_owner_ack
    FOR EACH ROW EXECUTE FUNCTION world_runtime_guard_termination_owner_ack();

CREATE TRIGGER world_runtime_termination_snapshot_immutable
    BEFORE UPDATE OR DELETE ON world_runtime_termination_owner_snapshot
    FOR EACH ROW EXECUTE FUNCTION world_runtime_registry_immutable();
CREATE TRIGGER world_runtime_termination_snapshot_no_truncate
    BEFORE TRUNCATE ON world_runtime_termination_owner_snapshot
    FOR EACH STATEMENT EXECUTE FUNCTION world_runtime_registry_immutable();
CREATE TRIGGER world_runtime_termination_ack_immutable
    BEFORE UPDATE OR DELETE ON world_runtime_termination_owner_ack
    FOR EACH ROW EXECUTE FUNCTION world_runtime_registry_immutable();
CREATE TRIGGER world_runtime_termination_ack_no_truncate
    BEFORE TRUNCATE ON world_runtime_termination_owner_ack
    FOR EACH STATEMENT EXECUTE FUNCTION world_runtime_registry_immutable();

-- Owner-local storage boundary. The adapter is responsible for authenticating the owner
-- and verifying the original evidence before calling this function.
CREATE FUNCTION world_runtime_record_termination_owner_ack(
    p_canonical_game_instance_id UUID, p_target_namespace VARCHAR, p_canonical_tenant_id UUID,
    p_playable_state_namespace_id UUID, p_playable_state_scope VARCHAR, p_lifecycle_epoch BIGINT, p_termination_request_id VARCHAR,
    p_registry_revision BIGINT, p_artifact_digest VARCHAR, p_owner_id VARCHAR,
    p_evidence_bytes BYTEA, p_evidence_digest VARCHAR
) RETURNS world_runtime_termination_owner_ack
LANGUAGE plpgsql SET search_path = "${serviceSchema}", pg_catalog AS $$
DECLARE
    retained world_runtime_termination_owner_ack%ROWTYPE;
BEGIN
    INSERT INTO world_runtime_termination_owner_ack (
        canonical_game_instance_id, target_namespace, canonical_tenant_id, playable_state_namespace_id,
        playable_state_scope, lifecycle_epoch, termination_request_id, registry_revision, artifact_digest, owner_id,
        evidence_bytes, evidence_digest
    ) VALUES (
        p_canonical_game_instance_id, p_target_namespace, p_canonical_tenant_id, p_playable_state_namespace_id,
        p_playable_state_scope, p_lifecycle_epoch, p_termination_request_id, p_registry_revision, p_artifact_digest, p_owner_id,
        p_evidence_bytes, p_evidence_digest
    ) ON CONFLICT (canonical_game_instance_id, owner_id) DO NOTHING;

    SELECT a.* INTO STRICT retained FROM world_runtime_termination_owner_ack a
        WHERE a.canonical_game_instance_id=p_canonical_game_instance_id AND a.owner_id=p_owner_id;
    IF ROW(retained.target_namespace, retained.canonical_tenant_id, retained.playable_state_namespace_id,
        retained.playable_state_scope, retained.lifecycle_epoch, retained.termination_request_id, retained.registry_revision,
        retained.artifact_digest, retained.evidence_bytes, retained.evidence_digest)
        IS DISTINCT FROM ROW(p_target_namespace, p_canonical_tenant_id, p_playable_state_namespace_id,
        p_playable_state_scope, p_lifecycle_epoch, p_termination_request_id, p_registry_revision,
        p_artifact_digest, p_evidence_bytes, p_evidence_digest) THEN
        RAISE EXCEPTION 'Termination acknowledgement conflicts with retained exact identity or evidence'
            USING ERRCODE='23514';
    END IF;
    RETURN retained;
END;
$$;

-- Treat the successful post-commit Flyway history row as an installation marker.
DO $migration$
DECLARE
    installed_definition TEXT;
    catalog_definition TEXT;
    installed_anchor TEXT := $anchor$AND script='V1070__world_run_owned_fixture_activation.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070','V1070__world_run_owned_fixture_activation.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World V1070 catalog installation marker and history predicate';
    END IF;

    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070__world_run_owned_fixture_activation.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.1'
        AND script='V1070.1__world_runtime_termination_owner_proof.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070' AND version IS DISTINCT FROM '1070.1'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.1','V1070.1__world_runtime_termination_owner_proof.sql'$replacement$);
END;
$migration$;

-- The termination ledger advances the sealed World schema catalog epoch.
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
