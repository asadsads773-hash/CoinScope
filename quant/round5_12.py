"""V12 Q47-Q58 offline runner, report builder, and immutable archive publisher.

All inputs are local cached reports or deterministic in-memory fixtures. This
module never contacts an exchange, account service, database, model provider,
scheduler, or production API.
"""
from __future__ import annotations

import argparse
import copy
import dataclasses
import datetime as dt
from enum import Enum
import json
import math
from pathlib import Path
from typing import Any, Mapping, Sequence

try:
    from round1_12 import digest, encode, save
    from round2_data12 import load_frames
    import round5_model12 as model
except ImportError:
    from .round1_12 import digest, encode, save
    from .round2_data12 import load_frames
    from . import round5_model12 as model


ROOT = Path(__file__).resolve().parents[1]
DEFAULT = ROOT / "output" / "v12-local"
DEFAULT_LOCAL_STATUS = ROOT / "output" / "public" / "status.json"
SCHEMA_VERSION = "V12.5-round5-1"
VERSION = model.ROUND5_VERSION
REPORT_AS_OF = "2026-12-17T08:00:00+08:00"
ROUND5_SOURCE_FILES = ("round5_12.py", "round5_model12.py")
DEPENDENCY_FILES = (
    "round1_12.py",
    "round1_data12.py",
    "round2_data12.py",
)
CODE_FILES = ROUND5_SOURCE_FILES + DEPENDENCY_FILES
PERMISSIONS = dict(model.PERMISSIONS)


def _require(condition: Any, message: str) -> None:
    if not condition:
        raise ValueError(message)


def _camel_key(name: str) -> str:
    head, *tail = name.split("_")
    return head + "".join(part[:1].upper() + part[1:] for part in tail)


def _jsonable(value: Any) -> Any:
    if dataclasses.is_dataclass(value) and not isinstance(value, type):
        return {
            _camel_key(field.name): _jsonable(getattr(value, field.name))
            for field in dataclasses.fields(value)
        }
    if isinstance(value, Enum):
        return value.value
    if isinstance(value, Mapping):
        result = {}
        for key, item in value.items():
            if not isinstance(key, str):
                raise ValueError("report dictionaries require string keys")
            result[key] = _jsonable(item)
        return result
    if isinstance(value, (list, tuple)):
        return [_jsonable(item) for item in value]
    if isinstance(value, set):
        return [_jsonable(item) for item in sorted(value)]
    if isinstance(value, float):
        if not math.isfinite(value):
            raise ValueError("report contains a non-finite number")
        return 0.0 if value == 0.0 else value
    return value


def _iso_ms(value: int | float) -> str:
    return model.iso_utc(float(value))


def code_hashes() -> dict[str, str]:
    hashes = {}
    for name in CODE_FILES:
        path = Path(__file__).with_name(name)
        _require(path.is_file(), f"missing source dependency: {name}")
        hashes[name] = digest(path.read_bytes())
    _require(set(ROUND5_SOURCE_FILES).issubset(hashes), "round-five source hashes are incomplete")
    return hashes


def _safe_relative(path: Path, base: Path, label: str) -> str:
    try:
        return str(path.resolve().relative_to(base.resolve())).replace("\\", "/")
    except ValueError as error:
        raise ValueError(f"{label} escapes expected directory") from error


def _permissions_off(permissions: Any, label: str) -> None:
    _require(isinstance(permissions, Mapping), f"{label} permissions missing")
    for key in ("live", "orders", "aiOverride"):
        _require(permissions.get(key) is False, f"{label} permission {key} must be false")


def _load_round_two(
    path: Path,
    *,
    frames_file_sha256: str,
    audit: Mapping[str, Any],
) -> tuple[dict[str, Any], dict[str, Any]]:
    path = Path(path)
    _require(path.is_file(), "round-two report is missing")
    raw = path.read_bytes()
    file_sha256 = digest(raw)
    try:
        report = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as error:
        raise ValueError("round-two report is not valid JSON") from error
    _require(report.get("version") == "V12.2", "round-two version mismatch")
    _require(report.get("mode") == "offline", "round-two mode is not offline")
    _permissions_off(report.get("permissions"), "round-two")
    _require(report.get("promotion") is False, "round-two promotion must be false")
    report_id = report.get("id")
    _require(isinstance(report_id, str) and len(report_id) == 64, "round-two id invalid")
    _require(report.get("capital") == 200.0, "round-two capital mismatch")
    _require(report.get("audit", {}).get("sha256") == audit["sha256"], "round-two frames digest mismatch")
    _require(report.get("audit", {}).get("baseSha256") == audit["baseSha256"], "round-two base digest mismatch")
    run = path.parent / "round2" / "runs" / report_id
    manifest_path = run / "manifest.json"
    _require(manifest_path.is_file(), "round-two manifest is missing")
    manifest_raw = manifest_path.read_bytes()
    manifest_sha256 = digest(manifest_raw)
    try:
        manifest = json.loads(manifest_raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as error:
        raise ValueError("round-two manifest is not valid JSON") from error
    identity = manifest.get("identity")
    _require(isinstance(identity, Mapping), "round-two manifest identity missing")
    _require(digest(encode(identity)) == report_id, "round-two manifest identity mismatch")
    _require(identity.get("version") == "V12.2", "round-two identity version mismatch")
    _require(identity.get("missing") == [], "round-two archive has missing evidence")
    _require(identity.get("code", {}).get("round2_12.py") is not None, "round-two code hashes missing")
    hashes = manifest.get("hashes", {})
    _require(hashes.get("report.json") == file_sha256, "round-two manifest report hash mismatch")
    _require(hashes.get("frames.json") == frames_file_sha256, "round-two manifest frames hash mismatch")
    archived_report = run / "report.json"
    archived_frames = run / "frames.json"
    archived_ledger = run / "ledger.json"
    for archived in (archived_report, archived_frames, archived_ledger):
        _require(archived.is_file(), f"round-two archived file missing: {archived.name}")
    _require(archived_report.read_bytes() == raw, "round-two current and archived report differ")
    _require(digest(archived_frames.read_bytes()) == frames_file_sha256, "round-two archived frames hash mismatch")
    ledger_sha256 = digest(archived_ledger.read_bytes())
    _require(ledger_sha256 == hashes.get("ledger.json"), "round-two ledger hash mismatch")
    meta = {
        "source": "output/v12-local/round-two.json",
        "archive": _safe_relative(archived_report, path.parent, "round-two archive"),
        "manifest": _safe_relative(manifest_path, path.parent, "round-two manifest"),
        "manifestSha256": manifest_sha256,
        "fileSha256": file_sha256,
        "ledgerSha256": ledger_sha256,
        "id": report_id,
        "version": report["version"],
        "rows": len(report.get("rows", [])),
        "grades": report.get("grades", {}),
        "primary": report.get("primary"),
        "decision": report.get("decision"),
        "auditSha256": report["audit"]["sha256"],
        "baseSha256": report["audit"]["baseSha256"],
    }
    return report, meta


def _load_round_three(
    path: Path,
    *,
    frames_file_sha256: str,
    audit: Mapping[str, Any],
) -> tuple[dict[str, Any], dict[str, Any]]:
    path = Path(path)
    _require(path.is_file(), "round-three report is missing")
    raw = path.read_bytes()
    file_sha256 = digest(raw)
    try:
        report = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as error:
        raise ValueError("round-three report is not valid JSON") from error
    _require(report.get("version") == "V12.3", "round-three version mismatch")
    _require(report.get("schemaVersion") in ("V12.3-round3-3","V12.3-round3-4"), "round-three schema mismatch")
    _require(report.get("round") == 3, "round-three round number mismatch")
    _require(report.get("mode") == "offline", "round-three mode is not offline")
    _permissions_off(report.get("permissions"), "round-three")
    _require(report.get("promotion") is False, "round-three promotion must be false")
    _require(report.get("summary", {}).get("promotion") is False, "round-three summary promotion must be false")
    report_data = report.get("data", {})
    _require(report_data.get("framesSha256") == audit["sha256"], "round-three frames digest mismatch")
    _require(report_data.get("framesFileSha256") == frames_file_sha256, "round-three frames file digest mismatch")
    report_id = report.get("id")
    _require(isinstance(report_id, str) and len(report_id) == 64, "round-three id invalid")
    _require(report.get("fingerprint") == report_id, "round-three fingerprint mismatch")
    manifest_rel = report.get("manifest")
    _require(isinstance(manifest_rel, str), "round-three manifest reference missing")
    manifest_path = path.parent / manifest_rel
    _require(manifest_path.resolve().is_relative_to(path.parent.resolve()), "round-three manifest escapes report directory")
    _require(manifest_path.is_file(), "round-three manifest is missing")
    try:
        manifest = json.loads(manifest_path.read_bytes())
    except ValueError as error:
        raise ValueError("round-three manifest is not valid JSON") from error
    _require(manifest.get("immutable") is True, "round-three archive is not immutable")
    _require(manifest.get("id") == report_id, "round-three manifest id mismatch")
    _require(manifest.get("fingerprint") == report_id, "round-three manifest fingerprint mismatch")
    _require(manifest.get("schemaVersion") == report["schemaVersion"], "round-three manifest schema mismatch")
    _require(manifest.get("permissions") == report["permissions"], "round-three manifest permissions mismatch")
    _require(manifest.get("promotion") is False, "round-three manifest promotion must be false")
    manifest_input = manifest.get("input", {})
    _require(manifest_input.get("fileSha256") == frames_file_sha256, "round-three manifest frames file digest mismatch")
    _require(manifest_input.get("sha256") == audit["sha256"], "round-three manifest frames digest mismatch")
    _require(manifest_input.get("baseSha256") == audit["baseSha256"], "round-three manifest base digest mismatch")
    _require(manifest.get("hashes", {}).get("report.json") == file_sha256, "round-three archive report hash mismatch")
    archived_report = manifest_path.with_name("report.json")
    _require(archived_report.is_file(), "round-three archived report is missing")
    _require(archived_report.read_bytes() == raw, "round-three current and archived report differ")
    meta = {
        "source": "output/v12-local/round-three.json",
        "manifest": manifest_rel,
        "manifestSha256": digest(manifest_path.read_bytes()),
        "fileSha256": file_sha256,
        "id": report_id,
        "schemaVersion": report["schemaVersion"],
        "fingerprint": report["fingerprint"],
        "framesSha256": report_data["framesSha256"],
        "sourceFramesFileSha256": report_data["framesFileSha256"],
        "summary": report.get("summary"),
    }
    return report, meta


def _load_round_four(
    path: Path,
    *,
    frames_file_sha256: str,
    audit: Mapping[str, Any],
    round_three_file_sha256: str,
) -> tuple[dict[str, Any], dict[str, Any]]:
    path = Path(path)
    _require(path.is_file(), "round-four report is missing")
    raw = path.read_bytes()
    file_sha256 = digest(raw)
    try:
        report = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as error:
        raise ValueError("round-four report is not valid JSON") from error
    _require(report.get("version") == "V12.4", "round-four version mismatch")
    _require(report.get("schemaVersion") == "V12.4-round4-2", "round-four schema mismatch")
    _require(report.get("round") == 4, "round-four round number mismatch")
    _require(report.get("mode") == "offline", "round-four mode is not offline")
    _permissions_off(report.get("permissions"), "round-four")
    _require(report.get("promotion") is False, "round-four promotion must be false")
    _require(report.get("summary", {}).get("promotion") is False, "round-four summary promotion must be false")
    _require(report.get("connectionAttemptedByRunner") is False, "round-four connection claim must be false")
    report_data = report.get("data", {})
    _require(report_data.get("framesSha256") == audit["sha256"], "round-four frames digest mismatch")
    _require(report_data.get("framesFileSha256") == frames_file_sha256, "round-four frames file digest mismatch")
    _require(
        report_data.get("roundThree", {}).get("fileSha256") == round_three_file_sha256,
        "round-four round-three hash mismatch",
    )
    report_id = report.get("id")
    _require(isinstance(report_id, str) and len(report_id) == 64, "round-four id invalid")
    _require(report.get("fingerprint") == report_id, "round-four fingerprint mismatch")
    manifest_rel = report.get("manifest")
    _require(isinstance(manifest_rel, str), "round-four manifest reference missing")
    manifest_path = path.parent / manifest_rel
    _require(manifest_path.resolve().is_relative_to(path.parent.resolve()), "round-four manifest escapes report directory")
    _require(manifest_path.is_file(), "round-four manifest is missing")
    try:
        manifest = json.loads(manifest_path.read_bytes())
    except ValueError as error:
        raise ValueError("round-four manifest is not valid JSON") from error
    _require(manifest.get("immutable") is True, "round-four archive is not immutable")
    _require(manifest.get("id") == report_id, "round-four manifest id mismatch")
    _require(manifest.get("fingerprint") == report_id, "round-four manifest fingerprint mismatch")
    _require(manifest.get("schemaVersion") == "V12.4-round4-2", "round-four manifest schema mismatch")
    _require(manifest.get("permissions") == report["permissions"], "round-four manifest permissions mismatch")
    _require(manifest.get("promotion") is False, "round-four manifest promotion must be false")
    manifest_input = manifest.get("input", {})
    _require(manifest_input.get("fileSha256") == frames_file_sha256, "round-four manifest frames file digest mismatch")
    _require(manifest_input.get("sha256") == audit["sha256"], "round-four manifest frames digest mismatch")
    _require(manifest_input.get("baseSha256") == audit["baseSha256"], "round-four manifest base digest mismatch")
    _require(
        manifest_input.get("roundThree", {}).get("fileSha256") == round_three_file_sha256,
        "round-four manifest round-three digest mismatch",
    )
    _require(manifest.get("hashes", {}).get("report.json") == file_sha256, "round-four archive report hash mismatch")
    archived_report = manifest_path.with_name("report.json")
    _require(archived_report.is_file(), "round-four archived report is missing")
    _require(archived_report.read_bytes() == raw, "round-four current and archived report differ")
    meta = {
        "source": "output/v12-local/round-four.json",
        "manifest": manifest_rel,
        "manifestSha256": digest(manifest_path.read_bytes()),
        "fileSha256": file_sha256,
        "id": report_id,
        "schemaVersion": report["schemaVersion"],
        "fingerprint": report["fingerprint"],
        "framesSha256": report_data["framesSha256"],
        "sourceFramesFileSha256": report_data["framesFileSha256"],
        "roundThreeFileSha256": report_data["roundThree"]["fileSha256"],
        "summary": report.get("summary"),
    }
    return report, meta


def _load_local_status(path: Path | None) -> tuple[dict[str, Any] | None, dict[str, Any]]:
    if path is None:
        return None, {
            "available": False,
            "reason": "local_status_not_supplied",
            "fileSha256": None,
        }
    path = Path(path)
    if not path.is_file():
        return None, {
            "available": False,
            "reason": "local_status_missing",
            "fileSha256": None,
        }
    raw = path.read_bytes()
    try:
        status = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as error:
        raise ValueError("local status snapshot is not valid JSON") from error
    _require(isinstance(status, Mapping), "local status snapshot must be an object")
    _require(isinstance(status.get("accounts"), list), "local status accounts missing")
    _require(isinstance(status.get("audit"), Mapping), "local status audit missing")
    _require(isinstance(status.get("jobs"), Mapping), "local status jobs missing")
    _require(isinstance(status.get("errors"), Mapping), "local status errors missing")
    _require(model._is_number(status.get("at")), "local status timestamp invalid")
    try:
        relative = str(path.resolve().relative_to(ROOT.resolve())).replace("\\", "/")
    except ValueError:
        relative = path.name
    accounts = status["accounts"]
    meta = {
        "available": True,
        "source": relative,
        "fileSha256": digest(raw),
        "at": status.get("at"),
        "atUtc": model.iso_utc(status["at"]),
        "active": status.get("active"),
        "local": status.get("local"),
        "stale": status.get("stale"),
        "errors": status.get("errors"),
        "jobCount": len(status.get("jobs", {})),
        "jobs": status.get("jobs"),
        "accounts": [
            {
                key: account.get(key)
                for key in ("name", "nav", "pnl", "today", "long", "short", "funding", "drawdown", "received", "state")
            }
            for account in accounts
        ],
        "audit": status.get("audit"),
        "freeBytes": status.get("free"),
        "feed": status.get("feed"),
        "progress": status.get("progress"),
    }
    return dict(status), meta


def _data_view(
    audit: Mapping[str, Any],
    frames_file_sha256: str,
    round_two_meta: Mapping[str, Any],
    round_three_meta: Mapping[str, Any],
    round_four_meta: Mapping[str, Any],
    local_status_meta: Mapping[str, Any],
) -> dict[str, Any]:
    periods = {}
    for period, item in audit["periods"].items():
        periods[period] = {
            "start": item["start"],
            "end": item["end"],
            "startUtc": _iso_ms(item["start"]),
            "endUtc": _iso_ms(item["end"]),
            "count": item["count"],
            "sha256": item["sha256"],
        }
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
                "funding",
                "eligible",
                "permission",
            )
            if key in asset
        }
    local_meta = dict(local_status_meta)
    return {
        "reportAsOf": REPORT_AS_OF,
        "reportAsOfUtc": model.iso_utc(REPORT_AS_OF),
        "timezone": model.REPORT_TIMEZONE,
        "source": "output/v12-local/round2/frames.json",
        "framesFileSha256": frames_file_sha256,
        "framesSha256": audit["sha256"],
        "baseSha256": audit["baseSha256"],
        "verifiedFrames": True,
        "periods": periods,
        "assets": assets,
        "roundTwo": _jsonable(round_two_meta),
        "roundThree": _jsonable(round_three_meta),
        "roundFour": _jsonable(round_four_meta),
        "localSnapshot": _jsonable(local_meta),
        "accountBoundary": {
            "exchangeAccountVerified": False,
            "accountPositionsVerified": False,
            "accountBalancesVerified": False,
            "exchangeLeverageVerified": False,
            "exchangeOrdersVerified": False,
            "demoAccountVerified": False,
            "shadowRuntimeVerified": False,
            "equityUsdt": None,
            "availableBalanceUsdt": None,
            "marginUsedUsdt": None,
        },
        "networkAccessAttempted": False,
        "databaseAccessAttempted": False,
        "serverAccessAttempted": False,
        "liveTradingAttempted": False,
    }


def experiment_identity(
    *,
    audit: Mapping[str, Any],
    frames_file_sha256: str,
    round_two_meta: Mapping[str, Any],
    round_three_meta: Mapping[str, Any],
    round_four_meta: Mapping[str, Any],
    local_status_meta: Mapping[str, Any],
) -> dict[str, Any]:
    source_hashes = {
        name: digest(Path(__file__).with_name(name).read_bytes())
        for name in ROUND5_SOURCE_FILES
    }
    return _jsonable(
        {
            "schemaVersion": SCHEMA_VERSION,
            "version": VERSION,
            "round": 5,
            "mode": "offline",
            "permissions": PERMISSIONS,
            "reportAsOf": REPORT_AS_OF,
            "reportAsOfUtc": model.iso_utc(REPORT_AS_OF),
            "timezone": model.REPORT_TIMEZONE,
            "input": {
                "frames": {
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
                },
                "roundTwo": dict(round_two_meta),
                "roundThree": dict(round_three_meta),
                "roundFour": dict(round_four_meta),
                "localSnapshot": dict(local_status_meta),
            },
            "round5Sources": source_hashes,
            "code": code_hashes(),
            "policies": {
                "dailyReportHourBeijing": model.REPORT_DAILY_HOUR,
                "weeklyReportWeekdayBeijing": model.REPORT_WEEKLY_WEEKDAY,
                "defaultTradingEnvironment": model.DEFAULT_ENVIRONMENT.value,
                "chartLayerKeys": [item.key for item in model.CHART_LAYER_SPECS],
                "riskActionKeys": [item.action.value for item in model.RISK_ACTION_SPECS],
                "notificationSeverityMap": {
                    key: value.value for key, value in model.NOTIFICATION_KIND_SEVERITY.items()
                },
            },
        }
    )


def _cached_market_plans(round_two: Mapping[str, Any], round_three: Mapping[str, Any]) -> list[dict[str, Any]]:
    cost_candidates = {
        item.get("symbol"): item
        for item in round_three.get("q25Opportunity", {}).get("candidates", [])
        if isinstance(item, Mapping)
    }
    rows = []
    for plan in round_two.get("plans", []):
        symbol = plan.get("symbol")
        candidate = cost_candidates.get(symbol, {})
        rows.append(
            {
                "symbol": symbol,
                "side": "long" if plan.get("side") == 1 else "short" if plan.get("side") == -1 else "neutral",
                "sideNumeric": plan.get("side"),
                "trend": plan.get("trend"),
                "volatility": plan.get("volatility"),
                "liquidity": plan.get("liquidity"),
                "crowding": plan.get("crowding"),
                "risk": plan.get("risk"),
                "pattern": plan.get("pattern"),
                "trigger": plan.get("trigger"),
                "invalid": plan.get("invalid"),
                "target": plan.get("target"),
                "asOfUtc": model.iso_utc(plan.get("at")),
                "costGatePass": candidate.get("gatePass"),
                "eligible": candidate.get("eligible"),
                "score": candidate.get("score"),
            }
        )
    return rows


