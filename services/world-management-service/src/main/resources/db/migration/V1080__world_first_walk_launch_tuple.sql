-- The playable-dev launch tuple is version 2 of postAuthorizationExecutionTuple. World accepts it
-- wherever version 1 was, but only when it names the exact playable-dev Game Session workload.
-- [jooq ignore start]
DO $migration$
DECLARE original TEXT;
    anchor CONSTANT TEXT := $anchor$OR tuple_value->>'tupleSchemaVersion' IS DISTINCT FROM '1'$anchor$;
BEGIN
    SELECT pg_get_functiondef(
        '"${serviceSchema}".world_validate_canonical_instance_execution_input(text,text,bytea,uuid,bigint,uuid,bigint,uuid)'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original) - length(replace(original, anchor, ''))) / length(anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exact prior StartSession tuple version check';
    END IF;
    EXECUTE replace(original, anchor,
        $guard$OR NOT (tuple_value->>'tupleSchemaVersion' IS NOT DISTINCT FROM '1'
            OR (tuple_value->>'tupleSchemaVersion' IS NOT DISTINCT FROM '2'
                AND tuple_value#>>'{authenticatedWorkloadIdentity,uri}' IS NOT DISTINCT FROM
                    'spiffe://firemud/ns/playable-dev/sa/game-session-service'
                AND tuple_value#>>'{scope,targetNamespace}' IS NOT DISTINCT FROM 'playable-dev'))$guard$);
END;
$migration$;
-- [jooq ignore stop]
