"""V12.7 Q71 deterministic offline migration decision model.

This module plans and validates migration evidence only. It never performs I/O,
network access, archive mutation, process control, or order execution.
"""
from __future__ import annotations

import copy
import hashlib
import hmac
import json
import math
import re
from typing import Any, Callable, Mapping, Sequence

SCHEMA_VERSION = "V12.7-round7-1"
VERSION = "V12.7"
ROUND = 7
UNIFIED_ACCOUNT_ID = "v12-unified-shadow-200usdt"
UNIFIED_ENVIRONMENT = "unified_shadow"
MAX_GATE_AGE_MS = 300_000
MAX_GATE_VALIDITY_MS = 3_600_000
MAX_ARCHIVE_AGE_MS = 86_400_000

GATE_IDS = ("deployment", "dataIntegrity", "riskControl", "ledgerConsistency")
PHASE_ORDER = (
    "preflight",
    "verifyNewShadow",
    "verifyGates",
    "stopOldWriters",
    "freezeArchives",
    "verifyArchive",
    "applyDispositions",
    "enableReadOnlyGuard",
)
WRITE_PHASES = frozenset(("stopOldWriters", "freezeArchives", "applyDispositions", "enableReadOnlyGuard"))
READ_ONLY_PHASES = frozenset(PHASE_ORDER) - WRITE_PHASES
HASH_PATTERN = re.compile(r"^[0-9a-f]{64}$")

LEGACY_UNITS = (
    "btc-volatility-control",
    "btc-eth-dual-volatility-control",
    "trend-risk-control",
    "trend-low-turnover-control",
    "dual-asset-equal-weight-benchmark",
    "funding-28d-long-short",
    "funding-7d-long-short",
    "old-4h-price-action-shadow",
)
ARCHIVE_ACCOUNTS = LEGACY_UNITS[:7]
SUPPLEMENTAL_ENTRIES = (
    ("monitor-snapshot", "monitor_snapshot", "monitor/snapshot.json"),
    ("monitor-metadata", "metadata", "monitor/metadata.json"),
)
ARCHIVE_ENTRIES = tuple(
    (unit_id, "account" if unit_id in ARCHIVE_ACCOUNTS else "plan",
     ("accounts/" + unit_id + ".json") if unit_id in ARCHIVE_ACCOUNTS else "plans/old-4h-shadow.json")
    for unit_id in LEGACY_UNITS
) + SUPPLEMENTAL_ENTRIES

DISPOSITIONS = {
    "btc-volatility-control": "stop_independent_archive_history",
    "btc-eth-dual-volatility-control": "stop_independent_archive_history",
    "trend-risk-control": "stop_independent_archive_history",
    "trend-low-turnover-control": "stop_independent_archive_history",
    "dual-asset-equal-weight-benchmark": "research_benchmark",
    "funding-28d-long-short": "research_factor_benchmark",
    "funding-7d-long-short": "primary_research_factor",
    "old-4h-price-action-shadow": "integrate_into_unified_decision",
}
RUNTIME_STATES = {
    "btc-volatility-control": "archived",
    "btc-eth-dual-volatility-control": "archived",
    "trend-risk-control": "archived",
    "trend-low-turnover-control": "archived",
    "dual-asset-equal-weight-benchmark": "research_only",
    "funding-28d-long-short": "research_only",
    "funding-7d-long-short": "research_only",
    "old-4h-price-action-shadow": "integrated_readonly",
}
ARCHIVE_SERVICES = ("observer", "monitor")
ARCHIVE_ACCOUNT_REQUIRED = (
    "historyWindowStart", "initialPrincipalUsdt", "currentBalanceUsdt", "positions", "orders", "fills",
    "fees", "slippage", "funding", "strategyFreezeFingerprint", "sourceFingerprint",
    "signals", "equityCurve", "gaps", "nextAdjustmentAt", "semanticCounts",
    "semanticDigest",
)
ARCHIVE_ACCOUNT_LISTS = ("positions", "orders", "fills", "fees", "slippage", "funding",
                         "signals", "equityCurve", "gaps")
PHASE_CONTEXT_KEYS = {
    "preflight": "preflightSnapshot",
    "verifyNewShadow": "newShadow",
    "verifyGates": "gateReceipts",
    "stopOldWriters": "stopWritersReceipt",
    "freezeArchives": "expectedArchive",
    "verifyArchive": "observedArchive",
    "applyDispositions": "dispositions",
    "enableReadOnlyGuard": "guardReceipt",
}


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def _canonical(value: Any) -> bytes:
    return json.dumps(value, sort_keys=True, ensure_ascii=False, allow_nan=False,
                      separators=(",", ":")).encode("utf-8")


def digest_value(value: Any) -> str:
    return hashlib.sha256(_canonical(value)).hexdigest()


def _hash(value: Any) -> bool:
    return isinstance(value, str) and HASH_PATTERN.fullmatch(value) is not None


def _number(value: Any) -> bool:
    return type(value) in (int, float) and math.isfinite(value)


def _time(value: Any) -> bool:
    return type(value) is int and value > 0


def _blocked(*messages: str) -> list[str]:
    return [message for message in messages if message]


def _expected_gate_fields(expected_evidence: Mapping[str, Any] | None, gate: str) -> dict[str, Any]:
    if not isinstance(expected_evidence, Mapping):
        return {}
    sources = expected_evidence.get("sourceFingerprints")
    source_names = expected_evidence.get("sources")
    hashes = expected_evidence.get("expectedHashes")
    auditors = expected_evidence.get("auditors")
    if not all(isinstance(x, Mapping) for x in (sources, source_names, hashes, auditors)):
        return {}
    return {"source": source_names.get(gate), "sourceFingerprint": sources.get(gate),
            "expectedHash": hashes.get(gate), "auditor": auditors.get(gate)}


def validate_gate_receipt(receipt: Mapping[str, Any], *, expected_ledger: str,
                          expected_account: str, as_of_ms: int,
                          trusted_signers: Mapping[str, str],
                          expected_evidence: Mapping[str, Any] | None,
                          max_age_ms: int = MAX_GATE_AGE_MS) -> dict[str, Any]:
    blockers: list[str] = []
    required = ("bindingDigest", "signature", "signingAlgorithm", "gate", "accountId",
                "environment", "source", "sourceFingerprint", "shadowLedgerFingerprint",
                "auditor", "issuedAt", "observedAt", "validUntil", "expectedHash", "observedHash")
    if not isinstance(receipt, Mapping):
        return {"gate": None, "valid": False, "blockers": ["gate_receipt_not_object"]}
    missing = [key for key in required if key not in receipt]
    if missing:
        blockers.append("missing_fields:" + ",".join(missing))
    gate = receipt.get("gate")
    if gate not in GATE_IDS:
        blockers.append("unknown_gate")
    if receipt.get("accountId") != expected_account:
        blockers.append("account_mismatch")
    if receipt.get("environment") != UNIFIED_ENVIRONMENT:
        blockers.append("environment_mismatch")
    if not isinstance(receipt.get("source"), str) or not receipt.get("source", "").strip():
        blockers.append("source_missing")
    if not isinstance(receipt.get("auditor"), str) or not receipt.get("auditor", "").strip():
        blockers.append("auditor_missing")
    for key in ("sourceFingerprint", "shadowLedgerFingerprint", "bindingDigest",
                "expectedHash", "observedHash", "signature"):
        if not _hash(receipt.get(key)):
            blockers.append("invalid_hash:" + key)
    if receipt.get("shadowLedgerFingerprint") != expected_ledger:
        blockers.append("shadow_ledger_fingerprint_mismatch")
    if receipt.get("expectedHash") != receipt.get("observedHash"):
        blockers.append("observed_digest_mismatch")
    issued, observed, until = (receipt.get(k) for k in ("issuedAt", "observedAt", "validUntil"))
    if not all(_time(v) for v in (issued, observed, until)):
        blockers.append("invalid_timestamp")
    else:
        if not issued <= observed <= as_of_ms:
            blockers.append("receipt_timestamp_order_or_future")
        if not as_of_ms - observed <= max_age_ms:
            blockers.append("receipt_stale")
        if not as_of_ms < until:
            blockers.append("receipt_expired")
        if not 0 < until - issued <= MAX_GATE_VALIDITY_MS:
            blockers.append("validity_window_invalid")
    base_fields = ("gate", "accountId", "environment", "source", "sourceFingerprint",
                   "shadowLedgerFingerprint", "auditor", "issuedAt", "observedAt",
                   "validUntil", "expectedHash", "observedHash")
    payload = {key: receipt.get(key) for key in base_fields}
    if _hash(receipt.get("bindingDigest")) and digest_value(payload) != receipt["bindingDigest"]:
        blockers.append("binding_digest_mismatch")
    expected = _expected_gate_fields(expected_evidence, gate)
    if expected:
        for key in ("source", "sourceFingerprint", "expectedHash", "auditor"):
            if receipt.get(key) != expected.get(key):
                blockers.append("trusted_expected_mismatch:" + key)
    else:
        blockers.append("trusted_expected_evidence_missing")
    expected_account_value = expected_evidence.get("accountId") if isinstance(expected_evidence, Mapping) else None
    if expected_account_value != expected_account:
        blockers.append("trusted_expected_account_mismatch")
    expected_env = expected_evidence.get("environment") if isinstance(expected_evidence, Mapping) else None
    if expected_env != UNIFIED_ENVIRONMENT:
        blockers.append("trusted_expected_environment_mismatch")
    expected_ledger_value = expected_evidence.get("shadowLedgerFingerprint") if isinstance(expected_evidence, Mapping) else None
    if expected_ledger_value != expected_ledger:
        blockers.append("trusted_expected_ledger_mismatch")
    signer = receipt.get("auditor")
    key = trusted_signers.get(signer) if isinstance(trusted_signers, Mapping) and isinstance(signer, str) else None
    if not isinstance(key, str) or not key:
        blockers.append("unknown_trusted_signer")
    elif receipt.get("signingAlgorithm") != "hmac-sha256":
        blockers.append("unsupported_signature_algorithm")
    elif not _hash(receipt.get("signature")):
        blockers.append("signature_invalid")
    else:
        wanted = hmac.new(key.encode("utf-8"), _canonical(payload), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(wanted, receipt["signature"]):
            blockers.append("signature_mismatch")
    return {"gate": gate, "valid": not blockers, "blockers": sorted(set(blockers)),
            "receiptDigest": digest_value(dict(receipt))}


def evaluate_gate_set(receipts: Sequence[Mapping[str, Any]], *, expected_ledger: str,
                      expected_account: str, as_of_ms: int,
                      trusted_signers: Mapping[str, str],
                      expected_evidence: Mapping[str, Any] | None,
                      max_age_ms: int = MAX_GATE_AGE_MS) -> dict[str, Any]:
    items = [validate_gate_receipt(x, expected_ledger=expected_ledger,
                                   expected_account=expected_account, as_of_ms=as_of_ms,
                                   trusted_signers=trusted_signers,
                                   expected_evidence=expected_evidence,
                                   max_age_ms=max_age_ms) for x in receipts]
    counts = {gate: sum(1 for item in items if item["gate"] == gate) for gate in GATE_IDS}
    blockers = [b for item in items for b in item["blockers"]]
    blockers += ["missing_gate:" + g for g, n in counts.items() if n == 0]
    blockers += ["duplicate_gate:" + g for g, n in counts.items() if n > 1]
    if any(item["gate"] not in GATE_IDS for item in items):
        blockers.append("extra_gate")
    return {"allValid": not blockers, "counts": counts, "items": items,
            "blockers": sorted(set(blockers))}


def sign_gate_receipt(receipt: Mapping[str, Any], signing_key: str) -> dict[str, Any]:
    result = dict(receipt)
    base_fields = ("gate", "accountId", "environment", "source", "sourceFingerprint",
                   "shadowLedgerFingerprint", "auditor", "issuedAt", "observedAt",
                   "validUntil", "expectedHash", "observedHash")
    payload = {key: result.get(key) for key in base_fields}
    result["bindingDigest"] = digest_value(payload)
    result["signingAlgorithm"] = "hmac-sha256"
    result["signature"] = hmac.new(signing_key.encode("utf-8"), _canonical(payload), hashlib.sha256).hexdigest()
    return result


def build_gate_receipt(gate: str, ledger: str, as_of_ms: int, *, source: str,
                       source_fingerprint: str, signing_key: str,
                       auditor: str = "local-fixture-auditor",
                       issued_offset_ms: int = -60_000, observed_offset_ms: int = -10_000,
                       validity_ms: int = 600_000, observed_hash: str | None = None) -> dict[str, Any]:
    body = {
        "gate": gate, "accountId": UNIFIED_ACCOUNT_ID, "environment": UNIFIED_ENVIRONMENT,
        "source": source, "sourceFingerprint": source_fingerprint,
        "shadowLedgerFingerprint": ledger, "auditor": auditor,
        "issuedAt": as_of_ms + issued_offset_ms,
        "observedAt": as_of_ms + observed_offset_ms,
        "validUntil": as_of_ms + validity_ms, "expectedHash": ledger,
        "observedHash": observed_hash if observed_hash is not None else ledger,
    }
    signed = sign_gate_receipt(body, signing_key)
    return signed

def validate_new_shadow(shadow: Mapping[str, Any], *, expected_ledger: str,
                        as_of_ms: int, max_age_ms: int = MAX_GATE_AGE_MS) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(shadow, Mapping):
        return {"valid": False, "blockers": ["new_shadow_not_object"]}
    if shadow.get("accountId") != UNIFIED_ACCOUNT_ID:
        blockers.append("new_shadow_account_mismatch")
    if shadow.get("environment") != UNIFIED_ENVIRONMENT or shadow.get("mode") != "shadow":
        blockers.append("new_shadow_environment_or_mode_invalid")
    if shadow.get("running") is not True or shadow.get("active") is not True:
        blockers.append("new_shadow_not_active")
    if shadow.get("writeEnabled") is not True or shadow.get("paused") is not False:
        blockers.append("new_shadow_writer_unavailable")
    if shadow.get("error") is not None:
        blockers.append("new_shadow_has_error")
    if shadow.get("writerCount") != 1 or shadow.get("reconciled") is not True:
        blockers.append("new_shadow_writer_or_reconciliation_invalid")
    if not _number(shadow.get("initialCapital")) or float(shadow["initialCapital"]) != 200.0:
        blockers.append("new_shadow_capital_not_200")
    if shadow.get("leverageConsistentByProduct") is not True:
        blockers.append("new_shadow_leverage_policy_invalid")
    if shadow.get("ledgerFingerprint") != expected_ledger:
        blockers.append("new_shadow_ledger_mismatch")
    observed = shadow.get("observedAt")
    if not _time(observed) or not 0 <= as_of_ms - observed <= max_age_ms:
        blockers.append("new_shadow_snapshot_stale_or_invalid")
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "digest": digest_value(dict(shadow))}


