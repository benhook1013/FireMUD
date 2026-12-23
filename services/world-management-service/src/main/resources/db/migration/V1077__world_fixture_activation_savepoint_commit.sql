-- The receipt is stamped by World with the top-level XID even inside a savepoint.
-- V1076 still requires the exact OLD/NEW manifest to be consumed by the update.
-- The deferred check must use that same transaction identity, not the tuple's subtransaction xmin.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION world_require_run_owned_fixture_activation_commit()
RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${serviceSchema}"
AS $$
BEGIN
    IF NEW.activation_inserted_full_xid IS DISTINCT FROM pg_current_xact_id()
        OR NOT EXISTS (
        SELECT 1 FROM "${serviceSchema}".world_instance w
        WHERE w.id = NEW.world_instance_id
            AND w.canonical_authority_kind = 'RUN_OWNED_FIXTURE'
            AND w.canonical_game_instance_id = NEW.canonical_game_instance_id
            AND w.run_owned_fixture_binding_sha256 = NEW.fixture_binding_sha256
            AND w.run_owned_fixture_preparing_lifecycle_epoch = NEW.expected_lifecycle_epoch
            AND w.status = 'ACTIVE'
            AND w.lifecycle_epoch = NEW.result_lifecycle_epoch
            AND w.row_version = NEW.result_row_version) THEN
        RAISE EXCEPTION 'Run-owned fixture activation receipt did not commit its exact ACTIVE CAS'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$AND script='V1076__world_fixture_activation_execution_manifest.sql' AND success);$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1076 catalog installation guard';
    END IF;
    EXECUTE replace(original,anchor,$replacement$AND script='V1076__world_fixture_activation_execution_manifest.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1077'
        AND script='V1077__world_fixture_activation_savepoint_commit.sql' AND success);$replacement$);
END;
$migration$;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1076','V1076__world_fixture_activation_execution_manifest.sql'$anchor$;
    history TEXT := $history$AND version IS DISTINCT FROM '1076'$history$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1
        OR (length(original)-length(replace(original,history,'')))/length(history)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1076 catalog migration fact and history exclusion';
    END IF;
    original := replace(original,history,history || $replacement$ AND version IS DISTINCT FROM '1077'$replacement$);
    original := replace(original,anchor,anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1077','V1077__world_fixture_activation_savepoint_commit.sql'$replacement$);
    EXECUTE original;
END;
$migration$;

INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
