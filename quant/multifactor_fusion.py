"""Read-only, deterministic multi-factor training and evaluation."""
from hashlib import sha256
import json
from math import isfinite, log
import re
from statistics import mean, pstdev

import factor_scan as factor_registry


EXPERIMENT_TYPE = "MULTI_FACTOR_FUSION_V1"
ALGORITHM_VERSION = "multi-factor-fusion-v2"
LEGACY_ALGORITHM_VERSION = "multi-factor-fusion-v1"
FIXED_CONDITIONS = {
    "costBpsPerSide": 10,
    "openCostBps": 10,
    "closeCostBps": 10,
    "costBasis": "OPEN_AND_CLOSE_NOTIONAL",
    "costSource": "FIXED_RESEARCH_ASSUMPTION",
    "costScope": "ALL_STRATEGY_BENCHMARK_SINGLE_FACTOR_AND_LEAVE_ONE_OUT_GROUPS",
    "fundingIncluded": False,
    "grossExposure": 1.0,
    "longExposure": 0.5,
    "shortExposure": 0.5,
    "maxInstrumentWeight": 0.5,
    "trainingRatioPpm": 700000,
    "signalTiming": "BAR_CLOSE",
    "entryTiming": "NEXT_BAR_OPEN",
    "exitTiming": "OPEN_AFTER_HORIZON",
    "rebalance": "EVERY_HORIZON_BARS",
    "missingPolicy": "DROP_WITHOUT_INTERPOLATION",
    "tiePolicy": "INSTRUMENT_ID_LEXICOGRAPHIC",
    "correlationThreshold": 0.9,
    "minimumCorrelationObservations": 8,
    "minimumTrainingIcSamples": 3,
}
LEGACY_CONDITIONS = {
    **FIXED_CONDITIONS,
    "openCostBps": 0,
    "closeCostBps": 10,
    "costBasis": "EXIT_NOTIONAL_ONLY",
    "costSource": "LEGACY_MULTI_FACTOR_FUSION_V1",
    "costScope": "STRATEGY_LEGS_ONLY",
    "fundingPolicy": "FUNDING_DATA_NOT_SUPPLIED",
}


def _canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
                      allow_nan=False).encode("utf-8")


def _digest(value):
    return sha256(_canonical(value)).hexdigest()


def _finite(value, name):
    if type(value) not in (int, float) or not isfinite(value):
        raise ValueError(f"{name} must be a finite number")
    return float(value)


def _normalize_registry(registry):
    if not isinstance(registry, (list, tuple)) or not 1 <= len(registry) <= 8:
        raise ValueError("factor registry must contain 1 to 8 factors")
    result, ids = [], set()
    allowed = {"momentum", "deviation", "volatility", "constant"}
    for item in registry:
        if not isinstance(item, dict):
            raise ValueError("factor registry entries must be objects")
        factor_id, version = item.get("id"), item.get("version")
        kind, lookback, formula = item.get("kind"), item.get("lookback", factor_registry.LOOKBACK), item.get("formula")
        if (not isinstance(factor_id, str) or not re.fullmatch(r"[a-z][a-z0-9_]{0,31}", factor_id)
                or factor_id in ids):
            raise ValueError("factor ids must be unique lowercase identifiers")
        if type(version) is not int or version <= 0:
            raise ValueError("factor versions must be positive integers")
        if kind not in allowed or type(lookback) is not int or not 2 <= lookback <= 60:
            raise ValueError("factor evaluator and lookback are invalid")
        if not isinstance(formula, str) or not 1 <= len(formula) <= 240:
            raise ValueError("factor formula must be bounded text")
        ids.add(factor_id)
        result.append({"id": factor_id, "version": version, "kind": kind,
                       "lookback": lookback, "formula": formula})
    return result


def _normalize_rows(raw, bars, first, step, closed_through, inst_id):
    if not isinstance(raw, list) or len(raw) != bars:
        raise ValueError(f"{inst_id} must contain exactly {bars} closed bars")
    result = []
    for index, row in enumerate(raw):
        if not isinstance(row, list) or len(row) != 5:
            raise ValueError("each frozen bar must be [openTime, open, high, low, close]")
        opening_time = row[0]
        if type(opening_time) is not int or opening_time != first + index * step:
            raise ValueError("bar timestamps must be aligned, continuous and ordered")
        opening, high, low, close = (_finite(row[offset], "OHLC") for offset in range(1, 5))
        if min(opening, high, low, close) <= 0 or not low <= opening <= high or not low <= close <= high:
            raise ValueError("bar OHLC values are invalid")
        result.append([opening_time, opening, high, low, close])
    if result[-1][0] + step != closed_through:
        raise ValueError("closedThrough must equal the last bar close boundary")
    return result


