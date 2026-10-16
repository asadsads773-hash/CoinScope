"""Real chronological classification and cost-aware, out-of-sample simulations."""
import math
import os
from pathlib import Path
import time
from uuid import UUID, uuid4

import joblib
import numpy as np
from sklearn.ensemble import HistGradientBoostingClassifier
from sklearn.metrics import accuracy_score, confusion_matrix, f1_score

from config import config_hash, normalize_config
from features import CLASS_NAMES, FEATURE_NAMES, HOUR, LABELS, chronological_split, prepared, validate_candles, feature_frame


class ModelNotFound(ValueError):
    pass


class ModelMismatch(ValueError):
    pass


def new_classifier():
    # Disable sklearn's random validation/early-stopping split for time series.
    return HistGradientBoostingClassifier(
        learning_rate=.05, max_iter=120, max_leaf_nodes=15,
        max_depth=3, min_samples_leaf=20, l2_regularization=1,
        early_stopping=False, random_state=42,
    )


def fit_model(features, labels, indices):
    y = labels.loc[indices].astype(int).to_numpy()
    if len(np.unique(y)) < 2:
        raise ValueError("Training window must contain at least two market classes")
    model = new_classifier()
    model.fit(features.loc[indices, FEATURE_NAMES].to_numpy(dtype=float), y)
    return model


def probabilities(model, feature):
    estimated = model.predict_proba(np.asarray(feature, dtype=float).reshape(1, -1))[0]
    by_class = {int(key): float(value) for key, value in zip(model.classes_, estimated)}
    return {"up": by_class.get(2, 0.0), "down": by_class.get(0, 0.0), "sideways": by_class.get(1, 0.0)}


def decide(probability, feature, config):
    reasons = []
    def check(key, label, passed, actual, expected, direction, enabled=True):
        reasons.append({"key": key, "label": label, "passed": bool(passed) if enabled else True,
                        "actual": actual, "expected": expected, "direction": direction, "enabled": enabled})
        return bool(passed) if enabled else True

    eligible = {}
    for direction, name, opposite in (("LONG", "up", "down"), ("SHORT", "down", "up")):
        prefix = "long" if direction == "LONG" else "short"
        conditions = []
        conditions.append(check(prefix + "Probability", "上涨概率" if direction == "LONG" else "下跌概率",
                                probability[name] >= config["minProbability"], probability[name], f'>= {config["minProbability"]}', direction))
        gap = probability[name] - probability[opposite]
        conditions.append(check(prefix + "ProbabilityGap", "方向概率差", gap >= config["minProbabilityGap"], gap,
                                f'>= {config["minProbabilityGap"]}', direction))
        trend = feature["emaFast"] > feature["emaSlow"] and feature["close"] > feature["emaFast"] if direction == "LONG" else feature["emaFast"] < feature["emaSlow"] and feature["close"] < feature["emaFast"]
        conditions.append(check(prefix + "Trend", "EMA 趋势", trend,
                                {"close": float(feature["close"]), "emaFast": float(feature["emaFast"]), "emaSlow": float(feature["emaSlow"])},
                                "close > EMAfast > EMAslow" if direction == "LONG" else "close < EMAfast < EMAslow", direction, config["useTrendFilter"]))
        lower, upper = config["rsiLongMin" if direction == "LONG" else "rsiShortMin"], config["rsiLongMax" if direction == "LONG" else "rsiShortMax"]
        conditions.append(check(prefix + "Rsi", "RSI 区间", lower <= feature["rsi"] <= upper,
                                float(feature["rsi"]), f"{lower} .. {upper}", direction, config["useRsiFilter"]))
        conditions.append(check(prefix + "Volume", "成交量过滤", feature["volumeRatio"] >= config["minVolumeRatio"],
                                float(feature["volumeRatio"]), f'>= {config["minVolumeRatio"]}', direction, config["useVolumeFilter"]))
        conditions.append(check(prefix + "Atr", "ATR 波动与止损", 0 < feature["atrRatio"] <= config["maxAtrRatio"],
                                float(feature["atrRatio"]), f'0 < ATR / close <= {config["maxAtrRatio"]}', direction))
        if direction == "SHORT":
            conditions.append(check("shortEnabled", "允许做空", config["allowShort"], config["allowShort"], True, direction))
        eligible[direction] = all(conditions)
    if eligible["LONG"] and (not eligible["SHORT"] or probability["up"] >= probability["down"]):
        return "LONG", reasons
    if eligible["SHORT"]:
        return "SHORT", reasons
    return "WAIT", reasons


