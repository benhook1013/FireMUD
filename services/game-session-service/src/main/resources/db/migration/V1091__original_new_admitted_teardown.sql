-- Durable progress of ending one admitted original NEW binding. The retained logout intent is the
-- closing marker: the binding is closed for serving from the moment the intent exists. This row
-- starts only after the exact serving fence was read back, and carries the terminal receipt.
CREATE TABLE game_session_original_new_admitted_teardown (
    logout_id UUID PRIMARY KEY
        REFERENCES game_session_original_new_admitted_logout_intent(logout_id),
    transition_id UUID NOT NULL UNIQUE
        REFERENCES game_session_canonical_binding_transition(transition_id),
    state VARCHAR(16) NOT NULL CHECK (state IN ('SETTLING', 'TERMINAL', 'RETIRED')),
    receipt_digest VARCHAR(71),
    canonical_receipt BYTEA,
    CONSTRAINT gs_admitted_teardown_receipt CHECK (
        (state = 'SETTLING' AND receipt_digest IS NULL AND canonical_receipt IS NULL)
        OR (state <> 'SETTLING' AND receipt_digest IS NOT NULL AND canonical_receipt IS NOT NULL))
);

CREATE INDEX ix_game_session_admitted_teardown_unretired
    ON game_session_original_new_admitted_teardown (transition_id) WHERE state <> 'RETIRED';

-- [jooq ignore start]
CREATE FUNCTION gs_admitted_teardown_id(admitted_transition UUID) RETURNS UUID
LANGUAGE sql STABLE AS $$
    SELECT teardown.logout_id
      FROM game_session_original_new_admitted_teardown teardown
      JOIN game_session_canonical_binding_transition admitted
        ON admitted.transition_id = teardown.transition_id
     WHERE teardown.transition_id = admitted_transition
       AND admitted.status = 'COMMITTED' AND admitted.admission_lease_kind = 'NEW_BINDING'
       AND admitted.original_new_final_session_sha256 IS NOT NULL;
$$;

-- Any selected movement batch or held pickup barrier that still has to settle for this binding.
CREATE FUNCTION gs_admitted_effects_unsettled(admitted_transition UUID) RETURNS BOOLEAN
LANGUAGE sql STABLE AS $$
    SELECT EXISTS (SELECT 1 FROM game_session_canonical_movement_batch batch
            WHERE batch.admission_transition_id = admitted_transition AND batch.cleared_at IS NULL)
        OR EXISTS (
            SELECT 1 FROM game_session_pickup_barrier pickup
            JOIN game_session_canonical_gameplay_binding_inventory binding
                ON binding.tenant_id = pickup.tenant_id
                AND binding.game_instance_id = pickup.game_instance_id
                AND binding.playable_state_namespace_id = pickup.namespace_id
                AND binding.character_id = pickup.character_id
            WHERE binding.transition_id = admitted_transition AND pickup.settled_at IS NULL);
$$;

CREATE FUNCTION guard_gs_original_new_admitted_teardown() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP IN ('DELETE', 'TRUNCATE') THEN
        RAISE EXCEPTION 'Admitted teardown progress and receipt are retained' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        -- The binding row lock orders this inventory after every command admitted under it.
        PERFORM 1 FROM game_session_canonical_gameplay_binding_inventory binding
            WHERE binding.transition_id = NEW.transition_id AND binding.lifecycle = 'ACTIVE' FOR UPDATE;
        IF NOT FOUND OR NEW.state <> 'SETTLING' OR NOT EXISTS (
            SELECT 1 FROM game_session_original_new_admitted_logout_intent intent
            WHERE intent.logout_id = NEW.logout_id AND intent.transition_id = NEW.transition_id) THEN
            RAISE EXCEPTION 'Admitted teardown requires its retained intent and active binding'
                USING ERRCODE = '23514';
        END IF;
        IF gs_admitted_effects_unsettled(NEW.transition_id) THEN
            RAISE EXCEPTION 'Admitted teardown waits for every selected effect to settle'
                USING ERRCODE = '55006';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.logout_id IS DISTINCT FROM OLD.logout_id
        OR NEW.transition_id IS DISTINCT FROM OLD.transition_id
        OR NOT ((OLD.state = 'SETTLING' AND NEW.state = 'TERMINAL')
            OR (OLD.state = 'TERMINAL' AND NEW.state = 'RETIRED'
                AND NEW.receipt_digest = OLD.receipt_digest
                AND NEW.canonical_receipt = OLD.canonical_receipt)) THEN
        RAISE EXCEPTION 'Admitted teardown advances only once through its retained identity'
            USING ERRCODE = '23514';
    END IF;
    IF OLD.state = 'SETTLING' AND (
        NEW.receipt_digest IS DISTINCT FROM 'sha256:' || encode(sha256(NEW.canonical_receipt), 'hex')
        OR NOT EXISTS (
            SELECT 1 FROM game_session_canonical_binding_transition admitted
            JOIN game_session_canonical_issuer_partition_reservation reservation
                ON reservation.reservation_id = admitted.issuer_reservation_id
            JOIN game_session_canonical_issuer_binding_local_retirement retirement
                ON retirement.transition_id = admitted.transition_id
            WHERE admitted.transition_id = NEW.transition_id
                AND reservation.lifecycle = 'RELEASED' AND retirement.status = 'RETIRED')) THEN
        RAISE EXCEPTION 'Terminal receipt requires every binding index to be retired'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_original_new_admitted_teardown_guard
    BEFORE INSERT OR UPDATE OR DELETE ON game_session_original_new_admitted_teardown
    FOR EACH ROW EXECUTE FUNCTION guard_gs_original_new_admitted_teardown();
