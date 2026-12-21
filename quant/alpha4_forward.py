"""Independent, credential-free forward collector. Run as a one-shot or a bounded service."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import time
import urllib.request

from alpha3_observe import select

BASE = Path("output/alpha04/forward")
DER = "https://www.deribit.com/api/v2/public/"
BY = "https://api.bybit.com/v5/"
PARAMS = dict(version="04.1",maxSkew=90,slot=3600,bookDepth=10,
              ai="unavailable",macro="unavailable",orders="disabled",signal="ABSTAIN")


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def sources():
    links = {}
    for coin in ("BTC","ETH"):
        symbol = coin+"USDT"
        links[coin+"_chain"] = DER+"get_book_summary_by_currency?currency="+coin+"&kind=option"
        for key, path in dict(ticker="market/tickers",book="market/orderbook",flow="market/recent-trade",
                              ratio="market/account-ratio",funding="market/funding/history",
                              oi="market/open-interest",basis="market/premium-index-price-kline").items():
            extra = dict(book="&limit=50",flow="&limit=500",ratio="&period=5min&limit=2",
                         oi="&intervalTime=5min&limit=2",basis="&interval=15&limit=2",funding="&limit=2")
            links[coin+"_"+key] = BY+path+"?category=linear&symbol="+symbol+extra.get(key,"")
    return links


def parse(key,raw,now):
    msg = json.loads(raw)
    if "usOut" in msg:
        stamp = msg["usOut"]/1e6
        if not msg["result"]:
            raise ValueError("empty Deribit data")
        if key.startswith("depth"):
            r = msg["result"]
            if not (r["bids"] and r["asks"] and r["bids"][0][0]<r["asks"][0][0]):
                raise ValueError("one sided or crossed book")
    else:
        stamp = msg["time"]/1000
        r = msg["result"]
        if msg["retCode"] or not (r.get("list") or (r.get("b") and r.get("a"))):
            raise ValueError("invalid public response")
        if key.endswith("_book") and float(r["b"][0][0])>=float(r["a"][0][0]):
            raise ValueError("crossed book")
    if abs(now-stamp)>PARAMS["maxSkew"]:
        raise ValueError("clock skew")
    return stamp


def store(path,blob):
    tmp = path.with_suffix(".tmp"+str(os.getpid()))
    tmp.write_bytes(blob)
    try:
        os.link(tmp,path)
    finally:
        tmp.unlink(missing_ok=True)


def collect(root=BASE):
    slot = int(time.time()//PARAMS["slot"])
    folder = root/str(slot)
    folder.mkdir(exist_ok=True,parents=True)
    done = folder/"record.json"
    if done.exists():
        return verify(done)
    code = digest(Path(__file__).read_bytes()+Path(__file__).with_name("alpha3_observe.py").read_bytes())
    param = digest(json.dumps(PARAMS,sort_keys=True).encode())
    entries,errors = {},{}
    def fetch(item):
        key,url = item
        file = folder/(key+".json")
        try:
            if not file.exists():
                for i in range(3):
                    try:
                        begin = time.time()
                        with urllib.request.urlopen(url,timeout=10) as f:
                            raw = f.read(16_000_001)
                        now = time.time()
                        if len(raw)>16_000_000 or int(now//3600)!=slot:
                            raise ValueError("budget or slot")
                        stamp = parse(key,raw,now)
                        data = dict(url=url,request=begin,received=now,exchange=stamp,code=code,
                                    params=param,sha256=digest(raw),raw=raw.decode())
                        store(file,json.dumps(data).encode())
                        break
                    except Exception:
                        if i==2:
                            raise
                        time.sleep(2**i)
            data = json.loads(file.read_bytes())
            if (data["code"]!=code or data["params"]!=param or data["url"]!=url
                    or digest(data["raw"].encode())!=data["sha256"]):
                raise ValueError("input drift")
            entries[key] = digest(file.read_bytes())
        except Exception as e:
            errors[key] = type(e).__name__+" "+str(e)[:100]
    with ThreadPoolExecutor(3) as pool:
        list(pool.map(fetch,sources().items()))
        if "BTC_chain" in entries:
            r = json.loads((folder/"BTC_chain.json").read_bytes())
            try:
                choices = select(json.loads(r["raw"]),r["received"])
                books = {"depth_"+n:DER+"get_order_book?depth=10&instrument_name="+n
                         for row in choices for n in row["contracts"]}
                list(pool.map(fetch,books.items()))
            except ValueError as e:
                errors["selection"] = str(e)
    older = sorted(p for p in root.glob("*/record.json") if int(p.parent.name)<slot)
    prev = older[-1] if older else None
    record = dict(slot=slot,sources=entries,errors=errors,policy=PARAMS,code=code,
                  previous=digest(prev.read_bytes()) if prev else None,
                  gapHours=slot-int(prev.parent.name)-1 if prev else None,complete=not errors,
                  signal="ABSTAIN",execution="NO_ORDER")
    if not errors:
        store(done,json.dumps(record,sort_keys=True).encode())
    else:
        store(folder/f"attempt-{time.time_ns()}.log",json.dumps(record).encode())
    return record


def verify(path):
    data = json.loads(path.read_bytes())
    for key,value in data["sources"].items():
        if digest((path.parent/(key+".json")).read_bytes())!=value:
            raise ValueError("changed record")
    return data


if __name__=="__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--cycles",type=int,default=1)
    a = parser.parse_args()
    for i in range(min(168,max(1,a.cycles))):
        if sum(p.stat().st_size for p in BASE.rglob("*") if p.is_file())>2_000_000_000:
            raise SystemExit("storage budget")
        data = collect()
        print(data["slot"],len(data["sources"]),data["errors"],flush=True)
        if i+1<a.cycles:
            time.sleep(3605-time.time()%3600 if data["complete"] else 300)
