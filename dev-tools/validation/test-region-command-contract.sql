-- From the repository root against an isolated PostgreSQL cluster as its admin, with awk on the client.
-- psql -X -v ON_ERROR_STOP=1 -f dev-tools/validation/test-region-command-contract.sql
-- All objects and examples are rolled back. Keep the owners' schemas separate.
BEGIN;
SET LOCAL lock_timeout = '500ms';
CREATE SCHEMA contract_session;
SET LOCAL search_path = contract_session;
CREATE TABLE existing_data AS SELECT 42 AS value;
-- Load the tables, indexes and retry guards. The fixture sets its own cutoff.
\set session_ddl `awk '/^INSERT INTO gs_command_cutoff/ {exit} {print}' services/game-session-service/src/main/resources/db/migration/V1094__region_commands.sql; awk '/^DO / && ++n==2 {exit} {print}' services/game-session-service/src/main/resources/db/migration/V1095__region_actions.sql`
SELECT replace(:'session_ddl', '${serviceSchema}', current_schema()) \gexec

-- Adjacent 15-minute pieces using the high 48 bits of UUIDv7.
CREATE TABLE history_first PARTITION OF gs_command_history
    FOR VALUES FROM ('019d22d0-7000-7000-8000-000000000000') TO ('019d22de-2ba0-7000-8000-000000000000');
CREATE TABLE history_next PARTITION OF gs_command_history
    FOR VALUES FROM ('019d22de-2ba0-7000-8000-000000000000') TO ('019d22eb-e740-7000-8000-000000000000');

DO $test$
DECLARE
    tenant UUID := gen_random_uuid();
    instance UUID := gen_random_uuid();
    region UUID := gen_random_uuid();
    actor UUID := gen_random_uuid();
    namespace UUID := gen_random_uuid();
    connection UUID := gen_random_uuid();
    subject UUID := gen_random_uuid();
    batch UUID := gen_random_uuid();
