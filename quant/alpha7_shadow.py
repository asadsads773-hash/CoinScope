"""Separate process and ledger for frozen seven-day challenger."""
import sys,time,math,json
from pathlib import Path
import alpha6_shadow as engine
from alpha6_guard import STOP,version
from alpha5_paper import sha,encode
from alpha4_forward import store
from alpha6_data import COINS
ROOT=Path("output/alpha07/forward")
def signal(rates,cut):
    score={}
    for s in COINS:
        rows=[v for v in rates[s]["data"] if cut-604800<v["fundingTime"]//1000<=cut]
        t=[cut-604800]+[v["fundingTime"]//1000 for v in rows]
        if t[-1]!=cut or any(not 0<b-a<=28800 for a,b in zip(t,t[1:])):raise ValueError("gap")
        score[s]=math.fsum(float(v["fundingRate"]) for v in rows)
    order=sorted(COINS,key=score.get)
    return {s:(int(s in order[:3])-int(s in order[-3:]))/12 for s in COINS}
def main():
    import msvcrt
    ROOT.mkdir(exist_ok=True)
    lock=(ROOT/"guard.lck").open("a+b")
    msvcrt.locking(lock.fileno(),msvcrt.LK_NBLCK,1)
    engine.OUT=ROOT
    engine.weights=signal
    mark=encode(dict(parent=version(),script=sha(Path(__file__).read_bytes()),days=7,stop=STOP))
    dest=ROOT/"freeze.lock"
    if not dest.exists() and "--init" in sys.argv:store(dest,mark)
    while time.time()<STOP and not (ROOT/"STOP").exists():
        if dest.read_bytes()!=mark or version()!=json.loads(mark)["parent"]:raise ValueError("version")
        try:
            engine.cycle(sha(mark))
            print(time.time(),"checked",flush=True)
        except Exception as e:print(time.time(),repr(e),flush=True)
        if "--watch" not in sys.argv:break
        time.sleep(min(300,14435-time.time()%14400))
if __name__=="__main__":
    if "--watch" in sys.argv:sys.stdout=sys.stderr=open("output/alpha07/watch.log","a",buffering=1)
    main()
