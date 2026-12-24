-- One expired original NEW attempt that never reached FINAL, ended without its LOGIN credential.
-- Game Session decides first: this row and the transition's ABORTED state commit together, so FINAL,
-- its capacity execution and every other apply path find the attempt closed under the same row lock.
-- Only then may Account settle its lease, and only then are the taken resources handed back.
CREATE TABLE game_session_expired_admission_settlement (
    transition_id UUID PRIMARY KEY
        REFERENCES game_session_canonical_binding_transition(transition_id),
    settlement_id UUID NOT NULL UNIQUE
        CHECK (settlement_id <> '00000000-0000-0000-0000-000000000000'::UUID),
    decided_at TIMESTAMPTZ NOT NULL,
    -- NULL until Account confirmed that this exact lease can never commit. An attempt that retained
    -- no lease has nothing to confirm: an unrecorded lease cannot commit without this transition.
    account_settled_at TIMESTAMPTZ
);

-- [jooq ignore start]
CREATE FUNCTION gs_settled_admission_id(settled_transition UUID) RETURNS UUID
LANGUAGE sql STABLE AS $$
    SELECT settlement.settlement_id
      FROM game_session_expired_admission_settlement settlement
      JOIN game_session_canonical_binding_transition ended
        ON ended.transition_id = settlement.transition_id
     WHERE settlement.transition_id = settled_transition
       AND ended.status = 'ABORTED'
       AND ended.admission_orphan_cleanup_id = settlement.settlement_id;
$$;

-- A settled attempt whose issuer binding was never issued has no binding field to remove.
CREATE FUNCTION gs_settled_admission_unbound(settled_transition UUID) RETURNS BOOLEAN
LANGUAGE sql STABLE AS $$
    SELECT gs_settled_admission_id(settled_transition) IS NOT NULL
       AND NOT EXISTS (
            SELECT 1 FROM game_session_canonical_issuer_binding_local_operation original
            JOIN game_session_canonical_issuer_partition_mutation mutation
              ON mutation.owner_operation_id = original.operation_id
             AND mutation.mutation_kind = 'ADD_BINDING'
           WHERE original.transition_id = settled_transition);
$$;

CREATE FUNCTION guard_gs_expired_admission_settlement() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE original game_session_canonical_binding_transition%ROWTYPE; checked_ms NUMERIC;
BEGIN
    IF TG_OP IN ('DELETE', 'TRUNCATE') THEN
        RAISE EXCEPTION 'Expired admission settlement is retained' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF OLD.account_settled_at IS NOT NULL OR NEW.account_settled_at IS NULL
            OR (to_jsonb(NEW) - 'account_settled_at') IS DISTINCT FROM (to_jsonb(OLD) - 'account_settled_at') THEN
            RAISE EXCEPTION 'Expired admission settlement is retained' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Expired admission settlement requires READ COMMITTED' USING ERRCODE = '23514';
    END IF;
    SELECT * INTO original FROM game_session_canonical_binding_transition
        WHERE transition_id = NEW.transition_id FOR UPDATE;
    IF NOT FOUND OR original.status NOT IN ('PREPARED', 'PROVISIONAL')
        OR original.expected_prior_binding_ref IS NOT NULL
        OR original.expected_prior_binding_generation IS NOT NULL
        OR original.original_new_abandonment_id IS NOT NULL
        OR original.original_new_final_session_sha256 IS NOT NULL
        OR (original.status = 'PROVISIONAL' AND (original.admission_lease_kind IS DISTINCT FROM 'NEW_BINDING'
            OR original.admission_target_namespace IS DISTINCT FROM 'playable-dev'))
        OR ((original.original_new_candidate_bytes IS NULL) <> (NEW.account_settled_at IS NOT NULL)) THEN
        RAISE EXCEPTION 'Only an open original NEW attempt may be settled after expiry'
            USING ERRCODE = '23514', CONSTRAINT = 'gs_expired_admission_settlement_source';
    END IF;
    checked_ms := floor(extract(epoch FROM clock_timestamp()) * 1000);
    -- PREPARED retains no SQL lease column. PLAY takes its 15 second lease within 15 seconds.
    IF (original.status = 'PROVISIONAL' AND original.admission_lease_expires_at > checked_ms)
        OR (original.status = 'PREPARED'
            AND original.created_at + INTERVAL '30 seconds' > clock_timestamp()) THEN
        RAISE EXCEPTION 'An unexpired original NEW attempt cannot be settled'
            USING ERRCODE = '23514', CONSTRAINT = 'gs_expired_admission_settlement_unexpired';
    END IF;
    -- A dispatched FINAL is arbitrated by its own owner first; only its CLOSED proof ends it.
    IF EXISTS (SELECT 1 FROM game_session_original_new_capacity_execution execution
        WHERE execution.transition_id = NEW.transition_id AND execution.status <> 'CLOSED') THEN
        RAISE EXCEPTION 'An unresolved or applied FINAL cannot be settled as expired'
            USING ERRCODE = '23514', CONSTRAINT = 'gs_expired_admission_settlement_final';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM game_session_canonical_gameplay_binding_inventory candidate
        JOIN game_session_canonical_instance_launch launch
          ON launch.game_instance_uuid = candidate.game_instance_id
        WHERE candidate.binding_ref = original.candidate_binding_ref
          AND launch.fixture_policy_request_bytes IS NULL) THEN
        RAISE EXCEPTION 'A run-owned fixture attempt keeps its own owner'
            USING ERRCODE = '23514', CONSTRAINT = 'gs_expired_admission_settlement_source';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_expired_admission_settlement_guard
    BEFORE INSERT OR UPDATE OR DELETE ON game_session_expired_admission_settlement
    FOR EACH ROW EXECUTE FUNCTION guard_gs_expired_admission_settlement();
