from alpha6_data import *
def extra(job):
    symbol,kind=job
    spot=kind=="spot"
    dest=ROOT/f"{symbol}-{kind}-extra.json"
    if dest.exists():return
    t=1609459200000
    end=END if spot else START
    rows=[]
    while t<end:
        base="https://data-api.binance.vision/api/v3/klines" if spot else "https://fapi.binance.com/fapi/v1/"+kind
        fund=kind=="fundingRate"
        url=base+f"?symbol={symbol}USDT&startTime={t}&endTime={end-1}&limit=1000"+("" if fund else "&interval=4h")
        for i in range(4):
            try:
                with urllib.request.urlopen(url,timeout=15) as f:part=json.load(f)
                break
            except OSError:
                if i==3: raise
                time.sleep(2**i)
        if not part:break
        rows+=part
        t=part[-1]["fundingTime"]+1 if fund else part[-1][6]+1
        time.sleep(.3)
    with dest.open("x") as f: json.dump(rows,f)
    print(dest,len(rows),flush=True)
if __name__=="__main__":
    with concurrent.futures.ThreadPoolExecutor(3) as pool:
        list(pool.map(extra,[(s,"spot") for s in COINS[:2]]+[(s,k) for s in COINS for k in ("klines","fundingRate")]))
