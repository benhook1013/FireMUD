-- Explicit ordinary developer-owner custody. No operation, grant, or deployment is enabled.
CREATE TABLE account_dev_operator_operations (
    operator_operation_id UUID PRIMARY KEY,
    kind VARCHAR(16) NOT NULL CHECK (kind IN ('CREATE_DRAFT','ASSIGN_PRESEEDED')),
    target_operation_id UUID NOT NULL,
    tenant_creation_operation_id UUID NOT NULL
        REFERENCES account_dev_nonpaid_tenant_creation_completions(creation_operation_id) ON DELETE RESTRICT,
    tenant_uuid UUID NOT NULL REFERENCES account_canonical_tenant_identity_claims(canonical_tenant_id),
    actor_account_uuid UUID NOT NULL REFERENCES accounts(account_uuid),
    target_account_uuid UUID REFERENCES accounts(account_uuid),
    target_version_uuid UUID,
    tenant_creation_receipt_digest VARCHAR(71) NOT NULL CHECK (tenant_creation_receipt_digest ~ '^sha256:[0-9a-f]{64}$'),
    request_digest VARCHAR(71) NOT NULL,
    action_bytes BYTEA NOT NULL CHECK (octet_length(action_bytes) BETWEEN 1 AND 4096),
    action_digest VARCHAR(71) NOT NULL CHECK (action_digest = 'sha256:' || encode(sha256(action_bytes), 'hex')),
    canonical_request BYTEA NOT NULL CHECK (octet_length(canonical_request) BETWEEN 1 AND 131072),
    owner_request BYTEA NOT NULL CHECK (octet_length(owner_request) BETWEEN 1 AND 131072),
    token_jti UUID NOT NULL REFERENCES account_control_ui_issuance_operations(token_jti),
    authority_payload BYTEA NOT NULL CHECK (octet_length(authority_payload) BETWEEN 1 AND 131072),
    authority_digest VARCHAR(71) NOT NULL CHECK (authority_digest = 'sha256:' || encode(sha256(authority_payload),'hex')),
    valid_before_epoch_millis BIGINT NOT NULL CHECK (valid_before_epoch_millis BETWEEN 1 AND 9007199254740991),
    grant_bytes BYTEA NOT NULL CHECK (octet_length(grant_bytes) BETWEEN 1 AND 4096),
    grant_digest VARCHAR(71) NOT NULL CHECK (grant_digest = 'sha256:' || encode(sha256(grant_bytes),'hex')),
    producer_xid BIGINT NOT NULL DEFAULT txid_current(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (kind, target_operation_id),
    CHECK (operator_operation_id <> target_operation_id),
    CHECK (request_digest = 'sha256:' || encode(sha256(canonical_request), 'hex')),
    CHECK ((kind = 'CREATE_DRAFT' AND target_account_uuid IS NULL AND target_version_uuid IS NULL)
        OR (kind = 'ASSIGN_PRESEEDED' AND target_account_uuid IS NOT NULL AND target_version_uuid IS NOT NULL))
);

CREATE TABLE account_dev_operator_sources (
    operator_operation_id UUID NOT NULL REFERENCES account_dev_operator_operations(operator_operation_id),
    source_key VARCHAR(2048) NOT NULL REFERENCES account_draft_authorization_source_locks(source_key),
    source_evidence BYTEA NOT NULL CHECK (octet_length(source_evidence) BETWEEN 1 AND 131072),
    PRIMARY KEY(operator_operation_id, source_key)
);
CREATE INDEX idx_dev_operator_sources_key ON account_dev_operator_sources(source_key, operator_operation_id);

CREATE TABLE account_dev_operator_settlements (
    operator_operation_id UUID PRIMARY KEY REFERENCES account_dev_operator_operations(operator_operation_id),
    action_digest VARCHAR(71) NOT NULL CHECK (action_digest ~ '^sha256:[0-9a-f]{64}$'),
    outcome TEXT NOT NULL CHECK (outcome IN ('COMMITTED','NOT_APPLIED')),
    receipt_bytes BYTEA NOT NULL CHECK (octet_length(receipt_bytes) BETWEEN 1 AND 131072),
    receipt_digest VARCHAR(71) NOT NULL CHECK (receipt_digest = 'sha256:' || encode(sha256(receipt_bytes),'hex')),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

-- [jooq ignore start]
CREATE FUNCTION account_dev_operator_insert_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE issuance account_control_ui_issuance_operations%ROWTYPE;
    snapshot JSONB;
    expected_action BYTEA;
    expected_grant BYTEA;
    now_millis BIGINT;
BEGIN
    SELECT * INTO STRICT issuance FROM account_control_ui_issuance_operations
        WHERE token_jti = NEW.token_jti;
    snapshot := convert_from(NEW.authority_payload, 'UTF8')::JSONB;
    now_millis := floor(extract(epoch FROM clock_timestamp()) * 1000)::BIGINT;
    expected_action := convert_to(concat_ws(E'\n',
        CASE WHEN NEW.kind = 'CREATE_DRAFT' THEN 'firemud/dev-operator-action/v2' ELSE 'firemud/dev-operator-action/v1' END,'playable-dev',NEW.kind,
        NEW.operator_operation_id::TEXT,NEW.target_operation_id::TEXT,
        NEW.tenant_creation_operation_id::TEXT,NEW.tenant_uuid::TEXT,NEW.actor_account_uuid::TEXT,
        COALESCE(NEW.target_account_uuid::TEXT,'-'),COALESCE(NEW.target_version_uuid::TEXT,'-'),
        NEW.tenant_creation_receipt_digest,NEW.request_digest) || E'\n','UTF8');
    expected_grant := convert_to(concat_ws(E'\n',CASE WHEN NEW.kind = 'CREATE_DRAFT' THEN 'firemud/dev-operator-grant/v2' ELSE 'firemud/dev-operator-grant/v1' END,
        NEW.action_digest,NEW.token_jti::TEXT,NEW.authority_digest,
        NEW.valid_before_epoch_millis::TEXT) || E'\n','UTF8');
    IF NEW.producer_xid <> txid_current()
        OR (NEW.kind = 'CREATE_DRAFT' AND substring(NEW.canonical_request FROM 1 FOR 41)
            IS DISTINCT FROM int4send(37) || convert_to('dev-initial-draft-creation-request/v2', 'UTF8'))
        OR NEW.action_bytes IS DISTINCT FROM expected_action
        OR NEW.grant_bytes IS DISTINCT FROM expected_grant
        OR issuance.status <> 'COMMITTED'
        OR issuance.account_uuid <> NEW.actor_account_uuid OR issuance.tenant_uuid <> NEW.tenant_uuid
        OR issuance.source_payload IS DISTINCT FROM NEW.authority_payload
        OR snapshot->>'accountId' IS DISTINCT FROM NEW.actor_account_uuid::TEXT
        OR snapshot->>'tenantId' IS DISTINCT FROM NEW.tenant_uuid::TEXT
        OR jsonb_typeof(snapshot->'sources') IS DISTINCT FROM 'array'
        OR jsonb_array_length(snapshot->'sources') < 1
        OR NEW.valid_before_epoch_millis <= now_millis
        OR NEW.valid_before_epoch_millis > now_millis + 30000
        OR NEW.valid_before_epoch_millis > issuance.expires_at_epoch_second * 1000
        OR NOT EXISTS (
            SELECT 1 FROM account_dev_nonpaid_tenant_creation_completions c
            JOIN account_tenant_creation_original_intents i ON i.request_id = c.intent_request_id
            WHERE c.creation_operation_id = NEW.tenant_creation_operation_id
                AND c.tenant_uuid = NEW.tenant_uuid AND c.result_digest = NEW.tenant_creation_receipt_digest
                AND i.initiating_account_uuid = NEW.actor_account_uuid AND i.target_namespace = 'playable-dev'
        ) THEN
        RAISE EXCEPTION 'Developer operation lacks exact current source and committed tenant receipt'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_dev_operator_insert_guard
    BEFORE INSERT ON account_dev_operator_operations
    FOR EACH ROW EXECUTE FUNCTION account_dev_operator_insert_guard();

CREATE FUNCTION account_dev_operator_source_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent account_dev_operator_operations%ROWTYPE; locked_key TEXT;
BEGIN
    SELECT * INTO STRICT parent FROM account_dev_operator_operations
        WHERE operator_operation_id = NEW.operator_operation_id;
    IF parent.producer_xid <> txid_current()
        OR account_start_session_world_participation_source_key(NEW.source_evidence)
            IS DISTINCT FROM NEW.source_key
        OR NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(
            convert_from(parent.authority_payload,'UTF8')::JSONB->'sources') AS entry(value)
            WHERE decode(entry.value,'base64') = NEW.source_evidence) THEN
        RAISE EXCEPTION 'Developer operator source does not match original captured authority'
            USING ERRCODE = '23514';
    END IF;
    SELECT source_key INTO STRICT locked_key FROM account_draft_authorization_source_locks
        WHERE source_key = NEW.source_key FOR UPDATE NOWAIT;
    IF EXISTS (SELECT 1 FROM account_draft_authorization_changed_scopes changed
        JOIN account_draft_authorization_source_changes change USING (change_id)
        WHERE changed.source_key = NEW.source_key AND change.status = 'WAITING') THEN
        RAISE EXCEPTION 'Applicable Account source change is already waiting'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_dev_operator_source_guard
    BEFORE INSERT ON account_dev_operator_sources
    FOR EACH ROW EXECUTE FUNCTION account_dev_operator_source_guard();

CREATE FUNCTION account_dev_operator_complete_vector() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE expected_count INTEGER;
BEGIN
    expected_count := jsonb_array_length(convert_from(NEW.authority_payload,'UTF8')::JSONB->'sources');
    IF expected_count IS DISTINCT FROM (SELECT count(*)::INTEGER FROM account_dev_operator_sources
        WHERE operator_operation_id = NEW.operator_operation_id) THEN
        RAISE EXCEPTION 'Developer source vector incomplete'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER account_dev_operator_complete_vector
    AFTER INSERT ON account_dev_operator_operations DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_dev_operator_complete_vector();

CREATE FUNCTION account_dev_operator_settlement_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent account_dev_operator_operations%ROWTYPE; key_value TEXT;
BEGIN
    SELECT * INTO STRICT parent FROM account_dev_operator_operations
        WHERE operator_operation_id = NEW.operator_operation_id;
    IF NEW.action_digest IS DISTINCT FROM parent.action_digest THEN
        RAISE EXCEPTION 'Developer terminal differs from original action' USING ERRCODE = '23514';
    END IF;
    FOR key_value IN SELECT source_key FROM account_dev_operator_sources
        WHERE operator_operation_id = NEW.operator_operation_id
        ORDER BY account_publication_authorization_source_sort_key(source_key)
    LOOP
        PERFORM 1 FROM account_draft_authorization_source_locks
            WHERE source_key = key_value FOR UPDATE NOWAIT;
        IF NOT FOUND THEN RAISE EXCEPTION 'Original developer source lock missing' USING ERRCODE = '23514'; END IF;
    END LOOP;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_dev_operator_settlement_guard
    BEFORE INSERT ON account_dev_operator_settlements
    FOR EACH ROW EXECUTE FUNCTION account_dev_operator_settlement_guard();

CREATE FUNCTION account_dev_operator_assert_no_pending(source_keys TEXT[]) RETURNS VOID LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM account_dev_operator_sources source
        WHERE source.source_key = ANY(source_keys) AND NOT EXISTS (
            SELECT 1 FROM account_dev_operator_settlements settlement
            WHERE settlement.operator_operation_id = source.operator_operation_id)) THEN
        RAISE EXCEPTION 'Developer operator source custody remains unsettled' USING ERRCODE = '23514';
    END IF;
