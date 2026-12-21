"""Quarterly Binance contract vs spot, paired hourly trade prices."""
import calendar
from concurrent.futures import ThreadPoolExecutor
from datetime import date
import hashlib,json,sys,time,urllib.request
from pathlib import Path

ROOT = Path("output/alpha04/futures")


def jobs():
    for y in range(2022,2026):
        for m in (3,6,9,12):
            day = max(r[4] for r in calendar.monthcalendar(y,m))
            expiry = date(y,m,day)
            for coin in ("BTCUSDT","ETHUSDT"):
                yield coin,expiry


def download(job):
    coin,expiry = job
    code = coin+"_"+expiry.strftime("%y%m%d")
    for m in (expiry.month-1,expiry.month):
        name = f"{code}-1h-{expiry.year}-{m:02}.zip"
        p = ROOT/name
        url = f"https://data.binance.vision/data/futures/um/monthly/klines/{code}/1h/{name}"
        if p.exists():
            continue
        for retry in range(3):
            try:
                raw = urllib.request.urlopen(url,timeout=12).read()
                checksum = urllib.request.urlopen(url+".CHECKSUM",timeout=12).read().decode().split()[0]
                if hashlib.sha256(raw).hexdigest()!=checksum:
                    raise ValueError("hash")
                p.with_suffix(".sha256").write_text(checksum)
                p.write_bytes(raw)
                break
            except Exception as e:
                if retry==2:
                    print(name,str(e),flush=True)
                time.sleep(retry+1)


def study():
    import pandas as pd
    import numpy as np
    from alpha_checks import spot
    from alpha3_crowd import bootstrap
    rows = []
    cash = {c:spot(c) for c in ("BTCUSDT","ETHUSDT")}
    for coin,expiry in jobs():
        code = coin+"_"+expiry.strftime("%y%m%d")
        files = sorted(ROOT.glob(code+"*.zip"))
        if len(files)!=2:
            rows.append(dict(code=code,reason="archive"))
            continue
        for p in files:
            if hashlib.sha256(p.read_bytes()).hexdigest()!=p.with_suffix(".sha256").read_text():
                raise ValueError(p)
        d = pd.concat([pd.read_csv(p) for p in files])
        d.index = pd.to_datetime(d.iloc[:,0],unit="ms")
        end = pd.Timestamp(expiry)+pd.Timedelta(hours=8)-pd.Timedelta(days=1)
        start = end-pd.Timedelta(days=28)
        ix = pd.date_range(start,end,freq="h")
        f = d.iloc[:,1].reindex(ix)
        s = cash[coin].reindex(ix)
        if f.isna().any() or s.isna().any() or (d.iloc[:,5].reindex([start,end])<=0).any():
            rows.append(dict(code=code,reason="price"))
            continue
        capital = s.iloc[0]+1.5*f.iloc[0]
        gross = s-s.iloc[0]-f+f.iloc[0]
        turnover = s+f+s.iloc[0]+f.iloc[0]
        nav = (gross-.0014*turnover)/capital*1e4
        rows.append(dict(code=code,coin=coin,reason="ok",start=start,capital=capital,
                         grossBp=gross.iloc[-1]/capital*10000,costBp=.0014*turnover.iloc[-1]/capital*1e4,
                         baseBp=(gross.iloc[-1]-.0007*turnover.iloc[-1])/capital*1e4,
                         netBp=nav.iloc[-1],after3=nav.iloc[-1]-300*28/365,dd=max(nav.cummax().clip(lower=0)-nav),
                         marginMin=2.5*f.iloc[0]-1.01*f.max()-.0014*(s.iloc[0]+f.iloc[0]),
                         breakeven=gross.iloc[-1]/turnover.iloc[-1]*10000))
    table = pd.DataFrame(rows)
    table.to_csv(ROOT/"results.csv",index=False)
    print(table.reason.value_counts())
    for coin,d in table.groupby("coin"):
        print(coin,len(d),d.netBp.mean(),d.after3.mean(),d.netBp.min(),bootstrap(d.after3))


if __name__=="__main__":
    ROOT.mkdir(parents=True,exist_ok=True)
    if "fetch" in sys.argv:
        with ThreadPoolExecutor(3) as pool:
            list(pool.map(download,jobs()))
    else:
        study()
