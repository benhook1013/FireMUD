-- Disposable PostgreSQL 19 only. Build :common-platform-core:testFixturesClasses.
-- With main classes, fixtures and protobuf-java on the classpath, run each case
-- in a separate empty cluster so WAL measurements cannot overlap. Use 1 or 100 regions.
-- From the repository root with awk on the client.
-- java net.firedevops.firemud.common.command.RegionCommandStorageSample 100 7200 |
--   psql -X -q -v ON_ERROR_STOP=1 -f dev-tools/validation/measure-region-command-contract.sql -f -
-- 125 commands every 250 ms for three 10-minute windows. Scale 15-minute
-- pieces to 75 seconds to preserve eight pieces per retention window.
\set ON_ERROR_STOP on
CREATE SCHEMA measure_session;
SET search_path = measure_session;
-- Load the tables, indexes and retry guards. The fixture sets its own cutoff.
\set session_ddl `awk '/^INSERT INTO gs_command_cutoff/ {exit} {print}' services/game-session-service/src/main/resources/db/migration/V1094__region_commands.sql; awk '/^DO / && ++n==2 {exit} {print}' services/game-session-service/src/main/resources/db/migration/V1095__region_actions.sql`
SELECT replace(:'session_ddl', '${serviceSchema}', current_schema()) \gexec
SELECT version();
SELECT name, setting, unit FROM pg_settings
WHERE name IN ('block_size','shared_buffers','default_toast_compression','autovacuum','fsync','synchronous_commit');

CREATE TEMP TABLE headers (batch uuid PRIMARY KEY, tenant uuid, instance uuid, region uuid,
    members integer, manifest_hex text, digest_hex text, notice_hex text);
CREATE TEMP TABLE moves (batch uuid, ord integer, actor_order bigint, command uuid, effect uuid,
    namespace uuid, subject uuid, actor uuid, session uuid);
CREATE TEMP TABLE run_info (origin_ms bigint, ticks integer, began timestamptz, start_lsn pg_lsn);

CREATE FUNCTION boundary(ms bigint) RETURNS uuid LANGUAGE sql IMMUTABLE AS $$
    SELECT (lpad(to_hex(ms),12,'0') || '70008000000000000000')::uuid
$$;
CREATE PROCEDURE prepare_run(origin_ms bigint, ticks integer) LANGUAGE plpgsql AS $$
BEGIN
    FOR piece IN 0..(ticks-1)/300 LOOP
        EXECUTE format('CREATE TABLE history_%s PARTITION OF gs_command_history FOR VALUES FROM (%L) TO (%L)',
            piece, boundary(origin_ms + piece*75000), boundary(origin_ms + (piece+1)*75000));
    END LOOP;
    INSERT INTO gs_command_cutoff (refuse_before,keep_for,result_keep_for)
    VALUES (clock_timestamp() - interval '10 minutes',interval '10 minutes',interval '10 minutes');
    INSERT INTO run_info VALUES (origin_ms,ticks,clock_timestamp(),pg_current_wal_lsn());
END $$;

CREATE PROCEDURE run_tick(k integer) LANGUAGE plpgsql AS $$
DECLARE
    run run_info%ROWTYPE;
    expired integer;
    high_id uuid;
    kept bigint;
    history_bytes bigint;
    working_bytes bigint;