def validate_pre_runtime(runtime: Mapping[str, Any], *, expected_ledger: str,
                         as_of_ms: int) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(runtime, Mapping):
        return {"valid": False, "blockers": ["pre_runtime_not_object"]}
    shadows = runtime.get("unifiedShadows")
    if not isinstance(shadows, list) or len(shadows) != 1:
        blockers.append("expected_exactly_one_unified_shadow_before_cutover")
    elif not isinstance(shadows[0], Mapping):
        blockers.append("invalid_unified_shadow_runtime")
    else:
        shadow = shadows[0]
        if shadow.get("accountId") != UNIFIED_ACCOUNT_ID or shadow.get("environment") != UNIFIED_ENVIRONMENT:
            blockers.append("pre_shadow_identity_mismatch")
        if shadow.get("mode") != "shadow":
            blockers.append("pre_shadow_mode_invalid")
        if not _time(shadow.get("observedAt")) or not 0 <= as_of_ms - shadow["observedAt"] <= MAX_GATE_AGE_MS:
            blockers.append("pre_shadow_observed_at_stale_or_invalid")
        if shadow.get("running") is not True or shadow.get("writeEnabled") is not True or shadow.get("active") is not True:
            blockers.append("pre_shadow_not_active_writer")
        if shadow.get("writerCount") != 1 or shadow.get("reconciled") is not True:
            blockers.append("pre_shadow_writer_or_reconciliation_invalid")
        if shadow.get("ledgerFingerprint") != expected_ledger:
            blockers.append("pre_shadow_ledger_mismatch")
        if shadow.get("paused") is not False or shadow.get("error") is not None:
            blockers.append("pre_shadow_paused_or_error")
        if not isinstance(shadow.get("initialCapital"), (int, float)) or float(shadow["initialCapital"]) != 200.0:
            blockers.append("pre_shadow_capital_not_200")
        if shadow.get("leverageConsistentByProduct") is not True:
            blockers.append("pre_shadow_leverage_policy_invalid")
    if not _time(runtime.get("observedAt")) or not 0 <= as_of_ms - runtime["observedAt"] <= MAX_GATE_AGE_MS:
        blockers.append("pre_runtime_observed_at_stale_or_invalid")
    legacy = runtime.get("legacyUnits")
    if not isinstance(legacy, list):
        blockers.append("legacy_runtime_not_list")
        legacy = []
    ids = [x.get("unitId") for x in legacy if isinstance(x, Mapping)]
    if set(ids) != set(LEGACY_UNITS) or len(ids) != len(LEGACY_UNITS):
        blockers.append("legacy_runtime_identity_set_mismatch")
    for item in legacy:
        if not isinstance(item, Mapping):
            blockers.append("legacy_runtime_item_invalid")
            continue
        if item.get("writeEnabled") is not True or item.get("running") is not True:
            blockers.append("legacy_writer_not_active_before_cutover:" + str(item.get("unitId")))
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "digest": digest_value(dict(runtime))}

def build_account_history(unit_id: str, frozen_at: int) -> dict[str, Any]:
    start = frozen_at - 120_000
    order_id = "fixture-order-" + unit_id
    fill_id = "fixture-fill-" + unit_id
    current = 200.0 + (LEGACY_UNITS.index(unit_id) * 0.01)
    history: dict[str, Any] = {
        "historyWindowStart": start,
        "initialPrincipalUsdt": 200.0,
        "currentBalanceUsdt": current,
        "positions": [{"symbol": "BTC-USDT-SWAP", "side": "flat", "quantity": 0.0,
                       "entryPrice": 20000.0, "timestamp": frozen_at - 1_000}],
        "orders": [{"orderId": order_id, "symbol": "BTC-USDT-SWAP", "side": "buy",
                    "quantity": 0.01, "status": "filled", "createdAt": frozen_at - 20_000}],
        "fills": [{"orderId": order_id, "fillId": fill_id, "symbol": "BTC-USDT-SWAP",
                   "side": "buy", "quantity": 0.01, "price": 20000.0,
                   "filledAt": frozen_at - 19_000}],
        "fees": [{"feeId": "fixture-fee-" + unit_id, "fillId": fill_id,
                  "orderId": order_id, "kind": "taker", "amount": 0.01,
                  "timestamp": frozen_at - 19_000}],
        "slippage": [{"fillId": fill_id, "reference": "arrival_price",
                      "referencePrice": 20000.1, "amount": 0.001,
                      "timestamp": frozen_at - 19_000}],
        "funding": [{"symbol": "BTC-USDT-SWAP", "side": "long", "amount": 0.0,
                     "settledAt": frozen_at - 10_000}],
        "strategyFreezeFingerprint": digest_value({"freeze": unit_id, "v": 1}),
        "sourceFingerprint": digest_value({"source": unit_id, "v": 1}),
        "signals": [{"signalId": "fixture-signal-" + unit_id, "side": "buy",
                     "timestamp": frozen_at - 30_000, "version": "1"}],
        "equityCurve": [{"at": start, "equity": 200.0},
                        {"at": frozen_at - 1_000, "equity": current}],
        "gaps": [{"start": frozen_at - 25_000, "end": frozen_at - 24_000,
                  "reason": "fixture_recorded"}],
        "nextAdjustmentAt": {"at": frozen_at + 86_400_000, "schedule": "weekly"},
        "semanticCounts": {},
    }
    history["semanticCounts"] = {name: len(history[name]) for name in ARCHIVE_ACCOUNT_LISTS}
    history["semanticDigest"] = digest_value({k: history[k] for k in ARCHIVE_ACCOUNT_REQUIRED if k != "semanticDigest"})
    return history