BEGIN
    INSERT INTO gs_command_cutoff (refuse_before) VALUES ('2026-01-02 00:00:00+00');
    IF (SELECT restore_pending FROM gs_command_cutoff) IS DISTINCT FROM FALSE THEN
        RAISE EXCEPTION 'fresh installation blocked by restore';
    END IF;
    BEGIN
        INSERT INTO gs_command_cutoff (refuse_before) VALUES (now());
        RAISE EXCEPTION 'two ID cutoffs';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    UPDATE gs_command_cutoff SET refuse_before = greatest(refuse_before, '2026-01-01 00:00:00+00');
    IF (SELECT refuse_before FROM gs_command_cutoff) <> '2026-01-02 00:00:00+00' THEN
        RAISE EXCEPTION 'regressed ID cutoff';
    END IF;
    IF (SELECT keep_for <> interval '2 hours' OR result_keep_for <> interval '2 hours'
        FROM gs_command_cutoff) THEN RAISE EXCEPTION 'unexpected retention'; END IF;
    INSERT INTO gs_command_region (tenant_id,game_instance_id,region_id,region_epoch,
        executor_fence,owner_server,lease_token_correlation,owner_count,tick_interval_ms,state)
    VALUES (tenant,instance,region,1,'opaque','worker',repeat('a',64),7,250,'ACTIVE');
    INSERT INTO gs_command_session (tenant_id,game_instance_id,namespace_id,actor_id,session_id,
        subject_id,binding_generation,connection_server,front_end_generation,capacity)
    VALUES (tenant,instance,namespace,actor,connection,subject,1,'holder',1,1);
    INSERT INTO gs_command_actor (tenant_id,game_instance_id,region_id,region_epoch,namespace_id,
        actor_id,last_served_tick,last_step_tick,next_step_tick)
    VALUES (tenant,instance,region,1,namespace,actor,10,10,14);
    BEGIN
        UPDATE gs_command_actor SET next_step_tick=10;
        RAISE EXCEPTION 'same-tick step allowed';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE gs_command_actor SET last_step_tick=NULL;
        RAISE EXCEPTION 'pace survived a partial reset';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE gs_command_actor SET last_served_tick=-1,last_step_tick=NULL,next_step_tick=NULL;
    IF NOT EXISTS (
        SELECT FROM pg_index WHERE indexrelid='gs_teardown_owed'::regclass
          AND indrelid='gs_command_session'::regclass
          AND pg_get_expr(indpred,indrelid) LIKE '%end_reason%'
          AND pg_get_indexdef(indexrelid) NOT LIKE '%places_used%'
    ) THEN
        RAISE EXCEPTION 'teardown index must cover ended sessions without indexing capacity use';
    END IF;
    BEGIN
        UPDATE gs_command_session SET end_reason = 'NOT_SERVED';
        RAISE EXCEPTION 'absence on this server cannot end a session';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE gs_command_session SET places_used = 2;
        RAISE EXCEPTION 'capacity exceeded';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    INSERT INTO gs_region_command (tenant_id,game_instance_id,command_id,region_id,region_epoch,
        namespace_id,playable_state_scope,subject_id,actor_id,session_id,binding_generation,connection_server,realm_id,
        front_end_generation,session_sequence,content_fingerprint,normalized_request,command_revision,
        actor_order,priority,due_tick_id,source_kind,lane,cost,first_tick,depends_on_place,is_step,path_number,
        accepted_at,state)
    VALUES (tenant,instance,'019d22d0-7001-7000-8000-000000000001',region,1,namespace,'SHARED',subject,actor,connection,1,'holder',namespace,
        1,1,sha256('v1:NORTH'),'v1:NORTH',1,1,10,0,'PLAYER','ACTION',1,14,true,true,1,now(),'WAITING');
    BEGIN
        UPDATE gs_region_command SET content_fingerprint='short';
        RAISE EXCEPTION 'short fingerprint';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE gs_region_command SET normalized_request=NULL;
        RAISE EXCEPTION 'lost waiting request';
    EXCEPTION WHEN not_null_violation THEN NULL;
    END;
    -- A higher-priority, already due HIT must not pass a paced NORTH.
    INSERT INTO gs_region_command (tenant_id,game_instance_id,command_id,region_id,region_epoch,
        namespace_id,playable_state_scope,subject_id,actor_id,session_id,binding_generation,connection_server,realm_id,
        front_end_generation,session_sequence,content_fingerprint,normalized_request,command_revision,
        actor_order,priority,due_tick_id,source_kind,lane,cost,first_tick,depends_on_place,is_step,path_number,
        accepted_at,state)
    VALUES (tenant,instance,'019d22de-2ba0-7000-8000-000000000000',region,1,namespace,'SHARED',subject,actor,connection,1,'holder',namespace,
        1,2,sha256('v1:HIT'),'v1:HIT',1,2,0,0,'PLAYER','ACTION',1,0,true,false,1,now(),'WAITING');
    IF (SELECT first_tick FROM gs_region_command WHERE state='WAITING' AND depends_on_place
        AND actor_id=actor AND namespace_id=namespace ORDER BY actor_order LIMIT 1) IS DISTINCT FROM 14 THEN
        RAISE EXCEPTION 'priority bypassed typed order';
    END IF;
    IF pg_get_indexdef('gs_waiting_heads'::regclass) NOT LIKE '%namespace_id, actor_id, actor_order)%' THEN
        RAISE EXCEPTION 'wrong order in waiting index';
    END IF;
    WITH dropped AS (DELETE FROM gs_region_command WHERE NOT is_step RETURNING *)
    INSERT INTO gs_command_history (tenant_id,game_instance_id,command_id,subject_id,actor_id,
        region_id,region_epoch,finished_at,content_fingerprint,state,reason)
    SELECT tenant_id,game_instance_id,command_id,subject_id,actor_id,region_id,region_epoch,
        now(),content_fingerprint,'NOT_APPLIED','CANCELLED' FROM dropped;
    UPDATE gs_region_command SET first_tick=0 WHERE is_step;
    INSERT INTO gs_command_batch (tenant_id,game_instance_id,region_id,region_epoch,tick_id,
        batch_id,executor_fence,owner_count,member_count,world_count,sealed_at)
    VALUES (tenant,instance,region,1,0,batch,'opaque',7,1,0,now());
    BEGIN
        INSERT INTO gs_command_batch (tenant_id,game_instance_id,region_id,region_epoch,tick_id,
            batch_id,executor_fence,owner_count,member_count,world_count,sealed_at)
        VALUES (tenant,instance,region,2,1,gen_random_uuid(),'other',8,1,0,now());
        RAISE EXCEPTION 'second open batch';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    UPDATE gs_region_command SET state='IN_BATCH',batch_id=batch,ordinal=0,
        plan_cost=1,step_delay_ms=0,plan_refusal='WALL' WHERE state='WAITING';
    UPDATE gs_command_region SET open_batch_id=batch;
    BEGIN
        UPDATE gs_command_region SET region_epoch=2;
        RAISE EXCEPTION 'changed epoch before finish';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;
    BEGIN
        UPDATE gs_region_command SET normalized_request=NULL WHERE state='IN_BATCH';
        RAISE EXCEPTION 'lost sealed request';
    EXCEPTION WHEN not_null_violation THEN NULL;
    END;
    BEGIN
        UPDATE gs_region_command SET state='APPLIED' WHERE state='IN_BATCH';
        RAISE EXCEPTION 'changed local refusal';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    -- The admission cutoff may overtake the ID before its batch finishes.
    UPDATE gs_command_cutoff SET refuse_before=uuid_extract_timestamp('019d22de-2ba0-7000-8000-000000000000');
    IF NOT EXISTS (SELECT FROM gs_region_command WHERE uuid_extract_timestamp(command_id) <
        (SELECT refuse_before FROM gs_command_cutoff)) THEN RAISE EXCEPTION 'missing working pin'; END IF;
    WITH finished AS (DELETE FROM gs_region_command WHERE state='IN_BATCH' RETURNING *)
    INSERT INTO gs_command_history (tenant_id,game_instance_id,command_id,subject_id,actor_id,
        region_id,region_epoch,tick_id,batch_id,ordinal,finished_at,content_fingerprint,state,reason)
    SELECT tenant_id,game_instance_id,command_id,subject_id,actor_id,region_id,region_epoch,0,
        batch_id,ordinal,now(),content_fingerprint,'REFUSED',plan_refusal FROM finished;
    UPDATE gs_command_batch SET finished_at=now();
    UPDATE gs_command_region SET last_finished_batch_id=open_batch_id,open_batch_id=NULL,last_tick=0,last_batch_tick=0;
    -- Stand-in for a serialized TickNoticePayload. A new binding cannot redirect it.
    INSERT INTO gs_tick_notice (notice_id,tenant_id,game_instance_id,region_id,region_epoch,
        tick_id,recipient_kind,recipient,payload)
    VALUES (uuidv7(),tenant,instance,region,1,0,'CONNECTION','holder','first'),
           (uuidv7(),tenant,instance,region,1,0,'CONNECTION','other','second'),
           (uuidv7(),tenant,instance,region,1,NULL,'SERVICE','service','replaced');
    UPDATE gs_command_session SET connection_server='successor',binding_generation=2;
    IF EXISTS (SELECT FROM gs_region_command) OR (SELECT count(*) FROM history_next)<>1
       OR NOT EXISTS (SELECT FROM history_first h CROSS JOIN gs_command_cutoff c
                      WHERE h.finished_at > now() - c.result_keep_for) THEN
        RAISE EXCEPTION 'lost recent result or wrong piece';
    END IF;
    BEGIN
        INSERT INTO gs_command_history SELECT * FROM history_first;
        RAISE EXCEPTION 'duplicate terminal result';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    DELETE FROM gs_command_batch WHERE finished_at IS NOT NULL;
    INSERT INTO gs_command_batch (tenant_id,game_instance_id,region_id,region_epoch,tick_id,
        batch_id,executor_fence,owner_count,member_count,world_count,world_manifest,world_digest,sealed_at)
    VALUES (tenant,instance,region,1,1,gen_random_uuid(),'opaque',7,1,1,'moves',sha256('moves'),now());
    BEGIN
        UPDATE gs_command_batch SET world_manifest=NULL WHERE tick_id=1;
        RAISE EXCEPTION 'lost open manifest';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE gs_command_batch SET world_manifest=NULL,finished_at=now() WHERE tick_id=1;
    BEGIN
        UPDATE gs_command_batch SET world_digest=NULL WHERE tick_id=1;
        RAISE EXCEPTION 'lost digest after finish';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    IF (SELECT reason FROM gs_command_history h JOIN gs_command_region r
        ON h.batch_id=r.last_finished_batch_id WHERE h.ordinal=0) IS DISTINCT FROM 'WALL'
       OR (SELECT count(*) FROM gs_tick_notice)<>3
       OR NOT EXISTS (SELECT FROM gs_tick_notice WHERE recipient_kind='CONNECTION' AND recipient='holder' AND payload='first') THEN
        RAISE EXCEPTION 'replacing header lost result or undelivered notice';
    END IF;
    BEGIN
        UPDATE gs_tick_notice SET payload='' WHERE recipient='holder';
        RAISE EXCEPTION 'empty notice';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE gs_command_session SET end_reason='LOGOUT';
    DELETE FROM gs_command_session WHERE session_id=connection AND binding_generation=1
        AND end_reason IS NOT NULL AND places_used=0;
    IF NOT EXISTS (SELECT FROM gs_command_session WHERE end_reason IS NOT NULL AND places_used=0) THEN
        RAISE EXCEPTION 'stale acknowledgement lost teardown';
    END IF;
    DELETE FROM gs_command_session WHERE session_id=connection AND binding_generation=2
        AND end_reason IS NOT NULL AND places_used=0;
    IF EXISTS (SELECT FROM gs_command_session) THEN RAISE EXCEPTION 'teardown still owed'; END IF;
    DELETE FROM gs_tick_notice WHERE recipient_kind='CONNECTION';
    IF NOT EXISTS (SELECT FROM gs_tick_notice WHERE recipient_kind='SERVICE' AND tick_id IS NULL) THEN
        RAISE EXCEPTION 'connection teardown removed service answer';
    END IF;

    -- A service row may have neither session nor path. No new intake is exercised.
    INSERT INTO gs_region_command (tenant_id,game_instance_id,command_id,region_id,region_epoch,
        namespace_id,playable_state_scope,actor_id,content_fingerprint,normalized_request,command_revision,
        actor_order,priority,due_tick_id,source_kind,lane,cost,first_tick,depends_on_place,is_step,
        accepted_at,state)
    VALUES (tenant,instance,'019d22de-2ba0-7000-8000-000000000001',region,1,
        namespace,'SHARED',actor,sha256('service'),'service',1,
        3,0,2,'SERVICE','EFFECT',1,2,false,false,now(),'WAITING');
    BEGIN
        UPDATE gs_region_command SET subject_id=subject;
        RAISE EXCEPTION 'service command with player fields';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE gs_region_command SET source_kind='PLAYER';
        RAISE EXCEPTION 'player command without original address';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    WITH finished AS (DELETE FROM gs_region_command RETURNING *)
    INSERT INTO gs_command_history (tenant_id,game_instance_id,command_id,subject_id,actor_id,
        region_id,region_epoch,tick_id,batch_id,ordinal,effect_id,finished_at,content_fingerprint,state)
    SELECT tenant_id,game_instance_id,command_id,subject_id,actor_id,region_id,region_epoch,2,
        gen_random_uuid(),0,uuidv7(),now(),content_fingerprint,'APPLIED' FROM finished;
    IF NOT EXISTS (SELECT FROM gs_command_history WHERE state='APPLIED'
        AND result_version IS NULL AND subject_id IS NULL) THEN
        RAISE EXCEPTION 'missing non-step outcome';
    END IF;
    IF (SELECT value FROM existing_data) IS DISTINCT FROM 42 THEN
        RAISE EXCEPTION 'changed existing data';
    END IF;
