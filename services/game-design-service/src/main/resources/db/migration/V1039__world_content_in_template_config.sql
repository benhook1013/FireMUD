-- A template configuration may hold the content that its world was built from.
-- [jooq ignore start]
CREATE OR REPLACE FUNCTION template_config_supported(config_json TEXT, base_id UUID) RETURNS BOOLEAN AS $$
DECLARE cfg JSONB := config_json::JSONB; input JSONB;
BEGIN
    IF NOT template_config_unique_json(config_json::JSON)
        OR (SELECT count(*) FROM jsonb_object_keys(cfg - 'content')) <> 7
        OR (cfg ? 'content' AND jsonb_typeof(cfg->'content') IS DISTINCT FROM 'object')
        OR config_json::JSON->>'schemaVersion' IS DISTINCT FROM '1'
        OR cfg->'schemaVersion' IS DISTINCT FROM '1'::JSONB OR cfg->>'baseVersionId' IS DISTINCT FROM base_id::TEXT
        OR (SELECT count(*) FROM jsonb_object_keys(cfg->'world')) <> 2
        OR cfg->'world'->'regions' IS DISTINCT FROM '[]'::JSONB OR cfg->'world'->'rooms' IS DISTINCT FROM '[]'::JSONB
        OR (SELECT count(*) FROM jsonb_object_keys(cfg->'entity')) <> 2
        OR cfg->'entity'->'items' IS DISTINCT FROM '[]'::JSONB OR cfg->'entity'->'npcs' IS DISTINCT FROM '[]'::JSONB
        OR (SELECT count(*) FROM jsonb_object_keys(cfg->'automation')) <> 2
        OR cfg->'automation'->'scripts' IS DISTINCT FROM '[]'::JSONB
        OR cfg->'automation'->'scriptPatch' IS DISTINCT FROM '{"presence":"ABSENT"}'::JSONB
        OR cfg->'supportedSettings' IS DISTINCT FROM '[]'::JSONB
        OR (SELECT count(*) FROM jsonb_object_keys(cfg->'gameLogic')) <> 1
        OR jsonb_typeof(cfg->'gameLogic'->'inputs') IS DISTINCT FROM 'array' THEN RETURN FALSE; END IF;
    FOR input IN SELECT * FROM jsonb_array_elements(cfg->'gameLogic'->'inputs') LOOP
        IF (SELECT count(*) FROM jsonb_object_keys(input)) <> 3
            OR NOT (input->>'family' = ANY(gameplay_rule_families()))
            OR jsonb_typeof(input->'family') IS DISTINCT FROM 'string'
            OR jsonb_typeof(input->'key') IS DISTINCT FROM 'string'
            OR (input->>'key') !~ '^[A-Za-z][A-Za-z0-9_.:-]{0,127}$'
            OR jsonb_typeof(input->'revisionId') IS DISTINCT FROM 'string'
            OR input->>'revisionId' IS DISTINCT FROM ((input->>'revisionId')::UUID)::TEXT
            OR (input->>'revisionId')::UUID = '00000000-0000-0000-0000-000000000000'::UUID THEN RETURN FALSE; END IF;
    END LOOP;
    RETURN (SELECT count(*) FROM jsonb_array_elements(cfg->'gameLogic'->'inputs')) =
        (SELECT count(DISTINCT (x->>'family', x->>'key')) FROM jsonb_array_elements(cfg->'gameLogic'->'inputs') x);
END;
$$ LANGUAGE plpgsql IMMUTABLE;
-- [jooq ignore stop]
