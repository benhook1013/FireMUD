-- A released LOGIN retains only its non-reusable coordinates. The journal protects
-- the live identities until DELETE transfers them to the permanent fence.
CREATE TABLE game_session_login_attempt_fence (
    request_id UUID PRIMARY KEY,
    caller_context_id UUID NOT NULL,
    expected_attempt_fence BIGINT NOT NULL CHECK (expected_attempt_fence > 0),
    UNIQUE (caller_context_id, expected_attempt_fence)
);

ALTER TABLE game_session_initial_gameplay_login_journal ADD COLUMN finished_at TIMESTAMPTZ,
    ADD COLUMN next_try_at TIMESTAMPTZ;

CREATE TABLE game_session_login_retention_policy (
    singleton BOOLEAN PRIMARY KEY CHECK (singleton),
    keep_days INTEGER NOT NULL DEFAULT 7 CHECK (keep_days BETWEEN 7 AND 36500),
    held BOOLEAN NOT NULL DEFAULT FALSE
);
INSERT INTO game_session_login_retention_policy (singleton) VALUES (TRUE);

-- The owner rows establish the work. A missing retry row means it is due immediately.
CREATE TABLE game_session_admitted_teardown_retry (
    transition_id UUID NOT NULL REFERENCES game_session_canonical_binding_transition(transition_id),
    duty VARCHAR(12) NOT NULL CHECK (duty IN ('FINAL', 'RELEASE', 'RECEIPT')),
    attempts INTEGER NOT NULL CHECK (attempts BETWEEN 1 AND 5),
    next_try_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (transition_id, duty)
);

-- [jooq ignore start]
-- Expiry is a separate closed pair. Preserve the V1012 receipt checks and terminal immutability.
ALTER TABLE game_session_initial_gameplay_login_journal
    DROP CONSTRAINT chk_gs_login_disposal_receipt,
    ADD CONSTRAINT chk_gs_login_disposal_receipt CHECK (((
        disposal_operation_id IS NULL AND disposal_disposition IS NULL AND disposal_proof_kind IS NULL)
        OR (abandoned AND retirement_request_bytes IS NOT NULL
            AND disposal_operation_id IS NOT NULL
            AND disposal_operation_id::text ~ '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$'
            AND disposal_disposition IS NOT NULL AND disposal_proof_kind IS NOT NULL
            AND ((disposal_disposition = 'PENDING' AND disposal_proof_kind = 'NONE')
                OR (disposal_disposition = 'RETIRED' AND disposal_proof_kind = 'PHYSICAL_TOKEN_DENIAL')
                OR (disposal_disposition = 'NO_TOKEN' AND disposal_proof_kind = 'NO_ISSUANCE_BINDING')
                OR (disposal_disposition = 'EXPIRED' AND disposal_proof_kind = 'GUARD_WINDOW_ELAPSED')))) IS TRUE);

UPDATE game_session_initial_gameplay_login_journal SET next_try_at = statement_timestamp()
 WHERE abandoned AND (disposal_disposition IS NULL OR disposal_disposition = 'PENDING');
CREATE INDEX gs_login_due ON game_session_initial_gameplay_login_journal(next_try_at, request_id)
    WHERE next_try_at IS NOT NULL;

-- The live journal's unique indexes serialize with a concurrent delete. Check the
-- fence after winning the insert, in the reservation owner's fresh READ COMMITTED snapshot.
-- A same-request ON CONFLICT replay of a retained original never reaches this trigger.
CREATE FUNCTION gs_login_fence_guard() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'LOGIN attempt fences are permanent' USING ERRCODE = '23514';
    END IF;
    IF current_setting('transaction_isolation') NOT IN ('read committed', 'read uncommitted') THEN
        RAISE EXCEPTION 'LOGIN reservation requires a fresh read committed snapshot' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM game_session_login_attempt_fence
                WHERE request_id = NEW.request_id
                   OR (caller_context_id, expected_attempt_fence) = (NEW.caller_context_id, NEW.expected_attempt_fence)) THEN
        RAISE EXCEPTION 'LOGIN coordinates already retired' USING ERRCODE = '23505';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_login_reserve_fence AFTER INSERT ON game_session_initial_gameplay_login_journal
    FOR EACH ROW EXECUTE FUNCTION gs_login_fence_guard();
CREATE TRIGGER gs_login_keep_fences BEFORE UPDATE OR DELETE OR TRUNCATE ON game_session_login_attempt_fence
    FOR EACH STATEMENT EXECUTE FUNCTION gs_login_fence_guard();

