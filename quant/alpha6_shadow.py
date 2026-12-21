"""Local public-only USD-M observation. No trading API or credential inputs."""
import time,json,math,urllib.request,datetime as dt
from concurrent.futures import ThreadPoolExecutor
from alpha6_data import COINS,ROOT
from alpha4_forward import store
from alpha5_paper import encode,sha

OUT=ROOT/"shadow2"
STEP=dict(zip(COINS,[.001,.001,.01,.1,.01,1,.001,.01,1,.001]))
MINIMUM=dict(zip(COINS,[50,20,5,5,5,5,20,20,5,20]))
BASE="https://fapi.binance.com/fapi/v1/"
def get(path):
    with urllib.request.urlopen(BASE+path,timeout=10) as f:
        return dict(data=json.load(f),received=time.time(),source=BASE+path)

def weights(rates,cut):
    scores={}
    for s,obj in rates.items():
        items=[v for v in obj["data"] if cut-28*86400<v["fundingTime"]//1000<=cut]
        times=[v["fundingTime"]//1000 for v in items]
        if not times or times[-1]!=cut or any(not 0<b-a<=28800 for a,b in zip([cut-28*86400]+times,times)):
            raise ValueError("incomplete funding "+s)
        scores[s]=math.fsum(float(v["fundingRate"]) for v in items)
    order=sorted(COINS,key=lambda s:(scores[s],COINS.index(s)))
    result={s:(int(s in order[:3])-int(s in order[-3:]))/12 for s in COINS}
    if sum(v>0 for v in result.values())!=3 or sum(v<0 for v in result.values())!=3:
        raise ValueError("unbalanced signal")
    return result

def trade(q,b):
    remaining=abs(q)
    value=0
    for px,size in b["asks" if q>0 else "bids"]:
        n=min(float(size),remaining)
        value+=float(px)*n
        remaining-=n
    if remaining>1e-10 or value<5:
        raise ValueError("depth/minimum")
    return dict(q=q,px=value/abs(q)*(1+math.copysign(.0004,q)),slip=value*.0004,fee=value*.001)

def cycle(version):
    OUT.mkdir(exist_ok=True)
    slot=int(time.time()//14400)
    dest=OUT/f"{slot}.json"
    if dest.exists():return
    prior=sorted(OUT.glob("[0-9]*.json"))
    last=prior[-1].read_bytes() if prior else None
    old=json.loads(last) if last else {}
    if last and (old["version"]!=version or old["slot"]>=slot):raise ValueError("version/time")
    t=slot*14400
    due=dt.datetime.fromtimestamp(t,dt.timezone.utc).weekday()==0 and t%86400==14400
    previous=old.get("received",time.time())
    if t-previous>90*86400:raise ValueError("funding gap")
    with ThreadPoolExecutor(5) as pool:
        def load(s):
            return get(f"fundingRate?symbol={s}USDT&startTime={int(min(previous,t-29*86400)*1000)}&endTime={t*1000+999}&limit=1000")
        rates=dict(zip(COINS,pool.map(load,COINS)))
        target=weights(rates,t-t%28800)
        books=dict(zip(COINS,pool.map(lambda s:get(f"depth?symbol={s}USDT&limit=20"),COINS)))
    now=time.time()
    if int(now//14400)!=slot:raise ValueError("bar changed")
    q=old.get("qty",dict.fromkeys(COINS,0.))
    mid,mark={},{}
    funding=0.
    for s,v in books.items():
        b=v["data"]
        bid,ask=float(b["bids"][0][0]),float(b["asks"][0][0])
        if not 0<bid<ask or abs(now-b["T"]/1000)>15:raise ValueError("stale "+s)
        mid[s]=(bid+ask)/2
        mark[s]=bid if q[s]>=0 else ask
        for row in rates[s]["data"]:
            if row["fundingTime"]/1000>previous:
                funding-=q[s]*float(row["fundingRate"])*float(row["markPrice"])
    cash=old.get("cash",10000.)+funding
    nav=cash+sum(q[s]*mark[s] for s in COINS)
    status="WAIT"
    orders={}
    halt=old.get("halt",False) or nav<old.get("peak",10000)*.8
    if due or halt:
        if halt:
            target=dict.fromkeys(COINS,0.)
        if not halt and now-t>900:
            status="SKIP_LATE_OR_RISK"
        else:
            try:
                for s in COINS:
                    delta=target[s]*nav/mid[s]-q[s]
                    delta=math.copysign(math.floor(abs(delta)/STEP[s]+1e-8)*STEP[s],delta)
                    if abs(delta)*mid[s]>=MINIMUM[s]:
                        orders[s]=trade(delta,books[s]["data"])
                after={s:q[s]+orders.get(s,{}).get("q",0) for s in COINS}
                if not halt and (abs(sum(after[s]*mid[s] for s in COINS))>.02*nav or
                                 sum(abs(after[s])*mid[s] for s in COINS)>.53*nav):
                    status="REJECT_IMBALANCE"
                    orders={}
                else:
                    status="SIMULATED"
            except ValueError:
                orders={}
                status="REJECT_BATCH_DEPTH"
    for s,o in orders.items():
        q[s]+=o["q"]
        cash-=o["px"]*o["q"]+o["fee"]
    nav=cash+sum(q[s]*float(books[s]["data"]["bids" if q[s]>=0 else "asks"][0][0]) for s in COINS)
    peak=max(old.get("peak",10000.),nav)
    record=dict(halt=halt,slot=slot,previous=sha(last) if last else None,version=version,received=now,
        rates=rates,books=books,indicative=target,status=status,orders=orders,qty=q,cash=cash,
        funding=funding,nav=nav,pnl=nav-10000,peak=peak,dd=max(old.get("dd",0),1-nav/peak))
    store(dest,encode(record))




