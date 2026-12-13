-- The controlled Account owner must explicitly seed this singleton. No deployment or key
-- configuration is inferred from creating these tables.
CREATE TABLE account_credential_admission_generation (
    singleton BOOLEAN PRIMARY KEY CHECK (singleton),
    policy_scope VARCHAR(64) NOT NULL CHECK (policy_scope ~ '^[a-z0-9][a-z0-9_-]{0,63}$'),
    digest_key_id VARCHAR(64) NOT NULL CHECK (digest_key_id ~ '^[a-z0-9][a-z0-9_-]{0,63}$'),
    window_millis BIGINT NOT NULL CHECK (window_millis BETWEEN 1 AND 9007199254740991),
    UNIQUE (singleton, policy_scope, digest_key_id, window_millis)
);

-- Set only from confirmed observations of the same Redis authority. Once this moves forward,
-- a later local or Redis wall-clock step back cannot readmit into the retired interval.
CREATE TABLE account_credential_admission_window_floor (
    singleton BOOLEAN PRIMARY KEY CHECK (singleton),
    window_start_ms BIGINT NOT NULL CHECK (window_start_ms BETWEEN 0 AND 9007199254740991),
    generation_scope VARCHAR(64) NOT NULL,
    generation_key_id VARCHAR(64) NOT NULL,
    generation_window_millis BIGINT NOT NULL,
    FOREIGN KEY (singleton, generation_scope, generation_key_id, generation_window_millis)
        REFERENCES account_credential_admission_generation
            (singleton, policy_scope, digest_key_id, window_millis)
);

-- Pending and settling obligations share one fixed, physically enforced inventory.
CREATE TABLE account_credential_admission_reservations (
    slot INTEGER PRIMARY KEY CHECK (slot BETWEEN 1 AND 4096),
    candidate_key VARCHAR(150) NOT NULL UNIQUE CHECK (candidate_key ~ '^rsh-v2-[a-z0-9][a-z0-9_-]{0,63}-[0-9a-f]{64}$'),
    lease_token UUID NOT NULL UNIQUE,
    state VARCHAR(8) NOT NULL CHECK (state IN ('HELD', 'SETTLING')),
    lease_until TIMESTAMPTZ NOT NULL,
    window_start_ms BIGINT NOT NULL CHECK (window_start_ms >= 0),
    bucket_expiry_ms BIGINT NOT NULL CHECK (bucket_expiry_ms > window_start_ms),
    settlement_facts TEXT NOT NULL CHECK (octet_length(settlement_facts) BETWEEN 1 AND 4096),
    generation_singleton BOOLEAN NOT NULL DEFAULT TRUE CHECK (generation_singleton),
    generation_scope VARCHAR(64) NOT NULL,
    generation_key_id VARCHAR(64) NOT NULL,
    generation_window_millis BIGINT NOT NULL,
    FOREIGN KEY (generation_singleton, generation_scope, generation_key_id, generation_window_millis)
        REFERENCES account_credential_admission_generation (singleton, policy_scope, digest_key_id, window_millis)
);

CREATE INDEX account_credential_admission_reservations_expiry_idx
    ON account_credential_admission_reservations (lease_until, slot);

COMMENT ON TABLE account_credential_admission_reservations IS
    'Controlled credential admission leases, no raw credential or account lookup. No automatic generation cutover.';
