"""Time-ordered, research-only diagnostics for a fixed panel of closed prices."""
from argparse import ArgumentParser
from hashlib import sha256
from itertools import groupby
import json
from math import atanh, erfc, fsum, isfinite, log, sqrt
from pathlib import Path
import re
from statistics import correlation, mean, pstdev
import time


INTERVALS = {"15m": 900_000, "1H": 3_600_000, "4H": 14_400_000}
LOOKBACK = 20
FACTOR_REGISTRY = (
    {"id": "momentum", "version": 1, "kind": "momentum", "lookback": LOOKBACK,
     "formula": "ln(close[t]) - ln(close[t-20])"},
    {"id": "deviation", "version": 1, "kind": "deviation", "lookback": LOOKBACK,
     "formula": "(ln(close[t]) - mean(ln(close[t-19..t]))) / pstdev(ln(close[t-19..t]))"},
    {"id": "volatility", "version": 1, "kind": "volatility", "lookback": LOOKBACK,
     "formula": "pstdev(ln(close[k]) - ln(close[k-1]) for k=t-19..t)"},
)
FACTORS = tuple(item["id"] for item in FACTOR_REGISTRY)
METHOD_VERSION = 3
SEARCH_VERSION = 2
DECISION_POLICY_VERSION = 1
MAX_HYPOTHESES = 24
MAX_PLANNED_TRIALS = MAX_HYPOTHESES * 4
MAX_FAMILY_SIZE = 10_000
MAX_WALL_MS = 600_000
MIN_SELECTION_SAMPLES = 8
COST_BUCKET_RULE = {
    "version": 1,
    "method": "disjoint_equal_count_tertiles_v1",
    "bucketCount": 3,
    "ordering": "factor_value_then_outcome_then_sample_index_for_digest_only",
    "bucketSizes": "floor(valid_samples/3) for lower and upper; remaining middle",
    "tiePolicy": "reject_when_tie_group_crosses_either_bucket_boundary",
    "orderDependent": False,
    "indeterminatePolicy": "omit_cost_adjusted_contribution",
}
FORMULA_REGISTRY = {
    "momentum": {
        "version": 1,
        "column": 0,
        "invalidationCondition": (
            "失效条件：样本少于 8、开发或留出方向与假设相反、"
            "Bonferroni 校正后 p 值大于 alpha，或成本后贡献不大于 0；"
            "公式版本、回看期、观察期或成本口径变化须创建新研究版本。"
        ),
    },
    "deviation": {
        "version": 1,
        "column": 1,
        "invalidationCondition": (
            "失效条件：样本少于 8、常数序列、开发或留出方向与假设相反、"
            "Bonferroni 校正后 p 值大于 alpha，或成本后贡献不大于 0；"
            "公式版本、回看期、观察期或成本口径变化须创建新研究版本。"
        ),
    },
    "volatility": {
        "version": 1,
        "column": 2,
        "invalidationCondition": (
            "失效条件：样本少于 8、常数序列、开发或留出方向与假设相反、"
            "Bonferroni 校正后 p 值大于 alpha，或成本后贡献不大于 0；"
            "公式版本、回看期、观察期或成本口径变化须创建新研究版本。"
        ),
    },
}
SEARCH_REQUEST_FIELDS = frozenset(
    ("snapshot", "searchVersion", "familySize", "alpha", "maxWallMs", "budget", "hypotheses")
)
SEARCH_OPTIONAL_FIELDS = frozenset(("targetInstIds",))
HYPOTHESIS_FIELDS = frozenset(("formulaId", "formulaVersion", "lookback", "direction", "costBps"))
SNAPSHOT_FIELDS = frozenset(("bar", "bars", "horizon", "closedThrough", "series"))
SERIES_FIELDS = frozenset(("instId", "closes"))


def _factor_values(log_prices, index, lookback=LOOKBACK):
    window = log_prices[index - lookback:index + 1]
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


def _canonical_sha256(value):
    encoded = json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()
    return sha256(encoded).hexdigest()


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


def _series(rows, bars, require_nonempty=False, strict=False):
    if not isinstance(rows, list) or len(rows) > 4:
        raise ValueError("因子扫描最多支持 4 组收盘价。")
    if require_nonempty and not rows:
        raise ValueError("因子搜索至少需要 1 组收盘价。")
    result, ids = [], set()
    for row in rows:
        if not isinstance(row, dict) or (strict and set(row) != SERIES_FIELDS):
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