CREATE TRIGGER gs_expired_admission_settlement_no_truncate
    BEFORE TRUNCATE ON game_session_expired_admission_settlement
    FOR EACH STATEMENT EXECUTE FUNCTION guard_gs_expired_admission_settlement();

-- The decision never commits apart from the terminal transition it stands for.
CREATE FUNCTION require_gs_expired_admission_settlement_atomic() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF gs_settled_admission_id(NEW.transition_id) IS DISTINCT FROM NEW.settlement_id THEN
        RAISE EXCEPTION 'Expired admission settlement requires its exact aborted transition'
            USING ERRCODE = '23514', CONSTRAINT = 'gs_expired_admission_settlement_atomic';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER gs_expired_admission_settlement_atomic
    AFTER INSERT ON game_session_expired_admission_settlement DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION require_gs_expired_admission_settlement_atomic();

CREATE FUNCTION guard_gs_settled_admission_transition() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE settlement UUID;
BEGIN
    SELECT decided.settlement_id INTO settlement FROM game_session_expired_admission_settlement decided
        WHERE decided.transition_id = OLD.transition_id;
    IF settlement IS NULL THEN
        IF NEW.admission_orphan_cleanup_id IS NOT NULL AND NEW.admission_lease_id IS NULL THEN
            RAISE EXCEPTION 'A cleanup identity without a lease requires its expired settlement'
                USING ERRCODE = '23514', CONSTRAINT = 'gs_settled_admission_transition';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.status <> 'ABORTED' OR NEW.admission_orphan_cleanup_id IS DISTINCT FROM settlement
        OR (to_jsonb(NEW) - ARRAY['status','admission_orphan_cleanup_id','inventory_revision'])
            IS DISTINCT FROM (to_jsonb(OLD) - ARRAY['status','admission_orphan_cleanup_id','inventory_revision']) THEN
        RAISE EXCEPTION 'A settled attempt can never be admitted or changed'
            USING ERRCODE = '23514', CONSTRAINT = 'gs_settled_admission_transition';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_settled_admission_transition_guard
    BEFORE UPDATE ON game_session_canonical_binding_transition
    FOR EACH ROW EXECUTE FUNCTION guard_gs_settled_admission_transition();

-- A capacity execution is what lets FINAL run. Its insert waits for a deciding settlement.
CREATE FUNCTION guard_gs_settled_admission_execution() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM game_session_canonical_binding_transition
        WHERE transition_id = NEW.transition_id FOR SHARE;
    IF EXISTS (SELECT 1 FROM game_session_expired_admission_settlement settlement
        WHERE settlement.transition_id = NEW.transition_id) THEN
        RAISE EXCEPTION 'A settled attempt can never dispatch FINAL'
            USING ERRCODE = '23514', CONSTRAINT = 'gs_settled_admission_execution';
    END IF;
    RETURN NEW;
