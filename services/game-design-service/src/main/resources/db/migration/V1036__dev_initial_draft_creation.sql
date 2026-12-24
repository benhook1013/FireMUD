-- Explicit, immutable first Draft creation evidence for a dedicated dev owner operation.
-- No backfill: an old Version or absent source is never a new-Draft receipt.
CREATE TABLE game_design_dev_initial_draft_creation (
    canonical_tenant_id UUID PRIMARY KEY,
    canonical_version_id UUID NOT NULL UNIQUE,
    version_id BIGINT NOT NULL UNIQUE,
    target_operation_id UUID NOT NULL UNIQUE,
    operator_operation_id UUID NOT NULL UNIQUE,
    tenant_creation_request_id UUID NOT NULL,
    tenant_account_operation_id UUID NOT NULL,
    tenant_creation_operation_id UUID NOT NULL REFERENCES game_tenant_creation_operations(operation_id),
    creator_account_id UUID NOT NULL,
    tenant_creation_evidence_digest VARCHAR(71) NOT NULL,
    account_completion_receipt_digest VARCHAR(71) NOT NULL,
    request_digest VARCHAR(71) NOT NULL,
    request_bytes BYTEA NOT NULL,
    grant_digest VARCHAR(71) NOT NULL,
    grant_bytes BYTEA NOT NULL,
    valid_before_epoch_millis BIGINT NOT NULL,
    notes VARCHAR(255) NOT NULL,
    genesis_receipt_id UUID NOT NULL UNIQUE REFERENCES game_design_realm_policy_genesis(receipt_id),
    reviewed_base_digest VARCHAR(71) NOT NULL,
    receipt_digest VARCHAR(71) NOT NULL,
    receipt_bytes BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (version_id, canonical_tenant_id, canonical_version_id)
        REFERENCES version(id, canonical_tenant_id, canonical_version_id) ON DELETE RESTRICT,
    CHECK (target_operation_id <> '00000000-0000-0000-0000-000000000000'::UUID
           AND operator_operation_id <> '00000000-0000-0000-0000-000000000000'::UUID),
    CHECK (tenant_creation_evidence_digest ~ '^sha256:[0-9a-f]{64}$'
           AND account_completion_receipt_digest ~ '^sha256:[0-9a-f]{64}$'
           AND reviewed_base_digest ~ '^sha256:[0-9a-f]{64}$'),
    CHECK (request_digest = 'sha256:' || encode(sha256(request_bytes), 'hex')
           AND grant_digest = 'sha256:' || encode(sha256(grant_bytes), 'hex')
           AND receipt_digest = 'sha256:' || encode(sha256(receipt_bytes), 'hex')),
    CHECK (octet_length(request_bytes) BETWEEN 1 AND 8192
           AND octet_length(grant_bytes) BETWEEN 1 AND 4096
           AND octet_length(receipt_bytes) BETWEEN 1 AND 16384),
    CHECK (valid_before_epoch_millis > 0 AND valid_before_epoch_millis <= 253402300799999)
);

-- Permanent answer for a request whose Account grant expired before any Draft was created. Account
-- releases its hold only from this row or from the creation receipt above.
CREATE TABLE game_design_dev_initial_draft_refusal (
    target_operation_id UUID PRIMARY KEY,
    operator_operation_id UUID NOT NULL UNIQUE,
    canonical_tenant_id UUID NOT NULL,
    request_digest VARCHAR(71) NOT NULL,
    request_bytes BYTEA NOT NULL,
    grant_digest VARCHAR(71) NOT NULL,
    grant_bytes BYTEA NOT NULL,
    valid_before_epoch_millis BIGINT NOT NULL,
    refusal_digest VARCHAR(71) NOT NULL,
    refusal_bytes BYTEA NOT NULL,
    refused_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK (request_digest = 'sha256:' || encode(sha256(request_bytes), 'hex')
           AND grant_digest = 'sha256:' || encode(sha256(grant_bytes), 'hex')
           AND refusal_digest = 'sha256:' || encode(sha256(refusal_bytes), 'hex')),
    CHECK (octet_length(request_bytes) BETWEEN 1 AND 8192
           AND octet_length(grant_bytes) BETWEEN 1 AND 4096
           AND octet_length(refusal_bytes) BETWEEN 1 AND 16384),
    CHECK (valid_before_epoch_millis > 0 AND valid_before_epoch_millis <= 253402300799999)
);

