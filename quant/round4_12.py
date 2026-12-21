"""V12 Q35-Q46 offline runner, report builder, and immutable archive publisher.

All inputs are local cached files or deterministic in-memory fixtures. This
module never contacts an exchange, account service, database, model provider,
or production API.
"""
from __future__ import annotations

import argparse
from collections import Counter
import copy
import dataclasses
import datetime as dt
from enum import Enum
import json
import math
from pathlib import Path
import statistics

try:
    from round1_12 import digest, encode, save
    from round2_data12 import PATH as ROUND2_PATH, load_frames
    from round3_model12 import COST_POLICY, FACTOR_SPECS
    import round4_ledger12 as ledger
    import round4_model12 as model
except ImportError:
    from .round1_12 import digest, encode, save
    from .round2_data12 import PATH as ROUND2_PATH, load_frames
    from .round3_model12 import COST_POLICY, FACTOR_SPECS
    from . import round4_ledger12 as ledger
    from . import round4_model12 as model


ROOT = Path(__file__).resolve().parents[1]
DEFAULT = ROOT / "output" / "v12-local"
SCHEMA_VERSION = "V12.4-round4-2"
VERSION = model.ROUND4_VERSION
PERMISSIONS = dict(model.PERMISSIONS)
ROUND4_SOURCE_FILES = (
    "round4_12.py",
    "round4_model12.py",
    "round4_ledger12.py",
)
DEPENDENCY_FILES = (
    "round3_model12.py",
    "round2_data12.py",
    "round2_signals12.py",
    "round1_12.py",
    "round1_data12.py",
    "round1_replay12.py",
    "round1_stats12.py",
    "unified12.py",
    "research_forward10.py",
    "research_markets10.py",
    "evidence12.py",
)
CODE_FILES = ROUND4_SOURCE_FILES + DEPENDENCY_FILES
LEDGER_FIXTURE_AT = "2026-12-17T00:00:00Z"
LEDGER_WINDOW_START = "2026-12-17T00:00:00Z"
LEDGER_WINDOW_END = "2026-12-17T01:00:00Z"
Q45_ACCOUNT_ID = "offline-q45-sim"


def _require(condition, message):
    if not condition:
        raise ValueError(message)


def _camel_key(name):
    head, *tail = name.split("_")
    return head + "".join(part[:1].upper() + part[1:] for part in tail)


def _jsonable(value):
    if dataclasses.is_dataclass(value) and not isinstance(value, type):
        return {
            _camel_key(field.name): _jsonable(getattr(value, field.name))
            for field in dataclasses.fields(value)
        }
    if isinstance(value, Enum):
        return value.value
    if isinstance(value, dict):
        result = {}
        for key, item in value.items():
            if not isinstance(key, str):
                raise ValueError("report dictionaries require string keys")
            result[key] = _jsonable(item)
        return result
    if isinstance(value, (list, tuple)):
        return [_jsonable(item) for item in value]
    if isinstance(value, float):
        if not math.isfinite(value):
            raise ValueError("report contains a non-finite number")
        return 0.0 if value == 0.0 else value
    return value


def _iso_ms(value):
    moment = dt.datetime.fromtimestamp(float(value) / 1000.0, tz=dt.timezone.utc)
    return moment.isoformat(timespec="seconds").replace("+00:00", "Z")


def code_hashes():
    hashes = {}
    for name in CODE_FILES:
        path = Path(__file__).with_name(name)
        _require(path.is_file(), f"missing source dependency: {name}")
        hashes[name] = digest(path.read_bytes())
    _require(
        set(ROUND4_SOURCE_FILES).issubset(hashes),
        "round-four source hashes are incomplete",
    )
    return hashes


def _data_view(frames, audit, frames_file_sha256, round_three, round_three_file_sha256):
    assets = {}
    for symbol, asset in audit["assets"].items():
        assets[symbol] = {
            key: _jsonable(asset[key])
            for key in (
                "instrument",
                "state",
                "unit",
                "lot",
                "minimum",
                "tick",
                "minNotional",
                "quoteAt",
                "spreadBps",
                "zeroVolume15m",
                "medianQuote15m",
                "weekendMedian15m",
                "funding",
                "eligible",
                "permission",
            )
            if key in asset
        }
        assets[symbol]["contractMetadataSnapshot"] = _jsonable(
            {
                "ctVal": asset["unit"],
                "lotSz": asset["lot"],
                "minSz": asset["minimum"],
                "tickSz": asset["tick"],
            }
        )
    return {
        "source": "output/v12-local/round2/frames.json",
        "framesFileSha256": frames_file_sha256,
        "framesSha256": audit["sha256"],
        "baseSha256": audit["baseSha256"],
        "verifiedFrames": True,
        "periods": {
            period: {
                "start": item["start"],
                "end": item["end"],
                "startUtc": _iso_ms(item["start"]),
                "endUtc": _iso_ms(item["end"]),
                "count": item["count"],
                "sha256": item["sha256"],
            }
            for period, item in audit["periods"].items()
        },
        "assets": assets,
        "roundThree": {
            "source": "output/v12-local/round-three.json",
            "fileSha256": round_three_file_sha256,
            "fingerprint": round_three["fingerprint"],
            "schemaVersion": round_three["schemaVersion"],
            "framesSha256": round_three["data"]["framesSha256"],
            "sourceFramesFileSha256": round_three["data"]["framesFileSha256"],
        },
        "accountBoundary": {
            "accountPositionsVerified": False,
            "accountBalancesVerified": False,
            "exchangeLeverageVerified": False,
            "exchangeOrdersVerified": False,
            "accountTradingNet": None,
            "availableBalance": None,
            "marginUsed": None,
        },
        "limitations": audit["limitations"],
    }


def _load_round_three(path, frames_file_sha256, audit):
    path = Path(path)
    _require(path.is_file(), "round-three report is missing")
    raw = path.read_bytes()
    file_sha256 = digest(raw)
    try:
        report = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as exc:
        raise ValueError("round-three report is not valid JSON") from exc
    _require(report.get("mode") == "offline", "round-three mode is not offline")
    _require(report.get("permissions") == PERMISSIONS, "round-three permissions mismatch")
    _require(report.get("promotion") is False, "round-three promotion must be false")
    _require(
        report.get("summary", {}).get("promotion") is False,
        "round-three summary promotion must be false",
    )
    report_data = report.get("data", {})
    _require(
        report_data.get("framesSha256") == audit["sha256"],
        "round-three frames digest mismatch",
    )
    _require(
        report_data.get("framesFileSha256") == frames_file_sha256,
        "round-three frames file digest mismatch",
    )
    report_id = report.get("id")
    _require(isinstance(report_id, str) and len(report_id) == 64, "round-three id invalid")
    _require(report.get("fingerprint") == report_id, "round-three fingerprint mismatch")
    manifest_rel = report.get("manifest")
    _require(isinstance(manifest_rel, str), "round-three manifest reference missing")
    manifest_path = path.parent / manifest_rel
    _require(
        manifest_path.resolve().is_relative_to(path.parent.resolve()),
        "round-three manifest escapes report directory",
    )
    _require(manifest_path.is_file(), "round-three manifest is missing")
    try:
        manifest = json.loads(manifest_path.read_bytes())
    except ValueError as exc:
        raise ValueError("round-three manifest is not valid JSON") from exc
    _require(manifest.get("immutable") is True, "round-three archive is not immutable")
    _require(manifest.get("id") == report_id, "round-three manifest id mismatch")
    _require(manifest.get("fingerprint") == report_id, "round-three manifest fingerprint mismatch")
    _require(
        manifest.get("permissions") == PERMISSIONS,
        "round-three manifest permissions mismatch",
    )
    _require(
        manifest.get("promotion") is False,
        "round-three manifest promotion must be false",
    )
    manifest_input = manifest.get("input", {})
    _require(
        manifest_input.get("fileSha256") == frames_file_sha256,
        "round-three manifest frames file digest mismatch",
    )
    _require(
        manifest_input.get("sha256") == audit["sha256"],
        "round-three manifest frames digest mismatch",
    )
    _require(
        manifest_input.get("baseSha256") == audit["baseSha256"],
        "round-three manifest base digest mismatch",
    )
    _require(
        manifest.get("hashes", {}).get("report.json") == file_sha256,
        "round-three archived report digest mismatch",
    )
    archived_report = manifest_path.with_name("report.json")
    _require(archived_report.is_file(), "round-three archived report is missing")
    _require(
        digest(archived_report.read_bytes()) == file_sha256,
        "round-three archived report bytes mismatch",
    )
    return report, file_sha256


def experiment_identity(
    audit,
    frames_file_sha256,
    round_three,
    round_three_file_sha256,
):
    return _jsonable(
        {
            "schemaVersion": SCHEMA_VERSION,
            "version": VERSION,
            "round": 4,
            "mode": "offline",
            "permissions": PERMISSIONS,
            "capitalUsdt": float(model.INITIAL_CAPITAL_USDT),
            "input": {
                "source": "output/v12-local/round2/frames.json",
                "fileSha256": frames_file_sha256,
                "framesSha256": audit["sha256"],
                "baseSha256": audit["baseSha256"],
                "periods": {
                    period: {
                        "count": item["count"],
                        "sha256": item["sha256"],
                    }
                    for period, item in audit["periods"].items()
                },
                "roundThree": {
                    "source": "output/v12-local/round-three.json",
                    "fileSha256": round_three_file_sha256,
                    "fingerprint": round_three["fingerprint"],
                    "framesSha256": round_three["data"]["framesSha256"],
                },
            },
            "round4Sources": {
                name: digest(Path(__file__).with_name(name).read_bytes())
                for name in ROUND4_SOURCE_FILES
            },
            "code": code_hashes(),
            "policies": {
                "cost": COST_POLICY,
                "riskBudgetFractions": list(model.RISK_BUDGET_FRACTIONS),
                "riskBudgetUsdtOn200": list(model.RISK_BUDGET_USDT_ON_200),
                "portfolioLimits": model.DEFAULT_PORTFOLIO_LIMITS,
                "ledgerSchemaVersion": ledger.LEDGER_SCHEMA_VERSION,
                "q45FixtureSchemaVersion": ledger.Q45_FIXTURE_SCHEMA_VERSION,
                "q45AccountId": Q45_ACCOUNT_ID,
                "q45WindowStart": LEDGER_WINDOW_START,
                "q45WindowEnd": LEDGER_WINDOW_END,
            },
        }
    )


def _sizing_products(round_three, frames, audit):
    q23 = round_three.get("q23Sizing", {})
    raw_products = q23.get("products", [])
    products = {item.get("symbol"): item for item in raw_products}
    _require(set(products) == set(audit["assets"]), "q23 sizing product set mismatch")
    leverage_check = round_three.get("q24Portfolio", {}).get("allocationResult", {}).get(
        "leverageCheck", {}
    )
    expected_by_symbol = leverage_check.get("byProduct", {})
    for symbol, product in products.items():
        bars = frames["4H"]["assets"][symbol]["bars"]
        _require(bool(bars), f"{symbol} cached 4H bars missing")
        _require(
            math.isclose(product["priceAtEnd"], bars[-1][4], rel_tol=1e-9, abs_tol=1e-8),
            f"{symbol} q23 price does not match cached frames",
        )
        _require(
            math.isclose(product["contractUnit"], audit["assets"][symbol]["unit"]),
            f"{symbol} contract unit mismatch",
        )
        _require(
            math.isclose(product["lot"], audit["assets"][symbol]["lot"]),
            f"{symbol} lot mismatch",
        )
        _require(
            math.isclose(product["minimum"], audit["assets"][symbol]["minimum"]),
            f"{symbol} minimum mismatch",
        )
    return products, expected_by_symbol


def _atr_at(bars, index, window=14):
    _require(index >= 1, "ATR requires prior bar")
    start = max(1, index - window + 1)
    ranges = []
    for position in range(start, index + 1):
        previous_close = float(bars[position - 1][4])
        open_price, high, low, close = (float(value) for value in bars[position][1:5])
        ranges.append(
            max(
                high - low,
                abs(high - previous_close),
                abs(low - previous_close),
            )
        )
    return max(1e-12, math.fsum(ranges) / len(ranges))


def _funding_cost_rate(funding_rows, start_time, end_time, side):
    total = math.fsum(
        float(rate)
        for timestamp, rate in funding_rows
        if start_time <= int(timestamp) < end_time
    )
    return float(side) * total