def _q47_workbench(
    round_two: Mapping[str, Any],
    round_three: Mapping[str, Any],
    round_four: Mapping[str, Any],
    local_status_meta: Mapping[str, Any],
    audit: Mapping[str, Any],
) -> dict[str, Any]:
    latest_frame_ms = audit["periods"]["4H"]["end"]
    report_as_of = model.to_utc(REPORT_AS_OF)
    data_age_seconds = (report_as_of - model.to_utc(latest_frame_ms)).total_seconds()
    current_reasons = {
        "serviceStatus": "no_live_probe_in_offline_runner",
        "account": "exchange_account_not_verified",
        "positions": "exchange_positions_not_verified",
        "orders": "exchange_orders_not_verified",
        "fills": "exchange_fills_not_verified",
        "riskEvents": "runtime_risk_events_not_verified",
    }
    data_matrix = model.workbench_panel_matrix(
        {
            "environment": True,
            "serviceStatus": False,
            "account": False,
            "markets": True,
            "strategyEvidence": True,
            "waitReason": True,
            "positions": False,
            "orders": False,
            "fills": False,
            "decisions": True,
            "riskEvents": False,
            "researchStatus": True,
        },
        reasons=current_reasons,
    )
    current_ui_display = [
        {
            "key": "environment",
            "label": "当前环境",
            "present": True,
            "completeness": "partial",
            "source": "Workbench read-only tag and UnifiedAccount compact header",
            "gap": "single shadow label, no single three-environment switch",
        },
        {
            "key": "serviceStatus",
            "label": "服务与数据状态",
            "present": False,
            "completeness": "none",
            "source": "Workbench freshness alert only",
            "gap": "no unified service health center",
        },
        {
            "key": "account",
            "label": "账户权益、今日及累计净收益、当前回撤",
            "present": True,
            "completeness": "partial",
            "source": "UnifiedAccount compact shadow summary",
            "gap": "no demo or live account summary on homepage",
        },
        {
            "key": "markets",
            "label": "四市场、多周期 K 线、支撑阻力与市场状态",
            "present": True,
            "completeness": "partial",
            "source": "Workbench four-market switch, chart and diagnosis",
            "gap": "market state is structural diagnosis rather than live execution regime",
        },
        {
            "key": "strategyEvidence",
            "label": "主策略方向、多空证据、交易成本与风险预算",
            "present": True,
            "completeness": "partial",
            "source": "Workbench structure plans",
            "gap": "cost and portfolio risk budget are not co-located on homepage",
        },
        {
            "key": "waitReason",
            "label": "等待理由与 AI 辅助分析",
            "present": True,
            "completeness": "partial",
            "source": "Workbench price-action diagnosis and AI preview entry",
            "gap": "no real AI task output",
        },
        {
            "key": "positions",
            "label": "持仓",
            "present": False,
            "completeness": "none",
            "source": "Not rendered on homepage",
            "gap": "only available on strategy detail pages",
        },
        {
            "key": "orders",
            "label": "活动订单",
            "present": False,
            "completeness": "none",
            "source": "Not rendered on homepage",
            "gap": "only available on strategy detail pages",
        },
        {
            "key": "fills",
            "label": "成交",
            "present": False,
            "completeness": "none",
            "source": "Not rendered on homepage",
            "gap": "no unified homepage fills view",
        },
        {
            "key": "decisions",
            "label": "决策",
            "present": False,
            "completeness": "none",
            "source": "UnifiedAccount hides recent decisions in compact mode",
            "gap": "homepage compact summary omits decision history",
        },
        {
            "key": "riskEvents",
            "label": "风控事件",
            "present": False,
            "completeness": "none",
            "source": "Not rendered on homepage",
            "gap": "no risk event feed on homepage",
        },
        {
            "key": "researchStatus",
            "label": "研究状态",
            "present": False,
            "completeness": "none",
            "source": "Research status lives under quant research",
            "gap": "no homepage research queue or task status",
        },
    ]
    fixture_state = {
        "environment": {
            "active": "demo",
            "label": "OKX 模拟盘",
            "default": True,
            "realMoney": False,
        },
        "serviceStatus": {
            "overall": "UNKNOWN",
            "dataStatus": "STALE",
            "dataAsOfUtc": model.iso_utc(latest_frame_ms),
            "dataAgeSeconds": data_age_seconds,
            "reason": "offline_cached_frames_not_live_service_probe",
        },
        "account": {
            "equityUsdt": 201.25,
            "todayNetPnlUsdt": 1.25,
            "cumulativeNetPnlUsdt": 1.25,
            "currentDrawdownUsdt": 0.4,
            "actualPrincipalUsdt": 200.0,
        },
        "markets": _cached_market_plans(round_two, round_three),
        "strategyEvidence": {
            "primaryStrategy": round_two.get("primary"),
            "direction": "neutral",
            "longEvidence": "Round 2 QQQ/SPY cached conditional plans; Round 3 deterministic decisions reject new risk.",
            "shortEvidence": "Round 3 BTC/XAU/QQQ/SPY cached candidates all rejected by cost and portfolio gates.",
            "tradeCost": "Round 3 per-side commission/spread/slippage plus funding and opportunity cost.",
            "riskBudget": {
                "singleTradeUsdt": model.MAX_SINGLE_RISK_USDT,
                "portfolioUsdt": model.TOTAL_RISK_BUDGET_USDT,
                "usedUsdt": None,
            },
        },
        "waitReason": {
            "known": True,
            "summary": round_two.get("decision"),
            "perMarket": [
                {"symbol": item["symbol"], "reason": item["pattern"], "side": item["side"]}
                for item in _cached_market_plans(round_two, round_three)
            ],
            "aiAnalysis": {
                "available": False,
                "reason": "ai_provider_not_configured_and_zero_calls",
                "manualPreviewOnly": True,
            },
        },
        "positions": [
            {
                "positionId": "fixture-demo-btc-long",
                "symbol": "BTC",
                "side": "long",
                "contracts": 0.05,
                "entryPrice": 86000.0,
                "strategyId": "fixture-strategy",
            }
        ],
        "orders": [
            {
                "orderId": "fixture-order-open",
                "symbol": "BTC",
                "purpose": "open",
                "status": "open",
                "quantity": 0.01,
            }
        ],
        "fills": [
            {
                "fillId": "fixture-fill-open",
                "orderId": "fixture-order-open",
                "symbol": "BTC",
                "quantity": 0.01,
                "price": 86100.0,
            }
        ],
        "decisions": [
            {
                "decisionId": item.get("instance"),
                "symbol": item.get("symbol"),
                "action": item.get("action"),
                "reasons": item.get("reasons"),
                "provenance": "round-three.json#/q32Deterministic/decisions",
            }
            for item in round_three.get("q32Deterministic", {}).get("decisions", [])
        ],
        "riskEvents": [
            {
                "eventId": "fixture-circuit-open-halt",
                "level": "open_halted",
                "reason": "drawdown_8pct_open_halt",
                "provenance": "round-four.json#/q46Compounding/fixedPath",
            }
        ],
        "researchStatus": {
            "roundThreeReportAvailable": True,
            "roundFourReportAvailable": True,
            "schedulerDaemonRunning": False,
            "aiCalls": round_three.get("aiCost", {}).get("calls"),
            "localSnapshotAvailable": local_status_meta.get("available"),
        },
    }
    fixture_matrix = model.workbench_panel_matrix(
        {key: True for key, _ in model.WORKBENCH_PANELS}
    )
    return {
        "status": "offline_fixture_complete_live_operational_state_unverified",
        "fixtureProvenance": "deterministic_offline_fixture_with_cached_round2_round3_market_evidence",
        "currentDataAvailability": _jsonable(data_matrix),
        "currentAvailabilityMeaning": (
            "Whether cached offline evidence can populate the round-five data model without inventing live values. "
            "This does not describe whether the existing production UI currently renders the panel."
        ),
        "currentUiDisplay": current_ui_display,
        "currentUiSummary": {
            "presentPanelCount": sum(item["present"] for item in current_ui_display),
            "completePanelCount": sum(item["completeness"] == "complete" for item in current_ui_display),
            "source": "source_inventory_of_existing_Workbench_and_UnifiedAccount",
        },
        "fixtureCoverage": _jsonable(fixture_matrix),
        "fixtureState": _jsonable(fixture_state),
        "cachedEvidence": {
            "marketPlanCount": len(fixture_state["markets"]),
            "roundThreeDecisionCount": len(fixture_state["decisions"]),
            "roundThreeCostGate": round_three.get("q28CostGate", {}).get("summary"),
            "roundFourKeyResults": round_four.get("summary", {}).get("keyResults"),
            "latest4HCloseUtc": model.iso_utc(latest_frame_ms),
            "dataAgeSecondsAtReport": data_age_seconds,
        },
        "liveUnknownFields": [
            "serviceHealth",
            "exchangeEquity",
            "todayAndCumulativeExchangeNetPnl",
            "activeOrders",
            "historicalFills",
            "runtimeRiskEvents",
            "aiResearchTaskProgress",
        ],
        "productionGaps": [
            "homepage_lacks_three_environment_summary",
            "homepage_lacks_active_orders_fills_and_runtime_risk_events",
            "homepage_compact_shadow_account_hides_decisions_and_events",
            "homepage_lacks_live_research_task_status",
        ],
    }


def _q48_auto_trading(local_status_meta: Mapping[str, Any]) -> dict[str, Any]:
    session = {"sessionId": "fixture-demo-session-1", "environment": "demo"}
    scenarios = []
    specs = (
        ("defaultDemo", "demo", "demo", False, True, True),
        ("demoToShadow", "demo", "shadow", True, True, True),
        ("shadowToDemo", "shadow", "demo", False, True, True),
        ("demoToRealWithoutAuthorization", "demo", "real", False, True, False),
        ("demoToRealWithoutTradePermission", "demo", "real", True, False, False),
        ("demoToRealWithIndependentAuthorization", "demo", "real", True, True, True),
    )
    for name, current, target, real_authorization, actor_can_trade, expected_allowed in specs:
        decision = model.switch_environment(
            current,
            target,
            running_sessions=(session,),
            real_authorization=real_authorization,
            actor_can_trade=actor_can_trade,
        )
        _require(decision.allowed is expected_allowed, f"environment scenario {name} mismatch")
        _require(not decision.auto_started, f"environment scenario {name} auto-started a strategy")
        _require(decision.session_ids_before == decision.session_ids_after, f"environment scenario {name} changed sessions")
        scenarios.append({"name": name, "decision": _jsonable(decision)})
    return {
        "status": "offline_environment_switch_state_machine_verified",
        "defaultEnvironment": model.DEFAULT_ENVIRONMENT.value,
        "environmentCount": 3,
        "environmentOrder": ["shadow", "demo", "real"],
        "policies": {
            key.value: _jsonable(value)
            for key, value in model.ENVIRONMENT_POLICIES.items()
        },
        "isolation": {
            "funds": ["shadow", "demo", "real"],
            "orders": ["shadow", "demo", "real"],
            "accounts": ["shadow", "demo", "real"],
            "permissions": ["shadow", "demo", "real"],
            "risk": ["shadow", "demo", "real"],
            "ledgers": ["shadow", "demo", "real"],
            "shadowCanSendExchangeOrders": False,
            "demoCanSendRealOrders": False,
            "realRequiresIndependentAuthorization": True,
        },
        "switchScenarios": scenarios,
        "switchNeverStartsStrategy": all(
            item["decision"]["autoStarted"] is False
            and item["decision"]["startedStrategyIds"] == []
            for item in scenarios
        ),
        "switchNeverChangesRunningSessions": all(
            item["decision"]["sessionIdsBefore"] == item["decision"]["sessionIdsAfter"]
            for item in scenarios
        ),
        "explicitStartSeparate": True,
        "cachedRuntimeEvidence": {
            "localSnapshotActive": local_status_meta.get("active"),
            "localSnapshotAtUtc": local_status_meta.get("atUtc"),
            "realAccountVerified": False,
        },
        "productionGaps": [
            "navigation_still_has_separate_demo_and_real_entries",
            "shadow_is_embedded_only_in_demo_and_research_views",
            "no_single_three_environment_switch_ui",
        ],
    }


def _cached_strategy_row(round_two: Mapping[str, Any]) -> Mapping[str, Any]:
    rows = [item for item in round_two.get("rows", []) if item.get("key") == "legacy"]
    _require(len(rows) == 1, "round-two legacy strategy row missing or ambiguous")
    return rows[0]


def _q49_strategy_detail(
    round_two: Mapping[str, Any],
    round_three: Mapping[str, Any],
    round_four: Mapping[str, Any],
    round_two_meta: Mapping[str, Any],
    round_three_meta: Mapping[str, Any],
    round_four_meta: Mapping[str, Any],
) -> dict[str, Any]:
    row = _cached_strategy_row(round_two)
    backtest = {
        "source": "output/v12-local/round-two.json#/rows/key=legacy",
        "trainNetUsdt": row["train"]["net"],
        "trainTrades": row["train"]["trades"],
        "trainDrawdownFraction": row["train"]["dd"],
        "stressNetUsdt": row["stress"]["net"],
        "stressTrades": row["stress"]["trades"],
        "stressDrawdownFraction": row["stress"]["dd"],
        "capitalCosts": row["test"].get("capitalCosts"),
    }
    out_of_sample = {
        "kind": "round2_internal_validation_not_independent_oos",
        "independentOutOfSample": False,
        "testNetUsdt": row["test"]["net"],
        "testTrades": row["test"]["trades"],
        "testDrawdownFraction": row["test"]["dd"],
        "testNetReturnPercent": row["test"].get("annual"),
        "grade": row.get("grade"),
    }
    detail = model.build_strategy_version(
        strategy_id="strategy:4h-region-legacy",
        name=row["name"],
        version="V12.2/legacy",
        mechanism="4H price-action region signal evaluated in Round 2 under the shared 200 USDT cost and risk model.",
        factors=("price_action", "support_resistance", "funding"),
        entry_rules=(
            "Use a closed 4H region signal and replay the next eligible entry under Round 2 timing rules.",
        ),
        exit_rules=(
            "Use the Round 2 fixed holding and risk replay; no order is emitted by this offline report.",
        ),
        products=model.ASSETS,
        timeframes=("4H",),
        invalidation_conditions=(
            row["reason"],
            "No independent out-of-sample verification or formal promotion evidence is present.",
        ),
        backtest=backtest,
        out_of_sample=out_of_sample,
        shadow=None,
        demo=None,
        live=None,
        drawdown={
            "trainFraction": row["train"]["dd"],
            "validationFraction": row["test"]["dd"],
            "stressFraction": row["stress"]["dd"],
        },
        positions=(),
        promotion_record={
            "approved": False,
            "highestStage": None,
            "reason": "no_formal_promotion_evidence",
            "roundFourPromotionApproved": round_four["q44Promotion"]["approved"],
        },
        elimination_records=(
            {
                "grade": row["grade"],
                "reason": row["reason"],
                "stage": "round2_challenger_review",
                "evidence": "output/v12-local/round-two.json#/rows/key=legacy",
            },
        ),
        evidence_refs=(
            "output/v12-local/round-two.json#/rows/key=legacy",
            f"output/v12-local/round-two.json#identity/{round_two_meta['id']}",
            "output/v12-local/round-three.json#/q32Deterministic",
            "output/v12-local/round-four.json#/q44Promotion",
        ),
    )
    payload = {
        "orderId": "fixture-order-001",
        "strategyId": detail.strategy_id,
        "version": detail.version,
        "environment": "shadow",
        "symbol": "BTC",
        "side": "long",
        "quantity": 0.01,
        "trigger": 86000.0,
        "stop": 84600.0,
        "targets": [88800.0, 90200.0],
    }
    order = {
        "orderId": payload["orderId"],
        "strategyId": detail.strategy_id,
        "version": detail.version,
        "definitionDigest": detail.definition_digest,
        "evidenceDigest": detail.evidence_digest,
        "payload": payload,
        "payloadDigest": digest(encode(payload)),
        "createdAt": "2026-12-16T12:00:00Z",
    }
    traced = model.trace_order(order, (detail,))
    invalid_results = []
    for name, mutation in (
        ("wrongDefinitionDigest", {"definitionDigest": "0" * 64}),
        ("wrongEvidenceDigest", {"evidenceDigest": "1" * 64}),
        ("wrongPayloadDigest", {"payloadDigest": "2" * 64}),
    ):
        invalid_order = dict(order)
        invalid_order.update(mutation)
        try:
            model.trace_order(invalid_order, (detail,))
        except model.StrategyTraceError as error:
            invalid_results.append({"name": name, "rejected": True, "reason": str(error)})
        else:
            invalid_results.append({"name": name, "rejected": False, "reason": None})
    alternate_version = model.build_strategy_version(
        strategy_id=detail.strategy_id,
        name=detail.name,
        version="V12.2/legacy-next",
        mechanism=detail.mechanism,
        factors=detail.factors,
        entry_rules=detail.entry_rules,
        exit_rules=detail.exit_rules,
        products=detail.products,
        timeframes=detail.timeframes,
        invalidation_conditions=detail.invalidation_conditions,
        backtest=detail.backtest,
        out_of_sample=detail.out_of_sample,
        shadow=detail.shadow,
        demo=detail.demo,
        live=detail.live,
        drawdown=detail.drawdown,
        positions=detail.positions,
        promotion_record=detail.promotion_record,
        elimination_records=detail.elimination_records,
        evidence_refs=detail.evidence_refs,
    )
    changed_evidence = model.build_strategy_version(
        strategy_id=detail.strategy_id,
        name=detail.name,
        version=detail.version,
        mechanism=detail.mechanism,
        factors=detail.factors,
        entry_rules=detail.entry_rules,
        exit_rules=detail.exit_rules,
        products=detail.products,
        timeframes=detail.timeframes,
        invalidation_conditions=detail.invalidation_conditions,
        backtest={**detail.backtest, "trainNetUsdt": detail.backtest["trainNetUsdt"] + 1.0},
        out_of_sample=detail.out_of_sample,
        shadow=detail.shadow,
        demo=detail.demo,
        live=detail.live,
        drawdown=detail.drawdown,
        positions=detail.positions,
        promotion_record=detail.promotion_record,
        elimination_records=detail.elimination_records,
        evidence_refs=detail.evidence_refs,
    )
    _require(all(item["rejected"] for item in invalid_results), "invalid order trace did not fail closed")
    _require(alternate_version.definition_digest != detail.definition_digest, "version change did not alter definition digest")
    _require(alternate_version.evidence_digest == detail.evidence_digest, "version-only change altered evidence digest")
    _require(changed_evidence.evidence_digest != detail.evidence_digest, "evidence change did not alter evidence digest")
    return {
        "status": "offline_strategy_provenance_complete_live_order_history_unverified",
        "cachedStrategy": _jsonable(detail),
        "fieldCoverage": {
            "name": "cached",
            "version": "offline_fixture",
            "mechanism": "offline_fixture",
            "factors": "offline_fixture",
            "entryRules": "offline_fixture",
            "exitRules": "offline_fixture",
            "productsAndTimeframes": "cached",
            "backtestAndInternalOos": "cached",
            "shadow": "unknown",
            "demo": "unknown",
            "live": "unknown",
            "drawdown": "cached",
            "positions": "unknown",
            "invalidation": "cached",
            "promotionAndElimination": "cached",
        },
        "orderTraceFixture": {
            "provenance": "deterministic_offline_fixture_order_not_execution",
            "order": _jsonable(order),
            "trace": _jsonable(traced),
            "clickbackTarget": "output/v12-local/round-two.json#/rows/key=legacy",
        },
        "invalidTraceFixtures": invalid_results,
        "versionSensitivity": {
            "definitionDigestChangesWithVersion": True,
            "evidenceDigestChangesWithEvidence": True,
            "sameStrategyIdAcrossVersions": alternate_version.strategy_id == detail.strategy_id,
        },
        "cachedCrossReportEvidence": {
            "roundTwoId": round_two_meta["id"],
            "roundThreeDecisions": len(round_three.get("q32Deterministic", {}).get("decisions", [])),
            "roundFourPromotionApproved": round_four["q44Promotion"]["approved"],
            "roundFourHighestStage": round_four["q44Promotion"]["highestStage"],
        },
        "liveOrderEvidenceAvailable": False,
        "productionGap": "Current live session rows store templateId/parameters but no immutable version/evidence snapshot per order.",
    }