-- [jooq ignore start]
CREATE FUNCTION require_dev_initial_draft_creation() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Dev initial Draft receipt is immutable' USING ERRCODE = 'check_violation';
    END IF;
    IF clock_timestamp() >= to_timestamp(NEW.valid_before_epoch_millis / 1000.0) THEN
        RAISE EXCEPTION 'Dev initial Draft grant expired before owner insertion' USING ERRCODE = 'check_violation';
    END IF;
    IF EXISTS (
        SELECT 1 FROM game_design_dev_initial_draft_refusal refusal
        WHERE refusal.target_operation_id = NEW.target_operation_id
            OR refusal.operator_operation_id = NEW.operator_operation_id
    ) THEN
        RAISE EXCEPTION 'Dev initial Draft request was already refused' USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM game_tenant_creation_operations tenant
        JOIN game_tenant_creation_original_outcomes original
            ON original.target_namespace = tenant.target_namespace
            AND original.creation_request_id = tenant.creation_request_id
            AND original.creation_operation_id = tenant.operation_id
            AND original.creation_evidence_digest = tenant.evidence_digest
        JOIN game_tenant_creation_authorized_dispatches authorized
            ON authorized.target_namespace = original.target_namespace
            AND authorized.creation_request_id = original.creation_request_id
            AND authorized.account_authorization_operation_id = original.account_authorization_operation_id
            AND authorized.account_authorization_digest = original.account_authorization_digest
            AND authorized.initiating_account_id = original.initiating_account_id
            AND authorized.creation_request_digest = original.creation_request_digest
        JOIN version v ON v.id = NEW.version_id
            AND v.canonical_tenant_id = tenant.canonical_tenant_id
            AND v.canonical_version_id = NEW.canonical_version_id
            AND v.tenant_id = tenant.source_game_tenant_key
            AND v.identity_source_game_row_id = tenant.source_game_row_id
            AND v.identity_source_game_tenant_key = tenant.source_game_tenant_key
            AND v.identity_source_provenance_kind = 'NEW_GAME_ROW'
        JOIN game_design_realm_policy_genesis genesis ON genesis.version_id = v.id
            AND genesis.canonical_tenant_id = v.canonical_tenant_id
            AND genesis.canonical_version_id = v.canonical_version_id
            AND genesis.receipt_id = NEW.genesis_receipt_id
        WHERE tenant.target_namespace = 'playable-dev'
            AND tenant.status = 'COMPLETED' AND original.status = 'CREATED'
            AND tenant.canonical_tenant_id = NEW.canonical_tenant_id
            AND tenant.operation_id = NEW.tenant_creation_operation_id
            AND tenant.creation_request_id = NEW.tenant_creation_request_id
            AND original.account_authorization_operation_id = NEW.tenant_account_operation_id
            AND original.initiating_account_id = NEW.creator_account_id
            AND tenant.evidence_digest = NEW.tenant_creation_evidence_digest
            AND original.creation_request_digest = tenant.request_digest
            AND tenant.provenance_kind = 'NEW_GAME_ROW'
            AND v.version_number = 1 AND v.version_state = 'DRAFT'
            AND v.version_state_epoch = 1 AND NOT v.is_script_only
            AND v.base_version_id IS NULL AND v.script_patch_version IS NULL
            AND v.notes = NEW.notes
            AND genesis.creation_transaction_id = pg_current_xact_id()::TEXT
            AND NOT EXISTS (SELECT 1 FROM version other WHERE other.tenant_id = v.tenant_id AND other.id <> v.id)
    ) THEN
        RAISE EXCEPTION 'Dev initial Draft receipt must match a genuinely new exact Version and genesis' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER game_design_dev_initial_draft_creation_immutable
    BEFORE INSERT OR UPDATE OR DELETE ON game_design_dev_initial_draft_creation
    FOR EACH ROW EXECUTE FUNCTION require_dev_initial_draft_creation();

CREATE FUNCTION require_dev_initial_draft_commit_deadline() RETURNS trigger AS $$
BEGIN
    IF clock_timestamp() >= to_timestamp(NEW.valid_before_epoch_millis / 1000.0) THEN
        RAISE EXCEPTION 'Dev initial Draft grant expired before commit' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER game_design_dev_initial_draft_creation_commit_deadline
    AFTER INSERT ON game_design_dev_initial_draft_creation DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION require_dev_initial_draft_commit_deadline();

CREATE FUNCTION require_dev_initial_draft_refusal() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Dev initial Draft refusal is immutable' USING ERRCODE = 'check_violation';
    END IF;
    -- A creation holds this Game row until it commits, so none can still be in progress here.
    PERFORM 1 FROM game WHERE canonical_tenant_id = NEW.canonical_tenant_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Dev initial Draft refusal requires its Game' USING ERRCODE = 'check_violation';
    END IF;
    IF clock_timestamp() < to_timestamp(NEW.valid_before_epoch_millis / 1000.0) THEN
        RAISE EXCEPTION 'Dev initial Draft grant is still current' USING ERRCODE = 'check_violation';
    END IF;
    IF EXISTS (
        SELECT 1 FROM game_design_dev_initial_draft_creation draft
        WHERE draft.target_operation_id = NEW.target_operation_id
            OR draft.operator_operation_id = NEW.operator_operation_id
    ) THEN
        RAISE EXCEPTION 'Dev initial Draft was already created' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER game_design_dev_initial_draft_refusal_immutable
    BEFORE INSERT OR UPDATE OR DELETE ON game_design_dev_initial_draft_refusal
    FOR EACH ROW EXECUTE FUNCTION require_dev_initial_draft_refusal();

CREATE FUNCTION reject_dev_initial_draft_creation_truncate() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'Dev initial Draft receipt cannot be truncated' USING ERRCODE = 'check_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER game_design_dev_initial_draft_refusal_no_truncate
    BEFORE TRUNCATE ON game_design_dev_initial_draft_refusal
    FOR EACH STATEMENT EXECUTE FUNCTION reject_dev_initial_draft_creation_truncate();
CREATE TRIGGER game_design_dev_initial_draft_creation_no_truncate
    BEFORE TRUNCATE ON game_design_dev_initial_draft_creation
    FOR EACH STATEMENT EXECUTE FUNCTION reject_dev_initial_draft_creation_truncate();
-- [jooq ignore stop]
