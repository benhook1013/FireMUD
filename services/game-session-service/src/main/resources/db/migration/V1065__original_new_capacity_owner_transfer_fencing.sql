-- Future execution exclusion only. Account retains every unresolved reservation and full hold.

CREATE TABLE game_session_region_owner_transfer (
    transfer_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    game_instance_id UUID NOT NULL,
    region_id UUID NOT NULL,
    region_epoch BIGINT NOT NULL CHECK (region_epoch > 0),
    old_owner_id VARCHAR(120) NOT NULL CHECK (old_owner_id <> '' AND btrim(old_owner_id)=old_owner_id),
    old_owner_fence BIGINT NOT NULL UNIQUE CHECK (old_owner_fence > 0),
    old_lease_correlation CHAR(64) NOT NULL CHECK (old_lease_correlation ~ '^[0-9a-f]{64}$'),
    source_digest VARCHAR(71) NOT NULL CHECK (source_digest ~ '^sha256:[0-9a-f]{64}$'),
    intent_digest VARCHAR(71) NOT NULL CHECK (intent_digest ~ '^sha256:[0-9a-f]{64}$'),
    state VARCHAR(16) NOT NULL CHECK (state IN ('FROZEN','COMPLETED')),
    incarnation_digest VARCHAR(71) CHECK (incarnation_digest ~ '^sha256:[0-9a-f]{64}$'),
    verification_round UUID,
    verification_cursor BIGINT NOT NULL DEFAULT -1 CHECK (verification_cursor >= -1),
    verification_complete BOOLEAN NOT NULL DEFAULT false,
    new_owner_id VARCHAR(120),
    new_owner_fence BIGINT CHECK (new_owner_fence > old_owner_fence),
    new_lease_correlation CHAR(64) CHECK (new_lease_correlation ~ '^[0-9a-f]{64}$'),
    reserved_execution_items INTEGER CHECK (reserved_execution_items >= 0),
    reserved_origin_items INTEGER CHECK (reserved_origin_items >= 0),
    FOREIGN KEY (tenant_id,game_instance_id,region_id)
        REFERENCES game_session_region_runtime_status(tenant_id,game_instance_id,region_id),
    CHECK ((state='COMPLETED') = (new_owner_id IS NOT NULL AND new_owner_fence IS NOT NULL AND new_lease_correlation IS NOT NULL)),
    CHECK (state='COMPLETED' OR (new_owner_id IS NULL AND new_owner_fence IS NULL AND new_lease_correlation IS NULL)),
    CONSTRAINT gs_region_transfer_history_reservation_pair
        CHECK ((reserved_execution_items IS NULL) = (reserved_origin_items IS NULL))
);

CREATE UNIQUE INDEX gs_region_owner_transfer_frozen_scope
    ON game_session_region_owner_transfer(tenant_id,game_instance_id,region_id) WHERE state='FROZEN';

CREATE TABLE game_session_region_owner_transfer_item (
    transfer_id UUID NOT NULL REFERENCES game_session_region_owner_transfer(transfer_id),
    target_ordinal BIGINT NOT NULL CHECK (target_ordinal >= 0),
    execution_digest VARCHAR(71) NOT NULL REFERENCES game_session_original_new_capacity_execution(execution_digest),
    canonical_execution BYTEA NOT NULL CHECK (octet_length(canonical_execution) BETWEEN 1 AND 1048576),
    candidate_digest VARCHAR(71) NOT NULL CHECK (candidate_digest ~ '^sha256:[0-9a-f]{64}$'),
    tenant_gameplay_tag VARCHAR(44) NOT NULL,
    workload_namespace VARCHAR(253) NOT NULL,
    allocation_version INTEGER NOT NULL CHECK (allocation_version > 0),
    fence_readback BYTEA CHECK (octet_length(fence_readback) BETWEEN 1 AND 1048576),
    incarnation_digest VARCHAR(71) CHECK (incarnation_digest ~ '^sha256:[0-9a-f]{64}$'),
    before_payload_digest VARCHAR(71) CHECK (before_payload_digest ~ '^sha256:[0-9a-f]{64}$'),
    after_payload_digest VARCHAR(71) CHECK (after_payload_digest ~ '^sha256:[0-9a-f]{64}$'),
    verified_round UUID,
    fence_dispatch_id UUID,
    fence_dispatch_incarnation VARCHAR(71),
    PRIMARY KEY (transfer_id,target_ordinal),
    UNIQUE (transfer_id,execution_digest),
    CHECK ((fence_readback IS NULL AND incarnation_digest IS NULL AND before_payload_digest IS NULL AND after_payload_digest IS NULL)
        OR (fence_readback IS NOT NULL AND incarnation_digest IS NOT NULL AND before_payload_digest IS NOT NULL AND after_payload_digest IS NOT NULL)),
    CHECK (verified_round IS NULL OR fence_readback IS NOT NULL),
    CONSTRAINT gs_region_fence_dispatch_tuple CHECK (
        (fence_dispatch_id IS NULL AND fence_dispatch_incarnation IS NULL)
        OR (fence_dispatch_id IS NOT NULL AND fence_dispatch_incarnation IS NOT NULL
            AND fence_dispatch_incarnation ~ '^sha256:[0-9a-f]{64}$')),
    CONSTRAINT gs_region_fence_receipt_dispatch_incarnation CHECK (
        fence_dispatch_id IS NULL OR (
            fence_dispatch_id <> '00000000-0000-0000-0000-000000000000'::uuid
            AND (fence_readback IS NULL OR (
                incarnation_digest IS NOT NULL
                AND fence_dispatch_incarnation IS NOT NULL
                AND incarnation_digest = fence_dispatch_incarnation
            ))
        )
    )
);

