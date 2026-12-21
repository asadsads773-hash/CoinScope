"""Deterministic, validation-only strategy competition over frozen inputs.

The module owns the decision layer only: ranking, elimination, baseline
increment, cost stress and sample/completeness evidence. Replays stay in
``candidate_workbench.compare`` and are loaded lazily so the decision layer can
be tested without importing vn.py. The output may form a candidate record; it
never starts a strategy or places an order.
"""
from datetime import datetime, timezone
from hashlib import sha256
import json
import math


SCHEMA_VERSION = 1
ALGORITHM_VERSION = "v12-strategy-competition-2"
TASK_TYPE = "STRATEGY_COMPETITION"
MAX_CANDIDATES = 15
REFERENCE_TASK_TYPES = ("BACKTEST", "FACTOR_MINING", "FUSION_EXPERIMENT", "OUT_OF_SAMPLE")
DEFAULT_RISK = {"minClosedTrades": 10, "minTradingDays": 30.0, "maxDrawdownPercent": 10.0}
EVIDENCE_TASK_TYPES = ("FORWARD_VALIDATION", "OUT_OF_SAMPLE")


class CompetitionError(ValueError):
    """A bounded, user-visible competition input or execution failure."""

    def __init__(self, code, message, status=422):
        super().__init__(message)
        self.code = code
        self.status = status


def _canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
                      allow_nan=False).encode("utf-8")


def _digest(value):
    return sha256(_canonical(value)).hexdigest()


def _text(value, label, maximum=256):
    if not isinstance(value, str) or not value.strip() or len(value) > maximum:
        raise CompetitionError("INPUT_INVALID", f"{label}必须为不超过 {maximum} 字符的非空文本。", 400)
    return value.strip()


def _number(value, label, minimum, maximum):
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value):
        raise CompetitionError("INPUT_INVALID", f"{label}必须为有限数值。", 400)
    if value < minimum or value > maximum:
        raise CompetitionError("INPUT_INVALID", f"{label}需在 {minimum} 至 {maximum} 范围内。", 400)
    return float(value)


def _timestamp(value, label):
    text = _text(value, label, 64)
    try:
        parsed = datetime.fromisoformat(text.replace("Z", "+00:00"))
    except ValueError as error:
        raise CompetitionError("INPUT_INVALID", f"{label}不是有效的 ISO 时间。", 400) from error
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise CompetitionError("INPUT_INVALID", f"{label}必须带时区。", 400)
    return parsed.astimezone(timezone.utc)


def _window(value, label):
    if not isinstance(value, dict) or set(value) != {"from", "to"}:
        raise CompetitionError("INPUT_INVALID", f"{label}必须包含 from 与 to。", 400)
    start, end = _timestamp(value["from"], label + ".from"), _timestamp(value["to"], label + ".to")
    if start >= end:
        raise CompetitionError("INPUT_INVALID", f"{label}结束时间必须晚于开始时间。", 400)
    return {"from": start.isoformat(), "to": end.isoformat(), "_from": start, "_to": end}


def _risk(value):
    if value is None:
        return dict(DEFAULT_RISK)
    if not isinstance(value, dict) or set(value) - set(DEFAULT_RISK):
        raise CompetitionError("INPUT_INVALID", "风险约束包含未知字段。", 400)
    trades = value.get("minClosedTrades", DEFAULT_RISK["minClosedTrades"])
    if isinstance(trades, bool) or not isinstance(trades, int) or not 0 <= trades <= 100000:
        raise CompetitionError("INPUT_INVALID", "minClosedTrades 必须为非负整数。", 400)
    return {
        "minClosedTrades": trades,
        "minTradingDays": _number(value.get("minTradingDays", DEFAULT_RISK["minTradingDays"]),
                                  "minTradingDays", 0, 3650),
        "maxDrawdownPercent": _number(value.get("maxDrawdownPercent", DEFAULT_RISK["maxDrawdownPercent"]),
                                      "maxDrawdownPercent", 0, 100),
    }