END;
$$;
-- Named to run before the triggers that lock the tenant budget: transition, then budget.
CREATE TRIGGER gs_capacity_execution_admission_settled
    BEFORE INSERT ON game_session_original_new_capacity_execution
    FOR EACH ROW EXECUTE FUNCTION guard_gs_settled_admission_execution();

ALTER TABLE game_session_canonical_binding_transition
    DROP CONSTRAINT chk_gs_canonical_binding_transition_abort_cleanup,
    ADD CONSTRAINT chk_gs_canonical_binding_transition_abort_cleanup CHECK (
        admission_orphan_cleanup_id IS NULL
        OR (status = 'ABORTED' AND expected_prior_binding_ref IS NULL
            AND expected_prior_binding_generation IS NULL
            AND admission_orphan_cleanup_id <> '00000000-0000-0000-0000-000000000000'::UUID
            AND (admission_lease_id IS NULL OR admission_lease_kind = 'NEW_BINDING')));

ALTER TABLE game_session_capacity_evidence_charge
    DROP CONSTRAINT gs_capacity_evidence_charge_account_denial_kind,
    ADD CONSTRAINT gs_capacity_evidence_charge_account_denial_kind CHECK (
        (account_denial_kind IS NULL) = (account_denial_id IS NULL)
        AND (account_denial_kind IS NULL OR account_denial_kind IN
            ('CAPACITY_QUOTA_EXCEEDED', 'CAPACITY_EVALUATION_EXPIRED', 'ADMISSION_SETTLED')));

DO $migration$
DECLARE
    edit RECORD; definition TEXT; found INT;
    negative CONSTANT TEXT := 'original_new_negative_terminal(transition.transition_id)';
