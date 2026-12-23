-- Authorize fresh fixture placement only from its immutable, placement-aware launch contract.
-- [jooq ignore start]
CREATE FUNCTION world_fixture_placement_cleanup_launch_authorized(
    p_instance UUID, p_namespace VARCHAR)
RETURNS BOOLEAN LANGUAGE SQL STABLE
SET search_path = pg_catalog, "${serviceSchema}"
AS $$
    SELECT EXISTS (
        SELECT 1 FROM world_runtime_required_owner_snapshot launch
        JOIN world_runtime_installation_registration artifact
          ON artifact.revision=launch.registry_revision
         AND artifact.artifact_digest=launch.artifact_digest
         AND artifact.target_namespace=launch.target_namespace
        WHERE launch.canonical_game_instance_id=p_instance
          AND launch.target_namespace=p_namespace
          AND launch.required_owners=world_runtime_required_owners(artifact.artifact_bytes)
          AND (SELECT count(*) FROM jsonb_array_elements(launch.required_owners) member
               WHERE member->>'ownerId'='world-management-service')=1
          AND EXISTS (
            SELECT 1 FROM jsonb_array_elements(launch.required_owners) member
            CROSS JOIN LATERAL jsonb_array_elements(member->'catalogSources') source
            JOIN world_runtime_family_catalog_epoch catalog
              ON catalog.catalog_epoch::TEXT=source->>'epoch'
             AND catalog.catalog_digest=source->>'digest'
            WHERE member->>'ownerId'='world-management-service'
              AND member->>'containerKind'='APPLICATION'
              AND member->>'workloadName'='world-management-service'
              AND member->>'containerName'='world-management-service'
              AND source->>'contract'='world-runtime-family-catalog/v1'
              AND (SELECT array_agg(family->>'familyId' ORDER BY family->>'familyId' COLLATE "C")
                   FROM jsonb_array_elements(member->'families') family
                   WHERE family->>'catalogSourceId'=source->>'sourceId'
                     AND family->>'replacementClass'='S3'
                     AND family->'cleanupContract'=jsonb_build_object(
                         'operation','world-cleanup-run-owned-fixed-preset/v2',
                         'requestIdentity','world-runtime-termination-snapshot/v1',
                         'acknowledgement','world-run-owned-fixed-preset-cleanup-ack/v2',
                         'retention','world-run-owned-fixed-preset-retain-fenced-placement/v2'))
                  = ARRAY['character_location','region_instance','room_instance',
                          'room_instance_exit','world_instance','zone_instance']
              AND jsonb_array_length(member->'families')=6
          )
    );
$$;
REVOKE ALL ON FUNCTION world_fixture_placement_cleanup_launch_authorized(UUID, VARCHAR) FROM PUBLIC;

-- Keep the original association/lifecycle locks and every existing placement guard.
DO $migration$
DECLARE
    definition TEXT;
    anchor TEXT := $anchor$    -- Both closed objects have only flat JSON scalar fields.$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_validate_fixture_initial_location(jsonb,bytea,bigint)'::REGPROCEDURE)
        INTO STRICT definition;
    IF (length(definition)-length(replace(definition,anchor,'')))/length(anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one fixture placement launch guard anchor';
    END IF;
    EXECUTE replace(definition, anchor, $replacement$    IF NOT world_fixture_placement_cleanup_launch_authorized(
        a.canonical_game_instance_id, a.canonical_target_namespace) THEN
        RAISE EXCEPTION 'Fixture placement requires its frozen placement-aware World cleanup contract'
            USING ERRCODE='23514';
    END IF;

$replacement$ || anchor);
END;
$migration$;

DO $migration$
DECLARE
    installed_definition TEXT;
    catalog_definition TEXT;
    installed_anchor TEXT := $anchor$AND script='V1070.9__world_run_owned_fixture_placement_cleanup.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070.5' AND version IS DISTINCT FROM '1070.6' AND version IS DISTINCT FROM '1070.7' AND version IS DISTINCT FROM '1070.8' AND version IS DISTINCT FROM '1070.9'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070.9','V1070.9__world_run_owned_fixture_placement_cleanup.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World V1070.9 catalog installation marker and history predicate';
    END IF;
    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070.9__world_run_owned_fixture_placement_cleanup.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.10'
        AND script='V1070.10__world_fixture_placement_launch_cleanup_guard.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070.5' AND version IS DISTINCT FROM '1070.6' AND version IS DISTINCT FROM '1070.7' AND version IS DISTINCT FROM '1070.8' AND version IS DISTINCT FROM '1070.9' AND version IS DISTINCT FROM '1070.10'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.10','V1070.10__world_fixture_placement_launch_cleanup_guard.sql'$replacement$);
END;
$migration$;

INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
