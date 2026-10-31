"""Causal closed-bar research indicators shared by project CTA templates.

Volatility is a decimal annualized standard deviation of log returns. The risk
factor scales position units, not account equity. No exchange or order code lives here.
"""
from datetime import datetime, timezone
import math
import numpy as np
import talib

INTERVAL_SECONDS = {"1m": 60, "15m": 900, "1H": 3600, "4H": 14400}
WARMUP_BARS = 120
DEFAULTS = {
    "fixed_size": 1, "target_volatility": 20, "volatility_window": 20, "max_position": 1,
    "momentum_window": 20, "momentum_threshold": 0, "zscore_window": 20, "entry_z": 2, "exit_z": .5,
    "adx_window": 14, "adx_lower": 20, "adx_upper": 25, "atr_window": 10, "atr_multiplier": 3,
    "squeeze_window": 20, "boll_dev": 2, "kc_multiplier": 1.5,
}
BOUNDS = {
    "fixed_size": (.000001, 100, False), "target_volatility": (0, 200, False),
    "volatility_window": (2, 100, True), "max_position": (.000001, 100, False),
    "momentum_window": (2, 100, True), "momentum_threshold": (0, 20, False),
    "zscore_window": (2, 100, True), "entry_z": (.1, 10, False), "exit_z": (0, 5, False),
    "adx_window": (2, 40, True), "adx_lower": (0, 100, False), "adx_upper": (0, 100, False),
    "atr_window": (2, 100, True), "atr_multiplier": (.1, 10, False),
    "squeeze_window": (2, 50, True), "boll_dev": (.1, 10, False), "kc_multiplier": (.1, 10, False),
}


def normalize_parameters(settings=None):
    if settings is None:
        return dict(DEFAULTS)
    if not isinstance(settings, dict) or set(settings) - set(DEFAULTS):
        raise ValueError("指标参数包含未知字段。")
    result = dict(DEFAULTS)
    for key, value in settings.items():
        low, high, integer = BOUNDS[key]
        if isinstance(value, bool) or not isinstance(value, (int, float)) or not low <= value <= high or not math.isfinite(value):
            raise ValueError(f"指标参数 {key} 无效。")
        if integer and int(value) != value:
            raise ValueError(f"指标参数 {key} 必须为整数。")
        result[key] = int(value) if integer else float(value)
    if result["adx_lower"] >= result["adx_upper"] or result["exit_z"] >= result["entry_z"]:
        raise ValueError("ADX 下阈值须小于上阈值，Z-score 离场阈值须小于入场阈值。")
    return result


def _finite(value):
    return float(value) if value is not None and math.isfinite(value) else None


def adx_regime(values, lower=20, upper=25):
    """Replay hysteresis causally; the ambiguous initial band stays UNKNOWN."""
    regime = "UNKNOWN"
    for value in values:
        if not math.isfinite(value):
            regime = "UNKNOWN"
        elif value >= upper:
            regime = "TREND"
        elif value <= lower:
            regime = "RANGE"
    return regime


def _supertrend(high, low, close, atr, multiplier):
    upper = lower = previous_close = None
    direction = 0
    value = None
    for hi, lo, price, volatility in zip(high, low, close, atr):
        if not math.isfinite(volatility) or volatility <= 1e-12:
            upper = lower = previous_close = None
            direction, value = 0, None
            continue
        midpoint = (hi + lo) / 2
        basic_upper, basic_lower = midpoint + multiplier * volatility, midpoint - multiplier * volatility
        if upper is None:
            upper, lower = basic_upper, basic_lower
            # Standard Supertrend initializes down when ATR first becomes available.
            direction = -1
        else:
            old_upper, old_lower = upper, lower
            upper = basic_upper if basic_upper < old_upper or previous_close > old_upper else old_upper
            lower = basic_lower if basic_lower > old_lower or previous_close < old_lower else old_lower
            if direction < 0 and price > upper:
                direction = 1
            elif direction > 0 and price < lower:
                direction = -1
        previous_close = price
        value = lower if direction > 0 else upper
    return {"value": _finite(value), "direction": "LONG" if direction > 0 else "SHORT" if direction < 0 else "FLAT"}


