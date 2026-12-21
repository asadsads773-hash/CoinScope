"""Offline V12.7 Q71 migration-decision runner and immutable evidence publisher."""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
from pathlib import Path
from typing import Any

try:
    from round1_12 import digest, encode, save
    import round7_model12 as model
except ImportError:
    from .round1_12 import digest, encode, save
    from . import round7_model12 as model

SCHEMA_VERSION = model.SCHEMA_VERSION
VERSION = model.VERSION
ROUND = model.ROUND
AS_OF_MS = 1_797_465_600_000
FIXTURE_TRUSTED_SIGNERS = {"local-fixture-auditor": "coinscope-v12.7-offline-fixture-key-not-production"}
FIXTURE_TRUSTED_ROOT_SIGNERS = {"local-fixture-archive-root": "coinscope-v12.7-offline-root-key-not-production"}
ROOT = Path(__file__).resolve().parents[1]
DEFAULT_FOLDER = ROOT / "output" / "v12-local"
PERMISSIONS = {
    "server": False, "network": False, "database": False,
    "migrationExecution": False, "archiveMutation": False,
    "orders": False, "live": False, "aiOverride": False,
    "releaseExecution": False, "rollbackExecution": False,
    "recoveryExecution": False,
}
ROUND7_SOURCES = ("round7_12.py", "round7_model12.py")
STABLE_ARTIFACTS = (
    "scripts/cutover-v12.sh",
    "scripts/guard-archives-v12.sh",
    "scripts/boot-v12.sh",
    "scripts/publish-v12.sh",
    "scripts/verify-v12.py",
    "compose.v12.yaml",
)


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def _file_hash(path: Path) -> str:
    return digest(path.read_bytes())