CREATE INDEX gs_original_new_capacity_unresolved_transition
    ON game_session_original_new_capacity_execution(transition_id,execution_digest)
    WHERE status IN ('INSTALL_DISPATCHED','AUTHORIZED');

-- One retained submission authority per execution across successive owner generations.
CREATE UNIQUE INDEX gs_region_fence_dispatch_execution
    ON game_session_region_owner_transfer_item(execution_digest)
    WHERE fence_dispatch_id IS NOT NULL;
CREATE INDEX gs_region_fence_receipt_execution
    ON game_session_region_owner_transfer_item(execution_digest)
    WHERE fence_readback IS NOT NULL;

-- Bound retained transfer parents and their full worst-case execution and fence receipts.
CREATE TABLE game_session_region_transfer_history_budget (
    tenant_id UUID PRIMARY KEY REFERENCES game_session_canonical_tenant_gameplay_tag(tenant_id),
    maximum_transfers INTEGER NOT NULL CHECK (maximum_transfers > 0),
    maximum_items INTEGER NOT NULL CHECK (maximum_items > 0)
);

CREATE INDEX gs_region_transfer_history_by_tenant
    ON game_session_region_owner_transfer(tenant_id, transfer_id);

-- [jooq ignore start]

CREATE FUNCTION guard_gs_region_owner_transfer() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Region owner transfer custody is retained' USING ERRCODE='23514';
    END IF;
    IF ROW(NEW.transfer_id,NEW.tenant_id,NEW.game_instance_id,NEW.region_id,NEW.region_epoch,
        NEW.old_owner_id,NEW.old_owner_fence,NEW.old_lease_correlation,NEW.source_digest,NEW.intent_digest)
       IS DISTINCT FROM ROW(OLD.transfer_id,OLD.tenant_id,OLD.game_instance_id,OLD.region_id,OLD.region_epoch,
        OLD.old_owner_id,OLD.old_owner_fence,OLD.old_lease_correlation,OLD.source_digest,OLD.intent_digest)
       OR (OLD.state='COMPLETED' AND NEW IS DISTINCT FROM OLD)
       OR (OLD.incarnation_digest IS NOT NULL AND NEW.incarnation_digest IS DISTINCT FROM OLD.incarnation_digest)
       OR (OLD.verification_round IS NOT NULL AND NEW.verification_round IS DISTINCT FROM OLD.verification_round)
       OR NEW.verification_cursor<OLD.verification_cursor
       OR (OLD.verification_complete AND NOT NEW.verification_complete) THEN
        RAISE EXCEPTION 'Region transfer source and completed custody are immutable' USING ERRCODE='23514';
    END IF;
    IF NEW.state='COMPLETED' AND OLD.state='FROZEN'
       AND EXISTS (SELECT 1 FROM game_session_region_owner_transfer_item i WHERE i.transfer_id=NEW.transfer_id) THEN
        IF NEW.verification_complete IS DISTINCT FROM true
           OR NEW.incarnation_digest IS NULL OR NEW.verification_round IS NULL THEN
            RAISE EXCEPTION 'Captured region transfer requires complete current verification' USING ERRCODE='23514';
        END IF;
        IF EXISTS (
            SELECT 1 FROM game_session_region_owner_transfer_item i
            LEFT JOIN game_session_original_new_capacity_execution e
              ON e.execution_digest=i.execution_digest
            LEFT JOIN game_session_canonical_binding_transition t
              ON t.transition_id=e.transition_id
            LEFT JOIN game_session_canonical_binding_region_bridge_obligation b
              ON b.transition_id=e.transition_id AND b.tenant_id=NEW.tenant_id
             AND b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id
            LEFT JOIN game_session_canonical_tenant_gameplay_tag a
              ON a.tenant_id=e.tenant_id
            WHERE i.transfer_id=NEW.transfer_id AND (
                e.execution_digest IS NULL
                OR i.canonical_execution IS DISTINCT FROM e.canonical_execution
                OR i.candidate_digest IS DISTINCT FROM t.original_new_candidate_digest
                OR i.tenant_gameplay_tag IS DISTINCT FROM e.tenant_gameplay_tag
                OR i.tenant_gameplay_tag IS DISTINCT FROM a.tenant_gameplay_tag
                OR i.allocation_version IS DISTINCT FROM a.allocation_version
                OR b.transition_id IS NULL
                OR i.fence_readback IS NULL
                OR i.incarnation_digest IS DISTINCT FROM NEW.incarnation_digest
                OR i.before_payload_digest IS NULL
                OR i.after_payload_digest IS NULL
                OR i.verified_round IS DISTINCT FROM NEW.verification_round)) THEN
            RAISE EXCEPTION 'Captured region transfer item lacks its full exact current receipt' USING ERRCODE='23514';
        END IF;
    END IF;
    IF NEW.state='COMPLETED' AND EXISTS (
        SELECT 1 FROM game_session_original_new_capacity_execution e
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=e.transition_id
        WHERE b.tenant_id=NEW.tenant_id AND b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id
          AND e.status IN ('INSTALL_DISPATCHED','AUTHORIZED') AND NOT EXISTS (
            SELECT 1 FROM game_session_region_owner_transfer_item i
            WHERE i.transfer_id=NEW.transfer_id AND i.execution_digest=e.execution_digest
              AND i.canonical_execution=e.canonical_execution AND i.fence_readback IS NOT NULL
              AND i.incarnation_digest=NEW.incarnation_digest AND i.verified_round=NEW.verification_round
              AND NEW.verification_complete)) THEN
        RAISE EXCEPTION 'Unresolved original lacks complete current transfer custody' USING ERRCODE='23514';
    END IF;
    -- A charge without an execution is settled only under its selected owner, so keep that
    -- owner current until Account's exact denial is retained.
    IF NEW.state='COMPLETED' AND EXISTS (
        SELECT 1 FROM game_session_capacity_evidence_charge c
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=c.admission_id
        WHERE b.tenant_id=NEW.tenant_id AND b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id
          AND c.account_denial_id IS NULL AND NOT EXISTS (
            SELECT 1 FROM game_session_original_new_capacity_execution e
            WHERE e.admission_attempt_id=c.admission_attempt_id)) THEN
        RAISE EXCEPTION 'Unsettled capacity charge blocks region transfer completion' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_owner_transfer_guard BEFORE UPDATE OR DELETE ON game_session_region_owner_transfer
    FOR EACH ROW EXECUTE FUNCTION guard_gs_region_owner_transfer();

