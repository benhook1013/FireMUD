-- Recovery's first schema is created in its final fresh-install shape. Upgrade-only guards
-- from the former V2-V10 chain are unnecessary because this migration has no preexisting rows.
-- [jooq ignore start]
SET LOCAL lock_timeout = '5s';
-- [jooq ignore stop]

CREATE SCHEMA IF NOT EXISTS recovery_control;

CREATE TABLE recovery_control.initial_gameplay_release_operation (
    operation_id UUID PRIMARY KEY,
    operation_kind VARCHAR(40) NOT NULL DEFAULT 'initial_gameplay_release'
        CHECK (operation_kind = 'initial_gameplay_release'),
    target_namespace VARCHAR(253) NOT NULL,
    playable_state_namespace_id UUID NOT NULL,
    peer_storage_binding JSONB NOT NULL,
    scope_payload JSONB NOT NULL,
    evidence_ref TEXT NOT NULL,
    scope_digest CHAR(64) NOT NULL,
    maintenance_lock_identity UUID NOT NULL UNIQUE,
    phase VARCHAR(32) NOT NULL
        CHECK (phase IN (
            'collecting',
            'ready_to_reopen',
            'awaiting_resume',
            'resume_authorized',
            'releasing',
            'finalized'
        )),
    evidence_snapshot JSONB,
    evidence_identity TEXT,
    evidence_digest CHAR(64),
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finalized_at TIMESTAMPTZ,
    CHECK (
        (evidence_snapshot IS NULL AND evidence_identity IS NULL AND evidence_digest IS NULL)
        OR
        (evidence_snapshot IS NOT NULL AND evidence_identity IS NOT NULL AND evidence_digest IS NOT NULL)
    ),
    CHECK ((phase = 'finalized') = (finalized_at IS NOT NULL))
);

CREATE TABLE recovery_control.initial_gameplay_release_transition (
    operation_id UUID NOT NULL
        REFERENCES recovery_control.initial_gameplay_release_operation(operation_id),
    verb VARCHAR(24) NOT NULL CHECK (verb IN ('continueRecovery', 'resume')),
    tuple_digest CHAR(64) NOT NULL,
    tuple_payload JSONB NOT NULL,
    expected_phase VARCHAR(32) NOT NULL,
    result_phase VARCHAR(32) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (operation_id, verb)
);

CREATE TABLE recovery_control.initial_gameplay_release_outbox (
    outbox_id UUID PRIMARY KEY,
    operation_id UUID NOT NULL
        REFERENCES recovery_control.initial_gameplay_release_operation(operation_id),
    effect_id UUID NOT NULL,
    effect_kind VARCHAR(48) NOT NULL
        CHECK (effect_kind IN ('prepare_playable_state_fenced', 'commit_owner_authorized_handoff')),
    operation_tuple_digest CHAR(64) NOT NULL,
    payload_digest CHAR(64) NOT NULL,
    payload JSONB NOT NULL,
    state VARCHAR(20) NOT NULL
        CHECK (state IN ('pending', 'dispatched', 'retryable', 'ambiguous', 'acknowledged')),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    last_attempt_id UUID,
    last_dispatched_at TIMESTAMPTZ,
    last_outcome_code VARCHAR(64),
    retry_provenance TEXT,
    send_outcome_uncertain BOOLEAN,
    readback_identity TEXT,
    readback_payload JSONB,
    readback_digest CHAR(64),
    preparation_observation_payload JSONB,
    preparation_observation_digest CHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    acknowledged_at TIMESTAMPTZ,
    UNIQUE (operation_id, effect_id),
    UNIQUE (operation_id, effect_kind),
    CHECK (
        (readback_identity IS NULL AND readback_payload IS NULL AND readback_digest IS NULL)
        OR
        (readback_identity IS NOT NULL AND readback_payload IS NOT NULL AND readback_digest IS NOT NULL)
    ),
    CHECK ((state = 'acknowledged') = (acknowledged_at IS NOT NULL)),
    CONSTRAINT ck_release_outbox_non_pending_attempt
        CHECK (
            state = 'pending' OR (
                attempt_count > 0
                AND last_attempt_id IS NOT NULL
                AND last_attempt_id <> '00000000-0000-0000-0000-000000000000'::uuid
                AND last_dispatched_at IS NOT NULL
            )
        ),
    CONSTRAINT ck_release_outbox_retry_provenance_shape
        CHECK (
            retry_provenance IS NULL OR
            (state = 'retryable' AND retry_provenance IN ('local_no_send', 'owner_rejected', 'owner_closure'))
        ),
    CONSTRAINT ck_release_outbox_pending_outcome
        CHECK (
            state <> 'pending' OR (
                last_outcome_code IS NULL
                AND send_outcome_uncertain IS NOT TRUE
                AND readback_identity IS NULL
                AND readback_payload IS NULL
                AND readback_digest IS NULL
            )
        ),
    CONSTRAINT ck_release_outbox_preparation_observation
        CHECK (
            (preparation_observation_payload IS NULL AND preparation_observation_digest IS NULL)
            OR
            (preparation_observation_payload IS NOT NULL
                AND preparation_observation_digest IS NOT NULL
                AND effect_kind = 'prepare_playable_state_fenced'
                AND state = 'acknowledged')
        ),
    CONSTRAINT ck_release_outbox_pending_dispatch_timestamp
        CHECK (
            state <> 'pending' OR
            (attempt_count = 0 AND last_attempt_id IS NULL AND last_dispatched_at IS NULL)
        )
);

