"""Spot archive supplement. Only 2022-25, no private data."""
from alpha_archive import ROOT, get, cf, hashlib
import time


def load(job):
    coin, month = job
    url = f"https://data.binance.vision/data/spot/monthly/klines/{coin}/1h/{coin}-1h-{month}.zip"
    path = ROOT/"spot"/coin/(month+".zip")
    path.parent.mkdir(exist_ok=True, parents=True)
    for i in range(4):
        try:
            raw = path.read_bytes() if path.exists() else get(url)
            digest = get(url+".CHECKSUM").decode().split()[0] if not path.exists() else path.with_suffix(".sha256").read_text()
            if hashlib.sha256(raw).hexdigest()!=digest:
                raise ValueError(url)
            if not path.exists():
                path.with_suffix(".sha256").write_text(digest)
                path.write_bytes(raw)
            return
        except Exception:
            if i==3:
                raise
            time.sleep(i+1)


if __name__=="__main__":
    with cf.ThreadPoolExecutor(6) as pool:
        list(pool.map(load,[(coin,f"{year}-{m:02}") for coin in ("BTCUSDT","ETHUSDT")
                            for year in range(2022,2026) for m in range(1,13)]))