def _cached_signal_bundle(frames, sizing_by_symbol):
    signals = []
    entry_times = []
    step = frames["4H"]["assets"]["BTC"]["bars"][1][0] - frames["4H"]["assets"]["BTC"]["bars"][0][0]
    for symbol in sorted(frames["4H"]["assets"]):
        asset = frames["4H"]["assets"][symbol]
        bars = asset["bars"]
        funding = asset.get("funding", [])
        product = sizing_by_symbol[symbol]
        for index in range(24, len(bars) - 4, 12):
            history = [float(row[4]) for row in bars[index - 19 : index]]
            _require(len(history) == 19, f"{symbol} insufficient lookback at {index}")
            current_close = float(bars[index][4])
            side = 1 if current_close >= statistics.fmean(history) else -1
            entry_row = bars[index + 1]
            exit_row = bars[index + 4]
            entry_price = float(entry_row[1])
            exit_price = float(exit_row[4])
            atr = _atr_at(bars, index)
            stop_rate = max(1.5 * atr / entry_price, 0.0025)
            funding_cost_rate = _funding_cost_rate(
                funding,
                int(entry_row[0]),
                int(exit_row[0]) + step,
                side,
            )
            signal_id = f"cached4h:{symbol}:{side}:{int(entry_row[0])}"
            signals.append(
                model.RiskBudgetSignal(
                    signal_id=signal_id,
                    side=side,
                    entry_price=entry_price,
                    exit_price=exit_price,
                    stop_rate=stop_rate,
                    round_trip_cost_rate=float(product["roundTripCostRate"]),
                    contract_unit=float(product["contractUnit"]),
                    lot=float(product["lot"]),
                    minimum=float(product["minimum"]),
                    funding_cost_rate=funding_cost_rate,
                )
            )
            entry_times.append(int(entry_row[0]))
    order = sorted(range(len(signals)), key=lambda item: (entry_times[item], signals[item].signal_id))
    ordered_signals = tuple(signals[index] for index in order)
    ordered_times = tuple(entry_times[index] for index in order)
    _require(bool(ordered_signals), "cached frames produced no research signals")
    return {
        "signals": ordered_signals,
        "entryTimes": ordered_times,
        "stepMs": step,
        "source": "cached 4H bars, funding, and contract metadata",
    }


def _q35_leverage(audit, expected_by_symbol):
    checks_by_symbol = {}
    instruments_by_symbol = {}
    for symbol in sorted(audit["assets"]):
        expected = float(expected_by_symbol.get(symbol, 1.0))
        instrument = audit["assets"][symbol]["instrument"]
        instruments_by_symbol[symbol] = instrument
        checks_by_symbol[symbol] = tuple(
            model.LeverageCheck(
                symbol=instrument,
                checkpoint=checkpoint,
                expected_leverage=expected,
                observed_leverage=None,
                risk_action=model.LeverageRiskAction.OPEN,
                exchange_query_ok=False,
            )
            for checkpoint in model.LEVERAGE_CHECKPOINTS
        )
    all_checks = tuple(
        check
        for symbol in sorted(checks_by_symbol)
        for check in checks_by_symbol[symbol]
    )
    required_symbols = tuple(
        instruments_by_symbol[symbol]
        for symbol in sorted(instruments_by_symbol)
    )
    cross_symbol_cycle = model.evaluate_leverage_cycle(
        all_checks,
        required_symbols=required_symbols,
    )
    by_instrument = {
        item.symbol: item for item in cross_symbol_cycle.symbol_decisions
    }
    cycles = {}
    for symbol in sorted(audit["assets"]):
        instrument = instruments_by_symbol[symbol]
        symbol_decision = by_instrument[instrument]
        decision_view = _jsonable(symbol_decision)
        decision_view["allowReduce"] = cross_symbol_cycle.allow_reduce
        decision_view["allowClose"] = cross_symbol_cycle.allow_close
        cycles[symbol] = {
            "instrument": instrument,
            "expectedOfflineLeverage": float(expected_by_symbol.get(symbol, 1.0)),
            "exchangeObservedLeverage": None,
            "exchangeQueryAvailable": False,
            "decision": decision_view,
        }

    fixtures = {}
    fixture_checks = {
        "matchingObservation": model.LeverageCheck(
            symbol="BTC",
            checkpoint=model.LeverageCheckpoint.PRE_ENTRY,
            expected_leverage=1.0,
            observed_leverage=1.0,
            risk_action=model.LeverageRiskAction.OPEN,
            exchange_query_ok=True,
        ),
        "mismatchBlocksNewRisk": model.LeverageCheck(
            symbol="BTC",
            checkpoint=model.LeverageCheckpoint.PRE_ENTRY,
            expected_leverage=1.0,
            observed_leverage=2.0,
            risk_action=model.LeverageRiskAction.OPEN,
            exchange_query_ok=True,
        ),
        "mismatchStillAllowsReduce": model.LeverageCheck(
            symbol="BTC",
            checkpoint=model.LeverageCheckpoint.CONFIG_CHANGE,
            expected_leverage=1.0,
            observed_leverage=2.0,
            risk_action=model.LeverageRiskAction.REDUCE,
            exchange_query_ok=True,
        ),
        "queryUnavailableFailsClosed": model.LeverageCheck(
            symbol="BTC",
            checkpoint=model.LeverageCheckpoint.RECOVERY,
            expected_leverage=1.0,
            observed_leverage=None,
            risk_action=model.LeverageRiskAction.OPEN,
            exchange_query_ok=False,
        ),
        "strategyChangeForbidden": model.LeverageCheck(
            symbol="BTC",
            checkpoint=model.LeverageCheckpoint.NEW_INSTANCE,
            expected_leverage=1.0,
            observed_leverage=1.0,
            risk_action=model.LeverageRiskAction.NEW_INSTANCE,
            exchange_query_ok=True,
            strategy_requested_leverage=2.0,
        ),
    }
    for name, check in fixture_checks.items():
        fixtures[name] = _jsonable(model.evaluate_leverage_checkpoint(check))

    empty_ledger = ledger.ExecutionLedger(
        account_id="offline-ledger-boundary",
        position_mode="hedge",
    )
    return {
        "status": "blocked_pending_exchange_verification",
        "requiredCheckpoints": list(model.LEVERAGE_CHECKPOINTS),
        "requiredSymbols": list(cross_symbol_cycle.required_symbols),
        "checkpointCountPerSymbol": len(model.LEVERAGE_CHECKPOINTS),
        "crossSymbolCycle": _jsonable(cross_symbol_cycle),
        "crossSymbolAllowsNewRisk": cross_symbol_cycle.allow_new_risk,
        "missingCheckpoints": list(cross_symbol_cycle.missing_checkpoints),
        "missingBySymbol": _jsonable(cross_symbol_cycle.missing_by_symbol),
        "mixedCheckpoints": list(cross_symbol_cycle.mixed_checkpoints),
        "allCachedCyclesBlockNewRisk": all(
            not item["decision"]["allowNewRisk"] for item in cycles.values()
        ),
        "reduceAndCloseAlwaysAllowed": all(
            item["decision"]["allowReduce"] and item["decision"]["allowClose"]
            for item in cycles.values()
        ),
        "cachedCycles": cycles,
        "offlineFixtureChecks": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "cases": fixtures,
        },
        "executionLedgerBoundary": {
            "provenance": "in_memory_software_boundary_fixture",
            "schemaVersion": ledger.LEDGER_SCHEMA_VERSION,
            "newRiskAllowed": empty_ledger.new_risk_allowed(),
            "riskBlockers": empty_ledger.risk_blockers(),
            "availableMargin": empty_ledger.available_margin(),
            "positions": empty_ledger.positions(),
            "stateDigest": empty_ledger.export_state()["stateDigest"],
        },
        "provenance": {
            "type": "cached_frames_plus_missing_exchange_observation",
            "offline": True,
            "exchangeQueryPerformed": False,
        },
    }


def _candidate_index(round_three):
    candidates = round_three.get("q25Opportunity", {}).get("candidates", [])
    _require(bool(candidates), "round-three candidates are missing")
    return {(item["symbol"], item["side"]): item for item in candidates}


def _offline_exchange_snapshot(
    account_id,
    position_mode,
    symbol,
    leverage,
    revision,
    *,
    source_timestamp=LEDGER_FIXTURE_AT,
    positions=(),
    equity=200.0,
):
    return {
        "accountId": account_id,
        "positionMode": position_mode,
        "ledgerRevision": revision,
        "sourceTimestamp": source_timestamp,
        "complete": {
            "balance": True,
            "positions": True,
            "leverage": True,
            "orders": True,
        },
        "balance": {
            "currency": "USDT",
            "totalEquity": equity,
            "availableBalance": equity,
            "marginUsed": 0.0,
        },
        "leverages": {symbol: leverage},
        "positions": list(positions),
        "orders": [],
    }


def _ledger_reconciliation_view(report):
    return {
        key: _jsonable(report.get(key))
        for key in (
            "ledgerRevision",
            "boundLedgerRevision",
            "reconciledPositionRevision",
            "complete",
            "reconciled",
            "blockers",
            "manualBlockers",
            "orderDifferences",
        )
    }


def _ledger_dual_side_scenario(product):
    symbol = product["symbol"]
    price = float(product["priceAtEnd"])
    contracts = float(product["contracts"])
    quantity = contracts * float(product["contractUnit"])
    _require(quantity > 0, "invalid ledger fixture quantity")
    leverage = 1.0
    fee = quantity * price * float(COST_POLICY["perSideDirectRate"])
    times = {
        "snapshot_initial": "2026-12-17T00:00:00Z",
        "long_order": "2026-12-17T00:00:30Z",
        "long_ack": "2026-12-17T00:00:40Z",
        "long_fill": "2026-12-17T00:00:50Z",
        "reconcile_long": "2026-12-17T00:00:55Z",
        "short_order": "2026-12-17T00:01:00Z",
        "short_ack": "2026-12-17T00:01:05Z",
        "short_fill": "2026-12-17T00:01:10Z",
        "reconcile_both": "2026-12-17T00:01:15Z",
    }

    hedge = ledger.ExecutionLedger(
        account_id="offline-round4-hedge",
        position_mode="hedge",
    )
    hedge_initial = hedge.ingest_exchange_snapshot(
        _offline_exchange_snapshot(
            "offline-round4-hedge",
            "hedge",
            symbol,
            leverage,
        hedge.revision,
        source_timestamp=times["snapshot_initial"],
        )
    )
    hedge.submit_order(
        "hedge-long",
        strategy_id="fixture-long",
        symbol=symbol,
        side="long",
        quantity=quantity,
        at=times["long_order"],
        limit_price=price,
    )
    hedge.record_ack(
        "hedge-long",
        ack_status="accepted",
        exchange_order_id="hedge-long-exchange",
        at=times["long_ack"],
    )
    hedge.record_fill(
        "hedge-long",
        fill_id="hedge-long-fill",
        quantity=quantity,
        price=price,
        fee=fee,
        reference_price=price,
        at=times["long_fill"],
    )
    hedge_after_long = hedge.ingest_exchange_snapshot(
        _offline_exchange_snapshot(
            "offline-round4-hedge",
            "hedge",
            symbol,
            leverage,
            hedge.revision,
            source_timestamp=times["reconcile_long"],
            positions=(
                {
                    "symbol": symbol,
                    "side": "long",
                    "quantity": quantity,
                    "avgEntryPrice": price,
                    "markPrice": price,
                    "strategyId": "fixture-long",
                    "ownership": "strategy",
                },
            ),
        )
    )
    hedge.submit_order(
        "hedge-short",
        strategy_id="fixture-short",
        symbol=symbol,
        side="short",
        quantity=quantity,
        at=times["short_order"],
        limit_price=price,
    )
    hedge.record_ack(
        "hedge-short",
        ack_status="accepted",
        exchange_order_id="hedge-short-exchange",
        at=times["short_ack"],
    )
    hedge.record_fill(
        "hedge-short",
        fill_id="hedge-short-fill",
        quantity=quantity,
        price=price,
        fee=fee,
        reference_price=price,
        at=times["short_fill"],
    )
    hedge_after_both = hedge.ingest_exchange_snapshot(
        _offline_exchange_snapshot(
            "offline-round4-hedge",
            "hedge",
            symbol,
            leverage,
            hedge.revision,
            source_timestamp=times["reconcile_both"],
            positions=(
                {
                    "symbol": symbol,
                    "side": "long",
                    "quantity": quantity,
                    "avgEntryPrice": price,
                    "markPrice": price,
                    "strategyId": "fixture-long",
                    "ownership": "strategy",
                },
                {
                    "symbol": symbol,
                    "side": "short",
                    "quantity": quantity,
                    "avgEntryPrice": price,
                    "markPrice": price,
                    "strategyId": "fixture-short",
                    "ownership": "strategy",
                },
            ),
        )
    )

    net = ledger.ExecutionLedger(
        account_id="offline-round4-net",
        position_mode="net",
    )
    net_initial = net.ingest_exchange_snapshot(
        _offline_exchange_snapshot(
            "offline-round4-net",
            "net",
            symbol,
            leverage,
        net.revision,
        source_timestamp=times["snapshot_initial"],
        )
    )
    net.submit_order(
        "net-long",
        strategy_id="fixture-long",
        symbol=symbol,
        side="long",
        quantity=quantity,
        at=times["long_order"],
        limit_price=price,
    )
    net.record_ack(
        "net-long",
        ack_status="accepted",
        exchange_order_id="net-long-exchange",
        at=times["long_ack"],
    )
    net.record_fill(
        "net-long",
        fill_id="net-long-fill",
        quantity=quantity,
        price=price,
        fee=fee,
        reference_price=price,
        at=times["long_fill"],
    )
    net_after_long = net.ingest_exchange_snapshot(
        _offline_exchange_snapshot(
            "offline-round4-net",
            "net",
            symbol,
            leverage,
            net.revision,
            source_timestamp=times["reconcile_long"],
            positions=(
                {
                    "symbol": symbol,
                    "side": "long",
                    "quantity": quantity,
                    "avgEntryPrice": price,
                    "markPrice": price,
                    "strategyId": "fixture-long",
                    "ownership": "strategy",
                },
            ),
        )
    )
    opposite_blocked = False
    opposite_blocked_message = ""
    try:
        net.submit_order(
            "net-opposite",
            strategy_id="fixture-short",
            symbol=symbol,
            side="short",
            quantity=quantity,
            at=times["short_order"],
            limit_price=price,
        )
    except ledger.RiskBlocked as exc:
        opposite_blocked = True
        opposite_blocked_message = str(exc)

    return {
        "provenance": "in_memory_ledger_fixture",
        "offlineOnly": True,
        "accountDataVerified": False,
        "quantity": quantity,
        "price": price,
        "fee": fee,
        "hedgeMode": {
            "positions": hedge.positions(),
            "newRiskAllowed": hedge.new_risk_allowed(),
            "riskBlockers": hedge.risk_blockers(),
            "availableMargin": hedge.available_margin(),
            "initialReconciliation": _ledger_reconciliation_view(hedge_initial),
            "postLongReconciliation": _ledger_reconciliation_view(hedge_after_long),
            "postBothReconciliation": _ledger_reconciliation_view(hedge_after_both),
            "stateDigest": hedge.export_state()["stateDigest"],
        },
        "netMode": {
            "positions": net.positions(),
            "newRiskAllowed": net.new_risk_allowed(),
            "riskBlockers": net.risk_blockers(),
            "initialReconciliation": _ledger_reconciliation_view(net_initial),
            "postLongReconciliation": _ledger_reconciliation_view(net_after_long),
            "oppositeNewRiskBlocked": opposite_blocked,
            "oppositeBlockedMessage": opposite_blocked_message,
            "stateDigest": net.export_state()["stateDigest"],
        },
    }


