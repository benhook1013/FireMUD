\i /ct/ws.sql
create table o as select gen_random_uuid() t, gen_random_uuid() i;
insert into world_move_region select t,i,gen_random_uuid(),1,'f',1,-1,null,null from o,generate_series(1,100);
create table rg as select region_id r,row_number() over() n from world_move_region;
create table b as select g, uuidv7(g*interval '2 ms') b, 1+(g%100) n, g/100 k from generate_series(0,(100000/:m)-1) g;
insert into world_move_batch select t,i,b,r,1,k,'f',1,now(),sha256(b::text::bytea),:m from b join rg using(n),o order by g;
insert into world_move_answer select t,i,b,q,uuidv7(g*interval '2 ms'),gen_random_uuid(),uuidv7(g*interval '2 ms'),'APPLIED',5,null from b,o,generate_series(0,:m-1) q order by g,q;
vacuum;
select :m moves_per_batch, relname, pg_relation_size(oid)/100000 heap, pg_indexes_size(oid)/100000 idx from pg_class where relname in('world_move_batch','world_move_answer');
