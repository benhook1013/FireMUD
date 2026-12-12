-- Keep the checkout owner lock order during the migration. An active older writer can retry
-- before the migration takes the inbox schema lock.
-- [jooq ignore start]
SET LOCAL lock_timeout = '5s';
LOCK TABLE subscription IN SHARE ROW EXCLUSIVE MODE NOWAIT;
-- [jooq ignore stop]

-- New Stripe inbox writes keep the original signed digest and only selected payment facts.
-- Previously retained rows remain append-only, byte-for-byte, for their existing obligations.
ALTER TABLE stripe_event_inbox ADD COLUMN verified_payment_intent JSON;

-- [jooq ignore start]
ALTER TABLE stripe_event_inbox ALTER COLUMN raw_payload DROP NOT NULL;
ALTER TABLE stripe_event_inbox ADD CONSTRAINT stripe_event_inbox_projected_payment_fields CHECK (
        verified_payment_intent IS NULL OR (
            raw_payload IS NULL AND event_type = 'payment_intent.succeeded'
            AND verified_payment_intent IS JSON OBJECT WITH UNIQUE KEYS
            AND verified_payment_intent::jsonb - ARRAY['id','object','status','livemode','customer',
                'payment_method','amount','amount_received','currency'] = '{}'::jsonb
            AND COALESCE(json_typeof(verified_payment_intent->'id'), 'null') IN ('string','null')
            AND COALESCE(json_typeof(verified_payment_intent->'object'), 'null') IN ('string','null')
            AND COALESCE(json_typeof(verified_payment_intent->'status'), 'null') IN ('string','null')
            AND COALESCE(json_typeof(verified_payment_intent->'livemode'), 'null') IN ('boolean','null')
            AND COALESCE(json_typeof(verified_payment_intent->'customer'), 'null') IN ('string','null')
            AND COALESCE(json_typeof(verified_payment_intent->'payment_method'), 'null') IN ('string','null')
            AND COALESCE(json_typeof(verified_payment_intent->'currency'), 'null') IN ('string','null')
            AND COALESCE(json_typeof(verified_payment_intent->'amount'), 'null') IN ('number','null')
            AND COALESCE(json_typeof(verified_payment_intent->'amount_received'), 'null') IN ('number','null')
        )
    );

CREATE FUNCTION account_stripe_event_no_new_raw_payload() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.raw_payload IS NOT NULL THEN
        RAISE EXCEPTION 'New Stripe event receipts require minimized evidence' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER stripe_event_inbox_no_new_raw_payload
    BEFORE INSERT ON stripe_event_inbox
    FOR EACH ROW EXECUTE FUNCTION account_stripe_event_no_new_raw_payload();

-- Expose the original evidence semantics to existing positive, negative, and replay checks.
-- JSON preserves numeric token form when a retained original still requires recovery.
CREATE FUNCTION account_stripe_event_evidence(intake stripe_event_inbox) RETURNS JSON
LANGUAGE SQL STABLE STRICT AS $$
    SELECT CASE WHEN intake.raw_payload IS NOT NULL THEN convert_from(intake.raw_payload, 'UTF8')::json
        ELSE json_build_object('id', intake.provider_event_id, 'type', intake.event_type,
            'created', intake.provider_created_at_epoch_seconds, 'api_version', intake.provider_api_version,
            'livemode', intake.livemode, 'data', json_build_object('object', intake.verified_payment_intent))
        END;
$$;
-- [jooq ignore stop]

-- Account retains a durable original checkout operation before returning its first usable proof.
-- New first consent and explicit pre-row recovery compete for this exact fence; neither the
-- nullable status projection nor unbound historical reauthentication evidence grants authority.
ALTER TABLE account_recent_reauthentication_evidence
    ADD COLUMN billing_context_subscription_id UUID,
    ADD COLUMN billing_context_original_request_id UUID,
    ADD COLUMN billing_context_tuple_digest VARCHAR(71),
    ADD COLUMN billing_context_expected_row_version BIGINT,
    ADD COLUMN billing_context_invoice_expires_at TIMESTAMPTZ,
    ADD COLUMN billing_context_authorization_request_id UUID,
    ADD COLUMN billing_context_expected_authorization_version BIGINT,
    ADD COLUMN billing_context_authorization_purpose VARCHAR(32),
    ADD COLUMN billing_context_digest VARCHAR(71),
    ADD CONSTRAINT account_recent_reauthentication_billing_context_all_or_none CHECK (
        (billing_context_subscription_id IS NULL
            AND billing_context_original_request_id IS NULL
            AND billing_context_tuple_digest IS NULL
            AND billing_context_expected_row_version IS NULL
            AND billing_context_invoice_expires_at IS NULL
            AND billing_context_authorization_request_id IS NULL
            AND billing_context_expected_authorization_version IS NULL
            AND billing_context_authorization_purpose IS NULL
            AND billing_context_digest IS NULL)
        OR
        (billing_context_subscription_id IS NOT NULL
            AND billing_context_original_request_id IS NOT NULL
            AND billing_context_tuple_digest IS NOT NULL
            AND billing_context_expected_row_version IS NOT NULL
            AND billing_context_invoice_expires_at IS NOT NULL
            AND billing_context_authorization_request_id IS NOT NULL
            AND billing_context_expected_authorization_version IS NOT NULL
            AND billing_context_authorization_purpose IS NOT NULL
            AND billing_context_digest IS NOT NULL)
    ),
    ADD CONSTRAINT account_recent_reauthentication_billing_context_purpose_check CHECK (
        billing_context_digest IS NULL
        OR (purpose = 'HOSTING_FIRST_INVOICE_PAYMENT'
            AND billing_context_tuple_digest ~ '^sha256:[0-9a-f]{64}$'
            AND billing_context_expected_row_version > 0
            AND billing_context_expected_authorization_version >= 0
            AND billing_context_digest ~ '^sha256:[0-9a-f]{64}$'
            AND billing_context_authorization_purpose IN
                ('INITIAL_CONFIRMATION', 'PRE_ROW_RENEWAL', 'FOLLOWUP_RENEWAL'))
    );

