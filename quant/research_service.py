"""Linux public data / paper adapter. Default mode is read-only rehearsal."""
import datetime as dt,json,os,shutil,sys,time
if os.name=="posix":
    import fcntl
from pathlib import Path
from contextlib import contextmanager
import alpha6_guard as guard
import alpha7_shadow as seven
import alpha7_verify as verify
from alpha6_guard import paper,feed,shadow,STOP
from alpha5_paper import sha,encode

ROOT=Path("output")
PUBLIC=ROOT/"public"
STATUS=PUBLIC/"status.json"
OLD=shadow.OUT
ORIGINAL=shadow.weights
ACTIVE=os.getenv("RESEARCH_MODE")=="active"
ARCHIVE=os.getenv("V12_ARCHIVE")=="1"
def stopped():
    path=ROOT/"STOP"
    return path.exists() and not (ARCHIVE and path.read_bytes()==b"V12_ARCHIVED")

def lock(name):
    file=(ROOT/name).open("a+b")
    fcntl.flock(file,fcntl.LOCK_EX|fcntl.LOCK_NB)
    return file

@contextmanager
def transaction():
    with (ROOT/".snapshot.lock").open("a+b") as f:
        fcntl.flock(f,fcntl.LOCK_EX)
        yield

def version7():
    mark=encode(dict(parent=guard.version(),script=sha(Path(seven.__file__).read_bytes()),days=7,stop=STOP))
    if (seven.ROOT/"freeze.lock").read_bytes()!=mark:raise ValueError("7d freeze")
    return sha(mark)

def audit():
    if not __debug__:raise ValueError("assertions disabled")
    info=guard.audit()
    for folder,n,v in [(OLD,28,guard.version()),(seven.ROOT,7,version7())]:
        result=verify.check(folder,n)
        last=json.loads(sorted(folder.glob("[0-9]*.json"))[-1].read_bytes())
        if last["version"]!=v:raise ValueError("version chain")
        info[str(n)]=result
    return info

def next_time(now,monthly):
    t=dt.datetime.fromtimestamp(now,dt.timezone.utc)
    if monthly:
        due=t.replace(day=2,hour=0,minute=0,second=0,microsecond=0)
        if due<=t:due=(due+dt.timedelta(days=32)).replace(day=2)
    else:
        due=t.replace(hour=4,minute=0,second=0,microsecond=0)-dt.timedelta(days=t.weekday())
        if due<=t:due+=dt.timedelta(days=7)
    return due.timestamp()

