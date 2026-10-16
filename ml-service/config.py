"""Explicit, versionable rules; never evaluate client code."""
import hashlib
import json
import math

DEFAULTS = {
    "horizon": 4, "moveThreshold": .005, "emaFast": 20, "emaSlow": 60,
    "rsiPeriod": 14, "rsiLongMin": 45, "rsiLongMax": 72,
    "rsiShortMin": 28, "rsiShortMax": 55, "minProbability": .62,
    "minProbabilityGap": .18, "useTrendFilter": True,
    "useRsiFilter": True, "useVolumeFilter": True, "minVolumeRatio": 1.1,
    "maxAtrRatio": .025, "riskFraction": .005, "stopAtr": 1.5,
    "rewardRisk": 2, "maxHoldingBars": 8, "initialCapital": 10000,
    "feeRate": .0005, "slippageRate": .0002, "allowShort": True,
}
INTEGER_BOUNDS = {
    "horizon": (1, 24), "emaFast": (2, 120), "emaSlow": (3, 240),
    "rsiPeriod": (2, 100), "maxHoldingBars": (1, 120),
}
NUMBER_BOUNDS = {
    "moveThreshold": (.0001, .1), "rsiLongMin": (0, 100),
    "rsiLongMax": (0, 100), "rsiShortMin": (0, 100),
    "rsiShortMax": (0, 100), "minProbability": (.34, .99),
    "minProbabilityGap": (0, .9), "minVolumeRatio": (0, 10),
    "maxAtrRatio": (.0001, .2), "riskFraction": (.0001, .05),
    "stopAtr": (.1, 10), "rewardRisk": (.1, 10),
    "initialCapital": (100, 100000000), "feeRate": (0, .01),
    "slippageRate": (0, .02),
}
BOOLEAN_KEYS = {key for key, value in DEFAULTS.items() if isinstance(value, bool)}


def normalize_config(raw):
    if not isinstance(raw, dict):
        raise ValueError("config must be an object")
    if set(raw) - set(DEFAULTS):
        raise ValueError("config contains unknown parameters")
    config = DEFAULTS | raw
    for key in BOOLEAN_KEYS:
        if type(config[key]) is not bool:
            raise ValueError(f"{key} must be boolean")
    for key, (lower, upper) in INTEGER_BOUNDS.items():
        value = config[key]
        if type(value) is not int or not lower <= value <= upper:
            raise ValueError(f"{key} must be an integer between {lower} and {upper}")
    for key, (lower, upper) in NUMBER_BOUNDS.items():
        value = config[key]
        if type(value) not in (int, float) or not math.isfinite(value) or not lower <= value <= upper:
            raise ValueError(f"{key} must be finite and between {lower} and {upper}")
        config[key] = float(value)
    if config["emaFast"] >= config["emaSlow"]:
        raise ValueError("emaFast must be smaller than emaSlow")
    if config["rsiLongMin"] > config["rsiLongMax"] or config["rsiShortMin"] > config["rsiShortMax"]:
        raise ValueError("RSI minimum must not exceed maximum")
    return config


def config_hash(config):
    normalized = normalize_config(config)
    return hashlib.sha256(json.dumps(normalized, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()).hexdigest()
