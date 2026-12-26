\set ON_ERROR_STOP on
create extension if not exists pgcrypto;
\i /ct/gs.sql
insert into gs_command_cutoff(refuse_before) values (now()-interval '1 day');
create temp table r as select gen_random_uuid() t, gen_random_uuid() i, gen_random_uuid() r;
insert into gs_command_region(tenant_id,game_instance_id,region_id,region_epoch,executor_fence,owner_count,tick_interval_ms,state) select t,i,r,1,'f',1,250,'ACTIVE' from r;
create temp table a as select row_number() over () n, gen_random_uuid() a, gen_random_uuid() s, gen_random_uuid() u, gen_random_uuid() ns from generate_series(1,500);
create procedure go(ticks int, slim bool) language plpgsql as $$
declare b uuid; m bytea; t0 timestamptz; a1 float:=0; a2 float:=0; a3 float:=0;
begin
 for k in 1..ticks loop
  t0:=clock_timestamp();
  insert into gs_region_command (tenant_id,game_instance_id,command_id,region_id,region_epoch,namespace_id,playable_state_scope,subject_id,actor_id,session_id,binding_generation,front_end_generation,session_sequence,content_fingerprint,normalized_request,command_revision,actor_order,priority,due_tick_id,source_kind,lane,cost,first_tick,depends_on_place,is_step,path_number,accepted_at,state)
  select r.t,r.i,uuidv7(),r.r,1,a.ns,'SHARED',a.u,a.a,a.s,1,1,k,'sha256:'||repeat('a',64),'north',1,k,0,k,'command','ACTION',1,k,true,true,1,now(),'WAITING' from r,a where n<=125;
  a1:=a1+extract(epoch from clock_timestamp()-t0); commit;
  t0:=clock_timestamp(); b:=uuidv7(); m:=(select string_agg(gen_random_bytes(520),''::bytea) from generate_series(1,125));
  if slim then m:=substr(m,1,125*180); end if;
  insert into gs_command_batch(tenant_id,game_instance_id,region_id,region_epoch,tick_id,batch_id,executor_fence,owner_count,member_count,world_count,world_manifest,world_digest,sealed_at) select t,i,r,1,k,b,'f',1,125,125,m,sha256(m),now() from r;
  update gs_region_command c set state='IN_BATCH',batch_id=b,ordinal=q.o,plan_cost=1,step_delay_ms=1000,plan_ordinal=0,effect_id=uuidv7(),manifest_version=1,serializer='firemud/move-member/be-v1',manifest_bytes=q.mb,request_digest=sha256(q.mb)
   from (select command_id,row_number() over()-1 o, substr(m,(1+(row_number() over()-1)*(case when slim then 1 else 520 end))::int,case when slim then 1 else 520 end) mb from gs_region_command where state='WAITING') q where c.command_id=q.command_id;
  update gs_command_region set open_batch_id=b;
  a2:=a2+extract(epoch from clock_timestamp()-t0); commit;
  t0:=clock_timestamp();
  update gs_region_command set state='APPLIED',result_version=5,finished_at=now() where batch_id=b;
  update gs_command_batch set finished_at=now() where batch_id=b;
  update gs_command_region set open_batch_id=null,last_tick=k,last_batch_tick=k,world_work_tick=k;
  insert into gs_tick_notice select t,i,r,1,k from r;
  a3:=a3+extract(epoch from clock_timestamp()-t0); commit;
 end loop;
 raise notice 'ms per tick of 125: intake % seal % finish %',round((a1*1000/ticks)::numeric,1),round((a2*1000/ticks)::numeric,1),round((a3*1000/ticks)::numeric,1);
end $$;
select pg_current_wal_lsn() l \gset
call go(:ticks,:slim);
select pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(),:'l')) wal, pg_wal_lsn_diff(pg_current_wal_lsn(),:'l')/(:ticks*125) wal_per_cmd;
vacuum full gs_region_command; vacuum full gs_command_batch;
select relname, pg_relation_size(oid)/(:ticks*125.0) heap, pg_indexes_size(oid)/(:ticks*125.0) idx, pg_total_relation_size(oid)/(:ticks*125.0) total from pg_class where relname in ('gs_region_command','gs_command_batch');