def _q50_decision_trace(round_three: Mapping[str, Any]) -> dict[str, Any]:
    valid_plan = {
        "trigger": 86000.0,
        "stop": 84600.0,
        "targets": [88800.0, 90200.0],
        "quantity": 0.05,
        "exitRules": ["stop_loss", "time_exit_12h", "take_profit"],
    }
    valid_short_plan = {
        "trigger": 86000.0,
        "stop": 87400.0,
        "targets": [83200.0, 82000.0],
        "quantity": 0.05,
        "exitRules": ["stop_loss", "time_exit_12h", "take_profit"],
    }
    trade = model.evaluate_decision(
        symbol="BTC",
        side=1,
        signal_at="2026-12-16T00:00:00Z",
        triggered=True,
        pending_conditions=(),
        data_fresh=True,
        evidence_verified=True,
        cost_coverage_usdt=18.0,
        minimum_cost_coverage_usdt=12.0,
        required_risk_usdt=1.0,
        available_risk_usdt=2.0,
        trade_plan=valid_plan,
    )
    wait = model.evaluate_decision(
        symbol="QQQ",
        side=1,
        signal_at="2026-12-16T04:00:00Z",
        triggered=False,
        pending_conditions=("close_above_resistance", "confirm_volume"),
        data_fresh=True,
        evidence_verified=True,
        cost_coverage_usdt=15.0,
        minimum_cost_coverage_usdt=12.0,
        required_risk_usdt=1.0,
        available_risk_usdt=2.0,
        trade_plan=None,
    )
    reject = model.evaluate_decision(
        symbol="XAU",
        side=-1,
        signal_at="2026-12-16T08:00:00Z",
        triggered=True,
        pending_conditions=(),
        data_fresh=True,
        evidence_verified=True,
        cost_coverage_usdt=4.0,
        minimum_cost_coverage_usdt=12.0,
        required_risk_usdt=1.0,
        available_risk_usdt=0.4,
        trade_plan=valid_short_plan,
    )
    recomputed_wait = model.evaluate_decision(
        symbol=wait.input["symbol"],
        side=wait.input["side"],
        signal_at=wait.input["signalAtUtc"],
        triggered=wait.input["triggered"],
        pending_conditions=tuple(wait.input["pendingConditions"]),
        data_fresh=wait.input["dataFresh"],
        evidence_verified=wait.input["evidenceVerified"],
        cost_coverage_usdt=wait.input["costCoverageUsdt"],
        minimum_cost_coverage_usdt=wait.input["minimumCostCoverageUsdt"],
        required_risk_usdt=wait.input["requiredRiskUsdt"],
        available_risk_usdt=wait.input["availableRiskUsdt"],
        trade_plan=wait.input["tradePlan"],
    )
    _require(wait.trace_digest == recomputed_wait.trace_digest, "decision historical recomputation mismatch")
    ai_note = model.attach_ai_note(wait, "AI 只补充说明待满足条件，不能改变最终等待决定。", provider="fixture-provider")
    _require(ai_note["decisionUnchanged"], "AI note changed decision")
    cached = []
    for decision in round_three.get("q32Deterministic", {}).get("decisions", []):
        cached.append(
            {
                "decisionId": digest(encode(decision)),
                "sourceId": decision.get("instance"),
                "symbol": decision.get("symbol"),
                "side": decision.get("side"),
                "action": decision.get("action"),
                "approved": decision.get("approved"),
                "reasons": decision.get("reasons"),
                "rawChecksAvailable": False,
                "provenance": "output/v12-local/round-three.json#/q32Deterministic/decisions",
            }
        )
    return {
        "status": "offline_decision_contract_verified_live_order_trace_incomplete",
        "decisionFixtures": [
            {"name": "trade", "fullPlanIncluded": True, "trace": _jsonable(trade)},
            {"name": "wait", "fullPlanIncluded": False, "trace": _jsonable(wait)},
            {"name": "reject", "fullPlanIncluded": True, "trace": _jsonable(reject)},
        ],
        "cachedRoundThreeDecisions": cached,
        "cachedCostGateSummary": round_three.get("q28CostGate", {}).get("summary"),
        "aiAdvisoryFixture": ai_note,
        "historicalRecompute": {
            "recomputedTraceDigest": recomputed_wait.trace_digest,
            "matchesStoredTrace": wait.trace_digest == recomputed_wait.trace_digest,
        },
        "dynamicTextPolicy": {
            "summaryDerivedFromInputs": True,
            "fixedNarrativeAllowed": False,
            "fabricatedEventsAllowed": False,
            "aiMayGuessReasons": False,
        },
        "liveDecisionHistoryAvailable": False,
        "productionGap": "Live session logs/current variables do not yet form an immutable per-decision record linked to order outcome.",
    }


def _chart_markets(frames: Mapping[str, Any], symbol: str) -> list[list[Any]]:
    return frames["4H"]["assets"][symbol]["bars"]


def _chart_atr(bars: Sequence[Sequence[Any]], index: int, window: int = 14) -> float:
    _require(index >= 1, "chart ATR requires a prior bar")
    start = max(1, index - window + 1)
    ranges = []
    for position in range(start, index + 1):
        previous_close = float(bars[position - 1][4])
        _, _, high, low, _ = (float(value) for value in bars[position][:5])
        ranges.append(max(high - low, abs(high - previous_close), abs(low - previous_close)))
    return max(1e-12, math.fsum(ranges) / len(ranges))


def _derived_chart_zone(
    bars: Sequence[Sequence[Any]],
    index: int,
    kind: str,
) -> tuple[dict[str, float], dict[str, Any]]:
    _require(kind in {"support", "resistance"}, "invalid zone kind")
    prior_start = max(0, index - 6)
    prior = bars[prior_start:index]
    _require(len(prior) >= 3, "insufficient prior bars for derived chart zone")
    support_level = min(float(row[3]) for row in prior)
    resistance_level = max(float(row[2]) for row in prior)
    atr = _chart_atr(bars, index)
    center = support_level if kind == "support" else resistance_level
    band = max(atr * 0.15, center * 1e-6)
    zone = {
        "lower": max(1e-12, center - band),
        "center": center,
        "upper": center + band,
    }
    source = {
        "method": "prior_6_4h_low_high_with_0.15_atr_band",
        "kind": kind,
        "barIndex": index,
        "priorStartIndex": prior_start,
        "priorEndIndex": index - 1,
        "priorSupportLow": support_level,
        "priorResistanceHigh": resistance_level,
        "atrWindow": 14,
        "atr": atr,
        "bandAtr": 0.15,
        "bandWidth": band,
        "barOpenUtc": model.iso_utc(bars[index][0]),
        "evidence": "output/v12-local/round2/frames.json#/4H/QQQ",
    }
    return zone, source


def _q51_chart_layers(
    frames: Mapping[str, Any],
    round_two: Mapping[str, Any],
    round_three: Mapping[str, Any],
    round_four: Mapping[str, Any],
) -> dict[str, Any]:
    bars = _chart_markets(frames, "BTC")
    _require(bool(bars), "BTC 4H bars missing")
    latest_bar = bars[-1]
    latest_ms = int(latest_bar[0])
    latest_close = float(latest_bar[4])
    trade = round_four["q42DynamicExits"]["variants"]["fixed_stop"]["trades"][0]
    trade_id = trade["tradeId"]
    exit_ms = int(trade["exitTime"])
    entry_ms = exit_ms - int(trade["barsHeld"]) * 4 * 3600 * 1000
    entry_bar = min(bars, key=lambda row: abs(int(row[0]) - entry_ms))
    entry_price = float(entry_bar[1])
    entry_at = model.iso_utc(entry_ms)
    exit_at = model.iso_utc(exit_ms)
    plans = round_two.get("plans", [])
    qqq_plan = next(item for item in plans if item.get("symbol") == "QQQ")
    plan_at = qqq_plan["at"]
    qqq_bars = _chart_markets(frames, "QQQ")
    qqq_index = max(
        index for index, row in enumerate(qqq_bars) if int(row[0]) < int(plan_at)
    )
    support_zone, support_source = _derived_chart_zone(
        qqq_bars,
        qqq_index,
        "support",
    )
    resistance_zone, resistance_source = _derived_chart_zone(
        qqq_bars,
        qqq_index,
        "resistance",
    )
    opportunity = round_four["q43OpportunityQueue"]["cachedCandidates"]["opportunities"][0]
    opportunity_at = int(opportunity["instanceId"].rsplit(":", 1)[-1])
    base_state = {
        "symbol": "BTC",
        "period": "4H",
        "barOpenUtc": model.iso_utc(entry_ms),
        "evidenceMode": "cached_round4_trade",
    }
    trade_evidence = {
        "factorSnapshot": {
            "tradeId": trade_id,
            "entryBarUtc": model.iso_utc(entry_bar[0]),
            "entryOpen": entry_price,
        },
        "marketSnapshot": {
            "symbol": "BTC",
            "entryPrice": entry_price,
            "exitPrice": trade["exitPrice"],
            "finalStopPrice": trade["finalStopPrice"],
            "fillClassification": "historical_model_fill",
            "exchangeFill": False,
            "executionEvidence": "round4_q42_replay_fill_not_exchange_response",
        },
        "orderRefs": [trade_id],
        "finalPnlUsdt": trade["netPnlUsdt"],
    }
    common_refs = [
        "output/v12-local/round-four.json#/q42DynamicExits/variants/fixed_stop/trades/0",
    ]
    plan_evidence = {
        "factorSnapshot": {
            "trend": qqq_plan.get("trend"),
            "volatility": qqq_plan.get("volatility"),
            "pattern": qqq_plan.get("pattern"),
        },
        "marketSnapshot": {
            "symbol": "QQQ",
            "trigger": qqq_plan.get("trigger"),
            "invalid": qqq_plan.get("invalid"),
            "target": qqq_plan.get("target"),
        },
        "orderRefs": [],
        "finalPnlUsdt": None,
    }
    support_evidence = {
        "factorSnapshot": {
            "zone": support_zone,
            "zoneLevelSource": support_source,
        },
        "marketSnapshot": {
            "symbol": "QQQ",
            "barCloseUtc": model.iso_utc(plan_at),
            "lastCompletedBeforeDecision": float(qqq_bars[qqq_index][4]),
            "derivedSupportZone": support_zone,
        },
        "orderRefs": [],
        "finalPnlUsdt": None,
    }
    resistance_evidence = {
        "factorSnapshot": {
            "zone": resistance_zone,
            "zoneLevelSource": resistance_source,
        },
        "marketSnapshot": {
            "symbol": "QQQ",
            "barCloseUtc": model.iso_utc(plan_at),
            "lastCompletedBeforeDecision": float(qqq_bars[qqq_index][4]),
            "derivedResistanceZone": resistance_zone,
        },
        "orderRefs": [],
        "finalPnlUsdt": None,
    }
    plan_refs = [
        f"output/v12-local/round-two.json#/plans/symbol=QQQ",
        "output/v12-local/round-three.json#/q32Deterministic/decisions",
    ]
    zone_refs = [
        "output/v12-local/round2/frames.json#/4H/QQQ",
        "output/v12-local/round-two.json#/plans/symbol=QQQ",
    ]
    fixture_evidence = {
        "factorSnapshot": {
            "fixture": True,
            "note": "deterministic_offline_fixture_not_live_marker",
        },
        "marketSnapshot": {
            "symbol": "BTC",
            "latest4HClose": latest_close,
            "latestBarOpenUtc": model.iso_utc(latest_ms),
        },
        "orderRefs": [],
        "finalPnlUsdt": None,
    }
    markers = [
        {
            "id": "cached-support-qqq",
            "layer": "support",
            "symbol": "QQQ",
            "at": plan_at,
            "price": support_zone["center"],
            "zone": support_zone,
            "zoneLevelSource": support_source,
            "provenance": "cached_evidence",
            "evidenceRefs": zone_refs,
            "evidence": support_evidence,
            "stateAtMarker": {
                "symbol": "QQQ",
                "lastCompletedBeforeDecision": float(qqq_bars[qqq_index][4]),
                "derivedZone": support_zone,
                "zoneLevelSource": support_source,
            },
        },
        {
            "id": "cached-resistance-qqq",
            "layer": "resistance",
            "symbol": "QQQ",
            "at": plan_at,
            "price": resistance_zone["center"],
            "zone": resistance_zone,
            "zoneLevelSource": resistance_source,
            "provenance": "cached_evidence",
            "evidenceRefs": zone_refs,
            "evidence": resistance_evidence,
            "stateAtMarker": {
                "symbol": "QQQ",
                "lastCompletedBeforeDecision": float(qqq_bars[qqq_index][4]),
                "derivedZone": resistance_zone,
                "zoneLevelSource": resistance_source,
            },
        },
        {
            "id": "cached-trend-qqq",
            "layer": "trend",
            "symbol": "QQQ",
            "at": plan_at,
            "direction": "long" if qqq_plan.get("side") == 1 else "short" if qqq_plan.get("side") == -1 else "neutral",
            "provenance": "cached_evidence",
            "evidenceRefs": plan_refs,
            "evidence": plan_evidence,
            "stateAtMarker": qqq_plan,
        },
        {
            "id": "cached-entry-btc",
            "layer": "entry_long",
            "symbol": "BTC",
            "at": entry_at,
            "price": entry_price,
            "provenance": "cached_evidence",
            "evidenceRefs": common_refs,
            "evidence": trade_evidence,
            "stateAtMarker": base_state,
        },
        {
            "id": "fixture-entry-short-btc",
            "layer": "entry_short",
            "symbol": "BTC",
            "at": latest_ms,
            "price": latest_close,
            "provenance": "deterministic_offline_fixture",
            "evidenceRefs": ["deterministic_offline_fixture#q51/entry_short"],
            "evidence": fixture_evidence,
            "stateAtMarker": {"fixture": True, "actualOrder": False},
        },
        {
            "id": "cached-fill-btc",
            "layer": "actual_fill",
            "symbol": "BTC",
            "at": entry_at,
            "price": entry_price,
            "fillClassification": "historical_model_fill",
            "exchangeFill": False,
            "provenance": "cached_evidence",
            "evidenceRefs": common_refs,
            "evidence": trade_evidence,
            "stateAtMarker": {
                **base_state,
                "fillClassification": "historical_model_fill",
                "exchangeFill": False,
            },
        },
        {
            "id": "fixture-take-profit-btc",
            "layer": "take_profit",
            "symbol": "BTC",
            "at": latest_ms,
            "price": latest_close * 1.02,
            "provenance": "deterministic_offline_fixture",
            "evidenceRefs": ["deterministic_offline_fixture#q51/take_profit"],
            "evidence": fixture_evidence,
            "stateAtMarker": {"fixture": True, "actualOrder": False},
        },
        {
            "id": "cached-stop-btc",
            "layer": "stop_loss",
            "symbol": "BTC",
            "at": entry_at,
            "price": trade["finalStopPrice"],
            "provenance": "cached_evidence",
            "evidenceRefs": common_refs,
            "evidence": trade_evidence,
            "stateAtMarker": base_state,
        },
        {
            "id": "cached-cost-btc",
            "layer": "position_cost",
            "symbol": "BTC",
            "at": entry_at,
            "price": entry_price,
            "provenance": "cached_evidence",
            "evidenceRefs": common_refs,
            "evidence": trade_evidence,
            "stateAtMarker": base_state,
        },
        {
            "id": "cached-close-btc",
            "layer": "historical_close",
            "symbol": "BTC",
            "at": exit_at,
            "price": trade["exitPrice"],
            "provenance": "cached_evidence",
            "evidenceRefs": common_refs,
            "evidence": trade_evidence,
            "stateAtMarker": base_state,
        },
        {
            "id": "cached-risk-reject-btc",
            "layer": "risk_rejection",
            "symbol": "BTC",
            "at": opportunity_at,
            "provenance": "cached_evidence",
            "evidenceRefs": [
                "output/v12-local/round-four.json#/q43OpportunityQueue/cachedCandidates/opportunities/0",
            ],
            "evidence": {
                "factorSnapshot": opportunity,
                "marketSnapshot": {
                    "currentRegime": round_four["q43OpportunityQueue"]["cachedCandidates"].get("currentRegime"),
                    "dataFresh": opportunity.get("dataFresh"),
                    "evidenceVerified": opportunity.get("evidenceVerified"),
                    "executable": opportunity.get("executable"),
                },
                "orderRefs": [],
                "finalPnlUsdt": None,
            },
            "stateAtMarker": {
                "decision": round_four["q43OpportunityQueue"]["cachedCandidates"].get("decision"),
                "candidate": opportunity,
            },
        },
        {
            "id": "fixture-ai-analysis-btc",
            "layer": "ai_analysis_time",
            "symbol": "BTC",
            "at": latest_ms,
            "provenance": "deterministic_offline_fixture",
            "evidenceRefs": [
                "deterministic_offline_fixture#q51/ai_analysis_time",
                "output/v12-local/round-three.json#/aiResearch/calls",
            ],
            "evidence": fixture_evidence,
            "stateAtMarker": {
                "fixtureOnly": True,
                "actualAiCallsObserved": round_three.get("aiResearch", {}).get("calls"),
                "reason": "no_real_ai_analysis_time_exists",
            },
        },
    ]
    matrix = model.chart_layer_matrix(markers)
    clickbacks = {
        "actualFill": model.chart_marker_clickback("cached-fill-btc", markers),
        "riskRejection": model.chart_marker_clickback("cached-risk-reject-btc", markers),
    }
    return {
        "status": "offline_layer_contract_verified_marker_history_partial",
        "matrix": _jsonable(matrix),
        "defaultEnabledLayers": matrix["defaultEnabled"],
        "toggleFixture": {
            "withoutToggles": _jsonable(model.enabled_chart_layers()),
            "custom": _jsonable(
                model.enabled_chart_layers(
                    {
                        "support": False,
                        "trend": True,
                        "take_profit": True,
                        "ai_analysis_time": True,
                    }
                )
            ),
        },
        "clickbackFixtures": _jsonable(clickbacks),
        "cachedMarkerCount": sum(item["cachedMarkerCount"] for item in matrix["layers"]),
        "fixtureMarkerCount": sum(item["fixtureMarkerCount"] for item in matrix["layers"]),
        "layersWithoutCachedEvidence": [
            item["key"]
            for item in matrix["layers"]
            if not item["availableFromCachedEvidence"]
        ],
        "supportResistanceDerivation": {
            "source": "output/v12-local/round2/frames.json#/4H/QQQ",
            "supportZone": support_zone,
            "supportSource": support_source,
            "resistanceZone": resistance_zone,
            "resistanceSource": resistance_source,
            "usesPlanTriggerOrInvalidAsZone": False,
        },
        "actualFillEvidenceBoundary": {
            "classification": "historical_model_fill",
            "exchangeFill": False,
            "source": "output/v12-local/round-four.json#/q42DynamicExits/variants/fixed_stop/trades/0",
            "label": "模型历史成交（非交易所成交回报）",
        },
        "liveTradeOverlayAvailable": False,
        "productionGaps": [
            "missing_entry_fill_take_profit_stop_cost_close_rejection_ai_marker_layers",
            "missing_marker_to_factor_market_order_pnl_clickback",
            "no_verified_exchange_fill_evidence_for_live_actual_fill_layer",
            "workbench_plot_lacks_zoom_and_fullscreen",
        ],
    }


def _income_fixture_trades() -> list[dict[str, Any]]:
    trades = [
        {
            "tradeId": "fixture-btc-prior",
            "openedAt": "2026-12-13T10:00:00Z",
            "closedAt": "2026-12-13T15:00:00Z",
            "symbol": "BTC",
            "side": "long",
            "grossPnlUsdt": 1.5,
            "feesUsdt": 0.05,
            "fundingUsdt": 0.02,
            "executionDeviationUsdt": 0.03,
            "expectedNetPnlUsdt": 1.3,
            "marginUsdt": 40.0,
            "plannedRiskUsdt": 0.6,
            "orderIds": ["fixture-order-prior"],
            "reason": "cached_style_region_take_profit_fixture",
            "strategyId": "strategy:4h-region-legacy",
            "strategyVersion": "V12.2/legacy",
        },
        {
            "tradeId": "fixture-btc-long",
            "openedAt": "2026-12-15T12:00:00Z",
            "closedAt": "2026-12-15T16:30:00Z",
            "symbol": "BTC",
            "side": "long",
            "grossPnlUsdt": 3.0,
            "feesUsdt": 0.1,
            "fundingUsdt": 0.02,
            "executionDeviationUsdt": 0.05,
            "expectedNetPnlUsdt": 2.5,
            "marginUsdt": 60.0,
            "plannedRiskUsdt": 0.8,
            "orderIds": ["fixture-order-btc-long"],
            "reason": "take_profit_fixture",
            "strategyId": "strategy:4h-region-legacy",
            "strategyVersion": "V12.2/legacy",
        },
        {
            "tradeId": "fixture-xau-short",
            "openedAt": "2026-12-15T15:00:00Z",
            "closedAt": "2026-12-16T02:00:00Z",
            "symbol": "XAU",
            "side": "short",
            "grossPnlUsdt": -1.5,
            "feesUsdt": 0.08,
            "fundingUsdt": -0.02,
            "executionDeviationUsdt": 0.04,
            "expectedNetPnlUsdt": -1.2,
            "marginUsdt": 35.0,
            "plannedRiskUsdt": 0.7,
            "orderIds": ["fixture-order-xau-short"],
            "reason": "stop_loss_fixture",
            "strategyId": "strategy:4h-region-legacy",
            "strategyVersion": "V12.2/legacy",
        },
        {
            "tradeId": "fixture-qqq-long",
            "openedAt": "2026-12-16T12:00:00Z",
            "closedAt": "2026-12-16T16:00:00Z",
            "symbol": "QQQ",
            "side": "long",
            "grossPnlUsdt": 2.2,
            "feesUsdt": 0.07,
            "fundingUsdt": 0.03,
            "executionDeviationUsdt": 0.03,
            "expectedNetPnlUsdt": 2.0,
            "marginUsdt": 45.0,
            "plannedRiskUsdt": 0.75,
            "orderIds": ["fixture-order-qqq-long"],
            "reason": "manual_take_profit_fixture",
            "strategyId": "strategy:4h-region-legacy",
            "strategyVersion": "V12.2/legacy",
        },
        {
            "tradeId": "fixture-spy-short",
            "openedAt": "2026-12-16T20:00:00Z",
            "closedAt": "2026-12-17T00:00:00Z",
            "symbol": "SPY",
            "side": "short",
            "grossPnlUsdt": -0.8,
            "feesUsdt": 0.1,
            "fundingUsdt": -0.01,
            "executionDeviationUsdt": 0.04,
            "expectedNetPnlUsdt": -0.6,
            "marginUsdt": 30.0,
            "plannedRiskUsdt": 0.65,
            "orderIds": ["fixture-order-spy-short"],
            "reason": "time_exit_fixture",
            "strategyId": "strategy:4h-region-legacy",
            "strategyVersion": "V12.2/legacy",
        },
    ]
    for trade in trades:
        trade["accountId"] = "fixture-account-demo"
        trade["environment"] = "demo"
    return trades