CREATE FUNCTION guard_gs_region_owner_transfer_item() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent game_session_region_owner_transfer%ROWTYPE;
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Region transfer item is retained' USING ERRCODE='23514';
    END IF;
    IF TG_OP='INSERT' THEN
        SELECT * INTO STRICT parent FROM game_session_region_owner_transfer WHERE transfer_id=NEW.transfer_id FOR UPDATE;
    ELSE
        SELECT * INTO STRICT parent FROM game_session_region_owner_transfer WHERE transfer_id=NEW.transfer_id;
    END IF;
    IF parent.state<>'FROZEN' THEN
        RAISE EXCEPTION 'Completed transfer cannot acquire or change custody' USING ERRCODE='23514';
    END IF;
    -- Advance the parent tuple while holding its lock. A concurrent completion with an older
    -- REPEATABLE READ snapshot must fail serialization instead of completing over this child.
    IF TG_OP='INSERT' THEN
        UPDATE game_session_region_owner_transfer SET state=state
         WHERE transfer_id=NEW.transfer_id AND state='FROZEN';
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Completed transfer cannot acquire or change custody' USING ERRCODE='23514';
        END IF;
        PERFORM 1 FROM game_session_original_new_capacity_execution e
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=e.transition_id
        JOIN game_session_canonical_binding_transition t ON t.transition_id=e.transition_id
        -- Reject an allocation version that completion would refuse, so it never takes the slot.
        JOIN game_session_canonical_tenant_gameplay_tag a ON a.tenant_id=e.tenant_id
          AND a.tenant_gameplay_tag=NEW.tenant_gameplay_tag AND a.allocation_version=NEW.allocation_version
        WHERE e.execution_digest=NEW.execution_digest AND e.canonical_execution=NEW.canonical_execution
          AND e.tenant_gameplay_tag=NEW.tenant_gameplay_tag AND t.original_new_candidate_digest=NEW.candidate_digest
          AND b.tenant_id=parent.tenant_id AND b.game_instance_id=parent.game_instance_id AND b.region_id=parent.region_id
          AND e.status IN ('INSTALL_DISPATCHED','AUTHORIZED')
        FOR SHARE OF e;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Transfer item differs from unresolved original region execution' USING ERRCODE='23514';
        END IF;
    END IF;
    IF TG_OP='UPDATE' AND (
        ROW(NEW.transfer_id,NEW.target_ordinal,NEW.execution_digest,NEW.canonical_execution,NEW.candidate_digest,
            NEW.tenant_gameplay_tag,NEW.workload_namespace,NEW.allocation_version)
        IS DISTINCT FROM ROW(OLD.transfer_id,OLD.target_ordinal,OLD.execution_digest,OLD.canonical_execution,OLD.candidate_digest,
            OLD.tenant_gameplay_tag,OLD.workload_namespace,OLD.allocation_version)
        OR (OLD.fence_readback IS NOT NULL AND ROW(NEW.fence_readback,NEW.incarnation_digest,NEW.before_payload_digest,NEW.after_payload_digest)
            IS DISTINCT FROM ROW(OLD.fence_readback,OLD.incarnation_digest,OLD.before_payload_digest,OLD.after_payload_digest))
        OR (OLD.verified_round IS NOT NULL AND NEW.verified_round IS DISTINCT FROM OLD.verified_round)) THEN
        RAISE EXCEPTION 'Transfer original and retained fence receipt are immutable' USING ERRCODE='23514';
    END IF;
    IF NEW.verified_round IS NOT NULL AND NEW.verified_round IS DISTINCT FROM parent.verification_round THEN
        RAISE EXCEPTION 'Transfer verification round differs from current intent' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_owner_transfer_item_guard BEFORE INSERT OR UPDATE OR DELETE ON game_session_region_owner_transfer_item
    FOR EACH ROW EXECUTE FUNCTION guard_gs_region_owner_transfer_item();

