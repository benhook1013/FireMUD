-- One consumed browser connect token authorizes at most one gameplay LOGIN (ADR 0029).
CREATE UNIQUE INDEX connect_token_issuance_operation_token_jti
    ON connect_token_issuance_operation (token_jti) WHERE token_jti IS NOT NULL;

CREATE TABLE connect_token_login_exchange (
    operation_id UUID PRIMARY KEY
        REFERENCES connect_token_issuance_operation(operation_id) ON DELETE RESTRICT,
    login_request_id UUID NOT NULL UNIQUE,
    exchanged_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
