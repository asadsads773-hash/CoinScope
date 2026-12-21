"""Cache public USD-M archives only. Freeze holdout bytes without opening them."""
import concurrent.futures as cf
import hashlib
import json
from pathlib import Path
import time
import urllib.request

ROOT = Path("output/alpha02")
BASE = "https://data.binance.vision/data/futures/um/monthly/"
KINDS = ("klines", "fundingRate", "markPriceKlines", "premiumIndexKlines")


def get(url):
    with urllib.request.urlopen(url, timeout=20) as src:
        return src.read()


def fetch(item):
    coin, kind, date = item
    split = "holdout" if date >= "2026" else "dev"
    path = ROOT / split / coin / kind / (date + ".zip")
    prefix = f"{coin}-fundingRate" if kind == "fundingRate" else f"15m/{coin}-15m"
    url = BASE + f"{kind}/{coin}/{prefix}-{date}.zip"
    path.parent.mkdir(parents=True, exist_ok=True)
    checksum = path.with_suffix(".sha256")
    for i in range(3):
        try:
            digest = checksum.read_text() if checksum.exists() else get(url + ".CHECKSUM").decode().split()[0]
            raw = path.read_bytes() if path.exists() else get(url)
            if hashlib.sha256(raw).hexdigest() != digest:
                raise ValueError("checksum mismatch")
            if not path.exists():
                tmp = path.with_suffix(".part")
                tmp.write_bytes(raw)
                tmp.replace(path)
            checksum.write_text(digest)
            return str(path), digest
        except Exception as exc:
            error = str(exc)
            time.sleep(i + 1)
    return str(path), "ERROR " + error


if __name__ == "__main__":
    ROOT.mkdir(parents=True, exist_ok=True)
    jobs = [(c,k,f"{y}-{m:02}") for k in KINDS for y in range(2022,2027)
            for m in range(1,7 if y==2026 else 13) for c in ("BTCUSDT","ETHUSDT")]
    with cf.ThreadPoolExecutor(8) as pool:
        results = dict(pool.map(fetch, jobs))
    for split in ("dev", "holdout"):
        rows = {Path(p).as_posix():v for p,v in results.items() if split in p}
        print(split,len(rows),sum(v.startswith("ERROR") for v in rows.values()))
        target = ROOT / (split + ".json")
        if target.exists() and split == "holdout":
            for name, digest in json.loads(target.read_text()).items():
                if not digest.startswith("ERROR") and digest != rows[name]:
                    raise ValueError("Frozen digest changed")
        target.write_text(json.dumps(rows, indent=2))
