"""Generate BTC 4H breakout events and check their subsequent 15m retests."""

import argparse
from collections import Counter
import csv
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
import json
import math
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import Request, urlopen

from btc_forward import ORIGIN, STEP, collect_pages, digest


SYMBOL = "BTC-USDT-SWAP"
STEP_15M = 15 * 60 * 1000
LEVEL_AGE = 90 * 6
WAIT_BARS = 96
PIVOT_RADIUS = 2
ATR_PERIOD = 14
ZONE_WIDTH_ATR = 0.25
BREAK_BUFFER_ATR = 0.10
MIN_BODY_RATIO = 0.50
MIN_TEST_SPACING = 4
WARMUP_BARS = LEVEL_AGE + ATR_PERIOD + 2 * PIVOT_RADIUS
BEIJING = timezone(timedelta(hours=8))


@dataclass(frozen=True)
class Candle:
    when: int
    open: float
    high: float
    low: float
    close: float


@dataclass
class Level:
    direction: int
    formed: int
    low: float
    high: float
    last_test: int
    tests: int = 1


@dataclass(frozen=True)
class Breakout:
    direction: int
    when: int
    close: float
    level_formed: int
    low: float
    high: float
    atr_buffer: float
    level_ready: int
    body_ratio: float


def detect_breakouts(candles, first):
    ranges = [
        max(bar.high - bar.low, abs(bar.high - previous.close), abs(bar.low - previous.close))
        for previous, bar in zip(candles, candles[1:])
    ]
    levels = {1: [], -1: []}
    for index in range(ATR_PERIOD + 1, len(candles)):
        bar = candles[index]
        atr = sum(ranges[index - ATR_PERIOD - 1:index - 1]) / ATR_PERIOD
        if atr <= 0:
            continue
        body = abs(bar.close - bar.open)
        pivot = candles[index - PIVOT_RADIUS]
        neighborhood = candles[index - 2 * PIVOT_RADIUS:index + 1]
        for direction, level_list in levels.items():
            active = []
            eligible = []
            for level in level_list:
                if bar.when - level.formed > LEVEL_AGE * STEP:
                    continue
                boundary = level.high if direction == 1 else level.low
                distance = direction * (bar.close - boundary)
                if distance <= 0:
                    active.append(level)
                    continue
                if (
                    bar.when >= first and level.tests == 2
                    and direction * (bar.close - bar.open) > 0
                    and body >= MIN_BODY_RATIO * (bar.high - bar.low)
                    and distance >= BREAK_BUFFER_ATR * atr
                ):
                    eligible.append((direction * boundary, level))
            if eligible:
                _, level = max(eligible, key=lambda crossed: crossed[0])
                yield Breakout(direction, bar.when + STEP, bar.close,
                               level.formed + (PIVOT_RADIUS + 1) * STEP,
                               level.low, level.high, BREAK_BUFFER_ATR * atr,
                               level.last_test + (PIVOT_RADIUS + 1) * STEP,
                               body / (bar.high - bar.low))
            levels[direction] = active

            prices = [item.high if direction == 1 else -item.low for item in neighborhood]
            extreme = pivot.high if direction == 1 else -pivot.low
            if extreme != max(prices) or prices.count(extreme) != 1:
                continue
            price = direction * extreme
            match = min((level for level in active if level.low <= price <= level.high),
                        key=lambda level: abs(price - (level.low + level.high) / 2), default=None)
            if match is None:
                width = atr * ZONE_WIDTH_ATR
                if direction * (bar.close - price) <= width:
                    active.append(Level(direction, pivot.when, price - width, price + width, pivot.when))
            elif pivot.when - match.last_test >= MIN_TEST_SPACING * STEP:
                match.tests += 1
                match.last_test = pivot.when


def retest(event, bars, available_end):
    touched_at = None
    end = min(available_end, event.when + WAIT_BARS * STEP_15M)
    invalidation = event.low if event.direction == 1 else event.high
    confirmation = event.high if event.direction == 1 else event.low
    for when in range(event.when, end, STEP_15M):
        bar = bars[when]
        if bar.high >= event.low and bar.low <= event.high and touched_at is None:
            touched_at = when + STEP_15M
        if event.direction * (bar.close - invalidation) < -event.atr_buffer:
            return "invalidated", touched_at, when + STEP_15M, None
        if (touched_at is not None and event.direction * (bar.close - confirmation) > 0
                and event.direction * (bar.close - bar.open) > 0):
            return "confirmed", touched_at, when + STEP_15M, bar.close
    expired = end == event.when + WAIT_BARS * STEP_15M
    return ("expired" if expired else "pending"), touched_at, (end if expired else None), None


def public(path, **params):
    url = f"{ORIGIN}{path}"
    if params:
        url = f"{url}?{urlencode(params)}"
    request = Request(url, headers={"User-Agent": "CoinScope public research"})
    with urlopen(request, timeout=12) as response:
        payload = json.load(response)
    if payload.get("code") != "0" or not isinstance(payload.get("data"), list):
        raise ValueError(f"OKX public request failed: {path}")
    return payload["data"]


def load_candles(bar, first, end, step):
    rows = collect_pages(public, "/api/v5/market/history-candles", SYMBOL, first, end,
                         lambda row: int(row[0]), bar=bar)
    confirmed = sorted((row for row in rows if row[8] == "1"), key=lambda row: int(row[0]))
    if [int(row[0]) for row in confirmed] != list(range(first, end, step)):
        raise ValueError(f"Incomplete or duplicate confirmed {bar} candles in {time_text(first)}–{time_text(end)}")
    return confirmed


def as_candle(row):
    return Candle(int(row[0]), *map(float, row[1:5]))