END;
$test$;

-- Two unprivileged roles. Only this disposable proof creates roles. The migration does not.
CREATE ROLE contract_game_session NOLOGIN;
CREATE ROLE firemud_command_operator NOLOGIN;
GRANT USAGE ON SCHEMA contract_session TO contract_game_session, firemud_command_operator;
GRANT SELECT, INSERT, UPDATE ON gs_command_batch, gs_command_region TO contract_game_session;
GRANT SELECT, UPDATE (retry_state) ON gs_command_batch TO firemud_command_operator;
GRANT SELECT, UPDATE (state) ON gs_command_region TO firemud_command_operator;

CREATE FUNCTION reject_retry(statement text, expected text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE statement;
    EXCEPTION WHEN OTHERS THEN
        IF SQLSTATE = expected THEN RETURN; END IF;
        RAISE;
    END;
    RAISE EXCEPTION 'Unexpectedly permitted %', statement;
END;
$$;

-- Participant checks in the stalled tick runbook, under the same row locks.
CREATE FUNCTION reviewed_batch(wc integer, wd text, ec integer, ed text) RETURNS uuid
LANGUAGE sql AS $$
    SELECT b.batch_id FROM gs_command_region r
    JOIN gs_command_batch b USING (tenant_id,game_instance_id,region_id,region_epoch)
    WHERE r.state='STALLED' AND r.open_batch_id=b.batch_id AND b.retry_state='EXHAUSTED'
      AND b.finished_at IS NULL AND (b.world_count>0 OR b.entity_count>0)
      AND b.world_count=wc AND b.entity_count=ec
      AND b.world_digest IS NOT DISTINCT FROM decode(nullif(wd,''),'hex')
      AND b.entity_digest IS NOT DISTINCT FROM decode(nullif(ed,''),'hex')
      AND b.tick_id=r.last_tick+1
    FOR UPDATE OF r,b
$$;

SET LOCAL ROLE contract_game_session;
DO $test$
BEGIN
    IF pg_has_role(current_user, 'firemud_command_operator', 'SET') THEN
        RAISE EXCEPTION 'Game Session can assume the manual operator role';
    END IF;
END;
$test$;
SELECT reject_retry($q$INSERT INTO gs_command_batch
    (tenant_id,game_instance_id,region_id,region_epoch,tick_id,batch_id,executor_fence,
     owner_count,member_count,world_count,world_manifest,world_digest,sealed_at,retry_state)
    SELECT tenant_id,game_instance_id,region_id,region_epoch,2,gen_random_uuid(),executor_fence,
           owner_count,1,1,'sealed',sha256('sealed'),now(),'MANUAL' FROM gs_command_region$q$, '23514');

UPDATE gs_command_batch SET batch_id=uuidv7(),tick_id=2,world_manifest='sealed',
    world_digest=sha256('sealed'),sealed_at=now(),finished_at=NULL,attempts=1,last_attempt_at=now();
UPDATE gs_command_region SET open_batch_id=(SELECT batch_id FROM gs_command_batch);
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state='EXHAUSTED'$q$, '23514');
UPDATE gs_command_batch SET attempts=17284;
UPDATE gs_command_batch SET retry_state='EXHAUSTED';
SET LOCAL ROLE firemud_command_operator;
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state='MANUAL'$q$, '23514');
SET LOCAL ROLE contract_game_session;
UPDATE gs_command_region SET state='STALLED';
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state='MANUAL'$q$, '42501');
SELECT reject_retry($q$UPDATE gs_command_region SET state='SETTLING'$q$, '42501');