def _read(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"))


def _upstream(folder: Path) -> dict[str, Any]:
    path = folder / "round-six.json"
    report = _read(path)
    _require(report.get("schemaVersion") == "V12.6-round6-1", "unexpected upstream round6 schema")
    _require(report.get("mode") == "offline", "upstream not offline")
    manifest_rel = report.get("manifest")
    _require(isinstance(manifest_rel, str), "upstream manifest path missing")
    manifest_path = folder / manifest_rel
    manifest = _read(manifest_path)
    raw = path.read_bytes()
    report_sha = digest(raw)
    _require(manifest.get("hashes", {}).get("report.json") == report_sha, "upstream report hash mismatch")
    _require(manifest.get("id") == report.get("id") == report.get("fingerprint") == manifest.get("fingerprint"),
             "upstream identity mismatch")
    _require(manifest.get("identity", {}).get("schemaVersion") == report["schemaVersion"], "upstream identity schema mismatch")
    return {
        "path": "output/v12-local/round-six.json",
        "id": report["id"],
        "fingerprint": report["fingerprint"],
        "schemaVersion": report["schemaVersion"],
        "version": report["version"],
        "fileSha256": report_sha,
        "manifest": manifest_rel,
        "manifestSha256": _file_hash(manifest_path),
        "productionAcceptance": report.get("productionAcceptance"),
        "serverVerification": report.get("serverVerification"),
    }


def source_hashes() -> dict[str, str]:
    return {name: _file_hash(Path(__file__).with_name(name)) for name in ROUND7_SOURCES}


def artifact_hashes() -> dict[str, str]:
    result = {}
    for relative in STABLE_ARTIFACTS:
        path = ROOT / relative
        _require(path.is_file(), "missing stable artifact:" + relative)
        result[relative] = _file_hash(path)
    return result


def experiment_identity(upstream: dict[str, Any]) -> dict[str, Any]:
    return {
        "schemaVersion": SCHEMA_VERSION, "version": VERSION, "round": ROUND,
        "mode": "offline", "permissions": PERMISSIONS, "asOfMs": AS_OF_MS,
        "upstream": {"round6": upstream}, "source": source_hashes(),
        "stableArtifacts": artifact_hashes(),
    }


def _scenario(key: str, label: str, expected: Any, actual: Any, blockers: list[str]) -> dict[str, Any]:
    return {"key": key, "label": label, "expected": expected, "actual": actual,
            "passed": actual == expected, "blockers": blockers}


def _scenarios(c: dict[str, Any]) -> list[dict[str, Any]]:
    as_of = c["asOfMs"]
    ledger = c["expectedLedgerFingerprint"]
    plan = model.plan_migration(c, as_of_ms=as_of, trusted_signers=FIXTURE_TRUSTED_SIGNERS, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    dry = model.execute_sequence(c, {}, as_of_ms=as_of,
                                  trusted_signers=FIXTURE_TRUSTED_SIGNERS, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS, dry_run=True)
    completion = model.validate_completion_evidence(c, as_of_ms=as_of,
                                                        trusted_signers=FIXTURE_TRUSTED_SIGNERS,
                                                        trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    archive_digest = c["archiveResult"]["archiveDigest"]
    guard_current = {"expectedArchive": c["expectedArchive"],
                     "observedArchive": c["observedArchive"],
                     "runtime": c["runtimeAfter"], "guardWriteAttempted": False}
    guard = model.evaluate_readonly_guard(archive_digest, guard_current,
                                          expected_ledger=ledger, as_of_ms=as_of, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items = [
        _scenario("validMigrationPlan", "四项门禁和新影子均满足", True,
                  plan["allowMigrationWrites"], plan["blockers"]),
        _scenario("dryRunNoWrites", "规划阶段零执行、零写入", "PLANNED",
                  dry["status"], dry["blockers"]),
        _scenario("validArchive", "七个账户和旧 4H 归档完整不可变", True,
                  c["archiveResult"]["valid"], c["archiveResult"]["blockers"]),
        _scenario("validCompletionOrder", "八阶段顺序和完成回执完整", True,
                  completion["allValid"], completion["blockers"]),
        _scenario("readOnlyGuardHealthy", "切换后只读守卫持续健康", True,
                  guard["healthy"], guard["blockers"]),
    ]
    broken = copy.deepcopy(c); broken["gateReceipts"].pop()
    r = model.plan_migration(broken, as_of_ms=as_of, trusted_signers=FIXTURE_TRUSTED_SIGNERS, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("missingGateBlocksWrites", "缺任一门禁阻断全部写入", False,
                           r["allowMigrationWrites"], r["blockers"]))
    broken = copy.deepcopy(c); broken["gateReceipts"][0]["observedAt"] = as_of - 400_000
    body = {k:v for k,v in broken["gateReceipts"][0].items() if k != "bindingDigest"}
    broken["gateReceipts"][0]["bindingDigest"] = model.digest_value(body)
    r = model.plan_migration(broken, as_of_ms=as_of, trusted_signers=FIXTURE_TRUSTED_SIGNERS, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("staleGateBlocksWrites", "过期门禁阻断全部写入", False,
                           r["allowMigrationWrites"], r["blockers"]))
    broken = copy.deepcopy(c); broken["observedArchive"]["entries"].pop()
    a = model.validate_archive(broken["expectedArchive"], broken["observedArchive"],
                               expected_ledger=ledger, as_of_ms=as_of, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("missingArchiveIdentityBlocks", "归档缺少账户或快照被阻断", False,
                           a["valid"], a["blockers"]))
    broken = copy.deepcopy(c); broken["observedArchive"]["entries"][0]["sha256"] = "a" * 64
    a = model.validate_archive(broken["expectedArchive"], broken["observedArchive"],
                               expected_ledger=ledger, as_of_ms=as_of, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("tamperedArchiveBlocks", "归档哈希篡改被阻断", False,
                           a["valid"], a["blockers"]))
    broken = copy.deepcopy(c); broken["observedArchive"]["entries"].append(
        dict(copy.deepcopy(broken["observedArchive"]["entries"][0]), entryId="extra", relativePath="extra"))
    a = model.validate_archive(broken["expectedArchive"], broken["observedArchive"],
                               expected_ledger=ledger, as_of_ms=as_of, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("extraArchiveIdentityBlocks", "归档多出未知账户被阻断", False,
                           a["valid"], a["blockers"]))
    broken = copy.deepcopy(c); broken["observedArchive"]["monitorSnapshotDigest"] = "b" * 64
    a = model.validate_archive(broken["expectedArchive"], broken["observedArchive"],
                               expected_ledger=ledger, as_of_ms=as_of, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("monitorSnapshotDigestBlocks", "监控快照哈希不匹配被阻断", False,
                           a["valid"], a["blockers"]))
    broken = copy.deepcopy(c); broken["runtimeAfter"]["unifiedShadows"].append(
        copy.deepcopy(broken["runtimeAfter"]["unifiedShadows"][0]))
    r = model.validate_runtime_after(broken["runtimeAfter"], expected_ledger=ledger, as_of_ms=as_of)
    items.append(_scenario("twoUnifiedWritersBlock", "切换后双影子写入实例被阻断", False,
                           r["valid"], r["blockers"]))
    broken = copy.deepcopy(c); broken["runtimeAfter"]["legacyUnits"][0]["writeEnabled"] = True
    r = model.validate_runtime_after(broken["runtimeAfter"], expected_ledger=ledger, as_of_ms=as_of)
    items.append(_scenario("oldWriterStillActiveBlocks", "旧账户仍可写被阻断", False,
                           r["valid"], r["blockers"]))
    broken = copy.deepcopy(c); broken["runtimeAfter"]["archiveServices"][0]["readOnly"] = False
    r = model.validate_runtime_after(broken["runtimeAfter"], expected_ledger=ledger, as_of_ms=as_of)
    items.append(_scenario("observerNotReadonlyBlocks", "Observer 非归档只读被阻断", False,
                           r["valid"], r["blockers"]))
    broken = copy.deepcopy(c); broken["runtimeAfter"]["archiveServices"][1]["writeEnabled"] = True
    r = model.validate_runtime_after(broken["runtimeAfter"], expected_ledger=ledger, as_of_ms=as_of)
    items.append(_scenario("monitorNotReadonlyBlocks", "Monitor 非归档只读被阻断", False,
                           r["valid"], r["blockers"]))
    broken = copy.deepcopy(c); broken["dispositions"][0]["disposition"] = "research_benchmark"
    r = model.validate_dispositions(broken["dispositions"], expected_archive_digest=archive_digest,
                                    as_of_ms=as_of)
    items.append(_scenario("wrongDispositionBlocks", "错配八项旧账户处置被阻断", False,
                           r["valid"], r["blockers"]))
    candidate, validated = model.completion_candidate_digest(
        c, as_of_ms=as_of, trusted_signers=FIXTURE_TRUSTED_SIGNERS,
        trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    _require(candidate is not None and validated["allValid"], "fixture completion did not validate")
    completed = {"status": "completed", "migrationId": c["migrationId"],
                 "accountId": model.UNIFIED_ACCOUNT_ID, "candidateDigest": candidate,
                 "receiptDigest": c["completionReceipt"]["receiptDigest"],
                 "completionReceipt": c["completionReceipt"]}
    same = model.decide_existing_migration(completed, c, as_of_ms=as_of,
                                            trusted_signers=FIXTURE_TRUSTED_SIGNERS,
                                            trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("duplicateMigrationIdempotent", "相同完成回执重跑不重复写入", "ALREADY_COMPLETE",
                           same["decision"], same["blockers"]))
    replay_context = copy.deepcopy(c); replay_context["existingMigration"] = completed
    replay_calls: list[str] = []
    replay = model.execute_sequence(replay_context,
        {phase: lambda p: replay_calls.append(p) or True for phase in model.PHASE_ORDER},
        as_of_ms=as_of, trusted_signers=FIXTURE_TRUSTED_SIGNERS, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS, dry_run=False)
    _require(replay["status"] == "ALREADY_COMPLETE" and not replay_calls,
             "duplicate migration reached callback")
    conflict_existing = dict(completed, candidateDigest="f" * 64)
    conflict = model.decide_existing_migration(conflict_existing, c, as_of_ms=as_of,
                                                trusted_signers=FIXTURE_TRUSTED_SIGNERS,
                                                trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("conflictingMigrationBlocks", "同一迁移标识证据冲突转人工复核", "MANUAL_REVIEW",
                           conflict["decision"], conflict["blockers"]))
    partial = model.decide_existing_migration(dict(completed, status="partial"), c, as_of_ms=as_of,
                                               trusted_signers=FIXTURE_TRUSTED_SIGNERS,
                                               trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("partialMigrationBlocks", "部分迁移状态转人工复核", "MANUAL_REVIEW",
                           partial["decision"], partial["blockers"]))
    calls: list[str] = []
    handlers = {phase: (lambda p: calls.append(p) or True) for phase in model.PHASE_ORDER}
    handlers["freezeArchives"] = lambda p: calls.append(p) or False
    halted = model.execute_sequence(c, handlers, as_of_ms=as_of,
                                    trusted_signers=FIXTURE_TRUSTED_SIGNERS, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS, dry_run=False)
    items.append(_scenario("failureStopsBeforeLaterWrites", "中途失败后不调用后续阶段", "HALTED",
                           halted["status"], halted["blockers"]))
    broken = copy.deepcopy(c); broken["gateReceipts"].pop()
    calls.clear()
    blocked = model.execute_sequence(broken, {p: lambda phase: calls.append(phase) or True for p in model.PHASE_ORDER},
                                     as_of_ms=as_of, trusted_signers=FIXTURE_TRUSTED_SIGNERS, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS, dry_run=False)
    items.append(_scenario("blockedGateZeroCallbacks", "任一门禁失败时零写入回调", 0,
                           blocked["writeCount"], blocked["blockers"]))
    paths = [x["relativePath"] for x in c["expectedArchive"]["expectedEntries"]]
    items.append(_scenario("sevenAccountsDistinctPaths", "七个旧账户和旧计划归档路径唯一且独立",
                           True, len(set(paths)) == len(paths) and len(model.ARCHIVE_ACCOUNTS) == 7, []))
    broken = copy.deepcopy(c); broken["observedArchive"]["entries"][0]["history"].pop("orders")
    a = model.validate_archive(broken["expectedArchive"], broken["observedArchive"],
                               expected_ledger=ledger, as_of_ms=as_of,
                               trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("accountHistoryMissingBlocks", "旧账户历史缺少必填账本段被阻断", False,
                           a["valid"], a["blockers"]))
    broken = copy.deepcopy(c); broken["observedArchive"]["entries"][1]["relativePath"] = paths[0]
    a = model.validate_archive(broken["expectedArchive"], broken["observedArchive"],
                               expected_ledger=ledger, as_of_ms=as_of,
                               trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("duplicateArchivePathBlocks", "两个旧账户复用同一归档路径被阻断", False,
                           a["valid"], a["blockers"]))
    broken = copy.deepcopy(c); broken["expectedArchive"]["rootSignature"] = "a" * 64
    broken["observedArchive"]["rootSignature"] = "a" * 64
    a = model.validate_archive(broken["expectedArchive"], broken["observedArchive"],
                               expected_ledger=ledger, as_of_ms=as_of,
                               trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("forgedArchiveRootBlocks", "伪造归档预登记根签名被阻断", False,
                           a["valid"], a["blockers"]))
    broken = copy.deepcopy(c); broken["completionReceipt"]["executedActions"] += 1
    broken["completionReceipt"]["receiptDigest"] = model.digest_value(
        {k: v for k, v in broken["completionReceipt"].items() if k not in ("receiptDigest", "signature")})
    r = model.validate_completion_evidence(broken, as_of_ms=as_of,
                                           trusted_signers=FIXTURE_TRUSTED_SIGNERS,
                                           trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("forgedCompletionSignatureBlocks", "篡改完成动作数并自算摘要被阻断", False,
                           r["allValid"], r["blockers"]))
    broken = copy.deepcopy(c); broken.pop("stopWritersReceipt")
    r = model.validate_completion_evidence(broken, as_of_ms=as_of,
                                           trusted_signers=FIXTURE_TRUSTED_SIGNERS,
                                           trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    items.append(_scenario("missingPhaseContextBlocks", "删除停止旧写入者阶段证据被阻断", False,
                           r["allValid"], r["blockers"]))
    for item in items:
        _require(item["passed"], "fixture scenario failed:" + item["key"])
    return items


def study(upstream: dict[str, Any]) -> dict[str, Any]:
    fixture = model.build_fixture_context(AS_OF_MS, FIXTURE_TRUSTED_SIGNERS, FIXTURE_TRUSTED_ROOT_SIGNERS)
    scenarios = _scenarios(fixture)
    plan = model.plan_migration(fixture, as_of_ms=AS_OF_MS, trusted_signers=FIXTURE_TRUSTED_SIGNERS, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    completion = model.validate_completion_evidence(fixture, as_of_ms=AS_OF_MS,
                                                         trusted_signers=FIXTURE_TRUSTED_SIGNERS,
                                                         trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    guard_current = {"expectedArchive": fixture["expectedArchive"],
                     "observedArchive": fixture["observedArchive"],
                     "runtime": fixture["runtimeAfter"], "guardWriteAttempted": False}
    guard = model.evaluate_readonly_guard(fixture["archiveResult"]["archiveDigest"], guard_current,
                                          expected_ledger=fixture["expectedLedgerFingerprint"], as_of_ms=AS_OF_MS, trusted_root_signers=FIXTURE_TRUSTED_ROOT_SIGNERS)
    gate_fixture = {gate: next(x for x in fixture["gateReceipts"] if x["gate"] == gate)
                    for gate in model.GATE_IDS}
    dispositions = fixture["dispositions"]
    fixture_runtime = fixture["runtimeAfter"]
    expected_echo = {"expectedArchive": fixture["expectedArchive"], "observedArchive": fixture["observedArchive"],
                     "expectedEvidence": fixture["expectedEvidence"],
                     "trustedSignerIds": sorted(FIXTURE_TRUSTED_SIGNERS),
                     "trustedRootSignerIds": sorted(FIXTURE_TRUSTED_ROOT_SIGNERS),
                     "preflightSnapshot": fixture["preflightSnapshot"],
                     "stopWritersReceipt": fixture["stopWritersReceipt"],
                     "guardReceipt": fixture["guardReceipt"],
                     "phaseEvidence": fixture["phaseEvidence"],
                     "runtimeBefore": fixture["runtimeBefore"], "runtimeAfter": fixture_runtime,
                     "newShadow": fixture["newShadow"], "gateReceipts": fixture["gateReceipts"],
                     "dispositions": dispositions, "completionReceipt": fixture["completionReceipt"]}
    blockers = [
        {"id": f"BLOCK-GATE-{gate.upper()}", "gate": gate, "status": "UNKNOWN",
         "severity": "blocking", "reason": "当前服务器四项切换门禁未提供当前有效回执",
         "exitCriteria": "提供绑定当前 unified shadow 账户、账本指纹、审计器且未过期的签名有效回执"}
        for gate in model.GATE_IDS
    ]
    blockers += [
        {"id": "BLOCK-ARCHIVE-CURRENT", "gate": "archive", "status": "UNKNOWN", "severity": "blocking",
         "reason": "未核验当前服务器七个旧账户、旧 4H、监控快照和元数据的冻结哈希",
         "exitCriteria": "只读导出当前归档清单并与预登记 manifest 逐身份核对"},
        {"id": "BLOCK-RUNTIME-CURRENT", "gate": "runtime", "status": "UNKNOWN", "severity": "blocking",
         "reason": "当前唯一统一影子写入者、旧写入者停止状态及归档服务只读模式未核验",
         "exitCriteria": "提供当前容器、锁、配置与写入句柄的只读核验回执"},
        {"id": "BLOCK-MIGRATION-CURRENT", "gate": "migration", "status": "UNKNOWN", "severity": "blocking",
         "reason": "本轮未执行真实迁移，也无当前完成回执",
         "exitCriteria": "人工审批并实际执行后保存完整阶段回执和只读守卫回执"},
    ]
    report = {
        "schemaVersion": SCHEMA_VERSION, "version": VERSION, "round": ROUND, "mode": "offline",
        "permissions": PERMISSIONS, "promotion": False, "productionAcceptance": False,
        "realTradingAuthorized": False, "connectionAttemptedByRunner": False,
        "serverVerification": {"status": "UNKNOWN", "verified": False, "current": None,
                               "reason": "offline_runner_no_server_access"},
        "data": {
            "asOfMs": AS_OF_MS, "asOfUtc": "2026-12-17T00:00:00Z",
            "upstream": {"round6": upstream},
            "sourceHashes": source_hashes(), "stableArtifacts": artifact_hashes(),
            "expectedAccountIds": list(model.LEGACY_UNITS),
            "expectedArchiveEntries": [{"entryId": i, "kind": k, "relativePath": p}
                                       for i, k, p in model.ARCHIVE_ENTRIES],
            "gates": list(model.GATE_IDS), "phaseOrder": list(model.PHASE_ORDER),
            "fixtureTrustedSignerIds": sorted(FIXTURE_TRUSTED_SIGNERS),
            "fixtureTrustedRootSignerIds": sorted(FIXTURE_TRUSTED_ROOT_SIGNERS),
            "fixtureExpectedGateEvidence": fixture["expectedEvidence"],
            "fixtureExpectedArchiveRootSigner": fixture["expectedArchive"]["rootSigner"],
            "fixtureExpectedArchiveRootDigest": fixture["expectedArchive"]["manifestDigest"],
            "serverAccessAttempted": False, "networkAccessAttempted": False,
            "databaseAccessAttempted": False, "migrationExecutionAttempted": False,
            "archiveMutationAttempted": False,
        },
        "summary": {
            "decision": "离线完成 Q71 迁移顺序、门禁、归档与只读守卫契约；当前服务器迁移状态 UNKNOWN，未停止旧账户或修改归档。",
            "fixtureScenarios": len(scenarios), "fixtureScenariosPassed": sum(x["passed"] for x in scenarios),
            "migrationActionsExecuted": 0, "archiveMutations": 0, "serverCommands": 0,
            "networkCalls": 0, "databaseWrites": 0, "productionMigrationVerified": False,
            "productionAcceptance": False, "realTradingAuthorized": False,
            "blockerCount": len(blockers), "currentServerGateCount": 0,
            "expectedLegacyUnitCount": len(model.LEGACY_UNITS),
            "expectedArchiveEntryCount": len(model.ARCHIVE_ENTRIES),
            "phaseCount": len(model.PHASE_ORDER), "gateCount": len(model.GATE_IDS),
        },
        "q71Migration": {
            "status": "fixture_verified_server_current_unknown_not_executed",
            "productionDecision": "HOLD_MANUAL_REVIEW",
            "fixturePlan": plan,
            "fourGates": {
                "required": list(model.GATE_IDS),
                "currentStatus": {gate: "UNKNOWN" for gate in model.GATE_IDS},
                "fixtureValid": plan["gateSummary"]["allValid"],
                "fixtureReceipts": gate_fixture,
                "fixtureOnly": True,
            },
            "orderedPhases": [
                {"order": i + 1, "phase": phase,
                 "classification": "write" if phase in model.WRITE_PHASES else "read_only",
                 "evidenceKind": model.PHASE_CONTEXT_KEYS[phase],
                 "fixtureEvidenceDigest": fixture["phaseEvidence"][phase],
                 "productionStatus": "NOT_EXECUTED"}
                for i, phase in enumerate(model.PHASE_ORDER)
            ],
            "stopOldWriters": {
                "externalExecution": False,
                "plannedWriters": [{"unitId": unit, "stopBeforeFreeze": True,
                                    "writeEnabledAfter": False} for unit in model.LEGACY_UNITS],
                "currentStatus": "UNKNOWN",
            },
            "archiveManifest": {
                "expectedIdentityCount": len(model.ARCHIVE_ENTRIES),
                "expectedIdentities": [x["entryId"] for x in fixture["expectedArchive"]["expectedEntries"]],
                "monitorSnapshotEntryId": "monitor-snapshot",
                "fixtureRootSigned": True,
                "fixtureRootSigner": fixture["expectedArchive"]["rootSigner"],
                "fixtureRootSignature": fixture["expectedArchive"]["rootSignature"],
                "accountHistoryRequiredFields": list(model.ARCHIVE_ACCOUNT_REQUIRED),
                "fixtureAccountHistoryCount": len(model.ARCHIVE_ACCOUNTS),
                "fixtureFrozenAt": fixture["expectedArchive"]["frozenAt"],
                "fixtureObservedAt": fixture["observedArchive"]["observedAt"],
                "fixtureManifestDigest": fixture["expectedArchive"]["manifestDigest"],
                "fixtureObservedDigest": fixture["observedArchive"]["manifestDigest"],
                "fixtureIntegrityValid": fixture["archiveResult"]["valid"],
                "currentArchiveVerified": None,
                "currentArchiveStatus": "UNKNOWN",
            },
            "unifiedShadow": {
                "expectedAccountId": model.UNIFIED_ACCOUNT_ID,
                "expectedEnvironment": model.UNIFIED_ENVIRONMENT,
                "fixtureActiveWriterCount": fixture["runtimeResult"]["activeUnifiedWriterCount"],
                "currentActiveWriterCount": None,
                "currentStatus": "UNKNOWN",
                "fixtureBefore": fixture["runtimeBefore"]["unifiedShadows"][0],
                "fixtureAfter": fixture_runtime["unifiedShadows"][0],
            },
            "archiveServicesFixture": fixture_runtime["archiveServices"],
            "legacyRuntimeFixture": fixture_runtime["legacyUnits"],
            "dispositions": [{"unitId": unit, "disposition": model.DISPOSITIONS[unit],
                              "label": model.DISPOSITIONS[unit],
                              "artifactType": "account" if unit in model.ARCHIVE_ACCOUNTS else "plan",
                              "archiveKind": next(kind for eid, kind, _ in model.ARCHIVE_ENTRIES if eid == unit),
                              "relativePath": next(path for eid, _, path in model.ARCHIVE_ENTRIES if eid == unit),
                              "fixture": True}
                             for unit in model.LEGACY_UNITS],
            "fixtureDispositionRecords": dispositions,
            "receiptAndGuards": {
                "completionFixtureValid": completion["allValid"],
                "completionFixture": fixture["completionReceipt"],
                "guardFixtureHealthy": guard["healthy"],
                "guardFixture": guard,
                "idempotency": {
                    "sameCompletedReceipt": "ALREADY_COMPLETE",
                    "conflictingOrPartialState": "MANUAL_REVIEW",
                    "writesOnReplay": False,
                },
                "currentCompletionReceipt": None,
                "currentGuardStatus": "UNKNOWN",
            },
            "fixtureContextDigest": model.digest_value(expected_echo),
        },
        "scenarios": scenarios,
        "blockers": blockers,
        "evidenceRegistry": [
            {"id": "EV-ROUND7-SOURCE", "kind": "repository_source",
             "level": "L2_LOCAL_VERIFIED", "supportsServerAcceptance": False,
             "paths": ["quant/round7_model12.py", "quant/round7_12.py"]},
            {"id": "EV-ROUND7-FIXTURE", "kind": "deterministic_offline_fixture",
             "level": "L2_LOCAL_VERIFIED", "supportsServerAcceptance": False,
             "checks": len(scenarios), "fixtureOnly": True},
            {"id": "EV-ROUND7-SERVER", "kind": "missing_server_evidence",
             "level": "L0_MISSING", "supportsServerAcceptance": False,
             "required": ["four gate receipts", "server runtime", "archive manifest", "completion receipt"]},
        ],
        "limitations": [
            "没有发现独立于 Q71 的 Q72+ 文本；本轮按 V12.7/Q71 最终迁移决定执行。",
            "所有四项门禁、运行时、归档和完成回执均为明确标注的本地确定性夹具，不能证明当前服务器状态。",
            "本模块不调用 Docker、SSH、数据库、交易所、网络、子进程或文件归档写入接口。",
            "模型中的 callback 顺序测试仅证明失败时不会继续调用后续回调，不表示本轮执行了迁移。",
            "当前服务器必须另行只读核验门禁、唯一写入者、旧写入者停止、Observer/Monitor 归档只读和归档哈希。",
            "不得重新执行已完成的一次性 cutover；重复执行时仅接受内容完全相同的完成回执并保持零写入。",
        ],
    }
    return report


def _write_report(folder: Path) -> dict[str, Any]:
    upstream = _upstream(folder)
    identity = experiment_identity(upstream)
    run_id = digest(encode(identity))
    archive = folder / "round7" / "runs" / run_id
    manifest_path = archive / "manifest.json"
    report_path = archive / "report.json"
    if manifest_path.exists():
        manifest = _read(manifest_path)
        _require(manifest.get("identity") == identity, "round7 identity mismatch")
        _require(manifest.get("id") == run_id == manifest.get("fingerprint"), "round7 id mismatch")
        _require(report_path.is_file(), "missing archived report")
        report = _read(report_path)
        _require(manifest["hashes"]["report.json"] == _file_hash(report_path), "archived report hash mismatch")
        _require(report.get("id") == run_id, "archived report id mismatch")
    else:
        report = study(upstream)
        report.update({"id": run_id, "fingerprint": run_id,
                       "manifest": f"round7/runs/{run_id}/manifest.json"})
        raw = encode(report)
        save(report_path, raw)
        manifest = {
            "id": run_id, "fingerprint": run_id, "schemaVersion": SCHEMA_VERSION,
            "version": VERSION, "round": ROUND, "mode": "offline",
            "identity": identity, "generatedAtMs": AS_OF_MS,
            "hashes": {"report.json": digest(raw)},
            "immutable": True, "productionAcceptance": False,
        }
        save(manifest_path, encode(manifest))
    root_path = folder / "round-seven.json"
    raw_report = encode(report)
    if not root_path.exists() or root_path.read_bytes() != raw_report:
        save(root_path, raw_report)
    return {"id": run_id, "reportPath": str(root_path), "archivePath": str(manifest_path),
            "reportSha256": _file_hash(root_path), "manifestSha256": _file_hash(manifest_path),
            "report": report}


def publish(folder: Path = DEFAULT_FOLDER) -> dict[str, Any]:
    folder = Path(folder)
    _require(folder.resolve().name == "v12-local", "unexpected output folder")
    return _write_report(folder)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", type=Path, default=DEFAULT_FOLDER)
    args = parser.parse_args()
    result = publish(args.folder)
    print(json.dumps({k: result[k] for k in ("id", "reportPath", "archivePath",
                                             "reportSha256", "manifestSha256")}, ensure_ascii=False))


if __name__ == "__main__":
    main()