CREATE TABLE subscription_first_invoice_operation_fences (
    subscription_id UUID PRIMARY KEY REFERENCES subscription_first_invoices(subscription_id) ON DELETE RESTRICT,
    request_id UUID NOT NULL UNIQUE CHECK (request_id <> '00000000-0000-0000-0000-000000000000'::UUID),
    account_uuid UUID NOT NULL REFERENCES accounts(account_uuid) ON DELETE RESTRICT,
    tuple_digest VARCHAR(71) NOT NULL CHECK (tuple_digest ~ '^sha256:[0-9a-f]{64}$'),
    expected_row_version BIGINT NOT NULL CHECK (expected_row_version > 0),
    invoice_expires_at TIMESTAMPTZ NOT NULL,
    reauthentication_evidence_id UUID NOT NULL UNIQUE
        REFERENCES account_recent_reauthentication_evidence(evidence_id) ON DELETE RESTRICT,
    binding_digest VARCHAR(71) NOT NULL CHECK (binding_digest ~ '^sha256:[0-9a-f]{64}$'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (subscription_id, tuple_digest)
        REFERENCES subscription_first_invoices(subscription_id, tuple_digest) ON DELETE RESTRICT,
    UNIQUE (request_id, subscription_id)
);

-- [jooq ignore start]
CREATE FUNCTION account_recent_reauthentication_billing_context_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    expected_context_digest TEXT;
    expected_request_payload TEXT;
    expiry_text TEXT;
BEGIN
    IF NEW.billing_context_digest IS NULL THEN
        IF NEW.purpose = 'HOSTING_FIRST_INVOICE_PAYMENT' THEN
            RAISE EXCEPTION 'New billing reauthentication evidence requires an exact typed context'
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF NEW.purpose <> 'HOSTING_FIRST_INVOICE_PAYMENT'
        OR NEW.creation_operation_id IS DISTINCT FROM NEW.billing_context_authorization_request_id
        OR (NEW.billing_context_authorization_purpose = 'INITIAL_CONFIRMATION'
            AND (NEW.billing_context_original_request_id IS DISTINCT FROM NEW.creation_operation_id
                OR NEW.billing_context_expected_authorization_version <> 0))
        OR (NEW.billing_context_authorization_purpose = 'PRE_ROW_RENEWAL'
            AND (NEW.billing_context_original_request_id = NEW.creation_operation_id
                OR NEW.billing_context_expected_authorization_version <> 0))
        OR (NEW.billing_context_authorization_purpose = 'FOLLOWUP_RENEWAL'
            AND (NEW.billing_context_original_request_id = NEW.creation_operation_id
                OR NEW.billing_context_expected_authorization_version < 1)) THEN
        RAISE EXCEPTION 'Typed billing reauthentication context has an invalid operation binding'
            USING ERRCODE = '23514';
    END IF;

    -- Java's canonical Instant representation uses six fractional digits for this
    -- database-bound context. PostgreSQL timestamptz precision is microseconds.
    expiry_text := to_char(NEW.billing_context_invoice_expires_at AT TIME ZONE 'UTC',
        'YYYY-MM-DD"T"HH24:MI:SS.US"Z"');
    expected_context_digest := 'sha256:' || encode(sha256(convert_to(
        'account-hosting-billing-reauth-context/v1' || E'\n'
        || 'accountId=' || NEW.account_uuid::TEXT || E'\n'
        || 'subscriptionId=' || NEW.billing_context_subscription_id::TEXT || E'\n'
        || 'originalRequestId=' || NEW.billing_context_original_request_id::TEXT || E'\n'
        || 'tupleDigest=' || NEW.billing_context_tuple_digest || E'\n'
        || 'expectedRowVersion=' || NEW.billing_context_expected_row_version::TEXT || E'\n'
        || 'invoiceExpiresAt=' || expiry_text || E'\n'
        || 'authorizationRequestId=' || NEW.billing_context_authorization_request_id::TEXT || E'\n'
        || 'expectedAuthorizationVersion=' || NEW.billing_context_expected_authorization_version::TEXT || E'\n'
        || 'authorizationPurpose=' || NEW.billing_context_authorization_purpose || E'\n', 'UTF8')), 'hex');
    IF NEW.billing_context_digest IS DISTINCT FROM expected_context_digest THEN
        RAISE EXCEPTION 'Typed billing reauthentication digest does not match its immutable context'
            USING ERRCODE = '23514';
    END IF;

    expected_request_payload := 'account-recent-reauthentication-request/v2' || E'\n'
        || 'requestId=' || NEW.request_id::TEXT || E'\n'
        || 'accountId=' || NEW.account_uuid::TEXT || E'\n'
        || 'purpose=' || NEW.purpose || E'\n'
        || 'creationOperationId=' || NEW.creation_operation_id::TEXT || E'\n'
        || 'billingContextDigest=' || NEW.billing_context_digest || E'\n';
    IF NEW.request_payload IS DISTINCT FROM convert_to(expected_request_payload, 'UTF8')
        OR NEW.request_digest IS DISTINCT FROM 'sha256:' || encode(
            sha256(convert_to(expected_request_payload, 'UTF8')), 'hex') THEN
        RAISE EXCEPTION 'Typed billing reauthentication request digest is not canonical'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_recent_reauthentication_billing_context_guard
    BEFORE INSERT ON account_recent_reauthentication_evidence
    FOR EACH ROW EXECUTE FUNCTION account_recent_reauthentication_billing_context_guard();

CREATE FUNCTION account_first_invoice_operation_fence_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    invoice subscription_first_invoices%ROWTYPE;
    evidence account_recent_reauthentication_evidence%ROWTYPE;
    current_row RECORD;
    current_phase TEXT;
BEGIN
    SELECT * INTO STRICT invoice FROM subscription_first_invoices
        WHERE subscription_id = NEW.subscription_id FOR SHARE;
    SELECT status, row_version, provider_subscription_id INTO STRICT current_row
        FROM subscription WHERE subscription_id = NEW.subscription_id AND superseded_at IS NULL
        FOR UPDATE;
    SELECT phase INTO STRICT current_phase FROM subscription_provisioning_work
        WHERE subscription_id = NEW.subscription_id AND request_id = invoice.creation_request_id
        FOR UPDATE;
    SELECT * INTO STRICT evidence FROM account_recent_reauthentication_evidence
        WHERE evidence_id = NEW.reauthentication_evidence_id FOR UPDATE;
    IF clock_timestamp() >= invoice.expires_at
        OR current_row.status <> 'provisioning' OR current_phase <> 'AWAITING_PAYMENT'
        OR current_row.row_version IS DISTINCT FROM NEW.expected_row_version
        OR current_row.provider_subscription_id IS DISTINCT FROM invoice.provider_subscription_id
        OR invoice.account_uuid IS DISTINCT FROM NEW.account_uuid
        OR invoice.tuple_digest IS DISTINCT FROM NEW.tuple_digest
        OR invoice.expires_at IS DISTINCT FROM NEW.invoice_expires_at
        OR NEW.request_id IS DISTINCT FROM evidence.creation_operation_id
        OR NEW.account_uuid IS DISTINCT FROM evidence.account_uuid
        OR evidence.purpose <> 'HOSTING_FIRST_INVOICE_PAYMENT'
        OR evidence.billing_context_authorization_purpose <> 'INITIAL_CONFIRMATION'
        OR evidence.billing_context_subscription_id IS DISTINCT FROM NEW.subscription_id
        OR evidence.billing_context_original_request_id IS DISTINCT FROM NEW.request_id
        OR evidence.billing_context_tuple_digest IS DISTINCT FROM NEW.tuple_digest
        OR evidence.billing_context_expected_row_version IS DISTINCT FROM NEW.expected_row_version
        OR evidence.billing_context_invoice_expires_at IS DISTINCT FROM NEW.invoice_expires_at
        OR evidence.billing_context_authorization_request_id IS DISTINCT FROM NEW.request_id
        OR evidence.billing_context_expected_authorization_version <> 0
        OR evidence.billing_context_digest IS DISTINCT FROM NEW.binding_digest
        OR EXISTS (SELECT 1 FROM account_recent_reauthentication_consumptions c
            WHERE c.evidence_id = evidence.evidence_id)
        OR EXISTS (SELECT 1 FROM subscription_first_invoice_confirmations c
            WHERE c.subscription_id = NEW.subscription_id)
        OR EXISTS (SELECT 1 FROM subscription_first_invoice_authorizations a
            WHERE a.subscription_id = NEW.subscription_id) THEN
        RAISE EXCEPTION 'First-invoice operation fence requires exact unconsumed opening proof and current invoice'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER first_invoice_operation_fence
    BEFORE INSERT ON subscription_first_invoice_operation_fences
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_operation_fence_guard();
CREATE TRIGGER first_invoice_operation_fences_immutable BEFORE UPDATE OR DELETE
    ON subscription_first_invoice_operation_fences
    FOR EACH ROW EXECUTE FUNCTION account_subscription_no_mutation();
CREATE TRIGGER first_invoice_operation_fences_no_truncate BEFORE TRUNCATE
    ON subscription_first_invoice_operation_fences
    FOR EACH STATEMENT EXECUTE FUNCTION account_subscription_no_mutation();

CREATE OR REPLACE FUNCTION account_first_invoice_consent_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    auth account_recent_reauthentication_evidence%ROWTYPE;
    invoice subscription_first_invoices%ROWTYPE;
    current_row RECORD;
    fence subscription_first_invoice_operation_fences%ROWTYPE;
BEGIN
    SELECT * INTO STRICT auth FROM account_recent_reauthentication_evidence
        WHERE evidence_id = NEW.reauthentication_evidence_id;
    SELECT * INTO STRICT invoice FROM subscription_first_invoices
        WHERE subscription_id = NEW.subscription_id;
    SELECT s.status, s.row_version, s.provider_subscription_id, w.phase INTO STRICT current_row
        FROM subscription s JOIN subscription_provisioning_work w ON w.subscription_id = s.subscription_id
        WHERE s.subscription_id = NEW.subscription_id AND w.request_id = invoice.creation_request_id
            AND s.superseded_at IS NULL FOR SHARE OF s, w;
    IF current_row.status <> 'provisioning' OR current_row.phase <> 'AWAITING_PAYMENT'
        OR current_row.row_version <> NEW.expected_row_version
        OR current_row.provider_subscription_id IS DISTINCT FROM invoice.provider_subscription_id
        OR auth.purpose <> 'HOSTING_FIRST_INVOICE_PAYMENT'
        OR auth.account_uuid <> NEW.account_uuid OR invoice.account_uuid <> NEW.account_uuid
        OR invoice.tuple_digest <> NEW.tuple_digest
        OR NEW.consented_at < auth.issued_at - auth.max_clock_skew_seconds * INTERVAL '1 second'
        OR NEW.consented_at >= NEW.valid_until
        OR NEW.valid_until > auth.issued_at + (auth.recent_age_seconds - auth.max_clock_skew_seconds) * INTERVAL '1 second'
        OR NEW.valid_until > invoice.expires_at
        OR NOT EXISTS (SELECT 1 FROM account_recent_reauthentication_consumptions c
            WHERE c.evidence_id = auth.evidence_id AND c.creation_operation_id = auth.creation_operation_id
                AND c.account_uuid = auth.account_uuid AND c.purpose = auth.purpose) THEN
        RAISE EXCEPTION 'First-invoice consent requires exact current billing-purpose reauthentication'
            USING ERRCODE = '23514';
    END IF;

    IF auth.billing_context_authorization_purpose = 'INITIAL_CONFIRMATION' THEN
        SELECT * INTO STRICT fence FROM subscription_first_invoice_operation_fences
            WHERE subscription_id = NEW.subscription_id;
        IF NEW.request_id IS DISTINCT FROM auth.creation_operation_id
            OR NEW.request_id IS DISTINCT FROM auth.billing_context_original_request_id
            OR auth.billing_context_authorization_request_id IS DISTINCT FROM NEW.request_id
            OR auth.billing_context_expected_authorization_version <> 0
            OR auth.billing_context_subscription_id IS DISTINCT FROM NEW.subscription_id
            OR auth.billing_context_tuple_digest IS DISTINCT FROM NEW.tuple_digest
            OR auth.billing_context_expected_row_version IS DISTINCT FROM NEW.expected_row_version
            OR auth.billing_context_invoice_expires_at IS DISTINCT FROM invoice.expires_at
            OR fence.request_id IS DISTINCT FROM NEW.request_id
            OR fence.account_uuid IS DISTINCT FROM NEW.account_uuid
            OR fence.tuple_digest IS DISTINCT FROM NEW.tuple_digest
            OR fence.expected_row_version IS DISTINCT FROM NEW.expected_row_version
            OR fence.invoice_expires_at IS DISTINCT FROM invoice.expires_at
            OR fence.reauthentication_evidence_id IS DISTINCT FROM auth.evidence_id
            OR fence.binding_digest IS DISTINCT FROM auth.billing_context_digest THEN
            RAISE EXCEPTION 'Initial first-invoice consent differs from its durable original operation fence'
                USING ERRCODE = '23514';
        END IF;
    ELSIF auth.billing_context_authorization_purpose = 'PRE_ROW_RENEWAL' THEN
        SELECT * INTO STRICT fence FROM subscription_first_invoice_operation_fences
            WHERE subscription_id = NEW.subscription_id;
        IF auth.creation_operation_id IS DISTINCT FROM auth.billing_context_authorization_request_id
            OR auth.billing_context_original_request_id IS DISTINCT FROM NEW.request_id
            OR auth.billing_context_expected_authorization_version <> 0
            OR auth.billing_context_subscription_id IS DISTINCT FROM NEW.subscription_id
            OR auth.billing_context_tuple_digest IS DISTINCT FROM NEW.tuple_digest
            OR auth.billing_context_expected_row_version IS DISTINCT FROM NEW.expected_row_version
            OR auth.billing_context_invoice_expires_at IS DISTINCT FROM invoice.expires_at
            OR fence.request_id IS DISTINCT FROM NEW.request_id
            OR fence.account_uuid IS DISTINCT FROM NEW.account_uuid
            OR fence.tuple_digest IS DISTINCT FROM NEW.tuple_digest
            OR fence.expected_row_version IS DISTINCT FROM NEW.expected_row_version
            OR fence.invoice_expires_at IS DISTINCT FROM invoice.expires_at THEN
            RAISE EXCEPTION 'Pre-row first-invoice consent differs from its durable original operation fence'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'First-invoice consent requires typed opening or pre-row billing proof'
            USING ERRCODE = '23514';
    END IF;
    NEW.created_transaction_id := txid_current();
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION account_first_invoice_authorization_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    consent subscription_first_invoice_confirmations%ROWTYPE;
    auth account_recent_reauthentication_evidence%ROWTYPE;
    invoice subscription_first_invoices%ROWTYPE;
    current_row RECORD;
    fence subscription_first_invoice_operation_fences%ROWTYPE;
    latest BIGINT;
BEGIN
    SELECT * INTO STRICT invoice FROM subscription_first_invoices
        WHERE subscription_id = NEW.subscription_id;
    SELECT s.status, s.row_version, s.provider_subscription_id, w.phase INTO STRICT current_row
        FROM subscription s JOIN subscription_provisioning_work w ON w.subscription_id = s.subscription_id
        WHERE s.subscription_id = NEW.subscription_id AND w.request_id = invoice.creation_request_id
            AND s.superseded_at IS NULL FOR UPDATE OF s FOR SHARE OF w;
    SELECT * INTO STRICT consent FROM subscription_first_invoice_confirmations
        WHERE request_id = NEW.request_id;
    SELECT * INTO STRICT auth FROM account_recent_reauthentication_evidence
        WHERE evidence_id = NEW.reauthentication_evidence_id;
    SELECT COALESCE(MAX(authorization_version), 0) INTO latest
        FROM subscription_first_invoice_authorizations WHERE subscription_id = NEW.subscription_id;
    IF consent.subscription_id <> NEW.subscription_id OR current_row.status <> 'provisioning'
        OR current_row.phase <> 'AWAITING_PAYMENT'
        OR current_row.row_version <> consent.expected_row_version
        OR current_row.provider_subscription_id IS DISTINCT FROM invoice.provider_subscription_id
        OR NEW.authorization_version <> latest + 1
        OR NEW.request_id <> consent.request_id
        OR auth.account_uuid <> consent.account_uuid
        OR auth.purpose <> 'HOSTING_FIRST_INVOICE_PAYMENT'
        OR auth.creation_operation_id <> NEW.authorization_request_id
        OR NEW.consented_at < auth.issued_at - auth.max_clock_skew_seconds * INTERVAL '1 second' OR NEW.consented_at >= NEW.valid_until
        OR NEW.valid_until > invoice.expires_at
        OR NEW.valid_until > auth.issued_at + (auth.recent_age_seconds - auth.max_clock_skew_seconds) * INTERVAL '1 second'
        OR NOT EXISTS (SELECT 1 FROM account_recent_reauthentication_consumptions c
            WHERE c.evidence_id = auth.evidence_id
                AND c.creation_operation_id = NEW.authorization_request_id
                AND c.account_uuid = consent.account_uuid AND c.purpose = auth.purpose) THEN
        RAISE EXCEPTION 'First-invoice authorization requires fresh exact consumed consent and current version'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.authorization_version = 1 THEN
        SELECT * INTO STRICT fence FROM subscription_first_invoice_operation_fences
            WHERE subscription_id = NEW.subscription_id;
        IF consent.created_transaction_id <> txid_current()
            OR NEW.reauthentication_evidence_id <> consent.reauthentication_evidence_id
            OR auth.billing_context_subscription_id IS DISTINCT FROM NEW.subscription_id
            OR auth.billing_context_original_request_id IS DISTINCT FROM NEW.request_id
            OR auth.billing_context_tuple_digest IS DISTINCT FROM consent.tuple_digest
            OR auth.billing_context_expected_row_version IS DISTINCT FROM consent.expected_row_version
            OR auth.billing_context_invoice_expires_at IS DISTINCT FROM invoice.expires_at
            OR auth.billing_context_authorization_request_id IS DISTINCT FROM NEW.authorization_request_id
            OR auth.billing_context_expected_authorization_version <> 0
            OR fence.request_id IS DISTINCT FROM NEW.request_id
            OR fence.account_uuid IS DISTINCT FROM consent.account_uuid
            OR fence.tuple_digest IS DISTINCT FROM consent.tuple_digest
            OR fence.expected_row_version IS DISTINCT FROM consent.expected_row_version
            OR fence.invoice_expires_at IS DISTINCT FROM invoice.expires_at THEN
            RAISE EXCEPTION 'First-invoice winner must bind exact consent to the original operation fence'
                USING ERRCODE = '23514';
        END IF;
        IF NEW.authorization_request_id = NEW.request_id THEN
            IF auth.billing_context_authorization_purpose <> 'INITIAL_CONFIRMATION'
                OR fence.reauthentication_evidence_id IS DISTINCT FROM auth.evidence_id
                OR fence.binding_digest IS DISTINCT FROM auth.billing_context_digest THEN
                RAISE EXCEPTION 'Original confirmation must win only with its retained opening proof'
                    USING ERRCODE = '23514';
            END IF;
        ELSIF auth.billing_context_authorization_purpose <> 'PRE_ROW_RENEWAL' THEN
            RAISE EXCEPTION 'Distinct first authorization must be an explicit pre-row renewal'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        IF NEW.authorization_request_id = NEW.request_id
            OR auth.billing_context_authorization_purpose <> 'FOLLOWUP_RENEWAL'
            OR auth.billing_context_original_request_id IS DISTINCT FROM NEW.request_id
            OR auth.billing_context_expected_authorization_version <> NEW.authorization_version - 1
            OR auth.billing_context_subscription_id IS DISTINCT FROM NEW.subscription_id
            OR auth.billing_context_tuple_digest IS DISTINCT FROM consent.tuple_digest
            OR auth.billing_context_expected_row_version IS DISTINCT FROM consent.expected_row_version
            OR auth.billing_context_invoice_expires_at IS DISTINCT FROM invoice.expires_at
            OR auth.billing_context_authorization_request_id IS DISTINCT FROM NEW.authorization_request_id THEN
            RAISE EXCEPTION 'Follow-up first-invoice authorization requires exact retained operation binding'
                USING ERRCODE = '23514';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM subscription_first_invoice_operation_fences f
            WHERE f.subscription_id = NEW.subscription_id AND f.request_id = NEW.request_id
                AND f.account_uuid = consent.account_uuid AND f.tuple_digest = consent.tuple_digest
                AND f.expected_row_version = consent.expected_row_version
                AND f.invoice_expires_at = invoice.expires_at) THEN
            RAISE EXCEPTION 'Follow-up authorization differs from its retained operation fence'
                USING ERRCODE = '23514';
        END IF;
    END IF;
    NEW.created_transaction_id := txid_current();
    RETURN NEW;
END;
$$;
-- [jooq ignore stop]

-- Exact terminal provider observations for unpaid first-invoice settlement.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_unpaid_subscription_is_terminal(
    observation subscription_lifecycle_observations,
    invoice subscription_first_invoices
) RETURNS BOOLEAN LANGUAGE plpgsql STABLE AS $$
DECLARE evidence JSONB;
BEGIN
    IF observation.raw_status = 'canceled' THEN
        RETURN TRUE;
    END IF;
    IF observation.raw_status IS DISTINCT FROM 'incomplete_expired'
        OR observation.read_started_at < invoice.expires_at THEN
        RETURN FALSE;
    END IF;

    evidence := convert_from(observation.payload, 'UTF8')::jsonb;
    RETURN COALESCE(
        evidence->>'schemaVersion' = 'account-hosting-provider-observation/v1'
        AND evidence->>'kind' = 'SDK_OBSERVED'
        AND evidence->>'providerStatus' = 'incomplete_expired'
        AND evidence->>'providerSubscriptionId' = invoice.provider_subscription_id
        AND evidence->>'providerCustomerId' = invoice.provider_customer_id
        AND evidence->>'providerPaymentMethodId' = invoice.provider_payment_method_id
        AND evidence->'livemode' = to_jsonb(invoice.livemode)
        AND (evidence->>'readStartedAt')::timestamptz = observation.read_started_at
        AND (evidence->>'observedAt')::timestamptz = observation.observed_at,
        FALSE);
END;
$$;
-- [jooq ignore stop]

-- Refuse upgrade rather than infer payment, rewrite receipts or demote retained positives.
-- Account V1047 belongs to the downstream control-ui replay-failure budget migration.
-- [jooq ignore start]
SET LOCAL statement_timeout = '5s';
DO $$
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Retained hosting qualification requires READ COMMITTED migration isolation'
            USING ERRCODE = '23514';
    END IF;
