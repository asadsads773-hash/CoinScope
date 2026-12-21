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
    normalized = []
    ids = set()
    for item in selections:
        if (not isinstance(item, dict) or not isinstance(item.get("templateId"), str)
                or item["templateId"] == "test-strategy" or item["templateId"] not in SPECS
                or bar not in SPECS[item["templateId"]]["allowedBars"]
                or not isinstance(item.get("parameters"), dict)):
            raise InputError("候选复测包含无效模板或参数。")
        candidate_id = item.get("candidateId", item["templateId"])
        if not isinstance(candidate_id, str) or not candidate_id or candidate_id in ids:
            raise InputError("候选唯一 ID 缺失或重复。")
        ids.add(candidate_id)
        derived = item.get("derivedKind")
        if derived is not None and (derived != "breakout-filter" or item["templateId"] != "double-ma"):
            raise InputError("派生候选类型无效。")
        version = item.get("strategyVersion")
        if version is None:
            version = "cand-" + sha256(json.dumps({
                "candidateId": candidate_id, "templateId": item["templateId"],
                "parameters": item["parameters"], "derivedKind": derived,
                "instId": payload.get("instId"), "bar": bar, "capital": payload.get("capital"),
            }, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()).hexdigest()[:16]
        normalized.append({**item, "candidateId": candidate_id, "strategyVersion": version,
                           "derivedKind": derived})
    candidate_versions = payload.get("candidateVersions")
    if candidate_versions is not None:
        if not isinstance(candidate_versions, dict) or set(candidate_versions) != ids:
            raise InputError("候选版本集合与冻结请求不一致。")
        for item in normalized:
            if candidate_versions[item["candidateId"]] != item["strategyVersion"]:
                raise InputError("候选策略版本与冻结请求不一致。")
    registered_cases = payload.get("registeredCases")
    if registered_cases is not None:
        if not isinstance(registered_cases, list) or len(registered_cases) != len(normalized):
            raise InputError("登记候选与冻结请求数量不一致。")
        expected = {item["candidateId"]: item for item in normalized}
        for item in registered_cases:
            if not isinstance(item, dict) or item.get("candidateId") not in expected:
                raise InputError("存在未登记的额外候选。")
            current = expected[item["candidateId"]]
            if (item.get("templateId") != current["templateId"]
                    or item.get("parameters") != current["parameters"]
                    or item.get("strategyVersion") != current["strategyVersion"]):
                raise InputError("登记候选身份、参数或版本与冻结请求不一致。")
    derived_cases = [item for item in normalized if item.get("derivedKind") == "breakout-filter"]
    breakout = payload.get("breakoutWindow")
    if breakout is None and derived_cases:
        raise InputError("已登记派生候选缺少对应派生参数。")
    if breakout is not None:
        if len(derived_cases) != 1:
            raise InputError("额外派生候选必须先在请求中登记。")
        breakout = number(breakout, "突破周期", 2, 99, integer=True)
        if not any(item["templateId"] == "double-ma" and item.get("derivedKind") is None
                   for item in normalized):
            raise InputError("突破因子需要双均线对照组。")
    shared_warmup = max(warmup_count(SPECS[item["templateId"]], bar) for item in normalized)
    funding = tuple((int(row["time"]) // 1000, number(row["rate"], "实际资金费率", -1, 1))
                    for row in payload.get("funding", []))
    inputs = [{**item, "id": item["candidateId"],
               "name": ("双均线 + 突破因子" if item.get("derivedKind") == "breakout-filter"
                        else SPECS[item["templateId"]]["name"])}
              for item in normalized]
    digest = sha256(json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()).hexdigest()
    rows = []
    for item in inputs:
        request = {**payload, "templateId": item["templateId"], "parameters": item["parameters"]}
        result = {"id": item["id"], "templateId": item["templateId"], "name": item["name"],
                  "parameters": item["parameters"], "strategyVersion": item["strategyVersion"]}
        factor = None
        if item.get("derivedKind") == "breakout-filter":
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
