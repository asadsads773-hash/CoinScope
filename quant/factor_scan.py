"""Time-ordered, research-only diagnostics for a fixed panel of closed prices."""
from argparse import ArgumentParser
from hashlib import sha256
from itertools import groupby
import json
from math import isfinite, log
from pathlib import Path
import re
from statistics import correlation, mean, pstdev


INTERVALS = {"15m": 900_000, "1H": 3_600_000, "4H": 14_400_000}
LOOKBACK = 20
FACTORS = ("momentum", "deviation", "volatility")


def _factor_values(log_prices, index):
    window = log_prices[index - LOOKBACK:index + 1]
    level_window = window[1:]
    dispersion = pstdev(level_window)
    returns = [end - start for start, end in zip(window, window[1:])]
    return (window[-1] - window[0],
            (window[-1] - mean(level_window)) / dispersion if dispersion else None,
            pstdev(returns))


def _ranks(values):
    ranks = [0.0] * len(values)
    position = 1
    for _, indices in groupby(sorted(range(len(values)), key=values.__getitem__), key=values.__getitem__):
        tied = list(indices)
        average_rank = position + (len(tied) - 1) / 2
        for index in tied:
            ranks[index] = average_rank
        position += len(tied)
    return ranks


def _diagnostics(pairs):
    if len(pairs) < 3:
        return {"samples": len(pairs), "rankIc": None}
    factors, outcomes = zip(*pairs)
    defined = len(set(factors)) > 1 and len(set(outcomes)) > 1
    return {"samples": len(pairs), "rankIc": correlation(_ranks(factors), _ranks(outcomes)) if defined else None}


def _percentile(latest, reference):
    if latest is None or not reference:
        return None
    return sum((value < latest) + 0.5 * (value == latest) for value, _ in reference) / len(reference)


def _evaluate(series, split, horizon):
    log_prices = [log(price) for price in series["closes"]]
    samples = [(index, _factor_values(log_prices, index), log_prices[index + horizon] - log_prices[index])
               for index in range(LOOKBACK, len(log_prices) - horizon, horizon)]
    latest = _factor_values(log_prices, len(log_prices) - 1)
    result = []
    for column, factor in enumerate(FACTORS):
        development = [(values[column], outcome) for index, values, outcome in samples
                       if index + horizon < split and values[column] is not None]
        holdout = [(values[column], outcome) for index, values, outcome in samples
                   if index >= split and values[column] is not None]
        result.append({"id": factor, "latestPercentile": _percentile(latest[column], development),
                       "development": _diagnostics(development), "holdout": _diagnostics(holdout)})
    return {"instId": series["instId"], "factors": result}


def _series(rows, bars):
    if not isinstance(rows, list) or len(rows) > 4:
        raise ValueError("因子扫描最多支持 4 组收盘价。")
    result, ids = [], set()
    for row in rows:
        if not isinstance(row, dict):
            raise ValueError("合约快照格式无效。")
        inst_id, closes = row.get("instId"), row.get("closes")
        if not isinstance(inst_id, str) or not re.fullmatch(r"[A-Z0-9]{1,20}-USDT-SWAP", inst_id) or inst_id in ids:
            raise ValueError("合约快照包含无效或重复的合约。")
        if not isinstance(closes, list) or len(closes) != bars or any(
                type(close) not in (int, float) or not isfinite(close) or close <= 0 for close in closes):
            raise ValueError("合约快照需要指定根数的正数收盘价。")
        ids.add(inst_id)
        result.append({"instId": inst_id, "closes": [float(close) for close in closes]})
    return result


def scan(snapshot):
    if not isinstance(snapshot, dict):
        raise ValueError("因子快照格式无效。")
    bar, bars = snapshot.get("bar"), snapshot.get("bars")
    horizon, end = snapshot.get("horizon"), snapshot.get("closedThrough")
    if (not isinstance(bar, str) or bar not in INTERVALS or type(bars) is not int or not 300 <= bars <= 600
            or type(horizon) is not int or horizon not in (1, 3, 6) or type(end) is not int
            or end <= 0 or end % INTERVALS[bar]):
        raise ValueError("因子快照的周期、根数、观察期或收盘时间无效。")
    series = _series(snapshot.get("series"), bars)
    canonical = {"bar": bar, "bars": bars, "horizon": horizon, "closedThrough": end, "series": series}
    encoded = json.dumps(canonical, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()
    split = LOOKBACK + (bars - LOOKBACK) * 7 // 10
    return {"methodVersion": 1, "inputSha256": sha256(encoded).hexdigest(), "lookback": LOOKBACK,
            "holdoutFrom": end - (bars - 1 - split) * INTERVALS[bar],
            "results": [_evaluate(item, split, horizon) for item in series]}


if __name__ == "__main__":
    parser = ArgumentParser(description="Replay a downloaded CoinScope factor scan report")
    parser.add_argument("report", type=Path)
    args = parser.parse_args()
    try:
        report = json.loads(args.report.read_text(encoding="utf-8"))
        print(json.dumps(scan(report["snapshot"]), ensure_ascii=False, allow_nan=False, indent=2))
    except (OSError, KeyError, TypeError, ValueError, OverflowError) as error:
        parser.error(str(error))
