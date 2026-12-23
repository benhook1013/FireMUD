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
CREATE FUNCTION guard_gameplay_command_original_move_admission() RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
BEGIN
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
        RETURN NEW;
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
    BEFORE INSERT OR UPDATE ON gameplay_command
    FOR EACH ROW EXECUTE FUNCTION guard_gameplay_command_original_move_admission();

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