CREATE FUNCTION reject_gs_region_owner_transfer_truncate() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Region owner transfer custody is retained' USING ERRCODE='23514';
END;
$$;
CREATE TRIGGER gs_region_owner_transfer_no_truncate BEFORE TRUNCATE ON game_session_region_owner_transfer
    FOR EACH STATEMENT EXECUTE FUNCTION reject_gs_region_owner_transfer_truncate();
CREATE TRIGGER gs_region_owner_transfer_item_no_truncate BEFORE TRUNCATE ON game_session_region_owner_transfer_item
    FOR EACH STATEMENT EXECUTE FUNCTION reject_gs_region_owner_transfer_truncate();

CREATE FUNCTION fence_gs_capacity_dispatch_during_transfer() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE scope RECORD; current_owner RECORD;
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Region dispatch requires READ COMMITTED owner fencing' USING ERRCODE='23514';
    END IF;
    SELECT DISTINCT tenant_id,game_instance_id,region_id INTO STRICT scope
        FROM game_session_canonical_binding_region_bridge_obligation WHERE transition_id=NEW.transition_id;
    SELECT r.owner_instance_id,r.executor_fence,r.owner_service,r.paused INTO current_owner
        FROM game_session_region_runtime_status r
        WHERE r.tenant_id=scope.tenant_id AND r.game_instance_id=scope.game_instance_id AND r.region_id=scope.region_id
        FOR UPDATE;
    IF NOT FOUND OR scope.tenant_id IS DISTINCT FROM NEW.tenant_id
        OR current_owner.owner_service IS DISTINCT FROM 'game-session-service'
        OR current_owner.paused IS DISTINCT FROM false
        OR current_owner.owner_instance_id IS DISTINCT FROM NEW.selected_owner_id
        OR current_owner.executor_fence IS DISTINCT FROM NEW.selected_owner_fence THEN
        RAISE EXCEPTION 'Region dispatch requires the exact current selected owner' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM game_session_region_owner_transfer t WHERE t.tenant_id=scope.tenant_id
        AND t.game_instance_id=scope.game_instance_id AND t.region_id=scope.region_id AND t.state='FROZEN') THEN
        RAISE EXCEPTION 'Region dispatch is frozen for normal owner transfer' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM game_session_region_owner_transfer t WHERE t.tenant_id=scope.tenant_id
        AND t.game_instance_id=scope.game_instance_id AND t.region_id=scope.region_id AND t.state='COMPLETED'
        AND t.old_owner_id=NEW.selected_owner_id AND t.old_owner_fence=NEW.selected_owner_fence) THEN
        RAISE EXCEPTION 'Completed region predecessor cannot acquire dispatch' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_capacity_dispatch_transfer_fence BEFORE INSERT ON game_session_original_new_capacity_execution
    FOR EACH ROW EXECUTE FUNCTION fence_gs_capacity_dispatch_during_transfer();