def _q36_bidirectional(round_three, sizing_by_symbol):
    candidates = _candidate_index(round_three)
    existing_candidate = candidates[("BTC", 1)]
    candidate = candidates[("BTC", -1)]
    product = sizing_by_symbol["BTC"]
    notional = float(candidate["notionalUsdt"])
    direct_cost = notional * float(candidate["roundTripCostRate"])
    holding_cost = (
        notional
        * float(COST_POLICY["capitalOpportunityAnnual"])
        * float(candidate["holdingHours"])
        / (365.0 * 24.0)
    )
    gross_bps = candidate.get("expectedGrossBps")
    candidate_gross = (
        0.0 if gross_bps is None else float(gross_bps) * notional / 10000.0
    )
    cached_request = model.DualPositionRequest(
        symbol="BTC",
        existing_side=1,
        candidate_side=-1,
        existing_signal_id=existing_candidate["signalId"],
        candidate_signal_id=candidate["signalId"],
        existing_instance_id=existing_candidate["instance"],
        candidate_instance_id=candidate["instance"],
        existing_mechanism="cached_round3_btc_long",
        candidate_mechanism="cached_round3_btc_short",
        existing_timeframe="4H",
        candidate_timeframe="4H",
        existing_evidence_id=f"round3:{existing_candidate['instance']}",
        candidate_evidence_id=f"round3:{candidate['instance']}",
        existing_evidence_verified=False,
        candidate_evidence_verified=False,
        candidate_evidence_independent=True,
        existing_sample_size=max(1, int(existing_candidate["trainingObservations"])),
        candidate_sample_size=max(1, int(candidate["trainingObservations"])),
        existing_remaining_expected_pnl_usdt=float(existing_candidate["expectedNetUsdt"]),
        existing_remaining_exit_cost_usdt=direct_cost,
        existing_mark_to_market_pnl_usdt=0.0,
        candidate_expected_gross_pnl_usdt=candidate_gross,
        candidate_entry_exit_cost_usdt=direct_cost,
        candidate_incremental_holding_cost_usdt=holding_cost,
        reduce_existing_fraction=0.5,
        existing_reduce_cost_usdt=direct_cost * 0.5,
        existing_close_cost_usdt=direct_cost,
        shared_budget_ok=False,
    )
    cached_decision = model.evaluate_dual_positions(cached_request)

    fixture_request = model.DualPositionRequest(
        symbol="BTC-USDT-SWAP",
        existing_side=1,
        candidate_side=-1,
        existing_signal_id="fixture-existing-signal",
        candidate_signal_id="fixture-candidate-signal",
        existing_instance_id="fixture-existing-instance",
        candidate_instance_id="fixture-candidate-instance",
        existing_mechanism="trend",
        candidate_mechanism="reversal",
        existing_timeframe="4H",
        candidate_timeframe="1H",
        existing_evidence_id="fixture-existing-evidence",
        candidate_evidence_id="fixture-candidate-evidence",
        existing_evidence_verified=True,
        candidate_evidence_verified=True,
        candidate_evidence_independent=True,
        existing_sample_size=40,
        candidate_sample_size=35,
        existing_remaining_expected_pnl_usdt=3.0,
        existing_remaining_exit_cost_usdt=0.2,
        existing_mark_to_market_pnl_usdt=-0.5,
        candidate_expected_gross_pnl_usdt=2.5,
        candidate_entry_exit_cost_usdt=0.3,
        candidate_incremental_holding_cost_usdt=0.1,
        reduce_existing_fraction=0.5,
        existing_reduce_cost_usdt=0.1,
        existing_close_cost_usdt=0.2,
        shared_budget_ok=True,
    )
    fixture_decision = model.evaluate_dual_positions(fixture_request)
    duplicate_decision = model.evaluate_dual_positions(
        dataclasses.replace(
            fixture_request,
            candidate_signal_id=fixture_request.existing_signal_id,
        )
    )
    return {
        "cachedScenario": {
            "provenance": "round_three_cached_candidates",
            "notLiveEvidence": True,
            "request": _jsonable(cached_request),
            "decision": _jsonable(cached_decision),
            "holdBothAllowed": cached_decision.hold_both_allowed,
        },
        "offlineFixture": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "request": _jsonable(fixture_request),
            "decision": _jsonable(fixture_decision),
            "duplicateSignalDecision": _jsonable(duplicate_decision),
        },
        "executionLedger": _ledger_dual_side_scenario(product),
        "provenance": {
            "type": "cached_round3_plus_offline_ledger_fixture",
            "offline": True,
            "exchangeOrdersSent": False,
        },
    }


def _last_monotonic_window(bars, count=3):
    for end in range(len(bars) - 1, count + 20, -1):
        window = bars[end - count + 1 : end + 1]
        closes = [float(row[4]) for row in window]
        if all(closes[index] < closes[index + 1] for index in range(count - 1)):
            return 1, window
        if all(closes[index] > closes[index + 1] for index in range(count - 1)):
            return -1, window
    raise ValueError("cached bars did not contain a monotonic three-bar window")


def _q37_batching(sizing_by_symbol, frames):
    product = sizing_by_symbol["BTC"]
    side, window = _last_monotonic_window(frames["4H"]["assets"]["BTC"]["bars"])
    stop_rate = float(product["stopRate"])
    first_entry = float(window[0][4])
    stop_price = (
        first_entry * (1.0 - stop_rate)
        if side > 0
        else first_entry * (1.0 + stop_rate)
    )
    lot = float(product["lot"])
    base_contracts = float(product["contracts"])
    desired_quantities = (base_contracts * 0.4, base_contracts * 0.4, base_contracts * 0.2)
    quantities = []
    for raw in desired_quantities:
        aligned = math.floor(raw / lot + 1e-12) * lot
        quantity_contracts = max(lot, aligned)
        quantities.append(quantity_contracts * float(product["contractUnit"]))
    plan = model.BatchPlan(
        plan_id=f"cached:BTC:4H:{side}:{int(window[0][0])}",
        symbol="BTC",
        side=side,
        max_batches=3,
        total_risk_budget_usdt=3.0,
        round_trip_cost_rate=float(product["roundTripCostRate"]),
        batches=(
            model.PlannedBatch(1, 30.0, 1.0),
            model.PlannedBatch(2, 30.0, 1.0),
            model.PlannedBatch(3, 30.0, 1.0),
        ),
    )
    cached_request = model.BatchEntryRequest(
        batch_number=1,
        evidence_id=f"cached:btc:4h:{int(window[0][0])}",
        evidence_verified=False,
        fill_price=first_entry,
        mark_price=float(window[0][4]),
        quantity=quantities[0],
        stop_price=stop_price,
    )
    cached_decision = model.evaluate_batch_entry(
        plan,
        model.initial_batch_state(plan),
        cached_request,
    )

    fixture_plan = model.BatchPlan(
        plan_id="fixture-plan-btc-long",
        symbol="BTC-USDT-SWAP",
        side=1,
        max_batches=3,
        total_risk_budget_usdt=4.0,
        round_trip_cost_rate=0.002,
        batches=(
            model.PlannedBatch(1, 60.0, 1.8),
            model.PlannedBatch(2, 40.0, 1.2),
            model.PlannedBatch(3, 30.0, 0.8),
        ),
    )
    fixture_requests = (
        model.BatchEntryRequest(1, "fixture-evidence-1", True, 100.0, 100.0, 0.5, 97.0),
        model.BatchEntryRequest(2, "fixture-evidence-2", True, 101.0, 101.0, 0.25, 97.5),
        model.BatchEntryRequest(3, "fixture-evidence-3", True, 102.0, 102.0, 0.2, 98.5),
    )
    state = model.initial_batch_state(fixture_plan)
    entry_decisions = []
    first_state_after = None
    for request in fixture_requests:
        decision = model.evaluate_batch_entry(fixture_plan, state, request)
        entry_decisions.append(_jsonable({"request": request, "decision": decision}))
        _require(decision.allowed and decision.state_after is not None, "batch fixture failed")
        state = decision.state_after
        if first_state_after is None:
            first_state_after = state

    partial = model.evaluate_partial_exit(
        state,
        model.PartialExitRequest(
            fraction=0.4,
            current_price=105.0,
            reason="partial_take_profit",
            target_price=105.0,
        ),
    )
    _require(partial.allowed and partial.state_after is not None, "partial exit fixture failed")
    derisk = model.evaluate_partial_exit(
        partial.state_after,
        model.PartialExitRequest(fraction=0.25, current_price=95.0, reason="derisk"),
    )
    _require(derisk.allowed and derisk.state_after is not None, "derisk fixture failed")
    close = model.evaluate_partial_exit(
        derisk.state_after,
        model.PartialExitRequest(fraction=1.0, current_price=95.0, reason="close"),
    )
    _require(close.allowed and close.state_after is not None, "close fixture failed")

    fourth = model.evaluate_batch_entry(
        fixture_plan,
        state,
        model.BatchEntryRequest(4, "fixture-evidence-4", True, 103.0, 103.0, 0.1, 99.0),
    )
    averaging_down = model.evaluate_batch_entry(
        fixture_plan,
        first_state_after,
        model.BatchEntryRequest(2, "fixture-evidence-down", True, 99.0, 99.0, 0.25, 96.5),
    )
    return {
        "cachedMarketPlan": {
            "provenance": "cached_4h_bars_and_contract_metadata",
            "notLiveEvidence": True,
            "windowTimestamps": [int(row[0]) for row in window],
            "windowCloses": [float(row[4]) for row in window],
            "plan": _jsonable(plan),
            "request": _jsonable(cached_request),
            "decision": _jsonable(cached_decision),
        },
        "offlineFixtureFlow": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "plan": _jsonable(fixture_plan),
            "entries": entry_decisions,
            "partialTakeProfit": _jsonable(partial),
            "derisk": _jsonable(derisk),
            "close": _jsonable(close),
            "guardCases": {
                "fourthBatch": _jsonable(fourth),
                "averagingDown": _jsonable(averaging_down),
            },
        },
        "provenance": {
            "type": "cached_bars_plus_offline_batch_fixture",
            "offline": True,
            "exchangeFillsUsed": False,
        },
    }


