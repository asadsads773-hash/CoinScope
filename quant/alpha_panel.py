"""CS-20261213-02. Offline only; all paths explicitly restricted to dev."""
import hashlib
import io
import json
from pathlib import Path
import zipfile

import numpy as np
import pandas as pd
from scipy.stats import t

ROOT = Path("output/alpha02")
GRID = pd.date_range("2022", "2026", inclusive="left", freq="15min")
HORIZONS = (1, 4, 16, 96, 288)
COINS = ("BTCUSDT", "ETHUSDT")


def read(coin, kind):
    parts = []
    for month in pd.period_range("2022-01", "2025-12", freq="M"):
        p = ROOT/"dev"/coin/kind/f"{month}.zip"
        raw = p.read_bytes()
        if hashlib.sha256(raw).hexdigest() != p.with_suffix(".sha256").read_text().strip():
            raise ValueError(p)
        with zipfile.ZipFile(io.BytesIO(raw)) as z:
            name, = z.namelist()
            buf = z.read(name)
        parts.append(pd.read_csv(io.BytesIO(buf), header=None, skiprows=int(not buf[:1].isdigit())))
    d = pd.concat(parts, ignore_index=True)
    if not np.isfinite(d.to_numpy(dtype=float)).all():
        raise ValueError(kind)
    d.index = pd.to_datetime(d[0], unit="ms")
    if kind == "fundingRate":
        if not d.index.floor("8h").equals(GRID[::32]) or not d[1].eq(8).all():
            raise ValueError("funding gaps")
        lag = (d.index - GRID[::32]).total_seconds()
        if lag.max() > 60:
            raise ValueError("settlement lag")
        return d[2].set_axis(GRID[::32]), float(lag.max())
    gaps = GRID.difference(d.index)
    for day in gaps.normalize().unique():
        p = ROOT/"daily"/coin/kind/f"{day:%Y-%m-%d}.zip"
        raw = p.read_bytes()
        if hashlib.sha256(raw).hexdigest() != p.with_suffix(".sha256").read_text().strip():
            raise ValueError(p)
        with zipfile.ZipFile(io.BytesIO(raw)) as z:
            buf = z.read(z.namelist()[0])
        daily = pd.read_csv(io.BytesIO(buf), header=None, skiprows=int(not buf[:1].isdigit()))
        daily.index = pd.to_datetime(daily[0], unit="ms")
        d = pd.concat([d,daily[daily.index.isin(gaps)]]).sort_index()
    if not d.index.equals(GRID.intersection(d.index)) or not (d[6]-d[0]).eq(899999).all():
        raise ValueError(f"timeline: {coin} {kind} {len(d)} {GRID.difference(d.index)[:4]}")
    if not ((d[3] <= d[[1,4]].min(axis=1)) & (d[2] >= d[[1,4]].max(axis=1))).all():
        raise ValueError(kind + " OHLC")
    if kind != "premiumIndexKlines" and d[3].min() <= 0:
        raise ValueError("price")
    if (d[5] < 0).any() or not d[9].between(0,d[5]).all():
        raise ValueError("volume")
    missing = GRID.difference(d.index)
    if len(missing):
        print(coin,kind,missing)
        if kind=="klines" or (kind=="markPriceKlines" and len(missing.intersection(GRID[::32]))):
            raise ValueError("Missing prices for PnL")
    return d.reindex(GRID)


def market(coin):
    k = read(coin, "klines")
    mark = read(coin, "markPriceKlines")
    rate, lag = read(coin, "fundingRate")
    prem = read(coin, "premiumIndexKlines")
    # Settlement at the boundary before new fills. Mark open is an approximation.
    return pd.DataFrame(dict(open=k[1], close=k[4], volume=k[5], buy=k[9], quote=k[7],
                             premium=prem[4], mark=mark[1], rate=rate.reindex(GRID).ffill(),
                             paid=(rate*mark[1]).fillna(0).cumsum())), dict(
        rows=len(k), maxFundingLagSeconds=lag, settlements=len(rate), zeroVolume=int((k[5]==0).sum()),
        maxMarkOpenDeviation=float((k[1]/mark[1]-1).abs().max()))


