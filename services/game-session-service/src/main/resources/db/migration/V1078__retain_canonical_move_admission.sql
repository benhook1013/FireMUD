-- The locator records which original admission accepted the command. It does not extend
-- binding retention or substitute for revalidating that admission before execution.
ALTER TABLE gameplay_command
    ADD COLUMN original_move_transition_id UUID,
    ADD COLUMN original_move_final_session_sha256 VARCHAR(64),
    ADD CONSTRAINT chk_gameplay_command_original_move_admission CHECK (
        (original_move_transition_id IS NULL AND original_move_final_session_sha256 IS NULL)
        OR (original_move_transition_id IS NOT NULL
            AND original_move_final_session_sha256 IS NOT NULL
            AND original_move_final_session_sha256 ~ '^[0123456789abcdef]{64}$'
            AND account_uuid IS NOT NULL
            AND source_type = 'PLAYER'
            AND command_name IN ('MOVE', 'GO')
            AND automation_dispatch_id IS NULL
            AND automation_work_item_id IS NULL
            AND script_id IS NULL
            AND execution_hook IS NULL
            AND script_patch_version IS NULL
            AND script_patch_base_version_id IS NULL
            AND script_pin_epoch IS NULL
            AND script_pin_control_plane_request_id IS NULL
            AND plugin_id IS NULL
            AND plugin_version_id IS NULL
            AND remote_coordinator_id IS NULL
            AND remote_followup_id IS NULL
            AND admitted_release_bundle_id IS NULL
            AND admitted_version_id IS NULL
            AND declared_effects_json IS NULL));

-- [jooq ignore start]
-- The movement batch retains the original command row and root; it deliberately
-- does not own a permanent FK to gameplay_command after Redis cleanup.
CREATE FUNCTION gs_movement_batch_selects_command(
    batch_row game_session_canonical_movement_batch,
    command_row gameplay_command
) RETURNS BOOLEAN
LANGUAGE sql STABLE
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
    SELECT (batch_row).command_row_id = (command_row).id
        AND (batch_row).admission_transition_id IS NOT DISTINCT FROM
            (command_row).original_move_transition_id
        AND (batch_row).final_session_sha256 IS NOT DISTINCT FROM
            (command_row).original_move_final_session_sha256
        AND EXISTS (
            SELECT 1 FROM game_session_movement_root root
            WHERE root.effect_id = (batch_row).effect_id
                AND root.tenant_id = (batch_row).tenant_id
                AND root.game_instance_id = (batch_row).game_instance_id
                AND root.region_id = (batch_row).region_id
                AND root.region_epoch = (batch_row).region_epoch
                AND root.executor_fence = (batch_row).original_fence
                AND root.request_digest = (batch_row).request_digest
                AND root.command_id = (command_row).command_id
        );
$$;

CREATE FUNCTION gs_movement_command_matches_batch_state(
    batch_row game_session_canonical_movement_batch,
    command_row gameplay_command
) RETURNS BOOLEAN
LANGUAGE sql STABLE
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
    SELECT gs_movement_batch_selects_command(batch_row, command_row)
        AND (command_row).failure_code IS NULL AND (command_row).failure_message IS NULL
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
        END;
$$;

CREATE FUNCTION guard_gameplay_command_original_move_admission() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
DECLARE
    batch_row game_session_canonical_movement_batch%ROWTYPE;