END;
$$;

DO $migration$
DECLARE original TEXT; anchor TEXT; table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['account_dev_operator_operations',
        'account_dev_operator_sources','account_dev_operator_settlements']
    LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I FOR EACH ROW EXECUTE FUNCTION account_draft_authorization_immutable_guard()',
            table_name || '_immutable', table_name);
        EXECUTE format('CREATE TRIGGER %I BEFORE TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION account_draft_authorization_immutable_guard()',
            table_name || '_no_truncate', table_name);
    END LOOP;
    anchor := $anchor$    PERFORM account_character_create_assert_no_pending(source_keys);$anchor$;
    SELECT pg_get_functiondef('account_control_ui_hold_required_sources(TEXT[])'::REGPROCEDURE) INTO STRICT original;
    IF (length(original) - length(replace(original, anchor, ''))) / length(anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exact prior Account source-writer anchor';
    END IF;
    EXECUTE replace(original, anchor,
        anchor || E'\n    PERFORM account_dev_operator_assert_no_pending(source_keys);');
    anchor := $anchor$    PERFORM account_character_create_assert_no_pending(
        ARRAY(SELECT source_key FROM account_draft_authorization_changed_scopes
            WHERE change_id = OLD.change_id));$anchor$;
    SELECT pg_get_functiondef('account_draft_authorization_source_change_guard()'::REGPROCEDURE) INTO STRICT original;
    IF (length(original) - length(replace(original, anchor, ''))) / length(anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exact prior Account source-change anchor';
    END IF;
    EXECUTE replace(original, anchor, anchor || $guard$
    PERFORM account_dev_operator_assert_no_pending(
        ARRAY(SELECT source_key FROM account_draft_authorization_changed_scopes
            WHERE change_id = OLD.change_id));
$guard$);
END;
$migration$;
-- [jooq ignore stop]