SET LOCAL ROLE firemud_command_operator;
SELECT reject_retry($q$UPDATE gs_command_region SET state='SETTLING'$q$, '42501');
SELECT reject_retry($q$UPDATE gs_command_batch SET attempts=0$q$, '42501');
SELECT 1 FROM gs_command_region WHERE state='STALLED' FOR UPDATE;
UPDATE gs_command_batch SET retry_state='MANUAL' WHERE retry_state='EXHAUSTED';
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state='MANUAL'$q$, '23514');
UPDATE gs_command_region SET state='SETTLING';
SET LOCAL ROLE contract_game_session;
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state='SENT'$q$, '23514');
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state='SENT', attempts=attempts+1,
    world_manifest='changed', world_digest=sha256('changed')$q$, '23514');
UPDATE gs_command_batch SET retry_state='SENT',attempts=attempts+1 WHERE retry_state='MANUAL';
SELECT reject_retry($q$UPDATE gs_command_batch SET attempts=attempts+1$q$, '23514');
DO $test$
BEGIN
    IF NOT EXISTS (SELECT FROM gs_command_batch WHERE attempts=17285 AND retry_state='SENT'
                   AND sealed_at=now() AND last_attempt_at=now() AND world_manifest='sealed') THEN
        RAISE EXCEPTION 'Manual send must consume exactly one permit and preserve the batch';
    END IF;