END;
$$;
-- The initial lock serializes the inspection and trigger installation against writers.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM subscription s
        WHERE s.superseded_at IS NULL AND s.status IN ('trialing', 'active', 'past_due', 'grace')
            AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_completions c
                WHERE c.subscription_id = s.subscription_id)
    ) THEN
        RAISE EXCEPTION 'Retained positive hosting subscriptions require evidence-preserving resolution before upgrade'
            USING ERRCODE = '23514';
    END IF;
END;
$$;
CREATE FUNCTION account_hosting_positive_completion_consistency() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- Inspect the final current row, not an intermediate transition's NEW image. Completion
    -- may follow the positive update in the same owner transaction; existing exact-proof
    -- and immutable-completion guards remain authoritative and unchanged.
    IF EXISTS (
        SELECT 1 FROM subscription s
        WHERE s.subscription_id = NEW.subscription_id AND s.superseded_at IS NULL
            AND s.status IN ('trialing', 'active', 'past_due', 'grace')
            AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_completions c
                WHERE c.subscription_id = s.subscription_id)
    ) THEN
        RAISE EXCEPTION 'Current positive hosting subscription requires exact first-invoice completion'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER account_hosting_positive_completion_consistency
    AFTER INSERT OR UPDATE ON subscription
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_hosting_positive_completion_consistency();
-- [jooq ignore stop]

-- [jooq ignore start]
ALTER TABLE subscription_provisioning_work DROP CONSTRAINT subscription_provisioning_work_phase_check;
ALTER TABLE subscription_provisioning_work ADD CONSTRAINT subscription_provisioning_work_phase_check
    CHECK (phase IN ('RECONCILING','CLAIMED','AWAITING_PAYMENT','CONFIRMED','CANCELED','BILLING_RECONCILIATION_TERMINAL_FAILURE'));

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
        IF OLD.phase IN ('CONFIRMED','CANCELED','BILLING_RECONCILIATION_TERMINAL_FAILURE')
            OR (OLD.phase = 'AWAITING_PAYMENT' AND NEW.phase NOT IN ('CONFIRMED','CANCELED'))
            OR (NEW.phase = 'CANCELED' AND OLD.phase <> 'AWAITING_PAYMENT')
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

-- The terminal-resolution journal enforces the atomic audited receipt and reservation release.
-- These deferred guards also bind that resolution to the exact retained paid checkout.
CREATE FUNCTION account_first_invoice_has_audited_paid_cancellation(
        paid_subscription_id UUID, checkout_request_id UUID) RETURNS BOOLEAN
LANGUAGE SQL STABLE STRICT AS $$
    SELECT EXISTS (
        SELECT 1
        FROM subscription_first_invoices invoice
        JOIN subscription s ON s.subscription_id = invoice.subscription_id
        JOIN subscription_lifecycle_terminal_resolutions resolution
            ON resolution.resolution_request_id = s.current_receipt_request_id
            AND resolution.subscription_id = s.subscription_id
        JOIN subscription_lifecycle_operations failed ON failed.request_id = resolution.failed_request_id
        JOIN subscription_first_invoice_confirmations confirmation
            ON confirmation.lifecycle_request_id = failed.request_id
            AND confirmation.subscription_id = failed.subscription_id
            AND confirmation.expected_row_version = failed.expected_row_version
        JOIN subscription_first_invoice_success_evidence success
            ON (success.request_id, success.subscription_id, success.tuple_digest) =
                (confirmation.request_id, confirmation.subscription_id, confirmation.tuple_digest)
        JOIN subscription_provisioning_work work ON work.subscription_id = s.subscription_id
            AND work.request_id = invoice.creation_request_id AND work.phase = 'CANCELED'
        WHERE invoice.subscription_id = paid_subscription_id
            AND invoice.creation_request_id = checkout_request_id
            AND s.status = 'canceled'
            AND resolution.creation_request_id = invoice.creation_request_id
            AND resolution.tenant_id = invoice.tenant_id
            AND resolution.state = 'COMMITTED'
            AND resolution.created_transaction_id = txid_current()
            AND failed.creation_request_id = invoice.creation_request_id
            AND failed.provider_subscription_id = invoice.provider_subscription_id
            AND failed.provisioning_attempt_id IS NULL
            AND failed.state = 'BILLING_RECONCILIATION_TERMINAL_FAILURE'
            AND confirmation.tuple_digest = invoice.tuple_digest
    );
$$;

CREATE OR REPLACE FUNCTION account_subscription_provisioning_consistency() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    work subscription_provisioning_work%ROWTYPE;
    attempt subscription_provisioning_attempts%ROWTYPE;
    current_row subscription%ROWTYPE;
    notice subscription_provisioning_operator_outbox%ROWTYPE;
BEGIN
    SELECT * INTO STRICT work FROM subscription_provisioning_work WHERE request_id = NEW.request_id;
    SELECT * INTO STRICT current_row FROM subscription WHERE subscription_id = work.subscription_id;
    IF work.last_attempt_id IS NOT NULL THEN
        SELECT * INTO STRICT attempt FROM subscription_provisioning_attempts WHERE attempt_id = work.last_attempt_id;
        IF (attempt.request_id, attempt.subscription_id, attempt.attempt_number, attempt.claimed_row_version, attempt.expires_at)
                IS DISTINCT FROM (work.request_id, work.subscription_id, work.attempt_count, work.subscription_row_version, work.lease_expires_at)
            OR attempt.expires_at > work.deadline_at
            OR (work.phase NOT IN ('CONFIRMED','CANCELED')
                AND (current_row.status <> 'provisioning' OR current_row.row_version < attempt.claimed_row_version
                    OR current_row.superseded_at IS NOT NULL)) THEN
            RAISE EXCEPTION 'Provisioning attempt lacks its exact current CAS' USING ERRCODE = '23514';
        END IF;
    END IF;
    IF work.phase = 'BILLING_RECONCILIATION_TERMINAL_FAILURE' THEN
        SELECT * INTO STRICT notice FROM subscription_provisioning_operator_outbox WHERE request_id = work.request_id;
        IF (notice.subscription_id, notice.reason, notice.recorded_at)
                IS DISTINCT FROM (work.subscription_id, work.failure_reason, work.terminal_at) THEN
            RAISE EXCEPTION 'Provisioning failure lacks its exact operator work item' USING ERRCODE = '23514';
        END IF;
    ELSIF EXISTS (SELECT 1 FROM subscription_provisioning_operator_outbox WHERE request_id = work.request_id) THEN
        RAISE EXCEPTION 'Operator resolution work requires terminal reconciliation failure' USING ERRCODE = '23514';
    END IF;
    IF work.phase = 'CANCELED'
        AND NOT account_first_invoice_has_audited_paid_cancellation(work.subscription_id, work.request_id)
        AND (
        work.last_attempt_id IS NULL
        OR current_row.status <> 'canceled'
        OR NOT EXISTS (
            SELECT 1 FROM subscription_first_invoices invoice
            JOIN subscription_lifecycle_receipts receipt USING (subscription_id)
            JOIN subscription_lifecycle_operations operation USING (request_id, subscription_id)
            JOIN subscription_lifecycle_observations observation
                ON (observation.request_id, observation.attempt_id, observation.evidence_digest)
                    = (receipt.request_id, receipt.attempt_id, receipt.observation_digest)
            JOIN subscription_provider_terminal_resolutions terminal
                ON terminal.subscription_id = invoice.subscription_id
            JOIN subscription_instrument_reservations reservation
                ON reservation.subscription_id = invoice.subscription_id
            WHERE invoice.subscription_id = work.subscription_id
                AND invoice.creation_request_id = work.request_id
                AND (operation.creation_request_id, operation.provider_subscription_id)
                    = (invoice.creation_request_id, invoice.provider_subscription_id)
                AND operation.request_id = current_row.current_receipt_request_id
                AND operation.state = 'COMMITTED' AND operation.provisioning_attempt_id IS NULL
                AND convert_from(operation.request_payload, 'UTF8')::jsonb->>'schemaVersion'
                    = 'account-hosting-unpaid-first-invoice-cancellation/v1'
                AND receipt.status = 'canceled'
                AND receipt.subscription_row_version = current_row.row_version
                AND receipt.provider_subscription_id = current_row.provider_subscription_id
                AND receipt.committed_transaction_id = txid_current()
                AND account_first_invoice_unpaid_subscription_is_terminal(observation, invoice)
                AND terminal.resolution_id = current_row.terminal_resolution_id
                AND terminal.outcome = 'CANCELED'
                AND terminal.evidence_digest = observation.evidence_digest
                AND reservation.request_id = work.request_id
                AND reservation.terminal_resolution_id = terminal.resolution_id
                AND reservation.released_at IS NOT NULL
                AND (
                    (
                        NOT EXISTS (SELECT 1 FROM subscription_first_invoice_command_claims claim
                            WHERE claim.subscription_id = work.subscription_id)
                        AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_success_evidence success
                            WHERE success.subscription_id = work.subscription_id)
                        AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_no_send_cancellations release
                            WHERE release.invoice_id = invoice.invoice_id)
                    )
                    OR
                    (
                        EXISTS (SELECT 1 FROM subscription_first_invoice_command_claims claim
                            WHERE claim.subscription_id = work.subscription_id)
                        AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_success_evidence success
                            WHERE success.subscription_id = work.subscription_id)
                        AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_completions completion
                            WHERE completion.subscription_id = work.subscription_id)
                        AND EXISTS (
                            SELECT 1
                            FROM subscription_first_invoice_no_send_cancellations release
                            JOIN subscription_first_invoice_command_claims claim
                                ON claim.request_id = release.confirmation_request_id
                                AND claim.subscription_id = invoice.subscription_id
                            JOIN subscription_first_invoice_expired_before_post marker
                                ON marker.request_id = claim.request_id
                            JOIN subscription_first_invoice_authorizations auth
                                ON (auth.authorization_request_id, auth.request_id, auth.subscription_id)
                                    = (claim.authorization_request_id, claim.request_id, claim.subscription_id)
                            JOIN subscription_lifecycle_attempts cancellation_attempt
                                ON (cancellation_attempt.request_id, cancellation_attempt.attempt_id)
                                    = (operation.request_id, observation.attempt_id)
                            WHERE release.cancellation_request_id = operation.request_id
                                AND release.confirmation_request_id = claim.request_id
                                AND release.invoice_id = invoice.invoice_id
                                AND release.payment_intent_id = invoice.payment_intent_id
                                AND release.created_transaction_id = receipt.committed_transaction_id
                                AND release.created_transaction_id = txid_current()
                                AND release.read_started_at >= observation.observed_at
                                AND release.read_started_at >= cancellation_attempt.started_at
                                AND release.observed_at >= release.read_started_at
                                AND release.observed_at <= operation.created_at
                                AND release.observed_at < cancellation_attempt.expires_at
                                AND operation.created_at < cancellation_attempt.expires_at
                                AND operation.created_at - release.read_started_at
                                    < operation.observation_age_millis * INTERVAL '1 millisecond'
                                AND claim.created_transaction_id <> marker.created_transaction_id
                                AND marker.created_transaction_id <> release.created_transaction_id
                                AND (marker.transport_budget_exhausted OR marker.observed_at >= auth.valid_until)
                                AND release.read_started_at >= GREATEST(marker.observed_at, auth.valid_until)
                        )
                    )
                )
        )) THEN
        RAISE EXCEPTION 'Canceled first-invoice provisioning requires exact terminal release and, for a claimed command, its committed no-send witness' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

-- Normal signed fulfillment already has a durable command claim which excludes this cancellation.
-- Serialize an unclaimed signed success on the same subscription row so it cannot race release.
CREATE FUNCTION account_unclaimed_first_invoice_success_cancellation_fence() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE current_status VARCHAR;
BEGIN
    SELECT status INTO STRICT current_status FROM subscription
        WHERE subscription_id = NEW.subscription_id FOR UPDATE;
    IF current_status = 'canceled' AND EXISTS (
        SELECT 1 FROM subscription_provisioning_work
        WHERE subscription_id = NEW.subscription_id AND phase = 'CANCELED') THEN
        RAISE EXCEPTION 'First-invoice success conflicts with retained terminal cancellation' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER first_invoice_unclaimed_success_cancellation_fence BEFORE INSERT ON subscription_first_invoice_success_evidence
    FOR EACH ROW EXECUTE FUNCTION account_unclaimed_first_invoice_success_cancellation_fence();
-- [jooq ignore stop]

