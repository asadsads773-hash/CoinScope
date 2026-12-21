"""Adversarial DVOL checks. Overlapping phases are never pooled as independent."""
import numpy as np
import pandas as pd
import json
from alpha3_vol import ROOT
from alpha_panel import COINS, read, holm
from alpha_checks import spot
from alpha3_crowd import bootstrap


def study():
    tests, offsets = [], []
    for coin in COINS:
        prices = read(coin,"klines")[1]
        venue = spot(coin)
        for label, series, step in [("perp15",prices,96),("perp1h",prices.iloc[::4],24),
                                    ("spot1h",venue,24),("perp1d",prices.iloc[::96],1)]:
            days = 30*step
            variance = np.log(series).diff().pow(2).rolling(days).sum().shift(-days)*365/30*10000
            segments = []
            for year in range(2022,2026):
                data = json.loads((ROOT/f"{coin[:3]}-{year}.json").read_bytes())["result"]["data"]
                for i,(t,_,_,_,iv) in enumerate(data):
                    start = pd.Timestamp(t,unit="ms")+pd.Timedelta(hours=48 if step==1 else 25)
                    if (start+pd.Timedelta(days=30)).year!=year:
                        continue
                    v = variance.get(start,np.nan)
                    if np.isfinite(v):
                        segments.append(dict(year=year,offset=i%30,gap=iv-np.sqrt(v),variance=iv**2-v))
            d = pd.DataFrame(segments)
            for off,g in d.groupby("offset"):
                offsets.append(dict(coin=coin,series=label,offset=off,n=len(g),gap=g.gap.mean(),
                                    variance=g.variance.mean(),worst=g.variance.min()))
                if off:
                    continue
                for key in ("gap","variance"):
                    a = g[key]
                    lo,hi,p = bootstrap(a)
                    tests.append(dict(coin=coin,series=label,kind=key,n=len(a),mean=a.mean(),lo=lo,hi=hi,p=p,
                                      withoutBest=(a.sum()-a.max())/(len(a)-1),worst=a.min()))
    table = pd.DataFrame(tests)
    table["holm16"] = holm(table.p)
    table.to_csv(ROOT/"audit.csv",index=False)
    pd.DataFrame(offsets).to_csv(ROOT/"offsets.csv",index=False)
    print(table.round(4).to_string(index=False))
    print(pd.DataFrame(offsets).groupby(["coin","series"]).variance.agg(["min","median","max",lambda x:(x>0).sum()]))


if __name__=="__main__":
    study()