def retest_ranges(events, available_end):
    windows = []
    for when in sorted({event.when for event in events}):
        end = min(available_end, when + WAIT_BARS * STEP_15M)
        if when >= end:
            continue
        if windows and when <= windows[-1][1]:
            start, previous_end = windows[-1]
            windows[-1] = (start, max(previous_end, end))
        else:
            windows.append((when, end))
    return windows


def time_text(when):
    if when is None:
        return None
    return datetime.fromtimestamp(when / 1000, BEIJING).isoformat(timespec="seconds")


FIELDS = ("event_id", "type", "direction", "level_formed_bjt", "level_ready_bjt", "level_low",
          "level_high", "breakout_close_bjt", "breakout_close_price", "breakout_body_ratio",
          "status", "retest_seen_bjt", "resolved_bjt", "confirmation_close_price")


def event_row(event, bars, available_end):
    status, touched, resolved, price = retest(event, bars, available_end)
    kind, side = ("breakout_up", "long") if event.direction == 1 else ("breakdown", "short")
    event_id = f"btc-4h-{side}-{event.when}"
    return dict(zip(FIELDS, (event_id, kind, side, time_text(event.level_formed), time_text(event.level_ready),
                            round(event.low, 2), round(event.high, 2), time_text(event.when),
                            event.close, round(event.body_ratio, 4), status, time_text(touched),
                            time_text(resolved), price), strict=True))


def event_report(events, bars, end_15m):
    entries = [event_row(event, bars, end_15m) for event in events]
    counts = {kind: dict(Counter(row["status"] for row in entries if row["type"] == kind))
              for kind in ("breakout_up", "breakdown")}
    return {"events": entries, "counts": counts, "waitBars15m": WAIT_BARS}


def parse_market_rows(rows, expected_times):
    if not isinstance(rows, list) or len(rows) != len(expected_times):
        raise ValueError("Candle count differs from the requested window")
    candles = []
    for row, expected in zip(rows, expected_times, strict=True):
        if (not isinstance(row, list) or len(row) != 5 or type(row[0]) is not int or row[0] != expected
                or not all(type(value) in (int, float) and math.isfinite(value) for value in row[1:])):
            raise ValueError("Candle is malformed or out of chronological order")
        candle = Candle(*row)
        if not (0 < candle.low <= min(candle.open, candle.close)
                <= max(candle.open, candle.close) <= candle.high):
            raise ValueError("Invalid candle prices")
        candles.append(candle)
    return candles


def from_project_history(payload):
    """Scan closed 4H candles, then confirm using only the requested 15m windows."""
    if not isinstance(payload, dict):
        raise ValueError("Invalid breakout request")
    first, end = payload.get("scanStart"), payload.get("end15m")
    if (type(first) is not int or type(end) is not int or first % STEP or end % STEP_15M
            or first < WARMUP_BARS * STEP):
        raise ValueError("Invalid breakout window")
    end_4h = end // STEP * STEP
    if not 100 <= (end_4h - first) // STEP <= 1200:
        raise ValueError("Invalid 4H scan length")
    candles = parse_market_rows(payload.get("candles4h"), range(first - WARMUP_BARS * STEP, end_4h, STEP))
    events = list(detect_breakouts(candles, first))
    windows = retest_ranges(events, end)
    if "candles15m" not in payload:
        return {"windows": [{"start": left, "end": right} for left, right in windows]}
    expected_times = [when for left, right in windows for when in range(left, right, STEP_15M)]
    candles = parse_market_rows(payload["candles15m"], expected_times)
    return event_report(events, {candle.when: candle for candle in candles}, end)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--bars", type=int, default=800, choices=range(100, 3001), metavar="100..3000")
    parser.add_argument("--as-of", type=datetime.fromisoformat, help="ISO-8601 cutoff with a time zone")
    args = parser.parse_args()
    now = int(public("/api/v5/public/time")[0]["ts"])
    cutoff = now
    if args.as_of:
        if args.as_of.utcoffset() is None:
            parser.error("--as-of must include a time zone")
        cutoff = int(args.as_of.timestamp() * 1000)
        if cutoff > now:
            parser.error("--as-of cannot be later than OKX server time")
    end_4h = cutoff // STEP * STEP
    end_15m = cutoff // STEP_15M * STEP_15M
    first = end_4h - args.bars * STEP
    rows_4h = load_candles("4H", first - WARMUP_BARS * STEP, end_4h, STEP)
    events = list(detect_breakouts(list(map(as_candle, rows_4h)), first))
    print(f"{len(events)} BTC 4H events from {args.bars} bars. Loading their 15m windows.", flush=True)
    rows_15m = [row for start, end in retest_ranges(events, end_15m)
                for row in load_candles("15m", start, end, STEP_15M)]
    bars = {candle.when: candle for candle in map(as_candle, rows_15m)}
    report = event_report(events, bars, end_15m)
    summary = {"instrument": SYMBOL, "source": ORIGIN, "asOfBjt": time_text(cutoff),
               "scanStartBjt": time_text(first), "latest4hCloseBjt": time_text(end_4h),
               "latest15mCloseBjt": time_text(end_15m), "bars4h": args.bars,
               "eventWindowBars15m": WAIT_BARS, "loadedBars15m": len(bars),
               "inputDigest": digest({"4H": rows_4h, "15m": rows_15m}), "counts": report["counts"]}
    args.output.mkdir(parents=True, exist_ok=True)
    with (args.output / "events.csv").open("w", encoding="utf-8-sig", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=FIELDS)
        writer.writeheader()
        writer.writerows(report["events"])
    (args.output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
