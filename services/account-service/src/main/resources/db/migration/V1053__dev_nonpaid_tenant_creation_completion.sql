-- Explicit developer-only completion of a genuine original authenticated creation.
-- This migration does not enable or provision any policy, tenant, membership or quota.
CREATE TABLE account_dev_nonpaid_tenant_creation_policies (
    creation_operation_id UUID PRIMARY KEY
        REFERENCES account_tenant_creation_source_orders(creation_operation_id) ON DELETE RESTRICT,
    policy_operation_id UUID NOT NULL UNIQUE CHECK (policy_operation_id <> '00000000-0000-0000-0000-000000000000'),
    dispatch_call_id UUID NOT NULL UNIQUE CHECK (dispatch_call_id <> '00000000-0000-0000-0000-000000000000'),
    initiating_account_uuid UUID NOT NULL REFERENCES accounts(account_uuid) ON DELETE RESTRICT,
    policy_version TEXT NOT NULL CHECK (policy_version = 'dev-nonpaid-tenant/v1'),
    max_active_sessions BIGINT NOT NULL CHECK (max_active_sessions BETWEEN 2 AND 16),
    max_concurrent_game_instances BIGINT NOT NULL CHECK (max_concurrent_game_instances = 1),
    max_storage_bytes BIGINT NOT NULL CHECK (max_storage_bytes BETWEEN 1 AND 1073741824),
    maximum_refusals INTEGER NOT NULL CHECK (maximum_refusals BETWEEN 2 AND 1024)
);

CREATE TABLE account_dev_nonpaid_tenant_creation_completions (
    creation_operation_id UUID PRIMARY KEY
        REFERENCES account_tenant_creation_source_orders(creation_operation_id) ON DELETE RESTRICT,
    intent_request_id UUID NOT NULL UNIQUE
        REFERENCES account_tenant_creation_original_intents(request_id) ON DELETE RESTRICT,
    tenant_uuid UUID NOT NULL UNIQUE
        REFERENCES account_canonical_tenant_identity_claims(canonical_tenant_id) ON DELETE RESTRICT,
    policy_operation_id UUID NOT NULL UNIQUE
        REFERENCES account_demo_tenant_entitlement_operations(request_id) ON DELETE RESTRICT,
    policy_version TEXT NOT NULL CHECK (policy_version = 'dev-nonpaid-tenant/v1'),
    max_active_sessions BIGINT NOT NULL CHECK (max_active_sessions BETWEEN 2 AND 16),
    max_concurrent_game_instances BIGINT NOT NULL CHECK (max_concurrent_game_instances = 1),
    max_storage_bytes BIGINT NOT NULL CHECK (max_storage_bytes BETWEEN 1 AND 1073741824),
    maximum_refusals INTEGER NOT NULL CHECK (maximum_refusals BETWEEN 2 AND 1024),
    terminal_payload BYTEA NOT NULL CHECK (octet_length(terminal_payload) BETWEEN 1 AND 8192),
    terminal_digest VARCHAR(71) NOT NULL
        CHECK (terminal_digest = 'sha256:' || encode(sha256(terminal_payload), 'hex')),
    result_payload BYTEA NOT NULL CHECK (octet_length(result_payload) BETWEEN 1 AND 8192),
    result_digest VARCHAR(71) NOT NULL
        CHECK (result_digest = 'sha256:' || encode(sha256(result_payload), 'hex')),
    audit_event_id UUID NOT NULL UNIQUE REFERENCES account_audit_outbox(audit_event_id) ON DELETE RESTRICT,
    valid_before TIMESTAMPTZ NOT NULL CHECK (isfinite(valid_before)),
    committed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (policy_operation_id)
        REFERENCES account_dev_nonpaid_tenant_creation_policies(policy_operation_id) ON DELETE RESTRICT
);