BEGIN
    IF TG_OP = 'TRUNCATE' THEN
        IF EXISTS (SELECT 1 FROM game_session_canonical_movement_batch WHERE cleared_at IS NULL) THEN
            RAISE EXCEPTION 'Cannot truncate selected MOVE commands before batch cleanup'
                USING ERRCODE = '55000';
        END IF;
        RETURN NULL;
    END IF;
    IF TG_OP = 'DELETE' THEN
        IF EXISTS (
            SELECT 1 FROM game_session_canonical_movement_batch
            WHERE command_row_id = OLD.id AND cleared_at IS NULL
        ) THEN
            RAISE EXCEPTION 'Cannot delete a selected MOVE command before batch cleanup'
                USING ERRCODE = '55000';
        END IF;
        RETURN OLD;
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF ROW(NEW.original_move_transition_id, NEW.original_move_final_session_sha256)
            IS DISTINCT FROM ROW(OLD.original_move_transition_id, OLD.original_move_final_session_sha256)
            OR (OLD.original_move_transition_id IS NOT NULL AND
                (to_jsonb(NEW) - ARRAY[
                    'execution_outcome', 'gameplay_result', 'staged_at', 'completed_at',
                    'last_attempt_at', 'attempt_count', 'failure_code', 'failure_message',
                    'queue_source_kind', 'queue_source_state', 'queue_source_ordinal',
                    'queue_source_due_tick_id', 'queue_source_due_at_ms', 'due_tick_id'])
                IS DISTINCT FROM
                (to_jsonb(OLD) - ARRAY[
                    'execution_outcome', 'gameplay_result', 'staged_at', 'completed_at',
                    'last_attempt_at', 'attempt_count', 'failure_code', 'failure_message',
                    'queue_source_kind', 'queue_source_state', 'queue_source_ordinal',
                    'queue_source_due_tick_id', 'queue_source_due_at_ms', 'due_tick_id'])) THEN
            RAISE EXCEPTION 'Original MOVE admission and its command identity are immutable'
                USING ERRCODE = '23514', CONSTRAINT = 'gameplay_command_original_move_immutable';
        END IF;
        IF OLD.original_move_transition_id IS NULL OR to_jsonb(OLD) = to_jsonb(NEW) THEN
            RETURN NEW;
        END IF;
        SELECT * INTO batch_row FROM game_session_canonical_movement_batch
            WHERE command_row_id = OLD.id;
        IF FOUND THEN
            -- Only the current batch transaction may project its exact durable
            -- acknowledgement onto this command. Other mutable fields are frozen.
            IF batch_row.cleared_at IS NOT NULL
                OR NOT gs_movement_batch_selects_command(batch_row, OLD)
                OR NOT gs_movement_command_matches_batch_state(batch_row, NEW)
                OR NOT (
                    (batch_row.state = 'STAGED' AND OLD.execution_outcome = 'ACCEPTED'
                        AND OLD.gameplay_result = 'PENDING' AND OLD.staged_at IS NULL
                        AND OLD.completed_at IS NULL
                        AND (to_jsonb(NEW) - ARRAY['execution_outcome','staged_at','last_attempt_at'])
                            = (to_jsonb(OLD) - ARRAY['execution_outcome','staged_at','last_attempt_at']))
                    OR (batch_row.state = 'COMMITTED' AND OLD.execution_outcome = 'STAGED'
                        AND OLD.gameplay_result = 'PENDING' AND OLD.staged_at IS NOT NULL
                        AND OLD.completed_at IS NULL
                        AND (to_jsonb(NEW) - ARRAY['execution_outcome','gameplay_result',
                            'completed_at','last_attempt_at'])
                            = (to_jsonb(OLD) - ARRAY['execution_outcome','gameplay_result',
                            'completed_at','last_attempt_at']))
                ) THEN
                RAISE EXCEPTION 'Selected MOVE command requires the exact durable batch progression'
                    USING ERRCODE = '23514';
            END IF;
            RETURN NEW;
        END IF;
        -- Preserve explicit refusal before selection; a canonical command never
        -- acquires staged, applied, or successful status through the legacy queue.
        IF OLD.execution_outcome = 'ACCEPTED' AND OLD.gameplay_result = 'PENDING'
            AND NEW.staged_at IS NULL AND (
                (NEW.execution_outcome = 'ACCEPTED' AND NEW.gameplay_result = 'PENDING'
                    AND NEW.completed_at IS NULL)
                OR (NEW.execution_outcome IN ('FAILED','LOST_BEFORE_STAGING','ABANDONED','COMPLETED')
                    AND NEW.gameplay_result = 'NOT_APPLIED' AND NEW.completed_at IS NOT NULL)
            ) THEN
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'Canonical MOVE staging and success require the exact durable batch'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.original_move_transition_id IS NOT NULL AND (
        NEW.execution_outcome <> 'ACCEPTED' OR NEW.gameplay_result <> 'PENDING'
        OR NEW.staged_at IS NOT NULL OR NEW.completed_at IS NOT NULL
        OR NEW.failure_code IS NOT NULL OR NEW.failure_message IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'Original MOVE command must begin accepted and pending'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.original_move_transition_id IS NOT NULL AND NOT EXISTS (
        SELECT 1
        FROM game_session_canonical_binding_transition admission_transition
        JOIN game_session_canonical_gameplay_binding_inventory active_binding
            ON active_binding.binding_ref = admission_transition.candidate_binding_ref
            AND active_binding.transition_id = admission_transition.transition_id
            AND active_binding.binding_generation = admission_transition.candidate_binding_generation
            AND active_binding.tenant_id = admission_transition.tenant_id
            AND active_binding.playable_state_namespace_id = admission_transition.playable_state_namespace_id
            AND active_binding.character_id = admission_transition.character_id
        WHERE admission_transition.transition_id = NEW.original_move_transition_id
            AND admission_transition.status = 'COMMITTED'
            AND admission_transition.admission_lease_kind = 'NEW_BINDING'
            AND admission_transition.original_new_final_session_sha256 = NEW.original_move_final_session_sha256
            AND admission_transition.admission_target_game_session_tenant_id = NEW.tenant_id
            AND active_binding.lifecycle = 'ACTIVE'
            AND active_binding.account_id = NEW.account_uuid
            AND active_binding.runtime_game_instance_id = NEW.game_instance_id
            AND active_binding.playable_state_scope = NEW.playable_state_scope
            AND active_binding.region_id::text = NEW.region_id
            AND active_binding.region_epoch = NEW.region_epoch
        FOR SHARE OF admission_transition, active_binding
    ) THEN
        RAISE EXCEPTION 'Original MOVE admission requires the exact active original NEW final receipt'
            USING ERRCODE = '23514', CONSTRAINT = 'gameplay_command_original_move_source';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER gameplay_command_original_move_admission_guard
    BEFORE INSERT OR UPDATE OR DELETE ON gameplay_command
    FOR EACH ROW EXECUTE FUNCTION guard_gameplay_command_original_move_admission();
CREATE TRIGGER gameplay_command_original_move_truncate_guard
    BEFORE TRUNCATE ON gameplay_command
    FOR EACH STATEMENT EXECUTE FUNCTION guard_gameplay_command_original_move_admission();

-- Tie the selection to the exact original canonical owner without casting the
-- command's numeric tenant/instance IDs into canonical scope. Row locks serialize
-- selection and deletion. The historical binding need not stay ACTIVE at settlement.
CREATE FUNCTION gs_guard_movement_batch_command() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
DECLARE
    command_row gameplay_command%ROWTYPE;
    batch_row game_session_canonical_movement_batch%ROWTYPE;
BEGIN
    IF TG_WHEN = 'BEFORE' THEN
        IF TG_OP = 'UPDATE' AND (OLD.cleared_at IS NOT NULL OR NEW.cleared_at IS NULL) THEN
            RETURN NEW;
        END IF;
        batch_row := NEW;
    ELSE
        -- The deferred check sees the final state even when several transitions
        -- happened in one transaction. A cleared command may already be retained away.
        SELECT * INTO STRICT batch_row FROM game_session_canonical_movement_batch
            WHERE batch_id = NEW.batch_id;
        IF batch_row.cleared_at IS NOT NULL THEN RETURN NULL; END IF;
    END IF;

    SELECT * INTO command_row FROM gameplay_command
        WHERE id = batch_row.command_row_id FOR UPDATE;
    IF NOT FOUND OR NOT gs_movement_command_matches_batch_state(batch_row, command_row) THEN
        RAISE EXCEPTION 'Canonical movement batch requires its exact command state in the same transaction'
            USING ERRCODE = '23514';
    END IF;

    IF TG_WHEN = 'BEFORE' AND TG_OP = 'INSERT' AND NOT EXISTS (
        SELECT 1 FROM game_session_canonical_binding_transition t
        JOIN game_session_canonical_gameplay_binding_inventory b
            ON b.binding_ref = t.candidate_binding_ref AND b.transition_id = t.transition_id
            AND b.binding_generation = t.candidate_binding_generation AND b.tenant_id = t.tenant_id
            AND b.playable_state_namespace_id = t.playable_state_namespace_id
            AND b.character_id = t.character_id
        WHERE t.transition_id = batch_row.admission_transition_id
            AND t.status = 'COMMITTED' AND t.admission_lease_kind = 'NEW_BINDING'
            AND t.original_new_final_session_sha256 = batch_row.final_session_sha256
            AND t.admission_target_game_session_tenant_id = command_row.tenant_id
            AND t.admission_target_game_instance_id = command_row.game_instance_id
            AND b.lifecycle = 'ACTIVE' AND b.account_id = command_row.account_uuid
            AND b.runtime_game_instance_id = command_row.game_instance_id
            AND b.playable_state_scope = command_row.playable_state_scope
            AND b.region_id::text = command_row.region_id AND b.region_epoch = command_row.region_epoch
            AND b.tenant_id = batch_row.tenant_id AND b.game_instance_id = batch_row.game_instance_id
            AND b.region_id = batch_row.region_id AND b.region_epoch = batch_row.region_epoch
            AND EXISTS (
                SELECT 1 FROM game_session_movement_root root
                WHERE root.effect_id = batch_row.effect_id AND root.character_id = b.character_id
                    AND root.namespace_id = b.playable_state_namespace_id
                    AND root.playable_state_scope = b.playable_state_scope
            )
        FOR SHARE OF t, b
    ) THEN
        RAISE EXCEPTION 'Canonical movement batch requires its exact original command admission'
            USING ERRCODE = '23514';
    END IF;
    IF TG_WHEN = 'BEFORE' THEN RETURN NEW; END IF;
    RETURN NULL;
END;
$$;
CREATE TRIGGER guard_gs_movement_batch_command
    BEFORE INSERT OR UPDATE ON game_session_canonical_movement_batch
    FOR EACH ROW EXECUTE FUNCTION gs_guard_movement_batch_command();
CREATE CONSTRAINT TRIGGER gs_movement_batch_command_complete
    AFTER INSERT OR UPDATE ON game_session_canonical_movement_batch
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION gs_guard_movement_batch_command();

DO $tenant_scope$
DECLARE
    definition TEXT;
    numeric_only_denial CONSTANT TEXT :=
        $needle$    IF current_kind IS DISTINCT FROM 'LEGACY_OCCUPIED' THEN$needle$;
BEGIN
    SELECT pg_get_functiondef(
        (quote_ident(current_schema()) || '.reserve_game_session_tenant_scope()')::regprocedure)
        INTO STRICT definition;
    IF (length(definition) - length(replace(definition, numeric_only_denial, '')))
        / length(numeric_only_denial) <> 1 THEN
        RAISE EXCEPTION 'Expected exact numeric-only tenant scope guard';
    END IF;

    -- The separate command guard proves the matching active receipt on insert and
    -- freezes all non-progress fields thereafter. Progress does not renew the original admission.
    -- Rows without a locator still follow the existing numeric-only tenant rules.
    EXECUTE replace(definition, numeric_only_denial, $branch$
    IF current_kind = 'FRESH_SOURCE_BOUND' AND TG_TABLE_NAME = 'gameplay_command' THEN
        IF TG_OP = 'INSERT' AND NEW.original_move_transition_id IS NOT NULL THEN
            RETURN NEW;
        ELSIF TG_OP = 'UPDATE' THEN
            IF OLD.original_move_transition_id IS NOT NULL
                AND OLD.original_move_final_session_sha256 IS NOT NULL
                AND ROW(NEW.original_move_transition_id, NEW.original_move_final_session_sha256)
                    IS NOT DISTINCT FROM
                    ROW(OLD.original_move_transition_id, OLD.original_move_final_session_sha256)
                AND (to_jsonb(NEW) - ARRAY[
                    'execution_outcome', 'gameplay_result', 'staged_at', 'completed_at',
                    'last_attempt_at', 'attempt_count', 'failure_code', 'failure_message',
                    'queue_source_kind', 'queue_source_state', 'queue_source_ordinal',
                    'queue_source_due_tick_id', 'queue_source_due_at_ms', 'due_tick_id'])
                    IS NOT DISTINCT FROM
                    (to_jsonb(OLD) - ARRAY[
                    'execution_outcome', 'gameplay_result', 'staged_at', 'completed_at',
                    'last_attempt_at', 'attempt_count', 'failure_code', 'failure_message',
                    'queue_source_kind', 'queue_source_state', 'queue_source_ordinal',
                    'queue_source_due_tick_id', 'queue_source_due_at_ms', 'due_tick_id']) THEN
                RETURN NEW;
            END IF;
        END IF;
    END IF;

$branch$ || numeric_only_denial);
END;
$tenant_scope$;

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,component_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES
    ('gameplay_command.original_move_transition_id','gameplay_command','original_move_transition_id',
        'PROVENANCE','NOT_PAYLOAD','RUNTIME_EVIDENCE_BLOCKING','UNRESOLVED_RETAINED',
        'Original MOVE admission locator follows the owning command retention. It is not FRESH authority.'),
    ('gameplay_command.original_move_final_session_sha256','gameplay_command','original_move_final_session_sha256',
        'PROVENANCE','NOT_PAYLOAD','RUNTIME_EVIDENCE_BLOCKING','UNRESOLVED_RETAINED',
        'Original MOVE final receipt digest follows the owning command retention. It is not current serving authority.');

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    -- The new columns and trigger change the sealed Game Session runtime schema facts.
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    original := $needle$        ('1077','V1077__canonical_spatial_effect_barrier.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1078','V1078__retain_canonical_move_admission.sql');$entry$;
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
