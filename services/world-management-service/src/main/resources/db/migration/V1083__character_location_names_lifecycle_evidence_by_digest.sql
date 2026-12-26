-- A character's position keeps only the digest of the lifecycle evidence it was first placed with. The
-- evidence itself is already kept once, in the placement's operation row, and is checked there. Moving a
-- character no longer rewrites a copy of it.
-- [jooq ignore start]
DO $migration$
DECLARE
    definition TEXT;
    patch RECORD;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_guard_initial_character_location()'::REGPROCEDURE)
        INTO STRICT definition;
    FOR patch IN SELECT * FROM (VALUES
        ($anchor$        IF NEW.initial_lifecycle_evidence_bytes IS DISTINCT FROM operation_row.original_lifecycle_evidence_bytes THEN
            RAISE EXCEPTION 'Fixture location differs from its retained lifecycle bytes' USING ERRCODE = '23514';
        END IF;
$anchor$, $replacement$$replacement$),
        ($anchor$            request, NEW.initial_lifecycle_evidence_bytes, NEW.world_instance_id);$anchor$, $replacement$            request, operation_row.original_lifecycle_evidence_bytes, NEW.world_instance_id);$replacement$),
        ($anchor$lifecycle := convert_from(NEW.initial_lifecycle_evidence_bytes, 'UTF8')::JSONB;$anchor$, $replacement$lifecycle := convert_from(operation_row.original_lifecycle_evidence_bytes, 'UTF8')::JSONB;$replacement$),
        ($anchor$encode(sha256(NEW.initial_lifecycle_evidence_bytes), 'hex')$anchor$, $replacement$encode(sha256(operation_row.original_lifecycle_evidence_bytes), 'hex')$replacement$)
    ) AS edits(anchor, replacement) LOOP
        IF (length(definition) - length(replace(definition, patch.anchor, ''))) / length(patch.anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact world_guard_initial_character_location evidence expression';
        END IF;
        definition := replace(definition, patch.anchor, patch.replacement);
    END LOOP;
    EXECUTE definition;

    SELECT pg_get_functiondef(p.oid) INTO STRICT definition
    FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = '${serviceSchema}' AND p.proname = 'world_fixture_placement_cleanup_disposition';
    FOR patch IN SELECT * FROM (VALUES
        ($anchor$        OR location_row.initial_lifecycle_evidence_bytes IS DISTINCT FROM operation_row.original_lifecycle_evidence_bytes
$anchor$, $replacement$$replacement$),
        ($anchor$encode(sha256(location_row.initial_lifecycle_evidence_bytes), 'hex')$anchor$, $replacement$encode(sha256(operation_row.original_lifecycle_evidence_bytes), 'hex')$replacement$)
    ) AS edits(anchor, replacement) LOOP
        IF (length(definition) - length(replace(definition, patch.anchor, ''))) / length(patch.anchor) <> 1 THEN
            RAISE EXCEPTION 'Expected exact world_fixture_placement_cleanup_disposition evidence expression';
        END IF;
        definition := replace(definition, patch.anchor, patch.replacement);
    END LOOP;
    EXECUTE definition;
END;
$migration$;
-- [jooq ignore stop]

ALTER TABLE character_location DROP COLUMN initial_lifecycle_evidence_bytes;
