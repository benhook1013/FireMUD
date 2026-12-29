-- The encrypted reply is separate from the durable issuance proof and disposal guard.
ALTER TABLE account_gameplay_delegation_response_envelopes ADD COLUMN finished_at TIMESTAMPTZ;
CREATE TABLE account_login_retention_policy (
    singleton BOOLEAN PRIMARY KEY CHECK (singleton),
    keep_days INTEGER NOT NULL DEFAULT 7 CHECK (keep_days BETWEEN 7 AND 36500),
    held BOOLEAN NOT NULL DEFAULT FALSE
);
INSERT INTO account_login_retention_policy (singleton) VALUES (TRUE);

-- [jooq ignore start]
CREATE INDEX account_login_finished ON account_gameplay_delegation_response_envelopes (finished_at, request_id)
    WHERE finished_at IS NOT NULL;
CREATE INDEX account_login_play_request ON account_gameplay_admission_lease_operations
    ((evidence_json::jsonb #>> '{tokenIdentityEvidence,issuanceRequestId}'));

CREATE FUNCTION account_login_retired(original UUID, issuance UUID, digest TEXT) RETURNS BOOLEAN
LANGUAGE sql STABLE
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
    SELECT EXISTS (
        SELECT 1 FROM account_initial_gameplay_login_disposals d
        JOIN account_gameplay_delegation_issuance_operations i ON i.operation_id = d.issuance_operation_id
        WHERE d.request_id = original AND i.request_id = original AND i.operation_id = issuance
          AND d.state = 'RETIRED' AND d.owner_proof_kind = 'PHYSICAL_TOKEN_DENIAL'
          AND i.status = 'COMMITTED' AND d.account_uuid = i.account_uuid
          AND d.caller_context_id = i.caller_context_id AND d.caller_workload = i.caller_workload
          AND d.original_token_hash = digest AND i.token_hash = digest)
$$;

CREATE FUNCTION account_login_unreferenced(original UUID) RETURNS BOOLEAN LANGUAGE sql STABLE
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
    SELECT NOT EXISTS (SELECT 1 FROM account_gameplay_admission_lease_operations
                        WHERE evidence_json::jsonb #>> '{tokenIdentityEvidence,issuanceRequestId}' = original::text)
$$;

CREATE FUNCTION account_login_retention_cutoff() RETURNS TIMESTAMPTZ LANGUAGE sql STABLE
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
    SELECT statement_timestamp() - keep_days * INTERVAL '24 hours'
      FROM account_login_retention_policy WHERE singleton AND NOT held
$$;

-- Preserve V149's exact INSERT validation and its separate TRUNCATE guard. The only
-- permitted update stamps the later of confirmed disposal and the last possible recovery.
DROP TRIGGER account_gameplay_delegation_response_envelope_guard ON account_gameplay_delegation_response_envelopes;
CREATE TRIGGER account_gameplay_delegation_response_envelope_guard
    BEFORE INSERT ON account_gameplay_delegation_response_envelopes
    FOR EACH ROW EXECUTE FUNCTION account_gameplay_delegation_response_envelope_guard();

CREATE FUNCTION account_login_retention_guard() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        NEW.finished_at := NULL;
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN
        IF (OLD.finished_at < account_login_retention_cutoff()
            AND to_timestamp(OLD.response_recovery_expiry_epoch_ms / 1000) <= OLD.finished_at
            AND account_login_retired(OLD.request_id, OLD.operation_id, OLD.token_hash)
            AND account_login_unreferenced(OLD.request_id)) IS NOT TRUE THEN
            RAISE EXCEPTION 'LOGIN response is still required' USING ERRCODE = '23514';
        END IF;
        RETURN OLD;
    END IF;
    NEW.finished_at := OLD.finished_at;
    IF NEW IS DISTINCT FROM OLD OR OLD.finished_at IS NOT NULL
        OR NOT account_login_retired(OLD.request_id, OLD.operation_id, OLD.token_hash) THEN
        RAISE EXCEPTION 'Account gameplay delegation response envelope is immutable'
            USING ERRCODE = '23514', CONSTRAINT = 'account_gameplay_delegation_response_immutable';
    END IF;
    NEW.finished_at := greatest(clock_timestamp(), to_timestamp(OLD.response_recovery_expiry_epoch_ms / 1000));
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_login_retention BEFORE INSERT OR UPDATE OR DELETE ON account_gameplay_delegation_response_envelopes
    FOR EACH ROW EXECUTE FUNCTION account_login_retention_guard();

CREATE FUNCTION account_stamp_retired_login() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
BEGIN
    UPDATE account_gameplay_delegation_response_envelopes
       SET finished_at = clock_timestamp()
     WHERE request_id = NEW.request_id AND finished_at IS NULL
       AND account_login_retired(request_id, operation_id, token_hash);
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_stamp_retired_login AFTER UPDATE ON account_initial_gameplay_login_disposals
    FOR EACH ROW WHEN (NEW.state = 'RETIRED') EXECUTE FUNCTION account_stamp_retired_login();

-- Prior disposals have no reliable completion timestamp. Start their entire hold now.
UPDATE account_gameplay_delegation_response_envelopes SET finished_at = clock_timestamp()
 WHERE account_login_retired(request_id, operation_id, token_hash);

-- The physical denial intent remains separate from this permanent, post-commit clock proof.
-- A restored unbound image cannot say that no token was ever issued.
CREATE TABLE account_login_expiry_fence (
    request_id UUID PRIMARY KEY,
    caller_context_id UUID NOT NULL,
    caller_workload VARCHAR(256) NOT NULL,
    disposal_operation_id UUID NOT NULL UNIQUE,
    disposal_digest VARCHAR(64) NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    compacted BOOLEAN NOT NULL DEFAULT FALSE,
    CHECK (finished_at IS NULL OR finished_at >= observed_at + interval '360 seconds'),
    CHECK (NOT compacted OR finished_at IS NOT NULL)
);
CREATE INDEX account_login_expired ON account_login_expiry_fence (finished_at, request_id)
    WHERE finished_at IS NOT NULL AND NOT compacted;

CREATE FUNCTION account_protect_login_expiry() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.finished_at IS NOT NULL OR NEW.compacted OR NOT EXISTS (
            SELECT 1 FROM account_initial_gameplay_login_disposals d
             WHERE d.request_id = NEW.request_id AND d.disposal_operation_id = NEW.disposal_operation_id
               AND d.caller_context_id = NEW.caller_context_id AND d.caller_workload = NEW.caller_workload
               AND d.disposal_digest = NEW.disposal_digest AND d.original_token_hash IS NULL
               AND d.state = 'PENDING' AND d.witness_canonical_bytes = convert_to('{"present":false}', 'UTF8')
               AND d.xmin <> pg_current_xact_id()::xid
        ) THEN
            RAISE EXCEPTION 'Committed original LOGIN guard required' USING ERRCODE = '23514';
        END IF;
        NEW.observed_at := clock_timestamp();
        RETURN NEW;
    END IF;
    IF TG_OP <> 'UPDATE' THEN
        RAISE EXCEPTION 'Expired LOGIN fences are permanent' USING ERRCODE = '23514';
    END IF;
    IF (to_jsonb(NEW) - ARRAY['finished_at','compacted'])
        IS DISTINCT FROM (to_jsonb(OLD) - ARRAY['finished_at','compacted']) THEN
        RAISE EXCEPTION 'LOGIN guard identity and observation are immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.finished_at IS NULL AND NOT NEW.compacted AND NEW.finished_at IS NOT NULL
        AND clock_timestamp() >= OLD.observed_at + interval '360 seconds' THEN
        NEW.finished_at := clock_timestamp();
        RETURN NEW;
    END IF;
    IF OLD.finished_at IS NOT NULL AND NEW.finished_at = OLD.finished_at
        AND NOT OLD.compacted AND NEW.compacted AND NOT EXISTS (
            SELECT 1 FROM account_initial_gameplay_login_disposals WHERE request_id = OLD.request_id
        ) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'Invalid LOGIN expiry transition' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER account_protect_login_expiry BEFORE INSERT OR UPDATE OR DELETE ON account_login_expiry_fence
    FOR EACH ROW EXECUTE FUNCTION account_protect_login_expiry();
CREATE TRIGGER account_keep_login_expiry BEFORE TRUNCATE ON account_login_expiry_fence
    FOR EACH STATEMENT EXECUTE FUNCTION account_protect_login_expiry();

-- Retain the original request lock and deny writers across the intent-to-fence handoff.
CREATE OR REPLACE FUNCTION account_initial_gameplay_login_writer_guard() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('account-gameplay-delegation-request/' || NEW.request_id::text, 0));
    IF EXISTS (SELECT 1 FROM account_initial_gameplay_login_disposals WHERE request_id = NEW.request_id)
        OR EXISTS (SELECT 1 FROM account_login_expiry_fence WHERE request_id = NEW.request_id) THEN
        RAISE EXCEPTION 'Original LOGIN is disposed or disposal pending' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION account_guard_expired_intent() RETURNS TRIGGER LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF EXISTS (SELECT 1 FROM account_login_expiry_fence WHERE request_id = NEW.request_id) THEN
            RAISE EXCEPTION 'Guarded LOGIN cannot reopen' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_WHEN = 'AFTER' THEN
        UPDATE account_login_expiry_fence SET compacted = TRUE WHERE request_id = OLD.request_id;
        RETURN OLD;
    END IF;
    IF OLD.state <> 'PENDING' OR OLD.original_token_hash IS NOT NULL OR OLD.issuance_operation_id IS NOT NULL
        OR NOT EXISTS (SELECT 1 FROM account_login_expiry_fence f
            WHERE f.request_id = OLD.request_id AND f.disposal_operation_id = OLD.disposal_operation_id
              AND f.disposal_digest = OLD.disposal_digest AND f.finished_at < account_login_retention_cutoff())
        OR NOT account_login_unreferenced(OLD.request_id) THEN
        RAISE EXCEPTION 'Original LOGIN guard still required' USING ERRCODE = '23514';
    END IF;
    RETURN OLD;
END;
$$;
DROP TRIGGER account_initial_gameplay_login_disposal_immutable ON account_initial_gameplay_login_disposals;
CREATE TRIGGER account_initial_gameplay_login_disposal_immutable
    BEFORE INSERT OR UPDATE ON account_initial_gameplay_login_disposals
    FOR EACH ROW EXECUTE FUNCTION account_initial_gameplay_login_disposal_immutable();
CREATE TRIGGER account_guard_expired_intent BEFORE INSERT OR DELETE ON account_initial_gameplay_login_disposals
    FOR EACH ROW EXECUTE FUNCTION account_guard_expired_intent();
CREATE TRIGGER account_mark_expired_intent AFTER DELETE ON account_initial_gameplay_login_disposals
    FOR EACH ROW EXECUTE FUNCTION account_guard_expired_intent();

-- The cursor bounds inspected rows as well as deletes when a long prefix is held.
-- It is a hint local to one worker. Wrap on a short page to revisit skipped locks.
CREATE FUNCTION account_sweep_finished_logins(after_time TIMESTAMPTZ, after_request UUID)
RETURNS TABLE(deleted_count BIGINT, oldest_seconds BIGINT, next_time TIMESTAMPTZ, next_request UUID)
LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
DECLARE cutoff TIMESTAMPTZ := account_login_retention_cutoff();
BEGIN
    WITH page AS MATERIALIZED (
        SELECT * FROM (
            (SELECT finished_at, request_id, FALSE AS expired FROM account_gameplay_delegation_response_envelopes
             WHERE (finished_at, request_id) > (coalesce(after_time, '-infinity'::timestamptz), after_request)
               AND finished_at < cutoff ORDER BY finished_at, request_id LIMIT 250)
            UNION ALL
            (SELECT finished_at, request_id, TRUE FROM account_login_expiry_fence
             WHERE NOT compacted AND (finished_at, request_id) > (coalesce(after_time, '-infinity'::timestamptz), after_request)
               AND finished_at < cutoff ORDER BY finished_at, request_id LIMIT 250)
        ) candidates ORDER BY finished_at, request_id LIMIT 250
    ), replies AS (
        SELECT e.request_id FROM account_gameplay_delegation_response_envelopes e JOIN page USING (request_id)
         WHERE NOT page.expired AND account_login_unreferenced(e.request_id) FOR UPDATE OF e SKIP LOCKED
    ), intents AS (
        SELECT d.request_id FROM account_initial_gameplay_login_disposals d JOIN page USING (request_id)
         WHERE page.expired AND d.issuance_operation_id IS NULL AND account_login_unreferenced(d.request_id) FOR UPDATE OF d SKIP LOCKED
    ), removed AS (
        DELETE FROM account_gameplay_delegation_response_envelopes target USING replies
         WHERE target.request_id = replies.request_id RETURNING target.request_id
    ), compacted_intents AS (
        DELETE FROM account_initial_gameplay_login_disposals target USING intents
         WHERE target.request_id = intents.request_id RETURNING target.request_id
    )
    SELECT (SELECT count(*) FROM removed) + (SELECT count(*) FROM compacted_intents),
           last_row.finished_at, last_row.request_id
      INTO deleted_count, next_time, next_request
      FROM (SELECT 1) totals
      LEFT JOIN (SELECT finished_at, request_id FROM page ORDER BY finished_at, request_id OFFSET 249) last_row ON TRUE;

    SELECT greatest(0, floor(extract(epoch FROM statement_timestamp() - least(
        (SELECT min(finished_at) FROM account_gameplay_delegation_response_envelopes WHERE finished_at IS NOT NULL),
        (SELECT min(finished_at) FROM account_login_expiry_fence WHERE finished_at IS NOT NULL AND NOT compacted)
    ))))::bigint INTO oldest_seconds;
    RETURN NEXT;
END;
$$;
-- [jooq ignore stop]