def _normalize_data(data):
    if not isinstance(data, dict) or data.get("experimentType") != EXPERIMENT_TYPE:
        raise ValueError("unsupported fusion experiment type")
    source_digest = data.get("sourceDigest")
    if source_digest is not None and (
            not isinstance(source_digest, str) or not re.fullmatch(r"[0-9a-f]{64}", source_digest)):
        raise ValueError("sourceDigest must be a lowercase SHA-256 digest")
    bar, bars, horizon = data.get("bar"), data.get("bars"), data.get("horizon")
    closed_through = data.get("closedThrough")
    if (bar not in factor_registry.INTERVALS or type(bars) is not int or not 300 <= bars <= 600
            or type(horizon) is not int or horizon not in (1, 3, 6)
            or type(closed_through) is not int or closed_through <= 0):
        raise ValueError("fusion bar, bars, horizon or closedThrough is invalid")
    step = factor_registry.INTERVALS[bar]
    if closed_through % step:
        raise ValueError("closedThrough must align with the selected bar")
    supplied = data.get("conditions")
    if supplied is not None:
        if not isinstance(supplied, dict) or any(
                key not in FIXED_CONDITIONS or FIXED_CONDITIONS[key] != value
                for key, value in supplied.items()):
            raise ValueError("fusion cost and risk conditions are fixed and cannot be overridden")
    series, ids = [], set()
    first = closed_through - bars * step
    raw_series = data.get("series")
    if not isinstance(raw_series, list) or not 2 <= len(raw_series) <= 4:
        raise ValueError("fusion requires 2 to 4 instruments")
    for entry in raw_series:
        if not isinstance(entry, dict):
            raise ValueError("series entries must be objects")
        inst_id = entry.get("instId")
        if (not isinstance(inst_id, str) or not re.fullmatch(r"[A-Z0-9]{1,20}-USDT-SWAP", inst_id)
                or inst_id in ids):
            raise ValueError("fusion instruments must be unique USDT perpetual contracts")
        ids.add(inst_id)
        rows = _normalize_rows(entry.get("rows"), bars, first, step, closed_through, inst_id)
        series.append({"instId": inst_id, "rows": rows})
    return {"experimentType": EXPERIMENT_TYPE, "bar": bar, "bars": bars, "horizon": horizon,
            "closedThrough": closed_through, "series": series}


def _factor_value(log_prices, index, factor):
    lookback = factor["lookback"]
    if index < lookback:
        return None
    kind = factor["kind"]
    if kind == "constant":
        return 0.0
    window = log_prices[index - lookback:index + 1]
    if kind == "momentum":
        return window[-1] - window[0]
    level = window[1:]
    dispersion = pstdev(level)
    if kind == "deviation":
        return None if dispersion <= 1e-15 else (window[-1] - mean(level)) / dispersion
    returns = [end - start for start, end in zip(window, window[1:])]
    return pstdev(returns)


def _ranks(values):
    order = sorted(range(len(values)), key=lambda index: (values[index], index))
    result = [0.0] * len(values)
    position = 0
    while position < len(order):
        end = position + 1
        while end < len(order) and values[order[end]] == values[order[position]]:
            end += 1
        rank = (position + 1 + end) / 2.0
        for offset in range(position, end):
            result[order[offset]] = rank
        position = end
    return result


def _pearson(left, right):
    if len(left) != len(right) or len(left) < 2:
        return None
    left_mean, right_mean = mean(left), mean(right)
    left_delta = [value - left_mean for value in left]
    right_delta = [value - right_mean for value in right]
    left_var = sum(value * value for value in left_delta)
    right_var = sum(value * value for value in right_delta)
    if left_var <= 1e-18 or right_var <= 1e-18:
        return None
    return sum(a * b for a, b in zip(left_delta, right_delta)) / (left_var * right_var) ** 0.5


def _spearman(left, right):
    if len(left) < 2 or len(left) != len(right):
        return None
    return _pearson(_ranks(left), _ranks(right))


def _centered_ranks(points):
    if len(points) < 2:
        return {key: 0.0 for key in points}
    ranks = _ranks([points[key] for key in points])
    scale = len(points) - 1
    return {key: 2.0 * (rank - 1.0) / scale - 1.0 for key, rank in zip(points, ranks)}


def _sample_returns(series, index, horizon):
    entry_index, exit_index = index + 1, index + 1 + horizon
    result = {}
    for instrument in series:
        entry = instrument["rows"][entry_index][1]
        exit_price = instrument["rows"][exit_index][1]
        result[instrument["instId"]] = exit_price / entry - 1.0
    return result


def _component_exposures(series, registry, indices, horizon):
    logs = {item["instId"]: [log(row[4]) for row in item["rows"]] for item in series}
    result = []
    for index in indices:
        returns = _sample_returns(series, index, horizon)
        sample = {"index": index, "returns": returns, "factors": {}}
        for factor in registry:
            raw = {}
            for instrument in series:
                value = _factor_value(logs[instrument["instId"]], index, factor)
                if value is not None and isfinite(value):
                    raw[instrument["instId"]] = value
            sample["factors"][factor["id"]] = {
                "raw": raw,
                "rank": _centered_ranks(raw),
                "ic": _spearman(list(raw.values()), [returns[key] for key in raw]) if raw else None,
            }
        result.append(sample)
    return result


def _factor_statistics(training, registry):
    factors = {}
    for factor in registry:
        factor_id = factor["id"]
        ics = [sample["factors"][factor_id]["ic"] for sample in training
               if sample["factors"][factor_id]["ic"] is not None]
        defined = len(ics)
        train_ic = (max(-1.0, min(1.0, mean(ics)))
                    if defined >= FIXED_CONDITIONS["minimumTrainingIcSamples"] else None)
        orientation = 0 if train_ic is None or abs(train_ic) <= 1e-15 else (1 if train_ic > 0 else -1)
        missing = sum(len(sample["returns"]) - len(sample["factors"][factor_id]["raw"])
                      for sample in training)
        factors[factor_id] = {
            "id": factor_id,
            "version": factor["version"],
            "formula": factor["formula"],
            "lookback": factor["lookback"],
            "trainIc": train_ic,
            "trainIcSamples": defined,
            "orientation": orientation,
            "missingTraining": missing,
        }
    return factors


