"""Frozen long-only signals. Input history contains only completed months."""
from statistics import stdev
from math import log,sqrt

CORE=("SPY","EFA","IEF","VNQ","DBC")
PRIMARY={"etf":["sma10","dual","top2"],"spot":["sma10","winner","trend3","risk3"]}
BENCH={"etf":["equal","6040","spy"],"spot":["equal","btc","btc3"]}
NEIGHBORS={"etf":["sma8","sma12"],"spot":["trend2","trend4","risk2","risk4"]}


def target(name,months,daily):
    group=CORE if "SPY" in months else ("BTCUSDT","ETHUSDT")
    def momentum(s,n):
        return months[s][-1]/months[s][-1-n]-1
    w={}
    if name=="equal":
        w={s:1/len(group) for s in group}
    elif name=="6040":
        w={"SPY":.6,"AGG":.4}
    elif name in ("spy","btc"):
        w={group[0]:1}
    elif name.startswith("sma"):
        n=int(name[3:])
        w={s:1/len(group) for s in group if months[s][-1]>sum(months[s][-n:])/n}
    elif name=="dual":
        if len(months["SPY"])>=13:
            winner=max(("SPY","EFA"),key=lambda s:momentum(s,12))
            w={winner if momentum("SPY",12)>0 else "AGG":1}
    elif name in ("top2","winner"):
        horizons=(3,6,12) if name=="top2" else (1,3)
        count=2 if name=="top2" else 1
        if len(months[group[0]])>max(horizons):
            pool=group+("GLD","QQQ") if count==2 else group
            scores={s:sum(momentum(s,n) for n in horizons) for s in pool}
            w={s:1/count for s in sorted(scores,key=scores.get,reverse=True)[:count] if scores[s]>0}
    elif name.startswith(("risk","trend","btc3")):
        pool=group[:1] if name=="btc3" else group
        for s in pool:
            if momentum(s,int(name[-1]))>0:
                x=daily[s][-61:]
                vol=stdev(log(b/a) for a,b in zip(x,x[1:]))*sqrt(365)
                w[s]=(min(1,.20/max(vol,1e-9)) if name.startswith("risk") else 1)/len(pool)
    else:
        raise ValueError(name)
    return {s:.98*v for s,v in w.items()}
