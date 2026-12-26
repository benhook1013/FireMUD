NR=int(__import__('os').environ.get('NR','10')); HOT=__import__('os').environ.get('HOT'); LIM=int(__import__('os').environ.get('LIM','200')); HOLD=__import__('os').environ.get('HOLD')
def rg(a): return 0 if HOT and a%5 else a%NR
import psycopg,time,sys,random,uuid,json,multiprocessing as mp,queue,collections,os
H='host=172.17.0.2 user=postgres dbname='
SCH='''
create table region(id int primary key, world int, epoch bigint default 1, fence uuid default gen_random_uuid(), owner_count bigint default 1, last_tick bigint default 0, last_work bigint default 0, status smallint default 0) with (fillfactor=20);
insert into region(id,world) select g,g/10 from generate_series(0,99) g;
create table session(binding uuid primary key, actor int, gen int, ended boolean default false, waiting int default 0, next bigint default 0) with (fillfactor=70);
create table cmd(tenant int, instance int, id uuid, seq bigint generated always as identity, region int, actor int, binding uuid, prio smallint default 0, first_tick bigint default 0, place boolean default true, state smallint default 0, fp text, payload text, result smallint, reason text, due float8, primary key(tenant,instance,id));
create index cmd_wait on cmd(region,actor,seq) where state=0;
create index cmd_seq on cmd(seq);
create table batch(id uuid primary key, region int, tick bigint, fence uuid, owner_count bigint, digest text, state smallint default 0, unique(region,tick));
create unique index batch_open on batch(region) where state=0;
create table member(batch uuid, pos int, cmd uuid, effect uuid unique, actor int, src int, ver bigint, dst int, digest text, result smallint, newver bigint, primary key(batch,pos));
create table sched(region int, actor int, last bigint, primary key(region,actor)) with (fillfactor=70);
create table timer(id bigint generated always as identity primary key, region int, due_tick bigint, state smallint default 0);
create index timer_due on timer(region,due_tick) where state=0;
create table outbox(region int, tick bigint, primary key(region,tick));
'''
WS='''
create table wregion(id int primary key, owner_count bigint default 1) with (fillfactor=20);
insert into wregion select generate_series(0,99);
create table loc(actor int primary key, region int, room int, ver bigint default 0, pad text default repeat('x',400)) with (fillfactor=60);
create index loc_room on loc(region,room);
create table receipt(effect uuid primary key, actor int, digest text, src int, dst int, ver bigint, batch uuid, pos int);
create index receipt_actor on receipt(actor,ver);
'''
def con(db): c=psycopg.connect(H+db,autocommit=True,prepare_threshold=1); return c
def setup(N):
    a=con('postgres')
    for d in ('gs','ws'): a.execute(f'drop database if exists {d} with (force)'); a.execute(f'create database {d}')
    g=con('gs'); g.execute(SCH); w=con('ws'); w.execute(WS)
    g.execute("insert into session select gen_random_uuid(),i,1 from generate_series(0,%s) i",(N-1,))
    g.execute("insert into cmd(tenant,instance,id,region,actor,state,fp,payload,result,due) select 1,g%%10,uuidv7(interval '-1 hour'),g%%10,g%%%s,2,repeat('a',64),'north',1,0 from generate_series(1,1000000) g",(N,))
    g.execute("insert into member select uuidv7(interval '-1 hour'),1,uuidv7(),uuidv7(interval '-1 hour'),1,1,1,1,repeat('a',64),1,1 from generate_series(1,1000000)")
    g.execute("insert into timer(region,due_tick) select random(0,99),random(1,1400) from generate_series(1,3000)")
    w.execute("insert into loc(actor,region,room) select i,0,i%%3000 from generate_series(0,%s) i",(N-1,))
    g.execute('vacuum analyze'); w.execute('vacuum analyze'); a.execute('checkpoint')