def validate_account_history(history: Mapping[str, Any], *, frozen_at: int) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(history, Mapping):
        return {"valid": False, "blockers": ["account_history_not_object"]}
    missing = [key for key in ARCHIVE_ACCOUNT_REQUIRED if key not in history]
    if missing:
        blockers.append("account_history_missing_fields:" + ",".join(missing))
    window_start = history.get("historyWindowStart")
    if not _time(window_start) or not window_start < frozen_at:
        blockers.append("account_history_window_invalid")
        window_start = frozen_at - MAX_ARCHIVE_AGE_MS
    def valid_time(value: Any) -> bool:
        return _time(value) and window_start <= value <= frozen_at
    def nonempty_text(value: Any) -> bool:
        return isinstance(value, str) and bool(value.strip())
    if not _number(history.get("initialPrincipalUsdt")) or history.get("initialPrincipalUsdt", 0) <= 0:
        blockers.append("account_initial_principal_invalid")
    if not _number(history.get("currentBalanceUsdt")):
        blockers.append("account_current_balance_invalid")
    if not _hash(history.get("strategyFreezeFingerprint")) or not _hash(history.get("sourceFingerprint")):
        blockers.append("account_freeze_or_source_fingerprint_invalid")
    next_adj = history.get("nextAdjustmentAt")
    if not (isinstance(next_adj, Mapping) and _time(next_adj.get("at")) and next_adj.get("at") > frozen_at
            and nonempty_text(next_adj.get("schedule"))):
        blockers.append("account_next_adjustment_invalid")
    counts = history.get("semanticCounts")
    if not isinstance(counts, Mapping) or set(counts) != set(ARCHIVE_ACCOUNT_LISTS):
        blockers.append("account_semantic_counts_invalid")
    for name in ARCHIVE_ACCOUNT_LISTS:
        value = history.get(name)
        if not isinstance(value, list) or len(value) == 0 or any(not isinstance(x, Mapping) or not x for x in value):
            blockers.append("account_history_list_empty_or_invalid:" + name)
            continue
        if isinstance(counts, Mapping) and counts.get(name) != len(value):
            blockers.append("account_history_count_mismatch:" + name)
    orders = history.get("orders") if isinstance(history.get("orders"), list) else []
    fills = history.get("fills") if isinstance(history.get("fills"), list) else []
    order_map = {}
    for item in orders:
        if not isinstance(item, Mapping): continue
        order_id = item.get("orderId")
        if any(key not in item for key in ("orderId","symbol","side","quantity","status","createdAt")):
            blockers.append("order_record_missing_fields")
            continue
        if (not nonempty_text(order_id) or order_id in order_map or not nonempty_text(item.get("symbol"))
                or item.get("side") not in ("buy","sell") or not _number(item.get("quantity")) or item.get("quantity", 0) <= 0
                or item.get("status") not in ("new","partially_filled","filled","canceled","rejected")
                or not valid_time(item.get("createdAt"))):
            blockers.append("order_record_invalid:" + str(order_id))
            continue
        order_map[order_id] = item
    fill_map = {}
    filled_by_order: dict[str, float] = {}
    for item in fills:
        if not isinstance(item, Mapping): continue
        fill_id = item.get("fillId"); order_id = item.get("orderId")
        if any(key not in item for key in ("orderId","fillId","symbol","side","quantity","price","filledAt")):
            blockers.append("fill_record_missing_fields")
            continue
        if (not nonempty_text(fill_id) or fill_id in fill_map or order_id not in order_map
                or not nonempty_text(item.get("symbol")) or item.get("side") not in ("buy","sell")
                or not _number(item.get("quantity")) or item.get("quantity", 0) <= 0
                or not _number(item.get("price")) or item.get("price", 0) <= 0
                or not valid_time(item.get("filledAt"))):
            blockers.append("fill_record_invalid_or_orphan:" + str(fill_id))
            continue
        order = order_map[order_id]
        if item.get("symbol") != order.get("symbol") or item.get("side") != order.get("side"):
            blockers.append("fill_order_identity_mismatch:" + fill_id)
        if not _time(order.get("createdAt")) or item["filledAt"] < order["createdAt"]:
            blockers.append("fill_before_order:" + fill_id)
        filled_by_order[order_id] = filled_by_order.get(order_id, 0.0) + item["quantity"]
        fill_map[fill_id] = item
    for order_id, order in order_map.items():
        total = filled_by_order.get(order_id, 0.0)
        if total > order["quantity"] + 1e-12:
            blockers.append("order_overfilled:" + order_id)
        if order["status"] == "filled" and abs(total - order["quantity"]) > 1e-12:
            blockers.append("filled_order_quantity_mismatch:" + order_id)
        if order["status"] in ("new", "canceled", "rejected") and total > 1e-12:
            blockers.append("unfilled_order_has_fills:" + order_id)
        if order["status"] == "partially_filled" and not (0 < total < order["quantity"]):
            blockers.append("partially_filled_order_quantity_invalid:" + order_id)
    for item in history.get("positions", []) if isinstance(history.get("positions"), list) else []:
        if not isinstance(item, Mapping): continue
        if any(key not in item for key in ("symbol","side","quantity","entryPrice","timestamp")):
            blockers.append("position_record_missing_fields")
        elif (not nonempty_text(item.get("symbol")) or item.get("side") not in ("long","short","flat")
              or not _number(item.get("quantity")) or item.get("quantity", -1) < 0
              or not _number(item.get("entryPrice")) or item.get("entryPrice", 0) <= 0
              or not valid_time(item.get("timestamp"))):
            blockers.append("position_record_invalid")
    for item in history.get("fees", []) if isinstance(history.get("fees"), list) else []:
        if not isinstance(item, Mapping): continue
        fill_ref, order_ref = item.get("fillId"), item.get("orderId")
        if any(key not in item for key in ("feeId","kind","amount","timestamp")):
            blockers.append("fee_record_missing_fields")
        elif (not nonempty_text(item.get("feeId")) or item.get("kind") not in ("maker","taker","other")
              or not _number(item.get("amount")) or item.get("amount", -1) < 0
              or not valid_time(item.get("timestamp")) or (not nonempty_text(fill_ref) and not nonempty_text(order_ref))
              or (fill_ref is not None and fill_ref not in fill_map) or (order_ref is not None and order_ref not in order_map)):
            blockers.append("fee_record_invalid_or_orphan")
    for item in history.get("slippage", []) if isinstance(history.get("slippage"), list) else []:
        if not isinstance(item, Mapping): continue
        if any(key not in item for key in ("reference","fillId","amount","timestamp")):
            blockers.append("slippage_record_missing_fields")
        elif (not nonempty_text(item.get("reference")) or item.get("fillId") not in fill_map
              or not _number(item.get("amount")) or item.get("amount", -1) < 0
              or not _number(item.get("referencePrice")) or item.get("referencePrice", 0) <= 0
              or not valid_time(item.get("timestamp"))):
            blockers.append("slippage_record_invalid_or_orphan")
    for item in history.get("funding", []) if isinstance(history.get("funding"), list) else []:
        if not isinstance(item, Mapping): continue
        if any(key not in item for key in ("symbol","side","amount","settledAt")):
            blockers.append("funding_record_missing_fields")
        elif (not nonempty_text(item.get("symbol")) or item.get("side") not in ("long","short")
              or not _number(item.get("amount")) or not valid_time(item.get("settledAt"))):
            blockers.append("funding_record_invalid")
    signal_ids = set()
    for item in history.get("signals", []) if isinstance(history.get("signals"), list) else []:
        if not isinstance(item, Mapping): continue
        sid = item.get("signalId")
        if any(key not in item for key in ("signalId","side","timestamp","version")):
            blockers.append("signal_record_missing_fields")
        elif (not nonempty_text(sid) or sid in signal_ids or item.get("side") not in ("buy","sell","long","short","flat")
              or not valid_time(item.get("timestamp")) or not nonempty_text(item.get("version"))):
            blockers.append("signal_record_invalid")
        else:
            signal_ids.add(sid)
    curve = history.get("equityCurve") if isinstance(history.get("equityCurve"), list) else []
    curve_times = []
    for item in curve:
        if not isinstance(item, Mapping): continue
        if any(key not in item for key in ("at","equity")) or not valid_time(item.get("at")) or not _number(item.get("equity")):
            blockers.append("equity_curve_record_invalid")
        else:
            curve_times.append(item["at"])
    if curve_times:
        if curve_times != sorted(curve_times) or len(curve_times) != len(set(curve_times)):
            blockers.append("equity_curve_time_order_invalid")
        if not _number(curve[0].get("equity")) or abs(curve[0]["equity"] - history.get("initialPrincipalUsdt", float("nan"))) > 1e-9:
            blockers.append("equity_curve_start_balance_mismatch")
        if not _number(curve[-1].get("equity")) or abs(curve[-1]["equity"] - history.get("currentBalanceUsdt", float("nan"))) > 1e-9:
            blockers.append("equity_curve_end_balance_mismatch")
    for item in history.get("gaps", []) if isinstance(history.get("gaps"), list) else []:
        if not isinstance(item, Mapping): continue
        if any(key not in item for key in ("start","end","reason")):
            blockers.append("gap_record_missing_fields")
        elif (not valid_time(item.get("start")) or not valid_time(item.get("end"))
              or item["start"] >= item["end"] or not nonempty_text(item.get("reason"))):
            blockers.append("gap_record_invalid")
    required_digest = digest_value({k: history.get(k) for k in ARCHIVE_ACCOUNT_REQUIRED if k != "semanticDigest"})
    if not _hash(history.get("semanticDigest")) or history.get("semanticDigest") != required_digest:
        blockers.append("account_semantic_digest_mismatch")
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "semanticDigest": history.get("semanticDigest")}


def sign_expected_archive(expected: Mapping[str, Any], signing_key: str) -> dict[str, Any]:
    result = copy.deepcopy(dict(expected))
    result.pop("rootSignature", None)
    body = {key: result.get(key) for key in (
        "archiveId", "accountId", "shadowLedgerFingerprint", "issuedAt", "frozenAt",
        "validUntil", "maxAgeMs", "expectedEntries", "rootSigner", "rootProtocol")}
    result["manifestDigest"] = digest_value(body)
    result["rootSignature"] = hmac.new(signing_key.encode("utf-8"), _canonical(body), hashlib.sha256).hexdigest()
    return result

def build_expected_archive(*, archive_id: str, account_id: str, issued_at: int,
                           frozen_at: int, valid_until: int, ledger_fingerprint: str,
                           root_signing_key: str,
                           root_signer: str = "local-fixture-archive-root",
                           hashes: Mapping[str, str] | None = None) -> dict[str, Any]:
    _require(_hash(ledger_fingerprint), "expected archive ledger fingerprint invalid")
    _require(isinstance(root_signing_key, str) and bool(root_signing_key), "archive root signing key required")
    hashes = hashes or {}
    entries = []
    for entry_id, kind, relative in ARCHIVE_ENTRIES:
        if entry_id in hashes:
            sha = hashes[entry_id]
        elif kind == "account":
            sha = digest_value(build_account_history(entry_id, frozen_at))
        else:
            sha = digest_value({"entryId": entry_id, "archiveId": archive_id, "kind": kind})
        entries.append({"entryId": entry_id, "kind": kind, "relativePath": relative,
                        "sha256": sha, "size": 2048 + len(entry_id), "required": True})
    body = {"archiveId": archive_id, "accountId": account_id,
            "shadowLedgerFingerprint": ledger_fingerprint, "issuedAt": issued_at,
            "frozenAt": frozen_at, "validUntil": valid_until,
            "maxAgeMs": MAX_ARCHIVE_AGE_MS, "expectedEntries": entries,
            "rootSigner": root_signer, "rootProtocol": "hmac-sha256"}
    expected = dict(body)
    expected["manifestDigest"] = digest_value(body)
    expected["rootSignature"] = hmac.new(root_signing_key.encode("utf-8"), _canonical(body),
                                         hashlib.sha256).hexdigest()
    return expected


def build_observed_archive(expected: Mapping[str, Any], *, observed_at: int) -> dict[str, Any]:
    entries = []
    for entry in expected["expectedEntries"]:
        item = {key: entry[key] for key in ("entryId", "kind", "relativePath", "sha256", "size")}
        item.update({"modifiedAt": expected["frozenAt"], "immutable": True})
        if entry["kind"] == "account":
            item["history"] = build_account_history(entry["entryId"], expected["frozenAt"])
        entries.append(item)
    monitor = next(x["sha256"] for x in entries if x["entryId"] == "monitor-snapshot")
    return {"archiveId": expected["archiveId"], "accountId": expected["accountId"],
            "shadowLedgerFingerprint": expected["shadowLedgerFingerprint"],
            "frozenAt": expected["frozenAt"], "observedAt": observed_at, "immutable": True,
            "manifestDigest": expected["manifestDigest"], "rootSigner": expected["rootSigner"],
            "rootSignature": expected["rootSignature"], "monitorSnapshotDigest": monitor,
            "entries": entries}