def _q38_risk_sizing(sizing_by_symbol, expected_by_symbol):
    cached = {}
    fixtures = {}
    for symbol in sorted(sizing_by_symbol):
        product = sizing_by_symbol[symbol]
        leverage = float(expected_by_symbol.get(symbol, 1.0))
        base = {
            "symbol": symbol,
            "side": 1,
            "account_equity_usdt": float(model.INITIAL_CAPITAL_USDT),
            "allowed_loss_usdt": 1.0,
            "stop_rate": float(product["stopRate"]),
            "round_trip_cost_rate": float(product["roundTripCostRate"]),
            "price": float(product["priceAtEnd"]),
            "contract_unit": float(product["contractUnit"]),
            "lot": float(product["lot"]),
            "minimum": float(product["minimum"]),
            "leverage": leverage,
            "minimum_cash_buffer_usdt": float(model.DEFAULT_MINIMUM_CASH_BUFFER_USDT),
            "exposure_cap_usdt": float(model.DEFAULT_GROSS_EXPOSURE_USDT),
            "existing_gross_exposure_usdt": 0.0,
            "gap_move_rate": max(float(product["atrPct14"]), 1e-6),
            "max_depth_participation": 1.0,
        }
        minimum_notional = (
            float(product["priceAtEnd"])
            * float(product["contractUnit"])
            * float(product["minimum"])
        )
        cached_input = dict(
            base,
            available_margin_usdt=0.0,
            top_level_depth_notional_usdt=minimum_notional,
        )
        cached_decision = model.evaluate_risk_sizing(
            model.RiskSizingRequest(**cached_input)
        )
        cached[symbol] = {
            "input": cached_input,
            "decision": _jsonable(cached_decision),
            "unknownExchangeFields": {
                "availableMarginUsdt": None,
                "topLevelDepthNotionalUsdt": None,
                "actualExchangeLeverage": None,
            },
            "failClosedPlaceholders": {
                "availableMarginUsdt": 0.0,
                "topLevelDepthNotionalUsdt": minimum_notional,
            },
        }
        fixture_input = dict(
            base,
            available_margin_usdt=float(model.INITIAL_CAPITAL_USDT),
            top_level_depth_notional_usdt=300.0,
            gap_move_rate=max(float(product["stopRate"]) * 2.0, 1e-6),
        )
        fixture_decision = model.evaluate_risk_sizing(
            model.RiskSizingRequest(**fixture_input)
        )
        fixtures[symbol] = {
            "input": fixture_input,
            "decision": _jsonable(fixture_decision),
        }
    return {
        "formula": "notional = allowedLoss / (stopRate + roundTripCostRate)",
        "cachedFailClosed": {
            "provenance": "cached_contracts_and_atr_with_unknown_exchange_state",
            "notLiveEvidence": True,
            "products": cached,
            "allRejected": all(not item["decision"]["approved"] for item in cached.values()),
        },
        "offlineFixture": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "assumptions": {
                "availableMarginUsdt": 200.0,
                "topLevelDepthNotionalUsdt": 300.0,
                "gapMoveRate": "two_times_cached_stop_rate",
            },
            "products": fixtures,
        },
        "provenance": {
            "type": "cached_metadata_plus_fail_closed_exchange_placeholders",
            "offline": True,
            "exchangeMarginQueried": False,
        },
    }


def _scenario_trade_summary(scenario):
    reasons = Counter(
        trade.reason for trade in scenario.trades if not trade.taken
    )
    taken = [trade for trade in scenario.trades if trade.taken]
    return {
        "riskFraction": scenario.risk_fraction,
        "riskBudgetUsdt": scenario.risk_budget_usdt,
        "tradesTaken": scenario.trades_taken,
        "tradesSkipped": scenario.trades_skipped,
        "skipReasons": dict(sorted(reasons.items())),
        "totalNetPnlUsdt": scenario.total_net_pnl_usdt,
        "finalEquityUsdt": scenario.final_equity_usdt,
        "maxDrawdownUsdt": scenario.max_drawdown_usdt,
        "maxDrawdownPct": scenario.max_drawdown_pct,
        "grossPnlUsdt": math.fsum(trade.gross_pnl_usdt for trade in taken),
        "directCostUsdt": math.fsum(trade.direct_cost_usdt for trade in taken),
        "fundingCostUsdt": math.fsum(trade.funding_cost_usdt for trade in taken),
        "tradeResultDigest": digest(encode(_jsonable(scenario.trades))),
    }


def _q39_risk_scenarios(signal_bundle, comparison):
    signals = signal_bundle["signals"]
    symbols = Counter(item.signal_id.split(":")[1] for item in signals)
    sides = Counter("long" if item.side > 0 else "short" for item in signals)
    sample = [
        _jsonable(signals[index])
        for index in sorted(set([0, 1, len(signals) - 2, len(signals) - 1]))
    ]
    return {
        "initialCapitalUsdt": comparison.initial_capital_usdt,
        "grossCapUsdt": comparison.gross_cap_usdt,
        "baselineRiskFraction": comparison.baseline_risk_fraction,
        "riskFractions": [scenario.risk_fraction for scenario in comparison.scenarios],
        "riskBudgetsUsdt": [scenario.risk_budget_usdt for scenario in comparison.scenarios],
        "sameSignals": list(comparison.same_signals),
        "sameSignalCount": len(comparison.same_signals),
        "source": signal_bundle["source"],
        "signalSummary": {
            "bySymbol": dict(sorted(symbols.items())),
            "bySide": dict(sorted(sides.items())),
            "entryCount": len(signal_bundle["entryTimes"]),
            "firstEntryUtc": _iso_ms(signal_bundle["entryTimes"][0]),
            "lastEntryUtc": _iso_ms(signal_bundle["entryTimes"][-1]),
            "samples": sample,
        },
        "scenarios": [
            _scenario_trade_summary(scenario)
            for scenario in comparison.scenarios
        ],
        "netDeltaVsBaselineUsdt": _jsonable(comparison.net_delta_vs_baseline_usdt),
        "drawdownDeltaVsBaselineUsdt": (
            _jsonable(comparison.drawdown_delta_vs_baseline_usdt)
        ),
        "formula": comparison.formula,
        "comparisonDigest": digest(encode(_jsonable(comparison))),
        "provenance": {
            "type": "cached_4h_offline_backtest",
            "notLiveEvidence": True,
            "offline": True,
        },
    }


def _position_from_sizing(product, *, risk_row=1, instance_id=None, leverage=1.0):
    row = product["riskScenarios"][risk_row]
    return model.PortfolioPosition(
        instance_id=instance_id or f"cached:{product['symbol']}:{row['riskBudgetUsdt']}",
        symbol=product["symbol"],
        side=1,
        notional_usdt=float(row["notionalUsdt"]),
        planned_risk_usdt=float(row["plannedRiskUsdt"]),
        leverage=float(leverage),
    )


def _portfolio_view(evaluation):
    return _jsonable(evaluation)


def _q40_capital_limits(sizing_by_symbol):
    valid_positions = tuple(
        _position_from_sizing(sizing_by_symbol[symbol], risk_row=0)
        for symbol in sorted(sizing_by_symbol)
    )
    base_positions = tuple(
        _position_from_sizing(sizing_by_symbol[symbol], risk_row=1)
        for symbol in sorted(sizing_by_symbol)
    )
    valid_eval = model.evaluate_portfolio(valid_positions)
    base_eval = model.evaluate_portfolio(base_positions)
    stricter = model.PortfolioLimits(gross_exposure_usdt=140.0)
    stricter_eval = model.evaluate_portfolio(valid_positions, limits=stricter)

    admission_candidate = model.PortfolioPosition(
        instance_id="offline-probe:QQQ:headroom-check",
        symbol="QQQ",
        side=-1,
        notional_usdt=80.0,
        planned_risk_usdt=0.8,
        leverage=1.0,
    )
    admission = model.evaluate_portfolio_admission(
        admission_candidate,
        valid_positions,
    )

    def fixture_positions(rows):
        return tuple(model.PortfolioPosition(**row) for row in rows)

    fixture_cases = {
        "gross200AtLeverage1CashBufferViolation": model.evaluate_portfolio(
            fixture_positions(
                (
                    {
                        "instance_id": "gross-long",
                        "symbol": "BTC",
                        "side": 1,
                        "notional_usdt": 100.0,
                        "planned_risk_usdt": 0.5,
                        "leverage": 1.0,
                    },
                    {
                        "instance_id": "gross-short",
                        "symbol": "XAU",
                        "side": -1,
                        "notional_usdt": 100.0,
                        "planned_risk_usdt": 0.5,
                        "leverage": 1.0,
                    },
                )
            )
        ),
        "gross200AtLeverage2Valid": model.evaluate_portfolio(
            fixture_positions(
                (
                    {
                        "instance_id": "gross-long",
                        "symbol": "BTC",
                        "side": 1,
                        "notional_usdt": 100.0,
                        "planned_risk_usdt": 0.5,
                        "leverage": 2.0,
                    },
                    {
                        "instance_id": "gross-short",
                        "symbol": "XAU",
                        "side": -1,
                        "notional_usdt": 100.0,
                        "planned_risk_usdt": 0.5,
                        "leverage": 2.0,
                    },
                )
            )
        ),
        "correlatedGroupExceeded": model.evaluate_portfolio(
            fixture_positions(
                (
                    {
                        "instance_id": "qqq-primary",
                        "symbol": "QQQ",
                        "side": 1,
                        "notional_usdt": 20.0,
                        "planned_risk_usdt": 1.0,
                        "leverage": 2.0,
                    },
                    {
                        "instance_id": "spy-primary",
                        "symbol": "SPY",
                        "side": 1,
                        "notional_usdt": 20.0,
                        "planned_risk_usdt": 1.0,
                        "leverage": 2.0,
                    },
                    {
                        "instance_id": "qqq-secondary",
                        "symbol": "QQQ",
                        "side": 1,
                        "notional_usdt": 20.0,
                        "planned_risk_usdt": 0.1,
                        "leverage": 2.0,
                    },
                )
            )
        ),
        "productRiskExceeded": model.evaluate_portfolio(
            fixture_positions(
                tuple(
                    {
                        "instance_id": f"btc-{index}",
                        "symbol": "BTC",
                        "side": 1,
                        "notional_usdt": 30.0,
                        "planned_risk_usdt": 0.8,
                        "leverage": 2.0,
                    }
                    for index in range(3)
                )
            )
        ),
        "totalRiskExceeded": model.evaluate_portfolio(
            fixture_positions(
                tuple(
                    {
                        "instance_id": f"product-{index}",
                        "symbol": symbol,
                        "side": 1,
                        "notional_usdt": 25.0,
                        "planned_risk_usdt": 0.9,
                        "leverage": 2.0,
                    }
                    for index, symbol in enumerate(("BTC", "XAU", "QQQ", "SPY", "ETH"))
                )
            )
        ),
        "tradeRiskExceeded": model.evaluate_portfolio(
            fixture_positions(
                (
                    {
                        "instance_id": "over-trade",
                        "symbol": "BTC",
                        "side": 1,
                        "notional_usdt": 20.0,
                        "planned_risk_usdt": 1.1,
                        "leverage": 2.0,
                    },
                )
            )
        ),
    }
    net_limited = model.PortfolioLimits(
        gross_exposure_usdt=200.0,
        net_exposure_usdt=10.0,
    )
    fixture_cases["optionalNetLimitExceeded"] = model.evaluate_portfolio(
        fixture_positions(
            (
                {
                    "instance_id": "long-a",
                    "symbol": "BTC",
                    "side": 1,
                    "notional_usdt": 60.0,
                    "planned_risk_usdt": 0.5,
                    "leverage": 4.0,
                },
                {
                    "instance_id": "short-b",
                    "symbol": "XAU",
                    "side": -1,
                    "notional_usdt": 60.0,
                    "planned_risk_usdt": 0.5,
                    "leverage": 4.0,
                },
                {
                    "instance_id": "long-c",
                    "symbol": "QQQ",
                    "side": 1,
                    "notional_usdt": 20.0,
                    "planned_risk_usdt": 0.5,
                    "leverage": 4.0,
                },
            )
        ),
        limits=net_limited,
    )
    return {
        "policy": _jsonable(model.DEFAULT_PORTFOLIO_LIMITS),
        "limitsNotes": {
            "grossExposureUsdt": 200.0,
            "minimumCashBufferUsdt": 60.0,
            "minimumCashBufferFraction": 0.30,
            "atOneTimesLeverageBufferImpliesGrossCapUsdt": 140.0,
            "round3StricterGrossCapUsdt": 140.0,
        },
        "cachedHalfRiskPortfolio": {
            "provenance": "cached_q23_half_risk_sizing_scenarios",
            "positions": _jsonable(valid_positions),
            "evaluation": _portfolio_view(valid_eval),
        },
        "cachedStricter140Portfolio": {
            "provenance": "cached_q23_half_risk_sizing_scenarios_with_round3_gross_cap",
            "limits": _jsonable(stricter),
            "evaluation": _portfolio_view(stricter_eval),
        },
        "cachedBaseRiskAllFour": {
            "provenance": "cached_q23_one_usdt_risk_sizing_scenarios",
            "positions": _jsonable(base_positions),
            "evaluation": _portfolio_view(base_eval),
        },
        "cachedAdmissionProbe": {
            "provenance": "cached_half_risk_portfolio_plus_offline_admission_probe",
            "notLiveEvidence": True,
            "candidate": _jsonable(admission_candidate),
            "decision": _portfolio_view(admission),
        },
        "offlineBoundaryFixtures": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "cases": {
                name: _portfolio_view(evaluation)
                for name, evaluation in fixture_cases.items()
            },
        },
        "provenance": {
            "type": "cached_portfolio_sizing_plus_offline_limits_fixtures",
            "offline": True,
            "actualAccountPortfolio": None,
        },
    }


def _metrics_fixture(equity=200.0, day_start=200.0, week_start=200.0, peak=200.0):
    return model.CircuitMetrics(
        equity_usdt=equity,
        day_start_equity_usdt=day_start,
        week_start_equity_usdt=week_start,
        peak_equity_usdt=peak,
    )


