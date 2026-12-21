"""Locked, walk-forward out-of-sample evaluation.

The plan (time boundaries, embargo, label horizon and costs) is immutable before
parameter search. Development never receives the final holdout bars. A holdout
is evaluated only with parameters and standardization fitted beforehand.
"""
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from functools import partial
import hashlib
import json
import math

from instruments import valid_swap
from robustness import ContractDatasetEngine, summarize
from runner import (InputError, INTERVALS, MATCHING_RULE, SPECS, STRATEGY_VERSIONS,
                    _run_validated, engine_info, number, strategy_code_digest, validate,
                    warmup_count)


ALGORITHM_VERSION = "oos-walk-forward-2"
PLAN_SCHEMA_VERSION = 2
EVIDENCE_VERSION = "oos-evidence-v2"
DATASET = "coinscope-market-candles"
OBSERVATION_TYPES = ("HISTORICAL_BLIND", "PREREGISTERED_FORWARD")
MIN_WINDOW_SAMPLES = 300
MIN_FOLDS = 2
MAX_FOLDS = 12
MAX_BARS = 3000


def _canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
                      allow_nan=False).encode("utf-8")


def _digest(value):
    return hashlib.sha256(_canonical(value)).hexdigest()


def _decimal_text(value):
    decimal = Decimal(str(value))
    if not decimal.is_finite():
        raise InputError("数值必须有限。")
    if decimal == 0:
        return "0"
    text = format(decimal, "f")
    if "." in text:
        text = text.rstrip("0").rstrip(".")
    return text


def _norm_numbers(value):
    if isinstance(value, bool) or value is None or isinstance(value, str):
        return value
    if isinstance(value, (int, float, Decimal)):
        return _decimal_text(value)
    if isinstance(value, dict):
        return {str(key): _norm_numbers(item) for key, item in sorted(value.items())}
    if isinstance(value, (list, tuple)):
        return [_norm_numbers(item) for item in value]
    raise InputError("样本外请求包含不支持的值。")


def _norm_candle(row):
    if not isinstance(row, dict):
        raise InputError("历史 K 线格式无效。")
    return {
        "confirmed": row.get("confirmed") is True,
        "datetime": row.get("datetime"),
        "open": _decimal_text(row.get("open")),
        "high": _decimal_text(row.get("high")),
        "low": _decimal_text(row.get("low")),
        "close": _decimal_text(row.get("close")),
        "volume": _decimal_text(row.get("volume")),
    }


def candles_digest(candles):
    if not isinstance(candles, list):
        raise InputError("历史 K 线必须为数组。")
    return _digest([_norm_candle(row) for row in candles])


def instrument_digest(instrument):
    if not isinstance(instrument, dict):
        raise InputError("合约规格必须为对象。")
    keys = ("instId", "ctType", "settleCcy", "ctValCcy", "state",
            "ctVal", "lotSz", "minSz", "tickSz")
    return _digest({key: _norm_numbers(instrument.get(key)) for key in keys})


def input_digest(mode, plan_digest, parameter_digest, data_digest, contract_digest):
    return _digest({
        "algorithmVersion": ALGORITHM_VERSION,
        "mode": mode,
        "planDigest": plan_digest,
        "parameterDigest": parameter_digest,
        "dataDigest": data_digest,
        "instrumentDigest": contract_digest,
    })


def _contract_lock(instrument):
    if not isinstance(instrument, dict):
        raise InputError("合约规格必须为对象。")
    text_keys = ("instId", "ctType", "settleCcy", "ctValCcy", "state")
    number_keys = ("ctVal", "lotSz", "minSz", "tickSz")
    result = {}
    for key in text_keys:
        value = instrument.get(key)
        if not isinstance(value, str) or not value.strip():
            raise InputError("合约规格缺少有效文本字段。")
        result[key] = value
    for key in number_keys:
        try:
            value = instrument.get(key)
            if isinstance(value, bool) or value is None:
                raise TypeError
            result[key] = _decimal_text(value)
        except (TypeError, ValueError, ArithmeticError):
            raise InputError("合约规格缺少有效数值字段。") from None
    return result


