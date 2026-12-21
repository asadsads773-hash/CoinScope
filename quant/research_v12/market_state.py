"""Derived four-market state summary layered over the shared run_research output.

The numerical indicators themselves are never recomputed here. This module only
normalises the state name, binds the indicator evidence and records how many
closed observations actually took part. A missing or ambiguous regime is kept
as ``unknown`` and is never presented as a trend.
"""
from __future__ import annotations

import math
from datetime import datetime, timedelta
from typing import Any

from indicators import DEFAULTS, WARMUP_BARS

from . import MARKET_STATE_VERSION
from .schemas import BAR_SECONDS, REQUIRED_CANDLES, MarketStateRequest

MARKETS = {
    "BTC-USDT-SWAP": "BTC",
    "XAU-USDT-SWAP": "XAU",
    "QQQ-USDT-SWAP": "QQQ",
    "SPY-USDT-SWAP": "SPY",
}

# Only BTC keeps the existing ETH pairing model. The other three markets never
# inherit that condition.
PAIRS = {
    "BTC-USDT-SWAP": "ETH-USDT-SWAP",
}

STATE_MAP = {
    "trend": "trend",
    "range": "range",
    "transition": "unknown",
    "unavailable": "unknown",
}
QUALITY_KEYS = ("candles", "pairedCandles", "orderFlow", "funding")
RESEARCH_IDS = {"orderFlow": "order-flow", "funding": "funding", "pairedCandles": "stat-arb"}


def _finite(value: Any) -> float | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    number = float(value)
    return number if math.isfinite(number) else None


def _signal(result: dict[str, Any], identifier: str) -> dict[str, Any]:
    for item in result.get("signals") or []:
        if isinstance(item, dict) and item.get("id") == identifier:
            return item
    return {}


def _research(result: dict[str, Any], identifier: str) -> dict[str, Any]:
    for item in result.get("research") or []:
        if isinstance(item, dict) and item.get("id") == identifier:
            return item
    return {}


def _research_outcome(item: dict[str, Any]) -> str | None:
    signal = item.get("signal")
    ready = item.get("dataReady")
    if signal == "unsupported":
        return "unsupported"
    if ready is False or signal == "unavailable":
        return "unavailable"
    if ready is True and signal in ("long", "short", "flat"):
        return "ready"
    return None


def _check_status(checks: list[dict[str, Any]], key: str) -> str | None:
    statuses = [check["status"] for check in checks if check["key"] == key]
    if not statuses:
        return None
    if len(set(statuses)) == 1:
        return statuses[0]
    return "conflict"


def _input_presence(request: MarketStateRequest) -> str:
    return "ready" if request.candles and request.candles[-1].confirmed else "unavailable"


def _compute_quality(
    request: MarketStateRequest,
    result: dict[str, Any],
    checks: list[dict[str, Any]],
    observed_at: datetime,
) -> tuple[dict[str, str], dict[str, Any]]:
    raw = {
        "candles": _input_presence(request),
        "pairedCandles": "ready" if request.pairedCandles else "unavailable",
        "orderFlow": "ready" if request.orderFlow is not None else "unavailable",
        "funding": "ready" if request.funding is not None else "unavailable",
    }
    source = {key: _check_status(checks, key) for key in QUALITY_KEYS}
    adx_ready = _signal(result, "adx-regime").get("dataReady")
    research_items = {
        key: _research(result, RESEARCH_IDS[key])
        for key in ("pairedCandles", "orderFlow", "funding")
    }
    actual_signals = {key: item.get("signal") for key, item in research_items.items()}
    actual_outcomes = {key: _research_outcome(item) for key, item in research_items.items()}
    actual = {
        "candles": "ready" if adx_ready is True else "unavailable" if adx_ready is False else None,
        **actual_outcomes,
    }
    capability = {
        "candles": bool(request.candles),
        "pairedCandles": request.instId == "BTC-USDT-SWAP" and request.pairedInstId is not None,
        "orderFlow": request.orderFlow is not None,
        "funding": request.funding is not None,
    }
    freshness: dict[str, str | None] = dict.fromkeys(QUALITY_KEYS)
    for key in QUALITY_KEYS:
        if actual[key] == "unsupported":
            capability[key] = False
        if not capability[key]:
            continue
        if key == "orderFlow" and request.orderFlow is not None:
            end = request.orderFlow.windowEnd
            delta = (observed_at - end).total_seconds()
            if delta < -5 or delta > 600:
                freshness[key] = "stale"
        elif key == "funding" and request.funding is not None:
            at = request.funding.datetime
            delta = (observed_at - at).total_seconds()
            if request.funding.stale or delta < -5 or delta > 120:
                freshness[key] = "stale"

    quality: dict[str, str] = {}
    for key in QUALITY_KEYS:
        if key == "candles":
            if raw[key] != "ready":
                quality[key] = "unavailable"
            elif actual[key] in ("ready", "unavailable"):
                quality[key] = actual[key]
            else:
                quality[key] = "unknown"
            continue
        if not capability[key]:
            quality[key] = "unsupported" if actual[key] == "unsupported" else "unavailable"
            continue
        outcome = actual[key]
        quality[key] = outcome if outcome in ("ready", "unavailable") else "unknown"
        if freshness[key] == "stale":
            quality[key] = "stale"
    provenance = {
        "sourceChecks": source,
        "inputPresence": raw,
        "actualSignals": actual_signals,
        "actualOutcomes": {key: actual.get(key) for key in RESEARCH_IDS},
        "freshness": freshness,
    }
    return quality, provenance


