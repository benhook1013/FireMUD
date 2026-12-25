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

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$AND script='V1079__world_first_walk_registration.sql' AND success);$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1079 catalog installation guard';
    END IF;
    EXECUTE replace(original,anchor,$replacement$AND script='V1079__world_first_walk_registration.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1080'
        AND script='V1080__world_first_walk_launch_tuple.sql' AND success);$replacement$);
END;
$migration$;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1079','V1079__world_first_walk_registration.sql'$anchor$;
    history TEXT := $history$AND version IS DISTINCT FROM '1079'$history$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1
        OR (length(original)-length(replace(original,history,'')))/length(history)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1079 catalog migration fact and history exclusion';
    END IF;
    original := replace(original,history,history || $replacement$ AND version IS DISTINCT FROM '1080'$replacement$);
    original := replace(original,anchor,anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1080','V1080__world_first_walk_launch_tuple.sql'$replacement$);
    EXECUTE original;
END;
$migration$;
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