CREATE TRIGGER gs_original_new_admitted_teardown_no_truncate
    BEFORE TRUNCATE ON game_session_original_new_admitted_teardown
    FOR EACH STATEMENT EXECUTE FUNCTION guard_gs_original_new_admitted_teardown();

-- Once an admitted binding is closing, only its own teardown may end it, and nothing reopens it.
CREATE FUNCTION guard_gs_admitted_binding_end() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE progress TEXT;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM game_session_original_new_admitted_logout_intent intent
        WHERE intent.transition_id = OLD.transition_id) THEN RETURN NEW; END IF;
    SELECT teardown.state INTO progress FROM game_session_original_new_admitted_teardown teardown
        WHERE teardown.transition_id = OLD.transition_id;
    IF NOT ((OLD.lifecycle = 'ACTIVE' AND NEW.lifecycle = 'TERMINAL_UNRESOLVED'
                AND progress IS NOT DISTINCT FROM 'SETTLING')
            OR (OLD.lifecycle = 'TERMINAL_UNRESOLVED' AND NEW.lifecycle = 'TERMINAL'
                AND progress IS NOT DISTINCT FROM 'TERMINAL')) THEN
        RAISE EXCEPTION 'A closing admitted binding ends only through its retained teardown'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_admitted_binding_end_guard
    BEFORE UPDATE ON game_session_canonical_gameplay_binding_inventory
    FOR EACH ROW WHEN (OLD.lifecycle IS DISTINCT FROM NEW.lifecycle)
    EXECUTE FUNCTION guard_gs_admitted_binding_end();

-- An admitted teardown releases and retires the same issuer member as a retained abort. Its
-- cleanup identity is the logout identity, and its obligation was already acknowledged.
DO $migration$
DECLARE
    edit RECORD; definition TEXT; found INT;
    ended CONSTANT TEXT := $t$(transition.status = 'ABORTED' OR gs_admitted_teardown_id(transition.transition_id) IS NOT NULL)$t$;
    cleanup CONSTANT TEXT := $t$COALESCE(transition.admission_orphan_cleanup_id, transition.original_new_abandonment_orphan_cleanup_id)$t$;
    cleanup_or_logout CONSTANT TEXT := $t$COALESCE(transition.admission_orphan_cleanup_id, transition.original_new_abandonment_orphan_cleanup_id, gs_admitted_teardown_id(transition.transition_id))$t$;
    unreleased CONSTANT TEXT := $t$(issuer_obligation.status = 'REQUIRED' OR (issuer_obligation.status = 'ACKNOWLEDGED' AND gs_admitted_teardown_id(transition.transition_id) IS NOT NULL))$t$;
