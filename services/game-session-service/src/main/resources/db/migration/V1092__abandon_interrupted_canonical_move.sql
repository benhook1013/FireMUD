-- A MOVE that Game Session prepared but that never happened. World excluded its effect for good, so
-- the root ends as abandoned instead of applied. Its batch still finishes the tick it had taken.
-- [jooq ignore start]
ALTER TABLE game_session_movement_root
    ADD COLUMN abandoned_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_gs_movement_root_one_outcome CHECK (applied_at IS NULL OR abandoned_at IS NULL);

DROP INDEX ux_game_session_movement_root_held_actor;
CREATE UNIQUE INDEX ux_game_session_movement_root_held_actor
    ON game_session_movement_root (tenant_id, game_instance_id, namespace_id, character_id)
    WHERE applied_at IS NULL AND abandoned_at IS NULL;
DROP INDEX idx_gs_movement_root_pending_region;
CREATE INDEX idx_gs_movement_root_pending_region
    ON game_session_movement_root (tenant_id, game_instance_id, region_id)
    WHERE applied_at IS NULL AND abandoned_at IS NULL;

DO $migration$
DECLARE edit RECORD; definition TEXT; found INTEGER;
BEGIN
    FOR edit IN SELECT * FROM (VALUES
        ('gs_guard_movement_root()',
            $o$IF OLD.applied_at IS NULL AND NEW.applied_at IS NOT NULL
            AND (to_jsonb(OLD) - 'applied_at') = (to_jsonb(NEW) - 'applied_at') THEN$o$,
            $r$IF OLD.applied_at IS NULL AND OLD.abandoned_at IS NULL
            AND (NEW.applied_at IS NOT NULL) <> (NEW.abandoned_at IS NOT NULL)
            AND (to_jsonb(OLD) - ARRAY['applied_at','abandoned_at'])
                = (to_jsonb(NEW) - ARRAY['applied_at','abandoned_at']) THEN$r$),
        ('gs_guard_canonical_movement_batch()',
            $o$AND root.request_digest = NEW.request_digest AND root.applied_at IS NULL$o$,
            $r$AND root.request_digest = NEW.request_digest AND root.applied_at IS NULL
                AND root.abandoned_at IS NULL$r$),
        -- Only an abandoned root may skip the staged state, because nothing was ever sent for it.
        ('gs_guard_canonical_movement_batch()',
            $o$        IF OLD.state = 'COMMITTED' AND NEW.state = 'COMMITTED'$o$,
            $r$        IF OLD.state IN ('PREPARED','STAGED') AND NEW.state = 'COMMITTED'
            AND NEW.committed_at IS NOT NULL AND NEW.cleared_at IS NULL AND EXISTS (
                SELECT 1 FROM game_session_movement_root root
                WHERE root.effect_id = OLD.effect_id AND root.abandoned_at IS NOT NULL
            ) THEN RETURN NEW; END IF;
        IF OLD.state = 'COMMITTED' AND NEW.state = 'COMMITTED'$r$),
        ('guard_gameplay_command_original_move_admission()',
            $o$                    OR (batch_row.state = 'COMMITTED' AND OLD.execution_outcome = 'STAGED'$o$,
            $r$                    OR (batch_row.state = 'COMMITTED'
                        AND NEW.execution_outcome = 'FAILED'
                        AND OLD.execution_outcome IN ('ACCEPTED','STAGED')
                        AND OLD.gameplay_result = 'PENDING' AND OLD.completed_at IS NULL
                        AND (to_jsonb(NEW) - ARRAY['execution_outcome','gameplay_result',
                            'completed_at','last_attempt_at','failure_code','failure_message'])
                            = (to_jsonb(OLD) - ARRAY['execution_outcome','gameplay_result',
                            'completed_at','last_attempt_at','failure_code','failure_message']))
                    OR (batch_row.state = 'COMMITTED' AND OLD.execution_outcome = 'STAGED'$r$)
        ) AS edits(signature, original, replacement)
    LOOP
        SELECT pg_get_functiondef((quote_ident(current_schema()) || '.' || edit.signature)::regprocedure)
            INTO STRICT definition;
        found := (length(definition) - length(replace(definition, edit.original, '')))
            / length(edit.original);
        IF found <> 1 THEN
            RAISE EXCEPTION 'Expected exact movement guard % (% of %)', edit.signature, found, edit.original;
        END IF;
        EXECUTE replace(definition, edit.original, edit.replacement);
    END LOOP;
END;
$migration$;

CREATE OR REPLACE FUNCTION gs_movement_command_matches_batch_state(
    batch_row game_session_canonical_movement_batch,
    command_row gameplay_command
) RETURNS BOOLEAN
LANGUAGE sql STABLE
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
    SELECT gs_movement_batch_selects_command(batch_row, command_row)
        AND CASE WHEN (batch_row).state = 'COMMITTED' AND EXISTS (
                SELECT 1 FROM game_session_movement_root root
                WHERE root.effect_id = (batch_row).effect_id AND root.abandoned_at IS NOT NULL)
            THEN (command_row).execution_outcome = 'FAILED'
                AND (command_row).gameplay_result = 'NOT_APPLIED'
                AND (command_row).failure_code IS NOT DISTINCT FROM 'CANONICAL_MOVE_INTERRUPTED'
                AND (command_row).failure_message IS NOT NULL
                AND (command_row).completed_at IS NOT DISTINCT FROM
                    ((batch_row).committed_at AT TIME ZONE 'UTC')
                AND (command_row).last_attempt_at IS NOT DISTINCT FROM (command_row).completed_at
            ELSE (command_row).failure_code IS NULL AND (command_row).failure_message IS NULL
                AND CASE (batch_row).state
                    WHEN 'PREPARED' THEN (command_row).execution_outcome = 'ACCEPTED'
                        AND (command_row).gameplay_result = 'PENDING'
                        AND (command_row).staged_at IS NULL AND (command_row).completed_at IS NULL
                    WHEN 'STAGED' THEN (command_row).execution_outcome = 'STAGED'
                        AND (command_row).gameplay_result = 'PENDING'
                        AND (command_row).staged_at IS NOT NULL AND (command_row).completed_at IS NULL
                        AND (command_row).last_attempt_at IS NOT DISTINCT FROM (command_row).staged_at
                    WHEN 'COMMITTED' THEN (command_row).execution_outcome = 'APPLIED'
                        AND (command_row).gameplay_result = 'SUCCESS'
                        AND (command_row).staged_at IS NOT NULL
                        AND (command_row).completed_at IS NOT DISTINCT FROM
                            ((batch_row).committed_at AT TIME ZONE 'UTC')
                        AND (command_row).last_attempt_at IS NOT DISTINCT FROM (command_row).completed_at
                    ELSE FALSE
                END
        END;
$$;

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    original := $needle$        ('1091','V1091__settle_expired_gameplay_admission.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1092','V1092__abandon_interrupted_canonical_move.sql');$entry$;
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