-- Keep the fresh-install lock boundary equivalent to the former attempt-closure migration.
-- [jooq ignore start]
LOCK TABLE recovery_control.initial_gameplay_release_outbox IN ACCESS EXCLUSIVE MODE;
-- [jooq ignore stop]

CREATE TABLE recovery_control.initial_gameplay_release_attempt_closure (
    outbox_id UUID NOT NULL
        REFERENCES recovery_control.initial_gameplay_release_outbox(outbox_id) ON DELETE RESTRICT,
    attempt_id UUID NOT NULL,
    attempt_ordinal INTEGER NOT NULL CHECK (attempt_ordinal > 0),
    readback_payload JSONB NOT NULL,
    readback_digest CHAR(64) NOT NULL,
    dispatched_at TIMESTAMPTZ NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL,
    preparation_refresh_after TIMESTAMPTZ NOT NULL,
    CHECK (recorded_at >= dispatched_at),
    CHECK (preparation_refresh_after >= recorded_at),
    PRIMARY KEY (outbox_id, attempt_id)
);

CREATE TABLE recovery_control.initial_gameplay_release_attempt_rejection (
    outbox_id UUID NOT NULL
        REFERENCES recovery_control.initial_gameplay_release_outbox(outbox_id) ON DELETE RESTRICT,
    attempt_id UUID NOT NULL,
    attempt_ordinal INTEGER NOT NULL CHECK (attempt_ordinal > 0),
    preparation_refresh_after TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (outbox_id, attempt_id)
);

CREATE TABLE recovery_control.initial_gameplay_release_attempt_local_no_send (
    outbox_id UUID NOT NULL
        REFERENCES recovery_control.initial_gameplay_release_outbox(outbox_id) ON DELETE RESTRICT,
    attempt_id UUID NOT NULL,
    attempt_ordinal INTEGER NOT NULL CHECK (attempt_ordinal > 0),
    dispatched_at TIMESTAMPTZ NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL CHECK (recorded_at >= dispatched_at),
    PRIMARY KEY (outbox_id, attempt_id, attempt_ordinal)
);

CREATE TABLE recovery_control.initial_gameplay_release_preparation_receipt (
    outbox_id UUID NOT NULL REFERENCES recovery_control.initial_gameplay_release_outbox(outbox_id),
    identity_digest CHAR(64) NOT NULL,
    PRIMARY KEY (outbox_id, identity_digest)
);

CREATE INDEX idx_initial_gameplay_release_outbox_pending
    ON recovery_control.initial_gameplay_release_outbox (created_at, outbox_id)
    WHERE state IN ('pending', 'retryable', 'dispatched', 'ambiguous');