def intake(k,K,N,rate,mode,t0,T,out):
    c=con('gs'); rnd=random.Random(k); S=dict(c.execute('select actor,binding from session').fetchall())
    mine=[a for a in range(N) if a%K==k]; per=N/rate  # each player sends once per `per` seconds
    ev=[]
    for a in mine:
        ph=rnd.random()*per if mode=='spread' else 0.0
        n=0
        while ph+n*per<T: ev.append((t0+ph+n*per,a)); n+=1
    ev.sort(); i=0; dur=[]; late=0; dups=0; recent=[]; back=[]; defer=0; fl=[]
    while i<len(ev) or back:
        now=time.time()
        if i<len(ev) and ev[i][0]>now and not back: time.sleep(min(ev[i][0]-now,.005))
        t=time.time(); time.sleep(.003); t=time.time(); j=i
        while j<len(ev) and ev[j][0]<=t and j-i<500: j+=1
        if j==i and not back: continue
        rows=back+[(uuid.uuid4(),rg(a),a,S[a],d) for d,a in ev[i:j]]; i=j
        if rnd.random()<.05 and recent: rows.append(rnd.choice(recent))
        recent=rows[-3:]
        s=time.time()
        with c.transaction():
            lk={x[0] for x in c.execute('select id from region where id=any(%s) order by id for share skip locked',(sorted({r[1] for r in rows}),)).fetchall()}
            back=[r for r in rows if r[1] not in lk]; rows=[r for r in rows if r[1] in lk]; defer+=len(back); fl.append(len(rows))
            if not rows: continue
            rows.sort(key=lambda r:r[3]); c.execute('select binding from session where binding=any(%s) order by binding for update',([r[3] for r in rows],))
            c.execute('update session s set next=next+x.n,waiting=waiting+x.n from (select b,count(*) n from unnest(%s::uuid[]) b group by b) x where s.binding=x.b and s.waiting+x.n<=20',([r[3] for r in rows],))
            q=c.execute("""insert into cmd(tenant,instance,id,region,actor,binding,fp,payload,due) select 1,x.r,x.id,x.r,x.a,x.b,repeat('a',64),'north',x.d
             from unnest(%s::uuid[],%s::int[],%s::int[],%s::uuid[],%s::float8[]) x(id,r,a,b,d) join session s on s.binding=x.b and s.gen=1 and not s.ended on conflict do nothing returning id""",tuple(map(list,zip(*rows)))).fetchall()
            if len(q)<len(rows):
                dups+=len(rows)-len(q); got={x[0] for x in q}
                c.execute('select id,actor,fp,state from cmd where tenant=1 and instance=any(%s) and id=any(%s)',([r[1] for r in rows if r[0] not in got],[r[0] for r in rows if r[0] not in got])).fetchall()
        dur.append((s,(time.time()-s)*1e3))
    out.put(('intake',dur,len(ev),dups,defer,fl))