-- No terminal time existed before this migration. Give old receipts a full new interval.
UPDATE game_session_initial_gameplay_login_journal SET finished_at = clock_timestamp()
 WHERE abandoned AND disposal_disposition IN ('RETIRED', 'NO_TOKEN', 'EXPIRED');

CREATE INDEX gs_login_finished ON game_session_initial_gameplay_login_journal (finished_at, request_id)
    WHERE finished_at IS NOT NULL;
CREATE INDEX gs_login_play_request ON game_session_canonical_binding_transition
    ((admission_lease_evidence::jsonb #>> '{tokenIdentityEvidence,issuanceRequestId}'))
    WHERE admission_lease_evidence IS NOT NULL;

CREATE FUNCTION gs_login_unreferenced(original UUID) RETURNS BOOLEAN LANGUAGE sql STABLE
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
    SELECT NOT EXISTS (SELECT 1 FROM game_session_canonical_initial_account_barrier_initializer
                        WHERE original_request_id = original)
       AND NOT EXISTS (SELECT 1 FROM game_session_direct_text_authenticated_lobby_scope
                        WHERE original_request_id = original)
       AND NOT EXISTS (SELECT 1 FROM game_session_canonical_binding_transition
                        WHERE admission_lease_evidence IS NOT NULL
                          AND admission_lease_evidence::jsonb #>> '{tokenIdentityEvidence,issuanceRequestId}' = original::text)
$$;

CREATE FUNCTION gs_login_retention_cutoff() RETURNS TIMESTAMPTZ LANGUAGE sql STABLE
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
    SELECT statement_timestamp() - keep_days * INTERVAL '24 hours'
      FROM game_session_login_retention_policy WHERE singleton AND NOT held
$$;

-- Keep the original reservation, monotonic witness/receipt and TRUNCATE guards intact.
DROP TRIGGER gs_login_journal_retained_evidence ON game_session_initial_gameplay_login_journal;
CREATE TRIGGER gs_login_journal_retained_evidence
    BEFORE INSERT OR UPDATE ON game_session_initial_gameplay_login_journal
    FOR EACH ROW EXECUTE FUNCTION guard_initial_gameplay_login_journal();

CREATE FUNCTION gs_login_retention_guard() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF (OLD.abandoned AND OLD.disposal_disposition IN ('RETIRED', 'NO_TOKEN', 'EXPIRED')
            AND OLD.finished_at < gs_login_retention_cutoff()
            AND gs_login_unreferenced(OLD.request_id)) IS NOT TRUE THEN
            RAISE EXCEPTION 'LOGIN journal is still required' USING ERRCODE = '23514';
        END IF;
        INSERT INTO game_session_login_attempt_fence
            VALUES (OLD.request_id, OLD.caller_context_id, OLD.expected_attempt_fence);
        RETURN OLD;
    END IF;
    IF TG_OP = 'INSERT' THEN
        NEW.finished_at := NULL;
        NEW.next_try_at := NULL;
    ELSIF OLD.disposal_disposition = 'EXPIRED'
        AND ROW(NEW.disposal_disposition,NEW.disposal_proof_kind)
             IS DISTINCT FROM ROW(OLD.disposal_disposition,OLD.disposal_proof_kind) THEN
        RAISE EXCEPTION 'Expired LOGIN receipt is final' USING ERRCODE = '23514';
    ELSIF NEW.finished_at IS DISTINCT FROM OLD.finished_at THEN
        RAISE EXCEPTION 'LOGIN completion time is server-owned' USING ERRCODE = '23514';
    ELSIF NEW.disposal_disposition IN ('RETIRED', 'NO_TOKEN', 'EXPIRED')
        AND (OLD.finished_at IS NULL OR OLD.verified_token_jti IS DISTINCT FROM NEW.verified_token_jti) THEN
        NEW.finished_at := clock_timestamp();
    END IF;
    IF NOT NEW.abandoned OR NEW.finished_at IS NOT NULL THEN
        NEW.next_try_at := NULL;
    ELSIF NEW.disposal_disposition = 'PENDING' AND OLD.disposal_disposition IS NULL THEN
        NEW.next_try_at := clock_timestamp() + interval '360 seconds';
    ELSIF NOT OLD.abandoned THEN
        NEW.next_try_at := clock_timestamp() + interval '60 seconds';
    ELSIF NEW.next_try_at IS NULL THEN
        RAISE EXCEPTION 'Unfinished LOGIN needs a retry' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_login_retention BEFORE INSERT OR UPDATE OR DELETE ON game_session_initial_gameplay_login_journal
    FOR EACH ROW EXECUTE FUNCTION gs_login_retention_guard();

-- The cursor bounds inspected rows as well as deletes when a long prefix is held.
-- It is a hint local to one worker. Wrap on a short page to revisit skipped locks.
CREATE FUNCTION gs_sweep_finished_logins(after_time TIMESTAMPTZ, after_request UUID)
RETURNS TABLE(deleted_count BIGINT, oldest_seconds BIGINT, next_time TIMESTAMPTZ, next_request UUID)
LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
DECLARE cutoff TIMESTAMPTZ := gs_login_retention_cutoff();
BEGIN
    WITH page AS MATERIALIZED (
        SELECT finished_at, request_id FROM game_session_initial_gameplay_login_journal
         WHERE (finished_at, request_id) > (coalesce(after_time, '-infinity'::timestamptz), after_request)
           AND finished_at < cutoff
         ORDER BY finished_at, request_id LIMIT 250 FOR UPDATE SKIP LOCKED
    ), removed AS (
        DELETE FROM game_session_initial_gameplay_login_journal target USING page
         WHERE target.request_id = page.request_id AND gs_login_unreferenced(page.request_id)
        RETURNING target.request_id
    )
    SELECT totals.n, last_row.finished_at, last_row.request_id
      INTO deleted_count, next_time, next_request
      FROM (SELECT count(*) AS n FROM removed) totals
      LEFT JOIN (SELECT finished_at, request_id FROM page ORDER BY finished_at, request_id OFFSET 249) last_row ON TRUE;

    SELECT greatest(0, floor(extract(epoch FROM statement_timestamp() - min(finished_at))))::bigint
      INTO oldest_seconds FROM game_session_initial_gameplay_login_journal
     WHERE finished_at IS NOT NULL;
    RETURN NEXT;
END;
$$;

-- Each claim briefly locks the same row whose change settles that duty.
CREATE INDEX gs_admitted_release_candidates ON game_session_canonical_gameplay_binding_inventory(transition_id)
    WHERE lifecycle IN ('ACTIVE', 'TERMINAL_UNRESOLVED');
CREATE INDEX gs_admitted_intent_transition ON game_session_original_new_admitted_logout_intent(transition_id);
CREATE INDEX gs_admitted_final_candidates ON game_session_original_new_capacity_execution(transition_id)
    WHERE status NOT IN ('COMMITTED', 'CLOSED');

-- A completing writer needs no direct access to the retry table.
CREATE FUNCTION gs_finish_admitted_retry() RETURNS TRIGGER LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${serviceSchema}", pg_temp AS $$
BEGIN
    DELETE FROM game_session_admitted_teardown_retry
        WHERE transition_id = NEW.transition_id AND duty = TG_ARGV[0];
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION gs_finish_admitted_retry() FROM PUBLIC;
CREATE TRIGGER gs_finish_admitted_final AFTER UPDATE OF status ON game_session_original_new_capacity_execution
    FOR EACH ROW WHEN (NEW.status IN ('COMMITTED', 'CLOSED') AND OLD.status <> NEW.status)
    EXECUTE FUNCTION gs_finish_admitted_retry('FINAL');
CREATE TRIGGER gs_finish_admitted_release AFTER UPDATE OF lifecycle ON game_session_canonical_gameplay_binding_inventory
    FOR EACH ROW WHEN (NEW.lifecycle = 'TERMINAL' AND OLD.lifecycle <> NEW.lifecycle)
    EXECUTE FUNCTION gs_finish_admitted_retry('RELEASE');
CREATE TRIGGER gs_finish_admitted_receipt AFTER UPDATE OF state ON game_session_original_new_admitted_teardown
    FOR EACH ROW WHEN (NEW.state = 'RETIRED' AND OLD.state <> NEW.state)
    EXECUTE FUNCTION gs_finish_admitted_retry('RECEIPT');

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_admitted_teardown_retry','game_session_admitted_teardown_retry',
    'CONTROL','NOT_PAYLOAD','CONTROL_ONLY','OWNER_POLICY_RETAINED',
    'Temporary retry times for ended sessions. Removed when each duty ends.'),
    ('game_session_login_attempt_fence','game_session_login_attempt_fence',
    'CONTROL','NOT_PAYLOAD','CONTROL_ONLY','IMMUTABLE_RETAINED',
    'Permanent original LOGIN request and caller fence uniqueness after journal retirement.'),
    ('game_session_login_retention_policy','game_session_login_retention_policy',
    'CONTROL','NOT_PAYLOAD','CONTROL_ONLY','OWNER_POLICY_RETAINED',
    'Service-local minimum retention and hold for unreferenced terminal LOGIN journals.');

DO $migration$
DECLARE definition TEXT; original TEXT; replacement TEXT;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    original := $needle$        ('1092','V1092__settle_expired_gameplay_admission.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1093','V1093__retire_finished_login_journals.sql');$entry$;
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
