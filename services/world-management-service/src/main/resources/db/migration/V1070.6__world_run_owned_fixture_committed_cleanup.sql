-- [jooq ignore start]
-- Require previously committed trusted fixture input before new topology effects.
-- Preserve earlier migration, epoch, snapshot and acknowledgement bytes.
DO $migration$
DECLARE
    cleanup_definition TEXT;
    installed_definition TEXT;
    catalog_definition TEXT;
    cleanup_anchor TEXT := $anchor$    IF EXISTS (SELECT 1 FROM initial_admission_bind_hold h$anchor$;
    installed_anchor TEXT := $anchor$AND script='V1070.5__world_run_owned_fixture_finish_termination.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070.4' AND version IS DISTINCT FROM '1070.5'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070.5','V1070.5__world_run_owned_fixture_finish_termination.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_cleanup_run_owned_fixed_preset(uuid,varchar,uuid,uuid,varchar,bigint,varchar,bigint,varchar,bigint,bigint)'::REGPROCEDURE)
        INTO STRICT cleanup_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(cleanup_definition)-length(replace(cleanup_definition,cleanup_anchor,'')))/length(cleanup_anchor) <> 1
        OR (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World fixture cleanup splice and V1070.5 catalog lineage anchors';
    END IF;
    EXECUTE replace(cleanup_definition, cleanup_anchor, $replacement$    -- Retained acknowledgements above are exact replays, not new effects.
    -- A fresh cleanup requires the trusted begin-termination transaction to have committed.
    IF NOT EXISTS (
        SELECT 1 FROM world_fixture_termination_intent i
        WHERE i.world_instance_id=lifecycle.id AND i.canonical_game_instance_id=p_instance
            AND i.termination_request_id=p_request AND i.expected_lifecycle_epoch+1=p_epoch
            AND i.expected_row_version+1=lifecycle.row_version
            AND i.registry_revision=frozen.registry_revision AND i.artifact_digest=frozen.artifact_digest
            AND i.evidence_inserted_full_xid<>pg_current_xact_id()
    ) THEN
        RAISE EXCEPTION 'Committed World fixture termination intent required for cleanup' USING ERRCODE='23514';
    END IF;

$replacement$ || cleanup_anchor);
    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070.5__world_run_owned_fixture_finish_termination.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.6'
        AND script='V1070.6__world_run_owned_fixture_committed_cleanup.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070.4' AND version IS DISTINCT FROM '1070.5' AND version IS DISTINCT FROM '1070.6'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.6','V1070.6__world_run_owned_fixture_committed_cleanup.sql'$replacement$);
END;
$migration$;

INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