END;
$test$;

-- No answer. A restart cannot repeat the send. Only another operator grant can.
UPDATE gs_command_batch SET retry_state='EXHAUSTED';
UPDATE gs_command_region SET state='STALLED';
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state='SENT',attempts=attempts+1$q$, '23514');
SET LOCAL ROLE firemud_command_operator;
UPDATE gs_command_batch SET retry_state='MANUAL';
UPDATE gs_command_region SET state='SETTLING';
SET LOCAL ROLE contract_game_session;
UPDATE gs_command_batch SET retry_state='SENT',attempts=attempts+1;
UPDATE gs_command_batch SET world_manifest=NULL,finished_at=now();
UPDATE gs_command_region SET open_batch_id=NULL,state='ACTIVE';

-- Review an item-only batch with no World digest, then a mixed batch.
UPDATE gs_command_batch SET batch_id=uuidv7(),tick_id=3,world_count=0,world_digest=NULL,
    entity_count=1,entity_manifest='items',entity_digest=sha256('items'),attempts=17284,
    retry_state=NULL,finished_at=NULL;
UPDATE gs_command_region SET last_tick=2,open_batch_id=(SELECT batch_id FROM gs_command_batch),state='STALLED';
UPDATE gs_command_batch SET retry_state='EXHAUSTED';
SET LOCAL ROLE firemud_command_operator;
DO $test$
DECLARE ed text := encode(sha256('items'),'hex');
BEGIN
    IF reviewed_batch(0,'',1,ed) IS DISTINCT FROM (SELECT open_batch_id FROM gs_command_region)
       OR reviewed_batch(0,ed,1,ed) IS NOT NULL OR reviewed_batch(0,'',1,'') IS NOT NULL
       OR reviewed_batch(0,'',2,ed) IS NOT NULL THEN
        RAISE EXCEPTION 'Wrong item-only recovery evidence';
    END IF;