def build_execution_lock(plan, instrument, spec, settings):
    """Freeze the exact strategy, contract and execution assumptions of a plan."""
    if not isinstance(plan, dict) or not isinstance(settings, dict):
        raise InputError("无法构造执行锁。")
    contract = _contract_lock(instrument)
    costs = plan.get("costs")
    if not isinstance(costs, dict):
        raise InputError("执行锁缺少成本假设。")
    engine = engine_info()
    if not isinstance(engine, dict):
        raise InputError("无法读取策略引擎版本。")
    return {
        "algorithmVersion": ALGORITHM_VERSION,
        "templateId": plan["templateId"],
        "strategyVersion": settings["strategyVersion"],
        "strategyCodeDigest": strategy_code_digest(spec["class"]),
        "engine": {
            "name": engine["name"],
            "version": engine["version"],
            "ctaVersion": engine["ctaVersion"],
            "ctaCommit": engine["ctaCommit"],
        },
        "matchingRule": settings["matchingRule"],
        "contract": contract,
        "execution": {
            "capital": _decimal_text(costs["capital"]),
            "rate": _decimal_text(costs["rate"]),
            "slippageBps": _decimal_text(costs["slippageBps"]),
            "unitVolume": _decimal_text(costs["unitVolume"]),
            "priceTick": contract["tickSz"],
            "includeFunding": settings.get("includeFunding", False),
            "seed": settings.get("seed", 0),
        },
    }


def execution_lock_digest(lock):
    return _digest(lock)


def _validate_execution_lock(plan):
    lock = plan.get("executionLock")
    expected_keys = {
        "algorithmVersion", "templateId", "strategyVersion", "strategyCodeDigest",
        "engine", "matchingRule", "contract", "execution",
    }
    if not isinstance(lock, dict) or set(lock) != expected_keys:
        raise InputError("锁定计划缺少完整执行锁。")
    if lock["algorithmVersion"] != ALGORITHM_VERSION or lock["templateId"] != plan["templateId"]:
        raise InputError("执行锁的算法或策略与锁定计划不一致。")
    if not isinstance(lock["strategyVersion"], str) or not lock["strategyVersion"].strip():
        raise InputError("执行锁缺少策略版本。")
    code_digest = lock["strategyCodeDigest"]
    if not isinstance(code_digest, str) or len(code_digest) != 64 or any(
            character not in "0123456789abcdef" for character in code_digest):
        raise InputError("执行锁缺少有效策略代码摘要。")
    if not isinstance(lock["engine"], dict) or set(lock["engine"]) != {
            "name", "version", "ctaVersion", "ctaCommit"}:
        raise InputError("执行锁缺少完整引擎版本。")
    if not isinstance(lock["matchingRule"], str) or not lock["matchingRule"].strip():
        raise InputError("执行锁缺少撮合口径。")
    if not isinstance(lock["contract"], dict) or set(lock["contract"]) != {
            "instId", "ctType", "settleCcy", "ctValCcy", "state",
            "ctVal", "lotSz", "minSz", "tickSz"}:
        raise InputError("执行锁缺少完整合约规格。")
    if lock["contract"]["instId"] != plan["instId"]:
        raise InputError("执行锁的合约与计划不一致。")
    if not isinstance(lock["execution"], dict) or set(lock["execution"]) != {
            "capital", "rate", "slippageBps", "unitVolume", "priceTick",
            "includeFunding", "seed"}:
        raise InputError("执行锁缺少完整执行口径。")
    for key in ("capital", "rate", "slippageBps", "unitVolume"):
        if lock["execution"][key] != plan["costs"][key]:
            raise InputError("执行锁的成本假设与计划不一致。")
    if lock["execution"]["priceTick"] != lock["contract"]["tickSz"]:
        raise InputError("执行锁的报价单位与合约不一致。")
    if plan.get("executionLockDigest") != execution_lock_digest(lock):
        raise InputError("执行锁摘要不匹配。")


def _holdout_basis(plan):
    return _digest({
        "schemaVersion": PLAN_SCHEMA_VERSION,
        "dataset": plan["dataset"],
        "instId": plan["instId"],
        "bar": plan["bar"],
        "intervalMs": INTERVALS[plan["bar"]] * 1000,
        "holdoutStartMs": plan["holdoutStartMs"],
        "holdoutEndMs": plan["holdoutEndMs"],
        "observationType": plan["observationType"],
    })


def _plan_basis(plan):
    return {key: value for key, value in plan.items() if key not in {"planDigest", "holdoutKey"}}


def holdout_key(plan):
    validate_plan(_plan_basis(plan))
    return _holdout_basis(plan)


def plan_digest(plan):
    return _digest(_plan_basis(plan))


def parameter_digest(parameters):
    return _digest(_norm_numbers(parameters))


def _integer(value, label, minimum, maximum):
    if isinstance(value, bool) or not isinstance(value, int) or not minimum <= value <= maximum:
        raise InputError(f"{label}必须为 {minimum} 至 {maximum} 的整数。")
    return value