-- [jooq ignore start]
CREATE FUNCTION account_dev_nonpaid_policy_before_dispatch() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM account_tenant_creation_source_orders
        WHERE creation_operation_id = NEW.creation_operation_id FOR UPDATE;
    IF NOT FOUND OR NOT EXISTS (
        SELECT 1 FROM account_tenant_creation_original_intents
        WHERE creation_operation_id = NEW.creation_operation_id
            AND target_namespace = 'playable-dev'
            AND initiating_account_uuid = NEW.initiating_account_uuid)
        OR EXISTS (SELECT 1 FROM account_tenant_creation_dispatch_intents
            WHERE creation_operation_id = NEW.creation_operation_id) THEN
        RAISE EXCEPTION 'Dev nonpaid policy must precede original authenticated dispatch'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_dev_nonpaid_policy_before_dispatch
    BEFORE INSERT ON account_dev_nonpaid_tenant_creation_policies
    FOR EACH ROW EXECUTE FUNCTION account_dev_nonpaid_policy_before_dispatch();
CREATE FUNCTION account_dev_nonpaid_policy_claimed() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM account_tenant_creation_dispatch_intents
        WHERE creation_operation_id = NEW.creation_operation_id
            AND dispatch_call_id = NEW.dispatch_call_id) THEN
        RAISE EXCEPTION 'Dev nonpaid policy requires the original dispatch claim in the same transaction'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER account_dev_nonpaid_policy_claimed
    AFTER INSERT ON account_dev_nonpaid_tenant_creation_policies
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION account_dev_nonpaid_policy_claimed();
CREATE TRIGGER account_dev_nonpaid_policy_immutable
    BEFORE UPDATE OR DELETE ON account_dev_nonpaid_tenant_creation_policies
    FOR EACH ROW EXECUTE FUNCTION account_tenant_creation_source_order_no_mutation();
CREATE TRIGGER account_dev_nonpaid_policy_no_truncate
    BEFORE TRUNCATE ON account_dev_nonpaid_tenant_creation_policies
    FOR EACH STATEMENT EXECUTE FUNCTION account_tenant_creation_source_order_no_mutation();

CREATE FUNCTION account_dev_nonpaid_excludes_hosted_completion() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM account_dev_nonpaid_tenant_creation_policies
        WHERE creation_operation_id = NEW.creation_operation_id) THEN
        RAISE EXCEPTION 'Explicit nonpaid original cannot complete in the hosted branch'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_dev_nonpaid_excludes_hosted_completion
    BEFORE INSERT ON account_tenant_creation_completions
    FOR EACH ROW EXECUTE FUNCTION account_dev_nonpaid_excludes_hosted_completion();

CREATE FUNCTION account_dev_nonpaid_completion_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    original account_tenant_creation_original_intents%ROWTYPE;
    admission account_tenant_creation_admission_requests%ROWTYPE;
    recent account_recent_reauthentication_evidence%ROWTYPE;
    result JSONB;