def training_description(candles, train_indices, test_indices, config):
    timestamp = lambda index: int(candles.loc[int(index), "time"])
    return {"trainStart": timestamp(train_indices[0]), "trainEnd": timestamp(train_indices[-1]),
            "trainLabelEnd": timestamp(train_indices[-1] + config["horizon"]),
            "testStart": timestamp(test_indices[0]), "testEnd": timestamp(test_indices[-1]),
            "trainSamples": len(train_indices), "testSamples": len(test_indices), "purgeBars": config["horizon"]}


def evaluate(model, features, labels, train_indices, test_indices):
    y = labels.loc[test_indices].astype(int).to_numpy()
    actual = model.predict(features.loc[test_indices, FEATURE_NAMES].to_numpy(dtype=float))
    majority = int(labels.loc[train_indices].value_counts().idxmax())
    return {"accuracy": float(accuracy_score(y, actual)),
            "macroF1": float(f1_score(y, actual, labels=LABELS, average="macro", zero_division=0)),
            "baselineAccuracy": float(np.mean(y == majority)),
            "confusionMatrix": confusion_matrix(y, actual, labels=LABELS).tolist(),
            "labels": [CLASS_NAMES[label] for label in LABELS], "probabilitiesCalibrated": False}


def model_directory():
    return Path(os.environ.get("PREDICTION_MODEL_DIR", "/models"))


def save_model(model, config, metadata):
    directory = model_directory()
    directory.mkdir(parents=True, exist_ok=True)
    identity = str(uuid4())
    final_path = directory / (identity + ".joblib")
    temporary = directory / (identity + ".tmp")
    artifact = {"schemaVersion": 1, "configHash": config_hash(config), "features": FEATURE_NAMES,
                "model": model, "metadata": metadata}
    try:
        joblib.dump(artifact, temporary)
        os.replace(temporary, final_path)
    finally:
        temporary.unlink(missing_ok=True)
    return identity


def load_model(identity, config):
    try:
        if not isinstance(identity, str) or str(UUID(identity)) != identity:
            raise ValueError()
    except (ValueError, TypeError, AttributeError):
        raise ValueError("modelId must be a canonical UUID") from None
    path = model_directory() / (identity + ".joblib")
    if not path.is_file() or path.is_symlink():
        raise ModelNotFound("Model artifact does not exist; train a new model")
    artifact = joblib.load(path)
    if artifact.get("schemaVersion") != 1 or artifact.get("features") != FEATURE_NAMES or artifact.get("configHash") != config_hash(config):
        raise ModelMismatch("Model and strategy configuration do not match; train this strategy version")
    return artifact


def train(raw_config, raw_candles):
    config = normalize_config(raw_config)
    candles = validate_candles(raw_candles)
    features, labels, _, indices = prepared(candles, config)
    train_indices, test_indices = chronological_split(indices, config["horizon"])
    holdout_model = fit_model(features, labels, train_indices)
    metrics = evaluate(holdout_model, features, labels, train_indices, test_indices)
    description = training_description(candles, train_indices, test_indices, config)
    # Evaluation is finished before fitting an independent current-inference model.
    final_model = fit_model(features, labels, indices)
    description["finalTrainEnd"] = int(candles.loc[indices[-1], "time"])
    description["finalLabelEnd"] = int(candles.loc[indices[-1] + config["horizon"], "time"])
    model_id = save_model(final_model, config, description)
    return {"modelId": model_id, "configHash": config_hash(config), "metrics": metrics,
            "training": description, "features": FEATURE_NAMES, "sampleCount": len(indices),
            "algorithm": "HistGradientBoostingClassifier", "createdAt": int(time.time() * 1000),
            "assumptions": ["按时间顺序留出最后20%标签样本评估，训练/测试间隔离预测窗口。",
                            "评估后重新拟合全部已知标签，只供当前预测；回测不会使用此最终模型。",
                            "概率是未校准的模型估计，不代表确定收益。"]}


