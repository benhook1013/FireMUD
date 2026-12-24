-- Separate first-walk installation registration for the dedicated playable-dev namespace. It never
-- claims the complete runtime inventory, and the full registry, its frozen owners and FRESH never
-- read it.
CREATE TABLE world_first_walk_installation_registration (
    revision BIGSERIAL PRIMARY KEY,
    artifact_id UUID NOT NULL UNIQUE CHECK (artifact_id <> '00000000-0000-0000-0000-000000000000'),
    installation_id UUID NOT NULL CHECK (installation_id <> '00000000-0000-0000-0000-000000000000'),
    target_namespace VARCHAR(63) NOT NULL CHECK (target_namespace = 'playable-dev'),
    cluster_uid UUID NOT NULL CHECK (cluster_uid <> '00000000-0000-0000-0000-000000000000'),
    namespace_uid UUID NOT NULL CHECK (namespace_uid <> '00000000-0000-0000-0000-000000000000'),
    artifact_bytes BYTEA NOT NULL CHECK (octet_length(artifact_bytes) BETWEEN 1 AND 65536),
    artifact_digest VARCHAR(71) NOT NULL UNIQUE
        CHECK (artifact_digest = 'sha256:' || encode(sha256(artifact_bytes),'hex')),
    registered_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    revoked_at TIMESTAMPTZ
);

-- The registration under which an instance was first launched. A later registration of the same
-- installation keeps the instance current; it never rewrites this row.
CREATE TABLE world_first_walk_instance_snapshot (
    canonical_game_instance_id UUID PRIMARY KEY CHECK (canonical_game_instance_id <> '00000000-0000-0000-0000-000000000000'),
    registration_revision BIGINT NOT NULL REFERENCES world_first_walk_installation_registration(revision),
    frozen_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

-- One retained launch mode for each instance. The primary key, not an absence check, excludes the
-- opposite mode.
CREATE TABLE world_runtime_instance_launch_mode (
    canonical_game_instance_id UUID PRIMARY KEY CHECK (canonical_game_instance_id <> '00000000-0000-0000-0000-000000000000'),
    launch_mode VARCHAR(16) NOT NULL CHECK (launch_mode IN ('FULL','FIRST_WALK'))
);

INSERT INTO world_runtime_instance_launch_mode (canonical_game_instance_id, launch_mode)
SELECT canonical_game_instance_id, 'FULL' FROM world_runtime_required_owner_snapshot;

INSERT INTO world_runtime_family_classification
    (family_id, relation_name, family_role, state_class, fresh_disposition)
VALUES
    ('world_first_walk_installation_registration','world_first_walk_installation_registration','PROVENANCE','NOT_PAYLOAD','PROVENANCE_ONLY'),
    ('world_first_walk_instance_snapshot','world_first_walk_instance_snapshot','PROVENANCE','NOT_PAYLOAD','PROVENANCE_ONLY'),
    ('world_runtime_instance_launch_mode','world_runtime_instance_launch_mode','CONTROL','NOT_PAYLOAD','CONTROL_ONLY');

-- [jooq ignore start]
REVOKE ALL ON world_first_walk_installation_registration, world_first_walk_instance_snapshot,
    world_runtime_instance_launch_mode FROM PUBLIC;

-- A change must revoke first: a second unrevoked registration cannot be inserted.
CREATE UNIQUE INDEX uq_world_first_walk_current ON world_first_walk_installation_registration (target_namespace)
    WHERE revoked_at IS NULL;

CREATE FUNCTION world_first_walk_registration_guard() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}" AS $$
DECLARE a JSONB;
BEGIN
    IF TG_OP = 'INSERT' THEN
        a := convert_from(NEW.artifact_bytes,'UTF8')::JSONB;
        IF a->>'schema' IS DISTINCT FROM 'firemud-first-walk-installation/v1'
            OR a ? 'members'
            OR (a->>'artifactId')::UUID IS DISTINCT FROM NEW.artifact_id
            OR (a->>'installationId')::UUID IS DISTINCT FROM NEW.installation_id
            OR a->>'namespace' IS DISTINCT FROM NEW.target_namespace
            OR (a->>'clusterUid')::UUID IS DISTINCT FROM NEW.cluster_uid
            OR (a->>'namespaceUid')::UUID IS DISTINCT FROM NEW.namespace_uid
            OR NEW.revoked_at IS NOT NULL THEN
            RAISE EXCEPTION 'First-walk registration does not match its retained exact bytes' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.revoked_at IS NULL AND NEW.revoked_at IS NOT NULL
        AND (to_jsonb(NEW) - 'revoked_at') = (to_jsonb(OLD) - 'revoked_at') THEN
        NEW.revoked_at := clock_timestamp();
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'First-walk registration history permits only one-way revocation' USING ERRCODE='55000';
END;
$$;
CREATE TRIGGER world_first_walk_registration_exact
    BEFORE INSERT OR UPDATE OR DELETE ON world_first_walk_installation_registration
    FOR EACH ROW EXECUTE FUNCTION world_first_walk_registration_guard();
CREATE TRIGGER world_first_walk_registration_no_truncate
    BEFORE TRUNCATE ON world_first_walk_installation_registration
    FOR EACH STATEMENT EXECUTE FUNCTION world_runtime_registry_immutable();
CREATE TRIGGER world_first_walk_snapshot_immutable
    BEFORE UPDATE OR DELETE ON world_first_walk_instance_snapshot
    FOR EACH ROW EXECUTE FUNCTION world_runtime_registry_immutable();
CREATE TRIGGER world_first_walk_snapshot_no_truncate
    BEFORE TRUNCATE ON world_first_walk_instance_snapshot
    FOR EACH STATEMENT EXECUTE FUNCTION world_runtime_registry_immutable();
