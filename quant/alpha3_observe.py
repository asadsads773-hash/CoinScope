"""Collect public options quotes only. No account, trading or backfill."""
import datetime as dt
import hashlib
import json
from pathlib import Path
import time
import urllib.request

ROOT = Path("output/alpha03/observations")
URL = "https://www.deribit.com/api/v2/public/get_book_summary_by_currency?currency=BTC&kind=option"
MONTH = "JAN FEB MAR APR MAY JUN JUL AUG SEP OCT NOV DEC".split()


def select(data,now):
    stamp = data["usOut"]/1e6
    if abs(stamp-now)>60:
        raise ValueError("stale exchange clock")
    pairs = {}
    for row in data["result"]:
        asset,code,strike,side = row["instrument_name"].split("-")
        if asset!="BTC" or side not in ("C","P"):
            continue
        expiry = dt.datetime(2000+int(code[-2:]),1+MONTH.index(code[-5:-2]),int(code[:-5]),8,
                             tzinfo=dt.timezone.utc).timestamp()
        days = (expiry-stamp)/86400
        if not 7<=days<=60 or abs(row["creation_timestamp"]/1000-stamp)>60:
            continue
        pairs.setdefault((days,int(strike)),{})[side] = row
    candidates = []
    for (days,k), pair in pairs.items():
        if len(pair)==2:
            candidates.append((abs(days-30),abs(k/pair["C"]["underlying_price"]-1),k,days,pair))
    if not candidates:
        raise ValueError("no matching expiration")
    return [quote(min(group),stamp) for group in ([x for x in candidates if x[3]<=30],
            [x for x in candidates if x[3]>30]) if group]

def quote(candidate,stamp):
    _,_,strike,days,pair = candidate
    bid = sum(x["bid_price"] or 0 for x in pair.values())
    ask = sum(x["ask_price"] or 0 for x in pair.values())
    good = all(0<(x["bid_price"] or 0)<=(x["ask_price"] or 0) for x in pair.values())
    return dict(observed=stamp,days=days,strike=strike,market="BTC",twoSided=good,
                contracts=[x["instrument_name"] for x in pair.values()],bid=bid,ask=ask,
                spreadFraction=2*(ask-bid)/(ask+bid) if good else None)


def capture():
    ROOT.mkdir(parents=True,exist_ok=True)
    start = time.time()
    raw = urllib.request.urlopen(URL,timeout=15).read()
    now = time.time()
    quotes = select(json.loads(raw),now)
    row = dict(observed=quotes[0]["observed"], quotes=quotes)
    bucket = int(row["observed"]//3600)
    dest = ROOT/str(bucket)
    if dest.exists():
        raise ValueError("hour already recorded")
    prior = sorted(ROOT.glob("*/record.json"))
    if prior and int(prior[-1].parent.name)>=bucket:
        raise ValueError("out of order")
    digest = lambda blob:hashlib.sha256(blob).hexdigest()
    row.update(request=start,received=now,url=URL,code=digest(Path(__file__).read_bytes()),
               sha256=digest(raw),previous=digest(prior[-1].read_bytes()) if prior else None)
    dest.mkdir()
    (dest/"raw.json").write_bytes(raw)
    (dest/"record.json").write_text(json.dumps(row,indent=2))
    print(row)


if __name__=="__main__":
    capture()