def _q52_income_center(
    round_two: Mapping[str, Any],
    round_three: Mapping[str, Any],
    round_four: Mapping[str, Any],
    local_status: Mapping[str, Any] | None,
    local_status_meta: Mapping[str, Any],
) -> dict[str, Any]:
    inception = "2026-12-12T16:00:00Z"
    as_of = "2026-12-17T04:00:00Z"
    decisions = [
        {
            "at": "2026-12-14T02:00:00Z",
            "symbol": "BTC",
            "decision": "wait",
            "reason": "cost_gate_and_portfolio_gate_not_passed",
        },
        {
            "at": "2026-12-15T02:00:00Z",
            "symbol": "XAU",
            "decision": "wait",
            "reason": "signal_not_triggered",
        },
    ]
    fixture = model.calculate_income_center(
        as_of,
        _income_fixture_trades(),
        inception=inception,
        principal_usdt=200.0,
        risk_budget_usdt=model.TOTAL_RISK_BUDGET_USDT,
        decisions=decisions,
    )
    _require(math.isclose(fixture["periods"]["today"]["netPnlUsdt"], 1.18, abs_tol=1e-9), "Q52 today fixture mismatch")
    _require(math.isclose(fixture["periods"]["yesterday"]["netPnlUsdt"], 1.23, abs_tol=1e-9), "Q52 yesterday fixture mismatch")
    _require(math.isclose(fixture["periods"]["week"]["netPnlUsdt"], 2.41, abs_tol=1e-9), "Q52 week fixture mismatch")
    _require(math.isclose(fixture["periods"]["month"]["netPnlUsdt"], 3.85, abs_tol=1e-9), "Q52 month fixture mismatch")
    _require(
        math.isclose(fixture["attribution"]["total"]["netPnlUsdt"], 3.85, abs_tol=1e-9),
        "Q52 attribution total mismatch",
    )
    boundary_trade = next(item for item in fixture["trades"] if item["tradeId"] == "fixture-btc-long")
    _require(boundary_trade["beijingDate"] == "2026-12-16", "Q52 Beijing calendar boundary mismatch")
    _require(boundary_trade["utcDate"] == "2026-12-15", "Q52 UTC date preservation mismatch")
    _require(
        boundary_trade["settlementCycleStartUtc"] == "2026-12-15T16:00:00Z",
        "Q52 settlement cycle boundary mismatch",
    )
    q45 = round_four["q45Audit"]["offlineSimulatorFixture"]["audit"]
    by_product_side = []
    for key, item in sorted(q45["metrics"].items()):
        fees = item["openingFees"] + item["closingFees"]
        gross = item["periodGrossPnl"]
        funding = item["settledFunding"]
        actual_net = item["actualNet"]
        _require(
            math.isclose(gross - fees + funding, actual_net, abs_tol=1e-9),
            f"Q45 cached attribution mismatch for {key}",
        )
        by_product_side.append(
            {
                "key": key,
                "symbol": item["symbol"],
                "side": item["side"],
                "grossPnlUsdt": gross,
                "feesUsdt": fees,
                "fundingUsdt": funding,
                "executionDeviationUsdt": 0.0,
                "actualNetUsdt": actual_net,
                "referenceSlippageEmbeddedUsdt": item["slippage"]["cost"],
                "referenceSlippageDeductedTwice": False,
            }
        )
    q45_net = math.fsum(item["actualNetUsdt"] for item in by_product_side)
    _require(math.isclose(q45_net, 40.2, abs_tol=1e-9), "Q45 cached attribution total mismatch")
    legacy_snapshot = None
    if local_status is not None:
        accounts = local_status["accounts"]
        legacy_snapshot = {
            "provenance": "cached_local_legacy_research_snapshot",
            "atUtc": local_status_meta.get("atUtc"),
            "activeAtCapture": local_status.get("active"),
            "localAtCapture": local_status.get("local"),
            "staleAtCapture": local_status.get("stale"),
            "accountCount": len(accounts),
            "totalNavUsdt": math.fsum(float(item.get("nav") or 0.0) for item in accounts),
            "totalPnlUsdt": math.fsum(float(item.get("pnl") or 0.0) for item in accounts),
            "todayKnown": all(item.get("today") is not None for item in accounts),
            "errors": local_status.get("errors"),
            "jobs": local_status.get("jobs"),
            "notCurrentV12ShadowEvidence": True,
        }
    round2_rows = round_two["rows"]
    round2_positive_validation = [
        item["key"] for item in round2_rows if (item.get("test") or {}).get("net", 0.0) > 0.0 and item["key"] != "cash"
    ]
    fixed = round_four["q46Compounding"]["fixedPath"]
    compound = round_four["q46Compounding"]["compoundPath"]
    return {
        "status": "offline_income_contract_complete_exchange_accounts_unverified",
        "fixtureProvenance": fixture["provenance"],
        "cohortPolicy": {
            "requiresAccountId": True,
            "requiresEnvironment": True,
            "allowedEnvironments": list(model.INCOME_ENVIRONMENTS),
            "rejectsMixedAccounts": True,
            "rejectsMixedEnvironments": True,
            "fixtureAccountId": fixture["accountId"],
            "fixtureEnvironment": fixture["environment"],
        },
        "fixture": _jsonable(fixture),
        "periodBoundaryFixture": {
            "asOfUtc": as_of,
            "asOfBeijing": model.iso_beijing(as_of),
            "inceptionUtc": inception,
            "naturalDayRule": "Asia/Shanghai midnight to next midnight, end exclusive for completed days",
            "settlementCycleRule": "UTC 8-hour funding cycle retained separately from natural day",
            "boundaryTrade": {
                "tradeId": boundary_trade["tradeId"],
                "closedAtUtc": boundary_trade["closedAtUtc"],
                "closedAtBeijing": boundary_trade["closedAtBeijing"],
                "beijingDate": boundary_trade["beijingDate"],
                "utcDate": boundary_trade["utcDate"],
                "settlementCycleStartUtc": boundary_trade["settlementCycleStartUtc"],
                "settlementCycleEndUtc": boundary_trade["settlementCycleEndUtc"],
            },
        },
        "cachedQ45Attribution": {
            "provenance": "cached_round4_deterministic_offline_simulator_fixture",
            "source": "output/v12-local/round-four.json#/q45Audit/offlineSimulatorFixture/audit",
            "rows": by_product_side,
            "totalNetUsdt": q45_net,
            "notLiveAccountEvidence": True,
        },
        "cachedBacktestEvidence": {
            "roundTwoPrimary": round_two.get("primary"),
            "roundTwoCandidateCount": len(round2_rows),
            "roundTwoGrades": round_two.get("grades"),
            "roundTwoPositiveValidationKeys": sorted(round2_positive_validation),
            "roundThreeGatePassed": round_three.get("summary", {}).get("costGatePassed"),
            "roundThreePromotion": round_three.get("promotion"),
            "roundFourFixedFinalEquityUsdt": fixed["finalRealizedEquityUsdt"],
            "roundFourFixedDrawdownUsdt": fixed["maxDrawdownUsdt"],
            "roundFourFixedDrawdownPct": fixed["maxDrawdownPct"],
            "roundFourCompoundFinalEquityUsdt": compound["finalRealizedEquityUsdt"],
            "roundFourCompoundDrawdownUsdt": compound["maxDrawdownUsdt"],
            "roundFourCompoundDrawdownPct": compound["maxDrawdownPct"],
        },
        "modes": {
            "backtest": {
                "available": True,
                "principalUsdt": 200.0,
                "source": "cached_round2_round3_round4_reports",
                "netPnlUsdt": None,
                "reason": "candidate_replays_are_not_one_account_ledger",
            },
            "shadow": {
                "available": legacy_snapshot is not None,
                "source": "output/public/status.json",
                "currentV12ShadowAvailable": False,
                "legacySnapshot": legacy_snapshot,
            },
            "demo": {
                "available": False,
                "netPnlUsdt": None,
                "reason": "no_verified_okx_demo_statement_loaded",
            },
            "live": {
                "available": False,
                "netPnlUsdt": None,
                "reason": "no_verified_okx_live_statement_loaded",
            },
        },
        "requiredMetrics": [
            "today",
            "yesterday",
            "week",
            "month",
            "cumulative",
            "totalEquity",
            "actualPrincipalReturn",
            "byProduct",
            "bySide",
            "funding",
            "fees",
            "executionDeviation",
            "currentDrawdown",
            "maxDrawdown",
            "longestLosingStreak",
            "worstTrade",
            "highestMarginUsed",
            "riskBudgetUtilization",
            "adverseLossScenario",
            "beijingCalendar",
            "utcPreservation",
            "settlementCycle",
            "separateModes",
        ],
        "productionGaps": [
            "no_dedicated_income_analysis_center",
            "no_month_or_yesterday_native_exchange_income_windows",
            "no_beijing_pnl_calendar_with_order_reason_clickthrough",
            "demo_and_live_statement_reconciliation_unverified",
        ],
    }


def _q53_ai_research(round_three: Mapping[str, Any]) -> dict[str, Any]:
    ai = round_three.get("aiResearch", {})
    usage = round_three.get("ops", {}).get("usageLedger", {}).get("emptySummary", {})
    ai_cost = round_three.get("aiCost", {})
    cached_task = {
        "taskId": "round-three-offline-research-report",
        "title": "第三轮小资金、决策与 AI 本机研究任务",
        "mode": "deterministic_offline_report",
        "status": "evidence_verified_not_live_progress",
        "aiUsed": False,
        "stages": [
            {
                "stage": "input",
                "evidenceAvailable": True,
                "summary": "Read local cached frames and Round 1/2 evidence.",
                "evidenceRef": "output/v12-local/round-three.json#/data",
            },
            {
                "stage": "data_check",
                "evidenceAvailable": True,
                "summary": "Validated contiguous frames, hashes and development-only scope.",
                "evidenceRef": "output/v12-local/round-three.json#/data/periods",
            },
            {
                "stage": "factor_calculation",
                "evidenceAvailable": True,
                "summary": "Evaluated the fixed twelve-factor family with multiple-testing correction.",
                "evidenceRef": "output/v12-local/round-three.json#/q29Factors",
            },
            {
                "stage": "backtest",
                "evidenceAvailable": True,
                "summary": "Ran deterministic offline opportunity, cost-gate and portfolio calculations.",
                "evidenceRef": "output/v12-local/round-three.json#/q25Opportunity",
            },
            {
                "stage": "out_of_sample",
                "evidenceAvailable": True,
                "summary": "Internal validation only; independent out-of-sample evidence is not present.",
                "evidenceRef": "output/v12-local/round-three.json#/limitations",
            },
            {
                "stage": "audit",
                "evidenceAvailable": True,
                "summary": "Applied deterministic gates, failure-closed decisions and report hash checks.",
                "evidenceRef": "output/v12-local/round-three.json#/q32Deterministic",
            },
            {
                "stage": "output",
                "evidenceAvailable": True,
                "summary": "Published offline findings, eliminated candidates and zero promotion.",
                "evidenceRef": "output/v12-local/round-three.json",
            },
        ],
        "findings": [
            {
                "text": round_three.get("summary", {}).get("decision"),
                "evidenceRef": "output/v12-local/round-three.json#/summary/decision",
            },
            {
                "text": "Fixed factor assumptions yielded grades " + str(round_three.get("summary", {}).get("factorGrades")),
                "evidenceRef": "output/v12-local/round-three.json#/summary/factorGrades",
            },
        ],
        "eliminated": [
            {
                "kind": "offline_opportunities_rejected",
                "count": round_three.get("q32Deterministic", {}).get("decisionCounts", {}).get("reject"),
                "reasons": ("cost_gate_rejected", "portfolio_not_approved"),
            }
        ],
        "candidates": [],
        "conclusions": [
            {
                "text": round_three.get("summary", {}).get("decision"),
                "formalPromotion": False,
            }
        ],
        "evidence": [
            round_three.get("fingerprint"),
            round_three.get("data", {}).get("framesSha256"),
        ],
        "apiCalls": ai_cost.get("calls", ai.get("calls", 0)),
        "estimatedCostUsd": ai_cost.get("estimatedCostUsd", usage.get("estimatedCostUsd")),
        "serverCostUsd": ai_cost.get("serverCostUsd"),
        "resources": {
            "computeUnits": None,
            "cpuSeconds": None,
            "memoryMegabyteSeconds": None,
            "resourceAccountingKnown": False,
            "reason": "local_report_does_not_record_execution_resources",
        },
        "executionTimestampsKnown": False,
        "internalReasoningExposed": False,
        "progressClaimed": False,
    }
    fixture = model.build_ai_task_fixture()
    fixture_as_of_utc = model.iso_utc(REPORT_AS_OF)
    fixture_stage_times = [
        (
            model.to_utc(stage["startedAt"]),
            model.to_utc(stage["completedAt"]),
        )
        for stage in fixture["stages"]
    ]
    fx_records = [
        {
            "stage": stage["stage"],
            "startedAt": stage["startedAt"],
            "completedAt": stage["completedAt"],
        }
        for stage in fixture["stages"]
    ]
    _require(
        all(
            started <= completed <= model.to_utc(fixture_as_of_utc)
            for started, completed in fixture_stage_times
        ),
        "AI fixture timestamps must not exceed report asOf",
    )
    _require(
        all(
            previous[1] <= current[0]
            for previous, current in zip(
                fixture_stage_times,
                fixture_stage_times[1:],
            )
        ),
        "AI fixture stage chronology is not monotonic",
    )
    planned_failed_probe = {
        "taskId": "fixture-planned-with-failed-stage",
        "title": "计划态包含失败阶段",
        "mode": "deterministic_offline_fixture",
        "status": "planned",
        "stages": [
            {
                "stage": "input",
                "status": "failed",
                "startedAt": "2026-12-16T23:59:00Z",
                "failedAt": "2026-12-16T23:59:00Z",
                "reason": "fixture_failure",
            },
            *[
                {"stage": stage, "status": "pending"}
                for stage in model.AI_RESEARCH_STAGES[1:]
            ],
        ],
        "findings": [],
        "eliminated": [],
        "candidates": [],
        "conclusions": [],
        "evidence": [],
        "apiCalls": 0,
        "estimatedCostUsd": 0.0,
        "serverCostUsd": 0.0,
        "resources": {"computeUnits": 0.0},
        "internalReasoningExposed": False,
    }
    try:
        model.validate_ai_task(planned_failed_probe)
    except ValueError as validation_error:
        planned_failed_rejection = {
            "rejected": True,
            "error": str(validation_error),
            "input": _jsonable(planned_failed_probe),
            "provenance": "dynamic_validation_of_deterministic_offline_fixture",
        }
    else:
        planned_failed_rejection = {
            "rejected": False,
            "error": None,
            "input": _jsonable(planned_failed_probe),
            "provenance": "dynamic_validation_of_deterministic_offline_fixture",
        }
    _require(
        planned_failed_rejection["rejected"] is True
        and "planned task must keep every stage pending" in planned_failed_rejection["error"],
        "planned-with-failed AI fixture was not dynamically rejected",
    )
    _require(
        max(
            model.to_utc(stage["startedAt"])
            for stage in planned_failed_probe["stages"]
            if stage.get("startedAt") is not None
        )
        <= model.to_utc(fixture_as_of_utc)
        and model.to_utc(planned_failed_probe["stages"][0]["failedAt"])
        <= model.to_utc(fixture_as_of_utc),
        "planned-with-failed AI probe exceeds report asOf",
    )
    return {
        "status": "offline_task_evidence_complete_live_ai_research_absent",
        "actualAiTasks": [],
        "actualAiState": {
            "providerConfigured": ai.get("providerConfigured"),
            "proposalPipelineContractPresent": ai.get("proposalPipelineContractPresent"),
            "proposalPipelineAvailable": ai.get("proposalPipelineAvailable"),
            "executionEvidence": ai.get("executionEvidence"),
            "advisoryOnly": ai.get("advisoryOnly"),
            "advisoryCannotMutateDecision": ai.get("advisoryCannotMutateDecision"),
            "calls": ai_cost.get("calls", ai.get("calls", 0)),
            "payingDailyBudgetUsd": ai_cost.get("paidBudgetUsd"),
            "estimatedCostUsd": ai_cost.get("estimatedCostUsd"),
            "serverCostUsd": ai_cost.get("serverCostUsd"),
            "serverCostKnown": usage.get("serverCostKnown"),
            "source": "output/v12-local/round-three.json#/aiResearch",
        },
        "cachedDeterministicResearchTask": cached_task,
        "taskLedgerFixture": _jsonable(fixture),
        "taskDigestReproducible": (
            model.validate_ai_task(fixture)["taskDigest"] == fixture["taskDigest"]
        ),
        "fixtureChronology": {
            "reportAsOfUtc": fixture_as_of_utc,
            "allStageTimestampsWithinReportAsOf": True,
            "monotonicChronology": True,
            "stages": fx_records,
        },
        "validationRejections": {
            "plannedWithFailedStage": planned_failed_rejection,
        },
        "requiredStages": list(model.AI_RESEARCH_STAGES),
        "usageAndResourcePolicy": {
            "reportApiCalls": True,
            "reportEstimatedCost": True,
            "reportComputeResources": True,
            "unknownResourceFieldsRemainNull": True,
            "hardDailyCapRequiredBeforePaidCall": True,
            "selfReportedProgressMustMatchEvidence": True,
            "forbiddenInternalReasoningFields": sorted(model.AI_FORBIDDEN_REASONING_KEYS),
        },
        "internalReasoningExposed": False,
        "productionGaps": [
            "no_ai_research_center_tab",
            "no_real_ai_provider_or_executed_ai_task",
            "no_persistent_task_stage_and_resource_ledger_in_ui",
        ],
    }


def _report_trade(
    trade_id: str,
    opened_at: str,
    closed_at: str,
    symbol: str,
    side: str,
    gross: float,
    fees: float,
    funding: float,
    deviation: float,
    expected: float,
    *,
    abnormal: bool = False,
    abnormal_reason: str | None = None,
) -> dict[str, Any]:
    return {
        "tradeId": trade_id,
        "openedAt": opened_at,
        "closedAt": closed_at,
        "symbol": symbol,
        "side": side,
        "grossPnlUsdt": gross,
        "feesUsdt": fees,
        "fundingUsdt": funding,
        "executionDeviationUsdt": deviation,
        "expectedNetPnlUsdt": expected,
        "marginUsdt": 40.0,
        "plannedRiskUsdt": 0.7,
        "orderIds": [f"order-{trade_id}"],
        "reason": "deterministic_operating_report_fixture",
        "strategyId": "strategy:4h-region-legacy",
        "strategyVersion": "V12.2/legacy",
        "accountId": "fixture-account-demo",
        "environment": "demo",
        "abnormalFill": abnormal,
        "abnormalReason": abnormal_reason,
    }


