-- One ordinary first-walk launch keeps its selectors, the exact World activation input it is about
-- to send, and its terminal receipt. No existing table retains the activation input: World's
-- PREPARING evidence cannot be read again once the instance is ACTIVE, so a lost activation reply
-- could otherwise not be repeated exactly.
-- [jooq ignore start]
CREATE TABLE game_session_ordinary_first_walk_launch (
    operator_operation_id UUID PRIMARY KEY
        CHECK (operator_operation_id <> '00000000-0000-0000-0000-000000000000'::UUID),
    target_namespace VARCHAR(63) NOT NULL CHECK (target_namespace = 'playable-dev'),
    control_plane_request_id VARCHAR(128) NOT NULL UNIQUE
        CHECK (control_plane_request_id = 'first-walk-launch-' || operator_operation_id::TEXT),
    request_bytes BYTEA NOT NULL CHECK (octet_length(request_bytes) BETWEEN 1 AND 4096),
    original_tuple_bytes BYTEA NOT NULL CHECK (octet_length(original_tuple_bytes) > 0),
    owner_attempt_id UUID NOT NULL UNIQUE,
    owner_fence BIGINT NOT NULL CHECK (owner_fence > 0),
    activation_input_bytes BYTEA
        CHECK (octet_length(activation_input_bytes) BETWEEN 1 AND 68157440),
    receipt_bytes BYTEA CHECK (octet_length(receipt_bytes) BETWEEN 1 AND 4096),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK (receipt_bytes IS NULL OR activation_input_bytes IS NOT NULL)
);

-- The permanent answer for a creator's launch permission that expired without a launch. Account
-- releases its hold only on this row or on the launch's receipt, and either one excludes the other.
CREATE TABLE game_session_refused_first_walk_launch (
    operator_operation_id UUID PRIMARY KEY
        CHECK (operator_operation_id <> '00000000-0000-0000-0000-000000000000'::UUID),
    request_digest VARCHAR(71) NOT NULL CHECK (request_digest ~ '^sha256:[0-9a-f]{64}$'),
    grant_digest VARCHAR(71) NOT NULL CHECK (grant_digest ~ '^sha256:[0-9a-f]{64}$'),
    expired_grant_epoch_millis BIGINT NOT NULL CHECK (expired_grant_epoch_millis > 0),
    -- Account's statement, from World's own terminal, that the instance can never become ACTIVE.
    activation_excluded BOOLEAN NOT NULL,
    refused_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE FUNCTION gs_guard_refused_first_walk_launch()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    request_id CONSTANT TEXT := 'first-walk-launch-' || NEW.operator_operation_id::TEXT;
    attempt_ended BOOLEAN; launch game_session_ordinary_first_walk_launch%ROWTYPE;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'First-walk launch refusal is retained' USING ERRCODE = '55000';
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'First-walk launch refusal requires READ COMMITTED' USING ERRCODE = '55000';
    END IF;
    IF NEW.expired_grant_epoch_millis > floor(extract(epoch FROM clock_timestamp()) * 1000) THEN
        RAISE EXCEPTION 'An unexpired launch permission cannot be refused' USING ERRCODE = '55000';
    END IF;
    -- The same order as opening a launch: its original attempt, then the operation.
    SELECT lease_expires_at <= clock_timestamp() INTO attempt_ended
        FROM game_session_start_session_operator_attempt
        WHERE target_namespace = 'playable-dev' AND control_plane_request_id = request_id
        FOR UPDATE;
    PERFORM pg_advisory_xact_lock(hashtextextended(request_id, 0));
    SELECT * INTO launch FROM game_session_ordinary_first_walk_launch
        WHERE operator_operation_id = NEW.operator_operation_id;
    -- An opened launch reaches World's activation only by retaining its input, which this refusal
    -- blocks. Once retained it may have been sent, so World must have excluded it.
    IF FOUND AND (attempt_ended IS NOT TRUE
        OR launch.receipt_bytes IS NOT NULL
        OR (launch.activation_input_bytes IS NOT NULL AND NOT NEW.activation_excluded)) THEN
        RAISE EXCEPTION 'A started launch cannot be refused' USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_guard_refused_first_walk_launch_row
    BEFORE INSERT OR UPDATE OR DELETE ON game_session_refused_first_walk_launch
    FOR EACH ROW EXECUTE FUNCTION gs_guard_refused_first_walk_launch();
CREATE TRIGGER gs_guard_refused_first_walk_launch_truncate
    BEFORE TRUNCATE ON game_session_refused_first_walk_launch
    FOR EACH STATEMENT EXECUTE FUNCTION gs_guard_refused_first_walk_launch();

CREATE FUNCTION gs_guard_ordinary_first_walk_launch()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP IN ('INSERT', 'UPDATE') THEN
        PERFORM pg_advisory_xact_lock(hashtextextended(NEW.control_plane_request_id, 0));
        IF EXISTS (SELECT 1 FROM game_session_refused_first_walk_launch
            WHERE operator_operation_id = NEW.operator_operation_id) THEN
            RAISE EXCEPTION 'A refused launch can never run' USING ERRCODE = '55000';
        END IF;
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.activation_input_bytes IS NULL AND NEW.receipt_bytes IS NULL THEN
            RETURN NEW;
        END IF;
    ELSIF TG_OP = 'UPDATE' THEN
        IF (to_jsonb(OLD) - ARRAY['activation_input_bytes','receipt_bytes'])
                = (to_jsonb(NEW) - ARRAY['activation_input_bytes','receipt_bytes'])
            AND ((OLD.activation_input_bytes IS NULL AND NEW.activation_input_bytes IS NOT NULL
                    AND OLD.receipt_bytes IS NULL AND NEW.receipt_bytes IS NULL)
                OR (OLD.activation_input_bytes = NEW.activation_input_bytes
                    AND OLD.receipt_bytes IS NULL AND NEW.receipt_bytes IS NOT NULL)) THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'Ordinary first-walk launch evidence is retained'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER gs_guard_ordinary_first_walk_launch_row
    BEFORE INSERT OR UPDATE OR DELETE ON game_session_ordinary_first_walk_launch
    FOR EACH ROW EXECUTE FUNCTION gs_guard_ordinary_first_walk_launch();
CREATE TRIGGER gs_guard_ordinary_first_walk_launch_truncate
    BEFORE TRUNCATE ON game_session_ordinary_first_walk_launch
    FOR EACH STATEMENT EXECUTE FUNCTION gs_guard_ordinary_first_walk_launch();

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_ordinary_first_walk_launch','game_session_ordinary_first_walk_launch','CONTROL','NOT_PAYLOAD',
    'CONTROL_ONLY','OWNER_POLICY_RETAINED',
    'Original ordinary launch selectors and tuple, exact World activation input and terminal receipt. Resume evidence for one operator operation; never a new launch, claim or admission authority.'),
    ('game_session_refused_first_walk_launch','game_session_refused_first_walk_launch','CONTROL','NOT_PAYLOAD',
    'CONTROL_ONLY','OWNER_POLICY_RETAINED',
    'Permanent refusal of one expired launch permission. It lets Account release that hold and never permits a launch.');

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    -- Both exact history verification and canonical catalog facts derive from this registry.
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    original := $needle$        ('1078','V1078__retain_canonical_move_admission.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1090','V1090__retain_ordinary_first_walk_launch.sql');$entry$;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog installer registry'; END IF;
    EXECUTE replace(definition,original,replacement);
END;
$migration$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