def build_plan(payload):
    """Build a deterministic plan ending at the caller's latest closed boundary."""
    if not isinstance(payload, dict):
        raise InputError("样本外计划必须为 JSON 对象。")
    required = {
        "templateId", "instId", "bar", "anchorEndMs", "warmupBars",
        "initialTrainBars", "validationBars", "validationFolds", "embargoBars",
        "labelHorizonBars", "holdoutBars", "costs", "dataset", "observationType",
        "instrument",
    }
    if set(payload) != required:
        raise InputError("样本外计划字段不完整或包含未知字段。")
    for key in ("templateId", "instId", "bar"):
        if not isinstance(payload[key], str) or not payload[key].strip():
            raise InputError(f"{key} 必须为有效文本。")
    if payload["dataset"] != DATASET:
        raise InputError("样本外数据集不受支持。")
    if payload["observationType"] not in OBSERVATION_TYPES:
        raise InputError("观察类型必须为历史盲测或预注册前向观察。")
    if payload["templateId"] not in SPECS:
        raise InputError("请选择支持的策略模板。")
    if payload["bar"] not in INTERVALS:
        raise InputError("样本外验证仅支持 15m、1H、4H。")
    interval = INTERVALS[payload["bar"]]
    warmup = _integer(payload["warmupBars"], "预热根数", 0, 2000)
    initial = _integer(payload["initialTrainBars"], "初始训练根数", MIN_WINDOW_SAMPLES + 1, MAX_BARS)
    validation = _integer(payload["validationBars"], "滚动验证根数", MIN_WINDOW_SAMPLES + 1, MAX_BARS)
    folds = _integer(payload["validationFolds"], "滚动验证折数", MIN_FOLDS, MAX_FOLDS)
    embargo = _integer(payload["embargoBars"], "间隔根数", 1, 1000)
    horizon = _integer(payload["labelHorizonBars"], "标签跨度", 1, 20)
    holdout = _integer(payload["holdoutBars"], "最终保留根数", MIN_WINDOW_SAMPLES + 1, MAX_BARS)
    minimum_window = MIN_WINDOW_SAMPLES + horizon
    if min(initial, validation, holdout) < minimum_window:
        raise InputError("训练、每个滚动验证窗口和最终保留期都必须提供至少 300 个标签完整样本。")
    if embargo < horizon:
        raise InputError("间隔根数不得小于标签跨度，避免标签跨界。")
    anchor = _integer(payload["anchorEndMs"], "数据截止时间", 1, 10**15)
    if anchor % (interval * 1000):
        raise InputError("数据截止时间必须与所选周期对齐。")
    costs = payload["costs"]
    if not isinstance(costs, dict) or set(costs) != {"capital", "rate", "slippageBps", "unitVolume"}:
        raise InputError("成本与数量假设字段不完整。")
    capital = number(float(costs["capital"]), "验证资金", 200, 100000000)
    rate = number(float(costs["rate"]), "手续费率", 0.000001, 0.01)
    slippage = number(float(costs["slippageBps"]), "滑点基点", 0.01, 100)
    unit = number(float(costs["unitVolume"]), "每策略单位张数", 0.00000001, 100)
    dev_bars = initial + folds * (embargo + validation) + embargo
    unique_bars = warmup + dev_bars + holdout
    if unique_bars > MAX_BARS:
        raise InputError(f"完整数据边界需要 {unique_bars} 根 K 线，超过单次上限 {MAX_BARS} 根。")
    holdout_end = anchor
    holdout_start = holdout_end - holdout * interval * 1000
    train_start = holdout_start - dev_bars * interval * 1000
    input_start = train_start - warmup * interval * 1000
    plan = {
        "schemaVersion": PLAN_SCHEMA_VERSION,
        "algorithmVersion": ALGORITHM_VERSION,
        "dataset": payload["dataset"],
        "observationType": payload["observationType"],
        "templateId": payload["templateId"],
        "instId": payload["instId"],
        "bar": payload["bar"],
        "warmupBars": warmup,
        "initialTrainBars": initial,
        "validationBars": validation,
        "validationFolds": folds,
        "embargoBars": embargo,
        "labelHorizonBars": horizon,
        "holdoutBars": holdout,
        "inputStartMs": input_start,
        "trainStartMs": train_start,
        "developmentEndMs": holdout_start - embargo * interval * 1000,
        "holdoutStartMs": holdout_start,
        "holdoutEndMs": holdout_end,
        "costs": {
            "capital": _decimal_text(capital),
            "rate": _decimal_text(rate),
            "slippageBps": _decimal_text(slippage),
            "unitVolume": _decimal_text(unit),
        },
    }
    spec = SPECS[payload["templateId"]]
    settings = {
        "strategyVersion": STRATEGY_VERSIONS[payload["templateId"]][0],
        "matchingRule": MATCHING_RULE,
        "includeFunding": False,
        "seed": 0,
    }
    plan["executionLock"] = build_execution_lock(plan, payload["instrument"], spec, settings)
    plan["executionLockDigest"] = execution_lock_digest(plan["executionLock"])
    validate_plan(plan)
    plan["planDigest"] = plan_digest(plan)
    plan["holdoutKey"] = holdout_key(plan)
    return plan