def _q54_operating_reports(
    frames: Mapping[str, Any],
    audit: Mapping[str, Any],
    round_three: Mapping[str, Any],
    round_four: Mapping[str, Any],
) -> dict[str, Any]:
    daily_window = model.report_window(REPORT_AS_OF, "daily")
    weekly_run_at = "2026-12-21T08:00:00+08:00"
    weekly_window = model.report_window(weekly_run_at, "weekly")
    daily_trades = [
        _report_trade(
            "daily-start-included",
            "2026-12-15T15:30:00Z",
            "2026-12-15T16:00:00Z",
            "BTC",
            "long",
            3.0,
            0.1,
            0.02,
            0.05,
            2.5,
        ),
        _report_trade(
            "daily-abnormal",
            "2026-12-16T09:00:00Z",
            "2026-12-16T10:00:00Z",
            "XAU",
            "short",
            -1.5,
            0.08,
            -0.02,
            0.04,
            -1.2,
            abnormal=True,
            abnormal_reason="partial_fill_exceeds_expected",
        ),
        _report_trade(
            "daily-end-excluded",
            "2026-12-16T15:30:00Z",
            "2026-12-16T16:00:00Z",
            "QQQ",
            "long",
            2.2,
            0.07,
            0.03,
            0.03,
            2.0,
        ),
    ]
    daily_source = {
        "accountStartEquityUsdt": 200.0,
        "accountEndEquityUsdt": 206.23,
        "coverageComplete": True,
        "trades": daily_trades,
        "capitalFlows": [
            {
                "at": "2026-12-16T08:00:00Z",
                "type": "deposit_fixture",
                "amountUsdt": 5.0,
            }
        ],
        "protectionEvents": [
            {
                "at": "2026-12-16T11:00:00Z",
                "level": "risk_reduced",
                "reason": "drawdown_5pct_risk_reduction",
            }
        ],
        "newFactors": [
            {
                "at": "2026-12-16T12:00:00Z",
                "id": "funding_carry_fixture",
                "status": "research_only",
            }
        ],
        "failedExperiments": [
            {
                "at": "2026-12-16T13:00:00Z",
                "id": "noisy_breakout_fixture",
                "reason": "cost_gate_failed",
            }
        ],
        "strategyHealth": [
            {
                "strategyId": "strategy:4h-region-legacy",
                "status": "paused_review",
                "promotion": False,
            }
        ],
        "followUpTasks": [
            {
                "taskId": "recheck_abnormal_fill",
                "status": "open",
                "reason": "daily-abnormal",
            }
        ],
        "decisions": [],
    }
    daily = model.build_operating_report("daily", REPORT_AS_OF, daily_source)
    _require(daily["complete"], "daily operating fixture is not complete")
    _require(daily["tradeCount"] == 2, "daily report boundary inclusion mismatch")
    _require(math.isclose(daily["netPnlUsdt"], 1.23, abs_tol=1e-9), "daily net PnL mismatch")
    _require(math.isclose(daily["capitalChangeUsdt"], 6.23, abs_tol=1e-9), "daily capital change mismatch")
    _require(daily["accountReconciled"], "daily account did not reconcile")
    no_trade_source = {
        "accountStartEquityUsdt": 200.0,
        "accountEndEquityUsdt": 200.0,
        "coverageComplete": True,
        "trades": [],
        "capitalFlows": [],
        "decisions": [
            {
                "at": "2026-12-16T01:00:00Z",
                "symbol": "BTC",
                "decision": "wait",
                "reason": "cost_gate_not_passed",
            },
            {
                "at": "2026-12-16T02:00:00Z",
                "symbol": "XAU",
                "decision": "reject",
                "reason": "risk_budget_insufficient",
            },
        ],
    }
    no_trade = model.build_operating_report("daily", REPORT_AS_OF, no_trade_source)
    _require(no_trade["noTradeReasonKnown"], "no-trade reason was not derived from evidence")
    weekly_trades = [
        _report_trade(
            "weekly-start-included",
            "2026-12-13T15:00:00Z",
            "2026-12-13T16:00:00Z",
            "BTC",
            "long",
            1.5,
            0.05,
            0.02,
            0.03,
            1.4,
        ),
        _report_trade(
            "weekly-end-near-included",
            "2026-12-20T15:00:00Z",
            "2026-12-20T15:59:00Z",
            "SPY",
            "short",
            -0.8,
            0.1,
            -0.01,
            0.04,
            -0.6,
        ),
        _report_trade(
            "weekly-end-excluded",
            "2026-12-20T15:30:00Z",
            "2026-12-20T16:00:00Z",
            "QQQ",
            "long",
            2.2,
            0.07,
            0.03,
            0.03,
            2.0,
        ),
    ]
    weekly_source = {
        **daily_source,
        "accountStartEquityUsdt": 200.0,
        "accountEndEquityUsdt": 200.49,
        "trades": weekly_trades,
        "capitalFlows": [],
        "protectionEvents": [],
        "abnormalFills": [],
    }
    weekly = model.build_operating_report("weekly", weekly_run_at, weekly_source)
    _require(weekly["tradeCount"] == 2, "weekly report boundary inclusion mismatch")
    _require(math.isclose(weekly["netPnlUsdt"], 0.49, abs_tol=1e-9), "weekly net PnL mismatch")
    _require(weekly["profitabilityReview"]["profitabilityClaimed"] is False, "weekly report claimed live profitability")
    _require(
        weekly["profitabilityReview"]["reviewComplete"] is False
        and weekly["profitabilityReview"]["outOfSample"]["available"] is False
        and weekly["profitabilityReview"]["concentration"]["available"] is False,
        "weekly missing review inputs were not explicit",
    )
    weekly_complete_source = {
        **weekly_source,
        "profitabilityReviewInputs": {
            "drawdown": {
                "maxDrawdownUsdt": 1.2,
                "maxDrawdownPct": 0.6,
                "evidenceRef": "deterministic_offline_fixture#weekly-drawdown",
            },
            "capitalOpportunity": {
                "annualRate": 0.05,
                "costUsdt": 0.05,
                "evidenceRef": "deterministic_offline_fixture#weekly-capital-opportunity",
            },
            "operatingCostUsd": 0.0,
            "outOfSample": {
                "available": True,
                "independent": True,
                "netPnlUsdt": 0.21,
                "capitalUsdt": 200.0,
                "elapsedDays": 7.0,
                "evidenceRef": "deterministic_offline_fixture#weekly-oos",
            },
            "concentration": {
                "maxProductRiskFraction": 0.25,
                "maxTradePnlShare": 0.4,
                "evidenceRef": "deterministic_offline_fixture#weekly-concentration",
            },
        },
    }
    weekly_complete = model.build_operating_report(
        "weekly",
        weekly_run_at,
        weekly_complete_source,
    )
    _require(
        weekly_complete["profitabilityReview"]["reviewComplete"] is True
        and weekly_complete["profitabilityReview"]["fullCosts"]["complete"] is True
        and weekly_complete["profitabilityReview"]["profitabilityClaimed"] is False,
        "complete weekly profitability review fixture mismatch",
    )
    weekly_invalid_source = copy.deepcopy(weekly_complete_source)
    weekly_invalid_source["profitabilityReviewInputs"]["capitalOpportunity"].update(
        annualRate=99999.0,
        costUsdt=99999.0,
    )
    weekly_invalid_source["profitabilityReviewInputs"]["concentration"].update(
        maxTradePnlShare=1.5,
    )
    weekly_invalid = model.build_operating_report(
        "weekly",
        weekly_run_at,
        weekly_invalid_source,
    )
    _require(
        weekly_invalid["profitabilityReview"]["reviewComplete"] is False
        and weekly_invalid["profitabilityReview"]["validationErrors"],
        "invalid profitability ranges were not rejected into incomplete review",
    )
    weekly_oos_bound_source = copy.deepcopy(weekly_complete_source)
    weekly_oos_bound_source["profitabilityReviewInputs"]["outOfSample"].update(
        netPnlUsdt=1e12,
    )
    weekly_oos_bound = model.build_operating_report(
        "weekly",
        weekly_run_at,
        weekly_oos_bound_source,
    )
    _require(
        weekly_oos_bound["profitabilityReview"]["reviewComplete"] is False
        and weekly_oos_bound["profitabilityReview"]["outOfSample"]["available"]
        is False
        and "netPnlUsdt"
        in weekly_oos_bound["profitabilityReview"]["outOfSample"]["invalidFields"],
        "absurd out-of-sample PnL did not invalidate profitability review",
    )
    round3_jobs = [
        {
            "cadence": job.get("cadence"),
            "jobKey": job.get("jobKey"),
            "trigger": job.get("trigger"),
        }
        for job in round_three.get("scheduler", {}).get("jobs", [])
        if job.get("cadence") in {"daily", "weekly"}
    ]
    return {
        "status": "offline_operating_report_policy_verified_scheduler_not_started",
        "schedulePolicy": {
            "timezone": model.REPORT_TIMEZONE,
            "daily": {
                "hour": model.REPORT_DAILY_HOUR,
                "minute": 0,
                "target": "previous_complete_beijing_natural_day",
            },
            "weekly": {
                "weekday": "Monday",
                "hour": model.REPORT_DAILY_HOUR,
                "minute": 0,
                "target": "previous_complete_beijing_week_inclusive_UTC_cross_midnight_rule",
            },
            "nextDailyAfterReportAsOf": model.next_report_run(REPORT_AS_OF, "daily"),
            "nextWeeklyAfterReportAsOf": model.next_report_run(REPORT_AS_OF, "weekly"),
            "weeklyRunFixture": {
                "runAt": weekly_run_at,
                "runAtUtc": model.iso_utc(weekly_run_at),
                "window": _jsonable(weekly_window),
            },
        },
        "dailyWindow": _jsonable(daily_window),
        "dailyReportFixture": _jsonable(daily),
        "weeklyReportFixture": _jsonable(weekly),
        "weeklyProfitabilityCompleteFixture": _jsonable(weekly_complete),
        "profitabilityReviewPolicy": {
            "requiresAnnualRateInUnitInterval": True,
            "requiresConcentrationInUnitInterval": True,
            "requiresDrawdownPctInPercentRange": True,
            "requiresDerivedDrawdownConsistency": True,
            "requiresCapitalCostWithinRateDerivedCeiling": True,
            "requiresCostsWithinCapitalAndPnlBound": True,
            "reportsNetAfterFullCosts": True,
            "requiresOutOfSamplePeriodAndCapitalBounds": True,
            "outOfSamplePlausibilityFormula": (
                "abs(netPnlUsdt) <= capitalUsdt * 10 * elapsedDays / 365"
            ),
            "outOfSampleAbsurdPnlInvalidatesReview": True,
            "invalidInputMakesReviewIncomplete": True,
            "invalidProbe": _jsonable(weekly_invalid["profitabilityReview"]),
            "outOfSampleBoundProbe": _jsonable(
                weekly_oos_bound["profitabilityReview"]["outOfSample"]
            ),
        },
        "noTradeReportFixture": _jsonable(no_trade),
        "coveragePolicy": {
            "requiresExplicitCoverageComplete": True,
            "duplicateTradeIdsRejected": True,
        },
        "requiredContentCoverage": {
            "pnl": True,
            "capitalChange": True,
            "fees": True,
            "bestAndWorstTrade": True,
            "strategyExpectationDeviation": True,
            "abnormalFills": True,
            "protectionTriggers": True,
            "newFactors": True,
            "failedExperiments": True,
            "strategyHealth": True,
            "followUpTasks": True,
            "noTradeReason": True,
            "aiSupplementWithinBudget": True,
        },
        "aiSupplementUsed": False,
        "cachedExistingScheduler": {
            "daemonRunning": round_three.get("scheduler", {}).get("daemonRunning"),
            "dailyAndWeeklyJobs": round3_jobs,
            "gap": "Round 3 jobs run at UTC 00:00 and are research jobs; Q54 requires Beijing 08:00 operating reports.",
        },
        "monthlyReviewBoundary": {
            "existingFeature": "BTC monthly strategy review",
            "isOperatingReport": False,
            "source": "backend/src/main/java/com/stockvision/quant/BtcMonthlyReviewController.java",
            "roundFourPromotionApproved": round_four["q44Promotion"]["approved"],
        },
        "schedulerStarted": False,
        "externalProviderCalled": False,
        "productionGaps": [
            "no_beijing_0800_daily_operating_report_job",
            "no_monday_beijing_weekly_operating_report_job",
            "no_operating_report_archive_or_in_app_delivery",
        ],
    }


def _q55_notifications() -> dict[str, Any]:
    secret_uuid = "123e4567-e89b-12d3-a456-426614174000"
    secret_email = "trader@example.com"
    secret_phone = "13800138000"
    secret_key = "fixture-credential-value-123"
    center = model.NotificationCenter(
        secrets=(secret_uuid, secret_email, secret_phone, secret_key)
    )
    base_event = {
        "kind": "strategy_paused",
        "occurredAt": "2026-12-17T00:00:00Z",
        "environment": "demo",
        "scope": "BTC-USDT-SWAP",
        "incidentKey": "pause-cycle-1",
        "summary": (
            f"initial pause account {secret_uuid} email {secret_email} "
            f"phone {secret_phone} key {secret_key}"
        ),
        "details": {
            "accountId": secret_uuid,
            "username": "private-user",
            "apiKey": secret_key,
            "email": secret_email,
            "phone": secret_phone,
            "symbol": "BTC-USDT-SWAP",
            "expectedLeverage": 1,
            "observedLeverage": 2,
        },
        "channels": ["inApp"],
    }
    first = center.ingest(base_event)
    duplicate_event = dict(base_event)
    duplicate_event["occurredAt"] = "2026-12-17T00:01:00Z"
    duplicate_event["summary"] = (
        f"escalated pause account {secret_uuid} email {secret_email} "
        f"phone {secret_phone} key {secret_key}"
    )
    duplicate_event["severity"] = "emergency"
    duplicate_event["channels"] = ["inApp", "email"]
    duplicate = center.ingest(duplicate_event)
    _require(first["created"] and not first["deduplicated"], "notification fixture did not create")
    _require(not duplicate["created"] and duplicate["deduplicated"], "notification duplicate was not deduplicated")
    recovery = center.recover(
        kind="strategy_paused",
        environment="demo",
        scope="BTC-USDT-SWAP",
        incident_key="pause-cycle-1",
        occurred_at="2026-12-17T00:02:00Z",
        summary=f"恢复，账户 {secret_uuid} 已核对一致",
    )
    repeated_recovery = center.recover(
        kind="strategy_paused",
        environment="demo",
        scope="BTC-USDT-SWAP",
        incident_key="pause-cycle-1",
        occurred_at="2026-12-17T00:03:00Z",
    )
    _require(recovery["created"] and recovery["matched"], "notification recovery fixture failed")
    _require(not repeated_recovery["created"] and repeated_recovery["deduplicated"], "repeated recovery was not idempotent")
    timestamp_index = 0
    for kind in model.NOTIFICATION_KIND_SEVERITY:
        if kind == "strategy_paused":
            continue
        timestamp_index += 1
        center.ingest(
            {
                "kind": kind,
                "occurredAt": dt.datetime(2026, 12, 17, 0, 5 + timestamp_index, tzinfo=dt.timezone.utc),
                "environment": "demo",
                "scope": "portfolio",
                "incidentKey": f"fixture-{kind}",
                "summary": f"fixture {kind}",
                "details": {"fixture": True},
                "channels": ["inApp"],
            }
        )
    snapshot = center.snapshot()
    encoded = encode(snapshot).decode("utf-8")
    leaks = [
        name
        for name, secret in (
            ("accountId", secret_uuid),
            ("email", secret_email),
            ("phone", secret_phone),
            ("apiKey", secret_key),
        )
        if secret in encoded
    ]
    _require(not leaks, "notification snapshot leaked sensitive values")
    base_record = next(
        record
        for record in snapshot["records"]
        if record["id"] == first["record"]["id"]
    )
    _require(base_record["status"] == "resolved", "notification base record not resolved")
    _require(base_record["occurrenceCount"] == 2, "notification dedupe count mismatch")
    _require(
        recovery["record"]["severity"] == "emergency"
        and recovery["record"]["notificationType"] == "recovery"
        and recovery["record"]["recoveryOf"] == first["record"]["id"],
        "notification recovery linkage mismatch",
    )
    _require(
        base_record["blockedExternalChannels"] == ["email"],
        "unauthorized external notification channel was not blocked",
    )
    _require(base_record["severity"] == "emergency", "notification escalation mismatch")
    _require(base_record["severityHistory"][-1]["escalated"] is True, "notification escalation not recorded")
    monotonic_center = model.NotificationCenter()
    monotonic_event = {
        "kind": "position_opened",
        "environment": "demo",
        "scope": "BTC-USDT-SWAP",
        "incidentKey": "monotonic-clock-fixture",
        "summary": "latest observation 00:10",
        "details": {"marker": "00:10"},
    }
    monotonic_center.ingest(
        {**monotonic_event, "occurredAt": "2026-12-17T00:10:00Z"}
    )
    monotonic_center.ingest(
        {
            **monotonic_event,
            "occurredAt": "2026-12-17T00:05:00Z",
            "summary": "stale observation 00:05",
            "details": {"marker": "00:05"},
            "severity": "emergency",
        }
    )
    monotonic_center.ingest(
        {
            **monotonic_event,
            "occurredAt": "2026-12-17T00:20:00Z",
            "summary": "latest observation 00:20",
            "details": {"marker": "00:20"},
        }
    )
    monotonic_record = monotonic_center.ingest(
        {
            **monotonic_event,
            "occurredAt": "2026-12-17T00:02:00Z",
            "summary": "stale observation 00:02",
            "details": {"marker": "00:02"},
        }
    )["record"]
    _require(
        monotonic_record["firstSeenAt"] == "2026-12-17T00:02:00Z"
        and monotonic_record["lastSeenAt"] == "2026-12-17T00:20:00Z"
        and monotonic_record["occurrenceCount"] == 4,
        "out-of-order notification timestamps corrupted monotonic bounds",
    )
    _require(
        monotonic_record["summary"] == "latest observation 00:20"
        and monotonic_record["details"] == {"marker": "00:20"}
        and monotonic_record["severity"] == "emergency",
        "out-of-order notification rolled back newer content or escalation",
    )
    same_timestamp_event = {
        "kind": "position_opened",
        "environment": "demo",
        "scope": "BTC-USDT-SWAP",
        "incidentKey": "same-timestamp-conflict-fixture",
        "occurredAt": "2026-12-17T00:10:00Z",
    }

    def replay_same_timestamp_sequence() -> dict[str, Any]:
        center = model.NotificationCenter()
        center.ingest(
            {
                **same_timestamp_event,
                "summary": "content version A",
                "details": {"version": "A"},
            }
        )
        center.ingest(
            {
                **same_timestamp_event,
                "summary": "content version B",
                "details": {"version": "B"},
            }
        )
        center.ingest(
            {
                **same_timestamp_event,
                "occurredAt": "2026-12-17T00:05:00Z",
                "summary": "stale content version C",
                "details": {"version": "C"},
            }
        )
        return center.snapshot()

    same_timestamp_snapshot = replay_same_timestamp_sequence()
    same_timestamp_record = same_timestamp_snapshot["records"][0]
    _require(
        same_timestamp_record["summary"] == "content version B"
        and same_timestamp_record["details"] == {"version": "B"}
        and same_timestamp_record["firstSeenAt"]
        == "2026-12-17T00:05:00Z"
        and same_timestamp_record["lastSeenAt"]
        == "2026-12-17T00:10:00Z"
        and same_timestamp_record["occurrenceCount"] == 3
        and same_timestamp_record["contentVersion"] == 2
        and same_timestamp_record["contentUpdatedBySequence"] == 2
        and same_timestamp_record["contentUpdateReason"]
        == "same_timestamp_arrival_order"
        and same_timestamp_record["ignoredOlderContentCount"] == 1,
        "same-timestamp notification conflict did not use arrival order",
    )
    same_timestamp_replay_match = (
        encode(same_timestamp_snapshot) == encode(replay_same_timestamp_sequence())
    )
    _require(
        same_timestamp_replay_match,
        "same-timestamp notification replay was not deterministic",
    )
    return {
        "status": "offline_notification_policy_verified_in_app_only",
        "severityMap": {
            key: value.value for key, value in model.NOTIFICATION_KIND_SEVERITY.items()
        },
        "severityRequirements": {
            "emergency": [
                "leverage_mismatch",
                "reconciliation_anomaly",
                "market_disconnect",
                "drawdown_circuit",
                "insufficient_margin",
            ],
            "important": [
                "position_opened",
                "position_closed",
                "take_profit_hit",
                "stop_loss_hit",
                "strategy_paused",
            ],
            "normal": ["candidate_validated", "operating_report_ready"],
        },
        "defaultChannels": dict(model.DEFAULT_NOTIFICATION_CHANNELS),
        "externalChannelsAuthorizationRequired": True,
        "dedupeFixture": {
            "firstCreated": first["created"],
            "duplicateDeduplicated": duplicate["deduplicated"],
            "duplicateEscalated": duplicate["escalated"],
            "occurrenceCount": base_record["occurrenceCount"],
            "recordCountForIncident": 1,
        },
        "escalationFixture": {
            "fromSeverity": "important",
            "toSeverity": base_record["severity"],
            "summaryUpdated": base_record["summary"].startswith("escalated pause"),
            "deliveredChannelsUpdated": base_record["deliveredChannels"],
            "blockedExternalChannelsUpdated": base_record["blockedExternalChannels"],
            "severityHistory": base_record["severityHistory"],
        },
        "outOfOrderTimestampFixture": {
            "firstSeenAt": monotonic_record["firstSeenAt"],
            "lastSeenAt": monotonic_record["lastSeenAt"],
            "occurrenceCount": monotonic_record["occurrenceCount"],
            "summary": monotonic_record["summary"],
            "details": monotonic_record["details"],
            "severity": monotonic_record["severity"],
            "newerContentPreserved": True,
            "contentVersion": monotonic_record["contentVersion"],
            "ignoredOlderContentCount": monotonic_record[
                "ignoredOlderContentCount"
            ],
            "lastSeenMonotonic": True,
        },
        "sameTimestampConflictFixture": {
            "record": same_timestamp_record,
            "contentHistoryVersions": [
                item["version"]
                for item in same_timestamp_record["contentHistory"]
            ],
            "arrivalOrderBreaksTie": True,
            "olderContentIgnored": True,
            "deterministicReplayMatch": same_timestamp_replay_match,
        },
        "recoveryFixture": {
            "recoveryCreated": recovery["created"],
            "baseStatus": base_record["status"],
            "recoveryOf": recovery["record"]["recoveryOf"],
            "repeatedRecoveryIdempotent": repeated_recovery["deduplicated"],
        },
        "redactionFixture": {
            "sensitiveValuesExcluded": True,
            "leakedFields": leaks,
            "summaryRedacted": base_record["summary"],
            "detailsRedacted": base_record["details"],
        },
        "externalChannelFixture": {
            "requested": ["inApp", "email"],
            "delivered": base_record["deliveredChannels"],
            "blocked": base_record["blockedExternalChannels"],
        },
        "snapshot": snapshot,
        "cachedProductionObservation": {
            "currentPageAlerts": "role=alert strings in Workbench, UnifiedAccount and ResearchMonitor",
            "inboxPresent": False,
            "dedupePresent": False,
            "deliveryTracePresent": False,
        },
        "productionGap": "No durable inbox, dedupe store, ack/read state, recovery delivery or configured external channel.",
    }


def _risk_fixture_positions() -> tuple[dict[str, Any], ...]:
    return (
        {
            "positionId": "demo-btc-long",
            "environment": "demo",
            "symbol": "BTC",
            "side": "long",
            "contracts": 0.05,
            "averagePrice": 85000.0,
            "ownerType": "strategy",
            "strategyId": "strategy:demo-btc-long",
        },
        {
            "positionId": "demo-btc-short",
            "environment": "demo",
            "symbol": "BTC",
            "side": "short",
            "contracts": 0.04,
            "averagePrice": 87000.0,
            "ownerType": "strategy",
            "strategyId": "strategy:demo-btc-short",
        },
        {
            "positionId": "demo-xau-short",
            "environment": "demo",
            "symbol": "XAU",
            "side": "short",
            "contracts": 1.0,
            "averagePrice": 4100.0,
            "ownerType": "strategy",
            "strategyId": "strategy:demo-xau-short",
        },
        {
            "positionId": "demo-manual-spy-long",
            "environment": "demo",
            "symbol": "SPY",
            "side": "long",
            "contracts": 0.1,
            "averagePrice": 690.0,
            "ownerType": "manual",
        },
        {
            "positionId": "real-btc-long",
            "environment": "real",
            "symbol": "BTC",
            "side": "long",
            "contracts": 0.02,
            "averagePrice": 86000.0,
            "ownerType": "strategy",
            "strategyId": "strategy:real-btc-long",
        },
    )


