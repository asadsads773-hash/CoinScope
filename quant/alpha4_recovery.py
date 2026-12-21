"""Recoveries from intense selling, no liquidation labels."""
import numpy as np
import pandas as pd
from alpha_panel import read, market, labels, observable, COINS
from alpha4_fetch import ROOT


def events(m,low,high):
    depth = np.log(m.open/low)
    vol = np.log(m.close).diff().rolling(96).std().shift()
    active = m.quote > 2*m.quote.rolling(96).median().shift()
    hit = (depth>=3*vol)&active
    rec = m.close >= low+.75*(high-low)
    y,turn = labels(m,16)
    rows=[]
    for name,test in (("sweep",hit),("recover",hit&rec)):
        next_free=0
        for i in np.flatnonzero(test):
            if i<next_free or i+18>=len(m) or m.index[i].year!=m.index[i+18].year:
                continue
            next_free=i+18
            if min(m.volume.iat[i+2],m.volume.iat[i+18])<=0:
                continue
            rows.append(dict(name=name,t=m.index[i],year=m.index[i].year,grossWithFunding=y.iat[i],
                             stress=y.iat[i]-14*turn.iat[i],base=y.iat[i]-7*turn.iat[i]))
    return pd.DataFrame(rows)


if __name__=="__main__":
    parts=[]
    for c in COINS:
        k=read(c,"klines")
        parts.append(events(market(c)[0],k[3],k[2]).assign(coin=c))
    d=pd.concat(parts)
    d.to_csv(ROOT/"recovery.csv",index=False)
    print(d.groupby(["coin","name",d.year.eq(2025)]).stress.agg(["size","mean","min"]))
