"""Risk matched controls for the screened strategies."""
from math import log,sqrt
from statistics import stdev
from alpha5_signals import target


def allocation(k,monthly,daily):
    if k in ("top2band","risk3band"):
        return target(k[:-4],monthly,daily)
    if k in ("volOnly","volBTC"):
        syms=["BTCUSDT"] if k=="volBTC" else ["BTCUSDT","ETHUSDT"]
        weights={}
        for s in syms:
            series=daily[s][-61:]
            risk=stdev(log(b/a) for a,b in zip(series,series[1:]))*sqrt(365)
            weights[s]=.98*min(1,.2/max(risk,1e-8))/len(syms)
        return weights
    if k.startswith("inverse") or k=="thirds":
        w={}
        for s in ["SPY","IEF","GLD"]:
            n=60 if k=="thirds" else int(k[7:])
            x=daily[s][-n-1:]
            w[s]=1 if k=="thirds" else 1/max(stdev(log(b/a) for a,b in zip(x,x[1:])),1e-8)
        return {s:.98*v/sum(w.values()) for s,v in w.items()}
    return target(k,monthly,daily)