def predict(raw_config, identity, raw_candles):
    config = normalize_config(raw_config)
    candles = validate_candles(raw_candles)
    artifact = load_model(identity, config)
    feature = feature_frame(candles, config).iloc[-1]
    if not np.isfinite(feature[FEATURE_NAMES]).all():
        raise ValueError("Latest candle does not have complete finite features")
    candle_time = int(candles.iloc[-1]["time"])
    if candle_time < artifact["metadata"]["finalLabelEnd"]:
        raise ValueError("Prediction candle predates data used to train this model")
    now = int(time.time() * 1000)
    if now - (candle_time + HOUR) > HOUR + 300000:
        raise ValueError("Latest closed candle is stale; synchronize recent data")
    probability = probabilities(artifact["model"], feature[FEATURE_NAMES])
    signal, reasons = decide(probability, feature, config)
    predicted = max(probability, key=probability.get)
    return {"probabilities": probability, "mlClass": {"up": "UP", "down": "DOWN", "sideways": "SIDEWAYS"}[predicted],
            "signal": signal, "reasons": reasons, "features": {key: float(value) for key, value in feature.items()},
            "candleTime": candle_time, "candleCloseTime": candle_time + HOUR,
            "signalTime": now, "horizonTargetTime": candle_time + (config["horizon"] + 1) * HOUR,
            "referencePrice": float(candles.iloc[-1]["close"]), "probabilitiesCalibrated": False,
            "modelId": identity, "configHash": config_hash(config)}


def stop_or_take(position, candle):
    """Conservative intrabar ordering. Gapped stops fill at the worse opening price."""
    if position["direction"] == "LONG":
        if candle["open"] <= position["stop"]:
            return float(candle["open"]), "GAP_STOP", int(candle["time"])
        if candle["low"] <= position["stop"]:
            return position["stop"], "STOP_LOSS", int(candle["time"]) + HOUR
        if candle["high"] >= position["take"]:
            return position["take"], "TAKE_PROFIT", int(candle["time"]) + HOUR
    else:
        if candle["open"] >= position["stop"]:
            return float(candle["open"]), "GAP_STOP", int(candle["time"])
        if candle["high"] >= position["stop"]:
            return position["stop"], "STOP_LOSS", int(candle["time"]) + HOUR
        if candle["low"] <= position["take"]:
            return position["take"], "TAKE_PROFIT", int(candle["time"]) + HOUR
    return None