CREATE FUNCTION require_gs_frozen_region_owner_transfer_insert() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE current_owner RECORD;
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Region transfer freeze requires READ COMMITTED owner fencing' USING ERRCODE='23514';
    END IF;
    IF NEW.state IS DISTINCT FROM 'FROZEN'
        OR NEW.incarnation_digest IS NOT NULL OR NEW.verification_round IS NOT NULL
        OR NEW.verification_cursor IS DISTINCT FROM -1
        OR NEW.verification_complete IS DISTINCT FROM false
        OR NEW.new_owner_id IS NOT NULL OR NEW.new_owner_fence IS NOT NULL
        OR NEW.new_lease_correlation IS NOT NULL THEN
        RAISE EXCEPTION 'Region transfer must start as a clean frozen intent' USING ERRCODE='23514';
    END IF;
    SELECT r.region_epoch,r.owner_instance_id,r.executor_fence,r.lease_token_correlation,r.owner_service,r.paused
      INTO current_owner
      FROM game_session_region_runtime_status r
     WHERE r.tenant_id=NEW.tenant_id AND r.game_instance_id=NEW.game_instance_id AND r.region_id=NEW.region_id
       FOR UPDATE;
    IF NOT FOUND OR current_owner.region_epoch IS DISTINCT FROM NEW.region_epoch
        OR current_owner.owner_instance_id IS DISTINCT FROM NEW.old_owner_id
        OR current_owner.executor_fence IS DISTINCT FROM NEW.old_owner_fence
        OR current_owner.lease_token_correlation IS DISTINCT FROM NEW.old_lease_correlation
        OR current_owner.owner_service IS DISTINCT FROM 'game-session-service'
        OR current_owner.paused IS DISTINCT FROM false THEN
        RAISE EXCEPTION 'Region transfer freeze requires the exact current owner' USING ERRCODE='23514';
    END IF;
    -- Settlement needs the selected owner unfrozen, so a charge that has neither a dispatch nor a
    -- denial must settle or dispatch first. Precharge holds this region row lock, so none can
    -- start until this freeze commits or rolls back.
    IF EXISTS (
        SELECT 1 FROM game_session_capacity_evidence_charge c
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=c.admission_id
        WHERE b.tenant_id=NEW.tenant_id AND b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id
          AND c.account_denial_id IS NULL AND NOT EXISTS (
            SELECT 1 FROM game_session_original_new_capacity_execution e
            WHERE e.admission_attempt_id=c.admission_attempt_id)) THEN
        RAISE EXCEPTION 'Undispatched capacity charge blocks region transfer freeze' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_owner_transfer_frozen_insert BEFORE INSERT ON game_session_region_owner_transfer
    FOR EACH ROW EXECUTE FUNCTION require_gs_frozen_region_owner_transfer_insert();

CREATE FUNCTION require_gs_region_owner_transfer_custody() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF ROW(NEW.executor_fence,NEW.owner_instance_id,NEW.lease_token_correlation)
       IS NOT DISTINCT FROM ROW(OLD.executor_fence,OLD.owner_instance_id,OLD.lease_token_correlation) THEN RETURN NEW; END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Region owner replacement requires READ COMMITTED owner fencing' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM game_session_region_owner_transfer t WHERE t.tenant_id=OLD.tenant_id
        AND t.game_instance_id=OLD.game_instance_id AND t.region_id=OLD.region_id AND t.state='FROZEN') THEN
        RAISE EXCEPTION 'Region transfer must complete with owner installation' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM game_session_original_new_capacity_execution e
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=e.transition_id
        WHERE b.tenant_id=OLD.tenant_id AND b.game_instance_id=OLD.game_instance_id AND b.region_id=OLD.region_id
          AND e.status IN ('INSTALL_DISPATCHED','AUTHORIZED')) AND NOT EXISTS (
        SELECT 1 FROM game_session_region_owner_transfer t WHERE t.tenant_id=OLD.tenant_id
          AND t.game_instance_id=OLD.game_instance_id AND t.region_id=OLD.region_id
          AND t.region_epoch=OLD.region_epoch AND t.old_owner_id=OLD.owner_instance_id AND t.old_owner_fence=OLD.executor_fence
          AND t.old_lease_correlation=OLD.lease_token_correlation AND t.state='COMPLETED'
          AND t.new_owner_id=NEW.owner_instance_id AND t.new_owner_fence=NEW.executor_fence
          AND t.new_lease_correlation=NEW.lease_token_correlation AND t.verification_complete) THEN
        RAISE EXCEPTION 'Region owner replacement lacks exact transfer custody' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_owner_transfer_custody BEFORE UPDATE ON game_session_region_runtime_status
    FOR EACH ROW EXECUTE FUNCTION require_gs_region_owner_transfer_custody();