def _q41_circuit_breakers(signal_bundle, risk_comparison):
    baseline = next(
        scenario
        for scenario in risk_comparison.scenarios
        if scenario.risk_fraction == model.BASELINE_RISK_FRACTION
    )
    equity = float(model.INITIAL_CAPITAL_USDT)
    peak = equity
    day_start = equity
    week_start = equity
    day_key = None
    week_key = None
    previous = None
    transitions = []
    level_counts = Counter()
    max_daily_loss = 0.0
    max_weekly_loss = 0.0
    max_drawdown = 0.0
    evaluated = 0
    depleted = False
    for timestamp, trade in zip(signal_bundle["entryTimes"], baseline.trades):
        moment = dt.datetime.fromtimestamp(float(timestamp) / 1000.0, tz=dt.timezone.utc)
        current_day = moment.date().isoformat()
        iso_year, iso_week, _ = moment.isocalendar()
        current_week = f"{iso_year}-W{iso_week:02d}"
        if week_key is None:
            week_key = current_week
            week_start = equity
        elif current_week != week_key:
            week_key = current_week
            week_start = equity
        if day_key is None:
            day_key = current_day
            day_start = equity
        elif current_day != day_key:
            day_key = current_day
            day_start = equity
        if trade.taken:
            equity += trade.net_pnl_usdt
        if equity <= 0:
            depleted = True
            break
        peak = max(peak, equity)
        decision = model.evaluate_circuit_breaker(
            model.CircuitMetrics(
                equity_usdt=equity,
                day_start_equity_usdt=day_start,
                week_start_equity_usdt=week_start,
                peak_equity_usdt=peak,
            ),
            previous=previous,
        )
        evaluated += 1
        level_counts[decision.level.value] += 1
        max_daily_loss = max(max_daily_loss, decision.daily_loss_pct)
        max_weekly_loss = max(max_weekly_loss, decision.weekly_loss_pct)
        max_drawdown = max(max_drawdown, decision.drawdown_pct)
        if previous is None or decision.transitioned:
            transitions.append(
                {
                    "at": moment.isoformat(timespec="seconds").replace("+00:00", "Z"),
                    "level": decision.level.value,
                    "reasons": list(decision.reasons),
                    "equityUsdt": equity,
                }
            )
        previous = decision

    threshold_fixtures = {
        "normal": _metrics_fixture(),
        "drawdown5RiskReduced": _metrics_fixture(190.0, 190.0, 190.0, 200.0),
        "dailyLoss1_5Paused": _metrics_fixture(197.0, 200.0, 197.0, 197.0),
        "weeklyLoss3Paused": _metrics_fixture(194.0, 194.0, 200.0, 194.0),
        "drawdown8OpenHalted": _metrics_fixture(184.0, 184.0, 184.0, 200.0),
        "drawdown10Protected": _metrics_fixture(180.0, 180.0, 180.0, 200.0),
    }
    threshold_results = {
        name: _jsonable(model.evaluate_circuit_breaker(metrics))
        for name, metrics in threshold_fixtures.items()
    }
    fault_results = {}
    for fault in model.OperationalFault:
        decision = model.evaluate_circuit_breaker(
            model.CircuitMetrics(
                equity_usdt=200.0,
                day_start_equity_usdt=200.0,
                week_start_equity_usdt=200.0,
                peak_equity_usdt=200.0,
                operational_faults=(fault,),
            )
        )
        fault_results[fault.value] = _jsonable(decision)
    protected = model.evaluate_circuit_breaker(
        threshold_fixtures["drawdown10Protected"]
    )
    still_latched = model.evaluate_circuit_breaker(
        _metrics_fixture(190.0, 190.0, 190.0, 200.0),
        previous=protected,
    )
    manually_reset = model.evaluate_circuit_breaker(
        model.CircuitMetrics(
            equity_usdt=190.0,
            day_start_equity_usdt=190.0,
            week_start_equity_usdt=190.0,
            peak_equity_usdt=200.0,
            manual_reset_approved=True,
            manual_reset_reference="offline-fixture-review-reference",
        ),
        previous=protected,
    )
    return {
        "thresholds": {
            "dailyLossPausePct": model.DAILY_LOSS_PAUSE_PCT,
            "weeklyLossPausePct": model.WEEKLY_LOSS_PAUSE_PCT,
            "drawdownRiskReductionPct": model.DRAWDOWN_RISK_REDUCTION_PCT,
            "drawdownOpenHaltPct": model.DRAWDOWN_OPEN_HALT_PCT,
            "drawdownProtectPct": model.DRAWDOWN_PROTECT_PCT,
            "riskReductionMultiplier": model.RISK_REDUCTION_MULTIPLIER,
            "operationalFaults": list(model.OPERATIONAL_FAULTS),
            "severeOperationalFaults": sorted(
                fault.value for fault in model.SEVERE_OPERATIONAL_FAULTS
            ),
        },
        "cachedHypotheticalEquityCurve": {
            "provenance": "cached_signals_at_baseline_one_usdt_risk",
            "notLiveAccountEquity": True,
            "circuitBreakersAppliedToCurve": False,
            "note": "post-trade threshold evaluation only; historical simulated trades were not halted",
            "evaluatedPoints": evaluated,
            "finalEquityUsdt": equity,
            "equityDepleted": depleted,
            "levelCounts": dict(sorted(level_counts.items())),
            "transitions": transitions,
            "maxDailyLossPct": max_daily_loss,
            "maxWeeklyLossPct": max_weekly_loss,
            "maxDrawdownPct": max_drawdown,
            "previousEndLevel": None if previous is None else previous.level.value,
        },
        "offlineThresholdFixtures": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "cases": threshold_results,
        },
        "offlineOperationalFaultFixtures": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "cases": fault_results,
        },
        "offlineLatchFixtures": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "stillLatchedWithoutManualReset": _jsonable(still_latched),
            "manuallyResetOfflineFixture": _jsonable(manually_reset),
        },
        "provenance": {
            "type": "cached_hypothetical_curve_plus_offline_threshold_fixtures",
            "offline": True,
            "manualResetPerformedOnRealAccount": False,
        },
    }


def _regime_at(bars, index):
    start = max(0, index - 19)
    closes = [float(row[4]) for row in bars[start : index + 1]]
    close = closes[-1]
    mean = statistics.fmean(closes)
    atr = _atr_at(bars, max(1, index))
    if close >= mean + 0.25 * atr:
        return "bull"
    if close <= mean - 0.25 * atr:
        return "bear"
    return "range"


def _signal_strength_at(bars, index):
    start = max(0, index - 19)
    closes = [float(row[4]) for row in bars[start : index + 1]]
    mean = statistics.fmean(closes)
    atr = _atr_at(bars, max(1, index))
    strength = abs(closes[-1] - mean) / max(2.0 * atr, 1e-12)
    return min(1.0, max(0.0, strength))


def _levels_at(bars, index, atr):
    start = max(0, index - 5)
    prior = bars[start:index]
    if not prior:
        close = float(bars[index][4])
        return max(1e-12, close - atr), close + atr
    support = min(float(row[3]) for row in prior)
    resistance = max(float(row[2]) for row in prior)
    if support > resistance:
        support, resistance = resistance, support
    return max(1e-12, support), max(support + 1e-12, resistance)


def _cached_exit_trades(frames, sizing_by_symbol):
    trades = []
    funding_lookup = {}
    step = frames["4H"]["assets"]["BTC"]["bars"][1][0] - frames["4H"]["assets"]["BTC"]["bars"][0][0]
    for symbol in sorted(frames["4H"]["assets"]):
        asset = frames["4H"]["assets"][symbol]
        bars = asset["bars"]
        funding_lookup[symbol] = asset.get("funding", [])
        product = sizing_by_symbol[symbol]
        available = len(bars) - 14
        indices = []
        for fraction in (0.15, 0.40, 0.65, 0.90):
            index = 30 + int(round((available - 30) * fraction))
            index = min(index, len(bars) - 13)
            if index not in indices:
                indices.append(index)
        for entry_index in indices:
            history = [float(row[4]) for row in bars[entry_index - 19 : entry_index]]
            side = 1 if history[-1] >= statistics.fmean(history) else -1
            entry_price = float(bars[entry_index][1])
            entry_atr = _atr_at(bars, entry_index - 1)
            stop_distance = max(1.5 * entry_atr, entry_price * 0.005)
            stop_price = (
                entry_price - stop_distance
                if side > 0
                else entry_price + stop_distance
            )
            partial_targets = (
                model.PartialTakeProfit(
                    entry_price + side * 0.3 * stop_distance,
                    0.4,
                ),
                model.PartialTakeProfit(
                    entry_price + side * 0.6 * stop_distance,
                    0.3,
                ),
            )
            exit_bars = []
            for bar_index in range(entry_index + 1, entry_index + 13):
                row = bars[bar_index]
                bar_atr = _atr_at(bars, bar_index)
                support, resistance = _levels_at(bars, bar_index, bar_atr)
                if side > 0:
                    funding_rate = _funding_cost_rate(
                        funding_lookup[symbol],
                        int(bars[bar_index - 1][0]),
                        int(row[0]),
                        1,
                    )
                else:
                    funding_rate = _funding_cost_rate(
                        funding_lookup[symbol],
                        int(bars[bar_index - 1][0]),
                        int(row[0]),
                        -1,
                    )
                exit_bars.append(
                    model.ExitBar(
                        time=int(row[0]),
                        open=float(row[1]),
                        high=float(row[2]),
                        low=float(row[3]),
                        close=float(row[4]),
                        atr=bar_atr,
                        support=support,
                        resistance=resistance,
                        regime=_regime_at(bars, bar_index),
                        signal_strength=_signal_strength_at(bars, bar_index),
                        funding_cost_rate=funding_rate,
                    )
                )
            trades.append(
                model.ExitTrade(
                    trade_id=f"cached:{symbol}:{int(bars[entry_index][0])}:{side}",
                    symbol=symbol,
                    side=side,
                    entry_time=int(bars[entry_index][0]),
                    entry_price=entry_price,
                    stop_price=stop_price,
                    notional_usdt=float(product["notionalUsdt"]),
                    round_trip_cost_rate_per_side=float(
                        COST_POLICY["perSideDirectRate"]
                    ),
                    entry_regime=_regime_at(bars, entry_index - 1),
                    bars=tuple(exit_bars),
                    atr_stop_multiple=1.5,
                    trailing_activation_rate=0.03,
                    trailing_distance_rate=0.02,
                    partial_take_profits=partial_targets,
                    time_exit_bars=8,
                    signal_decay_threshold=0.2,
                )
            )
    return tuple(trades)


def _q42_dynamic_exits(frames, sizing_by_symbol):
    trades = _cached_exit_trades(frames, sizing_by_symbol)
    comparison = model.compare_exit_families(trades)
    variants = {}
    comparison_map = {item.family: item for item in comparison.comparisons}
    for result in comparison.variants:
        trade_rows = result.trades
        variants[result.family.value] = {
            "tradeCount": result.trade_count,
            "grossPnlUsdt": result.gross_pnl_usdt,
            "entryCostUsdt": result.entry_cost_usdt,
            "exitCostUsdt": result.exit_cost_usdt,
            "fundingCostUsdt": result.funding_cost_usdt,
            "netPnlUsdt": result.net_pnl_usdt,
            "netReturnPct": result.net_return_pct,
            "deltaVsFixedStopUsdt": comparison_map[result.family].delta_net_pnl_usdt,
            "deltaVsFixedStopPct": comparison_map[result.family].delta_net_return_pct,
            "exitReasons": dict(sorted(Counter(row.exit_reason for row in trade_rows).items())),
            "tradeCountWithMultipleFills": sum(
                len(row.fills) > 1 for row in trade_rows
            ),
            "stopWidened": any(row.stop_widened for row in trade_rows),
            "stopWideningBlockedCount": sum(
                row.stop_widening_blocked_count for row in trade_rows
            ),
            "trades": [
                {
                    "tradeId": row.trade_id,
                    "exitReason": row.exit_reason,
                    "exitTime": row.exit_time,
                    "exitPrice": row.exit_price,
                    "barsHeld": row.bars_held,
                    "grossPnlUsdt": row.gross_pnl_usdt,
                    "entryCostUsdt": row.entry_cost_usdt,
                    "exitCostUsdt": row.exit_cost_usdt,
                    "fundingCostUsdt": row.funding_cost_usdt,
                    "netPnlUsdt": row.net_pnl_usdt,
                    "netReturnPct": row.net_return_pct,
                    "fillCount": len(row.fills),
                    "finalStopPrice": row.final_stop_price,
                    "stopWidened": row.stop_widened,
                    "stopWideningBlockedCount": row.stop_widening_blocked_count,
                }
                for row in trade_rows
            ],
        }
    side_counts = Counter("long" if trade.side > 0 else "short" for trade in trades)
    return {
        "baselineFamily": comparison.baseline_family.value,
        "families": list(model.EXIT_FAMILIES),
        "sameEntries": comparison.same_entries,
        "sameSizing": comparison.same_sizing,
        "sameCostModel": comparison.same_cost_model,
        "sameFundingSchedule": comparison.same_funding_schedule,
        "inputSummary": {
            "tradeCount": len(trades),
            "bySide": dict(sorted(side_counts.items())),
            "entryTimes": [trade.entry_time for trade in trades],
            "entryRule": "causal 4H close versus prior 19-bar mean",
            "costPolicyPerSide": float(COST_POLICY["perSideDirectRate"]),
            "fundingSource": "cached settled funding rates mapped into each 4H bar",
        },
        "variants": variants,
        "comparisonDigest": digest(encode(_jsonable(comparison))),
        "provenance": {
            "type": "cached_4h_bars_offline_exit_replay",
            "notLiveEvidence": True,
            "offline": True,
        },
    }