def _calculate(high, low, close, bar, p, timestamp=None):
    count = len(close)
    ready = count >= WARMUP_BARS
    adx = talib.ADX(high, low, close, timeperiod=p["adx_window"]) if count else np.array([])
    last_adx = _finite(adx[-1]) if count else None
    plus_di = _finite(talib.PLUS_DI(high, low, close, timeperiod=p["adx_window"])[-1]) if count else None
    minus_di = _finite(talib.MINUS_DI(high, low, close, timeperiod=p["adx_window"])[-1]) if count else None
    regime = adx_regime(adx, p["adx_lower"], p["adx_upper"])
    mw = p["momentum_window"]
    momentum = _finite(close[-1] / close[-mw - 1] - 1) if count > mw else None
    zw = p["zscore_window"]
    zscore = None
    if count >= zw:
        sample = close[-zw:]
        deviation = float(np.std(sample, ddof=0))
        if deviation > 1e-12:
            zscore = _finite((close[-1] - np.mean(sample)) / deviation)
    vw = p["volatility_window"]
    annualized = None
    if count > vw:
        returns = np.diff(np.log(close[-vw - 1:]))
        annualized = _finite(np.std(returns, ddof=1) * math.sqrt(365 * 86400 / INTERVAL_SECONDS[bar]))
    valid_volatility = annualized is not None and annualized > 1e-12
    factor = (1 if p["target_volatility"] == 0 else p["target_volatility"] / 100 / annualized) if valid_volatility else 0
    atr = talib.ATR(high, low, close, timeperiod=p["atr_window"]) if count else np.array([])
    supertrend = _supertrend(high, low, close, atr, p["atr_multiplier"])
    sw = p["squeeze_window"]
    squeeze = {"on": None, "release": False, "momentum": None}
    if count >= sw:
        middle = talib.SMA(close, timeperiod=sw)
        deviation = talib.STDDEV(close, timeperiod=sw, nbdev=1)
        upper_bb, lower_bb = middle + p["boll_dev"] * deviation, middle - p["boll_dev"] * deviation
        upper_kc, lower_kc = middle + p["kc_multiplier"] * atr, middle - p["kc_multiplier"] * atr
        valid = np.isfinite(upper_bb) & np.isfinite(upper_kc) & np.isfinite(lower_kc)
        inside = (upper_bb < upper_kc) & (lower_bb > lower_kc)
        if valid[-1]:
            squeeze["on"] = bool(inside[-1])
        if count > 1 and valid[-1] and valid[-2]:
            squeeze["release"] = bool(inside[-2] and not inside[-1])
        # Nested rolling midpoint + linear regression needs 2*sw-1 observations.
        midpoint = (talib.MAX(high, timeperiod=sw) + talib.MIN(low, timeperiod=sw) + 2 * middle) / 4
        oscillator = talib.LINEARREG(close - midpoint, timeperiod=sw)
        squeeze["momentum"] = _finite(oscillator[-1])
    return {"ready": ready, "timestamp": timestamp, "adx": last_adx, "plusDi": plus_di, "minusDi": minus_di, "regime": regime,
            "momentum": momentum, "zscore": zscore, "supertrend": supertrend, "squeeze": squeeze,
            "annualizedVol": annualized, "riskFactor": float(factor) if ready else 0}


def evaluate_indicators(candles, bar, parameters=None):
    """Evaluate a bounded, chronological closed-candle prefix; unconfirmed rows are excluded.

    Dictionary candles follow the existing HTTP schema. vn.py BarData objects are
    accepted internally after runner/live validation. Nothing sends orders.
    """
    if bar not in INTERVAL_SECONDS or not isinstance(candles, (list, tuple)) or len(candles) > 3000:
        raise ValueError("指标只接受支持周期内最多 3000 根 K 线。")
    p = normalize_parameters(parameters)
    high, low, close = [], [], []
    previous = None
    for row in candles:
        if isinstance(row, dict):
            if row.get("confirmed") is not True:
                continue
            stamp = row.get("datetime")
            values = [row.get(key) for key in ("open", "high", "low", "close")]
        else:
            stamp = getattr(row, "datetime", None)
            values = [getattr(row, key, None) for key in ("open_price", "high_price", "low_price", "close_price")]
        if any(isinstance(value, bool) or not isinstance(value, (int, float)) or not 0 < value <= 1e9 or not math.isfinite(value) for value in values):
            raise ValueError("指标 K 线价格无效。")
        try:
            time = datetime.fromisoformat(stamp.replace("Z", "+00:00")) if isinstance(stamp, str) else stamp
            if not isinstance(time, datetime) or time.tzinfo is None:
                raise ValueError()
            time = time.astimezone(timezone.utc)
        except (TypeError, ValueError, AttributeError):
            raise ValueError("指标 K 线时间无效。") from None
        if time.microsecond or int(time.timestamp()) % INTERVAL_SECONDS[bar] or previous is not None and (time - previous).total_seconds() != INTERVAL_SECONDS[bar]:
            raise ValueError("指标 K 线有缺口、重复或周期不一致。")
        opening, hi, lo, closing = values
        if hi < max(opening, closing) or lo > min(opening, closing):
            raise ValueError("指标 K 线价格关系无效。")
        high.append(hi); low.append(lo); close.append(closing); previous = time
    return _calculate(np.array(high, dtype=float), np.array(low, dtype=float), np.array(close, dtype=float),
                      bar, p, previous.isoformat() if previous else None)


def _evaluate_validated_indicators(candles, bar, parameters=None):
    """Internal runner path for BarData already accepted by runner.validate.

    Public research requests and live sessions use evaluate_indicators. The
    historical runner validates every candle before replay, so revalidating the
    entire growing prefix on every callback only repeats that work. Keep the
    same full-prefix indicator calculations and parameter validation here.
    """
    p = normalize_parameters(parameters)
    count = len(candles)
    high = np.fromiter((row.high_price for row in candles), dtype=float, count=count)
    low = np.fromiter((row.low_price for row in candles), dtype=float, count=count)
    close = np.fromiter((row.close_price for row in candles), dtype=float, count=count)
    timestamp = candles[-1].datetime.astimezone(timezone.utc).isoformat() if count else None
    return _calculate(high, low, close, bar, p, timestamp)