def worker(jobs,done,out,stop):
    g=con('gs'); w=con('ws'); work=[]; lat=[]; parts=[]
    while True:
        try: r=jobs.get(timeout=.2)
        except queue.Empty:
            if stop.is_set(): break
            continue
        s=time.time(); region,tick,fence,oc=r; tick+=1
        P=g.execute("""select x.id,x.actor from (select distinct on (actor) id,actor,seq from cmd where region=%s and state=0 and first_tick<=%s order by actor,seq) x
           left join sched s on s.region=%s and s.actor=x.actor order by s.last nulls first,x.seq limit """+str(LIM)+"""""",(region,tick,region)).fetchall()
        L={a:(rm,v) for a,rm,v in w.execute('select actor,room,ver from loc where actor=any(%s)',([p[1] for p in P],)).fetchall()} if P else {}
        b=uuid.UUID(int=(int(time.time()*1000)<<80)|(7<<76)|random.getrandbits(76)&~(3<<62)|(2<<62)); s1=time.time()
        with g.transaction():
            ok=g.execute('select 1 from region where id=%s and fence=%s and owner_count=%s and last_tick=%s and status=0 for update',(region,fence,oc,tick-1)).fetchone(); assert ok
            got={x[0] for x in g.execute('update cmd set state=1 where tenant=1 and instance=%s and id=any(%s) and state=0 returning id',(region,[p[0] for p in P])).fetchall()}
            M=[(i,p[0],uuid.UUID(int=(b.int&~((1<<62)-1))|random.getrandbits(62)),p[1],L[p[1]][0],L[p[1]][1],(L[p[1]][0]+1)%3000) for i,p in enumerate(P) if p[0] in got]
            g.execute("insert into batch values(%s,%s,%s,%s,%s,repeat('d',64))",(b,region,tick,fence,oc))
            cols=[list(x) for x in zip(*M)] if M else [[]]*7
            g.execute("insert into member select %s,x.*,repeat('a',64) from unnest(%s::int[],%s::uuid[],%s::uuid[],%s::int[],%s::int[],%s::bigint[],%s::int[]) x",(b,*cols))
            g.execute('update timer set state=1 where region=%s and state=0 and due_tick<=%s',(region,tick))
        s2=time.time(); res=[]
        if M:
          with w.transaction():
            assert w.execute('select 1 from wregion where id=%s and owner_count=%s for update',(region,oc)).fetchone()
            w.execute('select actor from loc where actor=any(%s) order by actor for update',(cols[3],)).fetchall()
            w.execute("insert into receipt select x.e,x.a,repeat('a',64),x.s,x.d,x.v+1,%s,x.p from unnest(%s::uuid[],%s::int[],%s::int[],%s::int[],%s::bigint[],%s::int[]) x(e,a,s,d,v,p) join loc on loc.actor=x.a and loc.room=x.s and loc.ver=x.v",(b,cols[2],cols[3],cols[4],cols[6],cols[5],cols[0]))
            res=w.execute('update loc set room=r.dst,ver=r.ver from receipt r where r.effect=any(%s) and loc.actor=r.actor and loc.ver=r.ver-1 returning r.pos,r.ver',(cols[2],)).fetchall()
          assert len(res)==len(M)
        s3=time.time()
        with g.transaction():
            assert g.execute('select 1 from region where id=%s and fence=%s and owner_count=%s and last_tick=%s for update',(region,fence,oc,tick-1)).fetchone()
            pos=[x[0] for x in res]; g.execute('update member m set result=1,newver=x.v from unnest(%s::int[],%s::bigint[]) x(p,v) where m.batch=%s and m.pos=x.p',(pos,[x[1] for x in res],b))
            due=g.execute('update cmd set state=2,result=1 where tenant=1 and instance=%s and id=any(%s) returning due,region',(region,cols[1])).fetchall()
            g.execute('update session s set waiting=waiting-1 from cmd where cmd.tenant=1 and cmd.instance=%s and cmd.id=any(%s) and s.binding=cmd.binding',(region,cols[1]))
            g.execute('insert into sched select %s,a,%s from unnest(%s::int[]) a on conflict(region,actor) do update set last=excluded.last',(region,tick,cols[3]))
            g.execute('update batch set state=1 where id=%s',(b,)); g.execute('insert into outbox values(%s,%s)',(region,tick))
            g.execute('update region set last_tick=%s,last_work=%s where id=%s',(tick,tick,region))
        e=time.time(); lat+=[(d[0],(e-d[0])*1e3,d[1]) for d in due]; work.append((s,(e-s)*1e3,len(M))); parts.append([(s1-s)*1e3,(s2-s1)*1e3,(s3-s2)*1e3,(e-s3)*1e3]); done.put(region)
    out.put(('work',work,lat,parts))