def _opportunities_from_round_three(round_three, expected_by_symbol):
    opportunities = []
    for candidate in round_three["q25Opportunity"]["candidates"]:
        expected_net = float(candidate.get("expectedNetUsdt") or 0.0)
        risk_adjusted = candidate.get("riskAdjustedNetUsdt")
        if risk_adjusted is None:
            uncertainty = max(float(candidate["plannedRiskUsdt"]), 0.0)
        else:
            uncertainty = max(0.0, expected_net - float(risk_adjusted))
        current_side = int(candidate.get("current4HSide") or 0)
        regime_fit = 1.0 if current_side == int(candidate["side"]) else 0.0
        opportunities.append(
            model.TradeOpportunity(
                opportunity_id=candidate["instance"],
                strategy_id="round3_opportunity",
                signal_id=candidate["signalId"],
                instance_id=candidate["instance"],
                symbol=candidate["symbol"],
                side=int(candidate["side"]),
                notional_usdt=float(candidate["notionalUsdt"]),
                planned_risk_usdt=float(candidate["plannedRiskUsdt"]),
                leverage=float(expected_by_symbol.get(candidate["symbol"], 1.0)),
                expected_net_usdt=expected_net,
                uncertainty_usdt=uncertainty,
                holding_hours=float(candidate["holdingHours"]),
                correlation=float(candidate["correlation"]),
                liquidity=float(candidate["liquidity"]),
                reliability=float(candidate["reliability"]),
                estimated_execution_cost_usdt=float(candidate["spreadCostUsdt"]),
                market_regime=f"cached_4h_side_{current_side}",
                regime_fit=regime_fit,
                executable=False,
                evidence_verified=False,
                data_fresh=False,
                evidence_id=f"round3:{candidate['instance']}",
                opposite_independent_evidence=None,
            )
        )
    return tuple(opportunities)


def _q43_opportunity_queue(round_three, expected_by_symbol):
    cached_opportunities = _opportunities_from_round_three(
        round_three,
        expected_by_symbol,
    )
    cached_current_regime = None
    cached_decision = model.rank_opportunity_queue(
        cached_opportunities,
        current_regime=cached_current_regime,
    )

    fixture_candidates = (
        model.TradeOpportunity(
            opportunity_id="fixture-high",
            strategy_id="fixture-strategy-high",
            signal_id="fixture-signal-high",
            instance_id="fixture-instance-high",
            symbol="BTC",
            side=1,
            notional_usdt=100.0,
            planned_risk_usdt=0.5,
            leverage=1.0,
            expected_net_usdt=2.0,
            uncertainty_usdt=0.2,
            holding_hours=4.0,
            correlation=0.1,
            liquidity=0.9,
            reliability=0.8,
            estimated_execution_cost_usdt=0.2,
            market_regime="trend",
            regime_fit=1.0,
            executable=True,
            evidence_verified=True,
            data_fresh=True,
            evidence_id="fixture-evidence-high",
        ),
        model.TradeOpportunity(
            opportunity_id="fixture-low",
            strategy_id="fixture-strategy-low",
            signal_id="fixture-signal-low",
            instance_id="fixture-instance-low",
            symbol="XAU",
            side=-1,
            notional_usdt=100.0,
            planned_risk_usdt=0.5,
            leverage=1.0,
            expected_net_usdt=1.9,
            uncertainty_usdt=0.2,
            holding_hours=5.0,
            correlation=0.2,
            liquidity=0.8,
            reliability=0.8,
            estimated_execution_cost_usdt=0.2,
            market_regime="trend",
            regime_fit=1.0,
            executable=True,
            evidence_verified=True,
            data_fresh=True,
            evidence_id="fixture-evidence-low",
        ),
        model.TradeOpportunity(
            opportunity_id="fixture-unverified",
            strategy_id="fixture-strategy-unverified",
            signal_id="fixture-signal-unverified",
            instance_id="fixture-instance-unverified",
            symbol="SPY",
            side=1,
            notional_usdt=20.0,
            planned_risk_usdt=0.2,
            leverage=1.0,
            expected_net_usdt=1.0,
            uncertainty_usdt=0.1,
            holding_hours=3.0,
            correlation=0.1,
            liquidity=0.9,
            reliability=0.7,
            estimated_execution_cost_usdt=0.1,
            market_regime="trend",
            regime_fit=1.0,
            executable=False,
            evidence_verified=False,
            data_fresh=False,
            evidence_id="fixture-evidence-unverified",
        ),
    )
    fixture_decision = model.rank_opportunity_queue(
        fixture_candidates,
        current_regime="trend",
    )
    return {
        "cachedCandidates": {
            "provenance": "round_three_cached_candidates_fail_closed",
            "notLiveEvidence": True,
            "currentRegime": cached_current_regime,
            "currentRegimeAuthority": "unavailable_from_cached_frames",
            "opportunities": _jsonable(cached_opportunities),
            "decision": _jsonable(cached_decision),
            "selectedCount": len(cached_decision.selected),
            "rejectedCount": len(cached_decision.rejected),
        },
        "offlineFixture": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "currentRegime": "trend",
            "opportunities": _jsonable(fixture_candidates),
            "decision": _jsonable(fixture_decision),
        },
        "provenance": {
            "type": "cached_candidates_plus_offline_queue_fixture",
            "offline": True,
            "ordersSent": False,
        },
    }


def _promotion_fixture_evidence():
    dates = {
        model.PromotionStage.L0: "2026-01-01",
        model.PromotionStage.L1: "2026-01-15",
        model.PromotionStage.L2: "2026-02-01",
        model.PromotionStage.L3: "2026-04-01",
        model.PromotionStage.L4: "2026-05-01",
        model.PromotionStage.L5: "2026-05-25",
    }
    metrics_by_stage = {
        model.PromotionStage.L0: {"testablePredictionCount": 2.0},
        model.PromotionStage.L1: {
            "sampleCount": 40.0,
            "netPnlUsdt": 5.0,
            "benchmarkDeltaUsdt": 1.2,
            "costAdjustedReturnPct": 6.0,
        },
        model.PromotionStage.L2: {
            "effectiveIndependentSamples": 80.0,
            "adjustedPValue": 0.02,
            "monthlyConcentrationPct": 35.0,
            "annualConcentrationPct": 70.0,
            "rollingOutOfSampleWindows": 4.0,
            "regimeCount": 4.0,
            "doubleCostNetPnlUsdt": 2.0,
            "removeBestNetPnlUsdt": 1.5,
            "requiredCapitalUsdt": 180.0,
            "minimumContractNotionalUsdt": 20.0,
        },
        model.PromotionStage.L3: {
            "prospectiveObservationCount": 20.0,
            "prospectiveTradingDays": 10.0,
            "prospectiveNetPnlUsdt": 2.0,
        },
        model.PromotionStage.L4: {
            "simulatedFillCount": 12.0,
            "reconciledTradeCount": 12.0,
            "reconciliationDifferenceUsdt": 0.001,
            "reconciliationToleranceUsdt": 0.01,
            "simulatedNetPnlUsdt": 15.0,
        },
        model.PromotionStage.L5: {
            "reviewedGateCount": 10.0,
            "reviewedEvidenceCount": 5.0,
            "openFindingCount": 0.0,
        },
    }
    records = []
    for stage in model.PromotionStage:
        checks = {
            name: True for name in model.PROMOTION_STAGE_CHECKS[stage]
        }
        metrics = metrics_by_stage[stage]
        details = {
            "asOfDate": dates[stage],
            "proofHash": digest(
                f"round4-evaluator-self-check-proof-{stage.value}".encode("utf-8")
            ).upper(),
        }
        if stage is model.PromotionStage.L3:
            details["freezeDate"] = "2026-02-15"
        if stage is model.PromotionStage.L5:
            details.update(
                {
                    "approvalDecision": "approved",
                    "evidenceBundleHash": digest(
                        b"round4-evaluator-self-check-bundle"
                    ).upper(),
                    "reviewDate": dates[stage],
                    "reviewProofHash": digest(
                        b"round4-evaluator-self-check-review"
                    ).upper(),
                    "reviewer": "offline-fixture-reviewer",
                }
            )
        for detail_name in model.PROMOTION_STAGE_DETAILS[stage]:
            _require(
                detail_name in details,
                f"promotion fixture missing detail {detail_name}",
            )
        records.append(
            model.PromotionStageEvidence.create(
                stage=stage,
                evidence_id=f"synthetic-evaluator-fixture-{stage.value}",
                completed=True,
                checks=checks,
                metrics=metrics,
                details=details,
            )
        )
    return tuple(records)


def _q44_promotion(round_three):
    cached_assessment = model.evaluate_promotion((), requested_stage="L5")
    self_check = model.evaluate_promotion(
        _promotion_fixture_evidence(),
        requested_stage="L5",
    )
    _require(self_check.approved_for_requested_stage, "promotion fixture self-check failed")
    _require(self_check.ten_review_gates_passed, "promotion gate self-check failed")
    _require(self_check.proof_hashes_verified, "promotion proof self-check failed")
    _require(self_check.dates_ordered, "promotion timeline self-check failed")
    return {
        "requestedStage": "L5",
        "highestStage": (
            None
            if cached_assessment.highest_stage is None
            else cached_assessment.highest_stage.value
        ),
        "approved": cached_assessment.approved_for_requested_stage,
        "cachedEvidenceAssessment": _jsonable(cached_assessment),
        "roundThreePromotion": bool(round_three.get("promotion", False)),
        "roundThreePromotedCandidates": list(round_three["summary"].get("promoted", [])),
        "formalEvidencePresent": False,
        "requiredStages": list(model.PROMOTION_STAGES),
        "reviewGates": list(model.REVIEW_GATES),
        "stageChecks": {
            stage.value: list(checks)
            for stage, checks in model.PROMOTION_STAGE_CHECKS.items()
        },
        "evaluatorSelfCheckFixture": {
            "provenance": "deterministic_offline_fixture",
            "notPromotionEvidence": True,
            "allSixStagesPassed": self_check.approved_for_requested_stage,
            "highestStage": self_check.highest_stage.value,
            "tenReviewGatesPassed": self_check.ten_review_gates_passed,
            "humanApprovalFixturePresent": self_check.l5_human_approval_present,
            "proofHashesVerified": self_check.proof_hashes_verified,
            "datesOrdered": self_check.dates_ordered,
            "nonSkippable": self_check.non_skippable,
        },
        "provenance": {
            "type": "round_three_conclusion_plus_missing_formal_evidence",
            "offline": True,
            "promotionGranted": False,
        },
    }


def _q45_audit():
    fixture = ledger.simulate_q45_fixture(
        starting_equity=1000.0,
        net_deposits=50.0,
        other_net_cash_flows=-2.0,
        window_start=LEDGER_WINDOW_START,
        window_end=LEDGER_WINDOW_END,
        account_id=Q45_ACCOUNT_ID,
    )
    fixture_audit = ledger.audit_q45(fixture)
    _require(fixture_audit["riskAllowed"], "Q45 deterministic fixture audit failed")
    missing = copy.deepcopy(fixture)
    missing.pop("positions")
    missing_audit = ledger.audit_q45(missing)
    _require(not missing_audit["riskAllowed"], "Q45 missing-source fixture must block")
    fixture_digest = ledger.digest_json(fixture)
    empty_ledger = ledger.ExecutionLedger(
        account_id="offline-q45-ledger-boundary",
        position_mode="hedge",
    )
    return {
        "status": "offline_fixture_passed_exchange_account_blocked",
        "actualExchangeAccount": {
            "available": False,
            "verified": False,
            "source": None,
            "account": None,
            "metrics": None,
            "strategies": None,
            "riskAllowed": False,
            "reason": "no_verified_exchange_equity_fills_funding_bills_export",
        },
        "offlineSimulatorFixture": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "fixtureSchemaVersion": fixture["schemaVersion"],
            "fixtureMode": fixture["mode"],
            "fixtureDigest": fixture_digest,
            "fixtureRawFileSha256": None,
            "audit": _jsonable(fixture_audit),
        },
        "missingSourceFailClosedFixture": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "removedSource": "positions",
            "status": missing_audit["status"],
            "dataComplete": missing_audit["dataComplete"],
            "riskAllowed": missing_audit["riskAllowed"],
            "riskBlockers": missing_audit["riskBlockers"],
            "unrealizedPnlNull": (
                missing_audit["metrics"]["BTC:long"]["unrealizedPnl"] is None
            ),
        },
        "executionLedgerBoundary": {
            "provenance": "in_memory_software_boundary_fixture",
            "schemaVersion": ledger.LEDGER_SCHEMA_VERSION,
            "newRiskAllowed": empty_ledger.new_risk_allowed(),
            "riskBlockers": empty_ledger.risk_blockers(),
            "account": None,
            "availableMargin": empty_ledger.available_margin(),
            "stateDigest": empty_ledger.export_state()["stateDigest"],
        },
        "provenance": {
            "type": "deterministic_offline_fixture_only",
            "offline": True,
            "exchangeExportLoaded": False,
            "liveVerificationClaimed": False,
        },
    }


