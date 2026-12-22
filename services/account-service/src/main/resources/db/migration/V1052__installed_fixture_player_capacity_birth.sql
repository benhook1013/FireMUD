-- Keep the V1048 same-transaction, no-active-membership and immutable birth guards.
-- Account verifies the pinned installed capability before recording its exact digest.
ALTER TABLE account_run_owned_fixture_capacity_birth
    ADD COLUMN installed_capability_digest VARCHAR(71);

-- PostgreSQL assigns the original anonymous scope constraint its physical name.
-- [jooq ignore start]
ALTER TABLE account_run_owned_fixture_capacity_birth
    DROP CONSTRAINT account_run_owned_fixture_capacity_birth_check;

ALTER TABLE account_run_owned_fixture_capacity_birth
    ADD CONSTRAINT account_run_owned_fixture_capacity_run_scope CHECK (
        (installed_capability_digest IS NULL AND (
            compose_project = 'firemud-smoke-' || run_id
            OR (run_id ~ '^gha-[0-9a-f]{64}$' AND compose_project ~ '^smoke-full-[0-9]+-[0-9]+$')
        ))
        OR (installed_capability_digest IS NOT NULL
            AND installed_capability_digest ~ '^sha256:[0-9a-f]{64}$'
            AND run_id ~ '^firemud-play-[0-9a-f]{8}$'
            AND compose_project = run_id)
    );
-- [jooq ignore stop]
