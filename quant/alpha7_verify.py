"""Read-only cross-check of forward ledgers. Never writes to either account."""
import math,sys,time,json,hashlib,datetime as dt
from pathlib import Path
from alpha6_guard import STOP
from alpha6_shadow import STEP,MINIMUM,COINS
from alpha7_data import D

def check(folder,days):
    previous=None
    old={}
    count=events=0
    cash=10000.
    q=dict.fromkeys(COINS,0.)
    gaps=0
    for file in sorted(folder.glob("[0-9]*.json")):
        raw=file.read_bytes()
        a=json.loads(raw)
        assert a["previous"]==previous
        previous=hashlib.sha256(raw).hexdigest()
        assert not old or old["version"]==a["version"]
        cut=a["slot"]*14400
        gaps+=a["slot"]-old.get("slot",a["slot"]-1)-1
        count+=1
        scores={}
        flow=0.
        mids={}
        marks={}
        for s in COINS:
            rows=a["rates"][s]["data"]
            end=cut-cut%28800
            values={r["fundingTime"]//1000:float(r["fundingRate"]) for r in rows if end-days*86400<r["fundingTime"]//1000<=end}
            times=[end-days*86400]+sorted(values)
            assert times[-1]==end and max(y-x for x,y in zip(times,times[1:]))<=28800
            scores[s]=math.fsum(values.values())
            for r in rows:
                if r["fundingTime"]/1000>old.get("received",a["received"]):
                    flow-=q[s]*float(r["markPrice"])*float(r["fundingRate"])
            b=a["books"][s]["data"]
            assert abs(b["T"]/1000-a["received"])<=15
            bid,ask=[float(b[k][0][0]) for k in ("bids","asks")]
            mids[s]=(bid+ask)/2
            marks[s]=bid if q[s]>=0 else ask
        assert abs(flow-a["funding"])<1e-6
        cash+=flow
        nav=cash+sum(q[s]*marks[s] for s in COINS)
        order=sorted(scores,key=scores.get)
        target={s:0 if a["halt"] else (int(s in order[:3])-int(s in order[-3:]))/12 for s in COINS}
        assert target==a["indicative"]
        if a["orders"]:
            events+=1
            assert a["halt"] or (dt.datetime.fromtimestamp(cut,dt.timezone.utc).weekday()==0 and cut%86400==14400 and a["received"]-cut<=900)
            for s in COINS:
                desired=target[s]*nav/mids[s]-q[s]
                amount=math.floor(abs(desired)/STEP[s]+1e-8)*STEP[s]
                if amount*mids[s]<MINIMUM[s]:
                    assert s not in a["orders"]
                    continue
                o=a["orders"][s]
                sign=1 if desired>0 else -1
                assert abs(o["q"]-sign*amount)<1e-9
                cost=0
                for price,depth in a["books"][s]["data"]["asks" if sign>0 else "bids"]:
                    take=min(amount,float(depth))
                    cost+=take*float(price)
                    amount-=take
                assert amount<1e-9 and abs(cost*.001-o["fee"])<1e-6 and abs(cost*.0004-o["slip"])<1e-6
                assert abs(o["q"]*o["px"]-cost*(sign+.0004))<1e-6
                cash-=cost*(sign+.0014)
                q[s]+=o["q"]
            assert a["halt"] or abs(sum(q[s]*mids[s] for s in q))<=nav*.02
        equity=cash+sum(q[s]*float(a["books"][s]["data"]["bids" if q[s]>=0 else "asks"][0][0]) for s in q)
        assert q==a["qty"] and max(abs(cash-a["cash"]),abs(equity-a["nav"]))<1e-5
        old=a
    return days,count,gaps,events,old["status"],round(equity-10000,4),old["received"]
if __name__=="__main__":
    if "--watch" in sys.argv:sys.stdout=sys.stderr=(D/"verify.log").open("a",buffering=1)
    if not __debug__:raise ValueError("assertions required")
    while True:
        for folder,n in [(Path("output/alpha06/shadow2"),28),(D/"forward",7)]:
            try:print(time.time(),check(folder,n),flush=True)
            except Exception:
                import traceback
                traceback.print_exc()
                if "--watch" not in sys.argv:raise
        if "--watch" not in sys.argv or time.time()>=STOP or (D/"STOP").exists():break
        time.sleep(900)