def validate_archive(expected: Mapping[str, Any], observed: Mapping[str, Any], *,
                     expected_ledger: str, as_of_ms: int,
                     trusted_root_signers: Mapping[str, str],
                     required_account: str = UNIFIED_ACCOUNT_ID) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(expected, Mapping) or not isinstance(observed, Mapping):
        return {"valid": False, "blockers": ["archive_document_not_object"]}
    spec = expected.get("expectedEntries")
    actual = observed.get("entries")
    if not isinstance(spec, list) or not isinstance(actual, list):
        return {"valid": False, "blockers": ["archive_entries_not_list"]}
    root_body = {k: expected.get(k) for k in (
        "archiveId", "accountId", "shadowLedgerFingerprint", "issuedAt", "frozenAt",
        "validUntil", "maxAgeMs", "expectedEntries", "rootSigner", "rootProtocol")}
    if expected.get("rootProtocol") != "hmac-sha256":
        blockers.append("archive_root_signature_protocol_invalid")
    if expected.get("manifestDigest") != digest_value(root_body):
        blockers.append("expected_manifest_digest_mismatch")
    signer = expected.get("rootSigner")
    root_key = trusted_root_signers.get(signer) if isinstance(trusted_root_signers, Mapping) and isinstance(signer, str) else None
    if not isinstance(root_key, str) or not root_key:
        blockers.append("unknown_trusted_archive_root")
    elif not _hash(expected.get("rootSignature")):
        blockers.append("archive_root_signature_invalid")
    else:
        wanted = hmac.new(root_key.encode("utf-8"), _canonical(root_body), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(wanted, expected["rootSignature"]):
            blockers.append("archive_root_signature_mismatch")
    if observed.get("rootSigner") != expected.get("rootSigner") or observed.get("rootSignature") != expected.get("rootSignature"):
        blockers.append("observed_archive_root_receipt_mismatch")
    if observed.get("manifestDigest") != expected.get("manifestDigest"):
        blockers.append("observed_manifest_digest_mismatch")
    if expected.get("accountId") != required_account or observed.get("accountId") != required_account:
        blockers.append("archive_account_mismatch")
    if expected.get("shadowLedgerFingerprint") != expected_ledger or observed.get("shadowLedgerFingerprint") != expected_ledger:
        blockers.append("archive_shadow_ledger_fingerprint_mismatch")
    if not isinstance(observed.get("archiveId"), str) or observed.get("archiveId") != expected.get("archiveId"):
        blockers.append("archive_id_mismatch")
    issued, frozen, until = expected.get("issuedAt"), expected.get("frozenAt"), expected.get("validUntil")
    observed_at = observed.get("observedAt")
    if observed.get("frozenAt") != frozen:
        blockers.append("observed_frozen_at_mismatch")
    if not all(_time(x) for x in (issued, frozen, until, observed_at)):
        blockers.append("archive_timestamp_invalid")
    else:
        if not issued <= frozen <= observed_at <= as_of_ms:
            blockers.append("archive_timestamp_order_invalid")
        if not as_of_ms < until:
            blockers.append("archive_manifest_expired")
        max_age = expected.get("maxAgeMs")
        if type(max_age) is not int or not 0 < max_age <= MAX_ARCHIVE_AGE_MS:
            blockers.append("archive_max_age_policy_invalid")
        elif as_of_ms - observed_at > max_age:
            blockers.append("archive_observation_stale")
    if observed.get("immutable") is not True:
        blockers.append("archive_marked_mutable")
    expected_ids = [x.get("entryId") if isinstance(x, Mapping) else None for x in spec]
    actual_ids = [x.get("entryId") if isinstance(x, Mapping) else None for x in actual]
    required_ids = [entry_id for entry_id, _, _ in ARCHIVE_ENTRIES]
    if expected_ids != required_ids:
        blockers.append("expected_archive_identity_set_mismatch")
    expected_paths = [x.get("relativePath") for x in spec if isinstance(x, Mapping)]
    actual_paths = [x.get("relativePath") for x in actual if isinstance(x, Mapping)]
    if len(expected_paths) != len(set(expected_paths)) or len(actual_paths) != len(set(actual_paths)):
        blockers.append("duplicate_archive_relative_path")
    if set(expected_paths) != {relative for _, _, relative in ARCHIVE_ENTRIES}:
        blockers.append("expected_archive_paths_not_unique_expected_layout")
    if len(actual_ids) != len(set(actual_ids)):
        blockers.append("duplicate_archive_identity")
    if set(actual_ids) != set(expected_ids):
        missing = sorted(set(expected_ids) - set(actual_ids), key=str)
        extra = sorted(set(actual_ids) - set(expected_ids), key=str)
        if missing:
            blockers.append("missing_archive_entries:" + ",".join(map(str, missing)))
        if extra:
            blockers.append("extra_archive_entries:" + ",".join(map(str, extra)))
    expected_map = {x.get("entryId"): x for x in spec if isinstance(x, Mapping)}
    for item in spec:
        if (not isinstance(item, Mapping) or not _hash(item.get("sha256")) or
                type(item.get("size")) is not int or item.get("size", 0) <= 0 or item.get("required") is not True):
            blockers.append("expected_archive_entry_spec_invalid")
    for item in actual:
        if (not isinstance(item, Mapping) or not _hash(item.get("sha256")) or
                type(item.get("size")) is not int or item.get("size", 0) <= 0):
            blockers.append("observed_archive_entry_spec_invalid")
    base_account_id = "accounts/" + "{}" + ".json"
    for item in actual:
        if not isinstance(item, Mapping):
            blockers.append("archive_entry_invalid")
            continue
        entry_id = item.get("entryId")
        target = expected_map.get(entry_id)
        if target is None:
            continue
        for key in ("kind", "relativePath", "sha256", "size"):
            if item.get(key) != target.get(key):
                blockers.append("archive_entry_field_mismatch:" + str(entry_id) + ":" + key)
        if item.get("immutable") is not True:
            blockers.append("archive_entry_mutable:" + str(entry_id))
        if not _time(item.get("modifiedAt")) or not issued <= item["modifiedAt"] <= frozen:
            blockers.append("archive_entry_modified_after_freeze:" + str(entry_id))
        if target.get("kind") == "account":
            if target.get("relativePath") != base_account_id.format(entry_id):
                blockers.append("account_archive_path_alias:" + str(entry_id))
            history = validate_account_history(item.get("history"), frozen_at=frozen)
            if not history["valid"]:
                blockers.extend("account_history:" + str(entry_id) + ":" + b for b in history["blockers"])
            elif digest_value(item.get("history")) != target.get("sha256"):
                blockers.append("account_history_hash_mismatch:" + str(entry_id))
    monitor_expected = next((x.get("sha256") for x in spec
                             if isinstance(x, Mapping) and x.get("entryId") == "monitor-snapshot"), None)
    if not _hash(expected_ledger):
        blockers.append("expected_ledger_fingerprint_invalid")
    if observed.get("monitorSnapshotDigest") != monitor_expected:
        blockers.append("monitor_snapshot_digest_mismatch")
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "manifestDigest": expected.get("manifestDigest"),
            "archiveDigest": digest_value(dict(observed))}

def build_runtime_after(as_of_ms: int, ledger: str, *, observed_at: int | None = None) -> dict[str, Any]:
    return {
        "observedAt": observed_at if observed_at is not None else as_of_ms - 5_000,
        "unifiedShadows": [{
            "accountId": UNIFIED_ACCOUNT_ID, "environment": UNIFIED_ENVIRONMENT,
            "mode": "shadow", "running": True, "writeEnabled": True, "writerCount": 1,
            "ledgerFingerprint": ledger, "reconciled": True, "active": True,
        }],
        "legacyUnits": [
            {"unitId": unit, "running": False, "writeEnabled": False,
             "state": RUNTIME_STATES[unit], "archiveOnly": True}
            for unit in LEGACY_UNITS
        ],
        "archiveServices": [
            {"serviceId": service, "running": True, "archiveMode": True,
             "readOnly": True, "writeEnabled": False}
            for service in ARCHIVE_SERVICES
        ],
    }


def validate_runtime_after(runtime: Mapping[str, Any], *, expected_ledger: str,
                           as_of_ms: int) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(runtime, Mapping):
        return {"valid": False, "blockers": ["post_runtime_not_object"]}
    if not _time(runtime.get("observedAt")) or not 0 <= as_of_ms - runtime["observedAt"] <= MAX_GATE_AGE_MS:
        blockers.append("post_runtime_observed_at_stale_or_invalid")
    shadows = runtime.get("unifiedShadows")
    if not isinstance(shadows, list) or len(shadows) != 1:
        blockers.append("expected_exactly_one_unified_shadow_after_cutover")
        shadows = shadows if isinstance(shadows, list) else []
    active_writers = []
    for item in shadows:
        if not isinstance(item, Mapping):
            blockers.append("unified_shadow_runtime_item_invalid")
            continue
        if item.get("running") is True and item.get("writeEnabled") is True:
            active_writers.append(item)
        if item.get("accountId") != UNIFIED_ACCOUNT_ID or item.get("environment") != UNIFIED_ENVIRONMENT:
            blockers.append("unified_shadow_identity_mismatch")
        if item.get("mode") != "shadow" or item.get("writeEnabled") is not True or item.get("running") is not True:
            blockers.append("unified_shadow_not_active_writer")
        if item.get("writerCount") != 1 or item.get("reconciled") is not True or item.get("active") is not True:
            blockers.append("unified_shadow_writer_or_state_invalid")
        if item.get("ledgerFingerprint") != expected_ledger:
            blockers.append("unified_shadow_ledger_mismatch")
    if len(active_writers) != 1:
        blockers.append("writer_count_not_exactly_one")
    legacy = runtime.get("legacyUnits")
    if not isinstance(legacy, list):
        blockers.append("legacy_runtime_not_list")
        legacy = []
    ids = [x.get("unitId") for x in legacy if isinstance(x, Mapping)]
    if set(ids) != set(LEGACY_UNITS) or len(ids) != len(LEGACY_UNITS):
        blockers.append("legacy_runtime_identity_set_mismatch")
    for item in legacy:
        if not isinstance(item, Mapping):
            blockers.append("legacy_runtime_item_invalid")
            continue
        unit = item.get("unitId")
        if item.get("running") is not False or item.get("writeEnabled") is not False:
            blockers.append("legacy_writer_still_enabled:" + str(unit))
        if item.get("state") != RUNTIME_STATES.get(unit):
            blockers.append("legacy_runtime_state_mismatch:" + str(unit))
        if item.get("archiveOnly") is not True:
            blockers.append("legacy_runtime_not_archive_only:" + str(unit))
    services = runtime.get("archiveServices")
    if not isinstance(services, list):
        blockers.append("archive_services_not_list")
        services = []
    sids = [x.get("serviceId") for x in services if isinstance(x, Mapping)]
    if set(sids) != set(ARCHIVE_SERVICES) or len(sids) != len(ARCHIVE_SERVICES):
        blockers.append("archive_service_identity_set_mismatch")
    for item in services:
        if not isinstance(item, Mapping):
            blockers.append("archive_service_item_invalid")
            continue
        if not (item.get("running") is True and item.get("archiveMode") is True and
                item.get("readOnly") is True and item.get("writeEnabled") is False):
            blockers.append("archive_service_not_read_only:" + str(item.get("serviceId")))
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "runtimeDigest": digest_value(dict(runtime)),
            "activeUnifiedWriterCount": len(active_writers)}


