"""Non-overlapping 72h component audit. No imports from the held-out period."""
import numpy as np
import pandas as pd
from alpha_panel import market, factors, holm, COINS, ROOT, labels, observable
from alpha3_carry import OUT

SEED = 20261213


def metrics(coin):
    cols = ["create_time","sum_open_interest","count_long_short_ratio"]
    parts = [pd.read_csv(p,usecols=cols) for p in sorted((ROOT/"oi"/coin).glob("202[45]-*.zip"))
             if int(p.stem[-2:])<=28]
    d = pd.concat(parts)
    d.index = pd.to_datetime(d.pop("create_time"))
    if not d.index.is_unique:
        raise ValueError("duplicate timestamp")
    return np.log(d.where(d>0))


def panel(m,peer,oi):
    f,trend,risk = factors(m,peer)
    y,cost = labels(m,288)
    lag = oi.reindex(m.index-pd.Timedelta(minutes=30)).set_axis(m.index)
    d = f[["crowd","reversal","flow","funding","premium","compression","relative"]].copy()
    d["sign"] = -np.sign(m.rate)
    d["magnitude"] = d.premium.abs()
    d["oi"] = lag.sum_open_interest.diff(16)
    d["ratio"] = lag.count_long_short_ratio
    d["volume"] = np.log(m.quote.rolling(16).sum().where(lambda x:x>0))
    cols = list(d)
    d["turn"] = cost
    d["y"] = y
    d["trend"] = trend
    d["risk"] = risk
    # Same global origin as CS-02. Exit strictly before the year boundary.
    good = (m.index.year==m.index.shift(290,freq="15min").year)&observable(m,288).values
    d = d.iloc[np.flatnonzero(good & (np.arange(len(m))%288==0))]
    return d.loc["2024":"2025"].dropna(),cols


def ridge(train,test,cols):
    a,b = train[cols],test[cols]
    mu,s = a.mean(),a.std().replace(0,1)
    x,z = ((a-mu)/s).to_numpy(), ((b-mu)/s).to_numpy()
    w = np.linalg.solve(x.T@x+10*np.eye(len(cols)),x.T@(train.y-train.y.mean()))
    return x@w+train.y.mean(),z@w+train.y.mean()


def bootstrap(delta):
    x = np.asarray(delta)
    starts = np.random.default_rng(SEED).integers(len(x), size=(10000,(len(x)+3)//4,1))
    means = x[(starts+np.arange(4))%len(x)].reshape(10000,-1)[:,:len(x)].mean(axis=1)
    p = (1+np.sum(np.abs(means-x.mean())>=abs(x.mean())))/10001
    return *np.quantile(means,[.025,.975]),p


def research(coin,d,cols):
    a,b = d.loc["2024"],d.loc["2025"]
    specs = {"full":cols,**{"omit_"+c:[j for j in cols if j!=c] for c in cols}}
    paths = {}
    for name,keys in specs.items():
        fit,score = ridge(a,b,keys)
        lo,hi = np.quantile(fit,[.2,.8])
        paths[name] = (score>hi).astype(int)-(score<=lo).astype(int)
        if name=="full":
            paths["costGate"] = paths[name]*(abs(score)>28)
    for k in ["crowd","sign","magnitude","reversal","premium","funding"]:
        lo,hi = a[k].quantile([.2,.8])
        paths[k] = (b[k]>hi).astype(int)-(b[k]<=lo).astype(int)
    # Direct funding-sign ablation does not require artificial quantiles on ties.
    paths["sign"] = b.sign
    returns = {name:side*b.y-14*np.abs(side)*b.turn for name,side in paths.items()}
    details = pd.DataFrame(returns)
    details[["trend","risk","y","turn"]] = b[["trend","risk","y","turn"]]
    details.to_csv(OUT/f"{coin}-episodes.csv")
    result = []
    for name,r in returns.items():
        delta = returns["full"]-r if name.startswith("omit_") else r
        low,high,p = bootstrap(delta)
        n = int((r!=0).sum())
        result.append(dict(coin=coin,name=name,sample=len(r),trades=n,stressBp=r.sum(),
                           perTrade=r.sum()/n if n else None,withoutBest=r.sum()-max(0,r.max()),
                           worst=r.min(),testMean=delta.mean(),low=low,high=high,p=p))
    return result


if __name__=="__main__":
    markets = [market(c)[0] for c in COINS]
    rows = []
    for i,c in enumerate(COINS):
        data,cols = panel(markets[i],markets[1-i],metrics(c))
        rows.extend(research(c,data,cols))
    out = pd.DataFrame(rows)
    out["holm"] = holm(out.p)
    out.to_csv(OUT/"crowd.csv",index=False)