def scheduler(jobs,done,t0,T,out,stop,TICK):
    g=con('gs'); busy=set(); idle=[]; behind=0; n=0; adv=0; miss=0
    while True:
        n+=1; at=t0+n*TICK; d=at-time.time()
        if d>0: time.sleep(d)
        while True:
            try: busy.discard(done.get_nowait())
            except queue.Empty: break
        if time.time()>t0+T+3 and not busy: break
        if time.time()>t0+T+60: break
        behind+=len(busy); s=time.time(); seen=set(); AR=[]; AA=set()
        for _ in range(25):
            with g.transaction():
                R=g.execute('select id,last_tick,fence,owner_count from region where not id=any(%s) order by id for update skip locked',(list(busy|seen),)).fetchall()
                A={x[0] for x in g.execute('''update region r set last_tick=last_tick+1 from unnest(%s::int[],%s::uuid[],%s::bigint[],%s::bigint[]) x(id,f,o,t) where r.id=x.id and r.fence=x.f and r.owner_count=x.o and r.last_tick=x.t and r.status=0
                   and not exists(select 1 from cmd c where c.region=r.id and c.state=0 and c.first_tick<=r.last_tick+1) and not exists(select 1 from timer t where t.region=r.id and t.state=0 and t.due_tick<=r.last_tick+1)
                   and not exists(select 1 from batch b where b.region=r.id and b.state=0) returning r.id''',([x[0] for x in R],[x[2] for x in R],[x[3] for x in R],[x[1] for x in R])).fetchall()}
            seen|={x[0] for x in R}; AR+=R; AA|=A
            if len(seen|busy)>=100: break
            miss+=1; time.sleep(.002)
        R=AR; A=AA; idle.append((s,(time.time()-s)*1e3)); adv+=len(A)
        W=[(x[0],x[1],x[2],x[3]) for x in R if x[0] not in A]; random.shuffle(W)
        for x in W: busy.add(x[0]); jobs.put(x)
    stop.set(); out.put(('idle',idle,adv,behind,miss))
def cleaner(t0,T,out,keep):
    g=con('gs'); marks=collections.deque(); dur=[]; tot=0; cut=0
    while time.time()<t0+T:
        time.sleep(1); marks.append((time.time(),g.execute('select coalesce(max(seq),0) from cmd').fetchone()[0]))
        while marks and marks[0][0]<time.time()-keep: cut=marks.popleft()[1]
        for _ in range(20):
            s=time.time(); n=0
            if cut: n=g.execute('delete from cmd where ctid=any(array(select ctid from cmd where seq<=%s and state=2 order by seq limit 1000))',(cut,)).rowcount
            m=g.execute("delete from member where ctid=any(array(select ctid from member where batch<uuidv7(-make_interval(secs=>%s)) order by batch limit 1000))",(keep,)).rowcount
            g.execute("delete from batch where state=1 and ctid=any(array(select ctid from batch where id<uuidv7(-make_interval(secs=>%s)) order by id limit 200))",(keep,))
            dur.append((s,(time.time()-s)*1e3)); tot+=n+m
            if n<1000 and m<1000: break
    out.put(('clean',dur,tot))
def sampler(t0,T,out):
    c=con('postgres'); S=[]
    while time.time()<t0+T+1:
        t=time.time()
        for r in c.execute("select datname,wait_event_type||':'||wait_event,left(query,40),extract(epoch from clock_timestamp()-query_start)*1000 from pg_stat_activity where state='active' and datname in('gs','ws') and pid<>pg_backend_pid() and clock_timestamp()-query_start>interval '25 ms'").fetchall(): S.append((t,)+tuple(r[:3])+(float(r[3]),))
        time.sleep(.01)
    out.put(('samples',S))
def holder(t0):
    c=con('gs'); time.sleep(max(0,t0+8-time.time()))
    for _ in range(3):
        with c.transaction(): c.execute('select 1 from region where id=5 for update'); time.sleep(2)
        time.sleep(3)