def summary(folder,name,monthly):
    curve=[]
    fees=slip=funding=0.
    for p in sorted(folder.glob("[0-9]*.json")):
        a=json.loads(p.read_bytes())
        b=a["accounts"][name] if monthly else a
        curve.append([a["received"],b["equity" if monthly else "nav"]])
        if monthly:fees,slip=b["fees"],b["slip"]
        else:
            funding+=b["funding"]
            for order in b["orders"].values():
                fees+=order["fee"];slip+=order["slip"]
    values=[q*float(a["books"][s]["raw" if monthly else "data"]["bids" if q>=0 else "asks"][0][0]) for s,q in b["qty"].items()]
    start=int(time.time()//86400)*86400
    prev=next((v for t,v in reversed(curve) if t<start),None)
    return dict(name=name,curve=curve,nav=curve[-1][1],cash=b["cash"],qty=b["qty"],fees=fees,slip=slip,
        pnl=b["pnl"],today=None if prev is None or curve[-1][0]<start else curve[-1][1]-prev,
        long=sum(max(0,x) for x in values),short=-sum(min(x,0) for x in values),funding=funding,
        drawdown=b["drawdown" if monthly else "dd"],version=a["version"],received=a["received"],
        next=next_time(time.time(),monthly),state="spot" if monthly else a["status"])

def status(errors):
    info=audit()
    rows=[summary(paper.ROOT,k,True) for k in paper.NAMES]+[summary(OLD,"28d",False),summary(seven.ROOT,"7d",False)]
    records=sorted(feed.BASE.glob("*/record.json"))
    queue=ROOT/"alpha04/queue.json"
    latest=0
    if records:
        last=records[-1]
        latest=max(json.loads((last.parent/(key+".json")).read_bytes())["received"]
                   for key in json.loads(last.read_bytes())["sources"])
    jobs={}
    if queue.exists():
        try:jobs={k:v["status"] for k,v in json.loads(queue.read_bytes()).items()}
        except (KeyError,ValueError):errors["queue"]="invalid"
    stale=any(time.time()-r["received"]>(15300 if r["name"] in {"7d","28d"} else 2400) for r in rows)
    return dict(at=time.time(),end=STOP,active=ACTIVE and not ARCHIVE,archived=ARCHIVE,accounts=rows,audit=info,errors=errors,
        feed=latest,stale=(stale and not ARCHIVE) or time.time()-latest>7500,
        jobs=jobs,progress=queue.stat().st_mtime if queue.exists() else None,
        free=shutil.disk_usage(ROOT).free)

def run7():
    try:
        shadow.OUT=seven.ROOT
        shadow.weights=seven.signal
        shadow.cycle(version7())
    finally:
        shadow.OUT=OLD
        shadow.weights=ORIGINAL

def publish(data):
    PUBLIC.mkdir(exist_ok=True)
    tmp=STATUS.with_suffix(".tmp")
    tmp.write_bytes(encode(data))
    tmp.replace(STATUS)

def main():
    if "export-watch" in sys.argv:
        while time.time()<STOP and not (ROOT/"alpha06/STOP").exists() and not (ROOT/"alpha07/STOP").exists():
            try:
                d=status({})
                d["local"]=True
                publish(d)
            except Exception as exc:
                with (ROOT/"alpha09/export.log").open("a") as f:
                    print(int(time.time()),type(exc).__name__,file=f)
            time.sleep(120)
        return
    if "export" in sys.argv:
        publish(status({}))
        return
    if "audit" in sys.argv:
        d=status({})
        print(d["audit"],[(r["name"],r["nav"]) for r in d["accounts"]])
        return
    if "health" in sys.argv:
        d=json.loads(STATUS.read_bytes())
        raise SystemExit(int(time.time()-d["at"]>660 or (ACTIVE and (d["stale"] or bool(d["errors"])))))
    import signal,threading
    closing=threading.Event()
    signal.signal(signal.SIGTERM,lambda *_:closing.set())
    writer=lock(".writer")
    paper.read_book=guard.book
    failures={}
    delay=30
    while not closing.is_set():
        if time.time()>=STOP or stopped():
            print("observation stopped")
            closing.wait()
            return
        with transaction():
            now=time.time()
            if now>=STOP or stopped():
                print("observation stopped")
                return
            info=audit()
            failures={}
            if ACTIVE:
                if not (ROOT/"TAKEOVER").exists():raise ValueError("handover missing")
                if shutil.disk_usage(ROOT).free<int(os.getenv("MIN_FREE_BYTES","2147483648")):raise ValueError("disk reserve")
                tasks=[]
                for n,folder,job in [(7,seven.ROOT,run7),(28,OLD,lambda:shadow.cycle(guard.version()))]:
                    if not ARCHIVE and not (folder/f"{int(now//14400)}.json").exists():tasks.append((str(n),job))
                if not ARCHIVE and int(now//1800)>info["bucket"]:tasks.append(("spot",paper.cycle))
                if not (feed.BASE/str(int(now//3600))/"record.json").exists():
                    if sum(p.stat().st_size for p in feed.BASE.rglob("*") if p.is_file())>=2000000000:
                        failures["feed"]="storage budget"
                    else:tasks.append(("feed",feed.collect))
                for name,fn in tasks:
                    if time.time()>=STOP:break
                    try:
                        result=fn()
                        if name=="feed" and not result["complete"]:failures[name]="partial"
                    except Exception as exc:failures[name]=type(exc).__name__
            d=status(failures)
            publish(d)
            print(int(now),d["audit"],failures,flush=True)
        delay=min(240,delay*2) if failures else 30
        closing.wait(max(2,min(delay if failures else 300,1805-time.time()%1800)))

if __name__=="__main__":main()


