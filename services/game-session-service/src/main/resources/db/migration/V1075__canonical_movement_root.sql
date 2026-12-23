-- [jooq ignore start]
CREATE TABLE game_session_movement_root (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    command_id VARCHAR(64) NOT NULL CHECK (command_id COLLATE "C" ~ '^[A-Za-z0-9_-]{1,64}$'),
    plan_ordinal INTEGER NOT NULL CHECK (plan_ordinal = 0),
    namespace_id UUID NOT NULL,
    playable_state_scope TEXT NOT NULL CHECK (playable_state_scope IN ('SHARED','ISOLATED')),
    character_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    executor_fence BIGINT NOT NULL CHECK (executor_fence > 0),
    effect_id UUID NOT NULL DEFAULT uuidv7() UNIQUE CHECK (substring(effect_id::TEXT,15,1) = '7'),
    manifest_version INTEGER NOT NULL CHECK (manifest_version = 1),
    serializer TEXT NOT NULL CHECK (serializer = 'firemud/world-move-plan/be-v1'),
    manifest_bytes BYTEA NOT NULL CHECK (octet_length(manifest_bytes) BETWEEN 1 AND 512),
    request_digest VARCHAR(71) NOT NULL
        CHECK (request_digest = 'sha256:' || encode(sha256(manifest_bytes),'hex')),
    applied_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, game_instance_id, command_id, plan_ordinal)
);

CREATE UNIQUE INDEX ux_game_session_movement_root_held_actor
    ON game_session_movement_root (tenant_id, game_instance_id, namespace_id, character_id)
    WHERE applied_at IS NULL;

CREATE INDEX idx_gs_movement_root_pending_region
    ON game_session_movement_root (tenant_id, game_instance_id, region_id)
    WHERE applied_at IS NULL;

CREATE FUNCTION gs_guard_movement_root()
RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = pg_catalog
AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.applied_at IS NULL AND NEW.applied_at IS NOT NULL
            AND (to_jsonb(OLD) - 'applied_at') = (to_jsonb(NEW) - 'applied_at') THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'Game Session movement root and settled outcome are retained'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER guard_game_session_movement_root_row
    BEFORE UPDATE OR DELETE ON game_session_movement_root
    FOR EACH ROW EXECUTE FUNCTION gs_guard_movement_root();
CREATE TRIGGER guard_game_session_movement_root_truncate
    BEFORE TRUNCATE ON game_session_movement_root
    FOR EACH STATEMENT EXECUTE FUNCTION gs_guard_movement_root();

-- One selected MOVE is one canonical region work-bearing tick. The existing root is the
-- only scheduled effect and its exact manifest is the selected-work manifest.
CREATE TABLE game_session_canonical_movement_batch (
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    tick_id BIGINT NOT NULL CHECK (tick_id >= 0),
    batch_id UUID NOT NULL DEFAULT uuidv7() UNIQUE,
    original_fence BIGINT NOT NULL CHECK (original_fence > 0),
    original_token_correlation VARCHAR(64) NOT NULL CHECK (original_token_correlation ~ '^[0-9a-f]{64}$'),
    command_row_id BIGINT NOT NULL UNIQUE CHECK (command_row_id > 0),
    admission_transition_id UUID NOT NULL,
    final_session_sha256 VARCHAR(64) NOT NULL CHECK (final_session_sha256 ~ '^[0-9a-f]{64}$'),
    effect_id UUID NOT NULL UNIQUE REFERENCES game_session_movement_root(effect_id),
    request_digest VARCHAR(71) NOT NULL CHECK (request_digest ~ '^sha256:[0-9a-f]{64}$'),
    state TEXT NOT NULL DEFAULT 'PREPARED' CHECK (state IN ('PREPARED','STAGED','COMMITTED')),
    committed_at TIMESTAMPTZ,
    cleared_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, game_instance_id, region_id, region_epoch, tick_id),
    CHECK ((state = 'COMMITTED') = (committed_at IS NOT NULL)),
    CHECK (cleared_at IS NULL OR state = 'COMMITTED')
);