CREATE TRIGGER gs_region_transfer_history_budget_retained
    BEFORE UPDATE OR DELETE ON game_session_region_transfer_history_budget
    FOR EACH ROW EXECUTE FUNCTION reject_gs_capacity_evidence_budget_mutation();
CREATE TRIGGER gs_region_transfer_history_budget_no_truncate
    BEFORE TRUNCATE ON game_session_region_transfer_history_budget
    FOR EACH STATEMENT EXECUTE FUNCTION reject_gs_capacity_evidence_budget_mutation();

-- The origin receiver installs its additional inventory census with its own schema.
CREATE FUNCTION count_gs_region_transfer_pending_origins(
    tenant UUID, game UUID, region UUID, remaining BIGINT
) RETURNS BIGINT LANGUAGE sql AS $$ SELECT 0::BIGINT $$;
CREATE FUNCTION count_gs_region_transfer_legacy_origin_items(
    tenant UUID, remaining BIGINT
) RETURNS BIGINT LANGUAGE sql AS $$ SELECT 0::BIGINT $$;

CREATE FUNCTION reserve_gs_region_transfer_history() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE limits game_session_region_transfer_history_budget%ROWTYPE;
        retained_transfers BIGINT; reserved_items BIGINT; legacy_items BIGINT; pending_items BIGINT;
        origin_items BIGINT; remaining BIGINT;
BEGIN
    -- The preceding freeze guard already holds the exact current region owner row. Dispatch
    -- takes that lock and rejects a frozen region, so the unresolved inventory cannot grow.
    IF NEW.reserved_execution_items IS NOT NULL OR NEW.reserved_origin_items IS NOT NULL
        OR current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Transfer history reservation must be computed at the owner boundary' USING ERRCODE='23514';
    END IF;
    SELECT * INTO limits FROM game_session_region_transfer_history_budget
        WHERE tenant_id=NEW.tenant_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Transfer history budget is unavailable' USING ERRCODE='23514';
    END IF;
    SELECT count(*), coalesce(sum(reserved_execution_items), 0)
      INTO retained_transfers, reserved_items
      FROM (
          SELECT reserved_execution_items::BIGINT + reserved_origin_items AS reserved_execution_items
          FROM game_session_region_owner_transfer
          WHERE tenant_id=NEW.tenant_id LIMIT limits.maximum_transfers
      ) retained;
    IF retained_transfers >= limits.maximum_transfers OR reserved_items > limits.maximum_items
        OR EXISTS (
            SELECT 1 FROM game_session_region_owner_transfer
            WHERE tenant_id=NEW.tenant_id AND state='FROZEN' AND reserved_execution_items IS NULL
        ) THEN
        RAISE EXCEPTION 'Transfer history is exhausted or has an unreserved predecessor' USING ERRCODE='23514';
    END IF;
    SELECT count(*) INTO legacy_items FROM (
        SELECT 1 FROM game_session_region_owner_transfer t
        JOIN game_session_region_owner_transfer_item i ON i.transfer_id=t.transfer_id
        WHERE t.tenant_id=NEW.tenant_id AND t.reserved_execution_items IS NULL
        LIMIT limits.maximum_items::BIGINT - reserved_items + 1
    ) retained;
    IF legacy_items > limits.maximum_items::BIGINT - reserved_items THEN
        RAISE EXCEPTION 'Legacy transfer items exhaust the retained history budget' USING ERRCODE='23514';
    END IF;
    remaining := limits.maximum_items::BIGINT - reserved_items - legacy_items;
    remaining := remaining - count_gs_region_transfer_legacy_origin_items(NEW.tenant_id, remaining);
    IF remaining < 0 THEN
        RAISE EXCEPTION 'Legacy origin transfer items exhaust the retained history budget' USING ERRCODE='23514';
    END IF;
    -- Region obligations are uniquely keyed by transition. The indexed region inventory is
    -- bounded before the aggregate; a successful reservation therefore covers every item.
    SELECT count(*) INTO pending_items FROM (
        SELECT 1 FROM game_session_original_new_capacity_execution e
        JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=e.transition_id
        WHERE b.tenant_id=NEW.tenant_id AND b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id
          AND e.status IN ('INSTALL_DISPATCHED','AUTHORIZED')
        LIMIT remaining + 1
    ) pending;
    IF pending_items > remaining THEN
        RAISE EXCEPTION 'Transfer history cannot reserve its full execution inventory' USING ERRCODE='23514';
    END IF;
    origin_items := count_gs_region_transfer_pending_origins(
        NEW.tenant_id, NEW.game_instance_id, NEW.region_id, remaining - pending_items);
    IF origin_items > remaining - pending_items THEN
        RAISE EXCEPTION 'Transfer history cannot reserve its full origin inventory' USING ERRCODE='23514';
    END IF;
    NEW.reserved_execution_items := pending_items::INTEGER;
    NEW.reserved_origin_items := origin_items::INTEGER;
    RETURN NEW;
