"""Windows, bounded local research only. No private endpoints. Run from repo root."""
from pathlib import Path
import time,sys,os,json,subprocess,datetime as dt
from email.utils import parsedate_to_datetime
import alpha4_forward as feed
import alpha5_paper as paper
import alpha6_shadow as shadow
from alpha5_paper import encode,sha
from alpha6_data import ROOT

STOP=dt.datetime(2027,6,13,tzinfo=dt.timezone.utc).timestamp()
def require(ok,reason):
    if not ok:raise ValueError(reason)

def version():
    files=["alpha3_observe","alpha4_forward","alpha5_data","alpha5_signals","alpha5_allocation",
           "alpha5_paper","alpha6_shadow","alpha6_guard","alpha6_data"]
    require((paper.ROOT/"freeze.json").exists(),"missing old freeze")
    lock=encode(dict(old=paper.freeze(),stop=STOP,files={k:sha(Path("quant",k+".py").read_bytes()) for k in files}))
    dest=ROOT/"freeze2.lock"
    if not dest.exists() and "--init" in sys.argv:feed.store(dest,lock)
    require(dest.read_bytes()==lock,"version changed")
    return sha(lock)

def audit(full=True):
    prev=None
    old={}
    orders=0
    gaps=0
    frozen=paper.freeze()
    version_id=version()
    for path in sorted(paper.ROOT.glob("[0-9]*.json")):
        blob=path.read_bytes()
        rec=json.loads(blob)
        require(rec["previous"]==prev and rec["bucket"]==int(path.stem) and rec["version"]==frozen,"paper chain")
        require(rec["signal"]==sha((paper.ROOT/("signal-"+rec["period"]+".json")).read_bytes()),"signal")
        require(set(rec["accounts"])==set(paper.NAMES),"accounts")
        require(rec["bucket"]>old.get("bucket",0),"clock reversal")
        for s,v in rec["books"].items():
            require(abs(parsedate_to_datetime(v["httpDate"]).timestamp()-v["received"])<=15,"old book")
        for name,value in rec["accounts"].items():
            a=old.get("accounts",{}).get(name,{})
            qty=a.get("qty",dict.fromkeys(paper.CRYPTO,0.)).copy()
            cash=a.get("cash",10000.)
            seen=set()
            fees=a.get("fees",0.)
            for o in value["orders"]:
                s=o["sym"]
                require(old.get("period")!=rec["period"] and s not in seen,"duplicate")
                seen.add(s)
                require(paper.fill(s,o["requested"],rec["books"][s]["raw"])==o,"fill")
                qty[s]+=o["qty"]
                fees+=o["fee"]
                cash-=o["qty"]*(o["price"] or 0)+o["fee"]
                orders+=bool(o["qty"])
            nav=cash+sum(qty[s]*float(rec["books"][s]["raw"]["bids"][0][0]) for s in qty)
            require(qty==value["qty"] and cash>=0 and min(qty.values())>=-1e-9 and
                max(abs(cash-value["cash"]),abs(nav-value["equity"]),abs(nav-10000-value["pnl"]),abs(fees-value["fees"]))<1e-7,"ledger")
        gaps+=rec["gap"]
        old,prev=rec,sha(blob)
    require(bool(old),"missing ledger")
    prev=None
    files=sorted(feed.BASE.glob("*/record.json"))
    for path in files:
        rec=feed.verify(path) if full or path==files[-1] else json.loads(path.read_bytes())
        require(rec["previous"]==prev and rec["complete"],"feed chain")
        prev=sha(path.read_bytes())
    prev=None
    for path in sorted(shadow.OUT.glob("[0-9]*.json")):
        rec=json.loads(path.read_bytes())
        require(rec["previous"]==prev and rec["slot"]==int(path.stem) and rec["version"]==version_id,"shadow chain")
        nav=rec["cash"]+sum(q*float(rec["books"][s]["data"]["bids" if q>=0 else "asks"][0][0]) for s,q in rec["qty"].items())
        require(abs(nav-rec["nav"])<1e-6 and abs(nav-10000-rec["pnl"])<1e-6,"shadow nav")
        prev=sha(path.read_bytes())
    return dict(feed=len(files),bucket=old["bucket"],gaps=gaps,orders=orders,
        pnl={k:v["pnl"] for k,v in old["accounts"].items()})

def workers():
    cmd=r"""Get-CimInstance Win32_Process -Filter "Name='python.exe'" -ErrorAction Stop |
    Where-Object CommandLine -Match 'alpha(4_forward|5_paper)\.py' | ForEach-Object { $_.CommandLine }"""
    return subprocess.check_output(["powershell.exe","-NoProfile","-Command",cmd],timeout=30,
        creationflags=subprocess.CREATE_NO_WINDOW).decode(errors="replace")

def book(s,read=paper.read_book):
    v=read(s)
    require(abs(parsedate_to_datetime(v["httpDate"]).timestamp()-v["received"])<=15,"stale")
    return v

def main():
    import msvcrt
    lock=(ROOT/"watch.lck").open("a+b")
    msvcrt.locking(lock.fileno(),msvcrt.LK_NBLCK,1)
    paper.read_book=book
    while time.time()<STOP and not (ROOT/"STOP").exists():
        try:
            fingerprint=version()
            processes=workers()
            now=int(time.time())
            info=audit(False)
            tasks={}
            if "alpha5_paper.py" not in processes and now//1800>info["bucket"]:tasks["paper"]=paper.cycle
            if "alpha4_forward.py" not in processes and not (feed.BASE/str(now//3600)/"record.json").exists():
                if sum(p.stat().st_size for p in feed.BASE.rglob("*") if p.is_file())<2_000_000_000:
                    tasks["feed"]=feed.collect
                else:print("storage budget reached")
            if not (shadow.OUT/f"{now//14400}.json").exists():tasks["shadow"]=lambda:shadow.cycle(fingerprint)
            for name,job in tasks.items():
                try:job()
                except Exception as e:print(now,name,repr(e))
            print(now,info,list(tasks),flush=True)
        except Exception as e:print(time.time(),repr(e),flush=True)
        time.sleep(max(5,min(300,1805-time.time()%1800)))

if __name__=="__main__":
    if "--watch" in sys.argv:
        sys.stdout=sys.stderr=(ROOT/"guard.log").open("a",buffering=1)
        main()
    else:
        print(version(),audit(),workers())