BEGIN
    SELECT * INTO STRICT run FROM run_info;
    IF k=0 THEN
        INSERT INTO gs_command_region (tenant_id,game_instance_id,region_id,region_epoch,
            executor_fence,owner_server,lease_token_correlation,owner_count,tick_interval_ms,state)
        SELECT tenant,instance,region,1,'z','worker',repeat('a',64),7,250,'ACTIVE' FROM headers;
    END IF;
    IF k<4 THEN
        INSERT INTO gs_command_session (tenant_id,game_instance_id,namespace_id,actor_id,
            session_id,subject_id,binding_generation,connection_server,front_end_generation,capacity)
        SELECT tenant,instance,namespace,actor,session,subject,1,'holder',1,1 FROM moves JOIN headers USING (batch);
        INSERT INTO gs_command_actor (tenant_id,game_instance_id,region_id,region_epoch,
            namespace_id,actor_id,open_binding_generation)
        SELECT tenant,instance,region,1,namespace,actor,1 FROM moves JOIN headers USING (batch);
    END IF;
    PERFORM 1 FROM gs_command_region FOR KEY SHARE;
    UPDATE gs_command_session s SET places_used=1 FROM moves WHERE s.actor_id=moves.actor;
    UPDATE gs_command_actor a SET last_actor_order=m.actor_order,last_settled_sequence=m.actor_order
        FROM moves m WHERE a.actor_id=m.actor;
    PERFORM 1 FROM gs_command_cutoff FOR SHARE;
    INSERT INTO gs_region_command (tenant_id,game_instance_id,command_id,region_id,region_epoch,
        namespace_id,playable_state_scope,subject_id,actor_id,session_id,binding_generation,connection_server,realm_id,
        front_end_generation,session_sequence,content_fingerprint,normalized_request,command_revision,
        actor_order,priority,due_tick_id,source_kind,lane,cost,first_tick,depends_on_place,is_step,
        path_number,accepted_at,state)
    SELECT tenant,instance,command,region,1,namespace,'SHARED',subject,actor,session,1,'holder','92b04eab-9c2a-4043-8b9b-07851e651fc4',
           1,actor_order,sha256('v1:NORTH'),'v1:NORTH',1,actor_order,0,k,'PLAYER','ACTION',1,k,
           true,true,1,now(),'WAITING'
    FROM moves JOIN headers USING (batch);
    COMMIT;

    PERFORM 1 FROM gs_command_region FOR NO KEY UPDATE;
    DELETE FROM gs_command_batch WHERE finished_at IS NOT NULL;
    INSERT INTO gs_command_batch (tenant_id,game_instance_id,region_id,region_epoch,tick_id,
        batch_id,executor_fence,owner_count,member_count,world_count,world_manifest,world_digest,sealed_at)
    SELECT tenant,instance,region,1,k,batch,'z',7,members,members,
           decode(manifest_hex,'hex'),decode(digest_hex,'hex'),now() FROM headers;
    UPDATE gs_region_command c SET state='IN_BATCH',batch_id=m.batch,ordinal=m.ord,
        plan_cost=1,step_delay_ms=1000,plan_ordinal=0,effect_id=m.effect
    FROM moves m WHERE c.command_id=m.command AND c.state='WAITING';
    UPDATE gs_command_region r SET open_batch_id=h.batch FROM headers h WHERE r.region_id=h.region;
    COMMIT;

    PERFORM 1 FROM gs_command_region FOR NO KEY UPDATE;
    WITH finished AS (DELETE FROM gs_region_command WHERE state='IN_BATCH' RETURNING *)
    INSERT INTO gs_command_history (tenant_id,game_instance_id,command_id,subject_id,actor_id,
        region_id,region_epoch,tick_id,batch_id,effect_id,result_version,finished_at,ordinal,
        content_fingerprint,state)
    SELECT tenant_id,game_instance_id,command_id,subject_id,actor_id,region_id,region_epoch,k,
           batch_id,effect_id,actor_order,now(),ordinal,content_fingerprint,'APPLIED' FROM finished;
    GET DIAGNOSTICS kept = ROW_COUNT;
    IF kept <> 125 THEN RAISE EXCEPTION 'incomplete tick %', k; END IF;
    UPDATE gs_command_batch SET finished_at=now(),world_manifest=NULL;
    UPDATE gs_command_region SET last_finished_batch_id=open_batch_id,open_batch_id=NULL,
        last_tick=k,last_batch_tick=k,world_work_tick=k;
    UPDATE gs_command_session s SET places_used=0 FROM moves WHERE s.actor_id=moves.actor;
    UPDATE gs_command_actor a SET last_served_tick=k,last_step_tick=k,next_step_tick=k+4
        FROM moves WHERE a.actor_id=moves.actor;
    INSERT INTO gs_tick_notice (notice_id,tenant_id,game_instance_id,region_id,region_epoch,
        tick_id,recipient_kind,recipient,payload)
    SELECT uuidv7(),tenant,instance,region,1,k,'CONNECTION','holder',decode(notice_hex,'hex') FROM headers;
    COMMIT;
    DELETE FROM gs_tick_notice WHERE tick_id=k;
    -- Discard temporary generator input. No manual vacuum or table rewrites on measured tables.
    IF (k+1)%120=0 THEN
        TRUNCATE moves,headers;
    ELSE
        DELETE FROM moves;
        DELETE FROM headers;
    END IF;
    COMMIT;
    PERFORM pg_sleep_until(run.began + (k+1)*interval '250 milliseconds');
    COMMIT;

    IF (k+1)%300=0 OR k+1=run.ticks THEN
        UPDATE gs_command_cutoff SET refuse_before=greatest(refuse_before,clock_timestamp()-keep_for)
        WHERE singleton AND NOT restore_pending;
        COMMIT;
        -- No external recovery or hold readers exist in this disposable run.
        FOR expired IN 0..((k+1)/300-9) LOOP
            CONTINUE WHEN to_regclass('history_'||expired) IS NULL;
            high_id := boundary(run.origin_ms+(expired+1)*75000);
            IF (SELECT refuse_before FROM gs_command_cutoff WHERE singleton AND NOT restore_pending FOR UPDATE)
               >=to_timestamp((run.origin_ms+(expired+1)*75000)/1000.0)
               AND NOT EXISTS (SELECT FROM gs_region_command WHERE command_id<high_id)
               AND NOT EXISTS (SELECT FROM gs_command_history h CROSS JOIN gs_command_cutoff c
                   WHERE h.command_id<high_id AND h.finished_at>transaction_timestamp()-c.result_keep_for) THEN
                SET LOCAL lock_timeout = '500ms';
                EXECUTE format('DROP TABLE history_%s',expired);
                COMMIT;
            END IF;
        END LOOP;
        SELECT count(*) INTO kept FROM gs_command_history;
        SELECT sum(pg_total_relation_size(oid)) FILTER (WHERE relispartition),
               sum(pg_total_relation_size(oid)) FILTER (WHERE NOT relispartition)
        INTO history_bytes,working_bytes FROM pg_class
        WHERE relnamespace='measure_session'::regnamespace AND relkind='r';
        RAISE NOTICE 'ticks=% seconds=% kept=% history=% working=% bytes/kept=% history/kept=% WAL/input=%',
            k+1,round(extract(epoch FROM clock_timestamp()-run.began),2),kept,history_bytes,working_bytes,
            round((history_bytes+working_bytes)::numeric/kept,2),round(history_bytes::numeric/kept,2),
            round(pg_wal_lsn_diff(pg_current_wal_lsn(),run.start_lsn)/((k+1)*125),2);
    END IF;
END $$;