def _correlations(training, registry):
    ids = [factor["id"] for factor in registry]
    matrix = [[None for _ in ids] for _ in ids]
    observations = [[0 for _ in ids] for _ in ids]
    for row, left in enumerate(ids):
        for column, right in enumerate(ids):
            if row == column:
                defined = any(sample["factors"][left]["rank"] for sample in training)
                matrix[row][column] = 1.0 if defined else None
                observations[row][column] = sum(len(sample["factors"][left]["rank"]) for sample in training)
                continue
            left_values, right_values = [], []
            for sample in training:
                for inst_id, value in sample["factors"][left]["rank"].items():
                    if inst_id in sample["factors"][right]["rank"]:
                        left_values.append(value)
                        right_values.append(sample["factors"][right]["rank"][inst_id])
            observations[row][column] = len(left_values)
            if len(left_values) >= FIXED_CONDITIONS["minimumCorrelationObservations"]:
                correlation = _pearson(left_values, right_values)
                matrix[row][column] = None if correlation is None else max(-1.0, min(1.0, correlation))
    return ids, matrix, observations


def _clusters(ids, matrix, factors):
    parent = list(range(len(ids)))

    def find(index):
        while parent[index] != index:
            parent[index] = parent[parent[index]]
            index = parent[index]
        return index

    def union(left, right):
        left_root, right_root = find(left), find(right)
        if left_root != right_root:
            parent[right_root] = min(left_root, right_root)
            parent[left_root] = min(left_root, right_root)

    for row in range(len(ids)):
        for column in range(row + 1, len(ids)):
            value = matrix[row][column]
            if value is not None and abs(value) >= FIXED_CONDITIONS["correlationThreshold"]:
                union(row, column)
    members = {}
    for index, factor_id in enumerate(ids):
        members.setdefault(find(index), []).append(factor_id)
    result = []
    for root in sorted(members):
        cluster_members = sorted(members[root], key=lambda factor_id: ids.index(factor_id))
        active = [factor_id for factor_id in cluster_members
                  if factors[factor_id]["trainIc"] is not None
                  and factors[factor_id]["orientation"] != 0]
        strength = max((abs(factors[factor_id]["trainIc"]) for factor_id in active), default=0.0)
        result.append({
            "id": f"cluster-{len(result) + 1}",
            "members": cluster_members,
            "activeMembers": active,
            "strength": strength,
        })
    return result


def _weights(registry, factors, correlation, observations):
    ids, matrix, observation_matrix = correlation
    clusters = _clusters(ids, matrix, factors)
    total_strength = sum(cluster["strength"] for cluster in clusters)
    weights = {factor_id: 0.0 for factor_id in ids}
    if total_strength > 1e-15:
        method = "TRAIN_RANK_IC_CLUSTER_STRENGTH_V1"
        for cluster in clusters:
            cluster_weight = cluster["strength"] / total_strength
            cluster["weight"] = cluster_weight
            recipients = cluster["activeMembers"]
            if recipients:
                for factor_id in recipients:
                    weights[factor_id] = cluster_weight / len(recipients)
    else:
        method = "EQUAL_CLUSTER_FALLBACK_NO_TRAINING_SIGNAL"
        for cluster in clusters:
            cluster_weight = 1.0 / len(clusters)
            cluster["weight"] = cluster_weight
            for factor_id in cluster["members"]:
                weights[factor_id] = cluster_weight / len(cluster["members"])
    return weights, clusters, method, ids, matrix, observation_matrix