def _references(value):
    if value is None:
        return []
    if not isinstance(value, list) or len(value) > 64:
        raise CompetitionError("REFERENCE_INVALID", "引用结果必须为至多 64 项的数组。", 400)
    result, seen = [], set()
    required = {"taskType", "taskId", "inputDigest", "resultDigest", "algorithmVersion"}
    for index, item in enumerate(value):
        if not isinstance(item, dict) or not required <= set(item) or set(item) - required - {"verified"}:
            raise CompetitionError("REFERENCE_INVALID", f"第 {index + 1} 条引用缺少必要字段。", 400)
        task_type = _text(item["taskType"], "引用任务类型", 32)
        if task_type not in REFERENCE_TASK_TYPES:
            raise CompetitionError("REFERENCE_INVALID", f"不支持引用任务类型 {task_type}。", 400)
        if item.get("verified") is not True:
            raise CompetitionError("REFERENCE_UNVERIFIED", "引用结果必须由登记服务核验后才能参与比较。", 422)
        task_id = _text(item["taskId"], "引用任务编号", 64)
        for key in ("inputDigest", "resultDigest"):
            digest = _text(item[key], "引用摘要", 64)
            if len(digest) != 64 or any(character not in "0123456789abcdef" for character in digest):
                raise CompetitionError("REFERENCE_INVALID", f"引用 {key} 必须为小写 SHA-256。", 400)
        if (task_type, task_id) in seen:
            raise CompetitionError("REFERENCE_INVALID", "引用任务不得重复。", 400)
        seen.add((task_type, task_id))
        result.append({
            "taskType": task_type,
            "taskId": task_id,
            "inputDigest": item["inputDigest"],
            "resultDigest": item["resultDigest"],
            "algorithmVersion": _text(item["algorithmVersion"], "引用算法版本", 160),
            "verified": True,
        })
    return sorted(result, key=lambda row: (row["taskType"], row["taskId"]))


def _identity_key(identity):
    return (identity["candidateId"], identity["templateId"],
            _digest(identity["parameters"]), identity["strategyVersion"])


def _candidate(value, label, maximum=128):
    if not isinstance(value, dict):
        raise CompetitionError("INPUT_INVALID", f"{label}必须是对象。", 400)
    allowed = {"candidateId", "templateId", "parameters", "strategyVersion", "derivedKind"}
    if set(value) - allowed:
        raise CompetitionError("INPUT_INVALID", f"{label}包含未知字段。", 400)
    template_id = _text(value.get("templateId"), label + ".templateId", 64)
    parameters = value.get("parameters")
    if not isinstance(parameters, dict):
        raise CompetitionError("INPUT_INVALID", f"{label}.parameters必须是对象。", 400)
    candidate_id = value.get("candidateId")
    candidate_id = template_id if candidate_id is None else _text(
        candidate_id, label + ".candidateId", maximum)
    version = value.get("strategyVersion")
    version = None if version is None else _text(version, label + ".strategyVersion", maximum)
    derived = value.get("derivedKind")
    if derived is not None and derived != "breakout-filter":
        raise CompetitionError("INPUT_INVALID", f"{label}.derivedKind 仅支持 breakout-filter。", 400)
    return {
        "candidateId": candidate_id,
        "templateId": template_id,
        "parameters": parameters,
        "strategyVersion": version,
        "derivedKind": derived,
    }


def _derived_strategy_version(case, settings):
    return "cand-" + _digest({
        "candidateId": case["candidateId"],
        "templateId": case["templateId"],
        "parameters": case["parameters"],
        "derivedKind": case.get("derivedKind"),
        "instId": settings["instId"],
        "bar": settings["bar"],
        "capital": settings.get("capital"),
        "rate": settings.get("rate"),
        "slippageBps": settings.get("slippageBps"),
        "unitVolume": settings.get("unitVolume"),
        "includeFunding": settings.get("includeFunding"),
        "breakoutWindow": settings.get("breakoutWindow"),
    })[:16]


