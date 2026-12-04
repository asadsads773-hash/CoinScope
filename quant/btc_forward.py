"""Capture public OKX market data and replay the frozen BTC paper plan."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import time

from trade_ledger import decimal


PLAN_FILE = Path(__file__).with_name("btc_forward_plan.json")
ORIGIN = "https://openapi.okx.com"
STEP = 4 * 3600 * 1000
FUNDING_STEP = 2 * STEP


def millis(when):
    return int(datetime.fromisoformat(when).timestamp() * 1000)


def iso(timestamp):
    return datetime.fromtimestamp(int(timestamp) / 1000, timezone.utc).isoformat()


def read(path):
    return json.loads(path.read_bytes())


def digest(data):
    return hashlib.sha256(json.dumps(data, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def collect_pages(public, path, symbol, start, end, time_of, **params):
    cursor = end
    collected = []
    while start < cursor:
        rows = public(path, instId=symbol, after=cursor, limit=100, **params)
        if not rows:
            break
        times = [time_of(row) for row in rows]
        if max(times) >= cursor:
            raise ValueError("exchange history cursor stopped advancing")
        collected.extend(row for row in rows if time_of(row) >= start)
        cursor = min(times)
        time.sleep(0.15)
    return collected


def merge(rows, incoming, key):
    indexed = {key(row): row for row in rows}
    for row in incoming:
        identity = key(row)
        if identity in indexed and indexed[identity] != row:
            raise ValueError("conflicting confirmed OKX observations")
        indexed[identity] = row
    return [indexed[identity] for identity in sorted(indexed)]


def capture(plan, proxy, previous):
    import requests

    symbol = plan["instId"]
    start = millis(plan["firstBarOpen"])
    if previous and previous["planDigest"] != digest(plan):
        raise ValueError("previous snapshot is for another version of the plan")
    session = requests.Session()
    session.trust_env = False
    if proxy:
        session.proxies = {"https": proxy}
    session.headers.update({"Accept": "application/json"})

    def public(path, **params):
        with session.get(ORIGIN + path, params=params, timeout=(5, 12), allow_redirects=False) as response:
            response.raise_for_status()
            data = response.json()
        if not isinstance(data, dict) or data.get("code") != "0" or not isinstance(data.get("data"), list):
            raise ValueError("invalid OKX public response")
        return data["data"]

    with session:
        as_of = int(public("/api/v5/public/time")[0]["ts"])
        end = as_of // STEP * STEP
        first = min(start - 100 * STEP, end - 300 * STEP)
        if (end - first) // STEP > 3000:
            raise ValueError("forward window has reached the engine's 3000-bar capacity")
        if previous and previous["asOf"] > as_of:
            raise ValueError("snapshot time moved backwards")
        instrument, = public("/api/v5/public/instruments", instType="SWAP", instId=symbol)
        exchange = {key: instrument[key] for key in ("instId", "ctType", "settleCcy", "ctValCcy", "state",
                                                    "ctVal", "lotSz", "minSz", "tickSz")}
        old = previous or {"candles": [], "settlements": []}
        if previous and previous["exchange"] != exchange:
            raise ValueError("contract specifications changed during the forward window")
        old_rows = [row for row in old["candles"] if first <= int(row[0]) < end]
        saved_times = {int(row[0]) for row in old_rows}
        missing_since = next((when for when in range(first, end, STEP) if when not in saved_times), end)
        candle_rows = collect_pages(public, "/api/v5/market/history-candles", symbol, missing_since, end,
                                    lambda row: int(row[0]), bar="4H")
        candles = merge(old_rows, [row for row in candle_rows if row[8] == "1"], lambda row: int(row[0]))

        # Mark history is only needed for the recent funding segment. Old,
        # already matched settlements can be retained from a prior snapshot.
        funding_from = max(start, end - 89 * 24 * 3600 * 1000)
        funding_rows = collect_pages(public, "/api/v5/public/funding-rate-history", symbol, funding_from, end,
                                      lambda row: int(row["fundingTime"]))
        rates = {}
        for row in funding_rows:
            when, rate = int(row["fundingTime"]), row["realizedRate"]
            if row["instId"] != symbol or when in rates and rates[when] != rate:
                raise ValueError("conflicting funding observations")
            rates[when] = rate
        marks = collect_pages(public, "/api/v5/market/history-mark-price-candles", symbol, min(rates, default=end), end,
                              lambda row: int(row[0]), bar="4H")
        observed = [[int(row[0]), rates[int(row[0])], row[1]]
                    for row in marks if row[5] == "1" and int(row[0]) in rates]
        settlements = merge(old["settlements"], observed, lambda row: row[0])
    return {"source": ORIGIN, "planDigest": digest(plan), "asOf": as_of, "exchange": exchange,
            "candles": candles, "settlements": settlements}


def replay(plan, snapshot):
    from btc_paper import ProtectedBtcMaker
    from instruments import valid_swap
    from runner import _run_validated, SPECS, validate, warmup_count

    if snapshot["planDigest"] != digest(plan):
        raise ValueError("snapshot does not match the frozen plan")
    exchange = snapshot["exchange"]
    if (exchange["instId"], exchange["ctType"], exchange["settleCcy"], exchange["ctValCcy"], exchange["state"]) != (
            plan["instId"], "linear", "USDT", "BTC", "live"):
        raise ValueError("unexpected instrument specifications")
    start = millis(plan["firstBarOpen"])
    end = snapshot["asOf"] // STEP * STEP
    rows = snapshot["candles"]
    warm = warmup_count(SPECS["double-ma"], "4H")
    first = min(start - warm * STEP, end - 300 * STEP)
    if [int(row[0]) for row in rows] != list(range(first, end, STEP)) or not all(row[8] == "1" for row in rows):
        raise ValueError("confirmed candle gap, duplicate, or invalid window. Complete the snapshot before replaying")
    report = {"planId": plan["planId"], "dataKind": "PUBLIC_CANDLE_PAPER", "snapshotDigest": digest(snapshot),
              "planDigest": digest(plan), "asOf": iso(snapshot["asOf"]), "firstBarOpen": iso(start),
              "codeHashes": {name: hashlib.sha256(PLAN_FILE.with_name(name).read_bytes()).hexdigest()
                             for name in ("btc_forward.py", "btc_paper.py", "trade_ledger.py", "maker_stress.py", "runner.py")},
              "limits": plan["limits"],
              "eligibleBars": max(0, (end - start) // STEP), "reviewClosedTrades": plan["reviewClosedTrades"],
              "reviewDays": plan["reviewDays"], "status": "WAITING_FOR_CLOSED_BARS"}
    if end <= start:
        return report

    funding = {}
    for when, raw_rate, raw_mark in snapshot["settlements"]:
        rate, mark = map(decimal, (raw_rate, raw_mark))
        if when in funding or when % STEP or not start <= when < end or abs(rate) >= 1 or mark <= 0:
            raise ValueError("invalid funding settlement")
        funding[when] = (rate, mark)
    expected = set(range(((start + FUNDING_STEP - 1) // FUNDING_STEP) * FUNDING_STEP, end, FUNDING_STEP))
    missing = sorted(expected - funding.keys())
    report["fundingMissingTimes"] = list(map(iso, missing))
    payload = {"templateId": "double-ma", "instId": plan["instId"], "bar": "4H", "parameters": plan["parameters"],
               "capital": plan["limits"]["capitalUsdt"], "bars": len(rows), "rate": 0, "slippage": 0,
               "priceTick": float(exchange["tickSz"]), "candles": [
                   {"datetime": iso(row[0]), "confirmed": True, **dict(zip(
                       ("open", "high", "low", "close", "volume"), map(float, row[1:6]), strict=True))}
                   for row in rows]}
    spec, bars, settings = validate(payload, valid_swap)
    bars = bars[(start - first) // STEP - warm:]
    settings["size"] = float(exchange["ctVal"])
    for key, high_first in (("highFirst", True), ("lowFirst", False)):
        engine = ProtectedBtcMaker(bars[:warm], exchange=exchange, limits=plan["limits"], funding=funding, high_first=high_first)
        _run_validated(payload, spec, bars, settings, warm, lambda _: engine)
        position = engine.ledger.report(bars[-1].close_price, funding_complete=not missing)
        report[key] = {**position, "riskEvents": engine.events, "maxModeledDrawdownUsdt": engine.max_drawdown,
                       "maxMarkedNotionalUsdt": engine.max_notional}
    if missing:
        report["status"] = "INCOMPLETE_FUNDING"
    elif (end - start < plan["reviewDays"] * 24 * 3600 * 1000 or
          min(report["highFirst"]["closedTrades"], report["lowFirst"]["closedTrades"]) < plan["reviewClosedTrades"]):
        report["status"] = "ACCUMULATING_EVIDENCE"
    else:
        report["status"] = "READY_FOR_REVIEW"
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    fetch = commands.add_parser("fetch", help="read OKX market data only")
    fetch.add_argument("--proxy")
    fetch.add_argument("--previous", type=Path)
    report = commands.add_parser("report", help="replay a saved snapshot offline")
    report.add_argument("snapshot", type=Path)
    args = parser.parse_args()
    plan = read(PLAN_FILE)
    if args.command == "fetch":
        snapshot = capture(plan, args.proxy, read(args.previous) if args.previous else None)
        result = snapshot
    else:
        result = replay(plan, read(args.snapshot))
    print(json.dumps(result, indent=2, default=str, allow_nan=False))


if __name__ == "__main__":
    main()
