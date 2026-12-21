"""Public spot observation only. Append-only monthly paper accounts. No order endpoint."""
import datetime as dt
import hashlib
import json
import math
import os
from pathlib import Path
import sys
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from alpha5_data import OUT,CRYPTO,candles
from alpha5_allocation import allocation
from alpha4_forward import store

ROOT=OUT/"paper"
NAMES=["risk3","risk3band","volBTC","volOnly","equal"]
STEP={"BTCUSDT":.00001,"ETHUSDT":.0001}
PARAM=dict(start=10000,fee=.001,slip=.0004,minimum=5,step=STEP,names=NAMES,months=3,
           rebalance="2nd UTC, bootstrap at first live observation",funding=0)
API="https://data-api.binance.vision/api/v3/"


def sha(blob):
    return hashlib.sha256(blob).hexdigest()


def encode(obj):
    return json.dumps(obj,sort_keys=True,allow_nan=False).encode()


def freeze():
    ROOT.mkdir(exist_ok=True)
    source=Path(__file__).parent
    files={p.name:sha(p.read_bytes()) for p in [*source.glob("alpha5_*.py"),source/"alpha4_forward.py"]
           if p.stem in ("alpha5_signals","alpha5_allocation","alpha5_paper","alpha5_data","alpha4_forward")}
    lock=encode(dict(params=PARAM,files=files))
    p=ROOT/"freeze.json"
    if not p.exists():
        store(p,lock)
    if lock!=p.read_bytes():
        raise ValueError("frozen code changed")
    return sha(lock)


def read_book(sym):
    start=time.time()
    with urllib.request.urlopen(API+"depth?symbol="+sym+"&limit=20",timeout=8) as f:
        data=json.load(f)
        server_date=f.headers.get("Date")
    end=time.time()
    if end-start>6 or not data["bids"] or not data["asks"]:
        raise ValueError("stale or empty")
    if not 0<float(data["bids"][0][0])<float(data["asks"][0][0]):
        raise ValueError("crossed")
    return dict(request=start,received=end,httpDate=server_date,raw=data)


def inputs(sym,first):
    begin=(first-dt.timedelta(days=124)).replace(day=1)
    if begin<dt.datetime(2026,7,1,tzinfo=dt.timezone.utc):
        begin=dt.datetime(2026,7,1,tzinfo=dt.timezone.utc)
    rows=candles(sym,int(begin.timestamp()*1000),int(first.timestamp()*1000))
    if [r[0] for r in rows]!=list(range(int(begin.timestamp()*1000),int(first.timestamp()*1000),86400000)):
        raise ValueError("missing candle")
    return rows


def fill(sym,amount,book):
    buy=amount>0
    step=STEP[sym]
    n=math.floor(abs(amount)/step+1e-9)*step
    levels=book["asks" if buy else "bids"]
    result=dict(sym=sym,requested=amount,qty=0.,price=None,fee=0.,slip=0.)
    if n*float(levels[0][0])<PARAM["minimum"]:
        return dict(result,status="UNFILLED_MINIMUM")
    remaining=n
    cost=0.
    for p,size in levels:
        take=min(remaining,float(size))
        cost+=take*float(p)
        remaining-=take
        if remaining<1e-10:
            break
    if remaining>1e-10:
        return dict(result,status="UNFILLED_DEPTH")
    slip=cost*PARAM["slip"]
    px=(cost+(slip if buy else -slip))/n
    return dict(result,status="SIMULATED",qty=n if buy else -n,price=px,slip=slip,fee=n*px*PARAM["fee"])


