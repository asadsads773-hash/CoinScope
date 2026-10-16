"""Hourly, strictly causal OHLCV features and future labels."""
import math
import time

import numpy as np
import pandas as pd

HOUR = 3600000
LABELS = [0, 1, 2]
CLASS_NAMES = {0: "DOWN", 1: "SIDEWAYS", 2: "UP"}
FEATURE_NAMES = [
    "return1", "return4", "return12", "emaSpread", "rsi", "macdHistRatio",
    "atrRatio", "volatility24", "volumeRatio", "bodyRatio", "upperWickRatio", "lowerWickRatio",
]


def validate_candles(raw, now_ms=None):
    if not isinstance(raw, list) or not 600 <= len(raw) <= 10000:
        raise ValueError("600 to 10000 closed hourly candles are required")
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    keys = {"time", "open", "high", "low", "close", "volume", "quoteVolume"}
    values = []
    previous = None
    for candle in raw:
        if not isinstance(candle, dict) or set(candle) != keys:
            raise ValueError("Each candle must contain time, OHLC, volume and quoteVolume")
        timestamp = candle["time"]
        if type(timestamp) is not int or timestamp <= 0 or timestamp % HOUR or timestamp + HOUR > now_ms:
            raise ValueError("Candle time must be an aligned, confirmed closed UTC hour")
        if previous is not None and timestamp != previous + HOUR:
            raise ValueError("Candles must be ascending, unique and continuous; sync missing hours")
        row = {"time": timestamp}
        for key in keys - {"time"}:
            number = candle[key]
            if type(number) not in (int, float) or not math.isfinite(number) or not 0 <= number <= 1e18:
                raise ValueError("Candle numbers must be finite and nonnegative")
            row[key] = float(number)
        if any(row[key] <= 0 for key in ("open", "high", "low", "close")):
            raise ValueError("Candle prices must be positive")
        if row["low"] > min(row["open"], row["close"]) or row["high"] < max(row["open"], row["close"]) or row["low"] > row["high"]:
            raise ValueError("Candle high and low must enclose open and close")
        previous = timestamp
        values.append(row)
    return pd.DataFrame(values)


def feature_frame(candles, config):
    close = candles["close"]
    result = pd.DataFrame(index=candles.index)
    for period in (1, 4, 12):
        result[f"return{period}"] = close.pct_change(periods=period, fill_method=None)
    result["emaFast"] = close.ewm(span=config["emaFast"], adjust=False, min_periods=config["emaFast"]).mean()
    result["emaSlow"] = close.ewm(span=config["emaSlow"], adjust=False, min_periods=config["emaSlow"]).mean()
    result["emaSpread"] = (result["emaFast"] - result["emaSlow"]) / close
    difference = close.diff()
    gains = difference.clip(lower=0).ewm(alpha=1 / config["rsiPeriod"], adjust=False, min_periods=config["rsiPeriod"]).mean()
    losses = (-difference.clip(upper=0)).ewm(alpha=1 / config["rsiPeriod"], adjust=False, min_periods=config["rsiPeriod"]).mean()
    result["rsi"] = 100 - 100 / (1 + gains / losses.replace(0, np.nan))
    result.loc[(losses == 0) & (gains > 0), "rsi"] = 100
    result.loc[(losses == 0) & (gains == 0), "rsi"] = 50
    macd = close.ewm(span=12, adjust=False, min_periods=12).mean() - close.ewm(span=26, adjust=False, min_periods=26).mean()
    result["macdHistRatio"] = (macd - macd.ewm(span=9, adjust=False, min_periods=9).mean()) / close
    true_range = pd.concat([
        candles["high"] - candles["low"],
        (candles["high"] - close.shift(1)).abs(),
        (candles["low"] - close.shift(1)).abs(),
    ], axis=1).max(axis=1)
    result["atr"] = true_range.ewm(alpha=1 / 14, adjust=False, min_periods=14).mean()
    result["atrRatio"] = result["atr"] / close
    result["volatility24"] = close.pct_change(fill_method=None).rolling(24, min_periods=24).std(ddof=0)
    # Shift excludes the current candle from its own volume reference.
    reference_volume = candles["volume"].shift(1).rolling(24, min_periods=24).mean()
    result["volumeRatio"] = candles["volume"] / reference_volume.replace(0, np.nan)
    result.loc[reference_volume == 0, "volumeRatio"] = 0
    candle_range = (candles["high"] - candles["low"]).replace(0, np.nan)
    result["bodyRatio"] = (close - candles["open"]).abs() / candle_range
    result["upperWickRatio"] = (candles["high"] - candles[["open", "close"]].max(axis=1)) / candle_range
    result["lowerWickRatio"] = (candles[["open", "close"]].min(axis=1) - candles["low"]) / candle_range
    result.loc[candle_range.isna(), ["bodyRatio", "upperWickRatio", "lowerWickRatio"]] = 0
    result["close"] = close
    return result


def future_labels(candles, config):
    future_return = candles["close"].shift(-config["horizon"]) / candles["close"] - 1
    labels = pd.Series(np.nan, index=candles.index, dtype=float)
    known = future_return.notna()
    labels.loc[known] = 1
    labels.loc[future_return > config["moveThreshold"]] = 2
    labels.loc[future_return < -config["moveThreshold"]] = 0
    return labels, future_return


def prepared(candles, config):
    features = feature_frame(candles, config)
    labels, returns = future_labels(candles, config)
    mask = np.isfinite(features[FEATURE_NAMES]).all(axis=1) & labels.notna()
    indices = features.index[mask].to_numpy()
    if len(indices) < 300:
        raise ValueError("Insufficient complete feature and label samples")
    return features, labels, returns, indices


def chronological_split(indices, horizon):
    boundary = int(len(indices) * .8)
    train_indices = indices[:boundary - horizon]
    test_indices = indices[boundary:]
    if len(train_indices) < 200 or len(test_indices) < 60:
        raise ValueError("Insufficient chronological train/test samples")
    if train_indices[-1] + horizon >= test_indices[0]:
        raise ValueError("Training labels overlap the test window")
    return train_indices, test_indices