def build_disposition_records(as_of_ms: int, archive_digest: str, *, recorded_at: int | None = None) -> list[dict[str, Any]]:
    records = []
    for index, unit in enumerate(LEGACY_UNITS):
        body = {"unitId": unit, "disposition": DISPOSITIONS[unit],
                "independentRunActive": False, "writeEnabled": False,
                "recordedAt": (recorded_at if recorded_at is not None else as_of_ms - 30_000) + index,
                "archiveEntryId": unit, "archiveDigest": archive_digest,
                "effective": True, "preservedHistory": True}
        body["receiptDigest"] = digest_value(body)
        records.append(body)
    return records


def validate_dispositions(records: Sequence[Mapping[str, Any]], *, expected_archive_digest: str,
                          as_of_ms: int) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(records, Sequence) or isinstance(records, (str, bytes)):
        return {"valid": False, "blockers": ["dispositions_not_list"]}
    ids = [x.get("unitId") for x in records if isinstance(x, Mapping)]
    if len(ids) != len(set(ids)):
        blockers.append("duplicate_disposition_identity")
    if set(ids) != set(LEGACY_UNITS) or len(ids) != len(LEGACY_UNITS):
        blockers.append("disposition_identity_set_mismatch")
    for item in records:
        if not isinstance(item, Mapping):
            blockers.append("disposition_item_invalid")
            continue
        unit = item.get("unitId")
        if item.get("disposition") != DISPOSITIONS.get(unit):
            blockers.append("disposition_mismatch:" + str(unit))
        if item.get("independentRunActive") is not False or item.get("writeEnabled") is not False:
            blockers.append("disposition_keeps_writer_active:" + str(unit))
        if item.get("preservedHistory") is not True or item.get("effective") is not True:
            blockers.append("disposition_history_or_effect_invalid:" + str(unit))
        if item.get("archiveEntryId") != unit:
            blockers.append("disposition_archive_entry_mismatch:" + str(unit))
        if item.get("archiveDigest") != expected_archive_digest:
            blockers.append("disposition_archive_digest_mismatch:" + str(unit))
        if not _time(item.get("recordedAt")) or not 0 <= as_of_ms - item["recordedAt"] <= MAX_ARCHIVE_AGE_MS:
            blockers.append("disposition_timestamp_invalid:" + str(unit))
        body = {k: v for k, v in item.items() if k != "receiptDigest"}
        if not _hash(item.get("receiptDigest")) or digest_value(body) != item["receiptDigest"]:
            blockers.append("disposition_receipt_digest_mismatch:" + str(unit))
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "dispositionsDigest": digest_value(list(records))}


def plan_migration(context: Mapping[str, Any], *, as_of_ms: int,
                   trusted_signers: Mapping[str, str],
                   trusted_root_signers: Mapping[str, str]) -> dict[str, Any]:
    blockers: list[str] = []
    ledger = context.get("expectedLedgerFingerprint")
    if not _hash(ledger):
        blockers.append("expected_ledger_fingerprint_invalid")
        ledger = "0" * 64
    shadow = validate_new_shadow(context.get("newShadow"), expected_ledger=ledger, as_of_ms=as_of_ms)
    pre = validate_pre_runtime(context.get("runtimeBefore"), expected_ledger=ledger, as_of_ms=as_of_ms)
    preflight = validate_preflight_snapshot(context.get("preflightSnapshot"), as_of_ms=as_of_ms)
    gates = evaluate_gate_set(context.get("gateReceipts", []), expected_ledger=ledger,
                              expected_account=UNIFIED_ACCOUNT_ID, as_of_ms=as_of_ms,
                              trusted_signers=trusted_signers,
                              expected_evidence=context.get("expectedEvidence"))
    blockers += preflight["blockers"] + shadow["blockers"] + pre["blockers"] + gates["blockers"]
    expected_archive = context.get("expectedArchive")
    if not isinstance(expected_archive, Mapping):
        blockers.append("expected_archive_missing")
    else:
        spec = expected_archive.get("expectedEntries")
        if not isinstance(spec, list) or [x.get("entryId") for x in spec if isinstance(x, Mapping)] != [x[0] for x in ARCHIVE_ENTRIES]:
            blockers.append("expected_archive_identity_spec_invalid")
        else:
            body = {k: expected_archive.get(k) for k in
                    ("archiveId","accountId","shadowLedgerFingerprint","issuedAt","frozenAt","validUntil","maxAgeMs","expectedEntries","rootSigner","rootProtocol")}
            if expected_archive.get("manifestDigest") != digest_value(body):
                blockers.append("expected_archive_manifest_digest_invalid")
            root_key = trusted_root_signers.get(expected_archive.get("rootSigner")) if isinstance(trusted_root_signers, Mapping) else None
            if expected_archive.get("rootProtocol") != "hmac-sha256" or not isinstance(root_key, str) or not root_key:
                blockers.append("expected_archive_trusted_root_missing")
            elif not _hash(expected_archive.get("rootSignature")) or not hmac.compare_digest(hmac.new(root_key.encode("utf-8"), _canonical(body), hashlib.sha256).hexdigest(), expected_archive["rootSignature"]):
                blockers.append("expected_archive_root_signature_mismatch")
            if expected_archive.get("accountId") != UNIFIED_ACCOUNT_ID:
                blockers.append("expected_archive_account_invalid")
            if expected_archive.get("shadowLedgerFingerprint") != ledger:
                blockers.append("expected_archive_ledger_binding_invalid")
            for index, (entry_id, kind, relative) in enumerate(ARCHIVE_ENTRIES):
                entry = spec[index]
                if (entry.get("kind") != kind or entry.get("relativePath") != relative or
                        not _hash(entry.get("sha256")) or type(entry.get("size")) is not int or entry.get("size", 0) <= 0 or entry.get("required") is not True):
                    blockers.append("expected_archive_entry_spec_invalid:" + entry_id)
            issued, frozen, until = (expected_archive.get(k) for k in ("issuedAt","frozenAt","validUntil"))
            if not all(_time(x) for x in (issued, frozen, until)) or not issued <= frozen <= as_of_ms < until:
                blockers.append("expected_archive_timestamps_invalid")
    allowed = not blockers
    plan = [{"order": i + 1, "phase": phase, "kind": "write" if phase in WRITE_PHASES else "read",
             "executed": False, "status": "planned" if allowed else "blocked"}
            for i, phase in enumerate(PHASE_ORDER)]
    return {"allowMigrationWrites": allowed, "blockers": sorted(set(blockers)),
            "plan": plan, "gateSummary": gates, "shadow": shadow, "preRuntime": pre}


COMPLETION_ACTION_COUNT = 27


def build_preflight_snapshot(as_of_ms: int) -> dict[str, Any]:
    body = {
        "snapshotId": "preflight-" + digest_value({"fixture": "preflight", "at": as_of_ms})[:16],
        "observedAt": as_of_ms - 128_000,
        "unifiedAccountId": UNIFIED_ACCOUNT_ID,
        "servicesHealthy": True,
        "singleWriterLockHeld": True,
        "noActiveMigration": True,
        "backupHealthy": True,
        "diskFreeBytes": 50 * 1024 ** 3,
        "passed": True,
    }
    body["snapshotDigest"] = digest_value(body)
    return body


def validate_preflight_snapshot(snapshot: Mapping[str, Any], *, as_of_ms: int) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(snapshot, Mapping):
        return {"valid": False, "blockers": ["preflight_snapshot_missing"], "digest": None}
    required = ("snapshotId", "observedAt", "unifiedAccountId", "servicesHealthy",
                "singleWriterLockHeld", "noActiveMigration", "backupHealthy",
                "diskFreeBytes", "passed", "snapshotDigest")
    if any(key not in snapshot for key in required):
        blockers.append("preflight_snapshot_missing_fields")
    if snapshot.get("unifiedAccountId") != UNIFIED_ACCOUNT_ID:
        blockers.append("preflight_account_mismatch")
    for key in ("servicesHealthy", "singleWriterLockHeld", "noActiveMigration", "backupHealthy", "passed"):
        if snapshot.get(key) is not True:
            blockers.append("preflight_check_failed:" + key)
    if not _number(snapshot.get("diskFreeBytes")) or snapshot.get("diskFreeBytes", 0) <= 5 * 1024 ** 3:
        blockers.append("preflight_disk_reserve_invalid")
    if not _time(snapshot.get("observedAt")) or not 0 <= as_of_ms - snapshot["observedAt"] <= MAX_GATE_AGE_MS:
        blockers.append("preflight_snapshot_stale_or_invalid")
    body = {key: snapshot.get(key) for key in required if key != "snapshotDigest"}
    if not _hash(snapshot.get("snapshotDigest")) or digest_value(body) != snapshot["snapshotDigest"]:
        blockers.append("preflight_snapshot_digest_mismatch")
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "digest": digest_value(dict(snapshot))}


def build_stop_writers_receipt(as_of_ms: int) -> dict[str, Any]:
    stopped_at = as_of_ms - 96_000
    entries = [{"unitId": unit, "writerStopped": True, "processExited": True,
                "observedAt": stopped_at + index} for index, unit in enumerate(LEGACY_UNITS)]
    body = {"receiptId": "stop-" + digest_value({"fixture": "stop", "entries": entries})[:16],
            "stoppedAt": stopped_at, "allStopped": True, "entries": entries,
            "writerLockHeldByMigrator": True}
    body["receiptDigest"] = digest_value(body)
    return body


def validate_stop_writers_receipt(receipt: Mapping[str, Any], *, as_of_ms: int) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(receipt, Mapping):
        return {"valid": False, "blockers": ["stop_writers_receipt_missing"], "digest": None}
    if receipt.get("allStopped") is not True or receipt.get("writerLockHeldByMigrator") is not True:
        blockers.append("stop_writers_not_all_confirmed")
    entries = receipt.get("entries")
    if not isinstance(entries, list) or len(entries) != len(LEGACY_UNITS):
        blockers.append("stop_writer_entries_incomplete")
        entries = entries if isinstance(entries, list) else []
    ids = [x.get("unitId") for x in entries if isinstance(x, Mapping)]
    if set(ids) != set(LEGACY_UNITS) or len(ids) != len(set(ids)):
        blockers.append("stop_writer_identity_set_mismatch")
    for item in entries:
        if not isinstance(item, Mapping) or item.get("writerStopped") is not True or item.get("processExited") is not True:
            blockers.append("stop_writer_entry_invalid")
        if not isinstance(item, Mapping) or not _time(item.get("observedAt")) or not 0 <= as_of_ms - item["observedAt"] <= MAX_GATE_AGE_MS:
            blockers.append("stop_writer_timestamp_invalid")
    if not _time(receipt.get("stoppedAt")) or not 0 <= as_of_ms - receipt["stoppedAt"] <= MAX_GATE_AGE_MS:
        blockers.append("stop_writers_stopped_at_invalid")
    body = {key: receipt.get(key) for key in ("receiptId","stoppedAt","allStopped","entries","writerLockHeldByMigrator")}
    if not _hash(receipt.get("receiptDigest")) or digest_value(body) != receipt["receiptDigest"]:
        blockers.append("stop_writers_receipt_digest_mismatch")
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "digest": digest_value(dict(receipt))}