def _risk_fixture_orders() -> tuple[dict[str, Any], ...]:
    return (
        {
            "orderId": "demo-order-btc-open",
            "environment": "demo",
            "symbol": "BTC",
            "side": "long",
            "purpose": "open",
            "status": "NOTTRADED",
            "quantity": 0.01,
            "reduceOnly": False,
            "ownerType": "strategy",
            "strategyId": "strategy:demo-btc-long",
        },
        {
            "orderId": "demo-order-btc-add",
            "environment": "demo",
            "symbol": "BTC",
            "side": "long",
            "purpose": "increase",
            "status": "PARTTRADED",
            "quantity": 0.02,
            "filledQuantity": 0.01,
            "reduceOnly": False,
            "ownerType": "strategy",
            "strategyId": "strategy:demo-btc-long",
        },
        {
            "orderId": "demo-order-xau-open",
            "environment": "demo",
            "symbol": "XAU",
            "side": "short",
            "purpose": "open",
            "status": "SUBMITTING",
            "quantity": 1.0,
            "reduceOnly": False,
            "ownerType": "strategy",
            "strategyId": "strategy:demo-xau-short",
        },
        {
            "orderId": "demo-order-btc-protect",
            "environment": "demo",
            "symbol": "BTC",
            "side": "long",
            "purpose": "protect",
            "status": "NOTTRADED",
            "quantity": 0.05,
            "reduceOnly": True,
            "ownerType": "strategy",
            "strategyId": "strategy:demo-btc-long",
        },
        {
            "orderId": "demo-order-manual-open",
            "environment": "demo",
            "symbol": "SPY",
            "side": "long",
            "purpose": "open",
            "status": "open",
            "quantity": 0.03,
            "reduceOnly": False,
            "ownerType": "manual",
        },
        {
            "orderId": "real-order-btc-open",
            "environment": "real",
            "symbol": "BTC",
            "side": "long",
            "purpose": "open",
            "status": "submitted",
            "quantity": 0.01,
            "reduceOnly": False,
            "ownerType": "strategy",
            "strategyId": "strategy:real-btc-long",
        },
    )


def _risk_proof_fixture(
    environment: str,
    positions: Sequence[Mapping[str, Any]],
    orders: Sequence[Mapping[str, Any]],
    *,
    now: str,
    new_entries_paused: bool = False,
    strategy_ids: Sequence[Any] = (),
    snapshot_id: str = "fixture-risk-snapshot-preview",
    reconciliation_id: str = "fixture-risk-reconciliation-preview",
    snapshot_age_seconds: int = 10,
    reconciliation_age_seconds: int = 5,
    state_version: str = "offline-v1",
    account_id: str | None = None,
):
    account_value = account_id or f"fixture-account-{environment}"
    state_digest = model.risk_state_digest(
        environment,
        positions,
        orders,
        strategy_ids=strategy_ids,
        new_entries_paused=new_entries_paused,
        state_version=state_version,
        account_id=account_value,
    )
    now_utc = model.to_utc(now)
    captured = now_utc - dt.timedelta(seconds=snapshot_age_seconds)
    completed = now_utc - dt.timedelta(seconds=reconciliation_age_seconds)
    expires = captured + dt.timedelta(seconds=30)
    snapshot = {
        "snapshotId": snapshot_id,
        "environment": environment,
        "accountId": account_value,
        "verified": True,
        "connected": True,
        "complete": True,
        "positionsComplete": True,
        "ordersComplete": True,
        "strategiesComplete": True,
        "newEntriesPaused": new_entries_paused,
        "capturedAt": model.iso_utc(captured),
        "expiresAt": model.iso_utc(expires),
        "stateDigest": state_digest,
    }
    reconciliation = {
        "reconciliationId": reconciliation_id,
        "environment": environment,
        "accountId": account_value,
        "verified": True,
        "complete": True,
        "completedAt": model.iso_utc(completed),
        "stateDigest": state_digest,
    }
    return snapshot, reconciliation


def _risk_final_evidence_fixture(
    authorization: model.RiskAuthorization,
    final_status: str,
    *,
    now: str,
    reduce_only_violation: bool = False,
    equity_verified: bool = True,
    equity_value: float | None = 203.85,
) -> dict[str, Any]:
    observed = model.iso_utc(model.to_utc(now) - dt.timedelta(seconds=1))
    account_id = authorization.account_id
    environment = authorization.environment.value
    commands = {
        model._command_target_id(command): command
        for command in authorization.planned_commands
    }
    targets = []
    target_statuses = {}
    for index, target_id in enumerate(authorization.target_ids):
        if final_status == "applied":
            status = "applied"
        elif final_status == "partially_applied":
            status = "applied" if index == 0 else "pending"
        else:
            status = "failed"
        target_statuses[target_id] = status
        entry = {
            "targetId": target_id,
            "status": status,
            "evidenceRef": f"fixture-final#target/{target_id}",
            "observedAt": observed,
            "accountId": account_id,
            "environment": environment,
        }
        command = commands[target_id]
        if command["kind"] == "cancel_order":
            entry["quantity"] = command["remainingQuantity"]
        elif command["kind"] == "close_position":
            entry["quantity"] = command["quantity"]
        targets.append(entry)
    orders = []
    for target_id in authorization.target_ids:
        command = commands[target_id]
        status = target_statuses[target_id]
        if command["kind"] == "cancel_order":
            order_id = command["orderId"]
            order_status = (
                "CANCELLED"
                if status == "applied"
                else "REJECTED"
                if status == "failed"
                else "NOTTRADED"
            )
            entry = {
                "targetId": target_id,
                "orderId": order_id,
                "quantity": command["quantity"],
                "previewFilledQuantity": command["previewFilledQuantity"],
                "filledQuantity": command["previewFilledQuantity"],
                "canceledQuantity": (
                    command["remainingQuantity"]
                    if status == "applied"
                    else 0.0
                ),
                "status": order_status,
                "evidenceRef": f"fixture-final#order/{order_id}",
                "observedAt": observed,
                "accountId": account_id,
                "environment": environment,
            }
        elif command["kind"] == "close_position":
            position_id = command["positionId"]
            order_id = f"close-{position_id}"
            order_status = (
                "ALLTRADED"
                if status == "applied"
                else "PARTTRADED"
                if status == "pending"
                else "REJECTED"
            )
            filled_quantity = (
                command["quantity"]
                if status == "applied"
                else command["quantity"] / 2.0
                if status == "pending"
                else 0.0
            )
            entry = {
                "targetId": target_id,
                "orderId": order_id,
                "positionId": position_id,
                "orderSide": command["orderSide"],
                "quantity": command["quantity"],
                "filledQuantity": filled_quantity,
                "reduceOnly": True,
                "status": order_status,
                "evidenceRef": f"fixture-final#order/{order_id}",
                "observedAt": observed,
                "accountId": account_id,
                "environment": environment,
            }
        else:
            continue
        orders.append(entry)
    remaining = sum(item["status"] in {"pending", "failed"} for item in targets)
    return {
        "known": True,
        "status": final_status,
        "observedAt": observed,
        "evidenceComplete": True,
        "accountId": account_id,
        "environment": environment,
        "targetEvidence": targets,
        "orderEvidence": {
            "complete": True,
            "observedAt": observed,
            "source": "fixture_final_exchange_order_snapshot",
            "accountId": account_id,
            "environment": environment,
            "orders": orders,
        },
        "equityEvidence": {
            "verified": equity_verified,
            "valueUsdt": equity_value,
            "observedAt": observed,
            "source": "fixture_final_exchange_equity_snapshot",
            "accountId": account_id,
            "environment": environment,
        },
        "remainingTargets": remaining,
        "reduceOnlyViolation": reduce_only_violation,
    }