def _canonical_snapshot(snapshot, require_series=False, strict=False):
    if not isinstance(snapshot, dict) or (strict and set(snapshot) != SNAPSHOT_FIELDS):
        raise ValueError("因子快照格式无效。")
    bar, bars = snapshot.get("bar"), snapshot.get("bars")
    horizon, end = snapshot.get("horizon"), snapshot.get("closedThrough")
    if (not isinstance(bar, str) or bar not in INTERVALS or type(bars) is not int or not 300 <= bars <= 600
            or type(horizon) is not int or horizon not in (1, 3, 6) or type(end) is not int
            or end <= 0 or end % INTERVALS[bar]):
        raise ValueError("因子快照的周期、根数、观察期或收盘时间无效。")
    series = _series(snapshot.get("series"), bars, require_nonempty=require_series, strict=strict)
    canonical = {"bar": bar, "bars": bars, "horizon": horizon, "closedThrough": end, "series": series}
    encoded = json.dumps(canonical, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()
    split = LOOKBACK + (bars - LOOKBACK) * 7 // 10
    return {"canonical": canonical, "inputSha256": sha256(encoded).hexdigest(), "split": split,
            "bar": bar, "bars": bars, "horizon": horizon, "end": end, "series": series}


def scan(snapshot):
    prepared = _canonical_snapshot(snapshot)
    return {"methodVersion": 1, "inputSha256": prepared["inputSha256"], "lookback": LOOKBACK,
            "holdoutFrom": prepared["end"]
            - (prepared["bars"] - 1 - prepared["split"]) * INTERVALS[prepared["bar"]],
            "results": [_evaluate(item, prepared["split"], prepared["horizon"]) for item in prepared["series"]]}


def _normalise_cost(value):
    if type(value) not in (int, float) or not isfinite(value) or not 0 <= value <= 50:
        raise ValueError("costBps 必须是 0 至 50 的有限数值。")
    return int(value) if isinstance(value, float) and value.is_integer() else value


def _cost_bps_compact(value):
    """Both sides recompute the same compact cost token without float formatting drift."""
    if isinstance(value, float) and value.is_integer():
        return str(int(value))
    return format(value, ".10g")


def _alpha_compact(value):
    """IEEE-754 hexadecimal is identical in Python float.hex() and Java Double.toHexString()."""
    return float(value).hex()


def _selection_policy(family_size, alpha):
    return {
        "familySize": family_size,
        "alpha": float(alpha),
        "alphaToken": _alpha_compact(alpha),
        "decisionPolicyVersion": DECISION_POLICY_VERSION,
        "minimumSelectionSamples": MIN_SELECTION_SAMPLES,
        "multiplicityMethod": "bonferroni",
        "directionRule": "rank_ic_times_direction_positive",
        "costRule": "cost_adjusted_contribution_positive",
        "bucketRule": COST_BUCKET_RULE,
    }


def _normalise_hypothesis(value):
    if not isinstance(value, dict) or set(value) != HYPOTHESIS_FIELDS:
        raise ValueError("每个因子假设必须且只能声明公式及白名单参数。")
    formula_id = value.get("formulaId")
    formula_version = value.get("formulaVersion")
    lookback = value.get("lookback")
    direction = value.get("direction")
    if not isinstance(formula_id, str) or formula_id not in FORMULA_REGISTRY:
        raise ValueError("因子公式不在白名单内。")
    if type(formula_version) is not int or formula_version != FORMULA_REGISTRY[formula_id]["version"]:
        raise ValueError("因子公式版本不受支持。")
    if type(lookback) is not int or lookback != LOOKBACK:
        raise ValueError("因子回看期仅支持 20 根 K 线。")
    if type(direction) is not int or direction not in (-1, 1):
        raise ValueError("因子方向仅支持 1 或 -1。")
    return {
        "formulaId": formula_id,
        "formulaVersion": formula_version,
        "lookback": lookback,
        "direction": direction,
        "costBps": _normalise_cost(value.get("costBps")),
    }


def _normalise_budget(value, max_wall_ms):
    if type(value) is int:
        max_trials, remaining_ms = value, max_wall_ms
    elif isinstance(value, dict) and set(value) <= {"maxTrials", "remainingMs"} and "maxTrials" in value:
        max_trials = value.get("maxTrials")
        remaining_ms = value.get("remainingMs", max_wall_ms)
    else:
        raise ValueError("预算必须包含 maxTrials 与可选的 remainingMs。")
    if type(max_trials) is not int or not 0 <= max_trials <= MAX_PLANNED_TRIALS:
        raise ValueError(f"预算 maxTrials 必须在 0 至 {MAX_PLANNED_TRIALS} 之间。")
    if type(remaining_ms) is not int or not 0 <= remaining_ms <= max_wall_ms:
        raise ValueError("预算 remainingMs 必须在 0 至 maxWallMs 之间。")
    return max_trials, remaining_ms


def _request_plan(request, snapshot):
    if (not isinstance(request, dict) or not SEARCH_REQUEST_FIELDS <= set(request)
            or set(request) - SEARCH_REQUEST_FIELDS - SEARCH_OPTIONAL_FIELDS):
        raise ValueError("因子搜索请求包含缺失或未授权字段。")
    if type(request.get("searchVersion")) is not int or request.get("searchVersion") != SEARCH_VERSION:
        raise ValueError("因子搜索版本不受支持。")
    family_size = request.get("familySize")
    if type(family_size) is not int or not 1 <= family_size <= MAX_FAMILY_SIZE:
        raise ValueError(f"familySize 必须在 1 至 {MAX_FAMILY_SIZE} 之间。")
    alpha = request.get("alpha")
    if type(alpha) not in (int, float) or not isfinite(alpha) or not 0 < alpha < 1:
        raise ValueError("alpha 必须是 0 与 1 之间的有限数值。")
    max_wall_ms = request.get("maxWallMs")
    if type(max_wall_ms) is not int or not 1 <= max_wall_ms <= MAX_WALL_MS:
        raise ValueError(f"maxWallMs 必须在 1 至 {MAX_WALL_MS} 之间。")
    max_trials, remaining_ms = _normalise_budget(request.get("budget"), max_wall_ms)
    raw_hypotheses = request.get("hypotheses")
    if not isinstance(raw_hypotheses, list) or not 1 <= len(raw_hypotheses) <= MAX_HYPOTHESES:
        raise ValueError(f"hypotheses 必须包含 1 至 {MAX_HYPOTHESES} 个白名单假设。")
    hypotheses = [_normalise_hypothesis(item) for item in raw_hypotheses]
    requested_snapshot = _canonical_snapshot(request.get("snapshot"), require_series=True, strict=True)
    if requested_snapshot["canonical"] != snapshot["canonical"]:
        raise ValueError("请求快照与待搜索快照不一致。")
    available_ids = [item["instId"] for item in snapshot["series"]]
    raw_targets = request.get("targetInstIds", available_ids)
    if (not isinstance(raw_targets, list) or not 1 <= len(raw_targets) <= len(available_ids)
            or any(not isinstance(item, str) or item not in available_ids for item in raw_targets)
            or len(set(raw_targets)) != len(raw_targets)):
        raise ValueError("targetInstIds 必须是快照中的不同合约列表。")
    target_ids = list(raw_targets)
    planned_trials = len(hypotheses) * len(target_ids)
    if planned_trials > MAX_PLANNED_TRIALS:
        raise ValueError(f"一次搜索最多登记 {MAX_PLANNED_TRIALS} 个假设与市场组合。")
    if family_size < planned_trials:
        raise ValueError("familySize 不得小于预注册的假设与市场组合总数。")
    plan = {
        "type": "factor_search_plan_v2",
        "searchVersion": SEARCH_VERSION,
        "inputSha256": snapshot["inputSha256"],
        "familySize": family_size,
        "alpha": float(alpha),
        "decisionPolicyVersion": DECISION_POLICY_VERSION,
        "maxWallMs": max_wall_ms,
        "budget": {"maxTrials": max_trials},
        "hypotheses": hypotheses,
        "targetInstIds": target_ids,
    }
    return {
        "familySize": family_size,
        "alpha": float(alpha),
        "maxWallMs": max_wall_ms,
        "maxTrials": max_trials,
        "remainingMs": remaining_ms,
        "hypotheses": hypotheses,
        "targetInstIds": target_ids,
        "planSha256": _canonical_sha256(plan),
        "selectionPolicy": _selection_policy(family_size, alpha),
    }


def _sample_indices(bars, horizon, split):
    samples = list(range(LOOKBACK, bars - horizon, horizon))
    development = [index for index in samples if index + horizon < split]
    holdout = [index for index in samples if index >= split]
    return samples, development, holdout


def _leakage_check(snapshot):
    samples, development, holdout = _sample_indices(snapshot["bars"], snapshot["horizon"], snapshot["split"])
    development_end = max((index + snapshot["horizon"] for index in development), default=-1)
    holdout_start = min(holdout, default=snapshot["bars"])
    overlap = bool(set(development) & set(holdout)) or development_end >= holdout_start
    return {
        "passed": not overlap,
        "featureRule": "factor_at_t_uses_only_closes_at_or_before_t",
        "labelRule": "outcome_uses_close_at_t_plus_horizon",
        "splitBarIndex": snapshot["split"],
        "developmentOutcomeExclusiveEnd": snapshot["split"],
        "developmentSamples": len(development),
        "holdoutSamples": len(holdout),
        "embargoedSamples": len(samples) - len(development) - len(holdout),
        "developmentEndsBeforeHoldout": development_end < holdout_start,
        "overlap": overlap,
        "selectionUsesHoldout": False,
        "holdoutReadOnlyAfterDevelopmentGate": True,
    }


def _hypothesis_key(hypothesis, snapshot, series):
    return ":".join((
        hypothesis["formulaId"],
        str(hypothesis["formulaVersion"]),
        str(hypothesis["lookback"]),
        str(hypothesis["direction"]),
        _cost_bps_compact(hypothesis["costBps"]),
        series["instId"],
        snapshot["bar"],
        str(snapshot["horizon"]),
        str(METHOD_VERSION),
        str(SEARCH_VERSION),
    ))


def _raw_metrics_key(input_sha256, hypothesis_key):
    return sha256(f"{input_sha256}|{hypothesis_key}".encode()).hexdigest()


def _evaluation_key(input_sha256, hypothesis_key, family_size, alpha):
    selection = (
        f"selection:familySize={family_size};alpha={_alpha_compact(alpha)};"
        f"decisionPolicy={DECISION_POLICY_VERSION}"
    )
    return sha256(f"{input_sha256}|{hypothesis_key}|{selection}".encode()).hexdigest()


def _rank_ic_and_p_value(pairs):
    samples = len(pairs)
    if samples < MIN_SELECTION_SAMPLES:
        return {"samples": samples, "rankIc": None, "pValue": None}
    factors, outcomes = zip(*pairs)
    if len(set(factors)) <= 1 or len(set(outcomes)) <= 1:
        return {"samples": samples, "rankIc": None, "pValue": None}
    rank_ic = max(-1.0, min(1.0, correlation(_ranks(factors), _ranks(outcomes))))
    if abs(rank_ic) >= 1 - 1e-15:
        p_value = 0.0
    else:
        statistic = abs(atanh(rank_ic)) * sqrt((samples - 3) / 1.06)
        p_value = min(1.0, max(0.0, erfc(statistic / sqrt(2.0))))
    return {"samples": samples, "rankIc": rank_ic, "pValue": p_value}


def _sample_window(snapshot, sample_indices):
    indices = sorted(sample_indices)
    if not indices:
        return None
    interval = INTERVALS[snapshot["bar"]]
    first, last = indices[0], indices[-1]
    last_outcome = last + snapshot["horizon"]
    return {
        "bar": snapshot["bar"],
        "firstBarIndex": first,
        "lastBarIndex": last,
        "firstFeatureAtMs": snapshot["end"] - (snapshot["bars"] - 1 - first) * interval,
        "lastFeatureAtMs": snapshot["end"] - (snapshot["bars"] - 1 - last) * interval,
        "firstOutcomeAtMs": snapshot["end"] - (snapshot["bars"] - 1 - first - snapshot["horizon"]) * interval,
        "lastOutcomeAtMs": snapshot["end"] - (snapshot["bars"] - 1 - last_outcome) * interval,
        "sampleCount": len(indices),
        "sampleIndices": indices,
        "sampleIndicesSha256": _canonical_sha256(indices),
    }


def _cost_adjusted_contribution(observations, direction, cost_bps):
    samples = len(observations)
    ordered = sorted(
        ((float(factor), float(outcome), int(sample_index))
         for sample_index, factor, outcome in observations),
        key=lambda item: (item[0], item[1], item[2]),
    )
    summary = {
        "status": "INSUFFICIENT_SAMPLES",
        "reason": "INSUFFICIENT_SAMPLES",
        "totalSamples": samples,
        "effectiveSamples": 0,
        "lowerBucketSamples": None,
        "upperBucketSamples": None,
        "middleSamples": None,
        "lowerBoundaryValue": None,
        "upperBoundaryValue": None,
        "lowerBoundaryTie": None,
        "upperBoundaryTie": None,
        "lowerBucketMean": None,
        "upperBucketMean": None,
        "grossSpreadBps": None,
        "direction": direction,
        "costBps": cost_bps,
        "costAdjustedContribution": None,
        "lowerSampleIndices": None,
        "upperSampleIndices": None,
    }
    if samples < MIN_SELECTION_SAMPLES:
        summary["sampleDigest"] = _canonical_sha256(ordered)
        summary["resultSha256"] = _canonical_sha256(summary)
        return None, {
            "bucketRule": COST_BUCKET_RULE,
            "totalSamples": samples,
            "effectiveSamples": 0,
            "resultSummary": summary,
            "resultSha256": summary["resultSha256"],
        }

    bucket = samples // 3
    lower_boundary_tie = ordered[bucket - 1][0] == ordered[bucket][0]
    upper_boundary_tie = ordered[samples - bucket - 1][0] == ordered[samples - bucket][0]
    summary.update({
        "totalSamples": samples,
        "lowerBucketSamples": bucket,
        "upperBucketSamples": bucket,
        "middleSamples": samples - 2 * bucket,
        "lowerBoundaryValue": ordered[bucket - 1][0],
        "upperBoundaryValue": ordered[samples - bucket][0],
        "lowerBoundaryTie": lower_boundary_tie,
        "upperBoundaryTie": upper_boundary_tie,
    })
    if lower_boundary_tie or upper_boundary_tie:
        reasons = []
        if lower_boundary_tie:
            reasons.append("LOWER")
        if upper_boundary_tie:
            reasons.append("UPPER")
        summary.update({
            "status": "INDETERMINATE_BOUNDARY_TIE",
            "reason": "TERTILE_BOUNDARY_TIE_" + "_AND_".join(reasons),
            "effectiveSamples": 0,
        })
        summary["sampleDigest"] = _canonical_sha256(ordered)
        summary["resultSha256"] = _canonical_sha256(summary)
        return None, {
            "bucketRule": COST_BUCKET_RULE,
            "totalSamples": samples,
            "effectiveSamples": 0,
            "resultSummary": summary,
            "resultSha256": summary["resultSha256"],
        }

    lower = ordered[:bucket]
    upper = ordered[-bucket:]
    lower_mean = fsum(item[1] for item in lower) / bucket
    upper_mean = fsum(item[1] for item in upper) / bucket
    gross_spread_bps = (upper_mean - lower_mean) * 10_000 * direction
    contribution = gross_spread_bps - cost_bps
    summary.update({
        "status": "IDENTIFIED",
        "reason": "DISJOINT_TERTILE_BOUNDARIES",
        "effectiveSamples": 2 * bucket,
        "lowerBucketMean": lower_mean,
        "upperBucketMean": upper_mean,
        "grossSpreadBps": gross_spread_bps,
        "costAdjustedContribution": contribution,
        "lowerSampleIndices": [item[2] for item in lower],
        "upperSampleIndices": [item[2] for item in upper],
    })
    summary["sampleDigest"] = _canonical_sha256(ordered)
    summary["resultSha256"] = _canonical_sha256(summary)
    return contribution, {
        "bucketRule": COST_BUCKET_RULE,
        "totalSamples": samples,
        "effectiveSamples": 2 * bucket,
        "resultSummary": summary,
        "resultSha256": summary["resultSha256"],
    }


def _sample_pairs(log_prices, split, horizon, lookback, column):
    development, holdout = [], []
    for index in range(lookback, len(log_prices) - horizon, horizon):
        value = _factor_values(log_prices, index, lookback)[column]
        if value is None:
            continue
        outcome = log_prices[index + horizon] - log_prices[index]
        observation = (index, value, outcome)
        if index + horizon < split:
            development.append(observation)
        elif index >= split:
            holdout.append(observation)
    return development, holdout


def _selection_metrics(observations, snapshot, direction, cost_bps):
    pairs = [(factor, outcome) for _, factor, outcome in observations]
    diagnostics = _rank_ic_and_p_value(pairs)
    contribution, cost_evidence = _cost_adjusted_contribution(observations, direction, cost_bps)
    diagnostics["effectiveSamples"] = len(observations)
    diagnostics["sampleIndices"] = sorted(index for index, _, _ in observations)
    diagnostics["sampleWindow"] = _sample_window(snapshot, diagnostics["sampleIndices"])
    diagnostics["costAdjustedContribution"] = contribution
    diagnostics["costEvidence"] = cost_evidence
    return diagnostics


def _empty_trial(identity, selection_policy, status, stage, reason, duplicate_of=None):
    return {
        **identity,
        "selectionPolicy": selection_policy,
        "status": status,
        "stage": stage,
        "reason": reason,
        "development": None,
        "holdout": None,
        "pValue": None,
        "adjustedPValue": None,
        "costAdjustedContribution": None,
        "independentHoldout": False,
        "evidenceUse": "NOT_SCORED",
        "duplicateOf": duplicate_of,
    }


def _evaluate_search_trial(snapshot, hypothesis, series, family_size, alpha):
    registered = FORMULA_REGISTRY[hypothesis["formulaId"]]
    log_prices = [log(price) for price in series["closes"]]
    development_pairs, holdout_pairs = _sample_pairs(
        log_prices, snapshot["split"], snapshot["horizon"], hypothesis["lookback"], registered["column"]
    )
    development = _selection_metrics(
        development_pairs, snapshot, hypothesis["direction"], hypothesis["costBps"])
    p_value = development["pValue"]
    adjusted_p_value = min(1.0, p_value * family_size) if p_value is not None else None
    if adjusted_p_value is not None:
        development["adjustedPValue"] = adjusted_p_value
    cost = development["costAdjustedContribution"]
    result = {
        "development": development,
        "holdout": None,
        "pValue": p_value,
        "adjustedPValue": adjusted_p_value,
        "costAdjustedContribution": cost,
    }
    if development["samples"] < MIN_SELECTION_SAMPLES:
        return result, "ELIMINATED", "DEVELOPMENT", "INSUFFICIENT_DEVELOPMENT_SAMPLES"
    if development["rankIc"] is None:
        return result, "ELIMINATED", "DEVELOPMENT", "UNDEFINED_DEVELOPMENT_RANK_IC"
    if adjusted_p_value > alpha:
        return result, "ELIMINATED", "DEVELOPMENT", "ADJUSTED_P_VALUE_ABOVE_ALPHA"
    if development["rankIc"] * hypothesis["direction"] <= 0:
        return result, "ELIMINATED", "DEVELOPMENT", "DEVELOPMENT_DIRECTION_INVALID"
    if cost is None:
        return result, "ELIMINATED", "DEVELOPMENT", "DEVELOPMENT_TERTILE_BOUNDARY_TIE"
    if cost <= 0:
        return result, "ELIMINATED", "DEVELOPMENT", "DEVELOPMENT_COST_NOT_POSITIVE"
    holdout = _selection_metrics(
        holdout_pairs, snapshot, hypothesis["direction"], hypothesis["costBps"])
    result["holdout"] = holdout
    if holdout["samples"] < MIN_SELECTION_SAMPLES:
        return result, "ELIMINATED", "HOLDOUT", "INSUFFICIENT_HOLDOUT_SAMPLES"
    if holdout["rankIc"] is None:
        return result, "ELIMINATED", "HOLDOUT", "UNDEFINED_HOLDOUT_RANK_IC"
    if holdout["rankIc"] * hypothesis["direction"] <= 0:
        return result, "ELIMINATED", "HOLDOUT", "HOLDOUT_DIRECTION_INVALID"
    if holdout["costAdjustedContribution"] is None:
        return result, "ELIMINATED", "HOLDOUT", "HOLDOUT_TERTILE_BOUNDARY_TIE"
    if holdout["costAdjustedContribution"] <= 0:
        return result, "ELIMINATED", "HOLDOUT", "HOLDOUT_COST_NOT_POSITIVE"
    return result, "CANDIDATE", "HOLDOUT", "DEVELOPMENT_AND_HOLDOUT_CONFIRMED"


def search(snapshot, request, *, monotonic=time.monotonic):
    prepared_snapshot = _canonical_snapshot(snapshot, require_series=True, strict=True)
    plan = _request_plan(request, prepared_snapshot)
    leakage = _leakage_check(prepared_snapshot)
    if not leakage["passed"]:
        raise ValueError("因子搜索的样本分段存在重叠，拒绝执行。")
    target_ids = set(plan["targetInstIds"])
    target_series = [series for series in prepared_snapshot["series"] if series["instId"] in target_ids]
    selection_policy = plan["selectionPolicy"]
    identities = []
    for hypothesis in plan["hypotheses"]:
        for series in target_series:
            hypothesis_key = _hypothesis_key(hypothesis, prepared_snapshot, series)
            raw_metrics_key = _raw_metrics_key(prepared_snapshot["inputSha256"], hypothesis_key)
            evaluation_key = _evaluation_key(
                prepared_snapshot["inputSha256"], hypothesis_key, plan["familySize"], plan["alpha"])
            identity = {
                "evaluationKey": evaluation_key,
                "rawMetricsKey": raw_metrics_key,
                "hypothesisKey": hypothesis_key,
                "formulaId": hypothesis["formulaId"],
                "formulaVersion": hypothesis["formulaVersion"],
                "instId": series["instId"],
                "source": "snapshot.closes",
                "applicableMarket": "USDT_PERPETUAL",
                "predictionTarget": f"forward_log_return_{prepared_snapshot['horizon']}_bars",
                "direction": hypothesis["direction"],
                "lookbackBars": hypothesis["lookback"],
                "costBps": hypothesis["costBps"],
                "invalidationCondition": FORMULA_REGISTRY[hypothesis["formulaId"]]["invalidationCondition"],
            }
            identities.append((identity, hypothesis, series))
    first_by_evaluation = {}
    started = monotonic()
    attempted = 0
    completed = 0
    exhausted_reason = None
    trials = []
    for position, (identity, hypothesis, series) in enumerate(identities):
        trial_id = f"T{position + 1}"
        duplicate_of = first_by_evaluation.get(identity["evaluationKey"])
        if duplicate_of is None:
            first_by_evaluation[identity["evaluationKey"]] = trial_id
        now = monotonic()
        elapsed_ms = (now - started) * 1000
        if exhausted_reason is None:
            if attempted >= plan["maxTrials"]:
                exhausted_reason = "TRIAL_BUDGET"
            elif elapsed_ms >= plan["remainingMs"]:
                exhausted_reason = "WALL_TIME_BUDGET"
        if exhausted_reason is not None:
            trials.append(_empty_trial(
                {"trialId": trial_id, **identity}, selection_policy,
                "BUDGET_EXHAUSTED", "BUDGET", exhausted_reason, duplicate_of
            ))
            continue
        if duplicate_of is not None:
            trials.append(_empty_trial(
                {"trialId": trial_id, **identity}, selection_policy,
                "ELIMINATED", "DEDUPLICATION", "DUPLICATE_HYPOTHESIS", duplicate_of
            ))
            continue
        attempted += 1
        try:
            metrics, status, stage, reason = _evaluate_search_trial(
                prepared_snapshot, hypothesis, series, plan["familySize"], plan["alpha"]
            )
        except Exception as error:
            metrics = None
            status, stage, reason = (
                "FAILED", "EVALUATION", f"EVALUATION_FAILED:{type(error).__name__}"
            )
        finished_ms = (monotonic() - started) * 1000
        if finished_ms >= plan["remainingMs"]:
            timed_out = _empty_trial(
                {"trialId": trial_id, **identity}, selection_policy,
                "TIMED_OUT", "BUDGET", "WALL_TIME_BUDGET", duplicate_of
            )
            if metrics is not None:
                timed_out.update({
                    "development": metrics["development"],
                    "holdout": metrics["holdout"],
                    "pValue": metrics["pValue"],
                    "adjustedPValue": metrics["adjustedPValue"],
                    "costAdjustedContribution": metrics["costAdjustedContribution"],
                })
            trials.append(timed_out)
            exhausted_reason = "WALL_TIME_BUDGET"
            continue
        if metrics is None:
            trials.append(_empty_trial(
                {"trialId": trial_id, **identity}, selection_policy, status, stage, reason, duplicate_of))
            continue
        completed += 1
        trial = {
            "trialId": trial_id,
            **identity,
            "selectionPolicy": selection_policy,
            "status": status,
            "stage": stage,
            "reason": reason,
            "development": metrics["development"],
            "holdout": metrics["holdout"],
            "pValue": metrics["pValue"],
            "adjustedPValue": metrics["adjustedPValue"],
            "costAdjustedContribution": metrics["costAdjustedContribution"],
            "independentHoldout": status == "CANDIDATE",
            "evidenceUse": "CURRENT_RUN",
            "duplicateOf": duplicate_of,
        }
        decision_summary = {
            "status": status,
            "stage": stage,
            "reason": reason,
            "independentHoldout": trial["independentHoldout"],
            "developmentSampleWindow": metrics["development"].get("sampleWindow"),
            "holdoutSampleWindow": metrics["holdout"].get("sampleWindow") if metrics["holdout"] else None,
            "developmentCostResult": metrics["development"]["costEvidence"]["resultSummary"],
            "holdoutCostResult": (
                metrics["holdout"]["costEvidence"]["resultSummary"] if metrics["holdout"] else None
            ),
        }
        trial["evidenceSummary"] = {
            **decision_summary,
            "decisionSha256": _canonical_sha256(decision_summary),
        }
        trials.append(trial)
    elapsed_ms = max(0.0, (monotonic() - started) * 1000)
    remaining_ms = max(0.0, plan["remainingMs"] - elapsed_ms)
    result_summary = {
        "schemaVersion": 1,
        "familySize": plan["familySize"],
        "alpha": plan["alpha"],
        "decisionPolicyVersion": DECISION_POLICY_VERSION,
        "bucketRule": COST_BUCKET_RULE,
        "trialCounts": {
            status: sum(1 for trial in trials if trial["status"] == status)
            for status in ("CANDIDATE", "ELIMINATED", "FAILED", "TIMED_OUT", "BUDGET_EXHAUSTED")
        },
        "independentCandidateCount": sum(
            1 for trial in trials if trial["status"] == "CANDIDATE" and trial["independentHoldout"] is True),
        "duplicateCount": sum(1 for trial in trials if trial["status"] == "DUPLICATE_REUSED"),
        "allTrialsTerminal": all(trial["status"] in {
            "CANDIDATE", "ELIMINATED", "FAILED", "TIMED_OUT", "BUDGET_EXHAUSTED", "DUPLICATE_REUSED",
        } for trial in trials),
    }
    result_summary["decisionSha256"] = _canonical_sha256([
        {
            "evaluationKey": trial["evaluationKey"],
            "status": trial["status"],
            "stage": trial["stage"],
            "reason": trial["reason"],
            "adjustedPValue": trial["adjustedPValue"],
            "costAdjustedContribution": trial["costAdjustedContribution"],
            "independentHoldout": trial["independentHoldout"],
        }
        for trial in trials
    ])
    return {
        "methodVersion": METHOD_VERSION,
        "searchVersion": SEARCH_VERSION,
        "inputSha256": prepared_snapshot["inputSha256"],
        "planSha256": plan["planSha256"],
        "selectionPolicy": selection_policy,
        "leakageCheck": leakage,
        "plan": {
            "familySize": plan["familySize"],
            "alpha": plan["alpha"],
            "decisionPolicyVersion": DECISION_POLICY_VERSION,
            "bucketRule": COST_BUCKET_RULE,
            "registeredHypotheses": len(plan["hypotheses"]),
            "registeredMarkets": len(target_series),
            "maxTrials": plan["maxTrials"],
        },
        "budget": {
            "maxTrials": plan["maxTrials"],
            "timeBudgetMs": plan["remainingMs"],
            "maxWallMs": plan["maxWallMs"],
            "attemptedTrials": attempted,
            "completedTrials": completed,
            "elapsedMs": elapsed_ms,
            "remainingMs": remaining_ms,
            "exhausted": exhausted_reason is not None,
            "reason": exhausted_reason,
        },
        "resultSummary": result_summary,
        "trials": trials,
    }


if __name__ == "__main__":
    parser = ArgumentParser(description="Replay a downloaded CoinScope factor scan report")
    parser.add_argument("report", type=Path)
    args = parser.parse_args()
    try:
        report = json.loads(args.report.read_text(encoding="utf-8"))
        print(json.dumps(scan(report["snapshot"]), ensure_ascii=False, allow_nan=False, indent=2))
    except (OSError, KeyError, TypeError, ValueError, OverflowError) as error:
        parser.error(str(error))