def factors(m, peer):
    r = np.log(m.close).diff()
    vol = r.rolling(96).std()
    signed = 2*m.buy-m.volume
    flow = signed.rolling(16).sum()/m.volume.rolling(16).sum()
    impulse = r.rolling(16).sum()/(4*vol)
    relative = np.log(m.close/peer.close).diff(96)
    q = m.quote.rolling(16).sum()
    p = m.premium.rolling(16).mean()
    f = pd.DataFrame(dict(flow=flow, absorption=flow*10-impulse, reversal=-impulse,
                          relative=relative, funding=-m.rate, premium=-p,
                          shock=-impulse*(q/q.rolling(672).median()),
                          compression=vol/vol.rolling(672).mean(),
                          crowd=-p*np.sign(m.rate)*np.sign(p),
                          flowChange=flow-flow.shift(16)))
    f = f.replace([np.inf,-np.inf],np.nan)
    trend = r.rolling(672).sum()/(r.rolling(672).std()*np.sqrt(672))
    regime = np.select([trend>1,trend < -1],["up","down"],default="range")
    risk = np.select([impulse.abs()>3, q<q.rolling(672).median()*.3,
                      f.compression>1.3, f.compression<.75],
                     ["extreme","thin","expansion","contraction"],default="normal")
    return f, regime, risk


def labels(m,h):
    entry = m.open.shift(-2)
    exit_price = m.open.shift(-2-h)
    funding = m.paid.shift(-2-h)-m.paid.shift(-2)
    return 10000*(exit_price-entry-funding)/entry, 1+exit_price/entry


def observable(m,h):
    # Label availability only. A missing fill is never credited as a return.
    return (m.volume.shift(-2)>0) & (m.volume.shift(-2-h)>0)


def robust(x):
    # Influence of conditional mean difference, clustered in weeks with HAC lags.
    hi,lo = x.q.eq(4),x.q.eq(0)
    if min(hi.sum(),lo.sum()) < 5:
        return np.nan, 1.
    a,b = x.y[hi].mean(), x.y[lo].mean()
    u = hi*(x.y-a)/hi.sum()-lo*(x.y-b)/lo.sum()
    w = u.resample("7D").sum().to_numpy()
    var = w@w + sum(2*(1-i/5)*(w[i:]@w[:-i]) for i in range(1,5))
    return a-b, float(2*t.sf(abs(a-b)/np.sqrt(var),len(w)-1)) if var>0 else 1.


def holm(values):
    order = np.argsort(values)
    out = np.ones(len(order))
    out[order] = np.minimum(1,np.maximum.accumulate(np.array(values)[order]*np.arange(len(order),0,-1)))
    return out


def diagnostic(x, direction):
    spread,prob = robust(x)
    side = direction*(x.q.eq(4).astype(int)-x.q.eq(0).astype(int))
    trades = x.loc[side!=0]
    gross = (side*x.y).loc[trades.index]
    means = x.groupby("q").y.mean().reindex(range(5))
    return dict(n=len(x), ic=x.f.corr(x.y), rank=x.f.corr(x.y,method="spearman"),
                spread=spread, p=prob, count=len(gross), gross=gross.mean(),
                base=(gross-7*trades.turn).mean(), stress=(gross-14*trades.turn).mean(),
                **{f"q{i}":v for i,v in means.items()})


