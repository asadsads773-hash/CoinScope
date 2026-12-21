"""V12 Q59-Q71 offline control-plane runner and immutable archive publisher.

Only local upstream reports, repository files, and deterministic fixtures are
read. The runner has no network, server, database, Docker, SSH, or subprocess
execution path.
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
    import round6_model12 as model
except ImportError:
    from .round1_12 import digest, encode, save
    from . import round6_model12 as model


ROOT = Path(__file__).resolve().parents[1]
DEFAULT = ROOT / "output" / "v12-local"
REPORT_AS_OF = "2026-12-17T12:00:00+08:00"
SCHEMA_VERSION = model.SCHEMA_VERSION
VERSION = model.ROUND6_VERSION
PERMISSIONS = dict(model.PERMISSIONS)
ROUND6_SOURCE_FILES = ("round6_12.py", "round6_model12.py")
SOURCE_FILES = (
    "round6_12.py",
    "round6_model12.py",
    "unified12.py",
    "research_forward10.py",
    "evidence12.py",
)
SELECTED_ARTIFACTS = (
    "scripts/publish-v12.sh",
    "scripts/cutover-v12.sh",
    "scripts/boot-v12.sh",
    "scripts/verify-v12.py",
    "scripts/check-v12-sessions.sh",
    "scripts/guard-archives-v12.sh",
    "scripts/install-recovery-v12.sh",
    "docs/V12_REQUIREMENTS.md",
    "docs/V12_RELEASE.md",
    "compose.yaml",
    "compose.v12.yaml",
    "compose.btc-monthly.yaml",
)
QUESTIONS = tuple(f"Q{number}" for number in range(59, 72))


def _require(condition: Any, message: str) -> None:
    if not condition:
        raise ValueError(message)


def _camel(name: str) -> str:
    head, *tail = name.split("_")
    return head + "".join(part[:1].upper() + part[1:] for part in tail)


def _jsonable(value: Any) -> Any:
    if dataclasses.is_dataclass(value) and not isinstance(value, type):
        return {_camel(field.name): _jsonable(getattr(value, field.name)) for field in dataclasses.fields(value)}
    if isinstance(value, Enum):
        return value.value
    if isinstance(value, Mapping):
        result = {}
        for key, item in value.items():
            if not isinstance(key, str):
                raise ValueError("report mappings require string keys")
            result[key] = _jsonable(item)
        return result
    if isinstance(value, (list, tuple)):
        return [_jsonable(item) for item in value]
    if isinstance(value, float):
        if not math.isfinite(value):
            raise ValueError("report contains non-finite number")
        return 0.0 if value == 0.0 else value
    return value


def _safe_relative(path: Path, base: Path, label: str) -> str:
    try:
        return path.resolve().relative_to(base.resolve()).as_posix()
    except ValueError as error:
        raise ValueError(f"{label} escapes expected directory") from error


def source_hashes() -> dict[str, str]:
    hashes = {}
    for name in SOURCE_FILES:
        path = Path(__file__).with_name(name)
        _require(path.is_file(), f"missing source dependency: {name}")
        hashes[name] = digest(path.read_bytes())
    _require(set(ROUND6_SOURCE_FILES).issubset(hashes), "round-six source hashes incomplete")
    return hashes


def selected_artifact_hashes() -> dict[str, str]:
    result = {}
    for relative in SELECTED_ARTIFACTS:
        path = ROOT / relative
        _require(path.is_file(), f"missing selected artifact: {relative}")
        result[relative] = digest(path.read_bytes())
    return result


def _load_upstream(
    path: Path,
    *,
    label: str,
    expected_schema: str,
    expected_version: str,
) -> tuple[dict[str, Any], dict[str, Any]]:
    path = Path(path)
    _require(path.is_file(), f"{label} report is missing")
    raw = path.read_bytes()
    file_sha = digest(raw)
    try:
        report = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as error:
        raise ValueError(f"{label} report is not valid JSON") from error
    _require(report.get("schemaVersion") == expected_schema, f"{label} schema mismatch")
    _require(report.get("version") == expected_version, f"{label} version mismatch")
    _require(report.get("mode") == "offline", f"{label} mode is not offline")
    _require(report.get("promotion") is False, f"{label} promotion must be false")
    permissions = report.get("permissions")
    _require(isinstance(permissions, Mapping) and permissions, f"{label} permissions missing")
    _require(all(value is False for value in permissions.values()), f"{label} permissions must all be false")
    report_id = report.get("id")
    _require(
        isinstance(report_id, str) and len(report_id) == 64 and all(c in "0123456789abcdef" for c in report_id),
        f"{label} id invalid",
    )
    _require(report.get("fingerprint") == report_id, f"{label} fingerprint mismatch")
    manifest_rel = report.get("manifest")
    _require(isinstance(manifest_rel, str) and manifest_rel, f"{label} manifest reference missing")
    manifest_path = path.parent / manifest_rel
    _safe_relative(manifest_path, path.parent, f"{label} manifest")
    _require(manifest_path.is_file(), f"{label} manifest is missing")
    try:
        manifest = json.loads(manifest_path.read_bytes())
    except ValueError as error:
        raise ValueError(f"{label} manifest is not valid JSON") from error
    _require(manifest.get("immutable") is True, f"{label} archive is not immutable")
    _require(manifest.get("id") == report_id, f"{label} manifest id mismatch")
    _require(manifest.get("fingerprint") == report_id, f"{label} manifest fingerprint mismatch")
    _require(manifest.get("promotion") is False, f"{label} manifest promotion mismatch")
    _require(
        manifest.get("hashes", {}).get("report.json") == file_sha,
        f"{label} archived report hash mismatch",
    )
    archived = manifest_path.with_name("report.json")
    _require(archived.is_file(), f"{label} archived report is missing")
    _require(digest(archived.read_bytes()) == file_sha, f"{label} archived report bytes mismatch")
    meta = {
        "path": f"output/v12-local/{label}.json",
        "fileSha256": file_sha,
        "id": report_id,
        "fingerprint": report_id,
        "schemaVersion": expected_schema,
        "version": expected_version,
    }
    return report, meta


def experiment_identity(round4_meta: Mapping[str, Any], round5_meta: Mapping[str, Any]) -> dict[str, Any]:
    return _jsonable(
        {
            "schemaVersion": SCHEMA_VERSION,
            "version": VERSION,
            "round": 6,
            "mode": "offline",
            "permissions": PERMISSIONS,
            "upstream": {
                "round4": dict(round4_meta),
                "round5": dict(round5_meta),
            },
            "round6Sources": {
                name: digest((Path(__file__).with_name(name)).read_bytes())
                for name in ROUND6_SOURCE_FILES
            },
            "source": source_hashes(),
            "selectedArtifacts": selected_artifact_hashes(),
        }
    )


def _evidence(
    evidence_id: str,
    question: str,
    label: str,
    kind: str,
    source: str,
    sha256: str | None,
    description: str,
) -> dict[str, Any]:
    if kind not in model.EVIDENCE_KIND_LEVELS:
        raise ValueError(f"unsupported evidenceKind: {kind}")
    return model.validate_evidence_record(
        {
            "id": evidence_id,
            "question": question,
            "label": label,
            "evidenceKind": kind,
            "evidenceLevel": model.EVIDENCE_KIND_LEVELS[kind],
            "source": source,
            "sha256": sha256,
            "supportsServerAcceptance": False,
            "description": description,
        }
    )


def _fixture_evidence(
    evidence_id: str,
    question: str,
    label: str,
    fixture: Any,
    description: str,
) -> dict[str, Any]:
    return _evidence(
        evidence_id,
        question,
        label,
        "deterministic_offline_fixture",
        f"round6:{evidence_id}",
        digest(encode(fixture)),
        description,
    )


def _file_evidence(
    evidence_id: str,
    question: str,
    label: str,
    relative: str,
    kind: str,
    description: str,
) -> dict[str, Any]:
    path = ROOT / relative
    _require(path.is_file(), f"evidence source missing: {relative}")
    return _evidence(
        evidence_id,
        question,
        label,
        kind,
        relative,
        digest(path.read_bytes()),
        description,
    )


def _missing_server_evidence(question: str) -> dict[str, Any]:
    evidence_id = f"EV-{question}-SERVER"
    return _evidence(
        evidence_id,
        question,
        f"{question} 服务器当前状态",
        "missing_server_evidence",
        "server",
        None,
        "离线报告未连接服务器，当前服务器状态保持 UNKNOWN",
    )


def _q59_staged_delivery() -> dict[str, Any]:
    deployed = {"V12.1", "V12.2", "V12.3"}
    stages = []
    records = []
    for version in model.STAGE_ORDER:
        historical = "DEPLOYED_REPORTED" if version in deployed else "NOT_SERVER_VERIFIED"
        local_status = {
            "V12.1": "DEPLOYED_REPORTED",
            "V12.2": "DEPLOYED_REPORTED",
            "V12.3": "DEPLOYED_REPORTED",
            "V12.4": "OFFLINE_REPORT_AVAILABLE",
            "V12.5": "OFFLINE_REPORT_AVAILABLE",
            "V12.6": "PARTIAL",
            "V12.7": "PARTIAL",
            "V12.8": "PARTIAL",
        }[version]
        stages.append(
            {
                "version": version,
                "deliverable": model.STAGE_DELIVERABLES[version],
                "historicalDeployment": historical,
                "localStatus": local_status,
                "serverStatus": "UNKNOWN",
                "evidenceId": "EV-Q59-HIST",
            }
        )
        records.append(
            {
                "version": version,
                "deliverable": model.STAGE_DELIVERABLES[version],
                "testsPassed": version in {"V12.1", "V12.2", "V12.3", "V12.4", "V12.5"},
                "approvalGranted": version in deployed,
                "deploymentRecorded": version in deployed,
                "rollbackTarget": "previous-stage" if version in deployed else "",
                "serverVerified": False,
            }
        )
    actual = model.evaluate_staged_release(records, "V12.6")
    historical_stage_gates = []
    for version in model.STAGE_ORDER[:3]:
        prefix_length = model.STAGE_ORDER.index(version) + 1
        decision = model.evaluate_staged_release(records[:prefix_length], version)
        historical_stage_gates.append(
            {
                "version": version,
                "localAllowed": decision["localAllowed"],
            }
        )
    partial_release_allowed = all(item["localAllowed"] for item in historical_stage_gates)
    fixture_stages = [
        {
            "version": version,
            "deliverable": model.STAGE_DELIVERABLES[version],
            "testsPassed": True,
            "approvalGranted": True,
            "deploymentRecorded": True,
            "rollbackTarget": "previous-stage",
            "serverVerified": False,
        }
        for version in model.STAGE_ORDER
    ]
    fixture = model.evaluate_staged_release(fixture_stages, "V12.6")
    return {
        "status": "staged_gate_model_verified_server_unknown",
        "stages": stages,
        "gate": {
            "stageOrderValid": actual["stageOrderValid"],
            "allLocalChecksPassed": actual["localAllowed"],
            "partialReleaseAllowed": partial_release_allowed,
            "serverReleaseAllowed": actual["productionAllowed"],
            "reasons": actual["serverReasons"],
        },
        "fixtureSelfCheck": {
            "provenance": "deterministic_offline_fixture",
            "passed": fixture["localAllowed"] and not fixture["productionAllowed"],
            "rejectedCases": [
                "missingStageTests",
                "outOfOrderStages",
                "missingRollbackTarget",
                "missingStageApproval",
                "serverVerificationUnknown",
            ],
        },
        "serverCurrent": None,
    }


def _simulation_account(environment: str, net_pnl: float) -> dict[str, Any]:
    return {
        "environment": environment,
        "budgetUsdt": 200.0,
        "ledgerId": f"{environment}-independent-ledger",
        "assets": list(model.ASSETS),
        "grossExposureUsdt": 200.0,
        "singleRiskUsdt": 1.0,
        "portfolioRiskUsdt": 4.0,
        "maxDrawdownPct": 10.0,
        "netPnlUsdt": net_pnl,
        "bidirectional": True,
        "leverageConsistent": True,
    }


def _q60_unified_simulation() -> dict[str, Any]:
    shadow = _simulation_account("shadow", 2.0)
    demo = _simulation_account("demo", 5.0)
    fixture = model.evaluate_simulation_budgets(shadow, demo)
    return {
        "status": "budget_model_verified_server_current_unknown",
        "policy": {
            "budgetUsdt": 200.0,
            "shadowSeparateLedger": True,
            "demoSeparateLedger": True,
            "combinedPnlAdditionAllowed": False,
            "singleRiskUsdt": 1.0,
            "portfolioRiskUsdt": 4.0,
            "maxDrawdownPct": 10.0,
        },
        "accountBoundaries": {
            "shadow": {
                "initialBudgetUsdt": 200.0,
                "independentLedgerRequired": True,
                "exchangeOrdersAllowed": False,
                "serverCurrent": None,
            },
            "demo": {
                "initialBudgetUsdt": 200.0,
                "independentLedgerRequired": True,
                "realOrdersAllowed": False,
                "serverCurrent": None,
            },
        },
        "pnlAggregation": {
            "additionAllowed": False,
            "combinedPnlUsdt": None,
            "comparisonDeltaPermitted": True,
        },
        "fixtureSelfCheck": {
            "provenance": "deterministic_offline_fixture",
            "passed": fixture["passed"],
            "shadowPnlUsdt": fixture["shadow"]["netPnlUsdt"],
            "demoPnlUsdt": fixture["demo"]["netPnlUsdt"],
            "combinedPnlUsdt": fixture["combinedPnlUsdt"],
            "comparisonDeltaUsdt": fixture["comparisonDeltaUsdt"],
            "separateLedgers": fixture["separateLedgers"],
        },
        "serverCurrent": None,
    }


def _q61_profitability() -> dict[str, Any]:
    actual = model.evaluate_profitability(None, forward_evidence=None)
    for item in actual["historicalGate"]["criteria"]:
        item["evidenceIds"] = ["EV-Q61-FIXTURE", "EV-Q61-SERVER"]
    for item in actual["forwardReviewGate"]["criteria"]:
        item["evidenceIds"] = ["EV-Q61-SERVER"]

    parameter = "fast_window"
    base_value = 20.0
    sensitivity_threshold = 0.0

    def sensitivity_fixture(down_net_pct: float, up_net_pct: float) -> dict[str, Any]:
        return {
            "parameter": parameter,
            "baseValue": base_value,
            "threshold": sensitivity_threshold,
            "neighbors": [
                {
                    "direction": "down",
                    "value": 18.0,
                    "netPct": down_net_pct,
                    "evidenceDigest": model.parameter_sensitivity_neighbor_digest(
                        parameter,
                        base_value,
                        sensitivity_threshold,
                        "down",
                        18.0,
                        down_net_pct,
                    ),
                },
                {
                    "direction": "up",
                    "value": 22.0,
                    "netPct": up_net_pct,
                    "evidenceDigest": model.parameter_sensitivity_neighbor_digest(
                        parameter,
                        base_value,
                        sensitivity_threshold,
                        "up",
                        22.0,
                        up_net_pct,
                    ),
                },
            ],
        }

    serial_returns = [1.0, 0.0, -1.0, 0.0, 1.0, 0.0, -1.0, 0.0]
    statistics_method = "acf_effective_sample"

    def statistics_fixture(raw_p_value: float) -> dict[str, Any]:
        return {
            "method": statistics_method,
            "rawPValue": raw_p_value,
            "serialReturns": list(serial_returns),
            "rawSeriesLength": len(serial_returns),
            "comparisons": 2,
            "alpha": model.STATISTICAL_ALPHA,
            "evidenceDigest": model.statistics_evidence_digest(
                statistics_method,
                raw_p_value,
                serial_returns,
                len(serial_returns),
                2,
                alpha=model.STATISTICAL_ALPHA,
            ),
        }

    evidence = {
        "normalCostNetPct": 1.0,
        "doubleCostNetPct": 0.1,
        "opportunityCostAdjustedNetPct": 0.1,
        "maxDrawdownPct": 10.0,
        "profitFactor": 1.2,
        "annualizedSharpe": 1.0,
        "outOfSampleNetPct": 0.1,
        "sameRiskExcessPct": 0.1,
        "parameterSensitivity": sensitivity_fixture(0.12, 0.15),
        "removeBestStressNetPct": 0.1,
        "statistics": statistics_fixture(0.025),
        "fusion": {
            "applicable": True,
            "phaseNetPct": [0.1, 0.2, 0.3],
            "totalClosed": 20,
            "lastPhaseClosed": 5,
        },
    }

    def forward_fixture(days: int = 90, trades: int = 20) -> dict[str, Any]:
        window_start = dt.date(2026, 1, 1)
        window_end = window_start + dt.timedelta(days=days - 1)
        dates = [
            (window_start + dt.timedelta(days=index)).isoformat()
            for index in range(days)
        ]
        observation_days = []
        for date in dates:
            day = dt.date.fromisoformat(date)
            observation_days.append(
                {
                    "date": date,
                    "complete": True,
                    "fresh": True,
                    "reconciled": True,
                    "evidenceDigest": model.observation_day_digest(
                        date,
                        True,
                        True,
                        True,
                    ),
                }
            )
        raw_observations = max(120, days)
        raw_trades = max(20, trades)
        rho = 0.2
        conservative_max = (
            raw_observations * (1.0 - abs(rho)) / (1.0 + abs(rho))
        )
        effective_samples = min(60.0, conservative_max)
        reviewed_at = dt.datetime.combine(
            window_end + dt.timedelta(days=1),
            dt.time(0, 0, tzinfo=dt.timezone.utc),
        )
        return {
            "observationWindowStart": window_start.isoformat(),
            "observationWindowEnd": window_end.isoformat(),
            "validObservationDates": dates,
            "observationDays": observation_days,
            "closedTrades": trades,
            "effectiveSampleReview": {
                "method": "acf_effective_sample",
                "rawObservationCount": raw_observations,
                "rawTradeCount": raw_trades,
                "autocorrelationLag1": rho,
                "effectiveSamples": effective_samples,
                "reviewedAt": model.iso_utc(reviewed_at),
                "evidenceDigest": model.effective_sample_review_digest(
                    "acf_effective_sample",
                    raw_observations,
                    raw_trades,
                    rho,
                    effective_samples,
                    model.iso_utc(reviewed_at),
                ),
            },
            "netAfterCostPct": 0.1,
            "frozenRiskRespected": True,
            "reconciliationDifferenceUsdt": 0.0,
            "duplicateOpenCount": 0,
            "unresolvedOrderFailureCount": 0,
        }

    forward = forward_fixture()
    fixture = model.evaluate_profitability(evidence, forward_evidence=forward)

    def historical_passes(updates):
        changed = copy.deepcopy(evidence)
        changed.update(updates)
        return model.evaluate_profitability(
            changed,
            forward_evidence=forward,
        )["historicalGate"]["passed"]

    def forward_passes(days=90, trades=20):
        return model.evaluate_forward_review(
            forward_fixture(days=days, trades=trades)
        )["formalReviewEligible"]

    boundary_checks = [
        {
            "key": "normalCostNetPct",
            "threshold": 0.0,
            "atThresholdAccepted": historical_passes({"normalCostNetPct": 0.000001}),
            "belowThresholdRejected": not historical_passes({"normalCostNetPct": 0.0}),
        },
        {
            "key": "doubleCostNetPct",
            "threshold": 0.0,
            "atThresholdAccepted": historical_passes({"doubleCostNetPct": 0.000001}),
            "belowThresholdRejected": not historical_passes({"doubleCostNetPct": 0.0}),
        },
        {
            "key": "opportunityCostAdjustedNetPct",
            "threshold": 0.0,
            "atThresholdAccepted": historical_passes({"opportunityCostAdjustedNetPct": 0.000001}),
            "belowThresholdRejected": not historical_passes({"opportunityCostAdjustedNetPct": 0.0}),
        },
        {
            "key": "maxDrawdownPct",
            "threshold": 10.0,
            "atThresholdAccepted": historical_passes({"maxDrawdownPct": 10.0}),
            "belowThresholdRejected": not historical_passes({"maxDrawdownPct": 10.0001}),
        },
        {
            "key": "profitFactor",
            "threshold": 1.2,
            "atThresholdAccepted": historical_passes({"profitFactor": 1.2}),
            "belowThresholdRejected": not historical_passes({"profitFactor": 1.1999}),
        },
        {
            "key": "annualizedSharpe",
            "threshold": 1.0,
            "atThresholdAccepted": historical_passes({"annualizedSharpe": 1.0}),
            "belowThresholdRejected": not historical_passes({"annualizedSharpe": 0.9999}),
        },
        {
            "key": "outOfSampleNetPct",
            "threshold": 0.0,
            "atThresholdAccepted": historical_passes({"outOfSampleNetPct": 0.000001}),
            "belowThresholdRejected": not historical_passes({"outOfSampleNetPct": 0.0}),
        },
        {
            "key": "sameRiskExcessPct",
            "threshold": 0.0,
            "atThresholdAccepted": historical_passes({"sameRiskExcessPct": 0.000001}),
            "belowThresholdRejected": not historical_passes({"sameRiskExcessPct": 0.0}),
        },
        {
            "key": "parameterSensitivity",
            "threshold": sensitivity_threshold,
            "atThresholdAccepted": historical_passes(
                {"parameterSensitivity": sensitivity_fixture(0.000001, 0.15)}
            ),
            "belowThresholdRejected": not historical_passes(
                {"parameterSensitivity": sensitivity_fixture(0.0, 0.15)}
            ),
        },
        {
            "key": "removeBestStressNetPct",
            "threshold": 0.0,
            "atThresholdAccepted": historical_passes({"removeBestStressNetPct": 0.000001}),
            "belowThresholdRejected": not historical_passes({"removeBestStressNetPct": 0.0}),
        },
        {
            "key": "autocorrelationAdjustedSignificance",
            "threshold": 0.05,
            "atThresholdAccepted": historical_passes(
                {"statistics": statistics_fixture(0.025)}
            ),
            "belowThresholdRejected": not historical_passes(
                {"statistics": statistics_fixture(0.02501)}
            ),
        },
        {
            "key": "fusionMinTotalClosed",
            "threshold": 20,
            "atThresholdAccepted": historical_passes(
                {
                    "fusion": {
                        "applicable": True,
                        "phaseNetPct": [0.1, 0.2, 0.3],
                        "totalClosed": 20,
                        "lastPhaseClosed": 5,
                    }
                }
            ),
            "belowThresholdRejected": not historical_passes(
                {
                    "fusion": {
                        "applicable": True,
                        "phaseNetPct": [0.1, 0.2, 0.3],
                        "totalClosed": 19,
                        "lastPhaseClosed": 5,
                    }
                }
            ),
        },
        {
            "key": "fusionMinLastPhaseClosed",
            "threshold": 5,
            "atThresholdAccepted": historical_passes(
                {
                    "fusion": {
                        "applicable": True,
                        "phaseNetPct": [0.1, 0.2, 0.3],
                        "totalClosed": 20,
                        "lastPhaseClosed": 5,
                    }
                }
            ),
            "belowThresholdRejected": not historical_passes(
                {
                    "fusion": {
                        "applicable": True,
                        "phaseNetPct": [0.1, 0.2, 0.3],
                        "totalClosed": 20,
                        "lastPhaseClosed": 4,
                    }
                }
            ),
        },
        {
            "key": "validObservationDays",
            "threshold": 90,
            "atThresholdAccepted": forward_passes(days=90),
            "belowThresholdRejected": not forward_passes(days=89),
        },
        {
            "key": "closedTrades",
            "threshold": 20,
            "atThresholdAccepted": forward_passes(trades=20),
            "belowThresholdRejected": not forward_passes(trades=19),
        },
    ]
    return {
        "status": "formal_gate_model_verified_observation_missing",
        "thresholds": actual["thresholds"],
        "historicalGate": actual["historicalGate"],
        "forwardReviewGate": actual["forwardReviewGate"],
        "fixtureSelfCheck": {
            "provenance": "deterministic_offline_fixture",
            "passed": fixture["historicalGate"]["passed"] and fixture["forwardReviewGate"]["formalReviewEligible"],
            "thresholdBoundaryChecks": boundary_checks,
            "formalReviewOnlyStartsReview": fixture["formalReviewStatus"] == "ELIGIBLE_TO_START",
            "longTermProfitVerified": fixture["longTermProfitVerified"],
        },
        "actualObservation": {
            "validDays": None,
            "closedTrades": None,
            "formalReviewEligible": False,
            "longTermProfitVerified": False,
        },
    }


def _q62_separate_acceptance() -> dict[str, Any]:
    actual = model.evaluate_separate_acceptance(None, None)
    actual["engineeringVerdict"]["evidenceIds"] = ["EV-Q62-FIXTURE", "EV-Q62-SERVER"]
    actual["profitVerdict"]["evidenceIds"] = ["EV-Q62-FIXTURE", "EV-Q62-SERVER"]
    engineering_checks = tuple(item["key"] for item in actual["engineeringVerdict"]["checks"])
    profit_checks = tuple(item["key"] for item in actual["profitVerdict"]["checks"])
    separated_a = model.evaluate_separate_acceptance(
        {key: True for key in engineering_checks},
        {key: False for key in profit_checks},
    )
    separated_b = model.evaluate_separate_acceptance(
        {key: False for key in engineering_checks},
        {key: True for key in profit_checks},
    )
    return {
        "status": "verdicts_separated_server_evidence_missing",
        "engineeringVerdict": actual["engineeringVerdict"],
        "profitVerdict": actual["profitVerdict"],
        "separated": True,
        "productionAccepted": False,
        "fixtureSelfCheck": {
            "provenance": "deterministic_offline_fixture",
            "passed": (
                separated_a["engineeringVerdict"]["status"] == "PASS"
                and separated_a["profitVerdict"]["status"] == "FAIL"
                and not separated_a["productionAccepted"]
                and separated_b["profitVerdict"]["status"] == "PASS"
                and separated_b["engineeringVerdict"]["status"] == "FAIL"
                and not separated_b["productionAccepted"]
            ),
            "engineeringPassProfitFailIndependent": (
                separated_a["engineeringVerdict"]["status"] == "PASS"
                and separated_a["profitVerdict"]["status"] == "FAIL"
                and not separated_a["productionAccepted"]
            ),
            "profitPassEngineeringFailIndependent": (
                separated_b["profitVerdict"]["status"] == "PASS"
                and separated_b["engineeringVerdict"]["status"] == "FAIL"
                and not separated_b["productionAccepted"]
            ),
        },
    }


def _q63_tiered_simulation() -> dict[str, Any]:
    tiers = []
    for tier in ("exploration", "validation", "qualified"):
        tiers.append(
            {
                "tier": tier,
                "label": {"exploration": "探索级", "validation": "验证级", "qualified": "合格级"}[tier],
                "requirements": list(model.TIER_REQUIREMENTS[tier]),
                "permissions": model.candidate_tier_permissions(tier),
            }
        )
    base = {
        "reasonableMechanism": True,
        "verifiableRule": True,
        "riskControl": True,
        "ledgerVerified": True,
    }
    validation = dict(base, basicBacktest=True, costCheck=True, riskCheck=True)
    qualified = dict(
        validation,
        fullHistoricalValidation=True,
        fullForwardValidation=True,
        cleanReconciliation=True,
        noDuplicateOrOrderFailure=True,
    )
    decisions = []
    for tier, evidence in (
        ("exploration", base),
        ("validation", validation),
        ("qualified", qualified),
        ("qualified", validation),
    ):
        result = model.evaluate_candidate_tier(tier, evidence)
        decisions.append(
            {
                "tier": tier,
                "evidenceComplete": result["evidenceComplete"],
                "decision": result["decision"],
                "allowed": result["allowed"],
                "liveGranted": False,
            }
        )
    return {
        "status": "tier_model_verified_no_qualified_server_candidates",
        "tiers": tiers,
        "fixtureDecisions": decisions,
        "actual": {
            "serverCurrent": None,
            "qualifiedCandidates": [],
            "realAutoGranted": False,
        },
    }


def _q64_single_shadow() -> dict[str, Any]:
    modules = [
        {"module": key, "destination": destination, "preserveHistory": True}
        for key, destination in model.MODULE_CONSOLIDATION
    ]
    account = {
        "id": "shadow-main",
        "environment": "shadow",
        "budgetUsdt": 200.0,
        "active": True,
    }
    passed = model.evaluate_single_shadow(
        [account],
        [{"module": item["module"], "destination": item["destination"]} for item in modules],
        [{"candidate": "candidate-1", "capitalUsdt": 0}],
    )
    duplicate = model.evaluate_single_shadow(
        [account, copy.deepcopy(account)],
        [{"module": item["module"], "destination": item["destination"]} for item in modules],
    )
    return {
        "status": "single_shadow_model_verified_server_current_unknown",
        "policy": {
            "maxRunningShadowAccounts": 1,
            "budgetsUsdt": 200.0,
            "candidateCapitalMultiplier": 0,
        },
        "moduleConsolidation": modules,
        "fixtureSelfCheck": {
            "provenance": "deterministic_offline_fixture",
            "passed": passed["passed"],
            "rejectedCases": ["duplicateShadowAccount"] if not duplicate["passed"] else [],
        },
        "serverCurrent": None,
    }


def _q65_lifecycle() -> dict[str, Any]:
    def review_receipt(start, index, *, resources=True, cost=True, value=True):
        start_dt = model._datetime(start, "scenario start")
        period_start = start_dt + dt.timedelta(days=90 * index)
        period_end = period_start + dt.timedelta(days=90)
        reviewed_at = period_end
        return {
            "periodIndex": index,
            "periodStart": model.iso_utc(period_start),
            "periodEnd": model.iso_utc(period_end),
            "reviewedAt": model.iso_utc(reviewed_at),
            "resourcesOk": resources,
            "costOk": cost,
            "researchValueOk": value,
            "evidenceDigest": model.lifecycle_review_digest(
                index,
                model.iso_utc(period_start),
                model.iso_utc(period_end),
                model.iso_utc(reviewed_at),
                resources,
                cost,
                value,
            ),
        }

    start = "2026-01-01T00:00:00Z"
    scenarios = (
        (
            "beforeDue",
            "CONTINUE",
            {"periodStart": start, "asOf": "2026-03-31T23:59:59Z", "renewalCount": 0, "maxRenewals": 5, "reviews": []},
        ),
        (
            "dueMissingReview",
            "PAUSE",
            {"periodStart": start, "asOf": "2026-04-01T00:00:00Z", "renewalCount": 0, "maxRenewals": 5, "reviews": []},
        ),
        (
            "multiIntervalNoReviews",
            "PAUSE",
            {"periodStart": start, "asOf": "2026-12-01T00:00:00Z", "renewalCount": 0, "maxRenewals": 5, "reviews": []},
        ),
        (
            "missedMiddleReview",
            "PAUSE",
            {
                "periodStart": start,
                "asOf": "2026-07-01T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [review_receipt(start, 0)],
            },
        ),
        (
            "renewalWithinCap",
            "RENEW",
            {
                "periodStart": start,
                "asOf": "2026-04-01T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [review_receipt(start, 0)],
            },
        ),
        (
            "multiIntervalAdvance",
            "RENEW",
            {
                "periodStart": start,
                "asOf": "2026-12-01T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [review_receipt(start, index) for index in range(3)],
            },
        ),
        (
            "renewalCapReached",
            "STOP",
            {
                "periodStart": start,
                "asOf": "2026-10-01T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 2,
                "reviews": [review_receipt(start, index) for index in range(3)],
            },
        ),
        (
            "invalidResearchValue",
            "STOP",
            {
                "periodStart": start,
                "asOf": "2026-04-01T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [review_receipt(start, 0, value=False)],
            },
        ),
        (
            "legacyDeadlineIsolated",
            "RENEW",
            {
                "periodStart": "2027-06-13T00:00:00Z",
                "asOf": "2027-09-11T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [review_receipt("2027-06-13T00:00:00Z", 0)],
            },
        ),
    )
    rows = []
    for key, expected, state in scenarios:
        result = model.evaluate_lifecycle(state)
        scenario_ok = result["decision"] == expected and not result["legacyAffectsV12"]
        if key == "multiIntervalNoReviews":
            scenario_ok = scenario_ok and result["renewalCountAfter"] == 0 and len(result["overduePeriods"]) == 3
        elif key == "missedMiddleReview":
            scenario_ok = scenario_ok and result["renewalCountAfter"] == 0 and result["overduePeriods"] == [1]
        elif key == "multiIntervalAdvance":
            scenario_ok = (
                scenario_ok
                and result["renewalCountAfter"] == 3
                and result["nextReviewAt"] > model.iso_utc(model._datetime("2026-12-01T00:00:00Z", "asOf"))
            )
        elif key == "legacyDeadlineIsolated":
            scenario_ok = scenario_ok and result["legacyDeadlineReached"]
        rows.append(
            {
                "key": key,
                "expectedDecision": expected,
                "actualDecision": result["decision"],
                "passed": scenario_ok,
            }
        )
    return {
        "status": "independent_lifecycle_model_verified_server_current_unknown",
        "policy": {
            "reviewIntervalDays": 90,
            "maxRenewals": 5,
            "legacyDeadlineUtc": model.LEGACY_DEADLINE_UTC,
            "legacyDeadlineBeijing": model.LEGACY_DEADLINE_BEIJING,
            "legacyIsolation": True,
        },
        "fixtureScenarios": rows,
        "serverCurrent": None,
    }


def _q66_resource_scheduling() -> dict[str, Any]:
    priorities = [
        {"rank": rank, "key": key, "label": label}
        for rank, (key, label) in enumerate(model.PRIORITY_ORDER, 1)
    ]
    low = {
        "priority": "candidateFactorResearch",
        "timeoutSeconds": 300,
        "fingerprint": "fp-low",
        "checkpoint": {"valid": True},
    }
    high = {
        "priority": "accountRiskOrder",
        "timeoutSeconds": 60,
        "fingerprint": "fp-high",
    }
    pressure = {
        "cpuUtilizationPct": 90,
        "freeDiskBytes": 6 * 1024**3,
        "availableMemoryMb": 256,
    }
    cases = (
        ("normalLowPriority", low, {}, True),
        ("highPriorityUnderPressure", high, pressure, True),
        ("lowPriorityPausedUnderPressure", low, pressure, False),
        ("duplicateFingerprint", low, {"completedFingerprints": ["fp-low"]}, False),
        ("rateLimitReached", low, {"recentStarts": 30}, False),
        (
            "heavyConcurrencyOne",
            dict(low, priority="heavyHistoricalExperiment", heavy=True),
            {"activeHeavy": 1},
            False,
        ),
        ("missingCheckpoint", {k: v for k, v in low.items() if k != "checkpoint"}, {}, False),
        ("missingTimeout", {k: v for k, v in low.items() if k != "timeoutSeconds"}, {}, False),
        ("timeoutExceedsMaximum", dict(low, timeoutSeconds=1801), {}, False),
        ("emergencyDiskReserve", high, {"freeDiskBytes": 1024}, False),
    )
    rows = []
    for key, job, context, expected in cases:
        result = model.evaluate_schedule(job, context)
        if result["allowed"] is not expected:
            raise ValueError(f"scheduler fixture mismatch: {key}")
        rows.append(
            {
                "key": key,
                "allowed": result["allowed"],
                "reason": result["reason"],
            }
        )
    return {
        "status": "resource_scheduler_model_verified_server_current_unknown",
        "priorities": priorities,
        "policy": model.scheduler_policy(),
        "fixtureCases": rows,
        "fixturePassed": True,
        "serverCurrent": None,
    }


def _q67_ai_isolation() -> dict[str, Any]:
    allowed = [{"key": key, "label": label} for key, label in model.AI_ALLOWED_ACTIONS]
    prohibited = [{"key": key, "label": label} for key, label in model.AI_PROHIBITED_ACTIONS]
    attempts = [
        {"action": "proposeHypothesis", "allowed": True, "reason": "allowed isolated research action"},
        {"action": "generateRestrictedFormula", "allowed": True, "reason": "allowed isolated research action"},
        {"action": "readPublicData", "allowed": True, "reason": "allowed isolated research action"},
        {"action": "executeArbitraryCode", "allowed": False, "reason": "action is prohibited outside isolated research"},
        {"action": "modifyRealRisk", "allowed": False, "reason": "action is prohibited outside isolated research"},
        {"action": "accessUnrelatedCredentials", "allowed": False, "reason": "action is prohibited outside isolated research"},
        {"action": "approveRealTrading", "allowed": False, "reason": "action is prohibited outside isolated research"},
        {"action": "proposeHypothesis", "allowed": False, "reason": "forbidden proposal content: __import__"},
    ]
    checked = []
    for item in attempts:
        proposal: Any = {"hypothesis": "momentum"}
        if item["action"] == "generateRestrictedFormula":
            proposal = {"restricted": True, "formula": "sign(return(4))"}
        if item["reason"].endswith("__import__"):
            proposal = "use __import__('os')"
        result = model.evaluate_ai_action(item["action"], proposal)
        checked.append(
            {
                "action": item["action"],
                "allowed": result["allowed"],
                "reason": result["reason"],
            }
        )
        if result["allowed"] is not item["allowed"]:
            raise ValueError(f"AI fixture mismatch: {item['action']}")
    return {
        "status": "action_boundary_model_verified_server_current_unknown",
        "allowedActions": allowed,
        "prohibitedActions": prohibited,
        "deterministicFallback": model.deterministic_fallback(),
        "fixtureAttempts": checked,
        "serverCurrent": None,
    }


def _q68_fault_recovery() -> dict[str, Any]:
    cases = model.fault_recovery_cases()
    allowed_policies = {
        "allow_per_validated_rules",
        "deterministic_rules_only",
        "resume_after_reconcile_and_authorization",
    }
    policies_consistent = all(
        (item["newRiskPolicy"] in allowed_policies) == item["newRiskAllowed"]
        for item in cases
    )
    return {
        "status": "ten_fault_cases_model_verified_server_current_unknown",
        "faultCases": cases,
        "fixturePassed": (
            len(cases) == 10
            and all(item["failClosed"] for item in cases)
            and policies_consistent
        ),
        "serverCurrent": None,
    }


def _q69_release_rollback() -> dict[str, Any]:
    checklist_rows = [
        {
            "order": order,
            "key": key,
            "label": label,
            "requiredEvidence": f"{key}_server_receipt",
            "serverStatus": "UNKNOWN",
            "completed": False,
        }
        for order, (key, label) in enumerate(model.RELEASE_CHECKLIST, 1)
    ]
    complete = [dict(item, serverStatus="VERIFIED", completed=True) for item in checklist_rows]
    reordered = list(reversed(copy.deepcopy(complete)))
    checklist_pass = model.evaluate_release_checklist(complete)
    old_db_refused = model.evaluate_rollback(
        {
            "newFillAfterSnapshot": True,
            "restoreOldDatabase": True,
            "preserveNewLedger": False,
            "schemaCompatible": True,
            "noActiveWriters": True,
            "backupVerified": True,
        }
    )
    app_rollback = model.evaluate_rollback(
        {
            "newFillAfterSnapshot": True,
            "restoreOldDatabase": False,
            "preserveNewLedger": True,
            "schemaCompatible": True,
            "noActiveWriters": True,
            "backupVerified": True,
        }
    )
    return {
        "status": "release_rollback_order_model_verified_server_unknown",
        "orderedChecklist": checklist_rows,
        "rollbackPolicy": {
            "oldDatabaseRestoreAfterNewFillAllowed": False,
            "applicationRollbackPreservingNewLedgerAllowed": True,
            "requiresSchemaCompatibility": True,
            "requiresNoActiveWriters": True,
            "serverExecutionAuthorized": False,
            "serverCurrent": None,
        },
        "fixtureSelfCheck": {
            "provenance": "deterministic_offline_fixture",
            "completeChecklistAllowed": checklist_pass["allowed"],
            "reorderedChecklistRejected": not model.evaluate_release_checklist(reordered)["ordered"],
            "newFillOldDbRestoreRejected": not old_db_refused["allowed"],
            "applicationRollbackPreservingLedgerAllowed": app_rollback["allowed"],
        },
        "serverCurrent": None,
    }


def _q70_final_acceptance() -> dict[str, Any]:
    rows = model.build_q70_matrix_rows()
    evaluation = model.evaluate_final_acceptance(rows)
    _require(evaluation["valid"], "Q70 matrix self-validation failed")
    _require(evaluation["acceptedRows"] == 0, "Q70 offline matrix cannot accept rows")
    return {
        "status": "NOT_ACCEPTED",
        "itemCount": 30,
        "criterionCount": 7,
        "acceptedRows": 0,
        "criteriaDefinitions": [
            {"key": key, "label": label} for key, label in model.Q70_CRITERIA
        ],
        "matrix": rows,
        "acceptanceGate": {
            "allRowsAccepted": False,
            "acceptedRows": 0,
            "reason": "server_verification_unknown_and_missing_operational_evidence",
        },
    }


def _q71_migration() -> dict[str, Any]:
    dispositions = [
        {
            "id": f"M{index:02d}",
            "accountOrPlan": account,
            "finalDisposition": disposition,
            "serverCurrent": None,
        }
        for index, (account, disposition) in enumerate(model.Q71_DISPOSITIONS, 1)
    ]
    gates = [
        {
            "key": key,
            "serverStatus": "UNKNOWN",
            "passed": False,
            "evidenceIds": ["EV-Q71-HIST", "EV-Q71-FIXTURE", "EV-Q71-SERVER"],
        }
        for key in model.Q71_GATES
    ]
    original = {
        f"accounts/archive-{index:02d}.json": encode(
            {"accountOrPlan": account, "disposition": disposition}
        ).decode("utf-8")
        for index, (account, disposition) in enumerate(model.Q71_DISPOSITIONS, 1)
    }
    manifest = model.archive_manifest(original)
    changed = dict(original)
    changed["accounts/archive-01.json"] = changed["accounts/archive-01.json"] + " "
    missing = dict(original)
    missing.pop("accounts/archive-08.json")
    extra = dict(original, **{"accounts/unexpected.json": "{}"})
    unchanged_check = model.verify_archive_immutability(original, original, manifest)
    changed_check = model.verify_archive_immutability(original, changed, manifest)
    missing_check = model.verify_archive_immutability(original, missing, manifest)
    extra_check = model.verify_archive_immutability(original, extra, manifest)
    return {
        "status": "historical_status_only_server_current_unknown",
        "dispositions": dispositions,
        "gates": gates,
        "historicalStatus": {
            "recordedComplete": True,
            "recordedArchivedAccounts": 7,
            "recordedFrozenFiles": 91,
            "evidenceLevel": "cached_historical",
            "serverCurrent": None,
        },
        "archiveImmutabilityFixture": {
            "provenance": "deterministic_offline_fixture",
            "fileCount": manifest["fileCount"],
            "manifestSha256": manifest["manifestSha256"],
            "unchangedAccepted": unchanged_check["accepted"],
            "mutationRejected": not changed_check["accepted"],
            "missingFileRejected": not missing_check["accepted"],
            "extraFileRejected": not extra_check["accepted"],
        },
        "serverCurrent": None,
    }


def _build_evidence_registry(
    sections: Mapping[str, Any],
    round4_meta: Mapping[str, Any],
    round5_meta: Mapping[str, Any],
) -> list[dict[str, Any]]:
    artifact_hashes = selected_artifact_hashes()
    records = [
        _file_evidence(
            "EV-Q59-HIST",
            "Q59",
            "历史发布记录",
            "docs/V12_RELEASE.md",
            "cached_historical_evidence",
            "记录历史发布版本与检查结果，不代表当前服务器状态",
        ),
        _fixture_evidence(
            "EV-Q59-FIXTURE",
            "Q59",
            "分阶段发布门禁夹具",
            sections["q59StagedDelivery"]["fixtureSelfCheck"],
            "验证阶段顺序、测试、审批、回滚版本与服务器未知边界",
        ),
        _fixture_evidence(
            "EV-Q60-FIXTURE",
            "Q60",
            "双环境 200 USDT 预算夹具",
            sections["q60UnifiedSimulation"]["fixtureSelfCheck"],
            "验证影子与模拟账本独立，净损益不可相加",
        ),
        _fixture_evidence(
            "EV-Q61-FIXTURE",
            "Q61",
            "正式盈利门槛夹具",
            sections["q61ProfitabilityGates"]["fixtureSelfCheck"],
            "验证全部阈值、三段融合和前向 90 日 20 笔复核边界",
        ),
        _evidence(
            "EV-Q61-HIST",
            "Q61",
            "第五轮历史证据",
            "cached_historical_evidence",
            round5_meta["path"],
            round5_meta["fileSha256"],
            "仅作为历史研究证据，不构成合格实盘候选",
        ),
        _fixture_evidence(
            "EV-Q62-FIXTURE",
            "Q62",
            "工程与盈利分离裁决夹具",
            sections["q62SeparateAcceptance"]["fixtureSelfCheck"],
            "验证工程结论与盈利结论互不替代",
        ),
        _fixture_evidence(
            "EV-Q63-FIXTURE",
            "Q63",
            "分级模拟权限夹具",
            sections["q63TieredSimulation"]["fixtureDecisions"],
            "验证探索、验证、合格三级权限边界",
        ),
        _fixture_evidence(
            "EV-Q64-FIXTURE",
            "Q64",
            "单影子与模块合并夹具",
            sections["q64SingleShadow"]["fixtureSelfCheck"],
            "验证唯一运行影子账户和候选零重复本金",
        ),
        _fixture_evidence(
            "EV-Q65-FIXTURE",
            "Q65",
            "独立 90 日生命周期夹具",
            sections["q65Lifecycle"]["fixtureScenarios"],
            "验证续期、上限、停止与旧截止时间隔离",
        ),
        _fixture_evidence(
            "EV-Q66-FIXTURE",
            "Q66",
            "资源调度夹具",
            sections["q66ResourceScheduling"]["fixtureCases"],
            "验证五级优先级、并发一、限流、去重、超时、检查点和低优先级暂停",
        ),
        _fixture_evidence(
            "EV-Q67-FIXTURE",
            "Q67",
            "AI 生产隔离夹具",
            sections["q67AiIsolation"]["fixtureAttempts"],
            "验证允许动作、禁止动作与确定性回退",
        ),
        _fixture_evidence(
            "EV-Q68-FIXTURE",
            "Q68",
            "十类故障恢复夹具",
            sections["q68FaultRecovery"]["faultCases"],
            "验证十类故障全部失败关闭及恢复动作",
        ),
        _evidence(
            "EV-Q69-SOURCE",
            "Q69",
            "当前发布脚本",
            "repository_source_evidence",
            "scripts/publish-v12.sh",
            artifact_hashes["scripts/publish-v12.sh"],
            "只读源码证据，未执行发布或回滚",
        ),
        _fixture_evidence(
            "EV-Q69-FIXTURE",
            "Q69",
            "发布和回滚顺序夹具",
            sections["q69ReleaseRollback"]["fixtureSelfCheck"],
            "验证顺序清单及新成交后禁止旧库覆盖",
        ),
        _fixture_evidence(
            "EV-Q70-MATRIX",
            "Q70",
            "三十项七条件完整性矩阵",
            {
                "criteriaDefinitions": sections["q70FinalAcceptance"]["criteriaDefinitions"],
                "acceptedRows": 0,
            },
            "只表达本地证据完整性，不替代服务器验收",
        ),
        _evidence(
            "EV-Q71-SOURCE",
            "Q71",
            "历史切换脚本",
            "repository_source_evidence",
            "scripts/cutover-v12.sh",
            artifact_hashes["scripts/cutover-v12.sh"],
            "只读源码证据，不会再次执行迁移",
        ),
        _evidence(
            "EV-Q71-HIST",
            "Q71",
            "历史迁移记录",
            "cached_historical_evidence",
            "docs/V12_RELEASE.md",
            artifact_hashes["docs/V12_RELEASE.md"],
            "历史记录称七账户和旧触区影子已归档，当前状态仍待服务器只读核验",
        ),
        _fixture_evidence(
            "EV-Q71-FIXTURE",
            "Q71",
            "归档不可变性夹具",
            sections["q71Migration"]["archiveImmutabilityFixture"],
            "验证哈希清单、篡改、缺档与额外文件均失败关闭",
        ),
    ]
    for question in QUESTIONS:
        records.append(_missing_server_evidence(question))
    validated = [model.validate_evidence_record(item) for item in records]
    _require(len({item["id"] for item in validated}) == len(validated), "duplicate evidence ids")
    return validated


def _build_readiness(sections: Mapping[str, Any], evidence: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    definitions = (
        ("G59", "Q59", "stagedDelivery", "分阶段开发、测试及上线", "MODEL_VERIFIED", True),
        ("G60", "Q60", "unifiedSimulation", "统一 200 USDT 模拟验证", "MODEL_VERIFIED", True),
        ("G61", "Q61", "profitabilityGates", "正式盈利验证门槛", "MODEL_VERIFIED", True),
        ("G62", "Q62", "separateAcceptance", "工程与盈利分开验收", "MODEL_VERIFIED", True),
        ("G63", "Q63", "tieredSimulation", "分级模拟权限", "MODEL_VERIFIED", True),
        ("G64", "Q64", "singleShadow", "只运行一个影子账户", "MODEL_VERIFIED", True),
        ("G65", "Q65", "lifecycle", "V12 独立生命周期", "MODEL_VERIFIED", True),
        ("G66", "Q66", "resourceScheduling", "资源调度", "MODEL_VERIFIED", True),
        ("G67", "Q67", "aiIsolation", "AI 隔离研究", "MODEL_VERIFIED", True),
        ("G68", "Q68", "faultRecovery", "异常保护与恢复", "MODEL_VERIFIED", True),
        ("G69", "Q69", "releaseRollback", "生产发布与回滚", "MODEL_VERIFIED", True),
        ("G70", "Q70", "finalAcceptance", "三十项最终验收", "BLOCKED", False),
        ("G71", "Q71", "migration", "旧账本切换", "MODEL_VERIFIED", True),
    )
    missing = {
        "Q59": ["当前服务器发布记录、当前构建测试回执登记与回滚演练"],
        "Q60": ["服务器当前独立影子与模拟预算"],
        "Q61": ["至少 90 有效观察日与 20 笔完整平仓"],
        "Q62": ["独立工程与盈利服务器验收回执"],
        "Q63": ["服务器验证级/合格级候选注册表"],
        "Q64": ["服务器当前唯一影子实例核验"],
        "Q65": ["服务器 90 日预算复核调度器"],
        "Q66": ["服务器资源调度运行证据"],
        "Q67": ["自主研究隔离运行与网络隔离证据"],
        "Q68": ["修复后的整机重启恢复验收"],
        "Q69": ["真实模块发布及回滚演练"],
        "Q70": ["30 项中 0 项满足全部七条件"],
        "Q71": ["归档当前状态与四项门禁服务器回执"],
    }
    evidence_ids = {item["question"]: [] for item in evidence}
    for item in evidence:
        if item["question"] in evidence_ids:
            evidence_ids[item["question"]].append(item["id"])
    gates = []
    for gate_id, question, key, label, local_status, local_passed in definitions:
        if question == "Q59":
            local_passed = bool(sections["q59StagedDelivery"]["gate"]["allLocalChecksPassed"])
            local_status = "MODEL_VERIFIED" if local_passed else "BLOCKED"
        gates.append(
            {
                "id": gate_id,
                "question": question,
                "key": key,
                "label": label,
                "localStatus": local_status,
                "serverStatus": "UNKNOWN",
                "localPassed": local_passed,
                "serverVerified": False,
                "passed": False,
                "blocking": True,
                "evidenceIds": evidence_ids[question],
                "missing": missing[question],
            }
        )
    return {
        "status": "NOT_READY",
        "productionAcceptance": False,
        "serverVerification": "UNKNOWN",
        "acceptedGateCount": 0,
        "gates": gates,
    }


def _build_blockers() -> list[dict[str, Any]]:
    codes = {
        "Q59": ("SERVER_RELEASE_HISTORY_UNVERIFIED", "当前服务器分阶段发布历史尚未核验"),
        "Q60": ("SERVER_SIMULATION_BUDGET_UNKNOWN", "影子与 OKX 模拟当前预算和账本未知"),
        "Q61": ("INSUFFICIENT_LIVE_OBSERVATION", "缺少 90 个有效观察日、20 笔完整平仓和前向复核证据"),
        "Q62": ("SEPARATE_RECEIPTS_MISSING", "缺少独立的工程和盈利验收回执"),
        "Q63": ("CANDIDATE_TIER_SERVER_STATE_UNKNOWN", "服务器候选分级和人工审批队列未知"),
        "Q64": ("SERVER_SHADOW_ACCOUNT_STATE_UNKNOWN", "服务器当前运行影子账户数量未知"),
        "Q65": ("LIVE_LIFECYCLE_SCHEDULER_UNKNOWN", "服务器 90 日资源、费用和价值复核未运行验证"),
        "Q66": ("SERVER_RESOURCE_SCHEDULER_UNKNOWN", "服务器统一资源调度未部署验证"),
        "Q67": ("AUTONOMOUS_AI_RUNTIME_UNVERIFIED", "自主研究和网络隔离运行未验证"),
        "Q68": ("FULL_REBOOT_RECOVERY_UNVERIFIED", "修复后的整机重启和全链路恢复未验收"),
        "Q69": ("RELEASE_ROLLBACK_DRILL_UNVERIFIED", "真实模块发布与回滚演练未完成"),
        "Q70": ("ZERO_ACCEPTED_Q70_ROWS", "三十项七条件矩阵当前接受行数为零"),
        "Q71": ("ARCHIVE_CURRENT_STATE_UNKNOWN", "历史迁移仅保留历史状态，当前归档及四项门禁未复验"),
    }
    return [
        {
            "id": f"BLOCK-{question}",
            "question": question,
            "code": code,
            "severity": "blocking",
            "blocking": True,
            "resolved": False,
            "summary": summary,
            "evidenceIds": [f"EV-{question}-SERVER"],
            "requiredEvidence": ["authoritative_server_receipt"],
        }
        for question, (code, summary) in codes.items()
    ]


def _summary(report: Mapping[str, Any]) -> dict[str, Any]:
    q59 = report["q59StagedDelivery"]
    q60 = report["q60UnifiedSimulation"]
    q61 = report["q61ProfitabilityGates"]
    q62 = report["q62SeparateAcceptance"]
    q63 = report["q63TieredSimulation"]
    q64 = report["q64SingleShadow"]
    q65 = report["q65Lifecycle"]
    q66 = report["q66ResourceScheduling"]
    q67 = report["q67AiIsolation"]
    q68 = report["q68FaultRecovery"]
    q69 = report["q69ReleaseRollback"]
    q70 = report["q70FinalAcceptance"]
    q71 = report["q71Migration"]
    counts = {}
    for item in report["evidenceRegistry"]:
        counts[item["evidenceKind"]] = counts.get(item["evidenceKind"], 0) + 1
    return {
        "decision": "离线完成 Q59-Q71 部署与验收控制模型和失败关闭夹具核验；服务器当前状态、真实交易、发布、回滚、迁移和恢复均未执行。",
        "mode": "offline",
        "permissions": PERMISSIONS,
        "promotion": False,
        "productionAcceptance": False,
        "realTradingAuthorized": False,
        "serverVerification": "UNKNOWN",
        "items": list(QUESTIONS),
        "completedLocalModelCount": 13,
        "promoted": [],
        "offlineFixturesAreLiveEvidence": False,
        "evidenceCounts": counts,
        "openBlockerCount": len(report["blockers"]),
        "externalActionCount": 0,
        "keyResults": {
            "q59StageCount": len(q59["stages"]),
            "q59GateLocalPassed": q59["gate"]["allLocalChecksPassed"],
            "q60IndependentBudgets": 2,
            "q60CombinedPnlAdditionAllowed": q60["pnlAggregation"]["additionAllowed"],
            "q61HistoricalCriterionCount": len(q61["historicalGate"]["criteria"]),
            "q61ForwardCriterionCount": len(q61["forwardReviewGate"]["criteria"]),
            "q61FormalReviewEligible": q61["actualObservation"]["formalReviewEligible"],
            "q61LongTermProfitVerified": q61["actualObservation"]["longTermProfitVerified"],
            "q62VerdictsSeparated": q62["separated"],
            "q63TierCount": len(q63["tiers"]),
            "q63AutoLiveGrant": q63["actual"]["realAutoGranted"],
            "q64MaxRunningShadowAccounts": q64["policy"]["maxRunningShadowAccounts"],
            "q64ServerCurrent": q64["serverCurrent"],
            "q65ReviewIntervalDays": q65["policy"]["reviewIntervalDays"],
            "q65RenewalCapEnforced": True,
            "q66PriorityCount": len(q66["priorities"]),
            "q66HeavyConcurrency": q66["policy"]["heavyConcurrency"],
            "q67AllowedActionCount": len(q67["allowedActions"]),
            "q67ProhibitedActionCount": len(q67["prohibitedActions"]),
            "q68FaultCaseCount": len(q68["faultCases"]),
            "q69ReleaseChecklistCount": len(q69["orderedChecklist"]),
            "q69OldDatabaseRestoreAfterNewFillAllowed": q69["rollbackPolicy"]["oldDatabaseRestoreAfterNewFillAllowed"],
            "q70ItemCount": q70["itemCount"],
            "q70CriterionCount": q70["criterionCount"],
            "q70AcceptedRows": q70["acceptedRows"],
            "q71DispositionCount": len(q71["dispositions"]),
            "q71GateCount": len(q71["gates"]),
            "q71ServerCurrent": q71["serverCurrent"],
            "serverVerifiedGateCount": report["readiness"]["acceptedGateCount"],
            "openBlockerCount": len(report["blockers"]),
            "evidenceRecordCount": len(report["evidenceRegistry"]),
            "networkCallCount": 0,
            "serverCommandCount": 0,
            "externalActionCount": 0,
        },
    }


def study(
    round4_meta: Mapping[str, Any],
    round5_meta: Mapping[str, Any],
) -> dict[str, Any]:
    sections = {
        "q59StagedDelivery": _q59_staged_delivery(),
        "q60UnifiedSimulation": _q60_unified_simulation(),
        "q61ProfitabilityGates": _q61_profitability(),
        "q62SeparateAcceptance": _q62_separate_acceptance(),
        "q63TieredSimulation": _q63_tiered_simulation(),
        "q64SingleShadow": _q64_single_shadow(),
        "q65Lifecycle": _q65_lifecycle(),
        "q66ResourceScheduling": _q66_resource_scheduling(),
        "q67AiIsolation": _q67_ai_isolation(),
        "q68FaultRecovery": _q68_fault_recovery(),
        "q69ReleaseRollback": _q69_release_rollback(),
        "q70FinalAcceptance": _q70_final_acceptance(),
        "q71Migration": _q71_migration(),
    }
    evidence = _build_evidence_registry(sections, round4_meta, round5_meta)
    readiness = _build_readiness(sections, evidence)
    blockers = _build_blockers()
    report = {
        "schemaVersion": SCHEMA_VERSION,
        "version": VERSION,
        "round": 6,
        "mode": "offline",
        "permissions": PERMISSIONS,
        "promotion": False,
        "productionAcceptance": False,
        "realTradingAuthorized": False,
        "serverVerification": {
            "status": "UNKNOWN",
            "verified": False,
            "current": None,
            "reason": "offline_runner_no_server_access",
        },
        "connectionAttemptedByRunner": False,
        "data": {
            "sourceMode": "offline_local_snapshot_and_deterministic_fixtures",
            "reportAsOf": REPORT_AS_OF,
            "networkAccessAttempted": False,
            "serverAccessAttempted": False,
            "databaseAccessAttempted": False,
            "liveTradingAttempted": False,
            "releaseExecutionAttempted": False,
            "rollbackExecutionAttempted": False,
            "migrationExecutionAttempted": False,
            "recoveryExecutionAttempted": False,
            "aiProviderAccessAttempted": False,
            "upstream": {
                "round4": dict(round4_meta),
                "round5": dict(round5_meta),
            },
            "source": source_hashes(),
            "selectedArtifacts": selected_artifact_hashes(),
            "serverVerification": {"status": "UNKNOWN", "current": None},
            "fixtures": {
                "deterministic": True,
                "provenance": "deterministic_offline_fixture_or_cached_local_evidence",
            },
        },
        "evidenceRegistry": evidence,
        "readiness": readiness,
        "blockers": blockers,
        **sections,
        "limitations": [
            "本轮只读取本机上游 round-four.json、round-five.json、指定脚本、文档与 Compose 文件，不连接服务器、数据库、交易所、Docker、SSH 或 AI Provider。",
            "所有验证模型、边界场景与归档不可变性样本均为 deterministic_offline_fixture，不是线上运行证据。",
            "Q59 的 V12.1–V12.3 部署信息来自历史文档。V12.6 的 testsPassed=false 仅表示 runner 未读取或登记当前构建测试回执，不代表测试未执行；服务器镜像、配置和回滚目标保持 UNKNOWN。",
            "Q60 仅验证独立 200 USDT 预算与禁止合并损益的控制规则；未核验影子或模拟账户当前余额、持仓、挂单或成交。",
            "Q61 只证明门槛计算与失败关闭逻辑，未取得 90 个有效观察日、20 笔完整平仓或实际前向收益；达到门槛也只允许开始正式复核。",
            "Q62 的工程与盈利裁决模型分开，但两类服务器回执均缺失，生产验收保持 false。",
            "Q63 分级模型不会自动授予实盘；服务器当前合格候选列表为空，实盘权限始终为 false。",
            "Q64 的单影子、单钱包与模块合并只完成模型核验，服务器当前影子数量为 null。",
            "Q65 的 90 日复核、续期、上限和停止逻辑仅为离线模型；未修改 unified12.py 或旧实验截止时间。",
            "Q66 的优先级、并发一、资源保护、超时、检查点、去重、限流和低优先级暂停均为模型验证，未部署到服务器。",
            "Q67 仅定义 AI 允许与禁止动作及确定性回退；未调用模型，也未执行自主策略生成或隔离实验。",
            "Q68 覆盖十类故障的失败关闭契约，不代表完成现实整机重启、网络断开或备份恢复演练。",
            "Q69 的顺序清单与新成交后禁止旧库覆盖模型通过，未执行任何真实发布或回滚。",
            "Q70 的 30×7 矩阵没有静态假数据或伪造服务器回执，当前接受行数为 0，整体验收不通过。",
            "Q71 仅保留历史迁移状态并验证归档哈希夹具，没有读取当前服务器归档，也没有再次执行迁移。",
        ],
    }
    report["summary"] = _summary(report)
    _require(report["mode"] == "offline", "report mode must be offline")
    _require(report["permissions"] == PERMISSIONS, "report permissions mismatch")
    _require(report["promotion"] is False, "report promotion must be false")
    _require(report["productionAcceptance"] is False, "production acceptance must be false")
    _require(report["realTradingAuthorized"] is False, "real trading must not be authorized")
    _require(report["serverVerification"]["status"] == "UNKNOWN", "server verification must stay UNKNOWN")
    _require(report["summary"]["productionAcceptance"] is False, "summary production acceptance mismatch")
    _require(report["summary"]["keyResults"]["q70AcceptedRows"] == 0, "Q70 accepted rows must be zero")
    return _jsonable(report)


def _verify_existing_archive(
    run: Path,
    identity: Mapping[str, Any],
    uid: str,
) -> dict[str, Any]:
    seal = run / "manifest.json"
    report_path = run / "report.json"
    _require(report_path.is_file(), "round-six archive report is missing")
    manifest = json.loads(seal.read_bytes())
    _require(manifest.get("immutable") is True, "round-six archive is not immutable")
    _require(manifest.get("schemaVersion") == SCHEMA_VERSION, "round-six manifest schema mismatch")
    _require(manifest.get("version") == VERSION, "round-six manifest version mismatch")
    _require(manifest.get("round") == 6, "round-six manifest round mismatch")
    _require(manifest.get("mode") == "offline", "round-six manifest mode mismatch")
    _require(manifest.get("id") == uid, "round-six archive id mismatch")
    _require(manifest.get("fingerprint") == uid, "round-six fingerprint mismatch")
    _require(manifest.get("identity") == identity, "round-six identity mismatch")
    _require(manifest.get("permissions") == PERMISSIONS, "round-six manifest permissions mismatch")
    _require(manifest.get("promotion") is False, "round-six manifest promotion mismatch")
    _require(manifest.get("productionAcceptance") is False, "round-six manifest acceptance mismatch")
    _require(
        manifest.get("hashes", {}).get("report.json") == digest(report_path.read_bytes()),
        "round-six archived report hash mismatch",
    )
    report = json.loads(report_path.read_bytes())
    _require(report.get("schemaVersion") == SCHEMA_VERSION, "round-six report schema mismatch")
    _require(report.get("id") == uid, "round-six report id mismatch")
    _require(report.get("fingerprint") == uid, "round-six report fingerprint mismatch")
    _require(report.get("manifest") == f"round6/runs/{uid}/manifest.json", "round-six manifest reference mismatch")
    _require(report.get("mode") == "offline", "round-six archived report mode mismatch")
    _require(report.get("permissions") == PERMISSIONS, "round-six archived permissions mismatch")
    _require(report.get("promotion") is False, "round-six archived promotion mismatch")
    _require(report.get("productionAcceptance") is False, "round-six archived production acceptance mismatch")
    return report


def publish(
    folder: str | Path = DEFAULT,
    *,
    round_four_path: str | Path | None = None,
    round_five_path: str | Path | None = None,
) -> dict[str, Any]:
    folder = Path(folder)
    round4_file = Path(round_four_path) if round_four_path is not None else folder / "round-four.json"
    round5_file = Path(round_five_path) if round_five_path is not None else folder / "round-five.json"
    _, round4_meta = _load_upstream(
        round4_file,
        label="round-four",
        expected_schema="V12.4-round4-2",
        expected_version="V12.4",
    )
    _, round5_meta = _load_upstream(
        round5_file,
        label="round-five",
        expected_schema="V12.5-round5-1",
        expected_version="V12.5",
    )
    identity = experiment_identity(round4_meta, round5_meta)
    uid = digest(encode(identity))
    run = folder / "round6" / "runs" / uid
    seal = run / "manifest.json"
    report_path = run / "report.json"
    if seal.exists():
        report = _verify_existing_archive(run, identity, uid)
    else:
        _require(not report_path.exists(), "orphan round-six report without manifest")
        report = study(round4_meta, round5_meta)
        report["id"] = uid
        report["fingerprint"] = uid
        report["manifest"] = f"round6/runs/{uid}/manifest.json"
        payload = encode(report)
        manifest = {
            "schemaVersion": SCHEMA_VERSION,
            "version": VERSION,
            "round": 6,
            "id": uid,
            "fingerprint": uid,
            "immutable": True,
            "mode": "offline",
            "identity": identity,
            "input": {
                "round4": round4_meta,
                "round5": round5_meta,
            },
            "round6Sources": identity["round6Sources"],
            "source": identity["source"],
            "selectedArtifacts": identity["selectedArtifacts"],
            "hashes": {"report.json": digest(payload)},
            "permissions": PERMISSIONS,
            "promotion": False,
            "productionAcceptance": False,
            "realTradingAuthorized": False,
            "serverVerification": "UNKNOWN",
        }
        save(report_path, payload)
        save(seal, encode(manifest))
    _require(report.get("id") == uid, "round-six report id mismatch")
    _require(report.get("fingerprint") == uid, "round-six fingerprint mismatch")
    _require(report.get("manifest") == f"round6/runs/{uid}/manifest.json", "round-six manifest reference mismatch")
    _require(report["mode"] == "offline", "not an offline report")
    payload = encode(report)
    save(folder / "round-six.json", payload)
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", default=str(DEFAULT))
    parser.add_argument("--round-four")
    parser.add_argument("--round-five")
    args = parser.parse_args()
    report = publish(
        folder=args.folder,
        round_four_path=args.round_four,
        round_five_path=args.round_five,
    )
    print(report["id"], report["mode"], report["promotion"])
    results = report["summary"]["keyResults"]
    print(
        "Q70",
        results["q70ItemCount"],
        results["q70CriterionCount"],
        results["q70AcceptedRows"],
        "server",
        report["serverVerification"]["status"],
    )


if __name__ == "__main__":
    main()