def validate_plan(plan):
    if not isinstance(plan, dict):
        raise InputError("锁定的样本外计划必须为 JSON 对象。")
    base_keys = {
        "schemaVersion", "algorithmVersion", "templateId", "instId", "bar",
        "dataset", "observationType",
        "warmupBars", "initialTrainBars", "validationBars", "validationFolds",
        "embargoBars", "labelHorizonBars", "holdoutBars", "inputStartMs",
        "trainStartMs", "developmentEndMs", "holdoutStartMs", "holdoutEndMs", "costs",
        "executionLock", "executionLockDigest",
    }
    if set(plan) - base_keys - {"planDigest", "holdoutKey"} or not base_keys <= set(plan):
        raise InputError("锁定的样本外计划字段不完整或包含未知字段。")
    if plan["schemaVersion"] != PLAN_SCHEMA_VERSION or plan["algorithmVersion"] != ALGORITHM_VERSION:
        raise InputError("样本外计划版本不受支持。")
    if plan["dataset"] != DATASET:
        raise InputError("样本外数据集不受支持。")
    if plan["observationType"] not in OBSERVATION_TYPES:
        raise InputError("观察类型必须为历史盲测或预注册前向观察。")
    if plan["bar"] not in INTERVALS:
        raise InputError("样本外验证仅支持 15m、1H、4H。")
    interval_ms = INTERVALS[plan["bar"]] * 1000
    for key in ("warmupBars", "initialTrainBars", "validationBars", "validationFolds",
                "embargoBars", "labelHorizonBars", "holdoutBars"):
        if isinstance(plan[key], bool) or not isinstance(plan[key], int):
            raise InputError("锁定计划中的根数与折数必须为整数。")
    minimum_window = MIN_WINDOW_SAMPLES + plan["labelHorizonBars"]
    if any(plan[key] < minimum_window for key in
           ("initialTrainBars", "validationBars", "holdoutBars")):
        raise InputError("训练与每个滚动验证窗口必须提供至少 300 个标签完整样本。")
    if plan["validationFolds"] < MIN_FOLDS:
        raise InputError("滚动验证至少需要两折。")
    if plan["embargoBars"] < plan["labelHorizonBars"]:
        raise InputError("间隔不足，标签会跨越窗口边界。")
    expected_dev = plan["initialTrainBars"] + plan["validationFolds"] * (
        plan["embargoBars"] + plan["validationBars"]) + plan["embargoBars"]
    expected_input = plan["trainStartMs"] - plan["warmupBars"] * interval_ms
    expected_holdout = plan["developmentEndMs"] + plan["embargoBars"] * interval_ms
    if (plan["inputStartMs"] != expected_input
            or plan["trainStartMs"] + expected_dev * interval_ms != plan["holdoutStartMs"]
            or expected_holdout != plan["holdoutStartMs"]
            or plan["holdoutStartMs"] + plan["holdoutBars"] * interval_ms != plan["holdoutEndMs"]
            or any(plan[key] % interval_ms for key in
                   ("inputStartMs", "trainStartMs", "developmentEndMs", "holdoutStartMs", "holdoutEndMs"))):
        raise InputError("锁定计划的时间边界、根数和间隔不一致。")
    total = plan["warmupBars"] + expected_dev + plan["holdoutBars"]
    if total > MAX_BARS:
        raise InputError("锁定计划超过 3,000 根 K 线上限。")
    if set(plan["costs"]) != {"capital", "rate", "slippageBps", "unitVolume"}:
        raise InputError("锁定计划缺少成本或数量假设。")
    _validate_execution_lock(plan)
    if "planDigest" in plan and plan["planDigest"] != plan_digest(plan):
        raise InputError("样本外计划摘要不匹配。")
    if "holdoutKey" in plan and plan["holdoutKey"] != _holdout_basis(plan):
        raise InputError("最终保留期标识不匹配。")
    return plan


