"""Bybit 2025 + 28 days warmup. Separate venue falsification only."""
from alpha6_data import *
D=ROOT/"bybit"
a=1735689600000-28*86400000
def load(pair):
    s,kind=pair
    path=D/(s+kind.replace("/","-")+".json")
    if path.exists():return
    end=END-1
    rates=kind=="funding/history"
    out={}
    while end>=a:
        url=f"https://api.bybit.com/v5/market/{kind}?category=linear&symbol={s}USDT&"+(
            f"endTime={end}&limit=200" if rates else f"interval=240&end={end}&limit=1000")
        for i in range(4):
            try:
                with urllib.request.urlopen(url,timeout=12) as resp: obj=json.load(resp)
                if obj["retCode"]:raise OSError(obj["retMsg"])
                break
            except OSError:
                if i==3:raise
                time.sleep(2**i)
        rows=obj["result"]["list"]
        assert rows
        d={int(y["fundingRateTimestamp"] if rates else y[0]):float(y["fundingRate"] if rates else y[1]) for y in rows}
        assert max(d)<=end and not set(d)&set(out)
        out.update(d)
        end=min(d)-1
        time.sleep(.3)
    with path.open("x") as f:json.dump({k:v for k,v in out.items() if k>=a},f)

def check():
    from alpha6 import pd,simulate,stats
    from alpha6_audit import carry
    def frame(kind):
        obj={s:{int(t):v for t,v in json.loads((D/(s+kind+".json")).read_bytes()).items()} for s in COINS}
        df=pd.DataFrame(obj).sort_index()
        df.index=pd.to_datetime(df.index,unit="ms")
        return df
    p,m,r=map(frame,["kline","mark-price-kline","funding-history"])
    assert p.index.equals(pd.date_range("2024-12-04","2026",freq="4h",inclusive="left"))
    assert m.index.equals(p.index) and p.min().min()>0 and not (p.isna()|m.isna()).any().any()
    for s in COINS:
        ix=r[s].dropna().index
        assert ix[0]==p.index[0] and ix[-1]>=p.index[-2] and ix.to_series().diff().max()<=pd.Timedelta(hours=8)
    assert r.index.isin(p.index).all()
    r=r.reindex(p.index).fillna(0)
    x=-r.rolling(168).sum().shift()
    b=carry(x[(x.index.hour==4)&(x.index.day_of_week==0)])
    rows=[]
    for w in [1,.5]:
        for bp in [14,28]:
            h=simulate(p.loc["2025"],(m*r).loc["2025"],b*w,bp/10000)
            rows.append(dict(w=w,bp=bp,**stats(h)))
    pd.DataFrame(rows).to_csv(ROOT/"transfer.csv",index=False)

if __name__=="__main__":
    import sys
    if "--check" in sys.argv:check()
    else:
        D.mkdir(exist_ok=True)
        with concurrent.futures.ThreadPoolExecutor(3) as pool:
            list(pool.map(load,[(s,k) for s in COINS for k in ["kline","mark-price-kline","funding/history"]]))
