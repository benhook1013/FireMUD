\set ON_ERROR_STOP on
create extension pgcrypto;
\i /ct/gs2.sql
create unlogged table stat_done(n bigint);
create table a as select n, gen_random_uuid() a, gen_random_uuid() s, gen_random_uuid() u, gen_random_uuid() ns, (n-1)%:regions rg from generate_series(1,:actors) n;
create index on a(rg);
create table one as select gen_random_uuid() t, gen_random_uuid() i;
create table rr as select g rg, gen_random_uuid() r from generate_series(0,:regions-1) g;
insert into gs_command_region(tenant_id,game_instance_id,region_id,region_epoch,executor_fence,owner_count,tick_interval_ms,state) select t,i,r,1,'f',1,250,'ACTIVE' from one,rr;
create table junk as select gen_random_bytes(880) j;
-- C: small working table plus insert-only history in pieces by ID range
create table hist (like gs_region_command) partition by range (command_id);
alter table hist add primary key (tenant_id,game_instance_id,command_id);
alter table hist drop column normalized_request, drop column due_tick_id, drop column first_tick, drop column priority, drop column cost, drop column lane, drop column depends_on_place, drop column is_step, drop column group_key, drop column plan_ordinal, drop column plan_refusal, drop column source_kind;
create table bhist (like gs_command_batch) partition by range (batch_id);
alter table bhist add primary key (batch_id);
alter table bhist drop column world_manifest, drop column attempts, drop column last_attempt_at;
create function edge(t timestamptz) returns uuid language sql as $$ select (lpad(to_hex((extract(epoch from t)*1000)::bigint),12,'0')||'00000000000000000000')::uuid $$;
do $$ declare t timestamptz:=date_trunc('minute',now()); begin for k in 0..89 loop
 execute format('create table hist_%s partition of hist for values from (%L) to (%L)',k,edge(t+k*interval '10 s'),edge(t+(k+1)*interval '10 s'));
 execute format('create table bhist_%s partition of bhist for values from (%L) to (%L)',k,edge(t+k*interval '10 s'),edge(t+(k+1)*interval '10 s'));
end loop; end $$;
alter table gs_region_command set (autovacuum_vacuum_scale_factor=0.02, autovacuum_vacuum_threshold=2000, autovacuum_vacuum_insert_scale_factor=0.05);
alter table gs_command_batch set (autovacuum_vacuum_scale_factor=0.02, autovacuum_vacuum_threshold=500, toast.autovacuum_vacuum_scale_factor=0.02);
create procedure go(secs int, split bool, tps float) language plpgsql as $$
declare o one; rec record; b uuid; m bytea; k int:=(select coalesce(max(last_tick),-1)+1 from gs_command_region); n int; done bigint:=0; st timestamptz:=clock_timestamp(); t0 timestamptz; f float:=0; j bytea;
begin select * into o from one; select junk.j into j from junk;
 while clock_timestamp()<st+secs*interval '1 s' loop
  for rec in select * from rr loop
   insert into gs_region_command (tenant_id,game_instance_id,command_id,region_id,region_epoch,namespace_id,playable_state_scope,subject_id,actor_id,session_id,binding_generation,front_end_generation,session_sequence,content_fingerprint,normalized_request,command_revision,actor_order,priority,due_tick_id,source_kind,lane,cost,first_tick,depends_on_place,is_step,path_number,accepted_at,state)
    select o.t,o.i,uuidv7(),rec.r,1,a.ns,'SHARED',a.u,a.a,a.s,1,1,k+1,sha256('v1:NORTH'),'v1:NORTH',1,k+1,0,k,'command','ACTION',1,k,true,true,1,now(),'WAITING' from a where rg=rec.rg;
   get diagnostics n=row_count; commit;
   b:=uuidv7(); m:=substr(repeat(encode(j,'escape')::text,0)::bytea||gen_random_bytes(1000),1,least(1000,220*n));
   if n>4 then m:=(select string_agg(gen_random_bytes(880),''::bytea) from generate_series(1,n/4)); end if;
   insert into gs_command_batch(tenant_id,game_instance_id,region_id,region_epoch,tick_id,batch_id,executor_fence,owner_count,member_count,world_count,world_manifest,world_digest,sealed_at) values(o.t,o.i,rec.r,1,k,b,'f',1,n,n,m,sha256(m),now());
   update gs_region_command c set state='IN_BATCH',batch_id=b,ordinal=q.o,plan_cost=1,step_delay_ms=1000,plan_ordinal=0,effect_id=uuidv7() from (select command_id,row_number() over()-1 o from gs_region_command where tenant_id=o.t and game_instance_id=o.i and region_id=rec.r and region_epoch=1 and state='WAITING') q where c.command_id=q.command_id and c.tenant_id=o.t and c.game_instance_id=o.i;
   update gs_command_region set open_batch_id=b where region_id=rec.r; commit;
   if split then
    with d as (delete from gs_region_command where batch_id=b returning *)
    insert into hist (tenant_id,game_instance_id,command_id,region_id,region_epoch,namespace_id,subject_id,actor_id,session_id,front_end_generation,session_sequence,command_revision,actor_order,path_number,accepted_at,batch_id,step_delay_ms,effect_id,result_version,finished_at,ordinal,plan_cost,playable_state_scope,binding_generation,content_fingerprint,state)
     select tenant_id,game_instance_id,command_id,region_id,region_epoch,namespace_id,subject_id,actor_id,session_id,front_end_generation,session_sequence,command_revision,actor_order,path_number,accepted_at,batch_id,step_delay_ms,effect_id,5,now(),ordinal,plan_cost,playable_state_scope,binding_generation,content_fingerprint,'APPLIED' from d;
    update gs_command_region set open_batch_id=null,last_tick=k,last_batch_tick=k,world_work_tick=k where region_id=rec.r;
    with d as (delete from gs_command_batch where batch_id=b returning *) insert into bhist(tenant_id,game_instance_id,region_id,region_epoch,tick_id,batch_id,executor_fence,owner_count,member_count,world_count,world_digest,sealed_at,finished_at) select tenant_id,game_instance_id,region_id,region_epoch,tick_id,batch_id,executor_fence,owner_count,member_count,world_count,world_digest,sealed_at,now() from d;
   else
    update gs_region_command set state='APPLIED',result_version=5,finished_at=now(),normalized_request=null where batch_id=b;
    update gs_command_batch set finished_at=now(),world_manifest=null where batch_id=b;
    update gs_command_region set open_batch_id=null,last_tick=k,last_batch_tick=k,world_work_tick=k where region_id=rec.r;
    insert into gs_tick_notice values(o.t,o.i,rec.r,1,k);
   end if; commit;
   done:=done+n;
   if done/tps > extract(epoch from clock_timestamp()-st) then perform pg_sleep(done/tps-extract(epoch from clock_timestamp()-st)); end if;
  end loop; k:=k+1;
 end loop; insert into stat_done values(done); commit; raise notice 'done %, per s %',done,round(done/secs);
end $$;
create function live() returns table(what text,bytes bigint) language sql as $$
 select 'commands', pg_total_relation_size('gs_region_command') union all select 'batches', pg_total_relation_size('gs_command_batch') union all select 'notices',pg_total_relation_size('gs_tick_notice')
 union all select 'history', (select sum(pg_total_relation_size(inhrelid)) from pg_inherits where inhparent='hist'::regclass)
 union all select 'batch history', (select sum(pg_total_relation_size(inhrelid)) from pg_inherits where inhparent='bhist'::regclass) $$;