def simulate(candles, features, model, start_index, config):
    cash = config["initialCapital"]
    position, pending = None, None
    trades, curve = [], []
    initial_time = int(candles.loc[start_index, "time"])
    benchmark_open = float(candles.loc[start_index, "open"])
    curve.append({"time": initial_time, "equity": cash, "benchmark": cash})
    total_fees = 0.0

    def exit_position(raw_price, reason, exit_time):
        nonlocal position, cash, total_fees
        side = 1 if position["direction"] == "LONG" else -1
        price = raw_price * (1 - side * config["slippageRate"])
        fee = price * position["quantity"] * config["feeRate"]
        gross = side * (price - position["entryPrice"]) * position["quantity"]
        cash += gross - fee
        total_fees += fee
        trades.append({"direction": position["direction"], "entryTime": position["entryTime"],
                       "exitTime": exit_time, "entryPrice": position["entryPrice"], "exitPrice": price,
                       "quantity": position["quantity"], "pnl": gross - fee - position["entryFee"],
                       "fees": fee + position["entryFee"], "exitReason": reason,
                       "signalTime": position["signalTime"]})
        position = None

    for index in range(int(start_index), len(candles)):
        candle = candles.loc[index]
        if pending is not None and position is None and cash > 0:
            direction, atr, signal_time = pending
            side = 1 if direction == "LONG" else -1
            entry = float(candle["open"]) * (1 + side * config["slippageRate"])
            distance = atr * config["stopAtr"]
            risk_quantity = cash * config["riskFraction"] / distance if distance > 0 else 0
            quantity = min(risk_quantity, cash / (entry * (1 + config["feeRate"])))
            stop = entry - side * distance
            take = entry + side * distance * config["rewardRisk"]
            if quantity > 0 and stop > 0 and take > 0:
                entry_fee = quantity * entry * config["feeRate"]
                cash -= entry_fee
                total_fees += entry_fee
                position = {"direction": direction, "entryPrice": entry, "entryTime": int(candle["time"]),
                            "entryIndex": index, "quantity": quantity, "entryFee": entry_fee,
                            "stop": stop, "take": take, "signalTime": signal_time}
        pending = None
        if position is not None:
            exit_event = stop_or_take(position, candle)
            if exit_event is not None:
                exit_position(*exit_event)
            elif index - position["entryIndex"] + 1 >= config["maxHoldingBars"]:
                exit_position(float(candle["close"]), "MAX_HOLDING", int(candle["time"]) + HOUR)
            elif index == len(candles) - 1:
                exit_position(float(candle["close"]), "END_OF_DATA", int(candle["time"]) + HOUR)
        equity = cash
        if position is not None:
            side = 1 if position["direction"] == "LONG" else -1
            equity += side * (float(candle["close"]) - position["entryPrice"]) * position["quantity"]
        benchmark = config["initialCapital"] * float(candle["close"]) / benchmark_open
        curve.append({"time": int(candle["time"]) + HOUR, "equity": float(equity), "benchmark": float(benchmark)})
        if position is None and index < len(candles) - 1 and cash > 0:
            feature = features.loc[index]
            probability = probabilities(model, feature[FEATURE_NAMES])
            direction, _ = decide(probability, feature, config)
            if direction != "WAIT":
                pending = (direction, float(feature["atr"]), int(candle["time"]) + HOUR)

    equity_values = np.asarray([point["equity"] for point in curve], dtype=float)
    if not np.isfinite(equity_values).all():
        raise ValueError("Simulation encountered a non-finite equity value")
    peaks = np.maximum.accumulate(equity_values)
    drawdown = np.divide(peaks - equity_values, peaks, out=np.zeros_like(peaks), where=peaks > 0)
    hour_returns = np.divide(np.diff(equity_values), equity_values[:-1], out=np.zeros(len(equity_values) - 1), where=equity_values[:-1] > 0)
    std = float(np.std(hour_returns, ddof=1)) if len(hour_returns) > 1 else 0
    sharpe = float(np.mean(hour_returns) / std * math.sqrt(365 * 24)) if std > 1e-15 else None
    wins = sum(trade["pnl"] > 0 for trade in trades)
    gains = sum(max(trade["pnl"], 0) for trade in trades)
    losses = sum(max(-trade["pnl"], 0) for trade in trades)
    metrics = {"totalReturn": cash / config["initialCapital"] - 1, "maxDrawdown": float(np.max(drawdown)),
               "sharpe": sharpe, "winRate": wins / len(trades) if trades else None,
               "tradeCount": len(trades), "totalFees": total_fees,
               "benchmarkReturn": curve[-1]["benchmark"] / config["initialCapital"] - 1,
               "finalEquity": cash, "profitFactor": gains / losses if losses > 0 else None}
    return {"metrics": metrics, "equityCurve": curve, "trades": trades}


def backtest(raw_config, raw_candles):
    config = normalize_config(raw_config)
    candles = validate_candles(raw_candles)
    features, labels, _, indices = prepared(candles, config)
    train_indices, test_indices = chronological_split(indices, config["horizon"])
    model = fit_model(features, labels, train_indices)
    result = simulate(candles, features, model, int(test_indices[0]), config)
    result.update({"configHash": config_hash(config), "training": training_description(candles, train_indices, test_indices, config),
                   "modelMetrics": evaluate(model, features, labels, train_indices, test_indices),
                   "sampleCount": len(indices), "backtestStart": int(candles.loc[test_indices[0], "time"]),
                   "backtestEnd": int(candles.iloc[-1]["time"]) + HOUR,
                   "fundingIncluded": False, "probabilitiesCalibrated": False,
                   "assumptions": [
                       "仅在按时间顺序留出的样本外窗口交易；训练标签在测试开始前已全部实现，隔离预测周期。",
                       "信号在已收盘K线产生，下一根开盘价加不利滑点成交；模型在测试期间保持不变。",
                       "最多一笔仓位，BTC等效数量；敞口上限为权益，未模拟杠杆、保证金或强平。",
                       "计划风险是仓位预算而非损失硬上限；跳空和滑点可能超出预算，做空极端跳空可能使权益为负。",
                       "开平仓均扣手续费并施加不利滑点；最终一根收盘强制平仓。",
                       "同根止损止盈均触及优先止损；跳空越过止损按更差开盘价平仓。",
                       "K线内止损/止盈的精确时刻未知，交易时间标为该K线收盘时间。",
                       "未计入永续合约历史资金费率；收益为实验性等效敞口结果。",
                       "买入持有基准不计交易费用；夏普使用小时收益按365天年化，未扣无风险收益。",
                   ]})
    return result