def _evaluate(series, registry, training_set, evaluation_set, factor_ids, weights, orientations,
              bar, horizon, cost_bps, legacy_cost=False):
    by_id = {factor["id"]: factor for factor in registry}
    cost_rate = cost_bps / 10000.0
    open_rate = 0.0 if legacy_cost else cost_rate
    close_rate = cost_rate
    periods, skipped = [], []
    for sample in evaluation_set:
        index = sample["index"]
        scores, missing = {}, set()
        for inst_id, outcome_return in sample["returns"].items():
            numerator = denominator = 0.0
            for factor_id in factor_ids:
                weight = weights.get(factor_id, 0.0)
                if weight <= 0:
                    continue
                value = sample["factors"][factor_id]["rank"].get(inst_id)
                if value is None:
                    missing.add((factor_id, inst_id))
                    continue
                orientation = orientations.get(factor_id) or 1
                numerator += weight * orientation * value
                denominator += weight
            if denominator > 0:
                scores[inst_id] = numerator / denominator
        if len(scores) < 2:
            skipped.append({"signalAt": series[0]["rows"][index][0] + factor_registry.INTERVALS[bar],
                            "reason": "INSUFFICIENT_SCORED_INSTRUMENTS", "missing": len(missing)})
            continue
        ordered = sorted(scores, key=lambda inst_id: (-scores[inst_id], inst_id))
        if scores[ordered[0]] - scores[ordered[-1]] <= 1e-12:
            skipped.append({"signalAt": series[0]["rows"][index][0] + factor_registry.INTERVALS[bar],
                            "reason": "NO_CROSS_SECTIONAL_SIGNAL", "missing": len(missing)})
            continue
        leg_count = len(ordered) // 2
        if leg_count < 1:
            skipped.append({"signalAt": series[0]["rows"][index][0] + factor_registry.INTERVALS[bar],
                            "reason": "INSUFFICIENT_RANK_SPREAD", "missing": len(missing)})
            continue
        long_ids, short_ids = ordered[:leg_count], ordered[-leg_count:]
        position_weights = {inst_id: 0.0 for inst_id in sample["returns"]}
        for inst_id in long_ids:
            position_weights[inst_id] = FIXED_CONDITIONS["longExposure"] / leg_count
        for inst_id in short_ids:
            position_weights[inst_id] = -FIXED_CONDITIONS["shortExposure"] / leg_count
        returns = sample["returns"]
        gross_pnl = sum(weight * returns[inst_id] for inst_id, weight in position_weights.items())
        cost = sum(abs(weight) * (open_rate + (1.0 + returns[inst_id]) * close_rate)
                   for inst_id, weight in position_weights.items())
        net = gross_pnl - cost
        gross = sum(abs(weight) for weight in position_weights.values())
        signed = sum(position_weights.values())
        long_exposure = sum(weight for weight in position_weights.values() if weight > 0)
        short_exposure = -sum(weight for weight in position_weights.values() if weight < 0)
        market_return = mean(returns.values())
        benchmark_gross_pnl = signed * market_return
        if legacy_cost:
            benchmark_cost = gross * (2.0 + market_return) * cost_rate
        else:
            benchmark_cost = gross * (open_rate + (1.0 + market_return) * close_rate)
        benchmark_net = benchmark_gross_pnl - benchmark_cost
        signal_at = series[0]["rows"][index][0] + factor_registry.INTERVALS[bar]
        entry_at = series[0]["rows"][index + 1][0]
        exit_at = series[0]["rows"][index + 1 + horizon][0]
        periods.append({
            "sampleIndex": index,
            "signalAt": signal_at,
            "entryAt": entry_at,
            "exitAt": exit_at,
            "scores": scores,
            "weights": position_weights,
            "directions": {inst_id: ("LONG" if inst_id in long_ids else
                                     "SHORT" if inst_id in short_ids else "NEUTRAL")
                           for inst_id in sample["returns"]},
            "returns": returns,
            "longExposure": long_exposure,
            "shortExposure": short_exposure,
            "grossExposure": gross,
            "signedExposure": signed,
            "marketReturn": market_return,
            "grossPnl": gross_pnl,
            "cost": cost,
            "net": net,
            "benchmarkGrossPnl": benchmark_gross_pnl,
            "benchmarkCost": benchmark_cost,
            "benchmarkNet": benchmark_net,
            "deltaVsBaseline": net - benchmark_net,
            "benchmarkExposure": {
                "longExposure": (gross + signed) / 2.0,
                "shortExposure": (gross - signed) / 2.0,
                "grossExposure": gross,
                "signedExposure": signed,
            },
            "missingFactors": sorted({factor_id for factor_id, _ in missing
                                      if factor_id in factor_ids}),
        })
    equity, peak, max_drawdown = 0.0, 0.0, 0.0
    for period in periods:
        equity += period["net"]
        peak = max(peak, equity)
        max_drawdown = max(max_drawdown, peak - equity)
    summary = {
        "net": sum(period["net"] for period in periods),
        "grossPnl": sum(period["grossPnl"] for period in periods),
        "cost": sum(period["cost"] for period in periods),
        "benchmarkNet": sum(period["benchmarkNet"] for period in periods),
        "deltaVsBaseline": sum(period["deltaVsBaseline"] for period in periods),
        "periods": len(periods),
        "tradeLegs": sum(sum(1 for weight in period["weights"].values() if weight != 0)
                         for period in periods),
        "positivePeriods": sum(period["net"] > 0 for period in periods),
        "maxDrawdown": max_drawdown,
        "skippedPeriods": len(skipped),
    }
    benchmark_method = ("SAME_SIGNED_AND_GROSS_EQUAL_MARKET_BASKET_V1_LEGACY_COST"
                        if legacy_cost else
                        "SAME_SIGNED_AND_GROSS_EQUAL_MARKET_BASKET_V2_SIDE_COST")
    return {
        "summary": summary,
        "benchmarkMethod": benchmark_method,
        "periods": periods,
        "skipped": skipped,
    }


def _legacy_evaluation(series, registry, training, evaluation, factor_ids, weights, orientations,
                       bar, horizon):
    return _evaluate(series, registry, training, evaluation, factor_ids, weights, orientations,
                     bar, horizon, FIXED_CONDITIONS["costBpsPerSide"], legacy_cost=True)


