"""Public sample prefix only. No account or full-day downloads."""
from concurrent.futures import ThreadPoolExecutor
import csv, datetime as dt, gzip, hashlib, io, json, time, urllib.request
from pathlib import Path

ROOT = Path("output/alpha04")
HIST = ROOT/"history"


def fetch(url):
    return urllib.request.urlopen(url,timeout=25)


def sample(date):
    target = HIST/(date+".csv.gz")
    if target.exists():
        return
    time.sleep(3)
    url = "https://datasets.tardis.dev/v1/deribit/options_chain/"+date.replace("-","/")+"/01/OPTIONS.csv.gz"
    cut = int(dt.datetime.fromisoformat(date+"-01T00:01:00+00:00").timestamp()*1e6)
    for retry in range(3):
        try:
            with fetch(url) as f, gzip.GzipFile(fileobj=f) as z:
                lines = [z.readline()]
                for i,line in enumerate(z):
                    parts = line.split(b",",4)
                    stamp = int(parts[3])
                    if stamp > cut+2_000_000:
                        break
                    if i>600000 or z.tell()>150_000_000:
                        raise ValueError("prefix budget")
                    if parts[1].startswith(b"BTC-") and stamp>=cut-5_000_000:
                        lines.append(line)
                else:
                    raise ValueError("incomplete prefix")
            if len(lines)<3:
                raise ValueError("insufficient rows")
            data = gzip.compress(b"".join(lines),mtime=0)
            target.with_suffix(".meta").write_text(json.dumps(dict(url=url,cut=cut,rows=len(lines)-1,
                digest=hashlib.sha256(data).hexdigest())))
            target.write_bytes(data)
            print(date,len(lines)-1,flush=True)
            return
        except Exception as e:
            issue = str(e)
            if getattr(e,"code",0)==429:
                print(date,issue,e.read(350),flush=True)
                raise RuntimeError("provider limit; stop until retry window")

            time.sleep(1+retry)
    print(date,issue,e.read(350),flush=True)


def settlement():
    path = HIST/"delivery.json"
    if path.exists():
        return
    days = {}
    offset = (dt.datetime.now(dt.timezone.utc).date()-dt.date(2025,12,31)).days
    for i in range(16):
        url = "https://www.deribit.com/api/v2/public/get_delivery_prices?index_name=btc_usd&offset="+str(offset)+"&count=100"
        with fetch(url) as f:
            rows = json.load(f)["result"]["data"]
        days.update({r["date"]:r["delivery_price"] for r in rows if "2022"<=r["date"]<"2026"})
        offset += len(rows)
        if len(days)==1461:
            break
    if len(days)!=1461:
        raise ValueError(len(days))
    path.write_text(json.dumps(days,sort_keys=True))


if __name__=="__main__":
    HIST.mkdir(parents=True,exist_ok=True)
    settlement()
    with ThreadPoolExecutor(1) as pool:
        list(pool.map(sample,[f"{y}-{m:02}" for y in reversed(range(2022,2026)) for m in (1,4,7,10,2,5,8,11,3,6,9,12)]))
    settlement()





