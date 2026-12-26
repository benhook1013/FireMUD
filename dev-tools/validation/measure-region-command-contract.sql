-- Use a disposable database. Each phase commits. First build :common-platform-core:testFixturesClasses.
-- From an empty scratch directory with the main classes, test fixtures and protobuf-java on the classpath:
--   java net.firedevops.firemud.common.command.RegionCommandStorageSample
--   psql -X -f /path/to/measure-region-command-contract.sql
\set ON_ERROR_STOP on
CREATE SCHEMA measure_session;
SET search_path = measure_session;
\ir ../../services/game-session-service/src/contract/V1093__region_commands.sql

SELECT version();
SELECT name, setting, unit, source FROM pg_settings
WHERE name IN ('block_size','shared_buffers','default_toast_compression','autovacuum','fsync','synchronous_commit');

CREATE TEMP TABLE headers (k integer PRIMARY KEY, batch uuid, tenant uuid, instance uuid, region uuid,
    manifest_hex text, digest_hex text);
CREATE TEMP TABLE moves (k integer, ord integer, actor_order bigint, command uuid, effect uuid,
    namespace uuid, subject uuid, actor uuid, session uuid, PRIMARY KEY (k,ord));
\copy headers FROM 'batches.csv' CSV
\copy moves FROM 'moves.csv' CSV
ANALYZE headers;
ANALYZE moves;
SELECT count(*) AS batches, min(length(manifest_hex)/2) AS min_bytes,
       max(length(manifest_hex)/2) AS max_bytes FROM headers;

INSERT INTO gs_command_cutoff (refuse_before) VALUES (now() - interval '24 hours');
INSERT INTO gs_command_region (tenant_id,game_instance_id,region_id,region_epoch,
    executor_fence,owner_count,tick_interval_ms,state)
SELECT tenant,instance,region,1,'z',7,250,'ACTIVE' FROM headers WHERE k=0;

SELECT pg_current_wal_lsn() AS start_lsn \gset
DO $load$
DECLARE
    h headers%ROWTYPE;
BEGIN
    FOR tick IN 0..799 LOOP
        SELECT * INTO STRICT h FROM headers WHERE k=tick;
        INSERT INTO gs_region_command (tenant_id,game_instance_id,command_id,region_id,region_epoch,
            namespace_id,playable_state_scope,subject_id,actor_id,session_id,binding_generation,
            front_end_generation,session_sequence,content_fingerprint,normalized_request,command_revision,
            actor_order,priority,due_tick_id,source_kind,lane,cost,first_tick,depends_on_place,is_step,
            path_number,accepted_at,state)
        SELECT h.tenant,h.instance,command,h.region,1,namespace,'SHARED',subject,actor,session,1,
               1,actor_order,sha256('v1:NORTH'),'v1:NORTH',1,actor_order,0,tick,'command','ACTION',1,tick,
               true,true,1,now(),'WAITING'
        FROM moves WHERE k=tick;
        COMMIT;

        INSERT INTO gs_command_batch (tenant_id,game_instance_id,region_id,region_epoch,tick_id,
            batch_id,executor_fence,owner_count,member_count,world_count,world_manifest,world_digest,sealed_at)
        VALUES (h.tenant,h.instance,h.region,1,tick,h.batch,'z',7,125,125,
                decode(h.manifest_hex,'hex'),decode(h.digest_hex,'hex'),now());
        UPDATE gs_region_command c SET state='IN_BATCH',batch_id=h.batch,ordinal=m.ord,
            plan_cost=1,step_delay_ms=1000,plan_ordinal=0,effect_id=m.effect
        FROM moves m WHERE m.k=tick AND c.tenant_id=h.tenant AND c.game_instance_id=h.instance
          AND c.command_id=m.command AND c.state='WAITING';
        UPDATE gs_command_region SET open_batch_id=h.batch;
        COMMIT;

        UPDATE gs_region_command SET state='APPLIED',result_version=actor_order,
            normalized_request=NULL,finished_at=now() WHERE batch_id=h.batch;
        UPDATE gs_command_batch SET finished_at=now(),world_manifest=NULL WHERE batch_id=h.batch;
        UPDATE gs_command_region SET open_batch_id=NULL,last_tick=tick,last_batch_tick=tick,world_work_tick=tick;
        INSERT INTO gs_tick_notice VALUES (h.tenant,h.instance,h.region,1,tick);
        COMMIT;
    END LOOP;
    IF (SELECT count(*) FROM gs_region_command WHERE state='APPLIED' AND normalized_request IS NULL) <> 100000
       OR (SELECT count(*) FROM gs_command_batch WHERE world_manifest IS NULL AND world_digest IS NOT NULL) <> 800
       OR (SELECT count(*) FROM gs_tick_notice) <> 800 THEN
        RAISE EXCEPTION 'incomplete load';
    END IF;
END;
$load$;

-- Commands, batches and notices, including their indexes and TOAST. WAL is separate.
SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), :'start_lsn')/100000 AS wal_bytes_per_move;
CREATE VIEW footprint AS
    SELECT relname, pg_relation_size(oid)/100000.0 AS heap, pg_indexes_size(oid)/100000.0 AS indexes,
           pg_total_relation_size(oid)/100000.0 AS total
    FROM pg_class WHERE relnamespace='measure_session'::regnamespace
      AND relname IN ('gs_region_command','gs_command_batch','gs_tick_notice');
TABLE footprint;
SELECT sum(total) AS allocated_bytes_per_move FROM footprint;
VACUUM gs_region_command, gs_command_batch, gs_tick_notice;
TABLE footprint;
SELECT sum(total) AS vacuum_bytes_per_move FROM footprint;
VACUUM FULL gs_region_command, gs_command_batch, gs_tick_notice;
TABLE footprint;
SELECT sum(total) AS compacted_bytes_per_move FROM footprint;
SELECT indexrelid::regclass, pg_relation_size(indexrelid)/100000.0 AS bytes_per_move
FROM pg_index WHERE indrelid='gs_region_command'::regclass;
RESET search_path;
DROP SCHEMA measure_session CASCADE;