def _registration(value, cases, settings):
    by_id = {item["candidateId"]: item for item in cases}
    if value is None:
        selected = []
        for item in cases:
            selected.append({
                **item,
                "strategyVersion": item.get("strategyVersion") or _derived_strategy_version(item, settings),
            })
        return {
            "mode": "ORDINARY_REPLAY_COMPARISON",
            "validationWindow": None,
            "holdoutWindow": None,
            "candidates": sorted(selected, key=lambda row: row["candidateId"]),
            "evidence": None,
            "registrationVerified": False,
        }
    if not isinstance(value, dict):
        raise CompetitionError("REGISTRATION_INVALID", "登记必须是对象。", 400)
    required = {"validationWindow", "holdoutWindow", "candidates", "evidence"}
    if set(value) != required:
        raise CompetitionError("REGISTRATION_INVALID", "登记必须完整包含验证期、保留期、候选版本与证据。", 400)
    allowed = set(value) - {"validationWindow", "holdoutWindow", "candidates", "evidence"}
    if allowed:
        raise CompetitionError("REGISTRATION_INVALID", "登记包含未知字段。", 400)
    validation = _window(value.get("validationWindow"), "registration.validationWindow")
    holdout = _window(value.get("holdoutWindow"), "registration.holdoutWindow")
    if validation["_from"] < holdout["_to"] and holdout["_from"] < validation["_to"]:
        raise CompetitionError("HOLDOUT_OVERLAPS_SELECTION", "登记验证期与保留期不得重叠。", 422)
    raw_candidates = value.get("candidates")
    if not isinstance(raw_candidates, list):
        raise CompetitionError("REGISTRATION_INVALID", "登记候选必须为数组。", 400)
    registered = []
    for index, item in enumerate(raw_candidates):
        candidate = _candidate(item, f"registration.candidates[{index}]")
        if not candidate["strategyVersion"]:
            raise CompetitionError("REGISTRATION_INVALID", "登记候选必须提供明确的策略版本。", 400)
        registered.append(candidate)
    if not registered:
        raise CompetitionError("REGISTRATION_INVALID", "登记必须包含候选版本。", 400)
    keys = [_identity_key(item) for item in registered]
    if len(set(keys)) != len(keys):
        raise CompetitionError("REGISTRATION_INVALID", "登记候选身份不得重复。", 400)
    registered_by_id = {item["candidateId"]: item for item in registered}
    if set(registered_by_id) != set(by_id):
        raise CompetitionError("REGISTRATION_MISMATCH",
                               "登记候选集合与冻结请求不一致。", 422)
    for candidate_id, case in by_id.items():
        registered_case = registered_by_id[candidate_id]
        if (registered_case["templateId"] != case["templateId"]
                or registered_case["parameters"] != case["parameters"]
                or registered_case.get("derivedKind") != case.get("derivedKind")):
            raise CompetitionError("REGISTRATION_MISMATCH",
                                   "登记候选与冻结请求的身份或参数不一致。", 422)
        if case.get("strategyVersion") not in (None, registered_case["strategyVersion"]):
            raise CompetitionError("REGISTRATION_MISMATCH", "冻结请求的策略版本与登记不一致。", 422)
    evidence_value = value.get("evidence")
    if not isinstance(evidence_value, list) or len(evidence_value) != 1:
        raise CompetitionError("EVIDENCE_INVALID", "验证冠军必须绑定一条可信登记证据。", 422)
    item = evidence_value[0]
    if not isinstance(item, dict):
        raise CompetitionError("EVIDENCE_INVALID", "验证证据格式无效。", 400)
    evidence = {
        "taskType": _text(item.get("taskType"), "证据任务类型", 32),
        "taskId": _text(item.get("taskId"), "证据任务编号", 64),
        "versionNumber": item.get("versionNumber"),
        "candidateId": _text(item.get("candidateId"), "证据候选编号", 128),
        "strategyVersion": _text(item.get("strategyVersion"), "证据策略版本", 128),
        "window": _window(item.get("window"), "证据窗口"),
        "inputDigest": _text(item.get("inputDigest"), "证据输入摘要", 64),
        "resultDigest": _text(item.get("resultDigest"), "证据结果摘要", 64),
        "verified": item.get("verified") is True,
    }
    if evidence["taskType"] not in EVIDENCE_TASK_TYPES or not evidence["verified"]:
        raise CompetitionError("EVIDENCE_INVALID", "验证证据必须来自已核验的登记验证任务。", 422)
    linked = registered_by_id.get(evidence["candidateId"])
    if linked is None or linked["strategyVersion"] != evidence["strategyVersion"]:
        raise CompetitionError("EVIDENCE_VERSION_MISMATCH",
                               "验证证据必须绑定登记候选的具体策略版本。", 422)
    if isinstance(evidence["versionNumber"], bool) or not isinstance(
            evidence["versionNumber"], int) or evidence["versionNumber"] < 1:
        raise CompetitionError("EVIDENCE_INVALID", "证据必须绑定具体版本号。", 422)
    for key in ("inputDigest", "resultDigest"):
        if len(evidence[key]) != 64 or any(
                character not in "0123456789abcdef" for character in evidence[key]):
            raise CompetitionError("EVIDENCE_INVALID", f"证据 {key} 必须为小写 SHA-256。", 422)
    evidence_window = evidence["window"]
    if (evidence_window["_from"] < validation["_from"] or evidence_window["_to"] > validation["_to"]):
        raise CompetitionError("EVIDENCE_WINDOW_MISMATCH", "证据窗口超出登记验证期。", 422)
    if evidence_window["_from"] < holdout["_to"] and holdout["_from"] < evidence_window["_to"]:
        raise CompetitionError("HOLDOUT_OVERLAPS_SELECTION", "证据窗口不得触碰最终保留期。", 422)
    return {
        "mode": "REGISTERED_VALIDATION",
        "validationWindow": {"from": validation["from"], "to": validation["to"]},
        "holdoutWindow": {"from": holdout["from"], "to": holdout["to"]},
        "candidates": sorted(registered, key=lambda row: row["candidateId"]),
        "evidence": [{
            "taskType": evidence["taskType"],
            "taskId": evidence["taskId"],
            "versionNumber": evidence["versionNumber"],
            "candidateId": evidence["candidateId"],
            "strategyVersion": evidence["strategyVersion"],
            "window": {"from": evidence_window["from"], "to": evidence_window["to"]},
            "inputDigest": evidence["inputDigest"],
            "resultDigest": evidence["resultDigest"],
            "verified": True,
        }],
        "registrationVerified": True,
    }