-- A signed success arriving after the guarded unclaimed cancellation is retained as a conflict.
-- It does not reopen fulfillment, change the canceled subscription, or authorize compensation.
CREATE TABLE subscription_first_invoice_late_paid_conflicts (
    subscription_id UUID PRIMARY KEY REFERENCES subscription(subscription_id) ON DELETE RESTRICT,
    request_id UUID NOT NULL UNIQUE,
    lifecycle_request_id UUID NOT NULL UNIQUE,
    creation_request_id UUID NOT NULL,
    tuple_digest VARCHAR(71) NOT NULL CHECK (tuple_digest ~ '^sha256:[0-9a-f]{64}$'),
    invoice_id VARCHAR(255) NOT NULL,
    payment_intent_id VARCHAR(255) NOT NULL,
    provider_event_id VARCHAR(255) NOT NULL UNIQUE
        REFERENCES stripe_event_inbox(provider_event_id) ON DELETE RESTRICT,
    event_payload_digest VARCHAR(71) NOT NULL
        CHECK (event_payload_digest ~ '^sha256:[0-9a-f]{64}$'),
    provider_subscription_id VARCHAR(255) NOT NULL,
    provider_customer_id VARCHAR(255) NOT NULL,
    provider_payment_method_id VARCHAR(255) NOT NULL,
    provider_price_id VARCHAR(255) NOT NULL,
    provider_quantity BIGINT NOT NULL CHECK (provider_quantity > 0),
    amount BIGINT NOT NULL CHECK (amount > 0),
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[a-z]{3}$'),
    livemode BOOLEAN NOT NULL,
    observed_status VARCHAR(32) NOT NULL CHECK (observed_status = 'succeeded'),
    observation_read_started_at TIMESTAMPTZ NOT NULL,
    observation_observed_at TIMESTAMPTZ NOT NULL,
    observation_expires_at TIMESTAMPTZ NOT NULL,
    cancellation_request_id UUID NOT NULL UNIQUE,
    cancellation_receipt_digest VARCHAR(71) NOT NULL
        CHECK (cancellation_receipt_digest ~ '^sha256:[0-9a-f]{64}$'),
    cancellation_row_version BIGINT NOT NULL CHECK (cancellation_row_version > 0),
    cancellation_committed_transaction_id BIGINT NOT NULL CHECK (cancellation_committed_transaction_id > 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    created_transaction_id BIGINT NOT NULL DEFAULT txid_current(),
    CHECK (observation_observed_at >= observation_read_started_at),
    CHECK (observation_expires_at > observation_read_started_at),
    FOREIGN KEY (request_id, subscription_id, tuple_digest)
        REFERENCES subscription_first_invoice_confirmations(request_id, subscription_id, tuple_digest) ON DELETE RESTRICT,
    FOREIGN KEY (lifecycle_request_id)
        REFERENCES subscription_first_invoice_confirmations(lifecycle_request_id) ON DELETE RESTRICT,
    FOREIGN KEY (subscription_id, tuple_digest)
        REFERENCES subscription_first_invoices(subscription_id, tuple_digest) ON DELETE RESTRICT,
    FOREIGN KEY (invoice_id) REFERENCES subscription_first_invoices(invoice_id) ON DELETE RESTRICT,
    FOREIGN KEY (payment_intent_id) REFERENCES subscription_first_invoices(payment_intent_id) ON DELETE RESTRICT,
    FOREIGN KEY (cancellation_request_id) REFERENCES subscription_lifecycle_operations(request_id) ON DELETE RESTRICT,
    FOREIGN KEY (cancellation_request_id, subscription_id)
        REFERENCES subscription_lifecycle_receipts(request_id, subscription_id) ON DELETE RESTRICT
);

-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_late_paid_conflict_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    current_row subscription%ROWTYPE;
    first_invoice subscription_first_invoices%ROWTYPE;
    confirmation subscription_first_invoice_confirmations%ROWTYPE;
    inbox stripe_event_inbox%ROWTYPE;
    cancellation subscription_lifecycle_operations%ROWTYPE;
    receipt subscription_lifecycle_receipts%ROWTYPE;
    provisioning subscription_provisioning_work%ROWTYPE;
    paid_payload JSONB;
    cancellation_payload JSONB;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Late first-invoice payment conflicts are retained' USING ERRCODE = '23514';
    ELSIF TG_OP = 'INSERT' THEN
        -- The intake trigger takes this same row lock before retaining a signed success. A success
        -- committed before cancellation blocks release; one committed after release reaches here.
        SELECT * INTO STRICT current_row FROM subscription WHERE subscription_id = NEW.subscription_id FOR UPDATE;
        SELECT * INTO STRICT first_invoice FROM subscription_first_invoices WHERE subscription_id = NEW.subscription_id;
        SELECT * INTO STRICT confirmation FROM subscription_first_invoice_confirmations
            WHERE request_id = NEW.request_id AND subscription_id = NEW.subscription_id;
        SELECT * INTO STRICT inbox FROM stripe_event_inbox WHERE provider_event_id = NEW.provider_event_id;

        paid_payload := account_stripe_event_evidence(inbox)::jsonb;
        IF current_row.status <> 'canceled'
            OR current_row.current_receipt_request_id IS NULL
            OR current_row.lifecycle_inflight_request_id IS NOT NULL
            OR current_row.provider_subscription_id IS DISTINCT FROM first_invoice.provider_subscription_id
            OR (current_row.superseded_at IS NULL AND current_row.row_version <> NEW.cancellation_row_version)
            OR (first_invoice.creation_request_id, first_invoice.tuple_digest, first_invoice.invoice_id,
                first_invoice.payment_intent_id, first_invoice.provider_subscription_id,
                first_invoice.provider_customer_id, first_invoice.provider_payment_method_id,
                first_invoice.provider_price_id, first_invoice.provider_quantity,
                first_invoice.amount, first_invoice.currency, first_invoice.livemode)
                IS DISTINCT FROM (NEW.creation_request_id, NEW.tuple_digest, NEW.invoice_id,
                    NEW.payment_intent_id, NEW.provider_subscription_id, NEW.provider_customer_id,
                    NEW.provider_payment_method_id, NEW.provider_price_id, NEW.provider_quantity,
                    NEW.amount, NEW.currency, NEW.livemode)
            OR (confirmation.lifecycle_request_id, confirmation.tuple_digest, confirmation.account_uuid)
                IS DISTINCT FROM (NEW.lifecycle_request_id, NEW.tuple_digest, first_invoice.account_uuid)
            OR inbox.event_type <> 'payment_intent.succeeded'
            OR inbox.payload_sha256 <> NEW.event_payload_digest
            OR inbox.livemode <> NEW.livemode
            OR inbox.provider_event_id IS DISTINCT FROM paid_payload->>'id'
            OR inbox.event_type IS DISTINCT FROM paid_payload->>'type'
            OR paid_payload->>'livemode' IS DISTINCT FROM NEW.livemode::TEXT
            OR paid_payload->'data'->'object'->>'object' IS DISTINCT FROM 'payment_intent'
            OR paid_payload->'data'->'object'->>'status' IS DISTINCT FROM 'succeeded'
            OR paid_payload->'data'->'object'->>'id' IS DISTINCT FROM NEW.payment_intent_id
            OR paid_payload->'data'->'object'->>'customer' IS DISTINCT FROM NEW.provider_customer_id
            OR paid_payload->'data'->'object'->>'payment_method' IS DISTINCT FROM NEW.provider_payment_method_id
            OR paid_payload->'data'->'object'->>'amount' IS DISTINCT FROM NEW.amount::TEXT
            OR paid_payload->'data'->'object'->>'amount_received' IS DISTINCT FROM NEW.amount::TEXT
            OR paid_payload->'data'->'object'->>'currency' IS DISTINCT FROM NEW.currency
            OR paid_payload->'data'->'object'->>'livemode' IS DISTINCT FROM NEW.livemode::TEXT
            OR inbox.provider_created_at_epoch_seconds <= floor(EXTRACT(EPOCH FROM confirmation.consented_at))
            OR NEW.observed_status <> 'succeeded'
            OR NEW.observation_read_started_at < inbox.received_at
            OR NEW.observation_observed_at < NEW.observation_read_started_at
            OR NEW.observation_observed_at - NEW.observation_read_started_at >= INTERVAL '20 seconds'
            OR NEW.observation_expires_at IS DISTINCT FROM NEW.observation_read_started_at + INTERVAL '20 seconds'
            OR NEW.observation_observed_at >= NEW.observation_expires_at
            OR NOT EXISTS (
                SELECT 1
                FROM subscription_provisioning_work work
                JOIN subscription_lifecycle_operations canceled_operation
                    ON canceled_operation.request_id = current_row.current_receipt_request_id
                    AND canceled_operation.subscription_id = current_row.subscription_id
                JOIN subscription_lifecycle_receipts canceled_receipt
                    ON canceled_receipt.request_id = canceled_operation.request_id
                    AND canceled_receipt.subscription_id = canceled_operation.subscription_id
                JOIN subscription_lifecycle_observations cancellation_observation
                    ON (cancellation_observation.request_id, cancellation_observation.attempt_id,
                        cancellation_observation.evidence_digest)
                        = (canceled_receipt.request_id, canceled_receipt.attempt_id,
                            canceled_receipt.observation_digest)
                JOIN subscription_provider_terminal_resolutions terminal
                    ON terminal.resolution_id = current_row.terminal_resolution_id
                    AND terminal.subscription_id = current_row.subscription_id
                JOIN subscription_instrument_reservations reservation
                    ON reservation.subscription_id = current_row.subscription_id
                WHERE work.request_id = first_invoice.creation_request_id
                    AND work.subscription_id = current_row.subscription_id
                    AND work.phase = 'CANCELED'
                    AND work.last_attempt_id IS NOT NULL
                    AND canceled_operation.state = 'COMMITTED'
                    AND canceled_operation.creation_request_id = first_invoice.creation_request_id
                    AND canceled_operation.tenant_id = first_invoice.tenant_id
                    AND canceled_operation.provider_subscription_id = first_invoice.provider_subscription_id
                    AND canceled_operation.provisioning_attempt_id IS NULL
                    AND canceled_operation.request_id = NEW.cancellation_request_id
                    AND canceled_operation.request_digest = canceled_receipt.request_digest
                    AND canceled_operation.request_digest = 'sha256:' || encode(sha256(canceled_operation.request_payload), 'hex')
                    AND canceled_receipt.status = 'canceled'
                    AND canceled_receipt.receipt_digest = NEW.cancellation_receipt_digest
                    AND canceled_receipt.subscription_row_version = NEW.cancellation_row_version
                    AND canceled_receipt.committed_transaction_id = NEW.cancellation_committed_transaction_id
                    AND canceled_receipt.committed_transaction_id <> txid_current()
                    AND canceled_receipt.provider_subscription_id = first_invoice.provider_subscription_id
                    AND canceled_receipt.plan_quote_digest = first_invoice.quote_digest
                    AND account_first_invoice_unpaid_subscription_is_terminal(cancellation_observation, first_invoice)
                    AND terminal.request_id = first_invoice.creation_request_id
                    AND terminal.outcome = 'CANCELED'
                    AND terminal.provider_subscription_id = first_invoice.provider_subscription_id
                    AND terminal.evidence_digest = cancellation_observation.evidence_digest
                    AND reservation.request_id = first_invoice.creation_request_id
                    AND reservation.terminal_resolution_id = terminal.resolution_id
                    AND reservation.released_at IS NOT NULL
                    AND convert_from(canceled_operation.request_payload, 'UTF8')::jsonb->>'schemaVersion'
                        = 'account-hosting-unpaid-first-invoice-cancellation/v1'
                    AND convert_from(canceled_operation.request_payload, 'UTF8')::jsonb->>'requestId'
                        = canceled_operation.request_id::TEXT
                    AND convert_from(canceled_operation.request_payload, 'UTF8')::jsonb->>'creationRequestId'
                        = first_invoice.creation_request_id::TEXT
                    AND convert_from(canceled_operation.request_payload, 'UTF8')::jsonb->>'expectedRowVersion'
                        = canceled_operation.expected_row_version::TEXT
                    AND convert_from(canceled_operation.request_payload, 'UTF8')::jsonb->>'providerSubscriptionId'
                        = first_invoice.provider_subscription_id
                    AND convert_from(canceled_operation.request_payload, 'UTF8')::jsonb->>'provisioningAttemptId' = ''
                    AND (current_row.superseded_at IS NOT NULL
                        OR canceled_receipt.subscription_row_version = current_row.row_version)
                    AND (
                        NOT EXISTS (SELECT 1 FROM subscription_first_invoice_command_claims claim
                            WHERE claim.subscription_id = current_row.subscription_id)
                        OR EXISTS (
                            SELECT 1
                            FROM subscription_first_invoice_no_send_cancellations release
                            JOIN subscription_first_invoice_command_claims claim
                                ON claim.request_id = release.confirmation_request_id
                                    AND claim.subscription_id = current_row.subscription_id
                            JOIN subscription_first_invoice_expired_before_post marker
                                ON marker.request_id = claim.request_id
                            JOIN subscription_first_invoice_authorizations auth
                                ON (auth.authorization_request_id, auth.request_id,
                                    auth.subscription_id)
                                    = (claim.authorization_request_id, claim.request_id, claim.subscription_id)
                            JOIN subscription_lifecycle_operations witness_operation
                                ON witness_operation.request_id = release.cancellation_request_id
                                    AND witness_operation.subscription_id = current_row.subscription_id
                            JOIN subscription_lifecycle_receipts witness_receipt
                                ON witness_receipt.request_id = witness_operation.request_id
                                    AND witness_receipt.subscription_id = witness_operation.subscription_id
                            JOIN subscription_lifecycle_observations witness_observation
                                ON (witness_observation.request_id, witness_observation.attempt_id,
                                    witness_observation.evidence_digest)
                                    = (witness_receipt.request_id, witness_receipt.attempt_id,
                                        witness_receipt.observation_digest)
                            JOIN subscription_lifecycle_attempts witness_attempt
                                ON (witness_attempt.request_id, witness_attempt.attempt_id)
                                    = (witness_operation.request_id, witness_observation.attempt_id)
                            WHERE release.cancellation_request_id = NEW.cancellation_request_id
                                AND release.confirmation_request_id = NEW.request_id
                                AND release.invoice_id = first_invoice.invoice_id
                                AND release.payment_intent_id = first_invoice.payment_intent_id
                                AND release.created_transaction_id = NEW.cancellation_committed_transaction_id
                                AND release.created_transaction_id = witness_receipt.committed_transaction_id
                                AND release.read_started_at >= witness_observation.observed_at
                                AND release.read_started_at >= witness_attempt.started_at
                                AND release.observed_at >= release.read_started_at
                                AND release.observed_at <= witness_operation.created_at
                                AND release.observed_at < witness_attempt.expires_at
                                AND witness_operation.created_at < witness_attempt.expires_at
                                AND witness_operation.created_at - release.read_started_at
                                    < witness_operation.observation_age_millis * INTERVAL '1 millisecond'
                                AND marker.created_transaction_id <> release.created_transaction_id
                                AND (marker.transport_budget_exhausted OR marker.observed_at >= auth.valid_until)
                                AND release.read_started_at >= GREATEST(marker.observed_at, auth.valid_until)
                                AND claim.created_transaction_id <> marker.created_transaction_id
                                AND witness_operation.state = 'COMMITTED'
                                AND witness_receipt.status = 'canceled'
                                AND account_first_invoice_unpaid_subscription_is_terminal(witness_observation, first_invoice)
                        )
                    )
            )
            OR EXISTS (SELECT 1 FROM subscription_lifecycle_operator_outbox
                WHERE request_id = current_row.current_receipt_request_id)
            OR EXISTS (SELECT 1 FROM subscription_provisioning_operator_outbox
                WHERE request_id = first_invoice.creation_request_id)
            OR EXISTS (SELECT 1 FROM subscription_first_invoice_success_evidence
                WHERE subscription_id = NEW.subscription_id)
            OR EXISTS (SELECT 1 FROM subscription_first_invoice_completions
                WHERE subscription_id = NEW.subscription_id) THEN
            RAISE EXCEPTION 'Late first-invoice payment requires its exact verified success and committed unpaid cancellation' USING ERRCODE = '23514';
        END IF;
        cancellation_payload := convert_from((SELECT request_payload FROM subscription_lifecycle_operations
            WHERE request_id = NEW.cancellation_request_id), 'UTF8')::jsonb;
        IF NEW.cancellation_request_id IS DISTINCT FROM current_row.current_receipt_request_id
            OR NEW.cancellation_committed_transaction_id = txid_current()
            OR cancellation_payload->>'schemaVersion' IS DISTINCT FROM 'account-hosting-unpaid-first-invoice-cancellation/v1' THEN
            RAISE EXCEPTION 'Late first-invoice payment must retain the current committed unpaid cancellation' USING ERRCODE = '23514';
        END IF;
        IF clock_timestamp() >= NEW.observation_expires_at THEN
            RAISE EXCEPTION 'Late first-invoice payment observation expired before conflict insertion'
                USING ERRCODE = '23514';
        END IF;
        NEW.created_transaction_id := txid_current();
        RETURN NEW;
    ELSE
        RAISE EXCEPTION 'Late first-invoice payment conflicts are immutable' USING ERRCODE = '23514';
    END IF;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_conflict_guard
    BEFORE INSERT OR UPDATE OR DELETE ON subscription_first_invoice_late_paid_conflicts
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_conflict_guard();
CREATE FUNCTION account_first_invoice_late_paid_conflict_no_truncate() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Late first-invoice payment conflicts are retained' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER account_first_invoice_late_paid_conflict_no_truncate
    BEFORE TRUNCATE ON subscription_first_invoice_late_paid_conflicts
    FOR EACH STATEMENT EXECUTE FUNCTION account_first_invoice_late_paid_conflict_no_truncate();
-- [jooq ignore stop]

CREATE TABLE subscription_first_invoice_expired_before_post (
    request_id UUID PRIMARY KEY REFERENCES subscription_first_invoice_command_claims(request_id) ON DELETE RESTRICT,
    observed_at TIMESTAMPTZ NOT NULL,
    created_transaction_id BIGINT NOT NULL DEFAULT txid_current() CHECK (created_transaction_id > 0),
    original_creation_proven BOOLEAN NOT NULL DEFAULT FALSE,
    transport_budget_exhausted BOOLEAN NOT NULL DEFAULT FALSE
);

-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_expired_before_post_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    claim_transaction BIGINT;
    claim_time TIMESTAMPTZ;
    transport_budget BIGINT;
    authorization_expiry TIMESTAMPTZ;
BEGIN
    SELECT c.created_transaction_id, c.claimed_at, c.transport_budget_millis, a.valid_until
        INTO STRICT claim_transaction, claim_time, transport_budget, authorization_expiry
    FROM subscription_first_invoice_command_claims c
    JOIN subscription_first_invoice_authorizations a USING (authorization_request_id, request_id, subscription_id)
    JOIN subscription s ON s.subscription_id = c.subscription_id
    WHERE c.request_id = NEW.request_id FOR UPDATE OF s;
    IF claim_transaction = txid_current()
        OR (NOT NEW.transport_budget_exhausted AND NEW.observed_at < authorization_expiry) THEN
        RAISE EXCEPTION 'First-invoice no-send evidence requires an independently committed claim and expired authorization'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.transport_budget_exhausted
        AND (transport_budget IS NULL
            OR NEW.observed_at < claim_time
            OR NEW.observed_at >= authorization_expiry
            OR authorization_expiry - NEW.observed_at > transport_budget * INTERVAL '1 millisecond') THEN
        RAISE EXCEPTION 'First-invoice no-send evidence does not match the retained transport budget'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.observed_at > clock_timestamp() THEN
        RAISE EXCEPTION 'First-invoice no-send observation is later than the database clock'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_no_send_observation_future';
    END IF;
    NEW.created_transaction_id := txid_current();
    NEW.original_creation_proven := TRUE;
    RETURN NEW;
END;
$$;
CREATE TRIGGER first_invoice_expired_before_post_insert BEFORE INSERT ON subscription_first_invoice_expired_before_post
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_expired_before_post_guard();
CREATE TRIGGER first_invoice_expired_before_post_immutable BEFORE UPDATE OR DELETE ON subscription_first_invoice_expired_before_post
    FOR EACH ROW EXECUTE FUNCTION account_subscription_no_mutation();
CREATE TRIGGER first_invoice_expired_before_post_no_truncate BEFORE TRUNCATE ON subscription_first_invoice_expired_before_post
    FOR EACH STATEMENT EXECUTE FUNCTION account_subscription_no_mutation();
-- [jooq ignore stop]

-- Preserve exact consent identity and the original upper authorization deadline.

-- A claimed confirmation may be canceled only when its winning invocation retained an
-- independently committed expiry-before-post marker and an exact later terminal Stripe read.

CREATE TABLE subscription_first_invoice_no_send_cancellations (
    cancellation_request_id UUID PRIMARY KEY
        REFERENCES subscription_lifecycle_operations(request_id) ON DELETE RESTRICT,
    confirmation_request_id UUID NOT NULL UNIQUE
        REFERENCES subscription_first_invoice_expired_before_post(request_id) ON DELETE RESTRICT,
    invoice_id VARCHAR(255) NOT NULL UNIQUE
        REFERENCES subscription_first_invoices(invoice_id) ON DELETE RESTRICT,
    payment_intent_id VARCHAR(255) NOT NULL UNIQUE
        REFERENCES subscription_first_invoices(payment_intent_id) ON DELETE RESTRICT,
    read_started_at TIMESTAMPTZ NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    created_transaction_id BIGINT NOT NULL DEFAULT txid_current() CHECK (created_transaction_id > 0),
    CHECK (cancellation_request_id <> confirmation_request_id),
    CHECK (observed_at >= read_started_at),
    FOREIGN KEY (cancellation_request_id)
        REFERENCES subscription_lifecycle_receipts(request_id) DEFERRABLE INITIALLY DEFERRED
);

-- The only inbox rows which block cancellation are an exact signed success for the retained
-- first intent, mode, customer, method, amount, currency and original consent.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_signed_success_retained(intent_id TEXT, provider_livemode BOOLEAN)
RETURNS BOOLEAN LANGUAGE plpgsql VOLATILE AS $$
DECLARE success_retained BOOLEAN;
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Unpaid first-invoice cancellation requires READ COMMITTED isolation' USING ERRCODE = '23514';
    END IF;
    PERFORM account_lock_first_invoice_intent(intent_id, provider_livemode);

    -- Execute the evidence read in a separate statement so it sees an intake commit that
    -- released the lock. A STABLE function would keep the caller's pre-wait snapshot.
    WITH candidates AS MATERIALIZED (
        SELECT inbox.provider_event_id, inbox.event_type, inbox.provider_created_at_epoch_seconds,
            account_stripe_event_evidence(inbox)::jsonb AS event
        FROM stripe_first_invoice_success_lookup lookup
        JOIN stripe_event_inbox inbox ON inbox.provider_event_id = lookup.provider_event_id
        WHERE lookup.payment_intent_id = intent_id
            AND lookup.livemode = provider_livemode
            AND inbox.livemode = provider_livemode
            AND inbox.event_type = 'payment_intent.succeeded'
    )
    SELECT EXISTS (
        SELECT 1
        FROM subscription_first_invoices invoice
        CROSS JOIN candidates payload
        CROSS JOIN LATERAL (
            SELECT payload.event #> '{data,object}' AS intent
        ) payment
        WHERE invoice.payment_intent_id = intent_id
            AND invoice.livemode = provider_livemode
            AND payload.event->>'id' = payload.provider_event_id
            AND payload.event->>'type' = payload.event_type
            AND payload.event->'created' = to_jsonb(payload.provider_created_at_epoch_seconds)
            AND payload.event->'livemode' = to_jsonb(invoice.livemode)
            AND payment.intent->>'object' = 'payment_intent'
            AND payment.intent->>'status' = 'succeeded'
            AND payment.intent->>'id' = invoice.payment_intent_id
            AND payment.intent->>'customer' = invoice.provider_customer_id
            AND payment.intent->>'payment_method' = invoice.provider_payment_method_id
            AND payment.intent->'amount' = to_jsonb(invoice.amount)
            AND payment.intent->'amount_received' = to_jsonb(invoice.amount)
            AND payment.intent->>'currency' = invoice.currency
            AND payment.intent->'livemode' = to_jsonb(invoice.livemode)
    ) INTO success_retained;
    RETURN success_retained;
END;
$$;

-- Signed intake and unpaid settlement share the exact (livemode, payment_intent_id) advisory
-- lock. Intake need not take a subscription lock; settlement holds the subscription lock first.
-- Settlement that follows intake sees retained success and refuses. Intake that follows settlement
-- remains available for the separate late-payment conflict journal.
CREATE FUNCTION account_first_invoice_success_intake_lock() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE intent_id TEXT;
BEGIN
    intent_id := account_first_invoice_success_lookup_intent(NEW);
    IF intent_id ~ '^pi_[A-Za-z0-9]+$' AND char_length(intent_id) <= 255 THEN
        PERFORM account_lock_first_invoice_intent(intent_id, NEW.livemode);
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION account_first_invoice_no_send_cancellation_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    invoice subscription_first_invoices%ROWTYPE;
    confirmation subscription_first_invoice_confirmations%ROWTYPE;
    claim subscription_first_invoice_command_claims%ROWTYPE;
    auth subscription_first_invoice_authorizations%ROWTYPE;
    marker subscription_first_invoice_expired_before_post%ROWTYPE;
    operation subscription_lifecycle_operations%ROWTYPE;
    current_row subscription%ROWTYPE;
    creation subscription_create_operations%ROWTYPE;
    owner account_tenant_billing_owners%ROWTYPE;
    operation_payload JSONB;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'First-invoice no-send cancellations are immutable' USING ERRCODE = '23514';
    END IF;
    SELECT * INTO STRICT invoice FROM subscription_first_invoices
        WHERE invoice_id = NEW.invoice_id AND payment_intent_id = NEW.payment_intent_id;
    SELECT * INTO STRICT claim FROM subscription_first_invoice_command_claims
        WHERE request_id = NEW.confirmation_request_id AND subscription_id = invoice.subscription_id;
    SELECT * INTO STRICT marker FROM subscription_first_invoice_expired_before_post
        WHERE request_id = NEW.confirmation_request_id;
    SELECT * INTO STRICT confirmation FROM subscription_first_invoice_confirmations
        WHERE request_id = claim.request_id AND subscription_id = claim.subscription_id;
    SELECT * INTO STRICT auth FROM subscription_first_invoice_authorizations
        WHERE authorization_request_id = claim.authorization_request_id
            AND request_id = claim.request_id AND subscription_id = claim.subscription_id;
    SELECT * INTO STRICT operation FROM subscription_lifecycle_operations
        WHERE request_id = NEW.cancellation_request_id;
    SELECT * INTO STRICT current_row FROM subscription
        WHERE subscription_id = invoice.subscription_id FOR UPDATE;
    SELECT * INTO STRICT creation FROM subscription_create_operations
        WHERE request_id = invoice.creation_request_id;
    SELECT * INTO STRICT owner FROM account_tenant_billing_owners
        WHERE tenant_uuid = invoice.tenant_id;
    operation_payload := convert_from(operation.request_payload, 'UTF8')::jsonb;

    IF NEW.created_transaction_id <> txid_current()
        OR claim.created_transaction_id = txid_current()
        OR marker.created_transaction_id = txid_current()
        OR marker.created_transaction_id = claim.created_transaction_id
        OR operation.created_transaction_id <> txid_current()
        OR operation.state <> 'PENDING'
        OR operation.provisioning_attempt_id IS NOT NULL
        OR (operation.creation_request_id, operation.subscription_id, operation.tenant_id,
            operation.provider_subscription_id)
            IS DISTINCT FROM (invoice.creation_request_id, invoice.subscription_id, invoice.tenant_id,
                invoice.provider_subscription_id)
        OR (current_row.status, current_row.account_uuid, current_row.tenant_id,
            current_row.creation_request_id, current_row.provider_subscription_id,
            current_row.provider_customer_id, current_row.payment_instrument_id,
            current_row.reserved_instrument_version, current_row.row_version,
            current_row.lifecycle_inflight_request_id, current_row.superseded_at)
            IS DISTINCT FROM ('provisioning', invoice.account_uuid, invoice.tenant_id,
                invoice.creation_request_id, invoice.provider_subscription_id,
                invoice.provider_customer_id, invoice.payment_instrument_id,
                invoice.instrument_version, operation.reserved_row_version,
                operation.request_id, NULL::timestamptz)
        OR (creation.account_uuid, creation.tenant_id, creation.owner_version, creation.owner_generation,
            creation.provider_customer_id, creation.payment_instrument_id, creation.reserved_instrument_version)
            IS DISTINCT FROM (invoice.account_uuid, invoice.tenant_id, current_row.owner_version,
                current_row.owner_generation, invoice.provider_customer_id, invoice.payment_instrument_id,
                invoice.instrument_version)
        OR (owner.owner_account_uuid, owner.owner_version, owner.owner_generation)
            IS DISTINCT FROM (invoice.account_uuid, creation.owner_version, creation.owner_generation)
        OR (confirmation.tuple_digest, confirmation.account_uuid)
            IS DISTINCT FROM (invoice.tuple_digest, invoice.account_uuid)
        OR (NOT marker.transport_budget_exhausted AND marker.observed_at < auth.valid_until)
        OR NEW.read_started_at < GREATEST(marker.observed_at, auth.valid_until)
        OR NEW.observed_at < NEW.read_started_at
        OR NEW.observed_at > operation.created_at
        OR operation.created_at >= operation.deadline_at
        OR operation.created_at - NEW.read_started_at
            >= operation.observation_age_millis * INTERVAL '1 millisecond'
        OR operation_payload->>'schemaVersion' IS DISTINCT FROM 'account-hosting-unpaid-first-invoice-cancellation/v1'
        OR operation_payload->>'requestId' IS DISTINCT FROM operation.request_id::TEXT
        OR operation_payload->>'creationRequestId' IS DISTINCT FROM invoice.creation_request_id::TEXT
        OR operation_payload->>'expectedRowVersion' IS DISTINCT FROM operation.expected_row_version::TEXT
        OR operation_payload->>'providerSubscriptionId' IS DISTINCT FROM invoice.provider_subscription_id
        OR operation_payload->>'provisioningAttemptId' IS DISTINCT FROM ''
        OR account_first_invoice_signed_success_retained(invoice.payment_intent_id, invoice.livemode)
        OR EXISTS (SELECT 1 FROM subscription_first_invoice_success_evidence
            WHERE subscription_id = invoice.subscription_id)
        OR EXISTS (SELECT 1 FROM subscription_first_invoice_completions
            WHERE subscription_id = invoice.subscription_id) THEN
        RAISE EXCEPTION 'Claimed first-invoice cancellation requires an exact expired no-send claim and fresh terminal read' USING ERRCODE = '23514';
    END IF;
    NEW.created_transaction_id := txid_current();
    RETURN NEW;
END;
$$;
CREATE TRIGGER first_invoice_no_send_cancellation_guard
    BEFORE INSERT OR UPDATE OR DELETE ON subscription_first_invoice_no_send_cancellations
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_no_send_cancellation_guard();

CREATE FUNCTION account_first_invoice_no_send_cancellation_consistency() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_first_invoice_no_send_cancellations release
        JOIN subscription_first_invoices invoice
            ON invoice.invoice_id = release.invoice_id
            AND invoice.payment_intent_id = release.payment_intent_id
        JOIN subscription_first_invoice_command_claims claim
            ON claim.request_id = release.confirmation_request_id
            AND claim.subscription_id = invoice.subscription_id
        JOIN subscription_first_invoice_expired_before_post marker
            ON marker.request_id = claim.request_id
        JOIN subscription_first_invoice_authorizations auth
            ON (auth.authorization_request_id, auth.request_id, auth.subscription_id)
                = (claim.authorization_request_id, claim.request_id, claim.subscription_id)
        JOIN subscription_lifecycle_operations operation
            ON operation.request_id = release.cancellation_request_id
            AND operation.subscription_id = invoice.subscription_id
        JOIN subscription_lifecycle_receipts receipt
            ON receipt.request_id = operation.request_id
            AND receipt.subscription_id = operation.subscription_id
        JOIN subscription_lifecycle_observations observation
            ON (observation.request_id, observation.attempt_id, observation.evidence_digest)
                = (receipt.request_id, receipt.attempt_id, receipt.observation_digest)
        JOIN subscription_lifecycle_attempts attempt
            ON (attempt.request_id, attempt.attempt_id) = (receipt.request_id, receipt.attempt_id)
        JOIN subscription_provider_terminal_resolutions terminal
            ON terminal.subscription_id = invoice.subscription_id
        JOIN subscription_instrument_reservations reservation
            ON reservation.subscription_id = invoice.subscription_id
        JOIN subscription current_row
            ON current_row.subscription_id = invoice.subscription_id
        JOIN subscription_create_operations creation
            ON creation.request_id = invoice.creation_request_id
        JOIN account_tenant_billing_owners owner
            ON owner.tenant_uuid = invoice.tenant_id
        WHERE release.cancellation_request_id = NEW.cancellation_request_id
            AND release.confirmation_request_id = NEW.confirmation_request_id
            AND release.invoice_id = NEW.invoice_id
            AND release.payment_intent_id = NEW.payment_intent_id
            AND release.created_transaction_id = txid_current()
            AND claim.created_transaction_id <> marker.created_transaction_id
            AND marker.created_transaction_id <> release.created_transaction_id
            AND (marker.transport_budget_exhausted OR marker.observed_at >= auth.valid_until)
            AND release.read_started_at >= GREATEST(marker.observed_at, auth.valid_until)
            AND release.read_started_at >= observation.observed_at
            AND release.read_started_at >= attempt.started_at
            AND release.observed_at >= release.read_started_at
            AND release.observed_at <= operation.created_at
            AND release.observed_at < attempt.expires_at
            AND operation.created_at < attempt.expires_at
            AND operation.created_at - release.read_started_at
                < operation.observation_age_millis * INTERVAL '1 millisecond'
            AND operation.state = 'COMMITTED'
            AND operation.created_transaction_id = release.created_transaction_id
            AND operation.creation_request_id = invoice.creation_request_id
            AND operation.tenant_id = invoice.tenant_id
            AND operation.provider_subscription_id = invoice.provider_subscription_id
            AND operation.provisioning_attempt_id IS NULL
            AND operation.request_digest = receipt.request_digest
            AND receipt.committed_transaction_id = release.created_transaction_id
            AND receipt.status = 'canceled'
            AND receipt.tenant_id = invoice.tenant_id
            AND receipt.provider_subscription_id = invoice.provider_subscription_id
            AND receipt.plan_quote_digest = creation.plan_quote_digest
            AND account_first_invoice_unpaid_subscription_is_terminal(observation, invoice)
            AND terminal.request_id = invoice.creation_request_id
            AND terminal.outcome = 'CANCELED'
            AND terminal.provider_subscription_id = invoice.provider_subscription_id
            AND terminal.evidence_digest = observation.evidence_digest
            AND reservation.request_id = invoice.creation_request_id
            AND reservation.terminal_resolution_id = terminal.resolution_id
            AND reservation.released_at IS NOT NULL
            AND current_row.status = 'canceled'
            AND current_row.current_receipt_request_id = operation.request_id
            AND current_row.lifecycle_inflight_request_id IS NULL
            AND current_row.row_version = receipt.subscription_row_version
            AND current_row.provider_subscription_id = invoice.provider_subscription_id
            AND current_row.tenant_id = invoice.tenant_id
            AND current_row.account_uuid = invoice.account_uuid
            AND current_row.superseded_at IS NULL
            AND (owner.owner_account_uuid, owner.owner_version, owner.owner_generation)
                = (invoice.account_uuid, creation.owner_version, creation.owner_generation)
            AND (current_row.owner_version, current_row.owner_generation)
                = (creation.owner_version, creation.owner_generation)
            AND NOT EXISTS (SELECT 1 FROM subscription_lifecycle_operator_outbox
                WHERE request_id = operation.request_id)
            AND NOT EXISTS (SELECT 1 FROM subscription_provisioning_operator_outbox
                WHERE request_id = invoice.creation_request_id)
            AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_success_evidence
                WHERE subscription_id = invoice.subscription_id)
            AND NOT EXISTS (SELECT 1 FROM subscription_first_invoice_completions
                WHERE subscription_id = invoice.subscription_id)
            AND convert_from(operation.request_payload, 'UTF8')::jsonb->>'schemaVersion'
                = 'account-hosting-unpaid-first-invoice-cancellation/v1'
            AND convert_from(operation.request_payload, 'UTF8')::jsonb->>'requestId'
                = operation.request_id::TEXT
            AND convert_from(operation.request_payload, 'UTF8')::jsonb->>'creationRequestId'
                = invoice.creation_request_id::TEXT
            AND convert_from(operation.request_payload, 'UTF8')::jsonb->>'expectedRowVersion'
                = operation.expected_row_version::TEXT
            AND convert_from(operation.request_payload, 'UTF8')::jsonb->>'providerSubscriptionId'
                = invoice.provider_subscription_id
            AND convert_from(operation.request_payload, 'UTF8')::jsonb->>'provisioningAttemptId' = ''
    ) THEN
        RAISE EXCEPTION 'No-send cancellation lacks its exact committed lifecycle receipt and terminal release' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER first_invoice_no_send_cancellation_consistency
    AFTER INSERT ON subscription_first_invoice_no_send_cancellations
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    EXECUTE FUNCTION account_first_invoice_no_send_cancellation_consistency();
CREATE TRIGGER first_invoice_no_send_cancellation_immutable
    BEFORE UPDATE OR DELETE ON subscription_first_invoice_no_send_cancellations
    FOR EACH ROW EXECUTE FUNCTION account_subscription_no_mutation();