def build_guard_receipt(as_of_ms: int) -> dict[str, Any]:
    body = {"receiptId": "guard-" + digest_value({"fixture": "guard-receipt"})[:16],
            "installedAt": as_of_ms - 55_000, "active": True, "archiveReadOnly": True,
            "legacyWriterGuard": True, "unifiedWriterWhitelist": [UNIFIED_ACCOUNT_ID],
            "passed": True}
    body["receiptDigest"] = digest_value(body)
    return body


def validate_guard_receipt(receipt: Mapping[str, Any], *, as_of_ms: int) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(receipt, Mapping):
        return {"valid": False, "blockers": ["guard_receipt_missing"], "digest": None}
    for key in ("active", "archiveReadOnly", "legacyWriterGuard", "passed"):
        if receipt.get(key) is not True:
            blockers.append("guard_receipt_flag_invalid:" + key)
    if receipt.get("unifiedWriterWhitelist") != [UNIFIED_ACCOUNT_ID]:
        blockers.append("guard_writer_whitelist_invalid")
    if not _time(receipt.get("installedAt")) or not 0 <= as_of_ms - receipt["installedAt"] <= MAX_GATE_AGE_MS:
        blockers.append("guard_receipt_timestamp_invalid")
    body = {key: receipt.get(key) for key in ("receiptId","installedAt","active","archiveReadOnly",
                                              "legacyWriterGuard","unifiedWriterWhitelist","passed")}
    if not _hash(receipt.get("receiptDigest")) or digest_value(body) != receipt["receiptDigest"]:
        blockers.append("guard_receipt_digest_mismatch")
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "digest": digest_value(dict(receipt))}


def phase_evidence_digests(context: Mapping[str, Any]) -> dict[str, str | None]:
    preflight = context.get("preflightSnapshot")
    stop = context.get("stopWritersReceipt")
    guard = context.get("guardReceipt")
    expected_archive = context.get("expectedArchive")
    observed_archive = context.get("observedArchive")
    gates = context.get("gateReceipts")
    dispositions = context.get("dispositions")
    freeze = None
    if isinstance(expected_archive, Mapping):
        freeze = digest_value({"manifestDigest": expected_archive.get("manifestDigest"),
                               "rootSigner": expected_archive.get("rootSigner"),
                               "rootSignature": expected_archive.get("rootSignature")})
    gate_digest = digest_value(gates) if isinstance(gates, list) else None
    return {
        "preflight": digest_value({"preflightSnapshot": preflight, "runtimeBefore": context.get("runtimeBefore")}) if isinstance(preflight, Mapping) and isinstance(context.get("runtimeBefore"), Mapping) else None,
        "verifyNewShadow": digest_value(context.get("newShadow")) if isinstance(context.get("newShadow"), Mapping) else None,
        "verifyGates": gate_digest,
        "stopOldWriters": digest_value(stop) if isinstance(stop, Mapping) else None,
        "freezeArchives": freeze,
        "verifyArchive": digest_value(observed_archive) if isinstance(observed_archive, Mapping) else None,
        "applyDispositions": digest_value(dispositions) if isinstance(dispositions, list) else None,
        "enableReadOnlyGuard": digest_value(guard) if isinstance(guard, Mapping) else None,
    }


def build_phase_receipts(as_of_ms: int, phase_evidence: Mapping[str, str]) -> list[dict[str, Any]]:
    receipts = []
    for index, phase in enumerate(PHASE_ORDER):
        start = as_of_ms + index * 10_000
        end = start + 7_000
        required = phase_evidence.get(phase)
        _require(_hash(required), "phase evidence digest missing:" + phase)
        body = {"phase": phase, "order": index + 1, "status": "completed",
                "startedAt": start, "completedAt": end, "evidenceDigest": required,
                "evidenceKind": PHASE_CONTEXT_KEYS[phase]}
        body["receiptDigest"] = digest_value(body)
        receipts.append(body)
    return receipts


def build_completion_receipt(*, migration_id: str, started_at: int, completed_at: int,
                             gate_summary: Mapping[str, Any], archive_digest: str,
                             runtime_digest: str, dispositions_digest: str,
                             phase_evidence: Mapping[str, str], signing_key: str,
                             completed_by: str = "offline-fixture-operator",
                             signer: str = "local-fixture-auditor",
                             executed_actions: int = COMPLETION_ACTION_COUNT,
                             offline_fixture: bool = True) -> dict[str, Any]:
    gate_digests = {gate: next(item["receiptDigest"] for item in gate_summary["items"]
                               if item["gate"] == gate) for gate in GATE_IDS}
    phases = build_phase_receipts(started_at, phase_evidence)
    body = {"migrationId": migration_id, "accountId": UNIFIED_ACCOUNT_ID,
            "environment": UNIFIED_ENVIRONMENT, "status": "completed",
            "startedAt": started_at, "completedAt": completed_at,
            "gateReceiptDigests": gate_digests, "phaseReceipts": phases,
            "archiveDigest": archive_digest, "runtimeDigest": runtime_digest,
            "dispositionsDigest": dispositions_digest, "completedBy": completed_by,
            "signer": signer, "signingAlgorithm": "hmac-sha256",
            "executedActions": executed_actions, "offlineFixture": offline_fixture}
    body["receiptDigest"] = digest_value(body)
    body["signature"] = hmac.new(signing_key.encode("utf-8"),
                                 _canonical({"receiptDigest": body["receiptDigest"], "body": {k:v for k,v in body.items() if k != "receiptDigest"}}),
                                 hashlib.sha256).hexdigest()
    return body


