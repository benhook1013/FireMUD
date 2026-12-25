-- The original Account order that authorized one ordinary developer assignment. Rows written by any
-- other assignment path keep both columns empty.
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD COLUMN original_grant_digest VARCHAR(71);
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD COLUMN original_grant_valid_before_epoch_millis BIGINT;
ALTER TABLE entity_preseeded_actor_assignment_operations
    ADD CONSTRAINT ck_entity_preseeded_assignment_original_grant CHECK (
        (original_grant_digest IS NULL AND original_grant_valid_before_epoch_millis IS NULL)
        OR (original_grant_digest IS NOT NULL
            AND original_grant_valid_before_epoch_millis IS NOT NULL
            AND original_grant_digest ~ '^sha256:[0-9a-f]{64}$'
            AND original_grant_valid_before_epoch_millis > 0
            AND publication_evidence_format = 'CANONICAL_UUID'
            AND account_identity_target_namespace = 'playable-dev')
    );

-- Permanent answer for an order that expired before any actor was assigned. Account releases its
-- hold only from this row or from the committed assignment, and no later write can follow it.
CREATE TABLE entity_ordinary_dev_assignment_refusals (
    assignment_uuid UUID PRIMARY KEY,
    intent_digest VARCHAR(64) NOT NULL,
    original_grant_digest VARCHAR(71) NOT NULL UNIQUE,
    original_grant_valid_before_epoch_millis BIGINT NOT NULL,
    refused_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT ck_entity_ordinary_dev_assignment_refusal_exact CHECK (
        intent_digest ~ '^[0-9a-f]{64}$'
        AND original_grant_digest ~ '^sha256:[0-9a-f]{64}$'
        AND original_grant_valid_before_epoch_millis > 0
    )
);

INSERT INTO entity_runtime_family_classification
    (family_id,relation_name,component_name,family_role,state_class,fresh_disposition)
VALUES
    ('entity_ordinary_dev_assignment_refusals','entity_ordinary_dev_assignment_refusals','','ASSIGNMENT','NOT_PAYLOAD','ASSIGNMENT_ONLY');

-- [jooq ignore start]
-- Orders an assignment and its refusal: whichever takes this lock second sees the first one's
-- committed row. That needs a fresh snapshot per statement, so other isolation levels are refused.
CREATE FUNCTION lock_entity_ordinary_dev_assignment(p_assignment UUID) RETURNS VOID LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Entity ordinary assignment requires read committed isolation' USING ERRCODE = '23514';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('entity-ordinary-dev-assignment/' || p_assignment::TEXT, 0));
END;
$$;

CREATE FUNCTION protect_entity_preseeded_original_grant() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        -- Every writer takes the lock: a refusal blocks an assignment without a grant too.
        PERFORM lock_entity_ordinary_dev_assignment(NEW.assignment_uuid);
        IF NEW.original_grant_valid_before_epoch_millis
            <= floor(extract(epoch FROM clock_timestamp()) * 1000) THEN
            RAISE EXCEPTION 'Entity assignment grant has expired' USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT 1 FROM entity_ordinary_dev_assignment_refusals refusal
            WHERE refusal.assignment_uuid = NEW.assignment_uuid) THEN
            RAISE EXCEPTION 'Entity assignment was already refused' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.original_grant_digest IS DISTINCT FROM OLD.original_grant_digest
        OR NEW.original_grant_valid_before_epoch_millis
            IS DISTINCT FROM OLD.original_grant_valid_before_epoch_millis THEN
        RAISE EXCEPTION 'Entity assignment grant is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_entity_preseeded_original_grant
    BEFORE INSERT OR UPDATE ON entity_preseeded_actor_assignment_operations
    FOR EACH ROW EXECUTE FUNCTION protect_entity_preseeded_original_grant();

CREATE FUNCTION protect_entity_ordinary_dev_assignment_refusal() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Entity assignment refusal is immutable' USING ERRCODE = '23514';
    END IF;
    PERFORM lock_entity_ordinary_dev_assignment(NEW.assignment_uuid);
    IF NEW.original_grant_valid_before_epoch_millis
        > floor(extract(epoch FROM clock_timestamp()) * 1000) THEN
        RAISE EXCEPTION 'Entity assignment grant is still current' USING ERRCODE = '23514';
    END IF;
    -- A stored conflict is final and never has an actor, so it may still be refused.
    IF EXISTS (SELECT 1 FROM entity_preseeded_actor_assignment_operations assignment
        WHERE assignment.assignment_uuid = NEW.assignment_uuid
            AND assignment.status <> 'IDEMPOTENCY_CONFLICT') THEN
        RAISE EXCEPTION 'Entity assignment was already applied' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_entity_ordinary_dev_assignment_refusal
    BEFORE INSERT OR UPDATE OR DELETE ON entity_ordinary_dev_assignment_refusals
    FOR EACH ROW EXECUTE FUNCTION protect_entity_ordinary_dev_assignment_refusal();
CREATE TRIGGER trg_entity_ordinary_dev_assignment_refusal_no_truncate
    BEFORE TRUNCATE ON entity_ordinary_dev_assignment_refusals
    FOR EACH STATEMENT EXECUTE FUNCTION protect_entity_ordinary_dev_assignment_refusal();

-- Seal the changed schema census without editing any previous catalog epoch.
CREATE OR REPLACE FUNCTION entity_runtime_family_catalog_installed() RETURNS BOOLEAN LANGUAGE SQL STABLE
SET search_path = "${serviceSchema}", pg_catalog AS $$
    SELECT EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1025' AND script='V1025__entity_owner_runtime_family_catalog.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1026' AND script='V1026__entity_catalog_snapshot_exact_frames.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1027' AND script='V1027__preseeded_fixture_assignment_provenance.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1028' AND script='V1028__ordinary_dev_assignment_grant.sql' AND success);
$$;

DO $body$
DECLARE
    definition TEXT;
    marker CONSTANT TEXT := $marker$SELECT 'MIGRATION','catalog-installation:1027','V1027__preseeded_fixture_assignment_provenance.sql'$marker$;
    version_filter CONSTANT TEXT := $filter$AND version IS DISTINCT FROM '1027'$filter$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".entity_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT definition;
    IF length(definition) - length(replace(definition, marker, '')) <> length(marker)
        OR length(definition) - length(replace(definition, version_filter, '')) <> length(version_filter) THEN
        RAISE EXCEPTION 'Unexpected Entity catalog census function for ordinary assignment grant';
    END IF;
    definition := replace(definition, version_filter, version_filter || ' AND version IS DISTINCT FROM ''1028''');
    definition := replace(definition, marker, marker || $addition$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1028','V1028__ordinary_dev_assignment_grant.sql'$addition$);
    EXECUTE definition;
END;
$body$;

INSERT INTO entity_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM entity_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT entity_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