def _q56_risk_controls() -> dict[str, Any]:
    positions = _risk_fixture_positions()
    orders = _risk_fixture_orders()
    preview_now = "2026-12-17T00:00:00Z"
    confirm_now = "2026-12-17T00:00:05Z"
    reconcile_now = "2026-12-17T00:00:10Z"
    request_specs = (
        ("pause_open", "demo", None),
        ("pause_research", "demo", None),
        ("cancel_unfilled_open_orders", "demo", None),
        ("close_long_only", "demo", None),
        ("close_short_only", "demo", None),
        ("close_product", "demo", "BTC"),
        ("close_all_strategies", "demo", None),
        ("emergency_protect", "demo", None),
    )
    previews = {}
    confirmations = {}
    for action, environment, product in request_specs:
        snapshot, reconciliation = _risk_proof_fixture(
            environment,
            positions,
            orders,
            now=preview_now,
        )
        preview = model.preview_risk_action(
            action,
            environment,
            positions,
            orders,
            product=product,
            operator_authorized=True,
            snapshot=snapshot,
            reconciliation=reconciliation,
            now=preview_now,
        )
        _require(preview.allowed, f"risk preview blocked: {action}: {preview.blockers}")
        _require(not preview.executed and not preview.network_called, f"risk preview executed {action}")
        current_snapshot, current_reconciliation = _risk_proof_fixture(
            environment,
            positions,
            orders,
            now=confirm_now,
            snapshot_id="fixture-risk-snapshot-current",
            reconciliation_id="fixture-risk-reconciliation-current",
            snapshot_age_seconds=2,
            reconciliation_age_seconds=1,
        )
        authorization = model.confirm_risk_action(
            preview,
            confirmed=True,
            scope_confirmed=True,
            real_money_confirmed=environment == "real",
            current_snapshot=current_snapshot,
            current_reconciliation=current_reconciliation,
            now=confirm_now,
        )
        _require(authorization.allowed, f"risk confirmation blocked: {action}: {authorization.reasons}")
        _require(not authorization.executed and not authorization.network_called, f"risk confirm executed {action}")
        for command in preview.planned_commands:
            if command["kind"] == "close_position":
                _require(command["reduceOnly"] is True, "close command is not reduce-only")
        previews[action] = preview
        confirmations[action] = authorization
    pause = previews["pause_open"]
    _require(not pause.new_risk_allowed_after and pause.manage_existing_allowed, "pause open semantics mismatch")
    cancel = previews["cancel_unfilled_open_orders"]
    canceled_cancel_ids = {item["orderId"] for item in cancel.orders_to_cancel}
    _require(
        canceled_cancel_ids == {"demo-order-btc-open", "demo-order-btc-add", "demo-order-xau-open"},
        "cancel-open order selection mismatch",
    )
    _require("demo-order-btc-protect" not in canceled_cancel_ids, "cancel-open touched protective order")
    _require("demo-order-manual-open" not in canceled_cancel_ids, "cancel-open touched manual order")
    long_only = previews["close_long_only"]
    _require({item["positionId"] for item in long_only.positions_to_close} == {"demo-btc-long"}, "close-long selection mismatch")
    _require("demo-manual-spy-long" in long_only.manual_positions_excluded, "manual long was not protected")
    short_only = previews["close_short_only"]
    _require(
        {item["positionId"] for item in short_only.positions_to_close}
        == {"demo-btc-short", "demo-xau-short"},
        "close-short selection mismatch",
    )
    product = previews["close_product"]
    _require(
        {item["positionId"] for item in product.positions_to_close}
        == {"demo-btc-long", "demo-btc-short"},
        "close-product selection mismatch",
    )
    close_all = previews["close_all_strategies"]
    _require(
        {item["positionId"] for item in close_all.positions_to_close}
        == {"demo-btc-long", "demo-btc-short", "demo-xau-short"},
        "close-all selection mismatch",
    )
    _require(
        set(close_all.strategies_to_stop)
        == {"strategy:demo-btc-long", "strategy:demo-btc-short", "strategy:demo-xau-short"},
        "close-all strategy stop set mismatch",
    )
    _require(not close_all.new_risk_allowed_after, "close-all preview enabled new risk")
    close_all_kinds = [command["kind"] for command in close_all.planned_commands]
    last_stop = max(index for index, kind in enumerate(close_all_kinds) if kind == "stop_strategy")
    first_destructive = min(
        index for index, kind in enumerate(close_all_kinds)
        if kind in {"cancel_order", "close_position"}
    )
    _require(last_stop < first_destructive, "close-all must stop strategies before cancel or close")
    emergency = previews["emergency_protect"]
    _require(emergency.emergency_latch and emergency.pause_new_entries, "emergency protection flags missing")
    _require(len(emergency.positions_to_close) == 0, "emergency protection unexpectedly closed positions")
    _require(
        {item["orderId"] for item in emergency.orders_to_cancel}
        == {"demo-order-btc-open", "demo-order-btc-add", "demo-order-xau-open"},
        "emergency cancel set mismatch",
    )
    manual_ids = {"demo-manual-spy-long", "demo-order-manual-open"}
    manual_touched = False
    for preview in previews.values():
        command_ids = {
            value
            for command in preview.planned_commands
            for value in (command.get("positionId"), command.get("orderId"))
            if value
        }
        manual_touched = manual_touched or bool(command_ids & manual_ids)
    _require(not manual_touched, "manual position or order was touched")
    manual_snapshot, manual_reconciliation = _risk_proof_fixture("demo", positions, orders, now=preview_now)
    manual_takeover = model.preview_risk_action(
        "close_all_strategies",
        "demo",
        positions,
        orders,
        controls_manual_positions=True,
        snapshot=manual_snapshot,
        reconciliation=manual_reconciliation,
        now=preview_now,
    )
    _require(
        not manual_takeover.allowed and "manual_position_takeover_forbidden" in manual_takeover.blockers,
        "manual takeover was not blocked",
    )
    real_snapshot, real_reconciliation = _risk_proof_fixture("real", positions, orders, now=preview_now)
    real_preview = model.preview_risk_action(
        "close_long_only",
        "real",
        positions,
        orders,
        operator_authorized=True,
        snapshot=real_snapshot,
        reconciliation=real_reconciliation,
        now=preview_now,
    )
    _require(real_preview.allowed and real_preview.real_money_confirmation_required, "real preview flag mismatch")
    real_current_snapshot, real_current_reconciliation = _risk_proof_fixture(
        "real",
        positions,
        orders,
        now=confirm_now,
        snapshot_id="fixture-risk-snapshot-real-current",
        reconciliation_id="fixture-risk-reconciliation-real-current",
        snapshot_age_seconds=2,
        reconciliation_age_seconds=1,
    )
    real_without_confirm = model.confirm_risk_action(
        real_preview,
        confirmed=True,
        scope_confirmed=True,
        real_money_confirmed=False,
        current_snapshot=real_current_snapshot,
        current_reconciliation=real_current_reconciliation,
        now=confirm_now,
    )
    real_with_confirm = model.confirm_risk_action(
        real_preview,
        confirmed=True,
        scope_confirmed=True,
        real_money_confirmed=True,
        current_snapshot=real_current_snapshot,
        current_reconciliation=real_current_reconciliation,
        now=confirm_now,
    )
    _require(not real_without_confirm.allowed and real_with_confirm.allowed, "real confirmation gate mismatch")
    repeated_snapshot, repeated_reconciliation = _risk_proof_fixture(
        "demo",
        positions,
        orders,
        now=preview_now,
    )
    repeated_preview = model.preview_risk_action(
        "close_product",
        "demo",
        positions,
        orders,
        product="BTC",
        operator_authorized=True,
        snapshot=repeated_snapshot,
        reconciliation=repeated_reconciliation,
        now=preview_now,
    )
    modified_positions = [dict(item) for item in positions]
    modified_positions[0]["contracts"] = 0.06
    changed_snapshot, changed_reconciliation = _risk_proof_fixture(
        "demo",
        modified_positions,
        orders,
        now=preview_now,
    )
    changed_preview = model.preview_risk_action(
        "close_product",
        "demo",
        modified_positions,
        orders,
        product="BTC",
        operator_authorized=True,
        snapshot=changed_snapshot,
        reconciliation=changed_reconciliation,
        now=preview_now,
    )
    _require(repeated_preview.preview_id == product.preview_id, "risk preview idempotency mismatch")
    _require(changed_preview.preview_id != product.preview_id, "changed risk state did not change idempotency key")
    strategy_scopes = (
        {"strategyId": "fixture-demo-extra", "environment": "demo"},
        {"strategyId": "fixture-real-extra", "environment": "real"},
    )
    scoped_snapshot, scoped_reconciliation = _risk_proof_fixture(
        "demo",
        positions,
        orders,
        now=preview_now,
        strategy_ids=strategy_scopes,
    )
    scoped_preview = model.preview_risk_action(
        "close_all_strategies",
        "demo",
        positions,
        orders,
        strategy_ids=strategy_scopes,
        snapshot=scoped_snapshot,
        reconciliation=scoped_reconciliation,
        now=preview_now,
    )
    _require("fixture-demo-extra" in scoped_preview.strategies_to_stop, "demo strategy scope missing")
    _require("fixture-real-extra" not in scoped_preview.strategies_to_stop, "real strategy leaked into demo scope")
    _require("fixture-real-extra" in scoped_preview.excluded_strategy_ids, "real strategy exclusion not recorded")
    unknown_orders = list(orders) + [{
        "orderId": "demo-order-unknown-status",
        "environment": "demo",
        "symbol": "BTC",
        "side": "long",
        "purpose": "open",
        "status": "MYSTERY_STATE",
        "quantity": 0.01,
        "reduceOnly": False,
        "ownerType": "strategy",
        "strategyId": "strategy:demo-btc-long",
    }]
    unknown_snapshot, unknown_reconciliation = _risk_proof_fixture(
        "demo",
        positions,
        unknown_orders,
        now=preview_now,
    )
    unknown_order_preview = model.preview_risk_action(
        "cancel_unfilled_open_orders",
        "demo",
        positions,
        unknown_orders,
        snapshot=unknown_snapshot,
        reconciliation=unknown_reconciliation,
        now=preview_now,
    )
    _require(not unknown_order_preview.allowed, "unknown order status did not block preview")
    _require(
        any(reason.startswith("unknown_order_status:") for reason in unknown_order_preview.blockers),
        "unknown order status blocker missing",
    )
    account_snapshot, account_reconciliation = _risk_proof_fixture(
        "demo",
        positions,
        orders,
        now=preview_now,
    )
    mixed_account_reconciliation = {
        **account_reconciliation,
        "accountId": "fixture-account-other",
    }
    mixed_account_preview = model.preview_risk_action(
        "cancel_unfilled_open_orders",
        "demo",
        positions,
        orders,
        snapshot=account_snapshot,
        reconciliation=mixed_account_reconciliation,
        now=preview_now,
    )
    _require(not mixed_account_preview.allowed, "mixed risk account was not blocked")
    _require("account_mismatch" in mixed_account_preview.blockers, "mixed account blocker missing")
    paused_snapshot, paused_reconciliation = _risk_proof_fixture(
        "demo",
        positions,
        orders,
        now=preview_now,
        new_entries_paused=True,
    )
    paused_reduction = model.preview_risk_action(
        "close_long_only",
        "demo",
        positions,
        orders,
        snapshot=paused_snapshot,
        reconciliation=paused_reconciliation,
        now=preview_now,
    )
    paused_current_snapshot, paused_current_reconciliation = _risk_proof_fixture(
        "demo",
        positions,
        orders,
        now=confirm_now,
        new_entries_paused=True,
        snapshot_id="fixture-risk-snapshot-paused-current",
        reconciliation_id="fixture-risk-reconciliation-paused-current",
        snapshot_age_seconds=2,
        reconciliation_age_seconds=1,
    )
    paused_authorization = model.confirm_risk_action(
        paused_reduction,
        confirmed=True,
        scope_confirmed=True,
        current_snapshot=paused_current_snapshot,
        current_reconciliation=paused_current_reconciliation,
        now=confirm_now,
    )
    paused_final = model.reconcile_risk_action(
        paused_authorization,
        _risk_final_evidence_fixture(paused_authorization, "applied", now=reconcile_now),
        now=reconcile_now,
    )
    _require(not paused_reduction.new_risk_allowed_after, "reduction cleared active pause")
    _require(not paused_final["newRiskAllowed"], "final reduction cleared active pause")
    authorization = confirmations["close_all_strategies"]
    unknown_final = model.reconcile_risk_action(authorization, {"known": False}, now=reconcile_now)
    partial_final = model.reconcile_risk_action(
        authorization,
        _risk_final_evidence_fixture(authorization, "partially_applied", now=reconcile_now),
        now=reconcile_now,
    )
    failed_final = model.reconcile_risk_action(
        authorization,
        _risk_final_evidence_fixture(authorization, "failed", now=reconcile_now),
        now=reconcile_now,
    )
    equity_unknown = model.reconcile_risk_action(
        authorization,
        _risk_final_evidence_fixture(
            authorization,
            "applied",
            now=reconcile_now,
            equity_verified=False,
            equity_value=None,
        ),
        now=reconcile_now,
    )
    reduce_violation = model.reconcile_risk_action(
        authorization,
        _risk_final_evidence_fixture(
            authorization,
            "applied",
            now=reconcile_now,
            reduce_only_violation=True,
        ),
        now=reconcile_now,
    )
    verified = model.reconcile_risk_action(
        authorization,
        _risk_final_evidence_fixture(authorization, "applied", now=reconcile_now),
        now=reconcile_now,
    )
    missing_evidence = model.reconcile_risk_action(
        authorization,
        {"known": True, "status": "applied", "evidenceComplete": False},
        now=reconcile_now,
    )
    _require(
        unknown_final["status"] == "BLOCKED_UNKNOWN_FINAL_STATUS"
        and not unknown_final["newRiskAllowed"]
        and not unknown_final["executionPerformedByModel"],
        "unknown final state did not fail closed",
    )
    _require(partial_final["status"] == "PARTIAL_PENDING_RECONCILIATION", "partial final state mismatch")
    _require(failed_final["status"] == "FAILED_MANUAL_REVIEW", "failed final state mismatch")
    _require(equity_unknown["status"] == "BLOCKED_UNVERIFIED_FINAL_EVIDENCE", "equity evidence did not block")
    _require(reduce_violation["status"] == "BLOCKED_REDUCE_ONLY_VIOLATION", "reduce-only violation did not block")
    _require(
        verified["status"] == "VERIFIED_APPLIED"
        and not verified["newRiskAllowed"]
        and not verified["executionPerformedByModel"],
        "verified close-all final state mismatch",
    )
    _require(
        missing_evidence["status"] == "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        "missing reconciliation evidence did not block",
    )
    cancel_authorization = confirmations["cancel_unfilled_open_orders"]
    cancel_verified = model.reconcile_risk_action(
        cancel_authorization,
        _risk_final_evidence_fixture(
            cancel_authorization,
            "applied",
            now=reconcile_now,
        ),
        now=reconcile_now,
    )
    latency_fill_payload = _risk_final_evidence_fixture(
        cancel_authorization,
        "applied",
        now=reconcile_now,
    )
    latency_cancel_order = next(
        item
        for item in latency_fill_payload["orderEvidence"]["orders"]
        if item["targetId"].startswith("order:")
    )
    latency_order_quantity = float(latency_cancel_order["quantity"])
    latency_preview_filled = float(
        latency_cancel_order["previewFilledQuantity"]
    )
    latency_final_filled = (
        latency_preview_filled + latency_order_quantity
    ) / 2.0
    latency_cancel_order["filledQuantity"] = latency_final_filled
    latency_cancel_order["canceledQuantity"] = (
        latency_order_quantity - latency_final_filled
    )
    latency_fill_blocked = model.reconcile_risk_action(
        cancel_authorization,
        latency_fill_payload,
        now=reconcile_now,
    )
    latency_fill_verified_payload = copy.deepcopy(latency_fill_payload)
    latency_fill_verified_payload["positionRiskReconciliation"] = {
        "reconciliationId": "fixture-latency-position-risk-reconciliation",
        "evidenceRef": "fixture#latency-position-risk-reconciliation",
        "source": "fixture_position_risk_reconciliation_snapshot",
        "verified": True,
        "complete": True,
        "positionReconciled": True,
        "riskReconciled": True,
        "accountId": cancel_authorization.account_id,
        "environment": cancel_authorization.environment.value,
        "observedAt": latency_cancel_order["observedAt"],
        "reconciledOrderIds": [latency_cancel_order["orderId"]],
    }
    latency_fill_verified = model.reconcile_risk_action(
        cancel_authorization,
        latency_fill_verified_payload,
        now=reconcile_now,
    )
    excessive_cancel_fill_payload = _risk_final_evidence_fixture(
        cancel_authorization,
        "applied",
        now=reconcile_now,
    )
    excessive_cancel_order = next(
        item
        for item in excessive_cancel_fill_payload["orderEvidence"]["orders"]
        if item["targetId"].startswith("order:")
    )
    excessive_cancel_order["filledQuantity"] = 999.0
    excessive_cancel_order["canceledQuantity"] = 0.0
    excessive_cancel_fill = model.reconcile_risk_action(
        cancel_authorization,
        excessive_cancel_fill_payload,
        now=reconcile_now,
    )
    invalid_cancel_payload = _risk_final_evidence_fixture(
        cancel_authorization,
        "applied",
        now=reconcile_now,
    )
    invalid_cancel_order = next(
        item
        for item in invalid_cancel_payload["orderEvidence"]["orders"]
        if item["targetId"].startswith("order:")
    )
    invalid_cancel_order["status"] = "ALLTRADED"
    invalid_cancel_final = model.reconcile_risk_action(
        cancel_authorization,
        invalid_cancel_payload,
        now=reconcile_now,
    )
    close_authorization = confirmations["close_long_only"]
    invalid_close_payload = _risk_final_evidence_fixture(
        close_authorization,
        "applied",
        now=reconcile_now,
    )
    invalid_close_order = next(
        item
        for item in invalid_close_payload["orderEvidence"]["orders"]
        if item["targetId"].startswith("position:")
    )
    invalid_close_order["status"] = "CANCELLED"
    invalid_close_final = model.reconcile_risk_action(
        close_authorization,
        invalid_close_payload,
        now=reconcile_now,
    )
    mismatched_account_payload = _risk_final_evidence_fixture(
        close_authorization,
        "applied",
        now=reconcile_now,
    )
    mismatched_account_payload["accountId"] = "fixture-account-other"
    mismatched_account_final = model.reconcile_risk_action(
        close_authorization,
        mismatched_account_payload,
        now=reconcile_now,
    )
    mismatched_environment_payload = _risk_final_evidence_fixture(
        close_authorization,
        "applied",
        now=reconcile_now,
    )
    mismatched_environment_payload["environment"] = "real"
    mismatched_environment_final = model.reconcile_risk_action(
        close_authorization,
        mismatched_environment_payload,
        now=reconcile_now,
    )
    terminalized_parttraded = model.normalize_order_status(
        "PARTTRADED",
        filled_quantity=1.0,
        quantity=1.0,
    )
    _require(
        cancel_verified["status"] == "VERIFIED_APPLIED"
        and cancel_verified["newRiskAllowed"] is True,
        "verified cancel action did not preserve authorized new-risk state",
    )
    _require(
        latency_fill_blocked["status"] == "BLOCKED_UNVERIFIED_FINAL_EVIDENCE"
        and latency_fill_blocked["newRiskAllowed"] is False
        and latency_fill_blocked["positionRiskReconciliationRequired"] is True
        and latency_fill_blocked["positionRiskReconciliationVerified"] is False,
        "latency fill passed without position/risk re-reconciliation",
    )
    _require(
        latency_fill_verified["status"] == "VERIFIED_APPLIED"
        and latency_fill_verified["newRiskAllowed"] is True
        and latency_fill_verified["positionRiskReconciliationRequired"] is True
        and latency_fill_verified["positionRiskReconciliationVerified"] is True,
        "verified latency-fill position/risk reconciliation was not accepted",
    )
    _require(
        excessive_cancel_fill["status"] == "BLOCKED_UNVERIFIED_FINAL_EVIDENCE"
        and excessive_cancel_fill["newRiskAllowed"] is False
        and any(
            reason.startswith("order_evidence_filled_quantity_exceeds_quantity:")
            for reason in excessive_cancel_fill["reasons"]
        ),
        "excessive cancel fill was not rejected",
    )
    _require(
        invalid_cancel_final["status"] == "BLOCKED_UNVERIFIED_FINAL_EVIDENCE"
        and invalid_cancel_final["newRiskAllowed"] is False
        and any(
            reason.startswith("cancel_order_alltraded_contradiction:")
            for reason in invalid_cancel_final["reasons"]
        ),
        "cancel action accepted ALLTRADED final order",
    )
    _require(
        invalid_close_final["status"] == "BLOCKED_UNVERIFIED_FINAL_EVIDENCE"
        and invalid_close_final["newRiskAllowed"] is False
        and any(
            reason.startswith("close_position_terminal_not_applied:")
            for reason in invalid_close_final["reasons"]
        ),
        "close action accepted cancelled final order",
    )
    _require(
        mismatched_account_final["status"] == "BLOCKED_UNVERIFIED_FINAL_EVIDENCE"
        and "final_state_account_mismatch" in mismatched_account_final["reasons"]
        and mismatched_account_final["newRiskAllowed"] is False,
        "final-state account mismatch was not rejected",
    )
    _require(
        mismatched_environment_final["status"]
        == "BLOCKED_UNVERIFIED_FINAL_EVIDENCE"
        and "final_state_environment_mismatch"
        in mismatched_environment_final["reasons"]
        and mismatched_environment_final["newRiskAllowed"] is False,
        "final-state environment mismatch was not rejected",
    )
    _require(
        terminalized_parttraded == "ALLTRADED",
        "fully filled PARTTRADED order was not normalized terminal",
    )
    expired_confirm = model.confirm_risk_action(
        previews["pause_open"],
        confirmed=True,
        scope_confirmed=True,
        current_snapshot=repeated_snapshot,
        current_reconciliation=repeated_reconciliation,
        now="2026-12-17T00:00:25Z",
    )
    changed_confirm_snapshot, changed_confirm_reconciliation = _risk_proof_fixture(
        "demo",
        modified_positions,
        orders,
        now=confirm_now,
        snapshot_id="fixture-risk-snapshot-changed",
        reconciliation_id="fixture-risk-reconciliation-changed",
        snapshot_age_seconds=2,
        reconciliation_age_seconds=1,
    )
    changed_confirm = model.confirm_risk_action(
        previews["pause_open"],
        confirmed=True,
        scope_confirmed=True,
        current_snapshot=changed_confirm_snapshot,
        current_reconciliation=changed_confirm_reconciliation,
        now=confirm_now,
    )
    _require(not expired_confirm.allowed and "preview_expired" in expired_confirm.reasons, "preview expiry not enforced")
    _require(
        not changed_confirm.allowed and "snapshot_state_mismatch" in changed_confirm.reasons,
        "confirmation snapshot state mismatch not enforced",
    )
    return {
        "status": "offline_eight_action_preview_and_confirmation_verified_no_execution",
        "actionMatrix": model.risk_control_matrix(),
        "orderStatusPolicy": {
            "backendStatuses": sorted(model.RISK_OPEN_ORDER_STATUSES),
            "terminalStatuses": sorted(model.RISK_TERMINAL_ORDER_STATUSES),
            "aliases": dict(sorted(model.RISK_ORDER_STATUS_ALIASES.items())),
            "unknownStatusBlocksPreview": True,
            "fullyFilledPartTradedNormalizedTerminal": (
                terminalized_parttraded == "ALLTRADED"
            ),
            "terminalizedProbe": terminalized_parttraded,
            "fixtureRawStatuses": {
                "btcOpen": "NOTTRADED",
                "btcAdd": "PARTTRADED",
                "xauOpen": "SUBMITTING",
                "manualOpenAlias": "open",
                "realOpenAlias": "submitted",
            },
        },
        "snapshotPolicy": {
            "requiresVerifiedSnapshot": True,
            "requiresConnected": True,
            "requiresAccountId": True,
            "enforcesSingleAccount": True,
            "requiresComplete": True,
            "requiresPositionsComplete": True,
            "requiresOrdersComplete": True,
            "requiresStrategiesComplete": True,
            "requiresVerifiedReconciliation": True,
            "requiresFreshTimestamps": True,
            "requiresStateDigestMatch": True,
            "rechecksOnConfirmation": True,
            "previewMaxAgeSeconds": 30,
            "reconciliationMaxAgeSeconds": 60,
        },
        "reconciliationEvidencePolicy": {
            "requiresUniqueTargetIds": True,
            "requiresUniqueOrderIds": True,
            "requiresExactOneToOneTargetEvidence": True,
            "requiresExactOneToOneOrderEvidence": True,
            "requiresQuantityMatch": True,
            "requiresPositionSideAndReduceOnlyEvidence": True,
            "requiresCompleteOrderEvidence": True,
            "requiresVerifiedFreshEquityEvidence": True,
            "requiresActionSpecificTerminalStatus": True,
            "requiresCancelFinallyCancelled": True,
            "requiresCloseFinallyAllTradedWithFullFill": True,
            "requiresCancelPreviewFilledQuantity": True,
            "requiresCancelFinalFilledQuantity": True,
            "requiresCancelQuantityConservation": True,
            "requiresPositionRiskRereconciliationAfterLatencyFill": True,
            "positionRiskRereconciliationProofValidated": True,
            "validatesAuthorizationActionAndCommandMetadataConsistency": True,
            "bindsFinalStateToAuthorizationAccountAndEnvironment": True,
            "bindsEachTargetOrderAndEquityEvidenceContext": True,
            "blockedResultNeverAllowsNewRisk": True,
            "duplicateEvidenceCannotVerify": True,
        },
        "previewFixtures": {action: _jsonable(preview) for action, preview in previews.items()},
        "confirmationFixtures": {action: _jsonable(auth) for action, auth in confirmations.items()},
        "closeAllCommandSequence": close_all_kinds,
        "strategyScopeFixture": {
            "includedDemoStrategy": "fixture-demo-extra",
            "excludedRealStrategy": "fixture-real-extra",
            "strategiesToStop": list(scoped_preview.strategies_to_stop),
            "excludedStrategyIds": list(scoped_preview.excluded_strategy_ids),
        },
        "unknownOrderStatusFixture": {
            "allowed": unknown_order_preview.allowed,
            "blockers": list(unknown_order_preview.blockers),
            "unknownOrderStatuses": _jsonable(unknown_order_preview.unknown_order_statuses),
        },
        "accountIsolationFixture": {
            "allowed": mixed_account_preview.allowed,
            "blockers": list(mixed_account_preview.blockers),
            "snapshotAccountId": account_snapshot["accountId"],
            "reconciliationAccountId": mixed_account_reconciliation["accountId"],
        },
        "pausedReductionFixture": {
            "beforePaused": True,
            "previewNewRiskAllowedAfter": paused_reduction.new_risk_allowed_after,
            "finalNewRiskAllowed": paused_final["newRiskAllowed"],
            "stillPaused": True,
        },
        "confirmationRecheckFixtures": {
            "expiredPreview": _jsonable(expired_confirm),
            "changedState": _jsonable(changed_confirm),
        },
        "manualProtection": {
            "defaultManualPositionsExcluded": True,
            "manualPositionIds": ["demo-manual-spy-long"],
            "manualOrderIds": ["demo-order-manual-open"],
            "manualTouchedByAnyPreview": manual_touched,
            "takeoverAttemptBlocked": not manual_takeover.allowed,
            "takeoverBlockers": list(manual_takeover.blockers),
        },
        "realMoneyFixture": {
            "previewAllowed": real_preview.allowed,
            "withoutExplicitConfirmation": _jsonable(real_without_confirm),
            "withExplicitConfirmation": _jsonable(real_with_confirm),
        },
        "idempotencyFixture": {
            "sameStatePreviewIdEqual": repeated_preview.preview_id == product.preview_id,
            "changedStatePreviewIdDifferent": changed_preview.preview_id != product.preview_id,
            "sameIdempotencyKey": repeated_preview.idempotency_key == product.idempotency_key,
        },
        "finalStateFixtures": {
            "unknown": unknown_final,
            "partial": partial_final,
            "failed": failed_final,
            "equityUnknown": equity_unknown,
            "reduceOnlyViolation": reduce_violation,
            "verifiedApplied": verified,
            "missingEvidence": missing_evidence,
            "verifiedCancelAllowedNewRisk": cancel_verified,
            "latencyFillWithoutRereconciliation": latency_fill_blocked,
            "latencyFillWithVerifiedRereconciliation": latency_fill_verified,
            "excessiveCancelFill": excessive_cancel_fill,
            "invalidCancelAllTraded": invalid_cancel_final,
            "invalidCloseCancelled": invalid_close_final,
            "accountBindingMismatch": mismatched_account_final,
            "environmentBindingMismatch": mismatched_environment_final,
        },
        "allCloseOrdersReduceOnly": True,
        "modelExecutionCount": 0,
        "networkCallCount": 0,
        "cachedBackendCapabilities": {
            "existingActions": [
                "start_session",
                "stop_session",
                "stop_and_close_single",
                "close_batch_stop_and_close",
                "confirm_flat_reconciliation",
            ],
            "missingActions": [
                "pause_new_entries_global",
                "pause_research",
                "cancel_unfilled_opening_orders_only",
                "close_long_only",
                "close_short_only",
                "close_product_only",
                "full_all_strategies_beyond_100_limit",
                "emergency_protection_latch",
            ],
        },
        "productionGaps": [
            "only_single_and_batch_stop_close_exist",
            "six_distinct_risk_operations_not_exposed",
            "native_browser_confirm_replaces_structured_scope_review",
            "final_equity_reconciliation_ux_incomplete",
        ],
    }


def _q57_server_health(
    audit: Mapping[str, Any],
    round_two: Mapping[str, Any],
    round_three: Mapping[str, Any],
    round_four: Mapping[str, Any],
    local_status: Mapping[str, Any] | None,
    local_status_meta: Mapping[str, Any],
) -> dict[str, Any]:
    report_as_of = model.to_utc(REPORT_AS_OF)
    latest_frame_ms = audit["periods"]["4H"]["end"]
    raw: dict[str, Any] = {
        "latest_candle": {
            "observedAt": latest_frame_ms,
            "value": "cached_4H_frames_end",
            "source": "output/v12-local/round2/frames.json",
            "status": "ok",
        }
    }
    if local_status is not None:
        raw["market_collection"] = {
            "observedAt": local_status.get("feed"),
            "value": "cached_local_public_feed_snapshot",
            "source": "output/public/status.json#feed",
            "status": "ok",
        }
        raw["research_queue"] = {
            "observedAt": local_status.get("at"),
            "value": {
                "jobs": local_status.get("jobs"),
                "errors": local_status.get("errors"),
            },
            "source": "output/public/status.json#jobs",
            "status": "ok",
        }
        raw["disk"] = {
            "observedAt": local_status.get("at"),
            "value": {"freeBytes": local_status.get("free")},
            "source": "output/public/status.json#free",
            "status": "ok",
        }
    actual = model.build_health_snapshot(raw, REPORT_AS_OF)
    _require(actual["overallStatus"] == "UNKNOWN", "actual health snapshot should remain UNKNOWN with missing telemetry")
    fresh_raw = {
        spec.key: {
            "observedAt": REPORT_AS_OF,
            "value": 0 if spec.key in {"running_strategies", "restarts_and_exceptions"} else "fixture_ok",
            "source": "deterministic_offline_fixture",
            "status": "ok",
        }
        for spec in model.HEALTH_CHECK_SPECS
    }
    fresh = model.build_health_snapshot(fresh_raw, REPORT_AS_OF)
    stale_raw = {key: dict(value) for key, value in fresh_raw.items()}
    stale_raw["latest_candle"]["observedAt"] = model.to_utc(REPORT_AS_OF) - dt.timedelta(seconds=600)
    stale = model.build_health_snapshot(stale_raw, REPORT_AS_OF)
    down_raw = {key: dict(value) for key, value in fresh_raw.items()}
    down_raw["websocket"]["status"] = "down"
    down_raw["websocket"]["reason"] = "fixture_stream_disconnected"
    down = model.build_health_snapshot(down_raw, REPORT_AS_OF)
    missing_raw = {key: dict(value) for key, value in fresh_raw.items() if key != "disk"}
    missing = model.build_health_snapshot(missing_raw, REPORT_AS_OF)
    invalid_raw = {key: dict(value) for key, value in fresh_raw.items()}
    invalid_raw["cpu"]["status"] = None
    invalid_raw["memory"]["value"] = ""
    invalid_raw["disk"]["value"] = {}
    invalid = model.build_health_snapshot(invalid_raw, REPORT_AS_OF)
    _require(fresh["overallStatus"] == "HEALTHY", "fresh health fixture mismatch")
    _require(stale["overallStatus"] == "STALE", "stale health fixture mismatch")
    _require(down["overallStatus"] == "DOWN", "down health fixture mismatch")
    _require(missing["overallStatus"] == "UNKNOWN", "missing health fixture mismatch")
    _require(invalid["overallStatus"] == "UNKNOWN", "invalid health fixture mismatch")
    recovery_default = model.recovery_plan(environment="demo")
    recovery_demo = model.recovery_plan(
        environment="demo",
        demo_reconciliation_verified=True,
        demo_recovery_authorized=True,
    )
    recovery_live_blocked = model.recovery_plan(
        environment="real",
        demo_reconciliation_verified=True,
        demo_recovery_authorized=True,
        live_reconciliation_verified=True,
        live_recovery_authorized=False,
    )
    recovery_live = model.recovery_plan(
        environment="real",
        demo_reconciliation_verified=True,
        demo_recovery_authorized=True,
        live_reconciliation_verified=True,
        live_recovery_authorized=True,
    )
    _require(not recovery_default["demo"]["resumeAllowed"], "demo recovery did not require reconciliation")
    _require(recovery_demo["demo"]["resumeAllowed"], "verified demo recovery was blocked")
    _require(not recovery_live_blocked["live"]["resumeAllowed"], "live recovery did not require independent authorization")
    _require(recovery_live["live"]["resumeAllowed"], "authorized live recovery was blocked")
    _require(not recovery_live["fabricateMissedTrades"], "recovery would fabricate missed trades")
    _require(not recovery_live["duplicateOrdersAllowed"], "recovery would duplicate orders")
    _require(not recovery_live["windowsAutoStartEnabled"], "Windows auto-start must remain disabled")
    snapshot_summary = None
    if local_status is not None:
        snapshot_at = model.to_utc(local_status["at"])
        snapshot_summary = {
            "source": "output/public/status.json",
            "fileSha256": local_status_meta.get("fileSha256"),
            "atUtc": model.iso_utc(snapshot_at),
            "ageSecondsAtReport": (report_as_of - snapshot_at).total_seconds(),
            "staleAtReport": (report_as_of - snapshot_at).total_seconds() > 300,
            "active": local_status.get("active"),
            "local": local_status.get("local"),
            "errors": local_status.get("errors"),
            "jobs": local_status.get("jobs"),
            "freeBytes": local_status.get("free"),
            "accountCount": len(local_status.get("accounts", [])),
        }
    return {
        "status": "offline_health_policy_verified_live_telemetry_unknown",
        "actualSnapshot": actual,
        "healthFixtures": {
            "fresh": fresh,
            "stale": stale,
            "criticalDown": down,
            "missingField": missing,
            "missingStatusAndEmptyValue": invalid,
        },
        "recoveryFixtures": {
            "demoWithoutReconciliation": recovery_default,
            "demoVerifiedAndAuthorized": recovery_demo,
            "liveVerifiedButUnauthorized": recovery_live_blocked,
            "liveVerifiedAndAuthorized": recovery_live,
        },
        "localSnapshot": snapshot_summary,
        "cachedEvidence": {
            "latest4HCloseUtc": model.iso_utc(latest_frame_ms),
            "latest4HCloseAgeSeconds": (report_as_of - model.to_utc(latest_frame_ms)).total_seconds(),
            "roundTwoFrames": True,
            "roundThreeSchedulerDaemonRunning": round_three.get("scheduler", {}).get("daemonRunning"),
            "roundFourPromotionApproved": round_four["q44Promotion"]["approved"],
            "composeHealthchecks": [
                "mysql",
                "clickhouse",
                "quant",
                "backend",
                "frontend",
                "shadow",
            ],
            "guardedBootRequiresZeroActiveSessions": True,
            "windowsAutoStartEnabled": False,
        },
        "requiredSignals": [
            spec.key for spec in model.HEALTH_CHECK_SPECS
        ],
        "unknownSignals": actual["unknownFields"],
        "staleSignals": actual["staleFields"],
        "productionGap": "No unified health center or live CPU/memory/backup/version/restart/WebSocket telemetry is exposed.",
    }