def validate_completion_receipt(receipt: Mapping[str, Any], *, as_of_ms: int,
                                expected_archive_digest: str,
                                expected_runtime_digest: str,
                                expected_dispositions_digest: str,
                                expected_gate_digests: Mapping[str, str],
                                expected_phase_digests: Mapping[str, str],
                                trusted_signers: Mapping[str, str]) -> dict[str, Any]:
    blockers: list[str] = []
    if not isinstance(receipt, Mapping):
        return {"valid": False, "blockers": ["completion_receipt_not_object"], "receiptDigest": None}
    required = ("migrationId", "accountId", "environment", "status", "startedAt", "completedAt",
                "gateReceiptDigests", "phaseReceipts", "archiveDigest", "runtimeDigest",
                "dispositionsDigest", "completedBy", "signer", "signingAlgorithm",
                "executedActions", "offlineFixture", "receiptDigest", "signature")
    missing = [k for k in required if k not in receipt]
    if missing:
        blockers.append("completion_missing_fields:" + ",".join(missing))
    if receipt.get("accountId") != UNIFIED_ACCOUNT_ID or receipt.get("environment") != UNIFIED_ENVIRONMENT:
        blockers.append("completion_account_or_environment_mismatch")
    if receipt.get("status") != "completed":
        blockers.append("completion_status_not_completed")
    if not isinstance(receipt.get("completedBy"), str) or not receipt.get("completedBy", "").strip():
        blockers.append("completion_actor_missing")
    if not isinstance(receipt.get("signer"), str) or receipt.get("signingAlgorithm") != "hmac-sha256":
        blockers.append("completion_signer_or_protocol_invalid")
    if type(receipt.get("executedActions")) is not int or receipt.get("executedActions") != COMPLETION_ACTION_COUNT:
        blockers.append("completion_executed_action_count_invalid")
    if type(receipt.get("offlineFixture")) is not bool:
        blockers.append("completion_fixture_flag_invalid")
    if receipt.get("archiveDigest") != expected_archive_digest:
        blockers.append("completion_archive_digest_mismatch")
    if receipt.get("runtimeDigest") != expected_runtime_digest:
        blockers.append("completion_runtime_digest_mismatch")
    if receipt.get("dispositionsDigest") != expected_dispositions_digest:
        blockers.append("completion_dispositions_digest_mismatch")
    if not _time(receipt.get("startedAt")) or not _time(receipt.get("completedAt")) or not receipt.get("completedAt") <= as_of_ms:
        blockers.append("completion_timestamps_invalid")
    phases = receipt.get("phaseReceipts")
    if not isinstance(phases, list):
        blockers.append("phase_receipts_not_list")
        phases = []
    names = [p.get("phase") for p in phases if isinstance(p, Mapping)]
    if tuple(names) != PHASE_ORDER:
        blockers.append("phase_sequence_incomplete_reordered_or_skipped")
    previous_end = receipt.get("startedAt") if _time(receipt.get("startedAt")) else 0
    for index, phase in enumerate(phases):
        if not isinstance(phase, Mapping):
            blockers.append("phase_receipt_invalid")
            continue
        if phase.get("order") != index + 1 or phase.get("status") != "completed":
            blockers.append("phase_order_or_status_invalid:" + str(phase.get("phase")))
        start, end = phase.get("startedAt"), phase.get("completedAt")
        if not _time(start) or not _time(end) or start < previous_end or end < start or end > receipt.get("completedAt", 0):
            blockers.append("phase_timestamps_invalid:" + str(phase.get("phase")))
        else:
            previous_end = end
        body = {k: v for k, v in phase.items() if k != "receiptDigest"}
        if not _hash(phase.get("receiptDigest")) or digest_value(body) != phase["receiptDigest"]:
            blockers.append("phase_receipt_digest_mismatch:" + str(phase.get("phase")))
        name = phase.get("phase")
        expected = expected_phase_digests.get(name) if isinstance(expected_phase_digests, Mapping) else None
        if not _hash(expected) or phase.get("evidenceDigest") != expected:
            blockers.append("phase_specific_evidence_digest_mismatch:" + str(name))
        if phase.get("evidenceKind") != PHASE_CONTEXT_KEYS.get(name):
            blockers.append("phase_evidence_kind_mismatch:" + str(name))
    gate_digests = receipt.get("gateReceiptDigests")
    if not isinstance(gate_digests, Mapping) or set(gate_digests) != set(GATE_IDS) or not all(_hash(v) for v in gate_digests.values()):
        blockers.append("completion_gate_receipt_set_invalid")
    elif dict(gate_digests) != dict(expected_gate_digests):
        blockers.append("completion_gate_receipts_do_not_match_validated_gates")
    body_without_digest = {k: v for k, v in receipt.items() if k not in ("receiptDigest", "signature")}
    if not _hash(receipt.get("receiptDigest")) or digest_value(body_without_digest) != receipt["receiptDigest"]:
        blockers.append("completion_receipt_digest_mismatch")
    signer = receipt.get("signer")
    key = trusted_signers.get(signer) if isinstance(trusted_signers, Mapping) and isinstance(signer, str) else None
    if not isinstance(key, str) or not key:
        blockers.append("completion_unknown_trusted_signer")
    elif not _hash(receipt.get("signature")):
        blockers.append("completion_signature_invalid")
    else:
        payload = {"receiptDigest": receipt.get("receiptDigest"), "body": body_without_digest}
        wanted = hmac.new(key.encode("utf-8"), _canonical(payload), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(wanted, receipt.get("signature", "")):
            blockers.append("completion_signature_mismatch")
    return {"valid": not blockers, "blockers": sorted(set(blockers)),
            "receiptDigest": receipt.get("receiptDigest")}

def validate_completion_evidence(context: Mapping[str, Any], *, as_of_ms: int,
                                  trusted_signers: Mapping[str, str],
                                  trusted_root_signers: Mapping[str, str]) -> dict[str, Any]:
    ledger = context.get("expectedLedgerFingerprint")
    blockers: list[str] = []
    if not _hash(ledger):
        blockers += ["expected_ledger_invalid"]
        ledger = "0" * 64
    preflight = validate_preflight_snapshot(context.get("preflightSnapshot"), as_of_ms=as_of_ms)
    pre_runtime = validate_pre_runtime(context.get("runtimeBefore"), expected_ledger=ledger, as_of_ms=as_of_ms)
    shadow = validate_new_shadow(context.get("newShadow"), expected_ledger=ledger, as_of_ms=as_of_ms)
    stop_receipt = validate_stop_writers_receipt(context.get("stopWritersReceipt"), as_of_ms=as_of_ms)
    guard_receipt = validate_guard_receipt(context.get("guardReceipt"), as_of_ms=as_of_ms)
    gates = evaluate_gate_set(context.get("gateReceipts", []), expected_ledger=ledger,
                              expected_account=UNIFIED_ACCOUNT_ID, as_of_ms=as_of_ms,
                              trusted_signers=trusted_signers,
                              expected_evidence=context.get("expectedEvidence"))
    archive = validate_archive(context.get("expectedArchive"), context.get("observedArchive"),
                               expected_ledger=ledger, as_of_ms=as_of_ms,
                               trusted_root_signers=trusted_root_signers)
    runtime = validate_runtime_after(context.get("runtimeAfter"), expected_ledger=ledger, as_of_ms=as_of_ms)
    dispositions = validate_dispositions(context.get("dispositions", []),
                                         expected_archive_digest=archive.get("archiveDigest", "0" * 64),
                                         as_of_ms=as_of_ms)
    blockers += (preflight["blockers"] + pre_runtime["blockers"] + shadow["blockers"] +
                 stop_receipt["blockers"] + guard_receipt["blockers"] + gates["blockers"] +
                 archive["blockers"] + runtime["blockers"] + dispositions["blockers"])
    phase_digests = phase_evidence_digests(context)
    missing_contexts = [key for key, value in phase_digests.items() if not _hash(value)]
    blockers += ["missing_phase_context:" + key for key in missing_contexts]
    if (preflight["valid"] and pre_runtime["valid"] and shadow["valid"] and stop_receipt["valid"] and
            guard_receipt["valid"] and gates["allValid"] and archive["valid"] and
            runtime["valid"] and dispositions["valid"] and not missing_contexts):
        expected_gate_digests = {gate: next(item["receiptDigest"] for item in gates["items"]
                                            if item["gate"] == gate) for gate in GATE_IDS}
        receipt = validate_completion_receipt(context.get("completionReceipt"), as_of_ms=as_of_ms,
            expected_archive_digest=archive["archiveDigest"], expected_runtime_digest=runtime["runtimeDigest"],
            expected_dispositions_digest=dispositions["dispositionsDigest"],
            expected_gate_digests=expected_gate_digests,
            expected_phase_digests=phase_digests,
            trusted_signers=trusted_signers)
        blockers += receipt["blockers"]
    else:
        receipt = {"valid": False, "blockers": ["upstream_completion_evidence_invalid"], "receiptDigest": None}
        blockers += receipt["blockers"]
    timeline: list[str] = []
    completion_obj = context.get("completionReceipt")
    expected_obj = context.get("expectedArchive")
    observed_obj = context.get("observedArchive")
    runtime_obj = context.get("runtimeAfter")
    dispositions_obj = context.get("dispositions")
    if isinstance(completion_obj, Mapping) and isinstance(completion_obj.get("phaseReceipts"), list) and len(completion_obj["phaseReceipts"]) == len(PHASE_ORDER):
        phases = {item.get("phase"): item for item in completion_obj["phaseReceipts"] if isinstance(item, Mapping)}
        if len(phases) == len(PHASE_ORDER):
            start, finish = completion_obj.get("startedAt"), completion_obj.get("completedAt")
            issued = expected_obj.get("issuedAt") if isinstance(expected_obj, Mapping) else None
            frozen = expected_obj.get("frozenAt") if isinstance(expected_obj, Mapping) else None
            archive_observed = observed_obj.get("observedAt") if isinstance(observed_obj, Mapping) else None
            runtime_observed = runtime_obj.get("observedAt") if isinstance(runtime_obj, Mapping) else None
            if _time(start) and _time(issued) and not issued <= start:
                timeline.append("archive_not_preregistered_before_migration_start")
            preflight_obj = context.get("preflightSnapshot")
            if not (isinstance(preflight_obj, Mapping) and _time(preflight_obj.get("observedAt")) and
                    _time(phases.get("preflight", {}).get("startedAt")) and
                    phases["preflight"]["startedAt"] <= preflight_obj["observedAt"] <= phases["preflight"].get("completedAt", 0)):
                timeline.append("preflight_snapshot_outside_preflight_phase")
            runtime_before_obj = context.get("runtimeBefore")
            if not (isinstance(runtime_before_obj, Mapping) and _time(runtime_before_obj.get("observedAt")) and
                    phases["preflight"]["startedAt"] <= runtime_before_obj["observedAt"] <= phases["preflight"]["completedAt"]):
                timeline.append("runtime_before_outside_preflight_phase")
            new_shadow_obj = context.get("newShadow")
            if not (isinstance(new_shadow_obj, Mapping) and _time(new_shadow_obj.get("observedAt")) and
                    phases["verifyNewShadow"]["startedAt"] <= new_shadow_obj["observedAt"] <= phases["verifyNewShadow"]["completedAt"]):
                timeline.append("new_shadow_outside_verify_phase")
            stop_obj = context.get("stopWritersReceipt")
            if not (isinstance(stop_obj, Mapping) and _time(stop_obj.get("stoppedAt")) and
                    phases["stopOldWriters"]["startedAt"] <= stop_obj["stoppedAt"] <= phases["stopOldWriters"]["completedAt"]):
                timeline.append("stop_writers_outside_stop_phase")
            guard_obj = context.get("guardReceipt")
            if not (isinstance(guard_obj, Mapping) and _time(guard_obj.get("installedAt")) and
                    phases["enableReadOnlyGuard"]["startedAt"] <= guard_obj["installedAt"] <= phases["enableReadOnlyGuard"]["completedAt"]):
                timeline.append("guard_install_outside_guard_phase")
            freeze = phases.get("freezeArchives", {})
            verify_archive = phases.get("verifyArchive", {})
            apply_phase = phases.get("applyDispositions", {})
            guard_phase = phases.get("enableReadOnlyGuard", {})
            verify_gates = phases.get("verifyGates", {})
            if not (_time(verify_gates.get("startedAt")) and _time(verify_gates.get("completedAt"))):
                timeline.append("gate_verification_phase_time_invalid")
            else:
                for gate_receipt in context.get("gateReceipts", []):
                    if not isinstance(gate_receipt, Mapping) or not (_time(gate_receipt.get("observedAt")) and _time(gate_receipt.get("validUntil")) and gate_receipt["observedAt"] <= verify_gates["startedAt"] and gate_receipt["validUntil"] > verify_gates["completedAt"]):
                        timeline.append("gate_receipt_not_current_at_verification_phase")
                        break
            if not (_time(frozen) and _time(freeze.get("startedAt")) and _time(freeze.get("completedAt")) and freeze["startedAt"] <= frozen <= freeze["completedAt"]):
                timeline.append("archive_freeze_outside_freeze_phase")
            if not (isinstance(phases.get("stopOldWriters"), Mapping) and _time(freeze.get("startedAt")) and _time(phases["stopOldWriters"].get("completedAt")) and phases["stopOldWriters"]["completedAt"] <= freeze["startedAt"]):
                timeline.append("old_writers_not_stopped_before_freeze")
            if not (_time(archive_observed) and _time(freeze.get("completedAt")) and _time(verify_archive.get("completedAt")) and freeze["completedAt"] <= archive_observed <= verify_archive["completedAt"]):
                timeline.append("archive_observation_outside_verify_phase")
            if isinstance(dispositions_obj, list):
                for item in dispositions_obj:
                    recorded = item.get("recordedAt") if isinstance(item, Mapping) else None
                    if not (_time(recorded) and _time(apply_phase.get("startedAt")) and _time(apply_phase.get("completedAt")) and apply_phase["startedAt"] <= recorded <= apply_phase["completedAt"]):
                        timeline.append("disposition_outside_apply_phase")
                        break
            if not (_time(runtime_observed) and _time(guard_phase.get("completedAt")) and _time(finish) and guard_phase["completedAt"] <= runtime_observed <= finish):
                timeline.append("post_runtime_observation_outside_completion_window")
    blockers += timeline
    return {"allValid": not blockers, "blockers": sorted(set(blockers)), "gates": gates,
            "archive": archive, "runtime": runtime, "dispositions": dispositions,
            "completion": receipt, "preflight": preflight, "preRuntime": pre_runtime,
            "newShadow": shadow, "stopWriters": stop_receipt, "guard": guard_receipt,
            "phaseEvidence": phase_digests, "timeline": sorted(set(timeline))}

def completion_candidate_digest(context: Mapping[str, Any], *, as_of_ms: int,
                                trusted_signers: Mapping[str, str],
                                trusted_root_signers: Mapping[str, str]) -> tuple[str | None, dict[str, Any]]:
    result = validate_completion_evidence(context, as_of_ms=as_of_ms,
                                          trusted_signers=trusted_signers,
                                          trusted_root_signers=trusted_root_signers)
    if not result["allValid"]:
        return None, result
    candidate = digest_value({
        "completionReceiptDigest": result["completion"]["receiptDigest"],
        "archiveDigest": result["archive"]["archiveDigest"],
        "runtimeDigest": result["runtime"]["runtimeDigest"],
        "dispositionsDigest": result["dispositions"]["dispositionsDigest"],
        "phaseEvidence": result["phaseEvidence"],
    })
    return candidate, result


def decide_existing_migration(existing: Mapping[str, Any] | None, context: Mapping[str, Any],
                              *, as_of_ms: int, trusted_signers: Mapping[str, str],
                              trusted_root_signers: Mapping[str, str]) -> dict[str, Any]:
    if existing is None:
        return {"decision": "EXECUTE", "allowWrites": True, "blockers": [], "candidateDigest": None}
    if not isinstance(existing, Mapping):
        return {"decision": "MANUAL_REVIEW", "allowWrites": False,
                "blockers": ["existing_migration_state_invalid"], "candidateDigest": None}
    candidate, validation = completion_candidate_digest(
        context, as_of_ms=as_of_ms, trusted_signers=trusted_signers,
        trusted_root_signers=trusted_root_signers)
    if candidate is None:
        return {"decision": "MANUAL_REVIEW", "allowWrites": False,
                "blockers": ["completed_context_invalid"] + validation["blockers"],
                "candidateDigest": None}
    if existing.get("status") != "completed":
        return {"decision": "MANUAL_REVIEW", "allowWrites": False,
                "blockers": ["partial_or_incomplete_existing_migration"], "candidateDigest": candidate}
    if (existing.get("migrationId") != context.get("migrationId") or
            existing.get("accountId") != UNIFIED_ACCOUNT_ID):
        return {"decision": "MANUAL_REVIEW", "allowWrites": False,
                "blockers": ["conflicting_migration_identity"], "candidateDigest": candidate}
    verification = validate_completion_receipt(
        existing.get("completionReceipt"), as_of_ms=as_of_ms,
        expected_archive_digest=validation["archive"]["archiveDigest"],
        expected_runtime_digest=validation["runtime"]["runtimeDigest"],
        expected_dispositions_digest=validation["dispositions"]["dispositionsDigest"],
        expected_gate_digests={gate: next(item["receiptDigest"] for item in validation["gates"]["items"]
                                          if item["gate"] == gate) for gate in GATE_IDS},
        expected_phase_digests=validation["phaseEvidence"],
        trusted_signers=trusted_signers)
    if not verification["valid"]:
        return {"decision": "MANUAL_REVIEW", "allowWrites": False,
                "blockers": ["existing_completion_receipt_invalid"] + verification["blockers"],
                "candidateDigest": candidate}
    if (digest_value(existing.get("completionReceipt")) != digest_value(context.get("completionReceipt")) or
            existing.get("candidateDigest") != candidate or
            existing.get("receiptDigest") != verification["receiptDigest"]):
        return {"decision": "MANUAL_REVIEW", "allowWrites": False,
                "blockers": ["conflicting_completed_migration_evidence"], "candidateDigest": candidate}
    return {"decision": "ALREADY_COMPLETE", "allowWrites": False, "blockers": [],
            "candidateDigest": candidate}


def execute_sequence(context: Mapping[str, Any], handlers: Mapping[str, Callable[[str], bool]],
                     *, as_of_ms: int, trusted_signers: Mapping[str, str],
                     trusted_root_signers: Mapping[str, str],
                     dry_run: bool = True) -> dict[str, Any]:
    existing = context.get("existingMigration")
    if existing is not None:
        decision = decide_existing_migration(
            existing, context, as_of_ms=as_of_ms, trusted_signers=trusted_signers,
            trusted_root_signers=trusted_root_signers)
        if not decision["allowWrites"]:
            return {"status": decision["decision"], "executed": [], "planned": [],
                    "blockers": decision["blockers"], "writeCount": 0,
                    "candidateDigest": decision["candidateDigest"]}
    plan = plan_migration(context, as_of_ms=as_of_ms, trusted_signers=trusted_signers,
                          trusted_root_signers=trusted_root_signers)
    if not plan["allowMigrationWrites"]:
        return {"status": "BLOCKED", "executed": [], "planned": plan["plan"],
                "blockers": plan["blockers"], "writeCount": 0}
    if dry_run:
        return {"status": "PLANNED", "executed": [], "planned": plan["plan"],
                "blockers": [], "writeCount": 0}
    executed: list[str] = []
    for phase in PHASE_ORDER:
        handler = handlers.get(phase)
        if handler is None:
            return {"status": "BLOCKED_WITHOUT_EXECUTION", "executed": executed,
                    "planned": plan["plan"], "blockers": ["missing_handler:" + phase],
                    "writeCount": sum(p in WRITE_PHASES for p in executed)}
        if handler(phase) is not True:
            return {"status": "HALTED", "executed": executed, "planned": plan["plan"],
                    "blockers": ["handler_failed:" + phase],
                    "writeCount": sum(p in WRITE_PHASES for p in executed)}
        executed.append(phase)
    return {"status": "COMPLETED_LOCAL_CALLBACKS", "executed": executed,
            "planned": plan["plan"], "blockers": [],
            "writeCount": sum(p in WRITE_PHASES for p in executed)}


def evaluate_readonly_guard(original_archive_digest: str, current: Mapping[str, Any],
                            *, expected_ledger: str, as_of_ms: int,
                            trusted_root_signers: Mapping[str, str]) -> dict[str, Any]:
    archive = validate_archive(current.get("expectedArchive"), current.get("observedArchive"),
                               expected_ledger=expected_ledger, as_of_ms=as_of_ms,
                               trusted_root_signers=trusted_root_signers)
    runtime = validate_runtime_after(current.get("runtime"), expected_ledger=expected_ledger,
                                     as_of_ms=as_of_ms)
    blockers = archive["blockers"] + runtime["blockers"]
    if archive.get("archiveDigest") != original_archive_digest:
        blockers.append("archive_changed_after_original_receipt")
    if current.get("guardWriteAttempted") is not False:
        blockers.append("unexpected_guard_write_attempt")
    return {"healthy": not blockers, "blockers": sorted(set(blockers)),
            "writesAllowed": False, "archiveDigest": archive.get("archiveDigest"),
            "runtimeDigest": runtime.get("runtimeDigest")}


def build_fixture_context(as_of_ms: int = 1_800_000_000_000,
                          trusted_signers: Mapping[str, str] | None = None,
                          trusted_root_signers: Mapping[str, str] | None = None) -> dict[str, Any]:
    """Clearly labeled deterministic test data. Never production evidence."""
    trusted_signers = dict(trusted_signers or {})
    trusted_root_signers = dict(trusted_root_signers or {})
    signing_key = trusted_signers.get("local-fixture-auditor")
    root_key = trusted_root_signers.get("local-fixture-archive-root")
    _require(isinstance(signing_key, str) and bool(signing_key), "fixture trusted signer required")
    _require(isinstance(root_key, str) and bool(root_key), "fixture trusted archive root required")
    ledger = digest_value({"fixture": "unified-shadow-ledger-v1"})
    source_fp = digest_value({"fixture": "source-data-v1"})
    archive_id = "archive-" + digest_value({"fixture": "archive-v1"})[:16]
    issued, frozen, until = as_of_ms - 140_000, as_of_ms - 85_000, as_of_ms + 86_399_000
    expected_archive = build_expected_archive(
        archive_id=archive_id, account_id=UNIFIED_ACCOUNT_ID,
        issued_at=issued, frozen_at=frozen, valid_until=until,
        ledger_fingerprint=ledger, root_signing_key=root_key,
        root_signer="local-fixture-archive-root")
    observed_archive = build_observed_archive(expected_archive, observed_at=as_of_ms - 75_000)
    runtime_after = build_runtime_after(as_of_ms, ledger, observed_at=as_of_ms - 52_000)
    archive_result = validate_archive(
        expected_archive, observed_archive, expected_ledger=ledger, as_of_ms=as_of_ms,
        trusted_root_signers=trusted_root_signers)
    dispositions = build_disposition_records(
        as_of_ms, archive_result["archiveDigest"], recorded_at=as_of_ms - 68_000)
    disposition_result = validate_dispositions(
        dispositions, expected_archive_digest=archive_result["archiveDigest"], as_of_ms=as_of_ms)
    runtime_result = validate_runtime_after(runtime_after, expected_ledger=ledger, as_of_ms=as_of_ms)
    expected_evidence = {
        "accountId": UNIFIED_ACCOUNT_ID, "environment": UNIFIED_ENVIRONMENT,
        "shadowLedgerFingerprint": ledger,
        "sources": {gate: "offline-fixture:" + gate for gate in GATE_IDS},
        "sourceFingerprints": {gate: source_fp for gate in GATE_IDS},
        "expectedHashes": {gate: ledger for gate in GATE_IDS},
        "auditors": {gate: "local-fixture-auditor" for gate in GATE_IDS},
    }
    gate_receipts = [build_gate_receipt(
        gate, ledger, as_of_ms, source="offline-fixture:" + gate,
        source_fingerprint=source_fp, signing_key=signing_key,
        issued_offset_ms=-125_000, observed_offset_ms=-115_000) for gate in GATE_IDS]
    gate_summary = evaluate_gate_set(
        gate_receipts, expected_ledger=ledger, expected_account=UNIFIED_ACCOUNT_ID,
        as_of_ms=as_of_ms, trusted_signers=trusted_signers,
        expected_evidence=expected_evidence)
    new_shadow = {"accountId": UNIFIED_ACCOUNT_ID, "environment": UNIFIED_ENVIRONMENT,
                  "mode": "shadow", "running": True, "active": True, "writeEnabled": True,
                  "paused": False, "error": None, "writerCount": 1, "reconciled": True,
                  "initialCapital": 200.0, "leverageConsistentByProduct": True,
                  "ledgerFingerprint": ledger, "observedAt": as_of_ms - 116_000}
    runtime_before = {
        "observedAt": as_of_ms - 126_000,
        "unifiedShadows": [dict(new_shadow, observedAt=as_of_ms - 126_000)],
        "legacyUnits": [{"unitId": unit, "running": True, "writeEnabled": True} for unit in LEGACY_UNITS],
    }
    preflight = build_preflight_snapshot(as_of_ms)
    stop_receipt = build_stop_writers_receipt(as_of_ms)
    guard_receipt = build_guard_receipt(as_of_ms)
    migration_id = "migration-" + digest_value({"fixture": "migration-v1"})[:16]
    context = {
        "provenance": "deterministic_offline_fixture",
        "asOfMs": as_of_ms, "expectedLedgerFingerprint": ledger,
        "expectedEvidence": expected_evidence,
        "trustedSignerIds": sorted(trusted_signers),
        "trustedRootSignerIds": sorted(trusted_root_signers),
        "migrationId": migration_id, "expectedArchive": expected_archive,
        "observedArchive": observed_archive, "runtimeBefore": runtime_before,
        "runtimeAfter": runtime_after, "newShadow": new_shadow,
        "gateReceipts": gate_receipts, "gateSummary": gate_summary,
        "dispositions": dispositions, "archiveResult": archive_result,
        "dispositionResult": disposition_result, "runtimeResult": runtime_result,
        "preflightSnapshot": preflight, "stopWritersReceipt": stop_receipt,
        "guardReceipt": guard_receipt,
    }
    phase_evidence = phase_evidence_digests(context)
    completion = build_completion_receipt(
        migration_id=migration_id, started_at=as_of_ms - 130_000,
        completed_at=as_of_ms - 40_000, gate_summary=gate_summary,
        archive_digest=archive_result["archiveDigest"],
        runtime_digest=runtime_result["runtimeDigest"],
        dispositions_digest=disposition_result["dispositionsDigest"],
        phase_evidence=phase_evidence, signing_key=signing_key,
        completed_by="offline-fixture-operator", signer="local-fixture-auditor")
    context["phaseEvidence"] = phase_evidence
    context["completionReceipt"] = completion
    return context