END;
$test$;
UPDATE gs_command_batch SET retry_state='MANUAL';
UPDATE gs_command_region SET state='SETTLING';
SET LOCAL ROLE contract_game_session;
UPDATE gs_command_batch SET retry_state='SENT',attempts=attempts+1;
UPDATE gs_command_batch SET entity_manifest=NULL,finished_at=now();
UPDATE gs_command_region SET open_batch_id=NULL,state='ACTIVE',last_tick=3;

-- The next seal starts fresh. This time age alone exhausts the budget.
UPDATE gs_command_batch SET batch_id=uuidv7(),tick_id=4,member_count=2,world_count=1,
    world_manifest='next',entity_manifest='items',
    world_digest=sha256('next'),sealed_at=now()-interval '24 hours',attempts=3,
    last_attempt_at=now(),retry_state=NULL,finished_at=NULL;
UPDATE gs_command_region SET open_batch_id=(SELECT batch_id FROM gs_command_batch),state='STALLED';
UPDATE gs_command_batch SET retry_state='EXHAUSTED';
SET LOCAL ROLE firemud_command_operator;
DO $test$
DECLARE wd text := encode(sha256('next'),'hex'); ed text := encode(sha256('items'),'hex');
BEGIN
    IF reviewed_batch(1,wd,1,ed) IS DISTINCT FROM (SELECT open_batch_id FROM gs_command_region)
       OR reviewed_batch(1,wd,0,'') IS NOT NULL OR reviewed_batch(1,wd,1,wd) IS NOT NULL
       OR reviewed_batch(1,ed,1,ed) IS NOT NULL OR reviewed_batch(2,wd,1,ed) IS NOT NULL THEN
        RAISE EXCEPTION 'Wrong mixed recovery evidence';
    END IF;
