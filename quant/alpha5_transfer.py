from alpha5_data import OUT
import urllib.request,json,sys
from datetime import datetime,timezone


def fetch():
    start=1441065600
    end=1546300800
    rows=[]
    while start<end:
        stop=min(start+86400*1000,end)
        url=f"https://www.bitstamp.net/api/v2/ohlc/btcusd/?step=86400&limit={(stop-start)//86400}&start={start}&end={stop-1}"
        data=json.load(urllib.request.urlopen(url,timeout=12))["data"]["ohlc"]
        if [int(x["timestamp"]) for x in data]!=list(range(start,stop,86400)):
            raise ValueError("incomplete USD daily candles")
        rows.extend(data)
        start=stop
    with (OUT/"bitstamp.json").open("x") as f:
        json.dump(rows,f)


def run():
    from alpha5_compare import data,CRYPTO,replay,bootstrap
    from alpha5_allocation import allocation
    import numpy as np
    import pandas as pd
    raw=pd.DataFrame(json.loads((OUT/"bitstamp.json").read_bytes()))
    raw.index=pd.to_datetime(raw.timestamp.astype(int),unit="s")
    if not (raw.volume.astype(float)>0).all():
        raise ValueError("zero volume")
    o,c=data(CRYPTO)
    sets=[(raw[["open"]].astype(float),raw[["close"]].astype(float),2016,2018),
          (o.iloc[:,:1],c.iloc[:,:1],2019,2022),(o.iloc[:,:1],c.iloc[:,:1],2023,2025)]
    rows=[]
    for op,cl,a,b in sets:
        sel=(cl.index.year>=a)&(cl.index.year<=b)
        orders={}
        for t,g in cl.loc[sel].groupby(cl.loc[sel].index.to_period("M")):
            daily={"BTCUSDT":cl[cl.index<g.index[0]].iloc[-61:,0].tolist()}
            orders[g.index[1]]=np.array([allocation("volBTC",{},daily)["BTCUSDT"]])
        for bp in [14,28]:
            model,r=replay(op.loc[sel],cl.loc[sel],orders,bp)
            for n,w in [("volBTC",None),("fixedDev",.3009),("matchedPost",model["exposure"]),("full",.98)]:
                trial=orders if w is None else {day:np.array([w]) for day in orders}
                result,base=replay(op.loc[sel],cl.loc[sel],trial,bp)
                low,high,p=bootstrap(r-base)
                rows.append(dict(year=a,bps=bp,name=n,**result,volLow=low,volHigh=high,p=p))
    d=pd.DataFrame(rows)
    d.to_csv(OUT/"transfer.csv",index=False)
    print(d.query("bps==28")[["year","name","annual","dd","exposure","volLow","volHigh","p"]].round(4))


if __name__=="__main__":
    if "fetch" in sys.argv:
        fetch()
    else:
        run()