def _compounding_path_view(path):
    reasons = Counter(decision.reason for decision in path.decisions)
    return {
        "profile": path.profile.value,
        "initialCapitalUsdt": path.initial_capital_usdt,
        "finalRealizedEquityUsdt": path.final_realized_equity_usdt,
        "finalRiskBasisUsdt": path.final_risk_basis_usdt,
        "finalPendingReconciledSettledEquityUsdt": (
            path.final_pending_reconciled_settled_equity_usdt
        ),
        "totalSettledPnlUsdt": path.total_settled_pnl_usdt,
        "maximumNotionalUsdt": path.maximum_notional_usdt,
        "maximumRiskBudgetUsdt": path.maximum_risk_budget_usdt,
        "maxDrawdownUsdt": path.max_drawdown_usdt,
        "maxDrawdownPct": path.max_drawdown_pct,
        "allCapsPreserved": path.all_caps_preserved,
        "leverageUnchanged": path.leverage_unchanged,
        "allReconciliationsClean": path.all_reconciliations_clean,
        "finalCircuitLevel": path.final_circuit_level.value,
        "manualReviewRequired": path.manual_review_required,
        "protectedLatched": path.protected_latched,
        "decisionCount": len(path.decisions),
        "reasonCounts": dict(sorted(reasons.items())),
        "firstDecision": _jsonable(path.decisions[0]) if path.decisions else None,
        "lastDecision": _jsonable(path.decisions[-1]) if path.decisions else None,
        "decisionsDigest": digest(encode(_jsonable(path.decisions))),
    }


def _compound_signal(signal, reconciliation, fixed_reconciliation):
    return model.CompoundSignal(
        signal_id=signal.signal_id,
        side=signal.side,
        entry_price=signal.entry_price,
        exit_price=signal.exit_price,
        stop_rate=signal.stop_rate,
        round_trip_cost_rate=signal.round_trip_cost_rate,
        contract_unit=signal.contract_unit,
        lot=signal.lot,
        minimum=signal.minimum,
        requested_leverage=1.0,
        reconciliation=reconciliation,
        fixed_reconciliation=fixed_reconciliation,
        unrealized_pnl_usdt=0.0,
        net_deposit_usdt=0.0,
        funding_cost_rate=signal.funding_cost_rate,
    )


def _offline_reconciled_compounding_study(signal_bundle, policy):
    history = []
    compound_reconciled_equity = float(model.INITIAL_CAPITAL_USDT)
    fixed_reconciled_equity = float(model.INITIAL_CAPITAL_USDT)
    study = None
    for signal in signal_bundle["signals"]:
        compound_reconciliation = model.RiskBasisReconciliation(
            status=model.ReconciliationStatus.CLEAN,
            reconciled_settled_equity_usdt=compound_reconciled_equity,
        )
        fixed_reconciliation = model.RiskBasisReconciliation(
            status=model.ReconciliationStatus.CLEAN,
            reconciled_settled_equity_usdt=fixed_reconciled_equity,
        )
        history.append(
            _compound_signal(
                signal,
                compound_reconciliation,
                fixed_reconciliation,
            )
        )
        study = model.compare_fixed_and_compound(history, policy=policy)
        compound_reconciled_equity = (
            study.compound_path.final_pending_reconciled_settled_equity_usdt
        )
        fixed_reconciled_equity = (
            study.fixed_path.final_pending_reconciled_settled_equity_usdt
        )
    _require(study is not None, "cached frames produced no compounding signals")
    return tuple(history), study


def _q46_compounding(signal_bundle, risk_comparison):
    policy = model.CompoundingPolicy(
        initial_capital_usdt=float(model.INITIAL_CAPITAL_USDT),
        risk_fraction=model.BASELINE_RISK_FRACTION,
        configured_leverage=1.0,
        maximum_leverage=1.0,
        risk_budget_cap_usdt=None,
        live_mode=False,
        limits=model.DEFAULT_PORTFOLIO_LIMITS,
    )
    compound_signals, study = _offline_reconciled_compounding_study(
        signal_bundle,
        policy,
    )
    _require(study.leverage_unchanged, "compounding fixture attempted leverage change")
    _require(study.caps_preserved, "compounding fixture breached caps")
    _require(
        study.all_reconciliations_clean,
        "compounding model-derived reconciliation fixture failed",
    )
    _require(
        study.reconciled_risk_basis_only,
        "compounding fixture did not enforce reconciled risk basis",
    )
    _require(
        study.drawdown_circuit_applied,
        "compounding fixture did not apply drawdown circuit",
    )
    unreconciled_signals = tuple(
        model.CompoundSignal(
            signal_id=signal.signal_id,
            side=signal.side,
            entry_price=signal.entry_price,
            exit_price=signal.exit_price,
            stop_rate=signal.stop_rate,
            round_trip_cost_rate=signal.round_trip_cost_rate,
            contract_unit=signal.contract_unit,
            lot=signal.lot,
            minimum=signal.minimum,
            requested_leverage=1.0,
            reconciliation=model.RiskBasisReconciliation(
                status=model.ReconciliationStatus.UNKNOWN,
                reconciled_settled_equity_usdt=None,
            ),
            fixed_reconciliation=model.RiskBasisReconciliation(
                status=model.ReconciliationStatus.UNKNOWN,
                reconciled_settled_equity_usdt=None,
            ),
            unrealized_pnl_usdt=0.0,
            net_deposit_usdt=0.0,
            funding_cost_rate=signal.funding_cost_rate,
        )
        for signal in signal_bundle["signals"]
    )
    exchange_fail_closed = model.compare_fixed_and_compound(
        unreconciled_signals,
        policy=policy,
    )
    _require(
        not exchange_fail_closed.all_reconciliations_clean,
        "unknown exchange reconciliation must fail closed",
    )
    _require(
        all(
            decision.reason == "reconciliation_unknown"
            and not decision.trade_taken
            for decision in exchange_fail_closed.compound_path.decisions
        ),
        "unknown exchange reconciliation must block every entry",
    )
    baseline = next(
        scenario
        for scenario in risk_comparison.scenarios
        if scenario.risk_fraction == model.BASELINE_RISK_FRACTION
    )
    baseline_pnl = tuple(
        trade.net_pnl_usdt for trade in baseline.trades if trade.taken
    )
    computed_reconciled_equity = max(
        0.0,
        float(model.INITIAL_CAPITAL_USDT) + math.fsum(baseline_pnl),
    )
    settled_basis = model.calculate_risk_basis(
        float(model.INITIAL_CAPITAL_USDT),
        settled_pnl_history=baseline_pnl,
        unrealized_pnl_usdt=0.0,
        net_deposit_usdt=0.0,
        reconciliation_status=model.ReconciliationStatus.CLEAN,
        reconciled_settled_equity_usdt=computed_reconciled_equity,
    )
    ignored_flows_basis = model.calculate_risk_basis(
        float(model.INITIAL_CAPITAL_USDT),
        settled_pnl_history=baseline_pnl,
        unrealized_pnl_usdt=999.0,
        net_deposit_usdt=5000.0,
        reconciliation_status=model.ReconciliationStatus.CLEAN,
        reconciled_settled_equity_usdt=computed_reconciled_equity,
    )
    live_policy = model.CompoundingPolicy(
        live_mode=True,
        limits=model.DEFAULT_PORTFOLIO_LIMITS,
    )
    live_baseline_budget = (
        live_policy.initial_capital_usdt * live_policy.risk_fraction
    )
    automatic_live_expansion_blocked = bool(
        live_policy.live_mode
        and live_policy.risk_budget_cap_usdt is not None
        and math.isclose(
            live_policy.risk_budget_cap_usdt,
            live_baseline_budget,
            rel_tol=0.0,
            abs_tol=1e-12,
        )
    )
    _require(
        automatic_live_expansion_blocked,
        "live-mode compounding cap fixture failed",
    )
    return {
        "scope": "offline_reconciled_simulation_fixture_not_exchange_verified",
        "policy": _jsonable(policy),
        "inputs": {
            "source": signal_bundle["source"],
            "signalCount": len(compound_signals),
            "settledTradeCount": len(baseline_pnl),
            "reconciliationSource": (
                "deterministic_independent_path_histories_for_offline_fixture"
            ),
            "separateFixedAndCompoundReconciliations": True,
            "exchangeReconciliationAvailable": False,
            "unrealizedAndDepositPlaceholders": {
                "unrealizedPnlUsdt": 0.0,
                "netDepositUsdt": 0.0,
                "exchangeValuesKnown": False,
                "reason": "model ignores both fields for next-risk basis",
            },
        },
        "fixedPath": _compounding_path_view(study.fixed_path),
        "compoundPath": _compounding_path_view(study.compound_path),
        "compoundMinusFixedFinalEquityUsdt": (
            study.compound_minus_fixed_final_equity_usdt
        ),
        "settledPnlOnlyForNextRisk": study.settled_pnl_only_for_next_risk,
        "unrealizedPnlExcluded": study.unrealized_pnl_excluded,
        "depositsExcluded": study.deposits_excluded,
        "reconciledRiskBasisOnly": study.reconciled_risk_basis_only,
        "allReconciliationsClean": study.all_reconciliations_clean,
        "drawdownCircuitApplied": study.drawdown_circuit_applied,
        "leverageUnchanged": study.leverage_unchanged,
        "capsPreserved": study.caps_preserved,
        "formula": study.formula,
        "exchangeFailClosedScenario": {
            "provenance": "cached_signals_with_unknown_exchange_reconciliation",
            "notLiveEvidence": True,
            "signalCount": len(unreconciled_signals),
            "reconciliationStatus": "unknown",
            "allReconciliationsClean": exchange_fail_closed.all_reconciliations_clean,
            "fixedPath": _compounding_path_view(exchange_fail_closed.fixed_path),
            "compoundPath": _compounding_path_view(
                exchange_fail_closed.compound_path
            ),
            "tradesTaken": sum(
                decision.trade_taken
                for decision in exchange_fail_closed.compound_path.decisions
            ),
            "fixedTradesTaken": sum(
                decision.trade_taken
                for decision in exchange_fail_closed.fixed_path.decisions
            ),
            "compoundTradesTaken": sum(
                decision.trade_taken
                for decision in exchange_fail_closed.compound_path.decisions
            ),
            "studyDigest": digest(encode(_jsonable(exchange_fail_closed))),
        },
        "settledRiskBasisExample": {
            "initialCapitalUsdt": float(model.INITIAL_CAPITAL_USDT),
            "settledPnlTradeCount": len(baseline_pnl),
            "reconciledSettledEquityUsdt": computed_reconciled_equity,
            "riskBasisUsdt": settled_basis,
            "provenance": "deterministic_model_derived_fixture",
        },
        "ignoredFlowBoundaryFixture": {
            "provenance": "deterministic_offline_fixture",
            "notLiveEvidence": True,
            "unrealizedPnlUsdt": 999.0,
            "netDepositUsdt": 5000.0,
            "riskBasisUsdt": ignored_flows_basis,
            "ignoredFlowsDidNotChangeRiskBasis": math.isclose(
                ignored_flows_basis,
                settled_basis,
                rel_tol=0.0,
                abs_tol=1e-12,
            ),
        },
        "liveExpansionGuardFixture": {
            "provenance": "deterministic_offline_fixture",
            "liveMode": live_policy.live_mode,
            "automaticRiskBudgetCapUsdt": live_policy.risk_budget_cap_usdt,
            "baselineRiskBudgetUsdt": live_baseline_budget,
            "automaticExpansionBlocked": automatic_live_expansion_blocked,
        },
        "studyDigest": digest(encode(_jsonable(study))),
        "provenance": {
            "type": "cached_4h_offline_compounding_with_model_derived_reconciliation_fixture",
            "notLiveEvidence": True,
            "offline": True,
            "exchangeReconciliationVerified": False,
        },
    }