def run_legacy_multifactor_experiment(data, registry=None):
    """Recompute the archived v1 formula and label it as legacy-only."""
    normalized = _normalize_data(data)
    registry = _normalize_registry(registry or factor_registry.FACTOR_REGISTRY)
    bar, bars, horizon = normalized["bar"], normalized["bars"], normalized["horizon"]
    step = factor_registry.INTERVALS[bar]
    series = normalized["series"]
    first, closed_through = series[0]["rows"][0][0], normalized["closedThrough"]
    split = factor_registry.LOOKBACK + (bars - factor_registry.LOOKBACK) * 7 // 10
    eval_start = first + (split + 1) * step
    training_indices = list(range(factor_registry.LOOKBACK, split - horizon + 1, horizon))
    evaluation_indices = list(range(split, bars - 1 - horizon, horizon))
    if not training_indices or not evaluation_indices:
        raise ValueError("fusion requires both complete training and evaluation samples")
    scan_snapshot = {
        "bar": bar, "bars": bars, "horizon": horizon, "closedThrough": closed_through,
        "series": [{"instId": item["instId"], "closes": [row[4] for row in item["rows"]]}
                   for item in series],
    }
    factor_scan_report = factor_registry.scan(scan_snapshot)
    if factor_scan_report["holdoutFrom"] != eval_start:
        raise ValueError("factor registry holdout boundary does not match the fusion split")
    production_registry = _normalize_registry(factor_registry.FACTOR_REGISTRY)
    registry_definition = {
        "source": ("factor_scan.FACTOR_REGISTRY"
                   if registry == production_registry else "FIXED_CUSTOM_REGISTRY"),
        "methodVersion": factor_scan_report["methodVersion"],
        "factors": [{"id": factor["id"], "version": factor["version"],
                     "formula": factor["formula"], "lookback": factor["lookback"]}
                    for factor in registry],
    }
    registry_digest = _digest(registry_definition)
    canonical_snapshot = {
        "experimentType": EXPERIMENT_TYPE,
        "bar": bar,
        "bars": bars,
        "horizon": horizon,
        "closedThrough": closed_through,
        "series": series,
    }
    normalized_input_sha256 = _digest(canonical_snapshot)
    input_sha256 = data.get("sourceDigest") or normalized_input_sha256
    canonical_experiment = {
        **canonical_snapshot,
        "registryDigest": registry_digest,
        "conditions": LEGACY_CONDITIONS,
    }
    experiment_sha256 = _digest(canonical_experiment)
    training = _component_exposures(series, registry, training_indices, horizon)
    evaluation = _component_exposures(series, registry, evaluation_indices, horizon)
    factors = _factor_statistics(training, registry)
    correlation = _correlations(training, registry)
    ids, matrix, observation_matrix = correlation

    def estimate(selected_ids):
        selected_registry = [factor for factor in registry if factor["id"] in selected_ids]
        selected_factors = {key: factors[key] for key in selected_ids}
        if not selected_registry:
            return selected_registry, {}, {}, [], "EMPTY_FACTOR_SET"
        ids_for_subset, matrix_for_subset, observations_for_subset = _correlations(
            training, selected_registry)
        weights, clusters, method, _, _, _ = _weights(
            selected_registry, selected_factors,
            (ids_for_subset, matrix_for_subset, observations_for_subset),
            observations_for_subset)
        orientations = {factor_id: selected_factors[factor_id]["orientation"]
                        for factor_id in selected_ids}
        return selected_registry, weights, orientations, clusters, method

    common = {
        "algorithmVersion": LEGACY_ALGORITHM_VERSION,
        "inputSha256": input_sha256,
        "registryDigest": registry_digest,
        "bar": bar,
        "bars": bars,
        "horizon": horizon,
        "closedThrough": closed_through,
        "conditions": LEGACY_CONDITIONS,
    }
    groups = []
    for factor in registry:
        factor_id = factor["id"]
        direction = factors[factor_id]["orientation"] or 1
        evaluated = _legacy_evaluation(series, registry, training, evaluation, [factor_id],
                                       {factor_id: 1.0}, {factor_id: direction}, bar, horizon)
        groups.append({
            "id": f"single:{factor_id}", "kind": "SINGLE_FACTOR", "factorIds": [factor_id],
            "weights": {factor_id: 1.0}, "orientation": {factor_id: direction},
            "weightMethod": "SINGLE_FACTOR_TRAIN_ORIENTATION", "clusters": [],
            **common, **evaluated,
        })
    all_ids = [factor["id"] for factor in registry]
    _, fusion_weights, fusion_orientations, fusion_clusters, fusion_method = estimate(all_ids)
    fusion = _legacy_evaluation(series, registry, training, evaluation, all_ids, fusion_weights,
                                fusion_orientations, bar, horizon)
    fusion_group = {
        "id": "fusion", "kind": "FUSION", "factorIds": all_ids, "weights": fusion_weights,
        "orientation": fusion_orientations, "weightMethod": fusion_method,
        "clusters": fusion_clusters, **common, **fusion,
    }
    groups.append(fusion_group)
    leave_one_out = {}
    for removed in all_ids:
        remaining = [factor_id for factor_id in all_ids if factor_id != removed]
        _, weights, orientations, clusters, method = estimate(remaining)
        evaluated = _legacy_evaluation(series, registry, training, evaluation, remaining, weights,
                                       orientations, bar, horizon)
        group = {
            "id": f"without:{removed}", "kind": "LEAVE_ONE_OUT", "removedFactorId": removed,
            "factorIds": remaining, "weights": weights, "orientation": orientations,
            "weightMethod": method, "clusters": clusters, **common, **evaluated,
        }
        groups.append(group)
        delta = fusion_group["summary"]["net"] - group["summary"]["net"]
        leave_one_out[removed] = {
            "group": group["id"], "delta": delta,
            "negativeIncrement": delta < -1e-12, "noIncrement": abs(delta) <= 1e-12,
        }
        factors[removed].update({
            "leaveOneOutDelta": delta, "negativeIncrement": delta < -1e-12,
            "noIncrement": abs(delta) <= 1e-12, "leaveOneOutGroup": group["id"],
        })
    for factor_id, meta in factors.items():
        meta["weight"] = fusion_weights.get(factor_id, 0.0)
        meta["orientation"] = fusion_orientations.get(factor_id, meta["orientation"])
        meta["clusterId"] = next(cluster["id"] for cluster in fusion_clusters
                                 if factor_id in cluster["members"])
        meta["missingEvaluation"] = sum(
            len(sample["returns"]) - len(sample["factors"][factor_id]["raw"])
            for sample in evaluation)
    comparability = {
        "instrumentIds": [item["instId"] for item in series],
        "bar": bar, "bars": bars, "horizon": horizon, "closedThrough": closed_through,
        "trainingFrom": first + (training_indices[0] + 1) * step,
        "trainingTo": first + (training_indices[-1] + 1 + horizon) * step,
        "trainingSamples": len(training_indices),
        "evaluationFrom": eval_start,
        "evaluationTo": first + (evaluation_indices[-1] + 1 + horizon) * step,
        "evaluationSamples": len(evaluation_indices),
        "purgedSignalIndices": (list(range(split - horizon + 1, split)) if horizon > 1 else []),
        **LEGACY_CONDITIONS,
    }
    for group in groups:
        group["comparability"] = comparability
    report = {
        "experimentType": EXPERIMENT_TYPE,
        "algorithmVersion": LEGACY_ALGORITHM_VERSION,
        "bar": bar, "bars": bars, "horizon": horizon, "closedThrough": closed_through,
        "inputSha256": input_sha256, "normalizedInputSha256": normalized_input_sha256,
        "experimentSha256": experiment_sha256, "registryDigest": registry_digest,
        "registry": registry_definition,
        "factorScan": {
            "module": "factor_scan.py", "methodVersion": factor_scan_report["methodVersion"],
            "inputSha256": factor_scan_report["inputSha256"], "holdoutFrom": factor_scan_report["holdoutFrom"],
            "resultSha256": _digest({"holdoutFrom": factor_scan_report["holdoutFrom"],
                                     "results": factor_scan_report["results"]}),
        },
        "conditions": LEGACY_CONDITIONS,
        "training": {
            "splitIndex": split, "fromAt": comparability["trainingFrom"],
            "toAt": comparability["trainingTo"], "samples": len(training_indices),
            "sampleIndices": training_indices, "evaluationStartsAt": eval_start,
            "purgedSignalIndices": comparability["purgedSignalIndices"],
        },
        "evaluation": {
            "fromAt": comparability["evaluationFrom"], "toAt": comparability["evaluationTo"],
            "samples": len(evaluation_indices), "sampleIndices": evaluation_indices,
        },
        "factors": [factors[factor["id"]] for factor in registry],
        "correlations": {
            "factorIds": ids, "matrix": matrix, "observations": observation_matrix,
            "threshold": FIXED_CONDITIONS["correlationThreshold"],
        },
        "clusters": fusion_clusters,
        "contribution": leave_one_out,
        "groups": groups,
        "legacyLimitations": [
            "STRATEGY_CHARGES_EXIT_NOTIONAL_ONLY",
            "BENCHMARK_CHARGES_BOTH_SIDES",
            "NO_MATCHED_SUBSET_CONTRIBUTION_DECOMPOSITION",
        ],
        "notCurrentAlgorithm": True,
    }
    return _round_tree(report)


