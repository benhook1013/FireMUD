-- Only a successor order pins a predecessor. The original installation stays unique.
-- [jooq ignore start]
ALTER TABLE account_dev_operator_operations DROP CONSTRAINT account_dev_operator_operations_target_shape;
ALTER TABLE account_dev_operator_operations ADD CONSTRAINT account_dev_operator_operations_target_shape CHECK (
    (kind = 'CREATE_DRAFT' AND target_account_uuid IS NULL
        AND (target_version_uuid IS NULL OR target_version_uuid <> '00000000-0000-0000-0000-000000000000'::UUID))
    OR (kind = 'ASSIGN_PRESEEDED' AND target_account_uuid IS NOT NULL AND target_version_uuid IS NOT NULL)
    OR (kind = 'LAUNCH_FIRST_WALK' AND target_account_uuid IS NULL AND target_version_uuid IS NOT NULL));

CREATE OR REPLACE FUNCTION account_dev_operator_insert_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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
            IS DISTINCT FROM int4send(37) || convert_to(
                CASE WHEN NEW.target_version_uuid IS NULL THEN 'dev-initial-draft-creation-request/v2'
                     ELSE 'dev-revised-draft-creation-request/v1' END, 'UTF8'))
        OR (NEW.kind = 'CREATE_DRAFT' AND NEW.target_version_uuid IS NOT NULL
            AND substring(NEW.canonical_request FROM octet_length(NEW.canonical_request) - 39)
                IS DISTINCT FROM int4send(36) || convert_to(NEW.target_version_uuid::TEXT, 'UTF8'))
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
-- [jooq ignore stop]