CREATE TRIGGER world_runtime_launch_mode_immutable
    BEFORE UPDATE OR DELETE ON world_runtime_instance_launch_mode
    FOR EACH ROW EXECUTE FUNCTION world_runtime_registry_immutable();
CREATE TRIGGER world_runtime_launch_mode_no_truncate
    BEFORE TRUNCATE ON world_runtime_instance_launch_mode
    FOR EACH STATEMENT EXECUTE FUNCTION world_runtime_registry_immutable();

-- Runs only for a new snapshot row, so an exact same-mode retry never reaches it and the opposite
-- mode fails on the primary key, whichever transaction commits first.
CREATE FUNCTION world_runtime_record_launch_mode() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}" AS $$
BEGIN
    INSERT INTO world_runtime_instance_launch_mode (canonical_game_instance_id, launch_mode)
    VALUES (NEW.canonical_game_instance_id, TG_ARGV[0]);
    RETURN NULL;
END;
$$;
CREATE TRIGGER world_runtime_full_launch_mode
    AFTER INSERT ON world_runtime_required_owner_snapshot
    FOR EACH ROW EXECUTE FUNCTION world_runtime_record_launch_mode('FULL');
CREATE TRIGGER world_first_walk_launch_mode
    AFTER INSERT ON world_first_walk_instance_snapshot
    FOR EACH ROW EXECUTE FUNCTION world_runtime_record_launch_mode('FIRST_WALK');

-- Holds the unrevoked registration for one first-walk instance until the caller commits. A
-- revocation waits for that commit; a caller that waited for a revocation finds no row.
CREATE FUNCTION world_lock_current_first_walk(p_instance UUID)
RETURNS SETOF world_first_walk_installation_registration LANGUAGE sql VOLATILE
SET search_path = pg_catalog, "${serviceSchema}" AS $$
    SELECT r.* FROM world_first_walk_instance_snapshot s
        JOIN world_first_walk_installation_registration origin ON origin.revision=s.registration_revision
        JOIN world_first_walk_installation_registration r ON r.target_namespace=origin.target_namespace
            AND r.installation_id=origin.installation_id AND r.cluster_uid=origin.cluster_uid
            AND r.namespace_uid=origin.namespace_uid AND r.revision>=origin.revision
        WHERE s.canonical_game_instance_id=p_instance AND r.revoked_at IS NULL
        FOR SHARE OF r;
$$;

CREATE FUNCTION world_first_walk_snapshot_guard() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}" AS $$
BEGIN
    PERFORM 1 FROM world_first_walk_installation_registration
        WHERE revision=NEW.registration_revision AND revoked_at IS NULL FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'First-walk launch requires the current registration' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER world_first_walk_snapshot_exact BEFORE INSERT ON world_first_walk_instance_snapshot
    FOR EACH ROW EXECUTE FUNCTION world_first_walk_snapshot_guard();

-- The full branch is unchanged. A first-walk instance takes only the explicit first-walk branch.
CREATE OR REPLACE FUNCTION world_require_registered_launch_owners() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = "${serviceSchema}",pg_catalog AS $$
DECLARE snapshot world_runtime_required_owner_snapshot%ROWTYPE;
BEGIN
    IF NEW.canonical_game_instance_id IS NULL THEN RETURN NEW; END IF;
    IF TG_OP='UPDATE' AND OLD.canonical_game_instance_id IS NOT DISTINCT FROM NEW.canonical_game_instance_id
        AND OLD.canonical_target_namespace IS NOT DISTINCT FROM NEW.canonical_target_namespace
        AND NOT (NEW.status='ACTIVE' AND OLD.status IS DISTINCT FROM NEW.status) THEN
        RETURN NEW;
    END IF;
    IF EXISTS (SELECT 1 FROM world_runtime_instance_launch_mode
            WHERE canonical_game_instance_id=NEW.canonical_game_instance_id AND launch_mode='FIRST_WALK') THEN
        PERFORM 1 FROM world_lock_current_first_walk(NEW.canonical_game_instance_id)
            WHERE target_namespace=NEW.canonical_target_namespace;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'First-walk launch requires its current registration' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    SELECT s.* INTO snapshot FROM world_runtime_required_owner_snapshot s
        JOIN world_runtime_installation_current c ON c.target_namespace=s.target_namespace
            AND c.revision=s.registry_revision AND c.artifact_digest=s.artifact_digest
        JOIN world_runtime_installation_registration r ON r.revision=c.revision
        WHERE s.canonical_game_instance_id=NEW.canonical_game_instance_id
            AND s.target_namespace=NEW.canonical_target_namespace
            AND s.required_owners=world_runtime_required_owners(r.artifact_bytes)
        FOR SHARE OF c;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Canonical launch requires complete current frozen runtime owners' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$AND script='V1078__world_player_movement.sql' AND success);$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1078 catalog installation guard';
    END IF;
    EXECUTE replace(original,anchor,$replacement$AND script='V1078__world_player_movement.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1079'
        AND script='V1079__world_first_walk_registration.sql' AND success);$replacement$);
END;
$migration$;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1078','V1078__world_player_movement.sql'$anchor$;
    history TEXT := $history$AND version IS DISTINCT FROM '1078'$history$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1
        OR (length(original)-length(replace(original,history,'')))/length(history)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1078 catalog migration fact and history exclusion';
    END IF;
    original := replace(original,history,history || $replacement$ AND version IS DISTINCT FROM '1079'$replacement$);
    original := replace(original,anchor,anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1079','V1079__world_first_walk_registration.sql'$replacement$);
    EXECUTE original;
END;
$migration$;
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