def _round_tree(value, digits=12):
    if isinstance(value, float):
        rounded = round(value, digits)
        return 0.0 if rounded == 0 else rounded
    if isinstance(value, dict):
        return {key: _round_tree(item, digits) for key, item in value.items()}
    if isinstance(value, list):
        return [_round_tree(item, digits) for item in value]
    return value


def _subset_contribution(fusion, without, factor_id):
    fusion_periods = {period["sampleIndex"]: period for period in fusion["periods"]}
    without_periods = {period["sampleIndex"]: period for period in without["periods"]}
    matched = sorted(set(fusion_periods) & set(without_periods))
    deltas = []
    for sample_index in matched:
        left, right = fusion_periods[sample_index], without_periods[sample_index]
        left_traded = {key for key, weight in left["weights"].items() if abs(weight) > 1e-12}
        right_traded = {key for key, weight in right["weights"].items() if abs(weight) > 1e-12}
        if left_traded != right_traded:
            continue
        if any(abs(left[key] - right[key]) > 1e-12
               for key in ("longExposure", "shortExposure", "grossExposure", "signedExposure")):
            continue
        deltas.append(left["net"] - right["net"])
    subset_delta = sum(deltas)
    group_delta = fusion["summary"]["net"] - without["summary"]["net"]
    return {
        "factorId": factor_id,
        "method": "SAME_SAMPLE_INDEX_EQUAL_EXPOSURE_NET_DIFFERENCE_V2",
        "matchedSamples": len(matched),
        "recomputedSamples": len(deltas),
        "subsetContribution": subset_delta,
        "groupStrategyDelta": group_delta,
        "coverageAndSkipDelta": group_delta - subset_delta,
        "fusionPeriods": fusion["summary"]["periods"],
        "withoutPeriods": without["summary"]["periods"],
        "fusionSkippedPeriods": fusion["summary"]["skippedPeriods"],
        "withoutSkippedPeriods": without["summary"]["skippedPeriods"],
        "comparable": bool(deltas),
        "negativeIncrement": bool(deltas) and subset_delta < -1e-12,
        "noIncrement": bool(deltas) and abs(subset_delta) <= 1e-12,
    }