def _normalize(payload):
    if not isinstance(payload, dict):
        raise CompetitionError("INPUT_INVALID", "策略竞争请求必须是 JSON 对象。", 400)
    required = {"instId", "bar", "cases", "baselineId"}
    missing = required - set(payload)
    if missing:
        raise CompetitionError("INPUT_INVALID", "策略竞争请求缺少：" + "、".join(sorted(missing)) + "。", 400)
    inst_id = _text(payload["instId"], "合约", 64)
    bar = _text(payload["bar"], "周期", 8)
    cases = payload.get("cases")
    if not isinstance(cases, list) or not 2 <= len(cases) <= MAX_CANDIDATES:
        raise CompetitionError("INPUT_INVALID", "策略竞争需要 2 至 15 个候选。", 400)
    normalized_cases = []
    ids = []
    for index, item in enumerate(cases):
        candidate = _candidate(item, f"cases[{index}]")
        if candidate["candidateId"] in ids:
            raise CompetitionError("INPUT_INVALID", "候选唯一 ID 不得重复。", 400)
        ids.append(candidate["candidateId"])
        normalized_cases.append(candidate)
    normalized_cases.sort(key=lambda item: item["candidateId"])
    if len(set(ids)) != len(ids):
        raise CompetitionError("INPUT_INVALID", "策略竞争候选不得重复。", 400)
    baseline = _text(payload["baselineId"], "基准候选", 64)
    if baseline not in ids:
        raise CompetitionError("BASELINE_MISSING", "基准候选必须属于本次参与比较的候选。", 422)
    if "selectionWindow" in payload or "holdoutWindow" in payload:
        raise CompetitionError("REGISTRATION_INVALID",
                               "验证期与保留期必须来自完整可信登记，不能由回放请求直接声明。", 422)
    capital = _number(payload.get("capital", 10000), "回放资金", 100, 100000000)
    settings = {
        "instId": inst_id, "bar": bar, "capital": capital,
        "rate": payload.get("rate", 0.0005), "slippageBps": payload.get("slippageBps", 2),
        "unitVolume": payload.get("unitVolume", 1),
        "includeFunding": payload.get("includeFunding"),
        "breakoutWindow": payload.get("breakoutWindow"),
    }
    registration = _registration(payload.get("registration"), normalized_cases, settings)
    normalized_cases = registration["candidates"]
    selection = None if registration["validationWindow"] is None else _window(
        registration["validationWindow"], "validationWindow")
    holdout = None if registration["holdoutWindow"] is None else _window(
        registration["holdoutWindow"], "holdoutWindow")
    risk = _risk(payload.get("risk"))
    references = _references(payload.get("references"))
    task_id = payload.get("taskId")
    if task_id is not None:
        task_id = _text(task_id, "任务编号", 64)
    compare_keys = {
        "instId", "bar", "bars", "unitVolume", "capital", "rate", "slippageBps", "includeFunding",
        "breakoutWindow", "candles", "funding", "instrument", "fundingEvents", "dataSource",
        "start", "end", "priceTick",
    }
    compare_payload = {key: payload[key] for key in compare_keys if key in payload}
    compare_payload["instId"] = inst_id
    compare_payload["bar"] = bar
    compare_payload["cases"] = normalized_cases
    compare_payload["candidateVersions"] = {
        item["candidateId"]: item["strategyVersion"] for item in registration["candidates"]}
    compare_payload["registeredCases"] = registration["candidates"]
    if "capital" in payload:
        compare_payload["capital"] = _number(payload["capital"], "回放资金", 100, 100000000)
    binding = {
        "instId": inst_id,
        "bar": bar,
        "cases": normalized_cases,
        "baselineId": baseline,
        "capital": compare_payload.get("capital", 10000),
        "rate": compare_payload.get("rate", 0.0005),
        "slippageBps": compare_payload.get("slippageBps", 2),
        "unitVolume": compare_payload.get("unitVolume", 1),
        "includeFunding": compare_payload.get("includeFunding"),
        "breakoutWindow": compare_payload.get("breakoutWindow"),
        "risk": risk,
        "registration": registration,
        "references": references,
        "candles": payload.get("candles"),
        "start": payload.get("start"),
        "end": payload.get("end"),
        "funding": payload.get("funding"),
        "instrument": payload.get("instrument"),
    }
    return {
        "compare": compare_payload,
        "baselineId": baseline,
        "risk": risk,
        "selection": selection,
        "holdout": holdout,
        "registration": registration,
        "references": references,
        "taskId": task_id,
        "inputDigest": _digest({"algorithmVersion": ALGORITHM_VERSION, **binding}),
        "binding": binding,
    }


