"""Matched UTC-hour transfer and a two-venue spread benchmark, 2025 only."""
import json
import numpy as np
import pandas as pd
from alpha3_carry import OUT, hourly
from alpha_panel import COINS, market
from alpha_checks import spot


def transfer(c):
    m = market(c)[0]
    cash = spot(c)
    a,b = [hourly(c,m,cash,v).loc["2025"] for v in ("binance","bybit")]
    raw = json.loads((OUT/"bybit"/c/"premium-index-price-kline.json").read_text())
    prem = pd.Series(list(raw.values()),index=pd.to_datetime([int(k) for k in raw],unit="ms"))
    original = -np.sign(m.rate)*m.premium.rolling(16).mean().abs()
    foreign = -np.sign(b.rate.dropna().reindex(prem.index).ffill())*prem.rolling(16).mean().abs()
    # All training timestamps, fixed thresholds shared across 72 phases.
    lo,hi = original.loc["2024"].quantile([.2,.8])
    rows = []
    for venue,h,signal in [("binance",a,original),("bybit",b,foreign)]:
        held = h.open if "open" in h else h.perp
        y = (held.shift(-72)-held-(h.flow.cumsum().shift(-72)-h.flow.cumsum()))/held*1e4
        turn = 1+held.shift(-72)/held
        s = signal.reindex(h.index).shift(1)
        side = (s>hi).astype(int)-(s<=lo).astype(int)
        net = (side*y-14*turn*side.abs()).where(side!=0)
        for offset in range(72):
            r = net.iloc[offset::72].dropna()
            rows.append(dict(coin=c,venue=venue,offset=offset,n=len(r),mean=r.mean(),
                             noBest=r.sum()-r.max(),worst=r.min()))
    results = []
    for direction in (1,-1):
        # +1 long Binance perpetual and short Bybit, no transfers between venues.
        start = pd.Timestamp("2025-01-01 01:00")
        ix = pd.date_range(start,periods=8065,freq="h")
        left,right = (a,b) if direction==1 else (b,a)
        x,z = left.loc[ix],right.loc[ix]
        if x.perp.isna().any() or z.perp.isna().any():
            raise ValueError("missing perpetual")
        capital = (x.perp.iloc[0]+z.perp.iloc[0])*1.5
        f = (z.flow-x.flow).iloc[1:].sum()
        price = (x.perp-z.perp).iloc[-1]-(x.perp-z.perp).iloc[0]
        cost = (x.perp+z.perp).iloc[[0,-1]].sum()*.0014
        results.append(dict(coin=c,long="binance" if direction==1 else "bybit",
                            fundingBp=f*1e4/capital,basisBp=price*1e4/capital,
                            costBp=cost*1e4/capital,netBp=(f+price-cost)*1e4/capital))
    return rows,results


if __name__=="__main__":
    a,b = map(lambda pair:pd.DataFrame(pair[0]+pair[1]),zip(*(transfer(c) for c in COINS)))
    a.to_csv(OUT/"transfer.csv",index=False)
    b.to_csv(OUT/"spread.csv",index=False)
    print(a.groupby(["coin","venue"])["mean"].agg(["median","min","max",lambda r:(r>0).sum()]))
    print(b)