CREATE TRIGGER first_invoice_no_send_cancellation_no_truncate
    BEFORE TRUNCATE ON subscription_first_invoice_no_send_cancellations
    FOR EACH STATEMENT EXECUTE FUNCTION account_subscription_no_mutation();

-- A signed success is terminally conflicting after either the original unclaimed cancellation or
-- a claimed cancellation whose exact no-send witness was committed with that terminal receipt.

-- [jooq ignore stop]

-- An exact retained success fences either unpaid checkout branch, including an invoice whose
-- first confirmation has not yet been claimed. When original consent exists, retain its floor.
-- [jooq ignore start]

-- New markers carry the actual inserting transaction. Existing immutable markers stay intact.

-- The transition and release share the subscription lock used by signed inbox intake. Require
-- a fresh snapshot after that lock so a raw writer cannot miss an independently committed event.
CREATE FUNCTION account_first_invoice_unpaid_cancellation_consistency() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE invoice subscription_first_invoices%ROWTYPE;
BEGIN
    PERFORM 1 FROM subscription WHERE subscription_id = NEW.subscription_id FOR UPDATE;
    SELECT * INTO invoice FROM subscription_first_invoices WHERE subscription_id = NEW.subscription_id;
    IF NOT FOUND OR EXISTS (SELECT 1 FROM subscription_first_invoice_completions
        WHERE subscription_id = NEW.subscription_id) THEN
        RETURN NULL;
    END IF;

    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Unpaid first-invoice cancellation requires READ COMMITTED isolation' USING ERRCODE = '23514';
    END IF;
    IF account_first_invoice_signed_success_retained(invoice.payment_intent_id, invoice.livemode) THEN
        IF account_first_invoice_has_audited_paid_cancellation(invoice.subscription_id, invoice.creation_request_id) THEN
            RETURN NULL;
        END IF;
        RAISE EXCEPTION 'Unpaid first-invoice cancellation conflicts with retained signed success' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM subscription_provisioning_work
        WHERE request_id = invoice.creation_request_id AND subscription_id = invoice.subscription_id
            AND phase = 'CANCELED') THEN
        RAISE EXCEPTION 'Unpaid first-invoice cancellation requires exact terminal provisioning work' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_unpaid_subscription_cancellation
    AFTER UPDATE ON subscription
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.status <> 'canceled' AND NEW.status = 'canceled')
    EXECUTE FUNCTION account_first_invoice_unpaid_cancellation_consistency();