def _folds(plan):
    interval_ms = INTERVALS[plan["bar"]] * 1000
    cursor = plan["trainStartMs"] + plan["initialTrainBars"] * interval_ms
    result = []
    for index in range(plan["validationFolds"]):
        train_end = cursor
        validation_start = train_end + plan["embargoBars"] * interval_ms
        validation_end = validation_start + plan["validationBars"] * interval_ms
        result.append({
            "number": index + 1,
            "trainStartMs": plan["trainStartMs"],
            "trainEndMs": train_end,
            "validationStartMs": validation_start,
            "validationEndMs": validation_end,
        })
        cursor = validation_end
    if cursor + plan["embargoBars"] * interval_ms != plan["holdoutStartMs"]:
        raise InputError("滚动折叠无法与最终保留期对齐。")
    return result


def _waiting(plan, supplied, required, mode):
    return {
        "status": "WAITING_FOR_NEW_SAMPLE",
        "mode": mode,
        "algorithmVersion": ALGORITHM_VERSION,
        "evidenceVersion": EVIDENCE_VERSION,
        "dataset": plan.get("dataset"),
        "observationType": plan.get("observationType"),
        "executionLockDigest": plan.get("executionLockDigest"),
        "planDigest": plan.get("planDigest"),
        "requiredBars": required,
        "availableBars": supplied,
        "missingBars": max(0, required - supplied),
        "reason": "合格数据不足；标准未缩短，也不得用较短窗口出分。",
    }


def _assert_execution_lock(plan, instrument, spec, settings):
    current = build_execution_lock(plan, instrument, spec, settings)
    if (_canonical(_norm_numbers(current))
            != _canonical(_norm_numbers(plan["executionLock"]))
            or execution_lock_digest(current) != plan["executionLockDigest"]):
        raise InputError(
            "执行锁或规格已变化，需要重建方案；不得更新本次摘要继续。",
            422,
            code="NEEDS_PLAN_REBUILD",
        )


def _prepare(payload, plan, mode):
    if payload.get("planDigest") != plan["planDigest"]:
        raise InputError("请求绑定的计划摘要不匹配。")
    if payload.get("holdoutKey") != plan["holdoutKey"]:
        raise InputError("请求绑定的最终保留期标识不匹配。")
    if payload.get("templateId") != plan["templateId"]:
        raise InputError("样本外请求与锁定策略不一致。")
    contract = payload.get("instrument")
    if not isinstance(contract, dict):
        raise InputError("合约规格必须为对象。")
    spec = SPECS.get(plan["templateId"])
    if spec is None:
        raise InputError("锁定策略不受支持。")
    supplied_contract = payload.get("instrumentDigest")
    if supplied_contract is not None and supplied_contract != instrument_digest(contract):
        raise InputError("合约规格摘要不匹配。")
    versions = STRATEGY_VERSIONS[plan["templateId"]]
    strategy_version = payload.get("strategyVersion", versions[0])
    if not isinstance(strategy_version, str) or strategy_version not in versions:
        raise InputError("所选策略版本不在白名单中。")
    _assert_execution_lock(plan, contract, spec, {
        "strategyVersion": strategy_version,
        "matchingRule": payload.get("matchingRule", MATCHING_RULE),
        "includeFunding": payload.get("includeFunding", False),
        "seed": payload.get("seed", 0),
    })
    candles = payload.get("candles")
    if not isinstance(candles, list):
        raise InputError("历史 K 线必须为数组。")
    supplied = len(candles)
    if mode == "development":
        required = plan["warmupBars"] + (
            plan["developmentEndMs"] - plan["trainStartMs"]) // (INTERVALS[plan["bar"]] * 1000)
    else:
        required = plan["warmupBars"] + plan["holdoutBars"]
    if supplied < required:
        return _waiting(plan, supplied, required, mode)
    if supplied != required:
        raise InputError("请求 K 线超过锁定边界，拒绝读取计划外数据。")
    expected_start = plan["inputStartMs"] if mode == "development" else (
        plan["holdoutStartMs"] - plan["warmupBars"] * INTERVALS[plan["bar"]] * 1000)
    try:
        first = datetime.fromisoformat(candles[0]["datetime"].replace("Z", "+00:00")).astimezone(timezone.utc)
    except (KeyError, ValueError, TypeError, AttributeError):
        raise InputError("历史 K 线起点时间无效。", 422) from None
    if int(first.timestamp() * 1000) != expected_start:
        raise InputError("历史 K 线起点与锁定数据边界不一致。", 422)
    supplied_digest = payload.get("dataDigest")
    if supplied_digest is not None and supplied_digest != candles_digest(candles):
        raise InputError("历史 K 线摘要不匹配。")
    prepared = dict(payload, rate=float(Decimal(plan["costs"]["rate"])),
                    slippage=0, size=1, priceTick=float(Decimal(contract["tickSz"])))
    spec, bars, settings = validate(prepared, valid_swap)
    _assert_execution_lock(plan, contract, spec, settings)
    if len(bars) != supplied:
        raise InputError("样本外请求与锁定策略或数据不一致。")
    unit = Decimal(plan["costs"]["unitVolume"])
    contract_size = Decimal(str(contract["ctVal"]))
    lot = Decimal(str(contract["lotSz"]))
    minimum = Decimal(str(contract["minSz"]))
    if unit < minimum or unit % lot:
        raise InputError("每策略单位张数不符合合约最小数量或步长。")
    settings["size"] = float(contract_size * unit)
    settings["capital"] = float(Decimal(plan["costs"]["capital"]))
    settings["rate"] = float(Decimal(plan["costs"]["rate"]))
    settings["slippage"] = float(Decimal(plan["costs"]["slippageBps"])) / 10000
    settings["priceTick"] = float(Decimal(contract["tickSz"]))
    warmup = max(warmup_count(spec, plan["bar"]), plan["warmupBars"])
    if warmup != plan["warmupBars"]:
        raise InputError("锁定预热根数与当前策略版本不一致，请创建新计划。")
    return spec, bars, settings, warmup


