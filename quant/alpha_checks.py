"""Falsification checks on development and temporal validation only."""
import hashlib
import numpy as np
import pandas as pd
from alpha_panel import ROOT, GRID, COINS, market, factors, labels, observable


def phase(coin, m, other):
    f, _, _ = factors(m,other)
    y,turn = labels(m,288)
    rows = []
    for key in (["reversal"] if coin==COINS[0] else ["relative","crowd"]):
        for offset in range(0,288,4):
            ix = np.arange(offset,len(m)-290,288)
            ix = ix[(m.index.year[ix]==m.index.year[ix+290]) & f.notna().all(axis=1).values[ix]
                    & observable(m,288).values[ix]]
            sample = f[key].iloc[ix]
            low,high = sample.loc[:"2024"].quantile([.2,.8])
            signal = (sample>high).astype(int)-(sample<=low).astype(int)
            s = signal.loc["2025"]
            net = (s*y[s.index]-14*s.abs()*turn[s.index])[s!=0]
            rows.append(dict(coin=coin,key=key,offsetHours=offset//4,n=len(net),meanBp=net.mean(),
                             worst=net.min(),noBest=net.sum()-net.max()))
    return rows


def spot(coin):
    pieces = []
    for month in pd.period_range("2022-01","2025-12",freq="M"):
        path = ROOT/"spot"/coin/f"{month}.zip"
        if hashlib.sha256(path.read_bytes()).hexdigest()!=path.with_suffix(".sha256").read_text():
            raise ValueError(path)
        raw = pd.read_csv(path,header=None)
        unit = "us" if month.year>=2025 else "ms"
        raw.index = pd.to_datetime(raw[0],unit=unit)
        if not ((raw[3]>0)&(raw[3]<=raw[1])&(raw[1]<=raw[2])&(raw[5]>=0)).all():
            raise ValueError(path)
        pieces.append(raw[[1,5]])
    frame = pd.concat(pieces)
    if not frame.index.equals(GRID[::4].intersection(frame.index)):
        raise ValueError("spot ordering")
    print(coin,"missing spot hours",len(GRID[::4])-len(frame))
    return frame[1].where(frame[5]>0)


def carry(coin,m):
    cash = spot(coin)
    records = []
    # Unlevered reserve equal to initial gross notional. Enter 01 UTC after settlement.
    for year in range(2022,2026):
        for days in (28,84,336):
            times = pd.date_range(f"{year}-01-01 01:00", f"{year}-12-31 23:00",freq=f"{days}D")
            for start,end in zip(times,times[1:]):
                idx = pd.date_range(start,end,freq="1D")
                s = cash.reindex(idx)
                p = m.open.reindex(idx)
                if s.isna().any() or (m.volume.reindex(idx)<=0).any():
                    raise ValueError("missing spot/perp observations")
                capital = s.iloc[0]+p.iloc[0]
                payments = m.paid[idx]-m.paid[start]
                basis = s-s.iloc[0]-p+p.iloc[0]
                cost = (capital+s+p)/capital
                path = (payments+basis)/capital*10000-14*cost
                values = np.r_[0.,path.to_numpy()]
                past = m.rate.loc[:start].iloc[::32].tail(21)
                records.append(dict(coin=coin,year=year,days=days,start=start,
                    active=len(past)==21 and past.mean()>0,
                    fundingBp=payments.iloc[-1]/capital*10000,basisBp=basis.iloc[-1]/capital*10000,
                    baseBp=path.iloc[-1]+7*cost.iloc[-1],stressBp=path.iloc[-1],
                    hurdleBp=path.iloc[-1]-300*days/365,drawdownBp=max(np.maximum.accumulate(values)-values)))
    return records


def same_units(c,m):
    cash = spot(c)
    rows = []
    for year in range(2022,2026):
        start = pd.Timestamp(year,1,1,1)
        end = start + pd.Timedelta(days=336)
        capital = cash[start]+m.open[start]
        funding = (m.paid[end]-m.paid[start])/capital*10000
        basis = (cash[end]-cash[start]-m.open[end]+m.open[start])/capital*10000
        for days in (28,84,336):
            t = pd.date_range(start,end,freq=f"{days}D")
            gross = cash.reindex(t)+m.open[t]
            if gross.isna().any():
                raise ValueError("missing rebalance")
            cost = 14*(2*gross.sum()-gross.iloc[0]-gross.iloc[-1])/capital
            rows.append(dict(coin=c,year=year,days=days,funding=funding,basis=basis,
                             cost=cost,net=funding+basis-cost,hurdle=funding+basis-cost-300*336/365))
    return rows


if __name__=="__main__":
    markets = [market(c)[0] for c in COINS]
    phases = pd.DataFrame([x for i,c in enumerate(COINS) for x in phase(c,markets[i],markets[1-i])])
    phases.to_csv(ROOT/"phase.csv", index=False)
    pd.DataFrame([x for c,m in zip(COINS,markets) for x in carry(c,m)]).to_csv(ROOT/"carry.csv",index=False)
    pd.DataFrame([x for c,m in zip(COINS,markets) for x in same_units(c,m)]).to_csv(ROOT/"turnover.csv",index=False)
