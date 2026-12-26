# regions actors split tps
docker exec ctbench psql -U postgres -qc "drop database if exists t with (force)" -c "create database t" -c "alter database t set enable_seqscan=off" -c "alter database t set enable_hashjoin=off" -c "alter database t set enable_mergejoin=off" 2>/dev/null
P="docker exec ctbench psql -U postgres -d t -Xqt"
$P -v regions=$1 -v actors=$2 -f /ct/setup.sql >/dev/null || exit 1
echo "=== regions=$1 actors=$2 split=$3 rate=$4 keep=60s"
$P -c "call go(6,$3,$4)" 2>/dev/null; $P -c 'vacuum analyze' -c 'truncate stat_done'
L0=$($P -c "select pg_current_wal_lsn()")
(for q in $(seq 1 $((SECS/2))); do echo "call go(2,$3,$4);"; done) > calls.sql; docker exec ctbench psql -U postgres -d t -Xqt -f /ct/calls.sql 2>/dev/null & W=$!
for i in $(seq 1 100); do kill -0 $W 2>/dev/null || break; sleep 1.9
 if [ $3 = true ]; then $P -c "do \$\$ declare r record; begin for r in select c.relname from pg_class c where relname ~ '^b?hist_[0-9]+\$' and to_timestamp(('x'||lpad(replace(split_part(split_part(pg_get_expr(relpartbound,oid),'TO (''',2),'''',1),'-','')::text,32,'0'))::bit(48)::bigint/1000.0) < now()-interval '60 s' loop execute 'drop table '||r.relname; end loop; end \$\$" 2>&1 | head -2
 else $P -c "delete from gs_tick_notice n using gs_command_batch b where n.region_id=b.region_id and n.tick_id=b.tick_id and b.batch_id<edge(now()-interval '60 s')" -c "delete from gs_region_command where tenant_id=(select t from one) and game_instance_id=(select i from one) and command_id<edge(now()-interval '61 s') and finished_at is not null" -c "delete from gs_command_batch b where batch_id<edge(now()-interval '61 s') and finished_at is not null and not exists(select 1 from gs_region_command c where c.batch_id=b.batch_id)" ; fi
 if [ $((i%15)) = 0 ]; then echo "t=$SECONDS $($P -c "select string_agg(what||' '||bytes/1000000||'MB',', ') , (select sum(c) from (select count(*) c from gs_region_command union all select count(*) from hist) x) from live()")"; fi
done; wait $W
$P -c "select 'bytes per kept command', round(sum(bytes)/(select sum(c) from (select count(*) c from gs_region_command union all select count(*) from hist) x)) from live()" -c "select 'wal per command',round(pg_wal_lsn_diff(pg_current_wal_lsn(),'$(echo $L0)')/(select sum(n) from stat_done))"