def derive_market_state(request: MarketStateRequest, result: dict[str, Any]) -> dict[str, Any]:
    """Return the persisted state summary for one validated market snapshot."""
    regime = result.get("regime") if isinstance(result.get("regime"), dict) else {}
    raw_state = regime.get("state") if isinstance(regime.get("state"), str) else None
    state = STATE_MAP.get(raw_state or "", "unknown")
    risk = result.get("risk") if isinstance(result.get("risk"), dict) else {}
    momentum = _signal(result, "tsmom")
    reversion = _signal(result, "zscore-reversion")
    supertrend = _signal(result, "supertrend")
    squeeze = _signal(result, "squeeze")
    evidence = {
        "rawRegime": raw_state,
        "adx": _finite(regime.get("adx")),
        "plusDi": _finite(regime.get("plusDi")),
        "minusDi": _finite(regime.get("minusDi")),
        "adxWindow": DEFAULTS["adx_window"],
        "adxLower": DEFAULTS["adx_lower"],
        "adxUpper": DEFAULTS["adx_upper"],
        "selectedStrategy": regime.get("selectedStrategy") if isinstance(regime.get("selectedStrategy"), str) else None,
        "momentum": _finite(momentum.get("value")),
        "zscore": _finite(reversion.get("value")),
        "supertrend": supertrend.get("signal") if isinstance(supertrend.get("signal"), str) else None,
        "squeeze": squeeze.get("signal") if isinstance(squeeze.get("signal"), str) else None,
        "annualizedVolatility": _finite(risk.get("annualizedVolatility")),
        "targetVolatility": _finite(risk.get("targetVolatility")),
        "positionFactor": _finite(risk.get("positionFactor")),
    }
    checks = [check.model_dump() for check in request.dataChecks]
    quality, provenance = _compute_quality(request, result, checks, request.observedAt)
    effective_samples = {
        "closedCandles": len(request.candles),
        "requiredCandles": REQUIRED_CANDLES,
        "warmupCandles": WARMUP_BARS,
        "pairedCandles": len(request.pairedCandles),
        "pairing": "btc-eth" if request.pairedInstId else "unsupported",
    }
    quality = {
        **quality,
        "checks": checks,
        "source": "derived",
        "provenance": provenance,
    }
    cutoff = request.candles[-1].datetime + timedelta(seconds=BAR_SECONDS[request.bar])
    return {
        "market": request.instId,
        "code": MARKETS.get(request.instId),
        "timeframe": request.bar,
        "version": MARKET_STATE_VERSION,
        "cutoff": cutoff.isoformat(),
        "observedAt": result.get("observedAt"),
        "dataRange": {
            "start": request.candles[0].datetime.isoformat(),
            "end": request.candles[-1].datetime.isoformat(),
        },
        "state": state,
        "stateSource": raw_state or "missing",
        "unknown": state == "unknown",
        "evidence": evidence,
        "effectiveSamples": effective_samples,
        "dataQuality": quality,
    }


__all__ = ["MARKETS", "PAIRS", "STATE_MAP", "derive_market_state"]