def _default_evaluate(payload):
    from candidate_workbench import compare
    return compare(payload)


def _holdout_leakage(binding, holdout):
    if holdout is None:
        return False
    for key in ("start", "end"):
        value = binding.get(key)
        if value is None:
            continue
        try:
            stamp = _timestamp(value, f"输入窗口 {key}")
        except CompetitionError:
            continue
        if holdout["_from"] <= stamp < holdout["_to"]:
            return True
    for candle in binding.get("candles") or []:
        try:
            stamp = _timestamp(candle["datetime"], "K 线时间")
        except (CompetitionError, KeyError, TypeError):
            continue
        if holdout["_from"] <= stamp < holdout["_to"]:
            return True
    for funding in binding.get("funding") or []:
        try:
            stamp = datetime.fromtimestamp(int(funding["time"]) / 1000, tz=timezone.utc)
        except (CompetitionError, KeyError, TypeError, ValueError, OverflowError):
            continue
        if holdout["_from"] <= stamp < holdout["_to"]:
            return True
    return False


def _metrics(case):
    paths = case.get("paths")
    if not isinstance(paths, dict) or not paths:
        return None
    try:
        values = list(paths.values())
        worst = min(values, key=lambda path: path["baseline"]["stressNetPnl"])
        base = worst["baseline"]
        segments = case.get("segments")
        if not isinstance(segments, list) or not segments:
            return None
        return {
            "netUsdt": float(base["netPnl"]),
            "stressNetUsdt": float(case["stressNetPnl"]),
            "stressNetFromPathUsdt": float(base["stressNetPnl"]),
            "baseMaxDrawdownPercent": max(float(path["baseline"]["maxDrawdownPercent"]) for path in values),
            "maxDrawdownPercent": float(case["stressMaxDrawdownPercent"]),
            "fundingUsdt": float(case.get("fundingPnl", 0.0)),
            "baseCostUsdt": float(base.get("totalCost", 0.0)),
            "stressCostUsdt": float(case.get("stressTotalCost", base.get("stressTotalCost", 0.0))),
            "closedTradeCount": int(case["closedTradeCount"]),
            "tradingDays": min(float(path["baseline"]["tradingDays"]) for path in values),
            "segments": len(segments),
            "segmentClosedTrades": [int(segment["closedTradeCount"]) for segment in segments],
        }
    except (KeyError, TypeError, ValueError):
        return None


