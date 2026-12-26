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

-- The cursor bounds inspected rows as well as deletes when a long prefix is held.
-- It is a hint local to one worker. Wrap on a short page to revisit skipped locks.
CREATE FUNCTION account_sweep_finished_logins(after_time TIMESTAMPTZ, after_request UUID)
RETURNS TABLE(deleted_count BIGINT, oldest_seconds BIGINT, next_time TIMESTAMPTZ, next_request UUID)
LANGUAGE plpgsql
SET search_path = "${serviceSchema}", pg_catalog, pg_temp AS $$
DECLARE cutoff TIMESTAMPTZ := account_login_retention_cutoff();
BEGIN
    WITH page AS MATERIALIZED (
        SELECT finished_at, request_id FROM account_gameplay_delegation_response_envelopes
         WHERE (finished_at, request_id) > (coalesce(after_time, '-infinity'::timestamptz), after_request)
           AND finished_at < cutoff
         ORDER BY finished_at, request_id LIMIT 250 FOR UPDATE SKIP LOCKED
    ), removed AS (
        DELETE FROM account_gameplay_delegation_response_envelopes target USING page
         WHERE target.request_id = page.request_id AND account_login_unreferenced(page.request_id)
        RETURNING target.request_id
    )
    SELECT totals.n, last_row.finished_at, last_row.request_id
      INTO deleted_count, next_time, next_request
      FROM (SELECT count(*) AS n FROM removed) totals
      LEFT JOIN (SELECT finished_at, request_id FROM page ORDER BY finished_at, request_id OFFSET 249) last_row ON TRUE;

    SELECT greatest(0, floor(extract(epoch FROM statement_timestamp() - min(finished_at))))::bigint
      INTO oldest_seconds FROM account_gameplay_delegation_response_envelopes
     WHERE finished_at IS NOT NULL;
    RETURN NEXT;
END;
$$;
-- [jooq ignore stop]