BEGIN
    FOR edit IN SELECT * FROM (VALUES
        -- Selection holds SHARE on the exact binding through its commit. Its closing marker
        -- must not commit first; an already-selected batch remains available for settlement.
        ('guard_gs_original_new_admitted_logout_intent()',
            $o$FOR SHARE OF admission_transition, active_binding$o$,
            $r$FOR SHARE OF admission_transition FOR NO KEY UPDATE OF active_binding$r$, 1),
        ('require_first_new_issuer_release_source()', $o$transition.status = 'ABORTED'$o$, ended, 1),
        ('require_first_new_issuer_release_source()', cleanup, cleanup_or_logout, 1),
        ('require_first_new_issuer_release_source()', $o$issuer_obligation.status = 'REQUIRED'$o$, unreleased, 1),
        ('retain_first_new_issuer_release_operation()', $o$transition.status = 'ABORTED'$o$, ended, 1),
        ('retain_first_new_issuer_release_operation()',
            $o$(transition.admission_orphan_cleanup_id = OLD.orphan_cleanup_id$o$,
            $r$(transition.admission_orphan_cleanup_id = OLD.orphan_cleanup_id
                  OR gs_admitted_teardown_id(transition.transition_id) = OLD.orphan_cleanup_id$r$, 1),
        ('retain_first_new_issuer_release_operation()', $o$issuer_obligation.status = 'REQUIRED'$o$, unreleased, 1),
        ('require_first_new_issuer_release_obligation()', $o$transition.status = 'ABORTED'$o$, ended, 1),
        ('require_first_new_issuer_release_obligation()', cleanup, cleanup_or_logout, 1),
        ('require_first_new_issuer_release_obligation()', $o$    IF OLD.status = 'ACKNOWLEDGED' THEN$o$,
            $r$    IF OLD.status = 'ACKNOWLEDGED'
       AND (TG_OP = 'DELETE' OR NEW.status <> 'RELEASED'
            OR gs_admitted_teardown_id(OLD.transition_id) IS NULL) THEN$r$, 1),
        ('require_first_new_issuer_release_obligation()',
            $o$    IF TG_OP = 'UPDATE' AND NEW.status = 'ACKNOWLEDGED' THEN$o$,
            $r$    IF TG_OP = 'UPDATE' AND NEW.status = 'ACKNOWLEDGED'
       AND NOT (OLD.status = 'ACKNOWLEDGED'
            AND gs_admitted_teardown_id(OLD.transition_id) IS NOT NULL) THEN$r$, 1),
        ('require_first_new_issuer_release_obligation()',
            $o$    IF OLD.status = 'REQUIRED' AND NEW.status = 'RELEASED' THEN$o$,
            $r$    IF OLD.status IN ('REQUIRED', 'ACKNOWLEDGED') AND NEW.status = 'RELEASED' THEN$r$, 1),
        ('require_first_new_abort_reservation_release()', $o$                  AND transition.status = 'ABORTED'
$o$, '                  AND ' || ended || E'\n', 1),
        ('require_first_new_abort_reservation_release()', cleanup || ' = release.orphan_cleanup_id',
            cleanup_or_logout || ' = release.orphan_cleanup_id', 1),
        ('gs_issuer_local_operation_has_exact_retirement(uuid)',
            $o$original_new_negative_terminal(retirement.transition_id)$o$,
            $r$(original_new_negative_terminal(retirement.transition_id)
                    OR gs_admitted_teardown_id(retirement.transition_id) IS NOT NULL)$r$, 1)
        ) AS edits(signature, original, replacement, expected)
    LOOP
        SELECT pg_get_functiondef((quote_ident(current_schema()) || '.' || edit.signature)::regprocedure)
            INTO STRICT definition;
        found := (length(definition) - length(replace(definition, edit.original, '')))
            / length(edit.original);
        IF found <> edit.expected THEN
            RAISE EXCEPTION 'Expected exact cleanup guard % (% of %)', edit.signature, found, edit.original;
        END IF;
        EXECUTE replace(definition, edit.original, edit.replacement);
    END LOOP;
END;
$migration$;

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_original_new_admitted_teardown','game_session_original_new_admitted_teardown',
    'CONTROL','NOT_PAYLOAD','CONTROL_ONLY','OWNER_POLICY_RETAINED',
    'Retain the admitted teardown progress and its exact terminal receipt for redelivery until Account acknowledges it. Never copy it into a fresh instance.');

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    original := $needle$        ('1090','V1090__retain_ordinary_first_walk_launch.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1091','V1091__original_new_admitted_teardown.sql');$entry$;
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