def cycle():
    version=freeze()
    now=dt.datetime.now(dt.timezone.utc)
    bucket=int(now.timestamp()//1800)
    key=f"{bucket:09d}"
    dest=ROOT/(key+".json")
    if dest.exists():
        return
    prior=sorted(ROOT.glob("[0-9]*.json"))
    previous=json.loads(prior[-1].read_bytes()) if prior else {}
    if previous and (previous["bucket"]>=bucket or previous["version"]!=version):
        raise ValueError("timeline or version drift")
    first=now.replace(day=1,hour=0,minute=0,second=0,microsecond=0)
    if now.day==1:
        first=(first-dt.timedelta(days=1)).replace(day=1)
    month=first.strftime("%Y-%m")
    due=previous.get("period")!=month
    decision=ROOT/("signal-"+month+".json")
    with ThreadPoolExecutor(2) as pool:
        if due and not decision.exists():
            data=dict(zip(CRYPTO,pool.map(lambda s:inputs(s,first),CRYPTO)))
            daily={s:[float(r[4]) for r in rows] for s,rows in data.items()}
            months={s:[float(r[4]) for r in rows if dt.datetime.fromtimestamp((r[6]+1)/1000,dt.timezone.utc).day==1]
                    for s,rows in data.items()}
            targets={k:allocation(k,months,daily) for k in NAMES}
            store(decision,encode(dict(targets=targets,recorded=time.time(),source=API+"klines",
                period=month,raw=data,version=version,bootstrap=not previous)))
        signal=json.loads(decision.read_bytes())
        if signal["version"]!=version or (not due and sha(decision.read_bytes())!=previous["signal"]):
            raise ValueError("signal drift")
        books=dict(zip(CRYPTO,pool.map(read_book,CRYPTO)))
    if time.time()-min(r["received"] for r in books.values())>7:
        raise ValueError("book skew")
    accounts={}
    bids={s:float(x["raw"]["bids"][0][0]) for s,x in books.items()}
    for k in NAMES:
        old=previous.get("accounts",{}).get(k,{})
        qty=old.get("qty",dict.fromkeys(CRYPTO,0.)).copy()
        cash=old.get("cash",10000.)
        equity=cash+sum(qty[s]*bids[s] for s in CRYPTO)
        delta={s:signal["targets"][k].get(s,0)*equity/bids[s]-qty[s] for s in CRYPTO}
        orders=[]
        if due and not (k.endswith("band") and max(abs(v)*bids[s] for s,v in delta.items())<.05*equity):
            for sym in sorted(CRYPTO,key=delta.get):
                if not delta[sym]:
                    continue
                order=fill(sym,delta[sym],books[sym]["raw"])
                if order["qty"]:
                    cash-=order["qty"]*order["price"]+order["fee"]
                    qty[sym]+=order["qty"]
                orders.append(order)
        if cash<0 or min(qty.values())< -1e-10:
            raise ValueError("cash or inventory limit")
        nav=cash+sum(qty[s]*bids[s] for s in CRYPTO)
        peak=max(old.get("peak",10000.),nav)
        accounts[k]=dict(cash=cash,qty=qty,equity=nav,orders=orders,funding=0,
                         pnl=nav-10000,peak=peak,drawdown=max(old.get("drawdown",0),1-nav/peak),
                         fees=old.get("fees",0)+sum(o["fee"] for o in orders),
                         slip=old.get("slip",0)+sum(o["slip"] for o in orders))
    record=dict(bucket=bucket,version=version,signal=sha(decision.read_bytes()),period=month,
                previous=sha(prior[-1].read_bytes()) if prior else None,books=books,accounts=accounts,
                received=time.time(),gap=bucket-previous.get("bucket",bucket-1)-1)
    store(dest,encode(record))
    print(key,{k:round(v["pnl"],4) for k,v in accounts.items()},flush=True)


if __name__=="__main__":
    stop=time.time()+(35*86400 if "--watch" in sys.argv else 0)
    while True:
        try:
            cycle()
            wait=1802-time.time()%1800
        except Exception as exc:
            print(type(exc).__name__,str(exc),flush=True)
            if not stop>time.time() or isinstance(exc,ValueError):
                raise
            wait=180
        if time.time()+wait>stop:
            break
        time.sleep(wait)
