-- Version-2 initial Draft creation binds the actual new source and delivery in one transaction.
-- No history is updated or backfilled; a retained v1 result can only be read as v1.
CREATE TABLE game_design_dev_initial_draft_source (
    canonical_tenant_id UUID PRIMARY KEY REFERENCES game_design_dev_initial_draft_creation(canonical_tenant_id) ON DELETE RESTRICT,
    initial_receipt_digest VARCHAR(71) NOT NULL,
    source_operation_id UUID NOT NULL UNIQUE REFERENCES game_design_authored_world_source_operations(operation_id) ON DELETE RESTRICT,
    registration_request_id UUID NOT NULL UNIQUE,
    source_evidence_digest VARCHAR(71) NOT NULL,
    world_intake_request_id UUID NOT NULL UNIQUE,
    world_intake_request_digest VARCHAR(71) NOT NULL,
    FOREIGN KEY (source_operation_id) REFERENCES game_design_authored_world_source_deliveries(source_operation_id) ON DELETE RESTRICT,
    CHECK (initial_receipt_digest ~ '^sha256:[0-9a-f]{64}$'
        AND source_evidence_digest ~ '^sha256:[0-9a-f]{64}$'
        AND world_intake_request_digest ~ '^sha256:[0-9a-f]{64}$')
);

-- [jooq ignore start]
-- Both codecs use 4-byte big-endian length framing, with versioned domain as the first frame.
CREATE FUNCTION require_dev_initial_draft_v2_new_request() RETURNS trigger AS $$
DECLARE
    request_domain TEXT := 'dev-initial-draft-creation-request/v2';
    receipt_domain TEXT := 'dev-initial-draft-creation-receipt/v2';
BEGIN
    IF substring(NEW.request_bytes FROM 1 FOR 4 + octet_length(request_domain))
            IS DISTINCT FROM (int4send(octet_length(request_domain)) || convert_to(request_domain, 'UTF8'))
        OR substring(NEW.receipt_bytes FROM 1 FOR 4 + octet_length(receipt_domain))
            IS DISTINCT FROM (int4send(octet_length(receipt_domain)) || convert_to(receipt_domain, 'UTF8')) THEN
        RAISE EXCEPTION 'New initial Draft requires a v2 source-bound request and receipt'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_dev_initial_draft_v2_new_request
    BEFORE INSERT ON game_design_dev_initial_draft_creation
    FOR EACH ROW EXECUTE FUNCTION require_dev_initial_draft_v2_new_request();

CREATE FUNCTION enforce_dev_initial_draft_source_binding() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Initial Draft source binding is immutable and retained'
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM game_design_dev_initial_draft_creation draft
        JOIN game_design_authored_world_source_operations world
          ON world.operation_id = NEW.source_operation_id
        JOIN game_design_authored_world_source_deliveries delivery
          ON delivery.source_operation_id = world.operation_id
        JOIN game_design_tenant_slug_binding slug
          ON slug.target_namespace = world.target_namespace
          AND slug.canonical_tenant_id = world.canonical_tenant_id
          AND slug.tenant_slug = world.tenant_slug
        JOIN version v ON v.id = draft.version_id
          AND v.canonical_tenant_id = draft.canonical_tenant_id
          AND v.canonical_version_id = draft.canonical_version_id
        WHERE draft.canonical_tenant_id = NEW.canonical_tenant_id
          AND draft.receipt_digest = NEW.initial_receipt_digest
          AND world.target_namespace = 'playable-dev'
          AND world.canonical_tenant_id = draft.canonical_tenant_id
          AND world.source_game_row_id = v.identity_source_game_row_id
          AND world.source_game_tenant_key = v.identity_source_game_tenant_key
          AND world.provenance_kind = 'NEW_GAME_ROW'
          AND world.registration_request_id = NEW.registration_request_id
          AND world.evidence_digest = NEW.source_evidence_digest
          AND delivery.intake_request_id = NEW.world_intake_request_id
          AND delivery.intake_request_digest = NEW.world_intake_request_digest
          AND delivery.acknowledged_at IS NULL
          AND draft.xmin = pg_current_xact_id()::xid
          AND world.xmin = pg_current_xact_id()::xid
          AND delivery.xmin = pg_current_xact_id()::xid
          AND slug.xmin = pg_current_xact_id()::xid
    ) THEN
        RAISE EXCEPTION 'Initial Draft source requires exact new owner registration and pending delivery in the same transaction'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_dev_initial_draft_source_binding
    BEFORE INSERT OR UPDATE OR DELETE ON game_design_dev_initial_draft_source
    FOR EACH ROW EXECUTE FUNCTION enforce_dev_initial_draft_source_binding();
CREATE TRIGGER trg_dev_initial_draft_source_binding_no_truncate
    BEFORE TRUNCATE ON game_design_dev_initial_draft_source
    FOR EACH STATEMENT EXECUTE FUNCTION enforce_dev_initial_draft_source_binding();

CREATE FUNCTION require_dev_initial_draft_v2_source_at_commit() RETURNS trigger AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM game_design_dev_initial_draft_source binding
        WHERE binding.canonical_tenant_id = NEW.canonical_tenant_id
          AND binding.initial_receipt_digest = NEW.receipt_digest
    ) THEN
        RAISE EXCEPTION 'Initial Draft v2 source binding is required before commit'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_dev_initial_draft_v2_source_at_commit
    AFTER INSERT ON game_design_dev_initial_draft_creation DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION require_dev_initial_draft_v2_source_at_commit();
-- [jooq ignore stop]