def _reasons(metrics, candidate_id, baseline_id, baseline_metrics, risk, error):
    reasons = []
    if error:
        return [{"code": "EXECUTION_ERROR", "message": f"回放失败：{error}"}]
    if metrics is None:
        return [{"code": "INCOMPLETE_EVIDENCE", "message": "回放缺少完整路径、分段或样本信息。"}]
    if metrics["closedTradeCount"] < risk["minClosedTrades"] or metrics["tradingDays"] < risk["minTradingDays"]:
        reasons.append({
            "code": "INSUFFICIENT_SAMPLE",
            "message": (f"样本不足：完整平仓 {metrics['closedTradeCount']} 次、"
                        f"交易覆盖 {metrics['tradingDays']:.1f} 天，低于统一门槛 "
                        f"{risk['minClosedTrades']} 次 / {risk['minTradingDays']:.1f} 天。"),
        })
    if metrics["netUsdt"] <= 0:
        reasons.append({"code": "NON_POSITIVE_NET", "message": "验证期净收益不为正。"})
    elif metrics["stressNetUsdt"] <= 0:
        reasons.append({"code": "COST_STRESS_FAILED", "message": "双倍成本后净收益不为正，表现依赖成本假设。"})
    if metrics["maxDrawdownPercent"] > risk["maxDrawdownPercent"]:
        reasons.append({
            "code": "DRAWDOWN_LIMIT",
            "message": f"最大回撤 {metrics['maxDrawdownPercent']:.3f}% 超过统一预算 {risk['maxDrawdownPercent']:.3f}%。",
        })
    if candidate_id != baseline_id and baseline_metrics is not None:
        if metrics["netUsdt"] <= baseline_metrics["netUsdt"]:
            reasons.append({
                "code": "BENCHMARK_NOT_BEATEN",
                "message": "验证期净收益未超过指定基准，不能以单边行情收益替代策略增量。",
            })
    return reasons


def _performance_key(candidate):
    metrics = candidate.get("metrics")
    if metrics is None or candidate.get("error"):
        return None
    return (-metrics["netUsdt"], -metrics["stressNetUsdt"], metrics["maxDrawdownPercent"],
            -metrics["closedTradeCount"])


def _rank(candidates):
    ordered = sorted(candidates, key=lambda row: (
        row["status"] not in ("QUALIFIED", "REPLAY_RANKED"),
        row.get("metrics") is None,
        row.get("error") is not None,
        _performance_key(row) or (0.0, 0.0, 0.0, 0.0),
        row["candidateId"],
    ))
    groups = {}
    for row in ordered:
        if row.get("metrics") is None or row.get("error"):
            continue
        groups.setdefault(_performance_key(row), []).append(row["candidateId"])
    dense, previous = 0, object()
    for row in ordered:
        key = _performance_key(row)
        if key is None:
            row["rank"] = None
            row["tied"] = False
            row["tiedWith"] = []
        else:
            if key != previous:
                dense += 1
                previous = key
            row["rank"] = dense
            tied = groups[key]
            row["tied"] = len(tied) > 1
            row["tiedWith"] = sorted(item for item in tied if item != row["candidateId"])
    return ordered