CREATE CONSTRAINT TRIGGER first_invoice_unpaid_reservation_release
    AFTER UPDATE ON subscription_instrument_reservations
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.released_at IS NULL AND NEW.released_at IS NOT NULL)
    EXECUTE FUNCTION account_first_invoice_unpaid_cancellation_consistency();
-- [jooq ignore stop]

-- Preserve prior conflict rows while separating observation freshness from checkout expiry.

-- Keep one immutable conflict per cancellation while retaining every accepted event identity.
CREATE TABLE subscription_first_invoice_late_paid_event_replays (
    provider_event_id VARCHAR(255) PRIMARY KEY
        REFERENCES stripe_event_inbox(provider_event_id) ON DELETE RESTRICT,
    subscription_id UUID NOT NULL
        REFERENCES subscription_first_invoice_late_paid_conflicts(subscription_id) ON DELETE RESTRICT,
    event_payload_digest VARCHAR(71) NOT NULL
        CHECK (event_payload_digest ~ '^sha256:[0-9a-f]{64}$')
);

CREATE INDEX idx_first_invoice_late_paid_event_replays_subscription
    ON subscription_first_invoice_late_paid_event_replays(subscription_id);

-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_late_paid_event_replay_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    conflict subscription_first_invoice_late_paid_conflicts%ROWTYPE;
    inbox stripe_event_inbox%ROWTYPE;
    envelope JSONB;
    payment JSONB;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Late first-invoice payment event links are retained' USING ERRCODE = '23514';
    END IF;

    SELECT * INTO STRICT conflict FROM subscription_first_invoice_late_paid_conflicts
        WHERE subscription_id = NEW.subscription_id;
    SELECT * INTO STRICT inbox FROM stripe_event_inbox WHERE provider_event_id = NEW.provider_event_id;
    envelope := account_stripe_event_evidence(inbox)::jsonb;
    payment := envelope->'data'->'object';

    IF EXISTS (
        SELECT 1 FROM subscription_first_invoice_late_paid_conflicts
        WHERE provider_event_id = NEW.provider_event_id
    )
        OR inbox.event_type <> 'payment_intent.succeeded'
        OR inbox.payload_sha256 IS DISTINCT FROM NEW.event_payload_digest
        OR inbox.livemode IS DISTINCT FROM conflict.livemode
        OR envelope->>'id' IS DISTINCT FROM inbox.provider_event_id
        OR envelope->>'type' IS DISTINCT FROM inbox.event_type
        OR envelope->'created' IS DISTINCT FROM to_jsonb(inbox.provider_created_at_epoch_seconds)
        OR envelope->'livemode' IS DISTINCT FROM to_jsonb(conflict.livemode)
        OR payment->>'object' IS DISTINCT FROM 'payment_intent'
        OR payment->>'status' IS DISTINCT FROM 'succeeded'
        OR payment->>'id' IS DISTINCT FROM conflict.payment_intent_id
        OR payment->>'customer' IS DISTINCT FROM conflict.provider_customer_id
        OR payment->>'payment_method' IS DISTINCT FROM conflict.provider_payment_method_id
        OR payment->'amount' IS DISTINCT FROM to_jsonb(conflict.amount)
        OR payment->'amount_received' IS DISTINCT FROM to_jsonb(conflict.amount)
        OR payment->>'currency' IS DISTINCT FROM conflict.currency
        OR payment->'livemode' IS DISTINCT FROM to_jsonb(conflict.livemode) THEN
        RAISE EXCEPTION 'Late first-invoice payment event link refused' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_event_replay_guard
    BEFORE INSERT OR UPDATE OR DELETE ON subscription_first_invoice_late_paid_event_replays
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_event_replay_guard();
CREATE TRIGGER account_first_invoice_late_paid_event_replay_no_truncate
    BEFORE TRUNCATE ON subscription_first_invoice_late_paid_event_replays
    FOR EACH STATEMENT EXECUTE FUNCTION account_first_invoice_late_paid_conflict_no_truncate();
-- [jooq ignore stop]

-- Unpaid release is vetoed by exact signed success even if it predates consent.
-- Paid fulfillment and new links to a retained late-payment conflict require a later provider second.
-- [jooq ignore start]

CREATE FUNCTION account_first_invoice_late_paid_replay_consent_floor()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE original_consent TIMESTAMPTZ; event_created BIGINT; first_received_at TIMESTAMPTZ;
BEGIN
    SELECT confirmation.consented_at, inbox.provider_created_at_epoch_seconds, inbox.received_at
    INTO STRICT original_consent, event_created, first_received_at
    FROM subscription_first_invoice_late_paid_conflicts conflict
    JOIN subscription_first_invoice_confirmations confirmation
        ON confirmation.request_id = conflict.request_id
        AND confirmation.subscription_id = conflict.subscription_id
        AND confirmation.tuple_digest = conflict.tuple_digest
    JOIN stripe_event_inbox inbox ON inbox.provider_event_id = NEW.provider_event_id
    WHERE conflict.subscription_id = NEW.subscription_id;

    IF original_consent IS NULL
        OR event_created <= floor(EXTRACT(EPOCH FROM original_consent))
        OR first_received_at < original_consent THEN
        RAISE EXCEPTION 'Late first-invoice payment does not prove original consent preceded it' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_replay_consent_floor
    BEFORE INSERT ON subscription_first_invoice_late_paid_event_replays
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_replay_consent_floor();
-- [jooq ignore stop]