def run_multifactor_experiment(data, registry=None):
    normalized = _normalize_data(data)
    registry = _normalize_registry(registry or factor_registry.FACTOR_REGISTRY)
    bar, bars, horizon = normalized["bar"], normalized["bars"], normalized["horizon"]
    step = factor_registry.INTERVALS[bar]
    series = normalized["series"]
    first, closed_through = series[0]["rows"][0][0], normalized["closedThrough"]
    split = factor_registry.LOOKBACK + (bars - factor_registry.LOOKBACK) * 7 // 10
    eval_start = first + (split + 1) * step
    training_indices = list(range(factor_registry.LOOKBACK, split - horizon + 1, horizon))
    evaluation_indices = list(range(split, bars - 1 - horizon, horizon))
    if not training_indices or not evaluation_indices:
        raise ValueError("fusion requires both complete training and evaluation samples")

    scan_snapshot = {
        "bar": bar, "bars": bars, "horizon": horizon, "closedThrough": closed_through,
        "series": [{"instId": item["instId"], "closes": [row[4] for row in item["rows"]]}
                   for item in series],
    }
    factor_scan_report = factor_registry.scan(scan_snapshot)
    if factor_scan_report["holdoutFrom"] != eval_start:
        raise ValueError("factor registry holdout boundary does not match the fusion split")
    production_registry = _normalize_registry(factor_registry.FACTOR_REGISTRY)
    registry_definition = {
        "source": ("factor_scan.FACTOR_REGISTRY"
                   if registry == production_registry else "FIXED_CUSTOM_REGISTRY"),
        "methodVersion": factor_scan_report["methodVersion"],
        "factors": [{"id": factor["id"], "version": factor["version"],
                     "formula": factor["formula"], "lookback": factor["lookback"]}
                    for factor in registry],
    }
    registry_digest = _digest(registry_definition)
    canonical_snapshot = {
        "experimentType": EXPERIMENT_TYPE,
        "bar": bar,
        "bars": bars,
        "horizon": horizon,
        "closedThrough": closed_through,
        "series": series,
    }
    normalized_input_sha256 = _digest(canonical_snapshot)
    input_sha256 = data.get("sourceDigest") or normalized_input_sha256
    canonical_experiment = {
        **canonical_snapshot,
        "registryDigest": registry_digest,
        "conditions": FIXED_CONDITIONS,
    }
    experiment_sha256 = _digest(canonical_experiment)
    training = _component_exposures(series, registry, training_indices, horizon)
    evaluation = _component_exposures(series, registry, evaluation_indices, horizon)
    factors = _factor_statistics(training, registry)
    correlation = _correlations(training, registry)
    ids, matrix, observation_matrix = correlation

    def estimate(selected_ids):
        selected_registry = [factor for factor in registry if factor["id"] in selected_ids]
        selected_factors = {key: factors[key] for key in selected_ids}
        if not selected_registry:
            return selected_registry, {}, {}, [], "EMPTY_FACTOR_SET"
        ids_for_subset, matrix_for_subset, observations_for_subset = _correlations(
            training, selected_registry)
        weights, clusters, method, _, _, _ = _weights(
            selected_registry, selected_factors,
            (ids_for_subset, matrix_for_subset, observations_for_subset),
            observations_for_subset)
        orientations = {factor_id: selected_factors[factor_id]["orientation"]
                        for factor_id in selected_ids}
        return selected_registry, weights, orientations, clusters, method

    registry_digest_by_id = registry_digest
    common = {
        "algorithmVersion": ALGORITHM_VERSION,
        "inputSha256": input_sha256,
        "registryDigest": registry_digest_by_id,
        "bar": bar,
        "bars": bars,
        "horizon": horizon,
        "closedThrough": closed_through,
        "conditions": FIXED_CONDITIONS,
    }
    groups = []
    single_groups = {}
    for factor in registry:
        factor_id = factor["id"]
        direction = factors[factor_id]["orientation"] or 1
        evaluated = _evaluate(series, registry, training, evaluation, [factor_id], {factor_id: 1.0},
                              {factor_id: direction}, bar, horizon,
                              FIXED_CONDITIONS["costBpsPerSide"])
        group = {
            "id": f"single:{factor_id}",
            "kind": "SINGLE_FACTOR",
            "factorIds": [factor_id],
            "weights": {factor_id: 1.0},
            "orientation": {factor_id: direction},
            "weightMethod": "SINGLE_FACTOR_TRAIN_ORIENTATION",
            "clusters": [], **common, **evaluated,
        }
        single_groups[factor_id] = group
        groups.append(group)

    all_ids = [factor["id"] for factor in registry]
    _, fusion_weights, fusion_orientations, fusion_clusters, fusion_method = estimate(all_ids)
    fusion = _evaluate(series, registry, training, evaluation, all_ids, fusion_weights,
                       fusion_orientations, bar, horizon, FIXED_CONDITIONS["costBpsPerSide"])
    fusion_group = {
        "id": "fusion",
        "kind": "FUSION",
        "factorIds": all_ids,
        "weights": fusion_weights,
        "orientation": fusion_orientations,
        "weightMethod": fusion_method,
        "clusters": fusion_clusters, **common, **fusion,
    }
    groups.append(fusion_group)
    leave_one_out = {}
    for removed in all_ids:
        remaining = [factor_id for factor_id in all_ids if factor_id != removed]
        _, weights, orientations, clusters, method = estimate(remaining)
        evaluated = _evaluate(series, registry, training, evaluation, remaining, weights,
                              orientations, bar, horizon, FIXED_CONDITIONS["costBpsPerSide"])
        group = {
            "id": f"without:{removed}",
            "kind": "LEAVE_ONE_OUT",
            "removedFactorId": removed,
            "factorIds": remaining,
            "weights": weights,
            "orientation": orientations,
            "weightMethod": method,
            "clusters": clusters, **common, **evaluated,
        }
        groups.append(group)
        attribution = _subset_contribution(fusion_group, group, removed)
        delta = attribution["groupStrategyDelta"]
        leave_one_out[removed] = {
            "group": group["id"],
            "delta": delta,
            "subsetContribution": attribution["subsetContribution"],
            "coverageAndSkipDelta": attribution["coverageAndSkipDelta"],
            "matchedSamples": attribution["matchedSamples"],
            "recomputedSamples": attribution["recomputedSamples"],
            "method": attribution["method"],
            "comparable": attribution["comparable"],
            "negativeIncrement": attribution["negativeIncrement"],
            "noIncrement": attribution["noIncrement"],
        }
        factors[removed].update({
            "leaveOneOutDelta": attribution["subsetContribution"],
            "groupStrategyDelta": attribution["groupStrategyDelta"],
            "coverageAndSkipDelta": attribution["coverageAndSkipDelta"],
            "matchedSamples": attribution["matchedSamples"],
            "recomputedSamples": attribution["recomputedSamples"],
            "leaveOneOutMethod": attribution["method"],
            "comparable": attribution["comparable"],
            "negativeIncrement": attribution["negativeIncrement"],
            "noIncrement": attribution["noIncrement"],
        })
        factors[removed]["leaveOneOutGroup"] = group["id"]

    for factor_id, meta in factors.items():
        meta["weight"] = fusion_weights.get(factor_id, 0.0)
        meta["orientation"] = fusion_orientations.get(factor_id, meta["orientation"])
        meta["clusterId"] = next(cluster["id"] for cluster in fusion_clusters
                                 if factor_id in cluster["members"])
        meta["missingEvaluation"] = sum(
            len(sample["returns"]) - len(sample["factors"][factor_id]["raw"])
            for sample in evaluation)

    purged_signal_indices = (list(range(split - horizon + 1, split))
                             if horizon > 1 else [])
    comparability = {
        "instrumentIds": [item["instId"] for item in series],
        "bar": bar,
        "bars": bars,
        "horizon": horizon,
        "closedThrough": closed_through,
        "trainingFrom": first + (training_indices[0] + 1) * step,
        "trainingTo": first + (training_indices[-1] + 1 + horizon) * step,
        "trainingSamples": len(training_indices),
        "evaluationFrom": eval_start,
        "evaluationTo": first + (evaluation_indices[-1] + 1 + horizon) * step,
        "evaluationSamples": len(evaluation_indices),
        "purgedSignalIndices": purged_signal_indices,
        **FIXED_CONDITIONS,
    }
    for group in groups:
        group["comparability"] = comparability

    report = {
        "experimentType": EXPERIMENT_TYPE,
        "algorithmVersion": ALGORITHM_VERSION,
        "bar": bar,
        "bars": bars,
        "horizon": horizon,
        "closedThrough": closed_through,
        "inputSha256": input_sha256,
        "normalizedInputSha256": normalized_input_sha256,
        "experimentSha256": experiment_sha256,
        "registryDigest": registry_digest,
        "registry": registry_definition,
        "factorScan": {
            "module": "factor_scan.py",
            "methodVersion": factor_scan_report["methodVersion"],
            "inputSha256": factor_scan_report["inputSha256"],
            "holdoutFrom": factor_scan_report["holdoutFrom"],
            "resultSha256": _digest({"holdoutFrom": factor_scan_report["holdoutFrom"],
                                     "results": factor_scan_report["results"]}),
        },
        "conditions": FIXED_CONDITIONS,
        "training": {
            "splitIndex": split,
            "fromAt": comparability["trainingFrom"],
            "toAt": comparability["trainingTo"],
            "samples": len(training_indices),
            "sampleIndices": training_indices,
            "evaluationStartsAt": eval_start,
            "purgedSignalIndices": comparability["purgedSignalIndices"],
        },
        "evaluation": {
            "fromAt": comparability["evaluationFrom"],
            "toAt": comparability["evaluationTo"],
            "samples": len(evaluation_indices),
            "sampleIndices": evaluation_indices,
        },
        "factors": [factors[factor["id"]] for factor in registry],
        "correlations": {
            "factorIds": ids,
            "matrix": matrix,
            "observations": observation_matrix,
            "threshold": FIXED_CONDITIONS["correlationThreshold"],
        },
        "clusters": fusion_clusters,
        "contribution": leave_one_out,
        "groups": groups,
        "costModel": {
            "version": ALGORITHM_VERSION,
            "source": FIXED_CONDITIONS["costSource"],
            "basis": FIXED_CONDITIONS["costBasis"],
            "openBps": FIXED_CONDITIONS["openCostBps"],
            "closeBps": FIXED_CONDITIONS["closeCostBps"],
            "fundingIncluded": FIXED_CONDITIONS["fundingIncluded"],
            "scope": FIXED_CONDITIONS["costScope"],
        },
    }
    return _round_tree(report)
