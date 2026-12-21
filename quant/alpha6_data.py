from pathlib import Path
import urllib.request,json,time,concurrent.futures,hashlib
ROOT=Path("output/alpha06")
COINS="BTC ETH SOL XRP BNB ADA LTC LINK DOGE BCH".split()
START,END=1640995200000,1767225600000
def fetch(pair):
    coin,kind=pair
    fund=kind=="fundingRate"
    dest=ROOT/f"{coin}-{kind}.json"
    if not dest.exists():
        rows=[]
        t=START
        while t<END:
            url=f"https://fapi.binance.com/fapi/v1/{kind}?symbol={coin}USDT&startTime={t}&endTime={END-1}&limit="+("1000" if fund else "1500&interval=4h")
            for retry in range(4):
                try:
                    with urllib.request.urlopen(url,timeout=15) as f:
                        part=json.load(f)
                    break
                except OSError:
                    if retry==3: raise
                    time.sleep(3*2**retry)
            if not part:break
            rows.extend(part)
            t=part[-1]["fundingTime"]+1 if fund else part[-1][6]+1
            time.sleep(.35)
        with dest.open("x") as f:json.dump(rows,f)
    print(dest,hashlib.sha256(dest.read_bytes()).hexdigest(),flush=True)
if __name__=="__main__":
    with concurrent.futures.ThreadPoolExecutor(3) as pool:
        list(pool.map(fetch,[(s,k) for s in COINS for k in ("klines","fundingRate")]))