-- Apply current evidence checks to new writes without modifying retained first-invoice records.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION account_first_invoice_command_claim_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE auth subscription_first_invoice_authorizations%ROWTYPE; consent subscription_first_invoice_confirmations%ROWTYPE; current_row RECORD; latest BIGINT;
BEGIN
    SELECT * INTO STRICT auth FROM subscription_first_invoice_authorizations WHERE authorization_request_id = NEW.authorization_request_id;
    SELECT * INTO STRICT consent FROM subscription_first_invoice_confirmations WHERE request_id = NEW.request_id;
    SELECT s.status, s.row_version, w.phase INTO STRICT current_row FROM subscription s
        JOIN subscription_provisioning_work w ON w.subscription_id = s.subscription_id
        WHERE s.subscription_id = NEW.subscription_id AND s.superseded_at IS NULL FOR UPDATE OF s;
    SELECT MAX(authorization_version) INTO latest FROM subscription_first_invoice_authorizations WHERE subscription_id = NEW.subscription_id;
    IF auth.authorization_version <> latest OR auth.created_transaction_id = txid_current()
        OR current_row.status <> 'provisioning' OR current_row.phase <> 'AWAITING_PAYMENT' OR current_row.row_version <> consent.expected_row_version
        OR NEW.claimed_at < auth.consented_at OR NEW.claimed_at >= auth.valid_until THEN
        RAISE EXCEPTION 'First-invoice command requires independently read latest unexpired authorization' USING ERRCODE = '23514';
    END IF;
    IF clock_timestamp() >= auth.valid_until THEN
        RAISE EXCEPTION 'First-invoice command authorization expired before database claim'
            USING ERRCODE = '23514';
    END IF;
    NEW.created_transaction_id := txid_current();
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION account_first_invoice_success_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    intake stripe_event_inbox%ROWTYPE;
    invoice subscription_first_invoices%ROWTYPE;
    consented_at TIMESTAMPTZ;
    signed_payload JSON;
    envelope JSONB;
    payload JSONB;
BEGIN
    SELECT * INTO STRICT intake FROM stripe_event_inbox WHERE provider_event_id = NEW.provider_event_id;
    SELECT * INTO STRICT invoice FROM subscription_first_invoices WHERE subscription_id = NEW.subscription_id;
    signed_payload := account_stripe_event_evidence(intake);
    envelope := signed_payload::jsonb;
    signed_payload := signed_payload #> '{data,object}';
    payload := signed_payload::jsonb;
    IF intake.event_type <> 'payment_intent.succeeded' OR intake.payload_sha256 <> NEW.event_payload_digest
        OR intake.livemode <> invoice.livemode OR NEW.tuple_digest <> invoice.tuple_digest
        OR payload->>'object' IS DISTINCT FROM 'payment_intent' OR payload->>'status' IS DISTINCT FROM 'succeeded'
        OR payload->>'id' IS DISTINCT FROM invoice.payment_intent_id OR payload->>'customer' IS DISTINCT FROM invoice.provider_customer_id
        OR payload->>'payment_method' IS DISTINCT FROM invoice.provider_payment_method_id OR payload->>'currency' IS DISTINCT FROM invoice.currency
        OR payload->'amount' IS DISTINCT FROM to_jsonb(invoice.amount) OR payload->'amount_received' IS DISTINCT FROM to_jsonb(invoice.amount)
        OR (btrim((signed_payload->'amount')::TEXT, E' \t\r\n') ~ '^-?(0|[1-9][0-9]*)$') IS NOT TRUE
        OR (btrim((signed_payload->'amount_received')::TEXT, E' \t\r\n') ~ '^-?(0|[1-9][0-9]*)$') IS NOT TRUE
        OR payload->'livemode' IS DISTINCT FROM to_jsonb(invoice.livemode) THEN
        RAISE EXCEPTION 'First invoice requires exact signed successful payment tuple, not invoice.paid' USING ERRCODE = '23514';
    END IF;
    SELECT consent.consented_at INTO STRICT consented_at
    FROM subscription_first_invoice_confirmations consent
    WHERE (consent.request_id, consent.subscription_id, consent.tuple_digest)
        = (NEW.request_id, NEW.subscription_id, NEW.tuple_digest);
    IF envelope->'created' IS DISTINCT FROM to_jsonb(intake.provider_created_at_epoch_seconds)
        OR intake.provider_created_at_epoch_seconds <= floor(EXTRACT(EPOCH FROM consented_at))
        OR intake.received_at < consented_at THEN
        RAISE EXCEPTION 'First-invoice signed success requires a verified event in a later second than consent'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_success_chronology';
    END IF;
    RETURN NEW;
END;
$$;

-- Use the same exact numeric comparison for intake locking and the unpaid veto.

-- [jooq ignore stop]

-- Retain a lookup key for each success delivery independently of invoice capture or consent.
-- The original signed inbox row remains the complete evidence used by the unpaid veto.
CREATE TABLE stripe_first_invoice_success_lookup (
    provider_event_id VARCHAR PRIMARY KEY
        REFERENCES stripe_event_inbox(provider_event_id) ON DELETE RESTRICT,
    livemode BOOLEAN NOT NULL,
    payment_intent_id VARCHAR(255) NOT NULL CHECK (payment_intent_id ~ '^pi_[A-Za-z0-9]+$')
);

CREATE INDEX idx_stripe_first_invoice_success_lookup_intent
    ON stripe_first_invoice_success_lookup (livemode, payment_intent_id);

-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_success_lookup_intent(intake stripe_event_inbox)
RETURNS TEXT LANGUAGE SQL STABLE STRICT AS $$
    SELECT account_stripe_event_evidence(intake) #>> '{data,object,id}';
$$;

CREATE FUNCTION account_first_invoice_success_lookup_insert()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE intent_id TEXT;
BEGIN
    intent_id := account_first_invoice_success_lookup_intent(NEW);
    IF intent_id ~ '^pi_[A-Za-z0-9]+$' AND char_length(intent_id) <= 255 THEN
        INSERT INTO stripe_first_invoice_success_lookup (provider_event_id, livemode, payment_intent_id)
        VALUES (NEW.provider_event_id, NEW.livemode, intent_id);
    END IF;
    RETURN NEW;
END;
$$;

-- Fence inbox inserts through backfill and trigger installation. Unparseable retained success
-- bytes abort the migration so malformed evidence cannot silently disappear from the veto.
LOCK TABLE stripe_event_inbox IN SHARE ROW EXCLUSIVE MODE;

WITH retained AS MATERIALIZED (
    SELECT provider_event_id, livemode, account_first_invoice_success_lookup_intent(intake) AS intent_id
    FROM stripe_event_inbox intake
    WHERE event_type = 'payment_intent.succeeded'
)
INSERT INTO stripe_first_invoice_success_lookup (provider_event_id, livemode, payment_intent_id)
SELECT provider_event_id, livemode, intent_id
FROM retained
WHERE intent_id ~ '^pi_[A-Za-z0-9]+$' AND char_length(intent_id) <= 255;

CREATE TRIGGER first_invoice_success_lookup_insert
    AFTER INSERT ON stripe_event_inbox
    FOR EACH ROW WHEN (NEW.event_type = 'payment_intent.succeeded')
    EXECUTE FUNCTION account_first_invoice_success_lookup_insert();

-- Both append-only relations use this guard. Identify the refusing relation in diagnostics.
CREATE OR REPLACE FUNCTION stripe_event_inbox_no_mutation()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Stripe event inbox evidence is append-only'
        USING ERRCODE = '23514', TABLE = TG_TABLE_NAME;
END;
$$;

CREATE TRIGGER stripe_first_invoice_success_lookup_immutable
    BEFORE UPDATE OR DELETE ON stripe_first_invoice_success_lookup
    FOR EACH ROW EXECUTE FUNCTION stripe_event_inbox_no_mutation();

CREATE TRIGGER stripe_first_invoice_success_lookup_no_truncate
    BEFORE TRUNCATE ON stripe_first_invoice_success_lookup
    FOR EACH STATEMENT EXECUTE FUNCTION stripe_event_inbox_no_mutation();

-- [jooq ignore stop]

-- [jooq ignore start]
-- Refuse installation while any old-order writer is active. Waiting while holding one
-- relation lock could otherwise conflict with the old multi-table write order.
LOCK TABLE stripe_event_inbox, subscription, subscription_first_invoices, subscription_instrument_reservations
    IN SHARE ROW EXCLUSIVE MODE NOWAIT;

CREATE FUNCTION account_lock_first_invoice_intent(intent_id TEXT, provider_livemode BOOLEAN)
RETURNS VOID LANGUAGE plpgsql VOLATILE STRICT AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended(
        'account-first-invoice-intent:' || provider_livemode::TEXT || ':' || intent_id, 0));
END;
$$;

-- Intake has no dependency on a committed invoice or on an owner row. A hash collision
-- only makes independent keys wait; the veto still checks the complete exact tuple.

CREATE TRIGGER first_invoice_success_intake_lock
    BEFORE INSERT ON stripe_event_inbox
    FOR EACH ROW WHEN (NEW.event_type = 'payment_intent.succeeded')
    EXECUTE FUNCTION account_first_invoice_success_intake_lock();

-- The existing BEFORE INSERT source guard already locks the subscription. Capture has
-- no success veto; it makes the immutable linkage available for subsequent reconciliation.
CREATE FUNCTION account_first_invoice_capture_intent_lock() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM account_lock_first_invoice_intent(NEW.payment_intent_id, NEW.livemode);
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_capture_intent_lock
    AFTER INSERT ON subscription_first_invoices
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_capture_intent_lock();

-- Both settlement paths and the deferred SQL guard call this after locking the subscription.
-- Intake never requests that row, so waiting on the intent cannot invert the owner lock order.

-- [jooq ignore stop]

-- Only a fresh guarded insert attests to the original no-send marker transaction.

-- [jooq ignore start]

CREATE FUNCTION account_first_invoice_no_send_cancellation_creation_proof() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM subscription_first_invoice_expired_before_post
        WHERE request_id = NEW.confirmation_request_id AND original_creation_proven
    ) THEN
        RAISE EXCEPTION 'Claimed first-invoice cancellation requires proof of original no-send marker creation'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_no_send_cancellation_creation_proof
    BEFORE INSERT ON subscription_first_invoice_no_send_cancellations
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_no_send_cancellation_creation_proof();
-- [jooq ignore stop]

-- Awaiting payment is non-authorizing and requires the exact retained original provider linkage.
-- Refuse an inconsistent predecessor inventory without inferring or replacing payment evidence.
-- [jooq ignore start]
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '5s';
-- Match the owner order: subscription before provisioning work.
LOCK TABLE subscription, subscription_provisioning_work IN SHARE ROW EXCLUSIVE MODE;

CREATE FUNCTION account_awaiting_payment_first_invoice_linked(p_work subscription_provisioning_work)
RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
    SELECT (p_work).last_attempt_id IS NOT NULL AND EXISTS (
        SELECT 1 FROM subscription s
        JOIN subscription_first_invoices invoice ON invoice.subscription_id = s.subscription_id
        WHERE s.subscription_id = (p_work).subscription_id
            AND s.creation_request_id = (p_work).request_id
            AND s.status = 'provisioning' AND s.superseded_at IS NULL
            AND invoice.creation_request_id = (p_work).request_id
            AND invoice.provider_subscription_id = s.provider_subscription_id);
$$;

DO $$
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Awaiting-payment qualification requires READ COMMITTED migration isolation'
            USING ERRCODE = '23514';
    END IF;
    IF EXISTS (
        SELECT 1 FROM subscription_provisioning_work work
        WHERE work.phase = 'AWAITING_PAYMENT'
            AND NOT account_awaiting_payment_first_invoice_linked(work)
    ) THEN
        RAISE EXCEPTION 'Retained awaiting-payment work lacks its exact first invoice'
            USING ERRCODE = '23514';
    END IF;
END;
$$;

CREATE FUNCTION account_awaiting_payment_first_invoice_consistency()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE work subscription_provisioning_work%ROWTYPE;
BEGIN
    IF TG_TABLE_NAME = 'subscription' THEN
        SELECT * INTO work FROM subscription_provisioning_work WHERE subscription_id = NEW.subscription_id;
    ELSE
        SELECT * INTO STRICT work FROM subscription_provisioning_work WHERE request_id = NEW.request_id;
    END IF;
    IF work.phase = 'AWAITING_PAYMENT' AND NOT account_awaiting_payment_first_invoice_linked(work) THEN
        RAISE EXCEPTION 'Awaiting payment requires its exact retained first invoice'
            USING ERRCODE = '23514', CONSTRAINT = 'subscription_provisioning_awaiting_payment_link';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER subscription_provisioning_awaiting_payment_link
    AFTER INSERT OR UPDATE ON subscription_provisioning_work
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.phase = 'AWAITING_PAYMENT')
    EXECUTE FUNCTION account_awaiting_payment_first_invoice_consistency();
-- [jooq ignore stop]

-- Enforce completeness of new journals without changing retained rows.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_initial_checkout_complete()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- The existing BEFORE triggers assign the transaction ID and check exact billing proof.
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_first_invoice_dispatches dispatch
        JOIN subscription_first_invoice_authorizations auth
            USING (request_id, subscription_id, created_transaction_id)
        WHERE dispatch.request_id = NEW.request_id
            AND dispatch.subscription_id = NEW.subscription_id
            AND dispatch.created_transaction_id = NEW.created_transaction_id
            AND auth.authorization_version = 1
            AND auth.reauthentication_evidence_id = NEW.reauthentication_evidence_id
    ) THEN
        RAISE EXCEPTION 'First-invoice consent requires its initial dispatch and authorization at commit'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_initial_checkout_complete';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_initial_checkout_complete
    AFTER INSERT ON subscription_first_invoice_confirmations
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    EXECUTE FUNCTION account_first_invoice_initial_checkout_complete();

