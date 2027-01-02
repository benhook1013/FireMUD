-- A later full Version reuses the installed world's immutable, acknowledged source.
CREATE TABLE game_design_dev_successor_draft (
    canonical_tenant_id UUID NOT NULL REFERENCES game_design_dev_initial_draft_source(canonical_tenant_id),
    predecessor_version_id UUID NOT NULL UNIQUE,
    canonical_version_id UUID PRIMARY KEY,
    version_id BIGINT NOT NULL UNIQUE,
    target_operation_id UUID NOT NULL UNIQUE,
    operator_operation_id UUID NOT NULL UNIQUE,
    request_digest VARCHAR(71) NOT NULL,
    request_bytes BYTEA NOT NULL,
    grant_digest VARCHAR(71) NOT NULL,
    grant_bytes BYTEA NOT NULL,
    valid_before_epoch_millis BIGINT NOT NULL CHECK (valid_before_epoch_millis BETWEEN 1 AND 253402300799999),
    genesis_receipt_id UUID NOT NULL UNIQUE REFERENCES game_design_realm_policy_genesis(receipt_id),
    reviewed_base_digest VARCHAR(71) NOT NULL,
    receipt_digest VARCHAR(71) NOT NULL,
    receipt_bytes BYTEA NOT NULL,
    FOREIGN KEY (version_id, canonical_tenant_id, canonical_version_id)
        REFERENCES version(id, canonical_tenant_id, canonical_version_id),
    CHECK (request_digest = 'sha256:' || encode(sha256(request_bytes), 'hex')
           AND grant_digest = 'sha256:' || encode(sha256(grant_bytes), 'hex')
           AND receipt_digest = 'sha256:' || encode(sha256(receipt_bytes), 'hex')),
    CHECK (octet_length(request_bytes) BETWEEN 1 AND 8192
           AND octet_length(grant_bytes) BETWEEN 1 AND 4096
           AND octet_length(receipt_bytes) BETWEEN 1 AND 16384)
);

-- [jooq ignore start]
CREATE FUNCTION guard_dev_successor_draft() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' OR NOT EXISTS (
        SELECT 1 FROM version v
        JOIN version prior ON prior.canonical_tenant_id = v.canonical_tenant_id
            AND prior.canonical_version_id = NEW.predecessor_version_id
            AND prior.version_number + 1 = v.version_number
            AND prior.version_state IN ('PUBLISHED','ACTIVE') AND NOT prior.is_script_only
        JOIN game_design_dev_initial_draft_creation first ON first.canonical_tenant_id = v.canonical_tenant_id
        JOIN game_design_dev_initial_draft_source src ON src.canonical_tenant_id = first.canonical_tenant_id
        JOIN game_design_authored_world_source_deliveries delivery ON delivery.source_operation_id = src.source_operation_id
        JOIN game_design_realm_policy_genesis genesis ON genesis.version_id = v.id
        WHERE v.id = NEW.version_id AND v.canonical_tenant_id = NEW.canonical_tenant_id
          AND v.canonical_version_id = NEW.canonical_version_id AND v.version_state = 'DRAFT'
          AND v.version_state_epoch = 1 AND NOT v.is_script_only AND v.base_version_id IS NULL
          AND v.script_patch_version IS NULL AND delivery.acknowledged_at IS NOT NULL
          AND genesis.receipt_id = NEW.genesis_receipt_id AND genesis.creation_transaction_id = pg_current_xact_id()::TEXT
          AND (first.version_id = prior.id OR EXISTS (
              SELECT 1 FROM game_design_dev_successor_draft earlier WHERE earlier.version_id = prior.id))
          AND NOT EXISTS (SELECT 1 FROM version later WHERE later.tenant_id = v.tenant_id
              AND later.version_number > v.version_number)
    ) OR EXISTS (
        SELECT 1 FROM game_design_dev_initial_draft_refusal r
        WHERE r.target_operation_id = NEW.target_operation_id OR r.operator_operation_id = NEW.operator_operation_id
    ) OR EXISTS (
        SELECT 1 FROM game_design_dev_initial_draft_creation d
        WHERE d.target_operation_id = NEW.target_operation_id OR d.operator_operation_id = NEW.operator_operation_id
    ) THEN
        RAISE EXCEPTION 'A successor needs a new full Draft following the exact published world' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER dev_successor_draft_immutable BEFORE INSERT OR UPDATE OR DELETE ON game_design_dev_successor_draft
    FOR EACH ROW EXECUTE FUNCTION guard_dev_successor_draft();
CREATE TRIGGER dev_successor_draft_no_truncate BEFORE TRUNCATE ON game_design_dev_successor_draft
    FOR EACH STATEMENT EXECUTE FUNCTION reject_dev_initial_draft_creation_truncate();
CREATE CONSTRAINT TRIGGER dev_successor_draft_deadline AFTER INSERT ON game_design_dev_successor_draft
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_dev_initial_draft_commit_deadline();

-- The original refusal guard takes the Game lock first, serializing this check with creation.
CREATE FUNCTION prevent_created_successor_refusal() RETURNS trigger AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM game_design_dev_successor_draft d
            WHERE d.target_operation_id = NEW.target_operation_id OR d.operator_operation_id = NEW.operator_operation_id) THEN
        RAISE EXCEPTION 'Successor already created' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER prevent_created_successor_refusal AFTER INSERT ON game_design_dev_initial_draft_refusal
    FOR EACH ROW EXECUTE FUNCTION prevent_created_successor_refusal();
-- [jooq ignore stop]