END;
$$;
-- PostgreSQL invokes same-kind triggers in name order. Run after the freeze guard.
CREATE TRIGGER gs_region_owner_transfer_history_reserve
    BEFORE INSERT ON game_session_region_owner_transfer
    FOR EACH ROW EXECUTE FUNCTION reserve_gs_region_transfer_history();

CREATE FUNCTION preserve_gs_region_transfer_history_reservation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.reserved_execution_items IS DISTINCT FROM OLD.reserved_execution_items
        OR NEW.reserved_origin_items IS DISTINCT FROM OLD.reserved_origin_items THEN
        RAISE EXCEPTION 'Transfer history reservation is immutable' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_owner_transfer_history_retained
    BEFORE UPDATE ON game_session_region_owner_transfer
    FOR EACH ROW EXECUTE FUNCTION preserve_gs_region_transfer_history_reservation();

CREATE FUNCTION require_gs_region_transfer_item_reservation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE reserved_items INTEGER;
BEGIN
    SELECT reserved_execution_items INTO STRICT reserved_items
        FROM game_session_region_owner_transfer WHERE transfer_id=NEW.transfer_id;
    -- The existing primary key makes the bounded ordinal one retained slot. Predecessor
    -- frozen intents can complete before a tenant may freeze any new transfer.
    IF reserved_items IS NOT NULL AND NEW.target_ordinal >= reserved_items THEN
        RAISE EXCEPTION 'Transfer item is outside its reserved inventory' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_owner_transfer_item_reservation
    BEFORE INSERT ON game_session_region_owner_transfer_item
    FOR EACH ROW EXECUTE FUNCTION require_gs_region_transfer_item_reservation();

CREATE FUNCTION require_gs_region_transfer_dispatch_incarnation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM game_session_region_owner_transfer_item i
        WHERE i.transfer_id=NEW.transfer_id AND i.fence_dispatch_id IS NOT NULL
          AND i.fence_dispatch_incarnation IS DISTINCT FROM NEW.incarnation_digest
    ) THEN
        RAISE EXCEPTION 'Region transfer incarnation disagrees with retained fence dispatch' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_transfer_dispatch_incarnation
    BEFORE UPDATE OF incarnation_digest ON game_session_region_owner_transfer
    FOR EACH ROW WHEN (OLD.incarnation_digest IS DISTINCT FROM NEW.incarnation_digest)
    EXECUTE FUNCTION require_gs_region_transfer_dispatch_incarnation();

CREATE FUNCTION preserve_gs_region_fence_dispatch() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent game_session_region_owner_transfer%ROWTYPE;
BEGIN
    -- A first receipt follows this item's already recorded dispatch. Without one, only an
    -- earlier transfer's exact receipt for the same execution may be carried forward.
    IF NEW.fence_readback IS NOT NULL
       AND (TG_OP='INSERT' OR (OLD.fence_readback IS NULL AND OLD.fence_dispatch_id IS NULL))
       AND NOT EXISTS (SELECT 1 FROM game_session_region_owner_transfer_item i
           WHERE i.execution_digest=NEW.execution_digest AND i.transfer_id<>NEW.transfer_id
             AND i.fence_readback=NEW.fence_readback
             AND i.incarnation_digest=NEW.incarnation_digest
             AND i.before_payload_digest=NEW.before_payload_digest
             AND i.after_payload_digest=NEW.after_payload_digest) THEN
        RAISE EXCEPTION 'Region fence receipt requires a recorded dispatch or an earlier exact receipt' USING ERRCODE='23514';
    END IF;
    IF TG_OP='INSERT' THEN
        IF NEW.fence_dispatch_id IS NOT NULL THEN
            RAISE EXCEPTION 'Region fence dispatch requires a retained item' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF ROW(NEW.fence_dispatch_id,NEW.fence_dispatch_incarnation)
       IS NOT DISTINCT FROM ROW(OLD.fence_dispatch_id,OLD.fence_dispatch_incarnation) THEN
        RETURN NEW;
    END IF;
    IF OLD.fence_dispatch_id IS NOT NULL OR OLD.fence_readback IS NOT NULL
       OR NEW.fence_dispatch_id IS NULL OR NEW.fence_dispatch_incarnation IS NULL
       OR NEW.fence_readback IS NOT NULL
       OR current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Region fence dispatch custody is immutable' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT parent FROM game_session_region_owner_transfer
        WHERE transfer_id=NEW.transfer_id FOR UPDATE;
    IF parent.state <> 'FROZEN'
       OR EXISTS (SELECT 1 FROM game_session_region_owner_transfer_item i
           WHERE i.execution_digest=NEW.execution_digest AND i.fence_readback IS NOT NULL) THEN
        RAISE EXCEPTION 'Region fence dispatch requires an unfenced frozen original' USING ERRCODE='23514';
    END IF;
    IF parent.incarnation_digest IS NULL THEN
        UPDATE game_session_region_owner_transfer SET incarnation_digest=NEW.fence_dispatch_incarnation
        WHERE transfer_id=parent.transfer_id;
    ELSIF parent.incarnation_digest IS DISTINCT FROM NEW.fence_dispatch_incarnation THEN
        RAISE EXCEPTION 'Region transfer incarnation disagrees with retained fence dispatch' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_fence_dispatch_guard BEFORE INSERT OR UPDATE
    ON game_session_region_owner_transfer_item
    FOR EACH ROW EXECUTE FUNCTION preserve_gs_region_fence_dispatch();

