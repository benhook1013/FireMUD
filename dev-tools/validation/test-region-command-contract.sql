-- Run with psql -X -v ON_ERROR_STOP=1 -f against an isolated PostgreSQL database.
-- All objects and examples are rolled back. Keep the owners' schemas separate.
BEGIN;
SET LOCAL lock_timeout = '500ms';
CREATE SCHEMA contract_session;
SET LOCAL search_path = contract_session;
CREATE TABLE existing_data AS SELECT 42 AS value;
\ir ../../services/game-session-service/src/contract/V1093__region_commands.sql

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
    BEGIN
        INSERT INTO gs_command_cutoff (refuse_before) VALUES (now());
        RAISE EXCEPTION 'two ID cutoffs';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    UPDATE gs_command_cutoff SET refuse_before = greatest(refuse_before, '2026-01-01 00:00:00+00');
    IF (SELECT refuse_before FROM gs_command_cutoff) <> '2026-01-02 00:00:00+00' THEN
        RAISE EXCEPTION 'regressed ID cutoff';
    END IF;
    INSERT INTO gs_command_region (tenant_id,game_instance_id,region_id,region_epoch,
        executor_fence,owner_count,tick_interval_ms,state)
    VALUES (tenant,instance,region,1,'opaque',7,250,'ACTIVE');
    INSERT INTO gs_command_session (tenant_id,game_instance_id,namespace_id,actor_id,session_id,
        subject_id,binding_generation,connection_server,front_end_generation,capacity)
    VALUES (tenant,instance,namespace,actor,connection,subject,1,'holder',1,1);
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
        namespace_id,playable_state_scope,subject_id,actor_id,session_id,binding_generation,
        front_end_generation,session_sequence,content_fingerprint,normalized_request,command_revision,
        actor_order,priority,due_tick_id,source_kind,lane,cost,first_tick,depends_on_place,is_step,path_number,
        accepted_at,state)
    VALUES (tenant,instance,uuidv7(),region,1,namespace,'SHARED',subject,actor,connection,1,
        1,1,sha256('v1:NORTH'),'v1:NORTH',1,1,10,0,'command','ACTION',1,14,true,true,1,now(),'WAITING');
    BEGIN
        UPDATE gs_region_command SET content_fingerprint='short';
        RAISE EXCEPTION 'short fingerprint';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE gs_region_command SET normalized_request=NULL;
        RAISE EXCEPTION 'lost waiting request';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    -- A higher-priority, already due HIT must not pass a paced NORTH.
    INSERT INTO gs_region_command (tenant_id,game_instance_id,command_id,region_id,region_epoch,
        namespace_id,playable_state_scope,subject_id,actor_id,session_id,binding_generation,
        front_end_generation,session_sequence,content_fingerprint,normalized_request,command_revision,
        actor_order,priority,due_tick_id,source_kind,lane,cost,first_tick,depends_on_place,is_step,path_number,
        accepted_at,state)
    VALUES (tenant,instance,uuidv7(),region,1,namespace,'SHARED',subject,actor,connection,1,
        1,2,sha256('v1:HIT'),'v1:HIT',1,2,0,0,'command','ACTION',1,0,true,false,1,now(),'WAITING');
    IF (SELECT first_tick FROM gs_region_command WHERE state='WAITING' AND depends_on_place
        AND actor_id=actor AND namespace_id=namespace ORDER BY actor_order LIMIT 1) IS DISTINCT FROM 14 THEN
        RAISE EXCEPTION 'priority bypassed typed order';
    END IF;
    IF pg_get_indexdef('gs_waiting_heads'::regclass) NOT LIKE '%namespace_id, actor_id, actor_order)%' THEN
        RAISE EXCEPTION 'wrong order in waiting index';
    END IF;
    UPDATE gs_region_command SET state='NOT_APPLIED',reason='CANCELLED',finished_at=now() WHERE NOT is_step;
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
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE gs_region_command SET state='APPLIED',result_version=1,finished_at=now() WHERE state='IN_BATCH';
        RAISE EXCEPTION 'changed local refusal';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE gs_region_command SET state='REFUSED',reason='WALL',finished_at=now(),normalized_request=NULL
        WHERE state='IN_BATCH';
    UPDATE gs_command_batch SET finished_at=now();
    UPDATE gs_command_region SET open_batch_id=NULL,last_tick=0,last_batch_tick=0;
    INSERT INTO gs_tick_notice VALUES (tenant,instance,region,1,0);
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
    IF (SELECT value FROM existing_data) IS DISTINCT FROM 42 THEN
        RAISE EXCEPTION 'changed existing data';
    END IF;
END;
$test$;

CREATE SCHEMA contract_world;
SET LOCAL search_path = contract_world;
CREATE TABLE existing_data AS SELECT 42 AS value;
\ir ../../services/world-management-service/src/contract/V1081__region_move_answers.sql

DO $test$
DECLARE
    tenant UUID := gen_random_uuid();
    instance UUID := gen_random_uuid();
    region UUID := gen_random_uuid();
    batch UUID := gen_random_uuid();
BEGIN
    INSERT INTO world_move_region VALUES (tenant,instance,region,1,'opaque',7,-1,NULL,NULL);
    INSERT INTO world_move_batch VALUES (tenant,instance,batch,region,1,0,'opaque',7,now(),sha256('batch'),3);
    INSERT INTO world_move_answer VALUES
        (tenant,instance,batch,0,uuidv7(),gen_random_uuid(),uuidv7(),'APPLIED',1,NULL),
        (tenant,instance,batch,1,uuidv7(),gen_random_uuid(),uuidv7(),'REFUSED',NULL,'WALL'),
        (tenant,instance,batch,3,uuidv7(),gen_random_uuid(),uuidv7(),'NEVER',NULL,NULL);
    BEGIN
        INSERT INTO world_move_answer VALUES
            (tenant,instance,batch,1,uuidv7(),gen_random_uuid(),uuidv7(),'NEVER',NULL,NULL);
        RAISE EXCEPTION 'duplicate ordinal';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    BEGIN
        UPDATE world_move_answer SET new_version=2 WHERE result='NEVER';
        RAISE EXCEPTION 'version on NEVER';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE world_move_region SET settled_batch_id=batch;
        RAISE EXCEPTION 'settlement missing digest';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE world_move_region SET settled_batch_id=batch,settled_digest=sha256('batch'),
        executor_fence='successor',owner_count=9,last_batch_tick=0;
    BEGIN
        UPDATE world_move_region SET region_epoch=2;
        RAISE EXCEPTION 'pinned settlement crossed epoch';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;
    BEGIN
        DELETE FROM world_move_answer;
        DELETE FROM world_move_batch;
        RAISE EXCEPTION 'deleted the current settlement';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;
    IF (SELECT count(*) FROM world_move_answer) <> 3 THEN
        RAISE EXCEPTION 'lost settlement answers';
    END IF;
    IF (SELECT value FROM existing_data) IS DISTINCT FROM 42 THEN
        RAISE EXCEPTION 'changed existing data';
    END IF;
END;
$test$;
ROLLBACK;
