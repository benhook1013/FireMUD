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

CREATE FUNCTION gs_guard_ordinary_first_walk_launch()
RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = pg_catalog
AS $$
BEGIN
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
    'Original ordinary launch selectors and tuple, exact World activation input and terminal receipt. Resume evidence for one operator operation; never a new launch, claim or admission authority.');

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
