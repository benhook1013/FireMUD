-- Allocate a World-owned operational identity for fresh fixture regions in the existing
-- authenticated PREPARING owner transaction. Retained preparations replay without backfill.
-- [jooq ignore start]
DO $migration$
DECLARE
    original TEXT;
    materializer REGPROCEDURE :=
        '"${serviceSchema}".world_materialize_run_owned_fixed_preset(text,text,bigint,bigint)'::REGPROCEDURE;
    materializer_identity JSONB;
    declaration_anchor TEXT := $anchor$    runtime_region_uuid UUID;$anchor$;
    declaration_replacement TEXT := $replacement$    runtime_region_uuid UUID;
    operational_region_uuid UUID;$replacement$;
    allocation_anchor TEXT := $anchor$    runtime_region_uuid := gen_random_uuid();
    runtime_region := jsonb_populate_record$anchor$;
    allocation_replacement TEXT := $replacement$    runtime_region_uuid := gen_random_uuid();
    operational_region_uuid := gen_random_uuid();
    WHILE operational_region_uuid = runtime_region_uuid LOOP
        operational_region_uuid := gen_random_uuid();
    END LOOP;
    runtime_region := jsonb_populate_record$replacement$;
    row_anchor TEXT := $anchor$            'version',0,'canonical_region_instance_id',runtime_region_uuid));$anchor$;
    row_replacement TEXT := $replacement$            'version',0,'canonical_region_instance_id',runtime_region_uuid,
            'operational_region_id',operational_region_uuid));$replacement$;
BEGIN
    SELECT pg_get_functiondef(p.oid),
        jsonb_build_array(p.proowner, p.prosecdef, p.proacl::TEXT, p.proconfig)
        INTO STRICT original, materializer_identity
    FROM pg_proc p
    WHERE p.oid = materializer AND p.prosecdef
        AND NOT EXISTS (
            SELECT 1 FROM aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) acl
            WHERE acl.grantee = 0 AND acl.privilege_type = 'EXECUTE'
        );
    IF (length(original)-length(replace(original,declaration_anchor,'')))/length(declaration_anchor) <> 1
        OR (length(original)-length(replace(original,allocation_anchor,'')))/length(allocation_anchor) <> 1
        OR (length(original)-length(replace(original,row_anchor,'')))/length(row_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one fresh fixed-preset region allocation';
    END IF;
    original := replace(original, declaration_anchor, declaration_replacement);
    original := replace(original, allocation_anchor, allocation_replacement);
    original := replace(original, row_anchor, row_replacement);
    EXECUTE original;
    IF NOT EXISTS (
        SELECT 1 FROM pg_proc p
        WHERE p.oid = materializer
            AND jsonb_build_array(p.proowner, p.prosecdef, p.proacl::TEXT, p.proconfig)
                = materializer_identity
    ) THEN
        RAISE EXCEPTION 'Fixed-preset materializer owner, ACL or execution settings changed';
    END IF;
END;
$migration$;

DO $migration$
DECLARE
    installed_definition TEXT;
    catalog_definition TEXT;
    installed_anchor TEXT := $anchor$AND script='V1070.6__world_run_owned_fixture_committed_cleanup.sql' AND success);$anchor$;
    history_anchor TEXT := $anchor$AND version IS DISTINCT FROM '1070.5' AND version IS DISTINCT FROM '1070.6'$anchor$;
    marker_anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1070.6','V1070.6__world_run_owned_fixture_committed_cleanup.sql'$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT installed_definition;
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT catalog_definition;
    IF (length(installed_definition)-length(replace(installed_definition,installed_anchor,'')))/length(installed_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,history_anchor,'')))/length(history_anchor) <> 1
        OR (length(catalog_definition)-length(replace(catalog_definition,marker_anchor,'')))/length(marker_anchor) <> 1 THEN
        RAISE EXCEPTION 'Expected exactly one World V1070.6 catalog installation marker and history predicate';
    END IF;
    EXECUTE replace(installed_definition, installed_anchor, $replacement$AND script='V1070.6__world_run_owned_fixture_committed_cleanup.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1070.7'
        AND script='V1070.7__world_run_owned_fixed_preset_operational_region.sql' AND success);$replacement$);
    catalog_definition := replace(catalog_definition, history_anchor,
        $replacement$AND version IS DISTINCT FROM '1070.5' AND version IS DISTINCT FROM '1070.6' AND version IS DISTINCT FROM '1070.7'$replacement$);
    EXECUTE replace(catalog_definition, marker_anchor, marker_anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1070.7','V1070.7__world_run_owned_fixed_preset_operational_region.sql'$replacement$);
END;
$migration$;

INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
