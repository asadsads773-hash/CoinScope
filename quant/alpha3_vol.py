"""Deribit DVOL vs subsequent realized volatility, not replicating a traded option."""
from pathlib import Path
from datetime import datetime,timezone
import json
import sys
import urllib.request

ROOT = Path("output/alpha03/dvol")


def stamp(y):
    return int(datetime(y,1,1,tzinfo=timezone.utc).timestamp()*1000)


def download():
    ROOT.mkdir(exist_ok=True,parents=True)
    for coin in ("BTC","ETH"):
        for year in range(2022,2026):
            p = ROOT/f"{coin}-{year}.json"
            if p.exists():
                continue
            url = ("https://www.deribit.com/api/v2/public/get_volatility_index_data?"
                   f"currency={coin}&start_timestamp={stamp(year)}&end_timestamp={stamp(year+1)-1}&resolution=1D")
            raw = urllib.request.urlopen(url,timeout=15).read()
            data = json.loads(raw)["result"]["data"]
            if [r[0] for r in data]!=list(range(stamp(year),stamp(year+1),86400000)):
                raise ValueError((coin,year,len(data)))
            p.write_bytes(raw)


def study():
    import numpy as np
    import pandas as pd
    from alpha_panel import COINS, read
    from alpha3_crowd import bootstrap
    rows=[]
    for coin in COINS:
        px = read(coin,"klines")[1]
        for year in range(2022,2026):
            data = json.loads((ROOT/f"{coin[:3]}-{year}.json").read_bytes())["result"]["data"]
            for t,_,_,_,iv in data[::30]:
                start = pd.Timestamp(t,unit="ms")+pd.Timedelta(hours=25)
                end = start+pd.Timedelta(days=30)
                if end.year!=year:
                    continue
                prices = px.loc[start:end]
                if len(prices)!=2881 or not 0<iv<1000:
                    raise ValueError(start)
                rv = np.sqrt(np.square(np.diff(np.log(prices))).sum()*365/30)*100
                rows.append(dict(coin=coin,year=year,start=start,iv=iv,rv=rv,gap=iv-rv,variance=iv**2-rv**2))
    frame = pd.DataFrame(rows)
    frame.to_csv(ROOT/"windows.csv",index=False)
    print(frame.groupby(["coin","year"])[["iv","rv","gap","variance"]].mean())
    for coin,d in frame.groupby("coin"):
        print(coin,len(d),d.gap.mean(),bootstrap(d.gap),d.variance.mean(),bootstrap(d.variance))


if __name__=="__main__":
    download() if "fetch" in sys.argv else study()