def run_competition(payload, evaluate=None):
    """Evaluate frozen candidates and return one deterministic competition report."""
    normalized = _normalize(payload)
    baseline_id = normalized["baselineId"]
    selection, holdout = normalized["selection"], normalized["holdout"]
    if _holdout_leakage(normalized["binding"], holdout):
        raise CompetitionError("HOLDOUT_LEAKAGE", "竞争输入包含最终保留期数据，拒绝用于验证期选拔。", 422)
    runner = evaluate or _default_evaluate
    try:
        report = runner(dict(normalized["compare"]))
    except CompetitionError:
        raise
    except Exception as error:
        raise CompetitionError("COMPUTE_FAILED", f"候选回放失败：{error}", 422) from error
    if not isinstance(report, dict) or not isinstance(report.get("cases"), list):
        raise CompetitionError("COMPUTE_INVALID", "候选回放未返回有效结果。", 502)
    if report.get("instId") != normalized["binding"]["instId"] or report.get("bar") != normalized["binding"]["bar"]:
        raise CompetitionError("COMPUTE_INVALID", "候选回放结果与请求的合约或周期不一致。", 502)
    start = _timestamp(report["start"], "回放开始时间")
    end = _timestamp(report["end"], "回放结束时间")
    if selection is not None and (start < selection["_from"] or end > selection["_to"]):
        raise CompetitionError("SELECTION_WINDOW_MISMATCH", "回放范围超出登记验证期，拒绝用于验证比较。", 422)
    settings = normalized["binding"]
    expected_ids = [item["candidateId"] for item in normalized["registration"]["candidates"]]
    if len(report["cases"]) != len(expected_ids):
        raise CompetitionError("CANDIDATE_SET_MISMATCH", "回放候选数量与冻结请求不一致。", 422)
    returned_ids = [case.get("id", case.get("templateId")) for case in report["cases"]]
    if sorted(returned_ids) != sorted(expected_ids):
        raise CompetitionError("CANDIDATE_SET_MISMATCH", "回放返回未登记候选或缺少冻结候选。", 422)
    if len(returned_ids) != len(set(returned_ids)):
        raise CompetitionError("CANDIDATE_SET_MISMATCH", "回放候选编号不得重复。", 422)
    rows = []
    for case in report["cases"]:
        candidate_id = case.get("id", case.get("templateId"))
        if not isinstance(candidate_id, str):
            raise CompetitionError("COMPUTE_INVALID", "候选回放缺少候选编号。", 502)
        registered = next(item for item in normalized["registration"]["candidates"]
                          if item["candidateId"] == candidate_id)
        if (case.get("templateId") != registered["templateId"]
                or case.get("parameters") != registered["parameters"]
                or case.get("strategyVersion") != registered["strategyVersion"]):
            raise CompetitionError("CANDIDATE_SET_MISMATCH",
                                   "回放模板、参数或策略版本与冻结请求不一致。", 422)
        metrics = None if case.get("error") else _metrics(case)
        rows.append({
            "candidateId": candidate_id,
            "templateId": case.get("templateId"),
            "name": case.get("name", candidate_id),
            "parameters": case.get("parameters", {}),
            "candidateVersion": registered["strategyVersion"],
            "strategyVersion": registered["strategyVersion"],
            "registered": True,
            "error": case.get("error"),
            "metrics": metrics,
            "dataComplete": metrics is not None and case.get("error") is None,
            "dataIssues": ([] if metrics is not None else [
                "回放缺少完整路径、分段或样本信息" if not case.get("error") else str(case["error"])]),
        })
    baseline_row = next((row for row in rows if row["candidateId"] == baseline_id), None)
    if baseline_row is None:
        raise CompetitionError("BASELINE_UNAVAILABLE", "基准候选未出现在回放结果中。", 502)
    if baseline_row["metrics"] is None:
        raise CompetitionError("BASELINE_UNAVAILABLE", "基准候选回放失败或数据不完整，无法计算增量。", 502)
    baseline_metrics = baseline_row["metrics"]
    if (baseline_metrics["closedTradeCount"] < normalized["risk"]["minClosedTrades"]
            or baseline_metrics["tradingDays"] < normalized["risk"]["minTradingDays"]):
        raise CompetitionError("BASELINE_INSUFFICIENT_SAMPLE",
                               "基准候选样本不足，不能据此比较并形成冠军。", 422)
    challengers = []
    for row in rows:
        metrics = row["metrics"]
        if row["candidateId"] == baseline_id:
            row.update(status="BENCHMARK", benchmarkDelta=None, rank=None,
                       tied=False, tiedWith=[], eligible=False)
            continue
        reasons = _reasons(metrics, row["candidateId"], baseline_id, baseline_metrics,
                           normalized["risk"], row["error"])
        eligible = not reasons and metrics is not None
        delta = None if metrics is None else {
            "netUsdt": metrics["netUsdt"] - baseline_metrics["netUsdt"],
            "stressNetUsdt": metrics["stressNetUsdt"] - baseline_metrics["stressNetUsdt"],
            "maxDrawdownPercentagePoints":
                metrics["maxDrawdownPercent"] - baseline_metrics["maxDrawdownPercent"],
        }
        status = ("QUALIFIED" if normalized["registration"]["registrationVerified"]
                  else "REPLAY_RANKED") if eligible else "ELIMINATED"
        row.update(status=status, reasons=reasons,
                   benchmarkDelta=delta, eligible=eligible)
        challengers.append(row)
    ranked = _rank(challengers)
    qualified = [row for row in ranked if row["status"] == "QUALIFIED"]
    passed = [row for row in ranked if row["status"] in ("QUALIFIED", "REPLAY_RANKED")]
    champion = (qualified[0]["candidateId"]
                if normalized["registration"]["registrationVerified"] and qualified else None)
    all_eliminated = not passed
    for row in ranked:
        row["eliminationReasons"] = row.pop("reasons")
    baseline_row["eliminationReasons"] = []
    ordered_rows = [baseline_row] + ranked
    metrics_complete = all(row["metrics"] is not None for row in ordered_rows)
    reference_block = normalized["references"]
    registration_block = normalized["registration"]
    registered_mode = registration_block["registrationVerified"]
    capital = float(settings.get("capital", 10000))
    rate = float(settings.get("rate", 0.0005))
    slippage = float(settings.get("slippageBps", 2))
    result = {
        "schemaVersion": SCHEMA_VERSION,
        "taskType": TASK_TYPE,
        "algorithmVersion": ALGORITHM_VERSION,
        "taskId": normalized["taskId"],
        "executionMode": "research",
        "promotion": False,
        "strategyStarted": False,
        "ordersSubmitted": 0,
        "paperFillsConfirmedByExchange": False,
        "engine": report.get("engine"),
        "instId": settings["instId"],
        "bar": settings["bar"],
        "inputDigest": normalized["inputDigest"],
        "engineInputDigest": report.get("inputDigest"),
        "referenceDigest": _digest(reference_block),
        "references": reference_block,
        "capital": {
            "amountUsdt": capital,
            "scope": "PER_CANDIDATE_INDEPENDENT",
            "merged": False,
            "aggregateCapitalUsdt": None,
        },
        "cost": {
            "rate": rate,
            "slippageBps": slippage,
            "baseBps": round(rate * 10000 + slippage, 8),
            "stressMultiplier": 2,
            "stressBps": round((rate * 10000 + slippage) * 2, 8),
            "fundingIncluded": bool(settings.get("includeFunding")),
        },
        "risk": normalized["risk"],
        "selection": {
            "window": ("REGISTERED_VALIDATION" if registered_mode
                       else "ORDINARY_REPLAY_COMPARISON"),
            "from": report["start"],
            "to": report["end"],
            "holdoutUsedForComparison": False,
            "holdoutConsumed": False,
            "holdoutWindow": None if holdout is None else {
                "from": holdout["from"], "to": holdout["to"]},
            "method": ("verified-registration-validation-ranking" if registered_mode
                       else "ordinary-replay-comparison"),
            "independentValidationChampion": bool(champion),
        },
        "registration": registration_block if registered_mode else None,
        "registrationStatus": "VERIFIED" if registered_mode else "ABSENT",
        "registeredCandidateCount": len(rows),
        "unregisteredCandidateCount": 0,
        "budget": {
            "scope": "PER_CANDIDATE_INDEPENDENT",
            "amountUsdt": capital,
            "smallCapital": capital < 10000,
            "deployedCapitalUsdt": 0.0,
            "ordersSubmitted": 0,
            "limited": True,
            "reason": ("小资金研究回放口径，按同一受限预算比较，不部署资金、不启动策略、不提交订单。"
                       if capital < 10000 else
                       "研究回放按同一受限预算比较，不部署资金、不启动策略、不提交订单。"),
        },
        "dataIntegrity": {
            "status": "COMPLETE" if metrics_complete and len(rows) == len(report["cases"]) else "INCOMPLETE",
            "instId": settings["instId"],
            "bar": settings["bar"],
            "bars": int(report.get("bars", 0)),
            "warmupBars": int(report.get("warmupBars", 0)),
            "start": report["start"],
            "end": report["end"],
            "fundingEvents": int(report.get("fundingEvents", 0)),
            "candidateCount": len(rows),
            "computedCount": sum(1 for row in rows if row["metrics"] is not None),
            "segmentsPerCandidate": 3,
        },
        "baselineId": baseline_id,
        "candidates": ordered_rows,
        "ranking": [row["candidateId"] for row in ranked],
        "champion": champion,
        "allEliminated": all_eliminated,
        "candidateRecord": None if champion is None else {
            "state": "CANDIDATE_ONLY",
            "candidateId": champion,
            "promotion": False,
            "executionStarted": False,
            "requiresIndependentObservation": True,
        },
        "noQualifiedStrategy": not qualified,
        "ordinaryReplayOnly": not registered_mode,
        "warnings": [
            ("本次使用完整登记与绑定版本/窗口/摘要的验证证据；冠军仅为研究候选记录，不晋级、不启动策略。"
             if registered_mode else
             "本次仅作普通回放比较；缺少可信验证登记，不选择独立验证冠军。"),
            "最终保留期与选择 K 线和输入窗口隔离，未参与比较，也未在本次回放中读取。",
            "每个候选使用相同资金、数据、交易时点、风险约束与成本口径独立回放，不合并本金，收益不可相加。",
            "历史回放成交由本地撮合引擎产生，不是交易所确认的模拟盘成交，也不是实盘成交。",
            "本轮预算受限，不部署资金；不启动策略、不创建交易会话、不提交任何订单。",
            "引用 23–26 的已登记结果仅用于证据追溯；未登记或校验失败的引用必须失败关闭。",
        ],
    }
    result["outputDigest"] = _digest(result)
    return result
