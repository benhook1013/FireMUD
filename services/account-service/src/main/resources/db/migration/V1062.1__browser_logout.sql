-- The immutable operation belongs to one page's sign-in, including on response recovery.
ALTER TABLE connect_token_issuance_operation
    ADD COLUMN bootstrap_token_hash VARCHAR(64) CHECK (bootstrap_token_hash ~ '^[0-9a-f]{64}$'),
    ADD COLUMN browser_accept_until TIMESTAMPTZ;

-- Legacy compact receipts have neither field and cannot be used by the browser owner.
-- A browser receipt captures its sign-in once; a successful outcome captures its exact
-- bounded LOGIN acceptance time in the same terminal transition.
ALTER TABLE connect_token_issuance_operation
    ADD CONSTRAINT connect_token_browser_binding_shape CHECK (
        (bootstrap_token_hash IS NULL AND browser_accept_until IS NULL)
        OR (bootstrap_token_hash IS NOT NULL AND (
            (status = 'COMMITTED' AND browser_accept_until IS NOT NULL)
            OR (status <> 'COMMITTED' AND browser_accept_until IS NULL)
        ))
    );

-- [jooq ignore start]
CREATE FUNCTION connect_token_browser_binding_guard()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.bootstrap_token_hash IS DISTINCT FROM OLD.bootstrap_token_hash THEN
        RAISE EXCEPTION 'Connect bootstrap sign-in is immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.browser_accept_until IS DISTINCT FROM OLD.browser_accept_until
       AND NOT (OLD.status = 'PENDING' AND NEW.status = 'COMMITTED'
           AND OLD.browser_accept_until IS NULL AND NEW.browser_accept_until IS NOT NULL
           AND NEW.bootstrap_token_hash IS NOT NULL) THEN
        RAISE EXCEPTION 'Connect browser acceptance deadline is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER connect_token_browser_binding_mutation
BEFORE UPDATE ON connect_token_issuance_operation
FOR EACH ROW EXECUTE FUNCTION connect_token_browser_binding_guard();
-- [jooq ignore stop]

CREATE INDEX connect_token_by_bootstrap
    ON connect_token_issuance_operation (account_uuid, bootstrap_token_hash, browser_accept_until)
    WHERE bootstrap_token_hash IS NOT NULL;

-- One row fences all unspent LOGINs for this sign-in. Keep the exact retry and audit
-- evidence without retaining either the bootstrap bearer or a connect cookie.
CREATE TABLE browser_bootstrap_logout (
    token_hash VARCHAR(64) PRIMARY KEY CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    account_uuid UUID NOT NULL REFERENCES accounts(account_uuid) ON DELETE RESTRICT,
    bootstrap_jti UUID NOT NULL,
    request_id UUID NOT NULL,
    request_digest TEXT NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    action TEXT NOT NULL DEFAULT 'token_logout' CHECK (action = 'token_logout'),
    token_profile TEXT NOT NULL DEFAULT 'player-bootstrap' CHECK (token_profile = 'player-bootstrap'),
    issuance_fence BIGINT NOT NULL CHECK (issuance_fence > 0),
    source_version BIGINT NOT NULL CHECK (source_version > 0),
    started_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    committed_at TIMESTAMPTZ,
    confirmed_fence BIGINT CHECK (confirmed_fence > 0),
    confirmed_source_version BIGINT CHECK (confirmed_source_version > 0),
    CHECK (num_nonnulls(committed_at, confirmed_fence, confirmed_source_version) IN (0, 3)),
    UNIQUE (account_uuid, request_id)
);

CREATE INDEX browser_bootstrap_pending_logout ON browser_bootstrap_logout (token_hash)
    WHERE committed_at IS NULL;
