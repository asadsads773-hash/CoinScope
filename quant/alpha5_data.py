"""Public daily history, no requests beyond 2025. Never overwrite a frozen response."""
import datetime as dt
import hashlib
import json
from pathlib import Path
import time
import urllib.request

OUT=Path("output/alpha05")
ETF="SPY EFA IEF VNQ DBC GLD QQQ AGG".split()
CRYPTO=["BTCUSDT","ETHUSDT"]


def candles(symbol,start,end):
    url=("https://data-api.binance.vision/api/v3/klines?"
         f"symbol={symbol}&interval=1d&startTime={start}&endTime={end-1}&limit=1000")
    with urllib.request.urlopen(url,timeout=12) as res:
        data=json.load(res)
    if not data or data[0][0]!=start or data[-1][6]>=end:
        raise ValueError(symbol)
    return data


def chart(symbol,start,end):
    url=(f"https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?period1={start}"
         f"&period2={end}&interval=1d&events=div%2Csplits")
    req=urllib.request.Request(url,headers={"User-Agent":"CoinScope research contact local"})
    with urllib.request.urlopen(req,timeout=15) as response:
        raw=response.read()
    result=json.loads(raw)["chart"]["result"][0]
    if result["meta"]["symbol"]!=symbol or not result["timestamp"]:
        raise ValueError(symbol)
    return raw,result


if __name__=="__main__":
    (OUT/"daily").mkdir(parents=True,exist_ok=True)
    for symbol in ETF+CRYPTO:
        path=OUT/"daily"/(symbol+".json")
        if path.exists():
            continue
        for i in range(3):
            try:
                if symbol in CRYPTO:
                    rows=[]
                    start=1504224000000
                    while start<1767225600000:
                        rows.extend(candles(symbol,start,1767225600000))
                        start=rows[-1][6]+1
                    path.write_text(json.dumps(rows))
                    print(symbol,len(rows),flush=True)
                    break
                raw,r=chart(symbol,1167609600 if symbol in ETF else 1504224000,1767225600)
                if max(r["timestamp"])>=1767225600:
                    raise ValueError("outside development")
                path.write_bytes(raw)
                print(symbol,len(r["timestamp"]),hashlib.sha256(raw).hexdigest(),flush=True)
                break
            except Exception as exc:
                if i==2 or getattr(exc,"code",0)==429:
                    raise
                time.sleep(2**i)
        time.sleep(.5)
