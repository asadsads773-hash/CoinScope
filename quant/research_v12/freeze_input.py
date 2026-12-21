"""Freeze one BTC 4H research input from public OKX endpoints.

The exporter is a test tool. It reads only public market, funding and taker
volume endpoints, never a credential, an account or a private route. It writes
the raw payload that the research core consumes together with its source,
cutoff time and content digest, so an isolated comparison can reuse exactly
the same input later.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
import time
from typing import Any
from urllib.parse import urlencode
from urllib.request import ProxyHandler, Request, build_opener

SCHEMA = "research-v12.input/20A-1"
INST_ID = "BTC-USDT-SWAP"
PAIRED_INST_ID = "ETH-USDT-SWAP"
BAR = "4H"
STEP_SECONDS = 14400
STEP_MS = STEP_SECONDS * 1000
BUCKET = 300
BARS = 300
ORDER_FLOW_POINTS = 12
HOSTS = ("https://openapi.okx.com", "https://www.okx.com")
SOURCES = {
    "time": "public/time",
    "candles": "market/history-candles",
    "funding": "public/funding-rate",
    "orderFlow": "rubik/stat/taker-volume-contract",
}
PUBLIC_PATHS = {key: f"/api/v5/{value}" for key, value in SOURCES.items()}


def public_fetch(proxy: str | None = None):
    """Return a fetch helper bound to the public endpoints only."""
    # Without an explicit proxy the default opener keeps the system proxy settings.
    opener = build_opener(ProxyHandler({"https": proxy})) if proxy else build_opener()

    def fetch(path: str, **params: Any) -> list[Any]:
        for attempt in range(3):
            for host in HOSTS:
                url = f"{host}/api/v5/{path}?{urlencode(params)}"
                try:
                    request = Request(url, headers={"User-Agent": "CoinScope research v12 freezer"})
                    with opener.open(request, timeout=10) as response:
                        payload = json.load(response)
                    rows = payload.get("data")
                    if payload.get("code") == "0" and isinstance(rows, list) and rows:
                        return rows
                except (OSError, ValueError):
                    continue
            if attempt < 2:
                time.sleep(1)
        raise RuntimeError(f"OKX public data unavailable: {path}")

    return fetch


def iso(milliseconds: int) -> str:
    return datetime.fromtimestamp(milliseconds / 1000, timezone.utc).isoformat()


def collect_candles(fetch, inst_id: str, boundary: int) -> list[list[str]]:
    """Collect BARS confirmed bars that end on the given closed boundary."""
    rows: dict[int, list[str]] = {}
    cursor = boundary
    for _ in range(8):
        page = fetch(SOURCES["candles"], instId=inst_id, bar=BAR, limit=100, after=cursor)
        oldest = min(int(row[0]) for row in page)
        if oldest >= cursor:
            raise ValueError(f"OKX pagination did not advance for {inst_id}")
        for row in page:
            stamp = int(row[0])
            if stamp < boundary - BARS * STEP_MS:
                continue
            if stamp < boundary and row[8] == "1":
                if stamp in rows and rows[stamp] != row:
                    raise ValueError(f"Conflicting observations at {stamp} for {inst_id}")
                rows[stamp] = row
        if oldest <= boundary - BARS * STEP_MS:
            break
        cursor = oldest
    selected = sorted(rows)
    if len(selected) != BARS:
        raise ValueError(f"Expected {BARS} closed bars for {inst_id}, got {len(selected)}")
    expected = list(range(boundary - BARS * STEP_MS, boundary, STEP_MS))
    if selected != expected:
        raise ValueError(f"Missing, duplicate or out-of-order closed bars for {inst_id}")
    return [rows[stamp] for stamp in selected]


def candle_payload(row: list[str]) -> dict[str, Any]:
    return {"datetime": iso(int(row[0])), "open": float(row[1]), "high": float(row[2]), "low": float(row[3]),
            "close": float(row[4]), "volume": float(row[5]), "confirmed": True}


def order_flow_payload(fetch, inst_id: str, coin: str, now_ms: int) -> dict[str, Any]:
    rows = fetch(SOURCES["orderFlow"], instId=inst_id, period="5m", unit="0", limit=100)
    buckets: dict[int, tuple[float, float]] = {}
    for row in rows:
        if len(row) != 3:
            raise ValueError("OKX taker volume row is incomplete")
        start = int(row[0])
        if start + BUCKET * 1000 > now_ms + 5000:
            continue
        # The contract endpoint publishes [ts, sellVolume, buyVolume].
        buckets[start] = (float(row[2]), float(row[1]))
    complete = {start: value for start, value in buckets.items() if start + BUCKET * 1000 <= now_ms}
    if not complete:
        raise ValueError("OKX published no complete taker volume bucket")
    last = max(complete)
    window = []
    start = last
    while start in complete and len(window) < ORDER_FLOW_POINTS:
        window.append((start, complete[start]))
        start -= BUCKET * 1000
    window.reverse()
    if len(window) < ORDER_FLOW_POINTS:
        raise ValueError("OKX published fewer than twelve contiguous taker volume buckets")
    return {"instId": inst_id, "source": "OKX", "marketType": "CONTRACTS", "unit": coin, "period": "5m",
            "windowEnd": iso(last + BUCKET * 1000), "updatedAt": iso(now_ms),
            "points": [{"timestamp": iso(at), "buyVolume": buy, "sellVolume": sell} for at, (buy, sell) in window]}


def funding_payload(fetch, inst_id: str) -> dict[str, Any]:
    rows = fetch(SOURCES["funding"], instId=inst_id)
    if len(rows) != 1:
        raise ValueError("OKX funding rate response is not a single row")
    row = rows[0]
    return {"instId": inst_id, "fundingRate": float(row["fundingRate"]), "stale": False,
            "datetime": iso(int(row["ts"])), "fundingTime": iso(int(row["fundingTime"])),
            "nextFundingTime": iso(int(row["nextFundingTime"]))}


def build_payload(fetch) -> tuple[dict[str, Any], dict[str, Any]]:
    """Return the raw research payload and its collection metadata."""
    now_ms = int(fetch(SOURCES["time"])[0]["ts"])
    boundary = now_ms // STEP_MS * STEP_MS
    candles = collect_candles(fetch, INST_ID, boundary)
    paired = collect_candles(fetch, PAIRED_INST_ID, boundary)
    observed_ms = int(fetch(SOURCES["time"])[0]["ts"])
    if observed_ms // STEP_MS * STEP_MS != boundary:
        raise ValueError("The collection crossed a 4H boundary; run the exporter again")
    payload = {
        "instId": INST_ID,
        "bar": BAR,
        "observedAt": iso(observed_ms),
        "pairedInstId": PAIRED_INST_ID,
        "candles": [candle_payload(row) for row in candles],
        "pairedCandles": [candle_payload(row) for row in paired],
        "orderFlow": order_flow_payload(fetch, INST_ID, INST_ID.split("-")[0], observed_ms),
        "funding": funding_payload(fetch, INST_ID),
        "dataChecks": [
            {"key": "candles", "status": "ready",
             "detail": f"{BARS} 根连续已收盘 {BAR} K 线，覆盖最新已收盘周期。"},
            {"key": "pairedCandles", "status": "ready",
             "detail": f"{PAIRED_INST_ID} 相同周期与时间窗口的已收盘 K 线。"},
            {"key": "orderFlow", "status": "ready",
             "detail": f"当前永续合约的 5 分钟主动成交统计，覆盖最近 {ORDER_FLOW_POINTS} 个完整桶。"},
            {"key": "funding", "status": "ready", "detail": "公开预估资金费率；最终费率以结算为准。"},
        ],
    }
    metadata = {
        "collectedAt": iso(observed_ms),
        "lastClosedBar": iso(boundary - STEP_MS),
        "barStart": iso(boundary),
        "bars": BARS,
    }
    return payload, metadata


def digest(payload: dict[str, Any]) -> str:
    text = json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False)
    return "sha256:" + sha256(text.encode("utf-8")).hexdigest()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--proxy", help="Optional HTTPS proxy URL")
    args = parser.parse_args()
    payload, metadata = build_payload(public_fetch(args.proxy))
    document = {"schema": SCHEMA, "instId": INST_ID, "bar": BAR, "source": PUBLIC_PATHS,
                "cutoff": metadata, "digest": digest(payload), "payload": payload}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(document, ensure_ascii=False, allow_nan=False, indent=1) + "\n",
                           encoding="utf-8")
    print(f"{args.output} {document['digest']}")


if __name__ == "__main__":
    main()