END;
$test$;
UPDATE gs_command_batch SET retry_state='MANUAL';
UPDATE gs_command_region SET state='SETTLING';
SET LOCAL ROLE contract_game_session;
UPDATE gs_command_batch SET retry_state='SENT',attempts=attempts+1;
UPDATE gs_command_batch SET retry_state='CONFLICT';
UPDATE gs_command_region SET state='STALLED';
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state='EXHAUSTED'$q$, '23514');
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state=NULL$q$, '23514');
SET LOCAL ROLE firemud_command_operator;
SELECT reject_retry($q$UPDATE gs_command_batch SET retry_state='MANUAL'$q$, '23514');
SELECT reject_retry($q$UPDATE gs_command_region SET state='SETTLING'$q$, '42501');
RESET ROLE;

CREATE SCHEMA contract_world;
SET LOCAL search_path = contract_world;
CREATE TABLE existing_data AS SELECT 42 AS value;
-- Only the answer table belongs in this isolated schema. The index change and catalog need World.
\set world_ddl `awk '/^CREATE TABLE world_move_region /,/^[)];/' services/world-management-service/src/main/resources/db/migration/V1081__region_move_answers.sql`
SELECT :'world_ddl' \gexec

DO $test$
DECLARE
    tenant UUID := gen_random_uuid();
    instance UUID := gen_random_uuid();
    region UUID := gen_random_uuid();
    batch UUID := gen_random_uuid();
BEGIN
    INSERT INTO world_move_region (tenant_id,game_instance_id,region_id,region_epoch,executor_fence,owner_count)
        VALUES (tenant,instance,region,1,'opaque',7);
    BEGIN
        UPDATE world_move_region SET settled_batch_id=batch;
        RAISE EXCEPTION 'missing settlement answers';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    -- Stand-ins for the two serialized MoveBatchAnswers values. Java tests validate members.
    UPDATE world_move_region SET executor_fence='successor',owner_count=9,last_batch_tick=5,
        latest_batch_id=batch,latest_answers='five',settled_batch_id=batch,settled_answers='five';
    BEGIN
        UPDATE world_move_region SET latest_answers='changed';
        RAISE EXCEPTION 'inconsistent answers for one batch';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE world_move_region SET last_batch_tick=6,latest_batch_id=gen_random_uuid(),latest_answers='six';
    UPDATE world_move_region SET last_batch_tick=7,latest_batch_id=gen_random_uuid(),latest_answers='seven';
    IF NOT EXISTS (SELECT FROM world_move_region WHERE latest_answers='seven'
        AND settled_batch_id=batch AND settled_answers='five') THEN
        RAISE EXCEPTION 'lost replay after later applies';
    END IF;
    UPDATE world_move_region SET executor_fence='next',owner_count=10,settled_batch_id=NULL,settled_answers=NULL;
    IF NOT EXISTS (SELECT FROM world_move_region WHERE latest_answers='seven' AND last_batch_tick=7) THEN
        RAISE EXCEPTION 'empty settle lost latest answer';
    END IF;
    IF (SELECT value FROM existing_data) IS DISTINCT FROM 42 THEN
        RAISE EXCEPTION 'changed existing data';
    END IF;
END;
$test$;
ROLLBACK;