def scan(coin,m,peer):
    f,regime,risk = factors(m,peer)
    train = f.loc[:"2024"].dropna()
    train.corr(method="spearman").to_csv(ROOT/f"{coin}-corr.csv")
    rows, subgroups, blends = [], [], []
    for h in HORIZONS:
        y, turn = labels(m,h)
        end = m.index.shift(h+2, freq="15min")
        mask = (np.arange(len(m))%h==0) & (end.year==m.index.year) & f.notna().all(axis=1)
        mask &= observable(m,h).to_numpy()
        frame = f[mask]
        a = frame.index.year < 2025
        # Fixed signed economic hypotheses. All quantile cutoffs use development only.
        votes = {}
        for key in f:
            cuts = frame.loc[a,key].quantile([.2,.4,.6,.8]).values
            q = np.searchsorted(cuts,frame[key],side="left")
            x = pd.DataFrame(dict(f=frame[key],q=q,y=y[mask],turn=turn[mask],
                                  trend=regime[mask],risk=risk[mask]))
            spread,_ = robust(x[a])
            sign = 1 if spread>=0 else -1
            votes[key] = sign*((q==4).astype(int)-(q==0).astype(int))
            row = dict(coin=coin,h=h,key=key,sign=sign)
            for name,part in (("dev",x[a]),("val",x[~a])):
                row.update({name+"_"+k:v for k,v in diagnostic(part,sign).items()})
            for year,part in x.groupby(x.index.year):
                row[str(year)] = robust(part)[0]
                row[f"ic{year}"] = part.f.corr(part.y)
            for axis in ("trend","risk"):
                for state,g in x[~a].groupby(axis):
                    subgroups.append(dict(coin=coin,h=h,key=key,state=state,**diagnostic(g,sign)))
            rows.append(row)
        v = pd.DataFrame(votes,index=frame.index)
        # Equal votes versus one vote per correlated group, order fixed before validation.
        corr = frame[a].corr(method="spearman").abs()
        keep = []
        for key in f:
            if all(corr.loc[key,j]<.65 for j in keep):
                keep.append(key)
        agree = v.mean(axis=1)
        filtered = v[keep].mean(axis=1)
        score = (frame-frame[a].median())/frame[a].std()
        signs = pd.Series({r["key"]:r["sign"] for r in rows if r["h"]==h})
        # Lag rolling evidence by a full holding interval plus execution delay.
        edge = v.mul(y[v.index],axis=0).shift(1+int(np.ceil(2/h))).rolling(60).mean()
        dynamic = np.sign((v*edge.clip(lower=0)).sum(axis=1))
        schemes = dict(equal=np.sign(agree),filtered=np.sign(filtered),dynamic=dynamic,
                       score=np.sign((score.clip(-3,3)*signs).mean(axis=1)),
                       abstain=np.sign(filtered)*(filtered.abs()>=.3))
        for name,side in schemes.items():
            s = side[~a]
            net = s*y[s.index]-14*s.abs()*turn[s.index]
            path = np.r_[0,net.cumsum()]
            blends.append(dict(coin=coin,h=h,name=name,retained=",".join(keep),
                               trades=int(s.abs().sum()),stressTotalBp=net.sum(),
                               stressPerTrade=net.sum()/max(1,s.abs().sum()),
                               drawdownBp=max(np.maximum.accumulate(path)-path)))
    return rows,subgroups,blends


def main():
    markets,quality = {},{}
    for coin in COINS:
        markets[coin],quality[coin] = market(coin)
    (ROOT/"quality.json").write_text(json.dumps(quality,indent=2))
    parts = [scan(c,markets[c],markets[COINS[1-i]]) for i,c in enumerate(COINS)]
    table,groups,blends = [pd.DataFrame(a+b) for a,b in zip(*parts)]
    for name in ("dev","val"):
        table[name+"_holm"] = holm(table[name+"_p"])
    table["passed"] = ((table.dev_holm<.05)&(table.val_holm<.05)&(table.dev_stress>0)&
                       (table.val_stress>0)&table[[str(y) for y in range(2022,2026)]]
                       .mul(table.sign,axis=0).gt(0).all(axis=1))
    for name,data in (("scan",table),("states",groups),("blends",blends)):
        data.to_csv(ROOT/(name+".csv"),index=False)
    print(quality, table.passed.sum())


if __name__ == "__main__":
    main()