def _run_window(payload, spec, bars, settings, warmup, first, end, rate, slippage, parameters):
    horizon = payload["plan"]["labelHorizonBars"]
    safe_end = end - horizon
    if safe_end <= first or safe_end - first < MIN_WINDOW_SAMPLES:
        raise InputError("标签完整样本不足 300 根，禁止缩短标准出分。", 422)
    interval_ms = INTERVALS[payload["bar"]] * 1000
    selected = bars[first - warmup:safe_end]
    local = dict(settings, parameters=parameters, rate=0, slippage=0, size=1)
    factory = partial(ContractDatasetEngine, unit=float(Decimal(payload["plan"]["costs"]["unitVolume"])),
                      lot=float(Decimal(payload["instrument"]["lotSz"])),
                      minimum=float(Decimal(payload["instrument"]["minSz"])))
    result = _run_validated(payload, spec, selected, local, warmup, factory)
    summary = summarize(
        result,
        settings["capital"],
        settings["size"],
        rate,
        slippage,
        selected[-1].close_price,
        INTERVALS[payload["bar"]],
    )
    summary["labelBoundary"] = {
        "decisionAt": bars[safe_end - 1].datetime.isoformat(),
        "labelEndAt": (bars[safe_end - 1].datetime + timedelta(milliseconds=interval_ms)).isoformat(),
        "windowEnd": bars[end - 1].datetime.isoformat(),
    }
    summary["truncatedBoundaryBars"] = horizon
    summary["tradingBars"] = safe_end - first
    return result, summary


def _fit_standardization(result, train_end, horizon):
    equity = result.get("equity", [])
    balances = [row["balance"] for row in equity if isinstance(row.get("balance"), (int, float))]
    returns = [current / previous - 1 for previous, current in zip(balances, balances[1:]) if previous]
    if not returns:
        mean = scale = 0.0
    else:
        mean = sum(returns) / len(returns)
        variance = sum((value - mean) ** 2 for value in returns) / len(returns)
        scale = math.sqrt(variance)
    objective = mean / scale if scale > 0 else mean
    evidence = {
        "sampleCount": len(returns),
        "meanDailyReturn": mean,
        "scaleDailyReturn": scale,
        "maxObservedAt": train_end,
        "labelHorizonBars": horizon,
        "trainingObjective": objective,
    }
    evidence["fitDigest"] = _digest(evidence)
    return evidence


def _apply_standardization(result, fitted):
    balances = [row["balance"] for row in result.get("equity", [])
                if isinstance(row.get("balance"), (int, float))]
    returns = [current / previous - 1 for previous, current in zip(balances, balances[1:]) if previous]
    mean = sum(returns) / len(returns) if returns else 0.0
    scale = fitted["scaleDailyReturn"]
    zscore = (mean - fitted["meanDailyReturn"]) / scale if scale > 0 else None
    return {
        "sampleCount": len(returns),
        "meanDailyReturn": mean,
        "frozenFitDigest": fitted["fitDigest"],
        "zScore": zscore,
    }