BEGIN
    FOR edit IN SELECT * FROM (VALUES
        -- Ending an expired attempt needs no running runtime: the instance may already be gone.
        ('require_running_runtime_for_lease_bound_binding_decision()',
            $o$    IF NEW.status = 'COMMITTED' AND NOT approved_original_new_final THEN$o$,
            $r$    IF approved_first_new_abort AND EXISTS (
        SELECT 1 FROM game_session_expired_admission_settlement settlement
         WHERE settlement.transition_id = NEW.transition_id
           AND settlement.settlement_id = NEW.admission_orphan_cleanup_id) THEN
        RETURN NEW;
    END IF;

    IF NEW.status = 'COMMITTED' AND NOT approved_original_new_final THEN$r$),
        -- The settlement carries its own atomic check; its Account decision follows afterwards.
        ('require_first_new_abort_source_complete()',
            $o$          AND admission_orphan_cleanup_id IS NOT NULL) THEN$o$,
            $r$          AND admission_orphan_cleanup_id IS NOT NULL)
       OR gs_settled_admission_id(affected_transition_id) IS NOT NULL THEN$r$),
        ('require_first_new_abort_candidate_retention()', $o$
BEGIN
    IF OLD.lifecycle = 'TERMINAL_UNRESOLVED' AND EXISTS ($o$, $r$
BEGIN
    IF TG_OP = 'UPDATE' AND gs_settled_admission_id(OLD.transition_id) IS NOT NULL THEN
        IF (to_jsonb(NEW) - ARRAY['lifecycle','inventory_revision'])
              IS DISTINCT FROM (to_jsonb(OLD) - ARRAY['lifecycle','inventory_revision'])
           OR NEW.inventory_revision < OLD.inventory_revision
           OR (NEW.lifecycle <> OLD.lifecycle AND NOT (
                (OLD.lifecycle IN ('CANDIDATE_PREPARED','PROVISIONAL') AND NEW.lifecycle = 'TERMINAL_UNRESOLVED')
                OR (OLD.lifecycle = 'TERMINAL_UNRESOLVED' AND NEW.lifecycle = 'TERMINAL' AND EXISTS (
                    SELECT 1 FROM game_session_expired_admission_settlement settlement
                      JOIN game_session_canonical_issuer_partition_reservation reservation
                        ON reservation.reservation_id = NEW.issuer_reservation_id
                      JOIN game_session_canonical_issuer_binding_local_retirement retirement
                        ON retirement.transition_id = settlement.transition_id
                     WHERE settlement.transition_id = NEW.transition_id
                       AND settlement.account_settled_at IS NOT NULL
                       AND reservation.lifecycle = 'RELEASED' AND retirement.status = 'RETIRED')))) THEN
            RAISE EXCEPTION 'A settled attempt ends only through its Account settlement and retired issuer member'
                USING ERRCODE = '23514', CONSTRAINT = 'gs_settled_admission_candidate';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.lifecycle = 'TERMINAL_UNRESOLVED' AND EXISTS ($r$),
        ('require_first_new_abort_reservation_release()',
            'original_new_negative_terminal(NEW.transition_id)',
            '(original_new_negative_terminal(NEW.transition_id) OR gs_settled_admission_id(NEW.transition_id) IS NOT NULL)'),
        ('require_first_new_issuer_release_source()', negative,
            negative || ' OR gs_settled_admission_id(transition.transition_id) IS NOT NULL'),
        ('gs_issuer_local_operation_has_exact_retirement(uuid)',
            'original_new_negative_terminal(retirement.transition_id)',
            $r$original_new_negative_terminal(retirement.transition_id)
                    OR gs_settled_admission_id(retirement.transition_id) IS NOT NULL$r$),
        -- A sent charge of a settled attempt closes later, after Account's settlement.
        ('guard_gs_original_capacity_abort()',
            $o$    IF EXISTS (
        SELECT 1 FROM game_session_capacity_evidence_charge c$o$,
            $r$    IF gs_settled_admission_id(OLD.transition_id) IS NULL AND EXISTS (
        SELECT 1 FROM game_session_capacity_evidence_charge c$r$),
        ('settle_gs_capacity_evidence_charge()',
            $o$    -- Once the original send window expires, the Game Session tenant budget can return a$o$,
            $r$    -- Account durably excluded this attempt and no execution exists, whoever owns the region now.
    IF OLD.account_send_state IN ('UNCLAIMED','MAY_HAVE_SENT') AND EXISTS (
        SELECT 1 FROM game_session_expired_admission_settlement settlement
         WHERE settlement.transition_id = OLD.admission_id
           AND settlement.account_settled_at IS NOT NULL) THEN
        PERFORM 1 FROM game_session_capacity_evidence_budget WHERE tenant_id=OLD.tenant_id FOR UPDATE;
        IF NOT FOUND OR EXISTS (
            SELECT 1 FROM game_session_original_new_capacity_execution
            WHERE admission_attempt_id=OLD.admission_attempt_id
        ) THEN
            RAISE EXCEPTION 'Execution custody prevents capacity evidence charge changes' USING ERRCODE='23514';
        END IF;
        IF OLD.account_send_state='MAY_HAVE_SENT' AND NEW.account_send_state='MAY_HAVE_SENT'
            AND NEW.account_denial_id=OLD.admission_attempt_id
            AND NEW.account_denial_kind='ADMISSION_SETTLED' THEN
            RETURN NEW;
        END IF;
        IF OLD.account_send_state='UNCLAIMED' AND NEW.account_send_state='RELEASED_UNSENT'
            AND NEW.account_denial_id IS NULL THEN
            NEW.account_unsent_released_at := clock_timestamp();
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'A settled attempt only closes its capacity charge' USING ERRCODE='23514';
    END IF;
    -- Once the original send window expires, the Game Session tenant budget can return a$r$)
        ) AS edits(signature, original, replacement)
    LOOP
        SELECT pg_get_functiondef((quote_ident(current_schema()) || '.' || edit.signature)::regprocedure)
            INTO STRICT definition;
        found := (length(definition) - length(replace(definition, edit.original, '')))
            / length(edit.original);
        IF found <> 1 THEN
            RAISE EXCEPTION 'Expected exact settlement guard % (% of %)', edit.signature, found, edit.original;
        END IF;
        EXECUTE replace(definition, edit.original, edit.replacement);
    END LOOP;
END;
$migration$;

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_expired_admission_settlement','game_session_expired_admission_settlement',
    'CONTROL','NOT_PAYLOAD','CONTROL_ONLY','OWNER_POLICY_RETAINED',
    'Permanent exclusion of one expired original NEW attempt from FINAL and its Account settlement. Never copy it into a fresh instance and never treat it as admission authority.');

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    original := $needle$        ('1090','V1090__retain_ordinary_first_walk_launch.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1091','V1091__settle_expired_gameplay_admission.sql');$entry$;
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
