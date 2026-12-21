"""Read only public 2025 Bybit linear settlement and mark observations."""
import json
import time
from pathlib import Path
import urllib.request
from concurrent.futures import ThreadPoolExecutor

ROOT = Path("output/alpha03/bybit")
START, END = 1735689600000, 1767225600000


def capture(job):
    coin, kind = job
    rate = kind == "funding/history"
    step = 28800000 if rate else 900000 if kind.startswith("premium") else 3600000
    size = 200 if rate else 1000
    key = "endTime" if rate else f"interval={step//60000}&end"
    end = END
    rows = {}
    while end>START:
        p = ROOT/coin/kind/f"{end}.json"
        p.parent.mkdir(parents=True,exist_ok=True)
        url = f"https://api.bybit.com/v5/market/{kind}?category=linear&symbol={coin}&{key}={end-1}&limit={size}"
        for i in range(4):
            try:
                data = p.read_bytes() if p.exists() else urllib.request.urlopen(url,timeout=12).read()
                obj = json.loads(data)
                if obj["retCode"] or not obj["result"]["list"]:
                    raise ValueError(obj.get("retMsg"))
                break
            except Exception:
                if i==3:
                    raise
                time.sleep(i+1)
        for r in obj["result"]["list"]:
            t = int(r["fundingRateTimestamp"] if rate else r[0])
            if t>=end or t in rows or t%step:
                raise ValueError("unexpected timestamp")
            if t>=START:
                rows[t] = float(r["fundingRate"] if rate else r[4] if kind.startswith("premium") else r[1])
        if not p.exists():
            p.write_bytes(data)
        end = min(rows)
        time.sleep(.1)
    if sorted(rows)!=list(range(START,END,step)):
        raise ValueError("missing data")
    (ROOT/coin/(kind.split("/")[0]+".json")).write_text(json.dumps(rows,sort_keys=True))
    print(coin,kind,len(rows))


if __name__=="__main__":
    with ThreadPoolExecutor(3) as pool:
        list(pool.map(capture,[(c,k) for c in ("BTCUSDT","ETHUSDT")
                               for k in ("funding/history","mark-price-kline","kline","premium-index-price-kline")]))
