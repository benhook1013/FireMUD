-- playable-dev only: a creator's held LAUNCH_FIRST_WALK operation may be redeemed by Game Session.
-- The Logging and Admin issuance path keeps its original constraints. Nothing here enables a launch.
ALTER TABLE account_dev_operator_operations ALTER COLUMN kind TYPE VARCHAR(32);

-- [jooq ignore start]
CREATE FUNCTION account_first_walk_replace_check(
    target_table REGCLASS, marker TEXT, expected_count INTEGER
) RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE constraint_name NAME; dropped INTEGER := 0;
BEGIN
    FOR constraint_name IN SELECT conname FROM pg_constraint
        WHERE conrelid = target_table AND contype = 'c'
            AND position(marker IN pg_get_constraintdef(oid)) > 0
    LOOP
        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', target_table, constraint_name);
        dropped := dropped + 1;
    END LOOP;
    IF dropped <> expected_count THEN
        RAISE EXCEPTION 'Expected exact prior check constraints on %', target_table;
    END IF;
END;
$$;
SELECT account_first_walk_replace_check(
    'account_dev_operator_operations'::REGCLASS, 'ASSIGN_PRESEEDED', 2);
SELECT account_first_walk_replace_check(
    'account_start_session_operator_authorizations'::REGCLASS, 'logging-admin-service', 1);
SELECT account_first_walk_replace_check(
    'account_start_session_authority_captures'::REGCLASS, 'logging-admin-service', 1);
DROP FUNCTION account_first_walk_replace_check(REGCLASS, TEXT, INTEGER);

ALTER TABLE account_dev_operator_operations
    ADD CONSTRAINT account_dev_operator_operations_target_shape CHECK (
        (kind = 'CREATE_DRAFT' AND target_account_uuid IS NULL AND target_version_uuid IS NULL)
        OR (kind = 'ASSIGN_PRESEEDED' AND target_account_uuid IS NOT NULL
            AND target_version_uuid IS NOT NULL)
        OR (kind = 'LAUNCH_FIRST_WALK' AND target_account_uuid IS NULL
            AND target_version_uuid IS NOT NULL));

ALTER TABLE account_start_session_operator_authorizations
    ADD CONSTRAINT account_start_session_operator_authorizations_issuer CHECK (
        issuance_workload_uri ~ '^spiffe://firemud/ns/([a-z0-9]|[a-z0-9][a-z0-9-]{0,61}[a-z0-9])/sa/logging-admin-service$'
        OR (issuance_workload_uri = 'spiffe://firemud/ns/playable-dev/sa/game-session-service'
            AND reservation_claim_fence = 1
            AND control_plane_request_id = 'first-walk-launch-' || reservation_owner_id::TEXT));

ALTER TABLE account_start_session_authority_captures
    ADD CONSTRAINT account_start_session_authority_captures_issuer CHECK (
        logging_workload_uri ~ '^spiffe://firemud/ns/[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?/sa/logging-admin-service$'
        OR (logging_workload_uri = 'spiffe://firemud/ns/playable-dev/sa/game-session-service'
            AND reservation_claim_fence = 1
            AND control_plane_request_id = 'first-walk-launch-' || reservation_owner_id::TEXT));

-- Game Session never issues for itself: its row needs the creator's own unexpired, unsettled hold.
CREATE FUNCTION account_first_walk_launch_custody_guard() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE tuple_value JSONB; now_millis BIGINT;
BEGIN
    tuple_value := convert_from(NEW.pre_authorization_tuple, 'UTF8')::JSONB;
    now_millis := floor(extract(epoch FROM clock_timestamp()) * 1000)::BIGINT;
    IF NOT EXISTS (
        SELECT 1 FROM account_dev_operator_operations held
        WHERE held.operator_operation_id = NEW.reservation_owner_id
            AND held.kind = 'LAUNCH_FIRST_WALK'
            AND held.actor_account_uuid::TEXT = tuple_value#>>'{actor,accountId}'
            AND held.tenant_uuid::TEXT = tuple_value#>>'{scope,tenantId}'
            AND tuple_value#>>'{scope,targetNamespace}' = 'playable-dev'
            AND held.valid_before_epoch_millis > now_millis
            AND NOT EXISTS (SELECT 1 FROM account_dev_operator_settlements settled
                WHERE settled.operator_operation_id = held.operator_operation_id)) THEN
        RAISE EXCEPTION 'Launch authorization requires the exact current creator operation'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_first_walk_launch_custody_guard
    BEFORE INSERT ON account_start_session_operator_authorizations
    FOR EACH ROW
    WHEN (NEW.issuance_workload_uri = 'spiffe://firemud/ns/playable-dev/sa/game-session-service')
    EXECUTE FUNCTION account_first_walk_launch_custody_guard();

-- The separately versioned launch tuple is accepted wherever version 1 was, but only when it names
-- the exact playable-dev Game Session workload.
DO $migration$
DECLARE original TEXT; signature REGPROCEDURE;
    anchor CONSTANT TEXT := $anchor$OR tuple_value->>'tupleSchemaVersion' IS DISTINCT FROM '1'$anchor$;
BEGIN
    FOREACH signature IN ARRAY ARRAY[
        'account_start_session_world_participation_validate_input(text,text,bytea,text,uuid,text,uuid)'::REGPROCEDURE,
        'account_start_session_world_participation_insert_guard()'::REGPROCEDURE]
    LOOP
        SELECT pg_get_functiondef(signature) INTO STRICT original;
        IF (length(original) - length(replace(original, anchor, ''))) / length(anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact prior StartSession tuple version check in %', signature;
        END IF;
        EXECUTE replace(original, anchor,
            $guard$OR NOT (tuple_value->>'tupleSchemaVersion' IS NOT DISTINCT FROM '1'
            OR (tuple_value->>'tupleSchemaVersion' IS NOT DISTINCT FROM '2'
                AND tuple_value#>>'{authenticatedWorkloadIdentity,uri}' IS NOT DISTINCT FROM
                    'spiffe://firemud/ns/playable-dev/sa/game-session-service'
                AND tuple_value#>>'{scope,targetNamespace}' IS NOT DISTINCT FROM 'playable-dev'))$guard$);
    END LOOP;
END;
$migration$;
-- [jooq ignore stop]
