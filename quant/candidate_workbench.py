"""Run selected CoinScope templates on the same project history and contract."""
from hashlib import sha256
import json

from maker_stress import HighFirstMaker, LowFirstMaker
from research_factors import BreakoutFilteredDoubleMa
from robustness import run_robustness
from runner import InputError, SPECS, engine_info, number, warmup_count


def compare(payload):
    if not isinstance(payload, dict):
        raise InputError("候选复测请求必须是 JSON 对象。")
    selections, bar = payload.get("cases"), payload.get("bar")
    if not isinstance(selections, list) or not 1 <= len(selections) <= 15 or not isinstance(bar, str):
        raise InputError("候选复测需要有效周期与 1 至 15 套策略。")
    if any(not isinstance(item, dict) or not isinstance(item.get("templateId"), str)
           or item["templateId"] == "test-strategy" or item["templateId"] not in SPECS
           or bar not in SPECS[item["templateId"]]["allowedBars"] or not isinstance(item.get("parameters"), dict)
           for item in selections):
        raise InputError("候选复测包含无效模板或参数。")
    ids = {item["templateId"] for item in selections}
    if len(ids) != len(selections):
        raise InputError("复测策略不能重复。")
    shared_warmup = max(warmup_count(SPECS[item["templateId"]], bar) for item in selections)
    funding = tuple((int(row["time"]) // 1000, number(row["rate"], "实际资金费率", -1, 1))
                    for row in payload.get("funding", []))
    inputs = [{**item, "id": item["templateId"], "name": SPECS[item["templateId"]]["name"]}
              for item in selections]
    breakout = payload.get("breakoutWindow")
    if breakout is not None:
        breakout = number(breakout, "突破周期", 2, 99, integer=True)
        if "double-ma" not in ids:
            raise InputError("突破因子需要双均线对照组。")
        base = next(item for item in inputs if item["id"] == "double-ma")
        inputs.append({**base, "id": "breakout-filter", "name": "双均线 + 突破因子"})
    digest = sha256(json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()).hexdigest()
    rows = []
    for item in inputs:
        request = {**payload, "templateId": item["templateId"], "parameters": item["parameters"]}
        result = {"id": item["id"], "templateId": item["templateId"], "name": item["name"],
                  "parameters": item["parameters"]}
        factor = None
        if result["id"] == "breakout-filter":
            factor = type("SelectedBreakout", (BreakoutFilteredDoubleMa,), {"breakout_window": breakout})
        try:
            paths = {key: run_robustness(request, engine_type=engine, shared_warmup=shared_warmup,
                                         strategy_class=factor, funding=funding)
                     for key, engine in (("highFirst", HighFirstMaker), ("lowFirst", LowFirstMaker))}
        except InputError as error:
            rows.append({**result, "error": str(error)})
            continue
        worst = min(paths.values(), key=lambda path: path["baseline"]["stressNetPnl"])
        base = worst["baseline"]
        segments = []
        for index in range(3):
            segment_paths = [path["segments"][index] for path in paths.values()]
            segment = min(segment_paths, key=lambda row: row["stressNetPnl"])
            segments.append({"start": segment["start"], "end": segment["end"], "stressNetPnl": segment["stressNetPnl"],
                             "closedTradeCount": min(row["closedTradeCount"] for row in segment_paths)})
        rows.append({**result, "stressNetPnl": base["stressNetPnl"], "fundingPnl": base["fundingPnl"],
                     "stressTotalCost": base["stressTotalCost"],
                     "stressMaxDrawdownPercent": max(path["baseline"]["stressMaxDrawdownPercent"] for path in paths.values()),
                     "closedTradeCount": min(path["baseline"]["closedTradeCount"] for path in paths.values()), "segments": segments,
                     "assessment": worst["assessment"], "paths": paths})
    return {"engine": engine_info(), "instId": payload["instId"], "bar": bar, "bars": len(payload["candles"]),
            "warmupBars": shared_warmup, "inputDigest": digest, "fundingEvents": len(funding), "breakoutWindow": breakout,
            "start": payload["candles"][shared_warmup]["datetime"],
            "end": payload["candles"][-1]["datetime"], "cases": rows}