CREATE FUNCTION require_gs_region_fence_dispatch_completion() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.state='FROZEN' AND NEW.state='COMPLETED'
       AND (current_setting('transaction_isolation') <> 'read committed'
            OR EXISTS (SELECT 1 FROM game_session_region_owner_transfer_item i
               WHERE i.transfer_id=NEW.transfer_id AND i.fence_dispatch_id IS NOT NULL
                 AND i.fence_readback IS NULL)) THEN
        RAISE EXCEPTION 'Region transfer requires settled fence dispatch custody' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_fence_dispatch_completion BEFORE UPDATE
    ON game_session_region_owner_transfer
    FOR EACH ROW EXECUTE FUNCTION require_gs_region_fence_dispatch_completion();

-- Completion and installation of the exact unpaused successor share one transaction.
CREATE FUNCTION require_gs_region_transfer_successor_installation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM game_session_region_runtime_status s
    WHERE s.tenant_id=NEW.tenant_id AND s.game_instance_id=NEW.game_instance_id
      AND s.region_id=NEW.region_id AND s.region_epoch=NEW.region_epoch
      AND s.owner_service='game-session-service' AND NOT s.paused
      AND s.owner_instance_id=NEW.new_owner_id AND s.executor_fence=NEW.new_owner_fence
      AND s.lease_token_correlation=NEW.new_lease_correlation
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Region transfer completion lacks its exact installed successor' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER gs_region_transfer_successor_installation
    AFTER UPDATE ON game_session_region_owner_transfer
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (OLD.state='FROZEN' AND NEW.state='COMPLETED')
    EXECUTE FUNCTION require_gs_region_transfer_successor_installation();

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_region_owner_transfer','game_session_region_owner_transfer','CONTROL','NOT_PAYLOAD','CONTROL_ONLY','OWNER_POLICY_RETAINED',
    'Normal-handoff dispatch freeze and exact successor custody are retained. Future exclusion is not an execution outcome or Account release authority.'),
    ('game_session_region_owner_transfer_item','game_session_region_owner_transfer_item','CONTROL','NOT_PAYLOAD','CONTROL_ONLY','OWNER_POLICY_RETAINED',
    'Exact original execution, current storage-bound denial and bounded verification remain retained. Never clone, discard from expiry, or infer non-execution from missing storage.');

INSERT INTO game_session_runtime_family_classification
    (family_id,relation_name,family_role,state_class,fresh_disposition,retention_disposition,owner_consequence)
VALUES ('game_session_region_transfer_history_budget','game_session_region_transfer_history_budget',
    'CONTROL','NOT_PAYLOAD','CONTROL_ONLY','OWNER_POLICY_RETAINED',
    'Retain the finite tenant transfer-parent and full execution-item history bounds across recovery.');

CREATE OR REPLACE FUNCTION gs_runtime_family_catalog_installers()
RETURNS TABLE (version TEXT, script TEXT)
LANGUAGE SQL IMMUTABLE SET search_path = pg_catalog AS $$
    VALUES
        ('1057','V1057__game_session_owner_runtime_family_catalog.sql'),
        ('1058','V1058__game_session_catalog_view_options.sql'),
        ('1059','V1059__private_lifecycle_preparation_after_catalog_allocation.sql'),
        ('1060','V1060__private_catalog_lifecycle_revisions.sql'),
        ('1061','V1061__private_fresh_runtime_identity_allocation.sql'),
        ('1062','V1062__private_preparation_source_protection.sql'),
        ('1063','V1063__original_new_tenant_capacity_execution.sql'),
        ('1065','V1065__original_new_capacity_owner_transfer_fencing.sql');
$$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes
    FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS epoch
        FROM game_session_runtime_family_catalog_epoch) next_epoch
) seal;

-- [jooq ignore stop]