-- V1041's deferred custody check equated the authorization request ID with the
-- immutable consent request ID. A typed pre-row renewal may legitimately use a
-- distinct authorization ID for version one. The replacement check above keeps
-- the original consent/dispatch transaction binding, version-one requirement,
-- and exact evidence binding without that obsolete equality assumption.
DROP TRIGGER first_invoice_initial_consent_custody
    ON subscription_first_invoice_confirmations;
DROP FUNCTION account_first_invoice_initial_consent_custody();
-- [jooq ignore stop]

-- Linked checkout work can settle through exact payment completion or exact unpaid cancellation.
-- A provisioning deadline or attempt budget cannot settle an already linked first invoice.

-- Retain the existing journals and guard new writes with the original intake chronology.
-- [jooq ignore start]

-- The existing BEFORE guard locks the subscription. Check the complete observation again
-- at insert, using one database sample for both ends of its freshness window.
CREATE FUNCTION account_first_invoice_late_paid_observation_clock_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE observed_on_database TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF NEW.observation_observed_at > observed_on_database
        OR NEW.observation_expires_at <= observed_on_database THEN
        RAISE EXCEPTION 'Late first-invoice payment observation is outside the database freshness window'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_observation_clock
    AFTER INSERT ON subscription_first_invoice_late_paid_conflicts
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_observation_clock_guard();
-- [jooq ignore stop]

-- A canceled subscription is insufficient to certify that its first invoice was unpaid.
CREATE TABLE subscription_first_invoice_unclaimed_unpaid_evidence (
    cancellation_request_id UUID PRIMARY KEY
        REFERENCES subscription_lifecycle_receipts(request_id) DEFERRABLE INITIALLY DEFERRED,
    attempt_id UUID NOT NULL,
    invoice_id VARCHAR(255) NOT NULL REFERENCES subscription_first_invoices(invoice_id),
    payment_intent_id VARCHAR(255) NOT NULL REFERENCES subscription_first_invoices(payment_intent_id),
    tuple_digest VARCHAR(71) NOT NULL CHECK (tuple_digest ~ '^sha256:[0-9a-f]{64}$'),
    read_started_at TIMESTAMPTZ NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_transaction_id BIGINT NOT NULL DEFAULT txid_current()
        CHECK (created_transaction_id > 0),
    FOREIGN KEY (cancellation_request_id, attempt_id)
        REFERENCES subscription_lifecycle_attempts(request_id, attempt_id),
    CHECK (read_started_at <= observed_at AND observed_at < expires_at)
);

-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_unclaimed_unpaid_evidence_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Unclaimed first-invoice unpaid evidence is retained' USING ERRCODE = '23514';
    END IF;
    NEW.created_transaction_id := txid_current();
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_unclaimed_unpaid_evidence_guard
    BEFORE INSERT OR UPDATE OR DELETE ON subscription_first_invoice_unclaimed_unpaid_evidence
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_unclaimed_unpaid_evidence_guard();
CREATE TRIGGER first_invoice_unclaimed_unpaid_evidence_no_truncate
    BEFORE TRUNCATE ON subscription_first_invoice_unclaimed_unpaid_evidence
    FOR EACH STATEMENT EXECUTE FUNCTION account_first_invoice_unclaimed_unpaid_evidence_guard();

CREATE FUNCTION account_first_invoice_require_unclaimed_unpaid_evidence()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE checked_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF account_first_invoice_has_audited_paid_cancellation(NEW.subscription_id, NEW.request_id) THEN
        RETURN NULL;
    END IF;
    IF EXISTS (
        SELECT 1 FROM subscription_first_invoice_command_claims claim
        WHERE claim.subscription_id = NEW.subscription_id
    ) THEN
        -- The existing claimed-payment guard requires separately proved no-send evidence.
        RETURN NULL;
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM subscription s
        JOIN subscription_first_invoices invoice USING (subscription_id)
        JOIN subscription_lifecycle_receipts receipt
            ON (receipt.subscription_id, receipt.request_id) =
                (s.subscription_id, s.current_receipt_request_id)
        JOIN subscription_lifecycle_operations operation
            ON (operation.request_id, operation.subscription_id) =
                (receipt.request_id, receipt.subscription_id)
        JOIN subscription_lifecycle_observations observation
            ON (observation.request_id, observation.attempt_id, observation.evidence_digest) =
                (receipt.request_id, receipt.attempt_id, receipt.observation_digest)
        JOIN subscription_first_invoice_unclaimed_unpaid_evidence unpaid
            ON (unpaid.cancellation_request_id, unpaid.attempt_id) =
                (receipt.request_id, receipt.attempt_id)
        WHERE s.subscription_id = NEW.subscription_id
            AND invoice.creation_request_id = NEW.request_id
            AND (unpaid.invoice_id, unpaid.payment_intent_id, unpaid.tuple_digest) =
                (invoice.invoice_id, invoice.payment_intent_id, invoice.tuple_digest)
            AND observation.observed_at <= unpaid.read_started_at
            AND checked_at < observation.read_started_at
                + operation.observation_age_millis * INTERVAL '1 millisecond'
            AND unpaid.observed_at <= checked_at AND checked_at < unpaid.expires_at
            AND unpaid.expires_at = unpaid.read_started_at
                + operation.observation_age_millis * INTERVAL '1 millisecond'
            AND unpaid.created_transaction_id = txid_current()
    ) THEN
        RAISE EXCEPTION 'Unclaimed first-invoice release requires exact fresh terminal unpaid evidence'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_unclaimed_unpaid_evidence_required
    AFTER UPDATE ON subscription_provisioning_work DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.phase = 'AWAITING_PAYMENT' AND NEW.phase = 'CANCELED')
    EXECUTE FUNCTION account_first_invoice_require_unclaimed_unpaid_evidence();
-- [jooq ignore stop]

-- Retained parent claims keep their original expiry-only no-send eligibility.
ALTER TABLE subscription_first_invoice_command_claims
    ADD COLUMN transport_budget_millis BIGINT
        CHECK (transport_budget_millis BETWEEN 1 AND 4294967294);

-- Qualify new checkout and reconciliation evidence at the existing write boundaries.

-- Restore the original-consent deadline check for new version-one authorizations.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_initial_authorization_deadline()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_first_invoice_confirmations consent
        WHERE consent.request_id = NEW.request_id
            AND consent.subscription_id = NEW.subscription_id
            AND NEW.consented_at = consent.consented_at
            AND NEW.valid_until <= consent.valid_until
    ) THEN
        RAISE EXCEPTION 'Initial first-invoice authorization requires its exact original consent and validity'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_initial_authorization_deadline';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER first_invoice_initial_authorization_deadline
    BEFORE INSERT ON subscription_first_invoice_authorizations
    FOR EACH ROW WHEN (NEW.authorization_version = 1)
    EXECUTE FUNCTION account_first_invoice_initial_authorization_deadline();

-- Original consent and renewals must still be current at the deferred commit check.
-- Exact replay reads retained authorization; it does not run this insert trigger.
CREATE FUNCTION account_first_invoice_authorization_commit_deadline()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF clock_timestamp() >= NEW.valid_until THEN
        RAISE EXCEPTION 'First-invoice authorization expired before the deferred commit check'
            USING ERRCODE = '23514', CONSTRAINT = 'first_invoice_authorization_commit_deadline';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_authorization_commit_deadline
    AFTER INSERT ON subscription_first_invoice_authorizations
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_authorization_commit_deadline();
-- [jooq ignore stop]

-- Fresh late-paid conflicts use the original signed intake chronology, as replay links already do.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_late_paid_conflict_intake_floor()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_first_invoice_confirmations consent
        JOIN stripe_event_inbox inbox ON inbox.provider_event_id = NEW.provider_event_id
        WHERE (consent.request_id, consent.subscription_id, consent.tuple_digest)
            = (NEW.request_id, NEW.subscription_id, NEW.tuple_digest)
            AND inbox.received_at >= consent.consented_at
    ) THEN
        RAISE EXCEPTION 'Late first-invoice payment intake predates original consent' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_conflict_intake_floor
    BEFORE INSERT ON subscription_first_invoice_late_paid_conflicts
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_conflict_intake_floor();

-- Claimed checkout uses the original operation's age, as unclaimed custody does.
CREATE FUNCTION account_first_invoice_claimed_unpaid_commit_cutoff()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE checked_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM subscription_lifecycle_operations operation
        JOIN subscription_lifecycle_receipts receipt
            ON (receipt.request_id, receipt.subscription_id) =
                (operation.request_id, operation.subscription_id)
        JOIN subscription_lifecycle_observations observation
            ON (observation.request_id, observation.attempt_id, observation.evidence_digest) =
                (receipt.request_id, receipt.attempt_id, receipt.observation_digest)
        JOIN subscription_first_invoice_command_claims claim
            ON (claim.request_id, claim.subscription_id) =
                (NEW.confirmation_request_id, operation.subscription_id)
        JOIN subscription_first_invoice_authorizations auth
            ON (auth.authorization_request_id, auth.request_id, auth.subscription_id) =
                (claim.authorization_request_id, claim.request_id, claim.subscription_id)
        JOIN subscription_first_invoice_expired_before_post marker ON marker.request_id = claim.request_id
        WHERE operation.request_id = NEW.cancellation_request_id
            AND observation.read_started_at >= GREATEST(marker.observed_at, auth.valid_until)
            AND observation.observed_at <= checked_at
            AND checked_at < observation.read_started_at
                + operation.observation_age_millis * INTERVAL '1 millisecond'
            AND NEW.observed_at <= checked_at
            AND checked_at < NEW.read_started_at
                + operation.observation_age_millis * INTERVAL '1 millisecond'
    ) THEN
        RAISE EXCEPTION 'Claimed first-invoice unpaid observation expired before database commit or predates its exact no-send cutoff'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER first_invoice_claimed_unpaid_commit_cutoff
    AFTER INSERT ON subscription_first_invoice_no_send_cancellations
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_claimed_unpaid_commit_cutoff();
-- [jooq ignore stop]

-- Recheck both exact provider reads at the deferred settlement boundary.

-- New claims must supply the budget already bounded by the column's range check.
-- Historical claims predate the budget and retain their original expiry-only proof.
ALTER TABLE subscription_first_invoice_command_claims
    ADD CONSTRAINT first_invoice_command_claim_transport_budget_required
    CHECK (transport_budget_millis IS NOT NULL) /* [jooq ignore start] */ NOT VALID /* [jooq ignore stop] */;

-- Check the final linked work when either side of the awaiting-payment binding changes.
-- [jooq ignore start]

CREATE CONSTRAINT TRIGGER subscription_awaiting_payment_work_consistency
    AFTER UPDATE ON subscription
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN ((OLD.status, OLD.provider_subscription_id, OLD.superseded_at)
        IS DISTINCT FROM (NEW.status, NEW.provider_subscription_id, NEW.superseded_at))
    EXECUTE FUNCTION account_awaiting_payment_first_invoice_consistency();
-- [jooq ignore stop]

-- The existing before-insert guard locks the subscription and verifies the retained witness.
-- Signed intake retains evidence under the exact PaymentIntent advisory lock without a subscription lock.
-- Invoice capture and unpaid settlement take the subscription lock before the PaymentIntent lock.
-- Check both ends of the observation window with one wall-time sample after that lock wait.
-- Require numeric JSON amounts in addition to the exact amount checks in the earlier guard.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_late_paid_observation_at_insert()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    checked_at TIMESTAMPTZ := clock_timestamp();
    paid_intent JSONB;
BEGIN
    IF NEW.observation_observed_at > checked_at OR checked_at >= NEW.observation_expires_at THEN
        RAISE EXCEPTION 'Late first-invoice payment observation is outside its insertion window'
            USING ERRCODE = '23514';
    END IF;
    SELECT account_stripe_event_evidence(intake)::jsonb #> '{data,object}' INTO STRICT paid_intent
        FROM stripe_event_inbox intake WHERE provider_event_id = NEW.provider_event_id;
    IF jsonb_typeof(paid_intent->'amount') IS DISTINCT FROM 'number'
        OR jsonb_typeof(paid_intent->'amount_received') IS DISTINCT FROM 'number' THEN
        RAISE EXCEPTION 'Late first-invoice payment requires numeric signed amounts'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_observation_at_insert
    AFTER INSERT ON subscription_first_invoice_late_paid_conflicts
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_observation_at_insert();
-- Read the exact work phase after acquiring its lock in subscription-to-work order.

-- [jooq ignore stop]

-- The existing guards bind the exact amount values. Check their original JSON token form
-- separately, before JSONB normalization, for new conflict evidence and replay links.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_late_paid_integral_amounts()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    paid_intent JSON;
BEGIN
    SELECT account_stripe_event_evidence(intake) #> '{data,object}' INTO STRICT paid_intent
        FROM stripe_event_inbox intake WHERE provider_event_id = NEW.provider_event_id;
    IF (btrim((paid_intent->'amount')::TEXT, E' \t\r\n') ~ '^-?(0|[1-9][0-9]*)$') IS NOT TRUE
        OR (btrim((paid_intent->'amount_received')::TEXT, E' \t\r\n') ~ '^-?(0|[1-9][0-9]*)$') IS NOT TRUE THEN
        RAISE EXCEPTION 'Late first-invoice payment requires integral signed amount tokens'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER account_first_invoice_late_paid_integral_amounts
    AFTER INSERT ON subscription_first_invoice_late_paid_conflicts
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_integral_amounts();

CREATE TRIGGER account_first_invoice_late_paid_replay_integral_amounts
    AFTER INSERT ON subscription_first_invoice_late_paid_event_replays
    FOR EACH ROW EXECUTE FUNCTION account_first_invoice_late_paid_integral_amounts();
-- [jooq ignore stop]

-- Match the Account BillingContext UUID boundary for new typed evidence without scanning history.
ALTER TABLE account_recent_reauthentication_evidence
    ADD CONSTRAINT account_recent_reauthentication_billing_context_non_nil_ids CHECK (
        billing_context_digest IS NULL
        OR (
            account_uuid <> '00000000-0000-0000-0000-000000000000'::UUID
            AND billing_context_subscription_id <> '00000000-0000-0000-0000-000000000000'::UUID
            AND billing_context_original_request_id <> '00000000-0000-0000-0000-000000000000'::UUID
            AND billing_context_authorization_request_id <> '00000000-0000-0000-0000-000000000000'::UUID
        )
    ) /* [jooq ignore start] */ NOT VALID /* [jooq ignore stop] */;

-- Qualify natural subscription expiry only in the exact unpaid first-invoice receipt chain.
-- Existing invoice/intent evidence continues to come from the qualified Account SDK owner.