def _candidate_parameters(payload, candidates, spec):
    if not isinstance(candidates, list) or not 1 <= len(candidates) <= 12:
        raise InputError("参数候选数量必须为 1 至 12 个。")
    seen = set()
    result = []
    for index, candidate in enumerate(candidates):
        if not isinstance(candidate, dict) or set(candidate) != {"parameters"} or not isinstance(candidate["parameters"], dict):
            raise InputError(f"第 {index + 1} 个参数候选格式无效。")
        raw = dict(payload, parameters=candidate["parameters"])
        validated = validate(raw, valid_swap)[2]["parameters"]
        digest = parameter_digest(validated)
        if digest in seen:
            raise InputError("参数候选不得重复。")
        seen.add(digest)
        result.append({"parameters": validated, "parameterDigest": digest})
    return result


def run_out_of_sample(payload):
    """Run a frozen development plan or an explicitly supplied holdout window."""
    if not isinstance(payload, dict):
        raise InputError("样本外验证请求必须为 JSON 对象。")
    mode = payload.get("mode")
    if mode not in {"development", "holdout"}:
        raise InputError("样本外验证模式必须为 development 或 holdout。")
    plan = payload.get("plan")
    validate_plan(plan)
    if payload.get("planDigest") != plan_digest(plan):
        raise InputError("请求绑定的计划摘要不匹配。")
    if payload.get("holdoutKey") != holdout_key(plan):
        raise InputError("请求绑定的最终保留期标识不匹配。")
    prepared = _prepare(payload, plan, mode)
    if isinstance(prepared, dict):
        prepared["planDigest"] = plan["planDigest"]
        prepared["holdoutKey"] = plan["holdoutKey"]
        return prepared
    spec, bars, settings, warmup = prepared
    if bars[-1].datetime + timedelta(seconds=INTERVALS[plan["bar"]]) > datetime.now(timezone.utc):
        raise InputError("样本外验证只接受已经结束的时间桶。", 422)
    interval_ms = INTERVALS[plan["bar"]] * 1000
    rate = float(Decimal(plan["costs"]["rate"]))
    slippage = float(Decimal(plan["costs"]["slippageBps"]))
    data_digest = candles_digest(payload["candles"])
    contract_digest = instrument_digest(payload["instrument"])
    if mode == "holdout":
        parameters = payload.get("parameters")
        fitted = payload.get("standardization")
        expected = payload.get("parameterDigest")
        if not isinstance(parameters, dict) or not isinstance(fitted, dict):
            raise InputError("查看保留期必须绑定已冻结参数和标准化证据。")
        normalized = validate(dict(payload, parameters=parameters), valid_swap)[2]["parameters"]
        actual_parameter_digest = parameter_digest(normalized)
        if expected != actual_parameter_digest or fitted.get("fitDigest") != _digest(
                {key: value for key, value in fitted.items() if key != "fitDigest"}):
            raise InputError("冻结参数或标准化证据摘要不匹配。")
        first = warmup
        end = len(bars)
        result, summary = _run_window(
            payload, spec, bars, settings, warmup, first, end, rate, slippage, normalized)
        applied = _apply_standardization(result, fitted)
        digest = input_digest(mode, plan_digest(plan), actual_parameter_digest,
                              data_digest, contract_digest)
        return {
            "mode": mode,
            "status": "COMPLETED",
            "algorithmVersion": ALGORITHM_VERSION,
            "evidenceVersion": EVIDENCE_VERSION,
            "dataset": plan["dataset"],
            "observationType": plan["observationType"],
            "executionLockDigest": plan["executionLockDigest"],
            "planDigest": plan["planDigest"],
            "holdoutKey": plan["holdoutKey"],
            "inputDigest": digest,
            "parameterDigest": actual_parameter_digest,
            "parameters": normalized,
            "holdout": {
                **summary,
                "observationType": plan["observationType"],
                "independent": True,
                "standardizationApplied": applied,
            },
            "dataRange": {"start": bars[warmup].datetime.isoformat(),
                          "end": bars[len(bars) - 1 - plan["labelHorizonBars"]].datetime.isoformat()},
            "warnings": [
                "最终保留期只查看一次；同一时间窗不会再被标为新的独立样本。",
                "标准化参数已在查看前冻结，保留期只做应用，不重新拟合。",
                "结果未计资金费率、保证金、强平和账户组合风险。",
            ],
        }
    candidates = _candidate_parameters(payload, payload.get("candidates"), spec)
    candidate_digest = _digest([item["parameterDigest"] for item in candidates])
    folds = _folds(plan)
    output_folds = []
    for fold in folds:
        train_start = (fold["trainStartMs"] - plan["inputStartMs"]) // interval_ms
        train_end = (fold["trainEndMs"] - plan["inputStartMs"]) // interval_ms
        validation_start = (fold["validationStartMs"] - plan["inputStartMs"]) // interval_ms
        validation_end = (fold["validationEndMs"] - plan["inputStartMs"]) // interval_ms
        scored = []
        for candidate in candidates:
            result, train = _run_window(payload, spec, bars, settings, warmup, train_start,
                                        train_end, rate, slippage, candidate["parameters"])
            fitted = _fit_standardization(result, fold["trainEndMs"], plan["labelHorizonBars"])
            scored.append((fitted["trainingObjective"], train["netReturnPercent"],
                           candidate["parameterDigest"], candidate, train, fitted))
        scored.sort(key=lambda item: (-item[0], -item[1], item[2]))
        _, _, _, chosen, train, fitted = scored[0]
        result, validation = _run_window(
            payload, spec, bars, settings, warmup, validation_start, validation_end,
            rate, slippage, chosen["parameters"])
        validation["standardizationApplied"] = _apply_standardization(result, fitted)
        output_folds.append({
            "number": fold["number"],
            "training": {**train, "standardization": fitted},
            "validation": validation,
            "selectedParameters": chosen["parameters"],
            "parameterDigest": chosen["parameterDigest"],
            "selectionRule": "仅按训练窗口冻结标准化的平均日收益/波动排序；验证结果不参与选择。",
            "candidateScores": [
                {"parameterDigest": item[2], "trainingObjective": item[0],
                 "trainingNetReturnPercent": item[1]} for item in scored
            ],
        })
    final_fold = output_folds[-1]
    selected = final_fold["selectedParameters"]
    selected_digest = final_fold["parameterDigest"]
    version_seed = {
        "algorithmVersion": ALGORITHM_VERSION,
        "templateId": plan["templateId"],
        "instId": plan["instId"],
        "bar": plan["bar"],
        "parameters": selected,
        "parameterDigest": selected_digest,
        "candidateDigest": candidate_digest,
        "costs": plan["costs"],
        "planDigest": plan["planDigest"],
    }
    version = "oos-" + _digest(version_seed)[:16]
    digest = input_digest(mode, plan_digest(plan), candidate_digest, data_digest, contract_digest)
    return {
        "mode": mode,
        "status": "READY_FOR_HOLDOUT",
        "algorithmVersion": ALGORITHM_VERSION,
        "evidenceVersion": EVIDENCE_VERSION,
        "dataset": plan["dataset"],
        "observationType": plan["observationType"],
        "executionLock": plan["executionLock"],
        "executionLockDigest": plan["executionLockDigest"],
        "version": version,
        "planDigest": plan["planDigest"],
        "holdoutKey": plan["holdoutKey"],
        "inputDigest": digest,
        "candidateDigest": candidate_digest,
        "parameterDigest": selected_digest,
        "selectedParameters": selected,
        "standardization": final_fold["training"]["standardization"],
        "folds": output_folds,
        "dataBoundary": {
            "inputStart": datetime.fromtimestamp(plan["inputStartMs"] / 1000, timezone.utc).isoformat(),
            "trainStart": datetime.fromtimestamp(plan["trainStartMs"] / 1000, timezone.utc).isoformat(),
            "developmentEnd": datetime.fromtimestamp(plan["developmentEndMs"] / 1000, timezone.utc).isoformat(),
            "holdoutStart": datetime.fromtimestamp(plan["holdoutStartMs"] / 1000, timezone.utc).isoformat(),
            "holdoutEnd": datetime.fromtimestamp(plan["holdoutEndMs"] / 1000, timezone.utc).isoformat(),
        },
        "holdout": {
            "state": "SEALED",
            "observationType": plan["observationType"],
            "start": datetime.fromtimestamp(plan["holdoutStartMs"] / 1000, timezone.utc).isoformat(),
            "end": datetime.fromtimestamp(plan["holdoutEndMs"] / 1000, timezone.utc).isoformat(),
            "bars": plan["holdoutBars"],
            "inputDigest": None,
            "result": None,
        },
        "warnings": [
            "计划、数据边界、间隔和成本已在调参前锁定。",
            "每折只用训练窗口选择参数并拟合标准化；验证窗口只做固定参数检验。",
            "最终保留期尚未读取；显式首次查看后会永久消耗该时间窗。",
            "普通三段稳健性测试不是独立样本外验证。",
        ],
    }
