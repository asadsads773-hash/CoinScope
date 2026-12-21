"""Deribit public prints. No inferred bid or ask."""
from alpha4_fetch import HIST, fetch, settlement
import datetime as dt
import time,json


def capture(y,m):
    start = int(dt.datetime(y,m,1,tzinfo=dt.timezone.utc).timestamp()*1000)
    path = HIST/f"{y}-{m:02}.prints"
    if path.exists():
        return
    url = ("https://history.deribit.com/api/v2/public/get_last_trades_by_currency_and_time?"
           f"currency=BTC&kind=option&start_timestamp={start}&end_timestamp={start+3599999}&count=1000&sorting=asc")
    for i in range(3):
        try:
            with fetch(url) as r:
                raw=r.read()
            trades = json.loads(raw)["result"]["trades"]
            stamps = [x["timestamp"] for x in trades]
            if stamps and (stamps!=sorted(stamps) or stamps[0]<start or stamps[-1]>=start+3600000):
                raise ValueError("time")
            if len({x["trade_id"] for x in trades})!=len(trades):
                raise ValueError("duplicate")
            path.write_bytes(raw)
            return
        except Exception as e:
            if getattr(e,"code",0)==429:
                raise
            if i==2:
                print(y,m,e,flush=True)
            time.sleep(i+1)


if __name__=="__main__":
    HIST.mkdir(exist_ok=True,parents=True)
    settlement()
    for y in reversed(range(2022,2026)):
        for m in range(1,13):
            capture(y,m)
            time.sleep(.4)