CREATE UNIQUE INDEX ux_gs_canonical_movement_batch_active
    ON game_session_canonical_movement_batch (tenant_id, game_instance_id, region_id)
    WHERE cleared_at IS NULL;

CREATE FUNCTION gs_guard_canonical_movement_batch() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' AND NEW.state = 'PREPARED' AND NEW.committed_at IS NULL
        AND NEW.cleared_at IS NULL AND EXISTS (
            SELECT 1 FROM game_session_movement_root root
            WHERE root.effect_id = NEW.effect_id AND root.tenant_id = NEW.tenant_id
                AND root.game_instance_id = NEW.game_instance_id AND root.region_id = NEW.region_id
                AND root.region_epoch = NEW.region_epoch AND root.executor_fence = NEW.original_fence
                AND root.request_digest = NEW.request_digest AND root.applied_at IS NULL
        ) THEN RETURN NEW;
    ELSIF TG_OP = 'UPDATE'
        AND (to_jsonb(OLD) - ARRAY['state','committed_at','cleared_at'])
            = (to_jsonb(NEW) - ARRAY['state','committed_at','cleared_at']) THEN
        IF OLD.state = 'PREPARED' AND NEW.state = 'STAGED'
            AND NEW.committed_at IS NULL AND NEW.cleared_at IS NULL THEN RETURN NEW; END IF;
        IF OLD.state = 'STAGED' AND NEW.state = 'COMMITTED'
            AND NEW.committed_at IS NOT NULL AND NEW.cleared_at IS NULL AND EXISTS (
                SELECT 1 FROM game_session_movement_root root
                WHERE root.effect_id = OLD.effect_id AND root.applied_at IS NOT NULL
            ) THEN RETURN NEW; END IF;
        IF OLD.state = 'COMMITTED' AND NEW.state = 'COMMITTED'
            AND OLD.committed_at = NEW.committed_at AND OLD.cleared_at IS NULL
            AND NEW.cleared_at IS NOT NULL THEN RETURN NEW; END IF;
    END IF;
    RAISE EXCEPTION 'Canonical movement batch and its exact custody are retained'
        USING ERRCODE = '55000';
END;
$$;
CREATE TRIGGER guard_gs_canonical_movement_batch_row
    BEFORE INSERT OR UPDATE OR DELETE ON game_session_canonical_movement_batch
    FOR EACH ROW EXECUTE FUNCTION gs_guard_canonical_movement_batch();
CREATE TRIGGER guard_gs_canonical_movement_batch_truncate
    BEFORE TRUNCATE ON game_session_canonical_movement_batch
    FOR EACH STATEMENT EXECUTE FUNCTION gs_guard_canonical_movement_batch();

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_movement_root','game_session_movement_root','PROVENANCE','NOT_PAYLOAD',
    'RUNTIME_EVIDENCE_BLOCKING','UNRESOLVED_RETAINED',
    'The exact archived MOVE plan and its actor barrier remain with the original Game Session timeline. World acknowledgement is required before release. Never copy unresolved work into a fresh instance.'),
    ('game_session_canonical_movement_batch','game_session_canonical_movement_batch',
    'PROVENANCE','NOT_PAYLOAD','RUNTIME_EVIDENCE_BLOCKING','UNRESOLVED_RETAINED',
    'The selected MOVE batch retains its original root, command and coordination custody. Durable receipt commit precedes exact fenced Redis cleanup; never copy unresolved work into a fresh instance.');

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    -- Both exact history verification and canonical catalog facts derive from this registry.
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    original := $needle$        ('1074.1','V1074.1__index_gameplay_admission_pointer_event_tenant_lookup.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1075','V1075__canonical_movement_root.sql');$entry$;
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