def _summary(report):
    q35 = report["q35Leverage"]
    q36 = report["q36Bidirectional"]
    q37 = report["q37Batching"]
    q38 = report["q38RiskSizing"]
    q39 = report["q39RiskScenarios"]
    q40 = report["q40CapitalLimits"]
    q41 = report["q41CircuitBreakers"]
    q42 = report["q42DynamicExits"]
    q43 = report["q43OpportunityQueue"]
    q44 = report["q44Promotion"]
    q45 = report["q45Audit"]
    q46 = report["q46Compounding"]
    return {
        "decision": (
            "离线完成 Q35-Q46 模型与账本核验；交易所账户、余额、持仓、"
            "杠杆、成交和现金流均未核验，不新增仓位、不晋级、不连接实盘。"
        ),
        "mode": "offline",
        "permissions": PERMISSIONS,
        "accountPositionsVerified": False,
        "exchangeAccountVerified": False,
        "failClosed": True,
        "promotion": False,
        "promoted": [],
        "items": [
            "Q35",
            "Q36",
            "Q37",
            "Q38",
            "Q39",
            "Q40",
            "Q41",
            "Q42",
            "Q43",
            "Q44",
            "Q45",
            "Q46",
        ],
        "keyResults": {
            "leverageCheckpointDecisions": (
                len(q35["cachedCycles"]) * q35["checkpointCountPerSymbol"]
            ),
            "leverageNewRiskBlocked": q35["allCachedCyclesBlockNewRisk"],
            "bidirectionalCachedHoldBothAllowed": q36["cachedScenario"][
                "holdBothAllowed"
            ],
            "bidirectionalLedgerHedgePositions": len(
                q36["executionLedger"]["hedgeMode"]["positions"]
            ),
            "bidirectionalLedgerNetOppositeBlocked": q36["executionLedger"][
                "netMode"
            ]["oppositeNewRiskBlocked"],
            "batchCachedFailClosed": not q37["cachedMarketPlan"]["decision"][
                "allowed"
            ],
            "batchFixtureBatchesFilled": q37["offlineFixtureFlow"]["close"][
                "stateAfter"
            ]["batchesFilled"],
            "riskSizingCachedAllRejected": q38["cachedFailClosed"]["allRejected"],
            "riskBudgetScenarios": len(q39["scenarios"]),
            "riskBudgetSignalCount": q39["sameSignalCount"],
            "cachedHalfRiskPortfolioValid": q40["cachedHalfRiskPortfolio"][
                "evaluation"
            ]["valid"],
            "cachedBaseRiskPortfolioValid": q40["cachedBaseRiskAllFour"][
                "evaluation"
            ]["valid"],
            "circuitCurveFinalLevel": q41["cachedHypotheticalEquityCurve"][
                "previousEndLevel"
            ],
            "circuitCurveTransitions": len(
                q41["cachedHypotheticalEquityCurve"]["transitions"]
            ),
            "dynamicExitFamilies": len(q42["families"]),
            "dynamicExitTradeCount": q42["inputSummary"]["tradeCount"],
            "cachedQueueSelected": q43["cachedCandidates"]["selectedCount"],
            "cachedQueueRejected": q43["cachedCandidates"]["rejectedCount"],
            "promotionHighestStage": q44["highestStage"],
            "promotionApproved": q44["approved"],
            "q45FixtureStatus": q45["offlineSimulatorFixture"]["audit"]["status"],
            "q45ExchangeAccountAvailable": q45["actualExchangeAccount"]["available"],
            "q45MissingSourceBlocked": not q45["missingSourceFailClosedFixture"][
                "riskAllowed"
            ],
            "compoundMinusFixedFinalEquityUsdt": q46[
                "compoundMinusFixedFinalEquityUsdt"
            ],
            "compoundingCapsPreserved": q46["capsPreserved"],
            "compoundingExchangeFailClosedTrades": q46[
                "exchangeFailClosedScenario"
            ]["tradesTaken"],
            "compoundingOfflineFixtureReconciliationsClean": q46[
                "allReconciliationsClean"
            ],
            "compoundingDrawdownCircuitApplied": q46[
                "drawdownCircuitApplied"
            ],
        },
        "offlineFixturesUsed": [
            "q35 leverage checkpoint controls",
            "q36 bidirectional and ledger controls",
            "q37 three-batch and exit controls",
            "q38 assumed margin/depth sizing controls",
            "q40 portfolio boundary controls",
            "q41 circuit threshold and operational fault controls",
            "q43 actionability and displacement controls",
            "q44 promotion evaluator self-check",
            "q45 deterministic equity/fills/funding/bills simulator",
            "q46 model-derived reconciled equity history for compounding comparison",
        ],
        "offlineFixturesAreLiveEvidence": False,
    }


def study(
    frames,
    audit,
    round_three,
    *,
    frames_file_sha256,
    round_three_file_sha256,
):
    sizing_by_symbol, expected_by_symbol = _sizing_products(
        round_three,
        frames,
        audit,
    )
    signal_bundle = _cached_signal_bundle(frames, sizing_by_symbol)
    risk_comparison = model.run_risk_budget_comparison(
        signal_bundle["signals"],
        initial_capital_usdt=float(model.INITIAL_CAPITAL_USDT),
        risk_fractions=model.RISK_BUDGET_FRACTIONS,
        gross_cap_usdt=float(model.DEFAULT_GROSS_EXPOSURE_USDT),
    )
    report = {
        "schemaVersion": SCHEMA_VERSION,
        "version": VERSION,
        "round": 4,
        "mode": "offline",
        "permissions": PERMISSIONS,
        "promotion": False,
        "connectionAttemptedByRunner": False,
        "data": _data_view(
            frames,
            audit,
            frames_file_sha256,
            round_three,
            round_three_file_sha256,
        ),
        "q35Leverage": _q35_leverage(audit, expected_by_symbol),
        "q36Bidirectional": _q36_bidirectional(round_three, sizing_by_symbol),
        "q37Batching": _q37_batching(
            sizing_by_symbol,
            frames,
        ),
        "q38RiskSizing": _q38_risk_sizing(
            sizing_by_symbol,
            expected_by_symbol,
        ),
        "q39RiskScenarios": _q39_risk_scenarios(
            signal_bundle,
            risk_comparison,
        ),
        "q40CapitalLimits": _q40_capital_limits(sizing_by_symbol),
        "q41CircuitBreakers": _q41_circuit_breakers(
            signal_bundle,
            risk_comparison,
        ),
        "q42DynamicExits": _q42_dynamic_exits(
            frames,
            sizing_by_symbol,
        ),
        "q43OpportunityQueue": _q43_opportunity_queue(
            round_three,
            expected_by_symbol,
        ),
        "q44Promotion": _q44_promotion(round_three),
        "q45Audit": _q45_audit(),
        "q46Compounding": _q46_compounding(
            signal_bundle,
            risk_comparison,
        ),
        "limitations": [
            "本轮仅读取现有本机 frames.json 与 round-three.json；未连接交易所、真实账户、服务器、数据库或生产接口。",
            "Q35 缺少交易所实际杠杆查询，全部 20 个产品/检查点组合均按失败关闭处理；报告中的 1x 是离线研究配置，不代表账户真实杠杆。",
            "Q36、Q37、Q38、Q40、Q41、Q43、Q44 的合成控制场景均为 deterministic_offline_fixture，只验证模型契约与失败关闭行为，不是账户、策略或实盘证据。",
            "Q39、Q41、Q42、Q43、Q46 使用缓存的 4H K 线、资金费与合约规格快照做简化历史模型检验；样本约 90 天且已参与开发，不构成独立样本外、盈利证明或交易建议。",
            "Q38 中交易所可用保证金和盘口深度未知，缓存场景以 0 保证金和最小名义深度作为保守占位；可用保证金、深度与真实杠杆仍为 null/未核验。",
            "Q45 唯一 PASSED 来自 deterministic_offline_fixture 模拟器，真实账户权益、成交、费用、资金费和流水全部为 null/不可用；无真实导出对账，禁止据此新增实盘风险。",
            "Q44 未提供任何正式策略晋级证据，最高阶段为 null 且不批准 L5；六阶段自检样本明确标记为非晋级证据。",
            "动态退出与分批规则未重建盘口排队、部分成交、跳空流动性消失、强平、交叉保证金或真实执行延迟，未来实盘损失可能超过计划风险。",
            "Q46 的离线复利比较使用模型派生的已结算权益对账夹具，不是交易所或账户对账；真实对账状态未知的场景全部因 reconciliation_unknown 拒绝新增仓位，0 的浮动盈亏与净入金仅为占位且不参与风险基数。",
            "所有离线结论均不修改现有 round2/round3 归档，不运行 UI、后端、服务器或生产任务。",
        ],
    }
    report["summary"] = _summary(report)
    _require(report["mode"] == "offline", "report mode must be offline")
    _require(report["permissions"] == PERMISSIONS, "report permissions mismatch")
    _require(report["promotion"] is False, "report promotion must be false")
    _require(report["summary"]["promotion"] is False, "summary promotion must be false")
    _require(
        report["summary"]["accountPositionsVerified"] is False,
        "account positions must remain unverified",
    )
    return report


def publish(
    folder=DEFAULT,
    frames_path=None,
    round_three_path=None,
):
    folder = Path(folder)
    path = Path(frames_path) if frames_path is not None else folder / "round2" / "frames.json"
    round_three_path = (
        Path(round_three_path)
        if round_three_path is not None
        else folder / "round-three.json"
    )
    frames_file_sha256 = digest(path.read_bytes())
    frames, audit = load_frames(path)
    _require(
        digest(path.read_bytes()) == frames_file_sha256,
        "frames input changed during load",
    )
    round_three, round_three_file_sha256 = _load_round_three(
        round_three_path,
        frames_file_sha256,
        audit,
    )
    identity = experiment_identity(
        audit,
        frames_file_sha256,
        round_three,
        round_three_file_sha256,
    )
    uid = digest(encode(identity))
    run = folder / "round4" / "runs" / uid
    seal = run / "manifest.json"
    report_path = run / "report.json"
    if seal.exists():
        _require(report_path.is_file(), "round-four archive report is missing")
        try:
            record = json.loads(seal.read_bytes())
        except ValueError as exc:
            raise ValueError("round-four manifest is not valid JSON") from exc
        _require(record.get("immutable") is True, "round-four archive is not immutable")
        _require(
            record.get("ledgerSchemaVersion") == ledger.LEDGER_SCHEMA_VERSION,
            "round-four ledger schema mismatch",
        )
        _require(record.get("identity") == identity, "round-four identity mismatch")
        _require(record.get("id") == uid, "round-four archive id mismatch")
        _require(record.get("fingerprint") == uid, "round-four fingerprint mismatch")
        _require(
            record.get("input", {}).get("fileSha256") == frames_file_sha256,
            "round-four input file hash mismatch",
        )
        _require(
            record.get("input", {}).get("sha256") == audit["sha256"],
            "round-four frames digest mismatch",
        )
        _require(
            record.get("input", {}).get("roundThree", {}).get("fileSha256")
            == round_three_file_sha256,
            "round-four round-three hash mismatch",
        )
        _require(
            digest(report_path.read_bytes())
            == record.get("hashes", {}).get("report.json"),
            "round-four archived report hash mismatch",
        )
        report = json.loads(report_path.read_bytes())
    else:
        _require(not report_path.exists(), "orphan round-four report without manifest")
        report = study(
            frames,
            audit,
            round_three,
            frames_file_sha256=frames_file_sha256,
            round_three_file_sha256=round_three_file_sha256,
        )
        report["id"] = uid
        report["fingerprint"] = uid
        report["manifest"] = f"round4/runs/{uid}/manifest.json"
        _require(report["mode"] == "offline", "not an offline report")
        _require(report["permissions"] == PERMISSIONS, "report permissions mismatch")
        _require(report["promotion"] is False, "report promotion must remain false")
        payload = encode(report)
        manifest = {
            "schemaVersion": SCHEMA_VERSION,
            "version": VERSION,
            "round": 4,
            "id": uid,
            "fingerprint": uid,
            "immutable": True,
            "identity": identity,
            "input": {
                "path": "round2/frames.json",
                "fileSha256": frames_file_sha256,
                "sha256": audit["sha256"],
                "baseSha256": audit["baseSha256"],
                "roundThree": {
                    "path": "round-three.json",
                    "fileSha256": round_three_file_sha256,
                    "fingerprint": round_three["fingerprint"],
                },
            },
            "round4Sources": {
                name: identity["round4Sources"][name]
                for name in ROUND4_SOURCE_FILES
            },
            "ledgerSchemaVersion": ledger.LEDGER_SCHEMA_VERSION,
            "hashes": {"report.json": digest(payload)},
            "permissions": PERMISSIONS,
            "promotion": False,
        }
        save(report_path, payload)
        save(seal, encode(manifest))
    _require(report.get("id") == uid, "round-four report id mismatch")
    _require(report.get("fingerprint") == uid, "round-four fingerprint mismatch")
    _require(
        report.get("manifest") == f"round4/runs/{uid}/manifest.json",
        "round-four report manifest reference mismatch",
    )
    _require(report.get("mode") == "offline", "not an offline report")
    _require(report.get("permissions") == PERMISSIONS, "report permissions mismatch")
    _require(report.get("promotion") is False, "report promotion must remain false")
    _require(
        report.get("summary", {}).get("promotion") is False,
        "summary promotion must remain false",
    )
    payload = encode(report)
    save(folder / "round-four.json", payload)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", default=str(DEFAULT))
    parser.add_argument("--frames")
    parser.add_argument("--round-three")
    args = parser.parse_args()
    report = publish(
        folder=args.folder,
        frames_path=args.frames,
        round_three_path=args.round_three,
    )
    print(report["id"], report["mode"], report["promotion"])
    print(
        "queue",
        report["summary"]["keyResults"]["cachedQueueSelected"],
        report["summary"]["keyResults"]["cachedQueueRejected"],
    )
    print(
        "q45",
        report["summary"]["keyResults"]["q45FixtureStatus"],
        report["summary"]["keyResults"]["q45ExchangeAccountAvailable"],
    )


if __name__ == "__main__":
    main()