BEGIN
    SELECT * INTO STRICT original FROM account_tenant_creation_original_intents
        WHERE creation_operation_id = NEW.creation_operation_id;
    SELECT * INTO STRICT admission FROM account_tenant_creation_admission_requests
        WHERE creation_operation_id = NEW.creation_operation_id;
    SELECT * INTO STRICT recent FROM account_recent_reauthentication_evidence
        WHERE evidence_id = original.recent_reauthentication_evidence_id;
    result := convert_from(NEW.result_payload, 'UTF8')::JSONB;
    IF NEW.intent_request_id <> original.request_id
        OR original.target_namespace <> 'playable-dev'
        OR clock_timestamp() >= NEW.valid_before
        OR NEW.valid_before > to_timestamp(admission.operation_deadline_epoch_millis / 1000.0)
        OR NEW.valid_before > recent.issued_at + make_interval(secs =>
            (recent.recent_age_seconds - recent.max_clock_skew_seconds)::DOUBLE PRECISION)
        OR result->>'schema' IS DISTINCT FROM 'account-dev-nonpaid-tenant-completion/v1'
        OR result->>'targetNamespace' IS DISTINCT FROM 'playable-dev'
        OR result->>'operationId' IS DISTINCT FROM NEW.creation_operation_id::TEXT
        OR result->>'intentDigest' IS DISTINCT FROM original.request_digest
        OR result->>'tenantId' IS DISTINCT FROM NEW.tenant_uuid::TEXT
        OR result->>'accountId' IS DISTINCT FROM original.initiating_account_uuid::TEXT
        OR result->>'creatorPartyId' IS DISTINCT FROM original.creator_party_id::TEXT
        OR result->>'reauthenticationEvidenceId' IS DISTINCT FROM recent.evidence_id::TEXT
        OR result->>'auditEventId' IS DISTINCT FROM NEW.audit_event_id::TEXT
        OR result->>'terminalDigest' IS DISTINCT FROM NEW.terminal_digest
        OR result->>'policyOperationId' IS DISTINCT FROM NEW.policy_operation_id::TEXT
        OR result->>'policyVersion' IS DISTINCT FROM NEW.policy_version
        OR result->>'maxActiveSessions' IS DISTINCT FROM NEW.max_active_sessions::TEXT
        OR result->>'maxConcurrentGameInstances' IS DISTINCT FROM NEW.max_concurrent_game_instances::TEXT
        OR result->>'maxStorageBytes' IS DISTINCT FROM NEW.max_storage_bytes::TEXT
        OR result->>'maximumRefusals' IS DISTINCT FROM NEW.maximum_refusals::TEXT
        OR NOT original.affirmative_consent
        OR EXISTS (SELECT 1 FROM account_tenant_creation_completions
            WHERE creation_operation_id = NEW.creation_operation_id OR tenant_uuid = NEW.tenant_uuid)
        OR EXISTS (SELECT 1 FROM account_initial_tenant_billing_owner_operations
            WHERE tenant_uuid = NEW.tenant_uuid) THEN
        RAISE EXCEPTION 'Dev nonpaid completion differs from exact original or policy'
            USING ERRCODE = '23514';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM account_tenant_creation_source_orders holder
        JOIN account_tenant_creation_source_order_settlements settlement USING (creation_operation_id)
        JOIN account_tenant_creation_bootstrap_operations bootstrap
            ON bootstrap.request_id = holder.creation_operation_id
        JOIN account_fresh_creator_party_association_operations party
            ON party.request_id = holder.creation_operation_id
        JOIN account_recent_reauthentication_consumptions consumed
            ON consumed.evidence_id = recent.evidence_id
        JOIN account_audit_outbox audit ON audit.audit_event_id = NEW.audit_event_id
        JOIN account_dev_nonpaid_tenant_creation_policies selected
            ON selected.creation_operation_id = holder.creation_operation_id
            AND selected.policy_operation_id = NEW.policy_operation_id
        JOIN account_demo_tenant_entitlement_operations policy
            ON policy.request_id = selected.policy_operation_id
        JOIN account_demo_tenant_entitlements demo
            ON demo.tenant_uuid = policy.tenant_uuid
                AND demo.last_request_id = policy.request_id
        JOIN account_capacity_origin_refusal_budget refusals
            ON refusals.tenant_uuid = demo.tenant_uuid
        JOIN account_fresh_tenant_identity_associations birth
            ON birth.canonical_tenant_id = demo.tenant_uuid
        WHERE holder.creation_operation_id = NEW.creation_operation_id
            AND holder.authorization_digest = result->>'authorizationDigest'
            AND settlement.outcome_status = 'CREATED'
            AND settlement.terminal_read_payload = NEW.terminal_payload
            AND settlement.terminal_read_digest = NEW.terminal_digest
            AND bootstrap.status = 'COMMITTED'
            AND bootstrap.tenant_uuid = NEW.tenant_uuid
            AND bootstrap.initiating_account_uuid = original.initiating_account_uuid
            AND bootstrap.account_authorization_digest = holder.authorization_digest
            AND bootstrap.creation_operation_id = settlement.game_design_creation_operation_id
            AND bootstrap.result_digest = result->>'bootstrapResultDigest'
            AND bootstrap.creator_evidence_digest = result->>'creatorEvidenceDigest'
            AND party.tenant_uuid = NEW.tenant_uuid
            AND party.creator_party_id = original.creator_party_id
            AND party.initiating_account_uuid = original.initiating_account_uuid
            AND party.creation_operation_id = settlement.game_design_creation_operation_id
            AND consumed.account_uuid = original.initiating_account_uuid
            AND consumed.creation_operation_id = NEW.creation_operation_id
            AND audit.event_type = 'ACCOUNT_DEV_NONPAID_TENANT_CREATION_COMPLETED'
            AND audit.payload_digest = NEW.result_digest
            AND audit.payload = convert_from(NEW.result_payload, 'UTF8')
            AND selected.initiating_account_uuid = original.initiating_account_uuid
            AND selected.policy_version = NEW.policy_version
            AND selected.max_active_sessions = NEW.max_active_sessions
            AND selected.max_concurrent_game_instances = NEW.max_concurrent_game_instances
            AND selected.max_storage_bytes = NEW.max_storage_bytes
            AND selected.maximum_refusals = NEW.maximum_refusals
            AND policy.status = 'COMMITTED' AND policy.tenant_uuid = NEW.tenant_uuid
            AND policy.source_operation_id = settlement.game_design_creation_operation_id
            AND policy.source_evidence_digest = birth.evidence_digest
            AND demo.source_target_namespace = 'playable-dev'
            AND demo.source_operation_id = policy.source_operation_id
            AND demo.source_evidence_digest = policy.source_evidence_digest
            AND demo.entitlement_kind = 'NON_PAID_DEMO' AND NOT demo.paid
            AND demo.subscription_status IS NULL
            AND demo.gameplay_available AND demo.allow_public_join
            AND demo.allow_new_gameplay_bindings AND demo.allow_new_instance_starts
            AND demo.entitlement_version = 1 AND policy.entitlement_version = 1
            AND demo.entitlement_version::TEXT = result->>'entitlementVersion'
            AND demo.event_id = policy.event_id AND demo.event_digest = policy.event_digest
            AND demo.event_id::TEXT = result->>'entitlementEventId'
            AND demo.event_digest = result->>'entitlementEventDigest'
            AND demo.event_digest = result->>'entitlementSnapshotIdentity'
            AND demo.max_active_sessions = NEW.max_active_sessions
            AND demo.max_concurrent_game_instances = NEW.max_concurrent_game_instances
            AND demo.max_storage_bytes = NEW.max_storage_bytes
            AND refusals.maximum_refusals = NEW.maximum_refusals
            AND birth.capacity_birth_transaction = pg_current_xact_id()::TEXT
            AND 2 = (SELECT count(*) FROM account_tenant_capacity_usage usage
                WHERE usage.tenant_uuid = NEW.tenant_uuid
                    AND usage.bootstrap_request_id = NEW.creation_operation_id
                    AND usage.fixture_birth_tenant_uuid IS NULL
                    AND usage.creation_evidence_digest = birth.evidence_digest
                    AND usage.held_units = 0 AND usage.used_units = 0 AND usage.usage_revision = 1)
    ) THEN
        RAISE EXCEPTION 'Dev nonpaid completion lacks exact atomic original and policy receipts'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER account_dev_nonpaid_completion_guard
    AFTER INSERT ON account_dev_nonpaid_tenant_creation_completions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_dev_nonpaid_completion_guard();
CREATE TRIGGER account_dev_nonpaid_completion_immutable
    BEFORE UPDATE OR DELETE ON account_dev_nonpaid_tenant_creation_completions
    FOR EACH ROW EXECUTE FUNCTION account_tenant_creation_source_order_no_mutation();
CREATE TRIGGER account_dev_nonpaid_completion_no_truncate
    BEFORE TRUNCATE ON account_dev_nonpaid_tenant_creation_completions
    FOR EACH STATEMENT EXECUTE FUNCTION account_tenant_creation_source_order_no_mutation();
-- [jooq ignore stop]
