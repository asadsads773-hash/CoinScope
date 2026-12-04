"""Read and validate confirmed OKX candles and funding for the monthly review."""
from decimal import Decimal
import csv
import io
import json
from threading import Lock, local
import time
from urllib.parse import urlencode
from urllib.request import ProxyHandler, Request, build_opener
from zipfile import ZipFile

from btc_breakout_events import SYMBOL, STEP, STEP_15M, WARMUP_BARS, time_text
from btc_forward import ORIGIN, collect_pages, digest

MINUTE = 60_000
EIGHT_HOURS = 2 * STEP
DEC = Decimal

def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

class OKX:
    def __init__(self, proxy):
        self.proxy = proxy
        self.local = local()
        self.lock = Lock()
        self.next_call = 0

    def download(self, url):
        if not hasattr(self.local, "opener"):
            self.local.opener = build_opener(ProxyHandler({"https": self.proxy}))
        for attempt in range(4):
            with self.lock:
                time.sleep(max(0, self.next_call - time.monotonic()))
                self.next_call = time.monotonic() + .18
            try:
                with self.local.opener.open(Request(url, headers={"User-Agent": "CoinScope public research"}), timeout=10) as response:
                    return response.read()
            except OSError:
                if attempt == 3:
                    raise
                time.sleep(attempt + 1)

    def public(self, endpoint, **params):
        for attempt in range(3):
            reply = json.loads(self.download(f"{ORIGIN}{endpoint}?{urlencode(params)}"))
            if reply.get("code") == "0" and isinstance(reply.get("data"), list):
                return reply["data"]
            time.sleep(1 + attempt)
        raise ValueError(f"OKX response {reply.get('code')}: {endpoint}")

class Market:
    def __init__(self, api, snapshot=None):
        self.api = api
        self.rows = {bar: {int(row[0]): row for row in source}
                     for bar, source in (snapshot or {}).items()}
        for bar in ("4H", "15m", "1m", "4H-mark"):
            self.rows.setdefault(bar, {})

    def candles(self, bar, start, end):
        step = {"4H": STEP, "15m": STEP_15M, "1m": MINUTE, "4H-mark": STEP}[bar]
        cache = self.rows[bar]
        mark = bar == "4H-mark"
        times = list(range(start,end,step))
        missing = [ts for ts in times if ts not in cache]
        if missing:
            if self.api is None:
                raise ValueError(f"Snapshot missing {bar} candles")
            gaps = []
            for ts in missing:
                if gaps and ts == gaps[-1][1]:
                    gaps[-1][1] += step
                else:
                    gaps.append([ts, ts + step])
            for left, right in gaps:
                path = "/api/v5/market/history-mark-price-candles" if mark else "/api/v5/market/history-candles"
                rows = collect_pages(self.api.public, path, SYMBOL, left, right, lambda x: int(x[0]), bar="4H" if mark else bar)
                for row in rows:
                    if row[5 if mark else 8] != "1":
                        continue
                    ts = int(row[0])
                    if ts in cache and cache[ts] != row:
                        raise ValueError(f"Conflicting {bar} candle at {time_text(ts)}")
                    cache[ts] = row
        if any(ts not in cache for ts in times):
            ts = next(ts for ts in times if ts not in cache)
            raise ValueError(f"Missing closed {bar} candle at {time_text(ts)}")
        return [cache[ts] for ts in times]

    def snapshot(self):
        return {bar: [rows[key] for key in sorted(rows)] for bar, rows in self.rows.items()}

def funding(api, start, end, saved=None):
    known = {int(key): rate for key, rate in (saved or {}).items()}
    recent = max(start, end - 60 * 86400_000, max(known, default=start))
    rows = collect_pages(api.public, "/api/v5/public/funding-rate-history", SYMBOL,
                         recent, end, lambda r: int(r["fundingTime"]))
    known.update({int(row["fundingTime"]): row["realizedRate"] for row in rows})
    months = {time_text(ts)[:7] for ts in range((start // EIGHT_HOURS + 1)*EIGHT_HOURS, recent, EIGHT_HOURS) if ts not in known}
    for month in sorted(months):
        url = f"https://static.okx.com/cdn/okex/traderecords/swaprates/monthly/{month.replace('-','')}/{SYMBOL}-fundingrates-{month}.zip?v=1001"
        with ZipFile(io.BytesIO(api.download(url))) as archive:
            reader = csv.DictReader(io.TextIOWrapper(archive.open(archive.namelist()[0]), encoding="utf-8-sig"))
            for row in reader:
                if row["instrument_name"] == SYMBOL:
                    known.setdefault(int(row["funding_time"]), row["funding_rate"])
    dates = range((start // EIGHT_HOURS + 1)*EIGHT_HOURS, end, EIGHT_HOURS)
    holes = [time_text(ts) for ts in dates if ts not in known]
    if holes:
        raise ValueError(f"Missing funding rates: {holes[:5]}")
    return {ts: DEC(rate) for ts, rate in known.items() if start < ts < end}