def _q58_visual_system() -> dict[str, Any]:
    matrix = model.visual_system_matrix()
    return {
        "status": "offline_visual_policy_matrix_complete_browser_acceptance_unverified",
        "policy": {
            "brand": "CoinScope",
            "mainNavigation": ["交易工作台", "量化研究", "自动交易", "收益分析", "系统管理"],
            "requiredThemes": ["light", "dark"],
            "requiredChartActions": ["drag", "zoom", "fullscreen", "reset_view"],
            "requiredTableActions": ["sticky_header", "sort", "filter"],
            "requiredMoneyFormat": ["amount", "percentage"],
            "requiredStateLabels": [
                "environment",
                "actualUpdateTime",
                "stale",
                "errorReason",
                "remedy",
            ],
            "reducedMotion": True,
            "minimumViewportWidth": 320,
        },
        "matrix": matrix,
        "browserAcceptanceVerified": False,
        "visualRegressionRun": False,
        "productionGaps": [item["gap"] for item in matrix["gaps"]],
    }


def _summary(report: Mapping[str, Any]) -> dict[str, Any]:
    q47 = report["q47Workbench"]
    q48 = report["q48AutoTrading"]
    q49 = report["q49StrategyDetail"]
    q50 = report["q50DecisionTrace"]
    q51 = report["q51ChartLayers"]
    q52 = report["q52IncomeCenter"]
    q53 = report["q53AiResearch"]
    q54 = report["q54OperatingReports"]
    q55 = report["q55Notifications"]
    q56 = report["q56RiskControls"]
    q57 = report["q57ServerHealth"]
    q58 = report["q58VisualSystem"]
    return {
        "decision": (
            "离线完成 Q47-Q58 运营、收益、通知、风控、健康与视觉策略合同及夹具核验；"
            "真实交易所账户、生产服务、通知投递、风险执行和浏览器验收均未核验。"
        ),
        "mode": "offline",
        "permissions": PERMISSIONS,
        "promotion": False,
        "promoted": [],
        "operationalCompliance": False,
        "liveOperationalVerified": False,
        "offlineFixturesAreLiveEvidence": False,
        "items": [f"Q{item}" for item in range(47, 59)],
        "keyResults": {
            "workbenchFixturePanelCount": q47["fixtureCoverage"]["panelCount"],
            "workbenchCurrentDataAvailablePanels": q47["currentDataAvailability"]["availableCount"],
            "workbenchCurrentUiPresentPanels": q47["currentUiSummary"]["presentPanelCount"],
            "defaultEnvironment": q48["defaultEnvironment"],
            "environmentCount": q48["environmentCount"],
            "environmentSwitchNeverStarts": q48["switchNeverStartsStrategy"],
            "environmentSwitchPreservesSessions": q48["switchNeverChangesRunningSessions"],
            "strategyOrderTraceable": q49["orderTraceFixture"]["trace"]["traceable"],
            "strategyInvalidTraceRejected": all(item["rejected"] for item in q49["invalidTraceFixtures"]),
            "decisionFixtureCount": len(q50["decisionFixtures"]),
            "cachedRoundThreeDecisionCount": len(q50["cachedRoundThreeDecisions"]),
            "decisionHistoricalRecomputeMatch": q50["historicalRecompute"]["matchesStoredTrace"],
            "chartLayerCount": len(q51["matrix"]["specs"]),
            "chartDefaultLayerCount": len(q51["defaultEnabledLayers"]),
            "chartCachedMarkerCount": q51["cachedMarkerCount"],
            "chartFixtureMarkerCount": q51["fixtureMarkerCount"],
            "incomePeriods": len(q52["fixture"]["periods"]),
            "incomeFixtureNetPnlUsdt": q52["fixture"]["attribution"]["total"]["netPnlUsdt"],
            "incomeAttributionResidualUsdt": q52["fixture"]["attribution"]["attributionResidualUsdt"],
            "incomeCalendarDays": len(q52["fixture"]["calendar"]),
            "actualAiTaskCount": len(q53["actualAiTasks"]),
            "aiReportedCalls": q53["actualAiState"]["calls"],
            "aiFixtureStageCount": len(q53["taskLedgerFixture"]["stages"]),
            "dailyReportOnSchedule": q54["dailyReportFixture"]["scheduled"],
            "weeklyReportOnSchedule": q54["weeklyReportFixture"]["scheduled"],
            "dailyReportTradeCount": q54["dailyReportFixture"]["tradeCount"],
            "weeklyReportTradeCount": q54["weeklyReportFixture"]["tradeCount"],
            "noTradeReasonKnown": q54["noTradeReportFixture"]["noTradeReasonKnown"],
            "notificationSeverityCount": len(q55["severityMap"]),
            "notificationDeduplicated": q55["dedupeFixture"]["duplicateDeduplicated"],
            "notificationRecoveryLinked": q55["recoveryFixture"]["recoveryCreated"],
            "notificationRedactionPassed": q55["redactionFixture"]["sensitiveValuesExcluded"],
            "riskActionCount": q56["actionMatrix"]["actionCount"],
            "riskPreviewCount": len(q56["previewFixtures"]),
            "riskConfirmationCount": len(q56["confirmationFixtures"]),
            "riskManualPositionsProtected": not q56["manualProtection"]["manualTouchedByAnyPreview"],
            "riskUnknownFinalBlocked": q56["finalStateFixtures"]["unknown"]["status"]
            == "BLOCKED_UNKNOWN_FINAL_STATUS",
            "riskModelExecutionCount": q56["modelExecutionCount"],
            "healthActualUnknown": q57["actualSnapshot"]["overallStatus"] == "UNKNOWN",
            "healthUnknownSignalCount": len(q57["unknownSignals"]),
            "healthStaleSignalCount": len(q57["staleSignals"]),
            "healthRecoveryLiveAuthorizationRequired": not q57["recoveryFixtures"][
                "liveVerifiedButUnauthorized"
            ]["live"]["resumeAllowed"],
            "visualCheckCount": q58["matrix"]["checkCount"],
            "visualGapCount": len(q58["matrix"]["gaps"]),
            "visualBrowserAcceptanceVerified": q58["browserAcceptanceVerified"],
            "modelExecutionCount": q56["modelExecutionCount"],
            "networkCallCount": q56["networkCallCount"],
        },
        "offlineFixturesUsed": [
            "Q47 unified workbench display fixture",
            "Q48 environment switch scenarios",
            "Q49 strategy version and order provenance fixture",
            "Q50 trade/wait/reject and AI advisory fixtures",
            "Q51 chart marker and clickback fixtures",
            "Q52 Beijing period, attribution, calendar and settlement fixtures",
            "Q53 AI task ledger scaffold fixture",
            "Q54 Beijing 08:00 daily/weekly report fixtures",
            "Q55 notification dedupe, recovery and privacy fixtures",
            "Q56 eight risk preview, confirmation and reconciliation fixtures",
            "Q57 health freshness/unknown/down and recovery fixtures",
            "Q58 visual/accessibility policy matrix",
        ],
    }


def study(
    frames: Mapping[str, Any],
    audit: Mapping[str, Any],
    round_two: Mapping[str, Any],
    round_three: Mapping[str, Any],
    round_four: Mapping[str, Any],
    local_status: Mapping[str, Any] | None,
    *,
    frames_file_sha256: str,
    round_two_meta: Mapping[str, Any],
    round_three_meta: Mapping[str, Any],
    round_four_meta: Mapping[str, Any],
    local_status_meta: Mapping[str, Any],
) -> dict[str, Any]:
    q47 = _q47_workbench(round_two, round_three, round_four, local_status_meta, audit)
    q48 = _q48_auto_trading(local_status_meta)
    q49 = _q49_strategy_detail(
        round_two,
        round_three,
        round_four,
        round_two_meta,
        round_three_meta,
        round_four_meta,
    )
    q50 = _q50_decision_trace(round_three)
    q51 = _q51_chart_layers(frames, round_two, round_three, round_four)
    q52 = _q52_income_center(
        round_two,
        round_three,
        round_four,
        local_status,
        local_status_meta,
    )
    q53 = _q53_ai_research(round_three)
    q54 = _q54_operating_reports(frames, audit, round_three, round_four)
    q55 = _q55_notifications()
    q56 = _q56_risk_controls()
    q57 = _q57_server_health(
        audit,
        round_two,
        round_three,
        round_four,
        local_status,
        local_status_meta,
    )
    q58 = _q58_visual_system()
    report = {
        "schemaVersion": SCHEMA_VERSION,
        "version": VERSION,
        "round": 5,
        "mode": "offline",
        "permissions": PERMISSIONS,
        "promotion": False,
        "connectionAttemptedByRunner": False,
        "data": _data_view(
            audit,
            frames_file_sha256,
            round_two_meta,
            round_three_meta,
            round_four_meta,
            local_status_meta,
        ),
        "q47Workbench": q47,
        "q48AutoTrading": q48,
        "q49StrategyDetail": q49,
        "q50DecisionTrace": q50,
        "q51ChartLayers": q51,
        "q52IncomeCenter": q52,
        "q53AiResearch": q53,
        "q54OperatingReports": q54,
        "q55Notifications": q55,
        "q56RiskControls": q56,
        "q57ServerHealth": q57,
        "q58VisualSystem": q58,
        "limitations": [
            "本轮只读取本机 cached Round 2-4、frames 与 output/public/status.json 快照，未连接交易所、真实账户、服务器、数据库、AI Provider 或生产接口。",
            "Q47、Q49、Q50、Q51、Q52、Q54、Q55、Q56、Q57 的完整交互状态均包含 deterministic_offline_fixture；夹具只验证策略、失败关闭和展示合同，不是生产运行证据。",
            "output/public/status.json 是旧版本机研究快照且相对报告时点已过期，不能作为当前 V12 影子账户或服务器在线证明。",
            "Q48 环境切换只验证状态机和授权边界，未创建、启动或停止任何策略实例。",
            "Q49 的订单溯源只验证模型夹具；当前真实订单没有订单时版本和证据不可变快照，无法据此宣称已完成线上追溯。",
            "Q50 的 Round 3 决策只保留摘要和拒绝原因，未保存原始逐项检查输入；三个 trade/wait/reject 样例为离线模型夹具。",
            "Q51 的多层交易标记混合 cached Round 2/4 证据与离线夹具，AI 时间点不等于真实 AI 调用，实时成交和持仓图层未核验。",
            "Q52 的账户收益窗口、盈亏日历、归因和极端损失均来自离线夹具，Round 4 Q45 仅是模拟器审计；demo/live 账单未加载。",
            "Q53 没有真实 AI 任务或 Provider 调用，Round 3 AI 状态为 0 调用、0 付费预算、服务器成本未知，任务账本夹具不构成执行证据。",
            "Q54 的本机策略调度仍是 UTC 00:00 研究任务且守护进程未运行；本轮未安装或启动北京时间 08:00 自动日报/周报任务。",
            "Q55 默认只验证站内通知合同；Email、企业微信和钉钉未配置、未授权、未投递。",
            "Q56 的八个风险动作全部为 preview/confirmation/reconciliation 模型，modelExecutionCount=0、networkCallCount=0；真实资金操作接口尚未实现。",
            "Q57 实际健康快照有大量 UNKNOWN 和 STALE，CPU、内存、备份、版本、重启、WebSocket 与逐策略对账实时数据均未提供。",
            "Q58 只完成源码盘点、确定性视觉策略和验收矩阵，未运行浏览器、截图、移动设备或屏幕阅读器验收。",
            "所有离线结论均不修改 Round 2-4 归档、不运行 UI、后端、服务器、交易或调度任务。",
        ],
    }
    report["summary"] = _summary(report)
    _require(report["mode"] == "offline", "report mode must be offline")
    _require(report["permissions"] == PERMISSIONS, "report permissions mismatch")
    _require(report["promotion"] is False, "report promotion must be false")
    _require(report["summary"]["promotion"] is False, "summary promotion must be false")
    _require(all(value is False for value in report["permissions"].values()), "all permissions must be false")
    _require(report["summary"]["keyResults"]["modelExecutionCount"] == 0, "model executed risk actions")
    _require(report["summary"]["keyResults"]["networkCallCount"] == 0, "model made network calls")
    return _jsonable(report)


def _verify_existing_archive(
    run: Path,
    identity: Mapping[str, Any],
    uid: str,
    frames_file_sha256: str,
    round_two_meta: Mapping[str, Any],
    round_three_meta: Mapping[str, Any],
    round_four_meta: Mapping[str, Any],
    local_status_meta: Mapping[str, Any],
) -> dict[str, Any]:
    seal = run / "manifest.json"
    report_path = run / "report.json"
    _require(report_path.is_file(), "round-five archive report is missing")
    manifest = json.loads(seal.read_bytes())
    _require(manifest.get("immutable") is True, "round-five archive is not immutable")
    _require(manifest.get("schemaVersion") == SCHEMA_VERSION, "round-five manifest schema mismatch")
    _require(manifest.get("id") == uid, "round-five archive id mismatch")
    _require(manifest.get("fingerprint") == uid, "round-five fingerprint mismatch")
    _require(manifest.get("identity") == identity, "round-five identity mismatch")
    _require(manifest.get("permissions") == PERMISSIONS, "round-five manifest permissions mismatch")
    _require(manifest.get("promotion") is False, "round-five manifest promotion must be false")
    _require(
        manifest.get("input", {}).get("frames", {}).get("fileSha256") == frames_file_sha256,
        "round-five manifest frames hash mismatch",
    )
    _require(
        manifest.get("input", {}).get("roundTwo", {}).get("fileSha256")
        == round_two_meta["fileSha256"],
        "round-five manifest round-two hash mismatch",
    )
    _require(
        manifest.get("input", {}).get("roundThree", {}).get("fileSha256")
        == round_three_meta["fileSha256"],
        "round-five manifest round-three hash mismatch",
    )
    _require(
        manifest.get("input", {}).get("roundFour", {}).get("fileSha256")
        == round_four_meta["fileSha256"],
        "round-five manifest round-four hash mismatch",
    )
    _require(
        manifest.get("input", {}).get("localSnapshot") == dict(local_status_meta),
        "round-five manifest local snapshot metadata mismatch",
    )
    _require(
        digest(report_path.read_bytes()) == manifest.get("hashes", {}).get("report.json"),
        "round-five archived report hash mismatch",
    )
    report = json.loads(report_path.read_bytes())
    _require(report.get("schemaVersion") == SCHEMA_VERSION, "round-five report schema mismatch")
    _require(report.get("id") == uid, "round-five report id mismatch")
    _require(report.get("fingerprint") == uid, "round-five report fingerprint mismatch")
    _require(
        report.get("manifest") == f"round5/runs/{uid}/manifest.json",
        "round-five report manifest reference mismatch",
    )
    _require(report.get("mode") == "offline", "round-five archived report mode mismatch")
    _require(report.get("permissions") == PERMISSIONS, "round-five archived report permissions mismatch")
    _require(report.get("promotion") is False, "round-five archived report promotion must be false")
    return report


def publish(
    folder: str | Path = DEFAULT,
    *,
    frames_path: str | Path | None = None,
    round_two_path: str | Path | None = None,
    round_three_path: str | Path | None = None,
    round_four_path: str | Path | None = None,
    local_status_path: str | Path | None = None,
):
    folder = Path(folder)
    frames_file = Path(frames_path) if frames_path is not None else folder / "round2" / "frames.json"
    round_two_file = Path(round_two_path) if round_two_path is not None else folder / "round-two.json"
    round_three_file = Path(round_three_path) if round_three_path is not None else folder / "round-three.json"
    round_four_file = Path(round_four_path) if round_four_path is not None else folder / "round-four.json"
    local_status_file = (
        Path(local_status_path)
        if local_status_path is not None
        else DEFAULT_LOCAL_STATUS
    )
    frames_file_sha256 = digest(frames_file.read_bytes())
    frames, audit = load_frames(frames_file)
    _require(digest(frames_file.read_bytes()) == frames_file_sha256, "frames input changed during load")
    round_two, round_two_meta = _load_round_two(
        round_two_file,
        frames_file_sha256=frames_file_sha256,
        audit=audit,
    )
    round_three, round_three_meta = _load_round_three(
        round_three_file,
        frames_file_sha256=frames_file_sha256,
        audit=audit,
    )
    round_four, round_four_meta = _load_round_four(
        round_four_file,
        frames_file_sha256=frames_file_sha256,
        audit=audit,
        round_three_file_sha256=round_three_meta["fileSha256"],
    )
    local_status, local_status_meta = _load_local_status(local_status_file)
    identity = experiment_identity(
        audit=audit,
        frames_file_sha256=frames_file_sha256,
        round_two_meta=round_two_meta,
        round_three_meta=round_three_meta,
        round_four_meta=round_four_meta,
        local_status_meta=local_status_meta,
    )
    uid = digest(encode(identity))
    run = folder / "round5" / "runs" / uid
    seal = run / "manifest.json"
    report_path = run / "report.json"
    if seal.exists():
        report = _verify_existing_archive(
            run,
            identity,
            uid,
            frames_file_sha256,
            round_two_meta,
            round_three_meta,
            round_four_meta,
            local_status_meta,
        )
    else:
        _require(not report_path.exists(), "orphan round-five report without manifest")
        report = study(
            frames,
            audit,
            round_two,
            round_three,
            round_four,
            local_status,
            frames_file_sha256=frames_file_sha256,
            round_two_meta=round_two_meta,
            round_three_meta=round_three_meta,
            round_four_meta=round_four_meta,
            local_status_meta=local_status_meta,
        )
        report["id"] = uid
        report["fingerprint"] = uid
        report["manifest"] = f"round5/runs/{uid}/manifest.json"
        payload = encode(report)
        manifest = {
            "schemaVersion": SCHEMA_VERSION,
            "version": VERSION,
            "round": 5,
            "id": uid,
            "fingerprint": uid,
            "immutable": True,
            "identity": identity,
            "input": identity["input"],
            "round5Sources": identity["round5Sources"],
            "hashes": {"report.json": digest(payload)},
            "permissions": PERMISSIONS,
            "promotion": False,
        }
        save(report_path, payload)
        save(seal, encode(manifest))
    _require(report.get("id") == uid, "round-five report id mismatch")
    _require(report.get("fingerprint") == uid, "round-five fingerprint mismatch")
    _require(report.get("manifest") == f"round5/runs/{uid}/manifest.json", "round-five manifest reference mismatch")
    _require(report.get("mode") == "offline", "not an offline report")
    _require(report.get("permissions") == PERMISSIONS, "report permissions mismatch")
    _require(report.get("promotion") is False, "report promotion must remain false")
    _require(report.get("summary", {}).get("promotion") is False, "summary promotion must remain false")
    payload = encode(report)
    save(folder / "round-five.json", payload)
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", default=str(DEFAULT))
    parser.add_argument("--frames")
    parser.add_argument("--round-two")
    parser.add_argument("--round-three")
    parser.add_argument("--round-four")
    parser.add_argument("--local-status")
    args = parser.parse_args()
    report = publish(
        folder=args.folder,
        frames_path=args.frames,
        round_two_path=args.round_two,
        round_three_path=args.round_three,
        round_four_path=args.round_four,
        local_status_path=args.local_status,
    )
    print(report["id"], report["mode"], report["promotion"])
    keys = report["summary"]["keyResults"]
    print(
        "risk",
        keys["riskActionCount"],
        "modelExecution",
        keys["modelExecutionCount"],
        "network",
        keys["networkCallCount"],
    )
    print(
        "reports",
        keys["dailyReportOnSchedule"],
        keys["weeklyReportOnSchedule"],
        "healthUnknown",
        keys["healthUnknownSignalCount"],
    )


if __name__ == "__main__":
    main()


__all__ = [
    "CODE_FILES",
    "DEFAULT",
    "DEFAULT_LOCAL_STATUS",
    "DEPENDENCY_FILES",
    "PERMISSIONS",
    "REPORT_AS_OF",
    "ROOT",
    "ROUND5_SOURCE_FILES",
    "SCHEMA_VERSION",
    "VERSION",
    "_load_local_status",
    "_load_round_four",
    "_load_round_three",
    "_load_round_two",
    "_q47_workbench",
    "_q48_auto_trading",
    "_q49_strategy_detail",
    "_q50_decision_trace",
    "_q51_chart_layers",
    "_q52_income_center",
    "_q53_ai_research",
    "_q54_operating_reports",
    "_q55_notifications",
    "_q56_risk_controls",
    "_q57_server_health",
    "_q58_visual_system",
    "_summary",
    "code_hashes",
    "experiment_identity",
    "main",
    "publish",
    "study",
]