def pc(v,q): v=sorted(v); return round(v[min(len(v)-1,int(len(v)*q))],1) if v else None
def sm(v): return dict(n=len(v),avg=round(sum(v)/len(v),1),p50=pc(v,.5),p99=pc(v,.99),p999=pc(v,.999),max=round(max(v),1)) if v else {}
def run(rate,mode,T,N,KI=2,KW=6,keep=60,TICK=.25,label=''):
    setup(N); a=con('postgres'); w0=a.execute('select wal_bytes,wal_fpi from pg_stat_wal').fetchone(); ck0=a.execute('select num_timed+num_requested from pg_stat_checkpointer').fetchone()[0]
    out=mp.Queue(); jobs=mp.Queue(); done=mp.Queue(); stop=mp.Event(); t0=time.time()+2
    ps=[mp.Process(target=intake,args=(k,KI,N,rate,mode,t0,T,out)) for k in range(KI)]+[mp.Process(target=worker,args=(jobs,done,out,stop)) for _ in range(KW)]+[mp.Process(target=scheduler,args=(jobs,done,t0,T,out,stop,TICK)),mp.Process(target=cleaner,args=(t0,T,out,keep)),mp.Process(target=sampler,args=(t0,T,out))]
    [p.start() for p in ps]; R=[]
    if HOLD: h=mp.Process(target=holder,args=(t0,)); h.start()
    for _ in ps: R.append(out.get(timeout=T+180))
    [p.join() for p in ps]
    g=con('gs'); left=g.execute('select count(*) from cmd where state<2').fetchone()[0]
    I=[x for r in R if r[0]=='intake' for x in r[1]]; Wk=[x for r in R if r[0]=='work' for x in r[1]]; L=[x for r in R if r[0]=='work' for x in r[2]]; Pt=[x for r in R if r[0]=='work' for x in r[3]]
    byr=collections.defaultdict(list); [byr[x[2]].append(x[1]) for x in L]; byr=dict(sorted(byr.items())); idl=[r for r in R if r[0]=='idle'][0]; cl=[r for r in R if r[0]=='clean'][0]; sent=sum(r[2] for r in R if r[0]=='intake')
    w1=a.execute('select wal_bytes,wal_fpi from pg_stat_wal').fetchone(); ck1=a.execute('select num_timed+num_requested from pg_stat_checkpointer').fetchone()[0]
    print(f'== {label} rate={rate}/s {mode} {T}s players={N}  sent={sent} finished={len(L)} left={left} repeats refused={sum(r[3] for r in R if r[0]=="intake")}')
    print(' answer ms',sm([x[1] for x in L])); print(' region work ms',sm([x[1] for x in Wk]),'moves/tick',round(len(L)/max(1,len(Wk)),1),'over80',sum(x[1]>80 for x in Wk))
    print(' parts p50/p99: pick+read',pc([p[0] for p in Pt],.5),pc([p[0] for p in Pt],.99),'seal',pc([p[1] for p in Pt],.5),pc([p[1] for p in Pt],.99),'world',pc([p[2] for p in Pt],.5),pc([p[2] for p in Pt],.99),'finish',pc([p[3] for p in Pt],.5),pc([p[3] for p in Pt],.99))
    fl=[f for r in R if r[0]=='intake' for f in r[5]]; print(' intake save ms',sm([x[1] for x in I]),'commands per save',round(sum(fl)/len(fl),1),'deferred',sum(r[4] for r in R if r[0]=='intake')); print(' answer by region p99',{k:pc(v,.99) for k,v in list(byr.items())[:6]}); print(' idle ms',sm([x[1] for x in idl[1]]),'advanced',idl[2],'ticks skipped because still busy',idl[3],'lock retries',idl[4]); print(' delete ms',sm([x[1] for x in cl[1]]),'rows',cl[2])
    print(' sizes MB',{t:round(g.execute('select pg_total_relation_size(%s)',(t,)).fetchone()[0]/1e6) for t in ('cmd','member','region')},'dead',g.execute('select relname,n_dead_tup,n_tup_hot_upd,n_tup_upd,autovacuum_count from pg_stat_user_tables where relname in (%s,%s,%s)',('cmd','member','region')).fetchall()); print(' wal MB/s',round(float(w1[0]-w0[0])/1e6/T,1),'full pages',w1[1]-w0[1],'checkpoints',ck1-ck0)
    # finished in the last 30s vs first
    half=[x[1] for x in L if x[0]>t0+T-30]; print(' answer p99 in last 30 s',pc(half,.99))
    ev=collections.Counter((s[1],s[2],s[3][:28]) for r in R if r[0]=='samples' for s in r[1]); print(' slow (>25ms) samples:',ev.most_common(7))
    slow=sorted(Wk,key=lambda x:-x[1])[:8]; print(' slowest region work at s:',[(round(x[0]-t0,2),round(x[1])) for x in slow],flush=True)
    json.dump(dict(Wk=[(x[0]-t0,x[1]) for x in Wk],t0=t0),open(f'/tmp/qt/{label}.json','w'))
if __name__=='__main__':
    a=json.loads(sys.argv[1]); run(**a)
