-- Keep the exact billing policy pointers current until reauthentication evidence commits.
-- Linked first invoices leave provisioning failure settlement and can only complete checkout.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_recent_reauthentication_evidence_source_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    account_row RECORD;
    generation_row RECORD;
    fence_row RECORD;
    platform_row RECORD;
    deployment_row RECORD;
    effective_age BIGINT;
    effective_skew BIGINT;
    policy_preimage TEXT;
    expected_policy_version TEXT;
BEGIN
    SELECT id, account_uuid, account_uuid_provenance, account_uuid_source_numeric_id, lifecycle_state
      INTO account_row FROM accounts WHERE account_uuid = NEW.account_uuid FOR SHARE;
    IF NOT FOUND OR account_row.account_uuid IS DISTINCT FROM NEW.account_uuid
        OR account_row.id IS DISTINCT FROM NEW.account_uuid_source_numeric_id
        OR account_row.account_uuid_provenance IS DISTINCT FROM NEW.identity_provenance
        OR account_row.lifecycle_state IS DISTINCT FROM 'active' THEN
        RAISE EXCEPTION 'Recent reauthentication requires the exact current active Account identity'
            USING ERRCODE = '23514';
    END IF;

    SELECT generation, source_version INTO generation_row
      FROM account_authority_generations
      WHERE scope_kind = 'ACCOUNT' AND account_uuid = NEW.account_uuid FOR SHARE;
    SELECT issuance_fence, source_version INTO fence_row
      FROM account_authority_issuance_fences
      WHERE account_uuid = NEW.account_uuid FOR SHARE;
    IF NOT FOUND OR generation_row.generation IS DISTINCT FROM NEW.account_authority_generation
        OR generation_row.source_version IS DISTINCT FROM NEW.account_authority_source_version
        OR fence_row.issuance_fence IS DISTINCT FROM NEW.issuance_fence
        OR fence_row.source_version IS DISTINCT FROM NEW.issuance_fence_source_version THEN
        RAISE EXCEPTION 'Recent reauthentication Account authority source is stale'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.purpose = 'HOSTING_FIRST_INVOICE_PAYMENT' THEN
    SELECT value.policy_version, value.recent_age_seconds, value.max_clock_skew_seconds
      INTO platform_row
      FROM account_billing_reauthentication_policy_current current
      JOIN account_billing_reauthentication_policy_values value
        ON value.policy_scope = current.policy_scope AND value.policy_version = current.policy_version
      WHERE current.policy_scope = 'PLATFORM' FOR SHARE OF current;
    SELECT value.policy_version, value.recent_age_seconds, value.max_clock_skew_seconds
      INTO deployment_row
      FROM account_billing_reauthentication_policy_current current
      JOIN account_billing_reauthentication_policy_values value
        ON value.policy_scope = current.policy_scope AND value.policy_version = current.policy_version
      WHERE current.policy_scope = 'DEPLOYMENT' FOR SHARE OF current;
    ELSE
    SELECT value.policy_version, value.recent_age_seconds, value.max_clock_skew_seconds
      INTO platform_row
      FROM account_recent_reauthentication_policy_current current
      JOIN account_recent_reauthentication_policy_values value
        ON value.policy_scope = current.policy_scope AND value.policy_version = current.policy_version
      WHERE current.policy_scope = 'PLATFORM';
    SELECT value.policy_version, value.recent_age_seconds, value.max_clock_skew_seconds
      INTO deployment_row
      FROM account_recent_reauthentication_policy_current current
      JOIN account_recent_reauthentication_policy_values value
        ON value.policy_scope = current.policy_scope AND value.policy_version = current.policy_version
      WHERE current.policy_scope = 'DEPLOYMENT';
    END IF;
    IF NOT FOUND OR platform_row.policy_version IS DISTINCT FROM NEW.platform_policy_version
        OR deployment_row.policy_version IS DISTINCT FROM NEW.deployment_policy_version
        OR deployment_row.recent_age_seconds > platform_row.recent_age_seconds
        OR deployment_row.max_clock_skew_seconds > platform_row.max_clock_skew_seconds THEN
        RAISE EXCEPTION 'Recent reauthentication policy source is missing, stale, or non-tightening'
            USING ERRCODE = '23514';
    END IF;
    effective_age := LEAST(platform_row.recent_age_seconds, deployment_row.recent_age_seconds);
    effective_skew := LEAST(platform_row.max_clock_skew_seconds, deployment_row.max_clock_skew_seconds);
    IF effective_skew >= effective_age
        OR NEW.recent_age_seconds IS DISTINCT FROM effective_age
        OR NEW.max_clock_skew_seconds IS DISTINCT FROM effective_skew THEN
        RAISE EXCEPTION 'Recent reauthentication effective policy values are invalid'
            USING ERRCODE = '23514';
    END IF;

    policy_preimage := 'account-recent-reauthentication-policy/v1' || E'\n'
        || 'purpose=' || NEW.purpose || E'\n'
        || 'platformVersion=' || platform_row.policy_version::TEXT || E'\n'
        || 'platformRecentAgeSeconds=' || platform_row.recent_age_seconds::TEXT || E'\n'
        || 'platformMaxClockSkewSeconds=' || platform_row.max_clock_skew_seconds::TEXT || E'\n'
        || 'deploymentVersion=' || deployment_row.policy_version::TEXT || E'\n'
        || 'deploymentRecentAgeSeconds=' || deployment_row.recent_age_seconds::TEXT || E'\n'
        || 'deploymentMaxClockSkewSeconds=' || deployment_row.max_clock_skew_seconds::TEXT || E'\n'
        || 'effectiveRecentAgeSeconds=' || effective_age::TEXT || E'\n'
        || 'effectiveMaxClockSkewSeconds=' || effective_skew::TEXT || E'\n';
    expected_policy_version := 'sha256:' || encode(sha256(convert_to(policy_preimage, 'UTF8')), 'hex');
    IF NEW.effective_policy_version IS DISTINCT FROM expected_policy_version THEN
        RAISE EXCEPTION 'Recent reauthentication effective policy version is invalid'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION account_subscription_provisioning_work_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Provisioning work is retained' USING ERRCODE = '23514';
    ELSIF TG_OP = 'INSERT' THEN
        IF NEW.phase <> 'RECONCILING' OR NEW.attempt_count <> 0 OR NEW.row_version <> 1
            OR NEW.failure_reason IS NOT NULL OR NEW.terminal_at IS NOT NULL THEN
            RAISE EXCEPTION 'Provisioning work must start unclaimed' USING ERRCODE = '23514';
        END IF;
    ELSE
        IF OLD.phase IN ('CONFIRMED','BILLING_RECONCILIATION_TERMINAL_FAILURE')
            OR (OLD.phase = 'AWAITING_PAYMENT' AND NEW.phase <> 'CONFIRMED')
            OR (NEW.request_id, NEW.subscription_id, NEW.max_attempts, NEW.max_stalled_attempts,
                NEW.lease_millis, NEW.backoff_millis, NEW.deadline_at)
                IS DISTINCT FROM (OLD.request_id, OLD.subscription_id, OLD.max_attempts, OLD.max_stalled_attempts,
                    OLD.lease_millis, OLD.backoff_millis, OLD.deadline_at)
            OR NEW.row_version <> OLD.row_version + 1 THEN
            RAISE EXCEPTION 'Provisioning identity, limits or terminal fence rejected' USING ERRCODE = '23514';
        END IF;
        IF NEW.phase = 'CLAIMED' THEN
            IF NEW.attempt_count <> OLD.attempt_count + 1 OR NEW.last_attempt_id IS NOT DISTINCT FROM OLD.last_attempt_id
                OR NEW.attempt_count > NEW.max_attempts OR NEW.attempt_count > NEW.max_stalled_attempts THEN
                RAISE EXCEPTION 'Provisioning claim count or attempt fence rejected' USING ERRCODE = '23514';
            END IF;
        ELSIF (NEW.attempt_count, NEW.last_attempt_id, NEW.subscription_row_version, NEW.lease_expires_at)
            IS DISTINCT FROM (OLD.attempt_count, OLD.last_attempt_id, OLD.subscription_row_version, OLD.lease_expires_at) THEN
            RAISE EXCEPTION 'Provisioning settlement cannot replace its attempt' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
-- [jooq ignore stop]
