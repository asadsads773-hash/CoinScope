"""Integration, dependency, and immutable-archive tests for V12 round-six."""
from __future__ import annotations

import ast
import copy
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[1]
QUANT = Path(__file__).resolve().parent
if str(QUANT) not in sys.path:
    sys.path.insert(0, str(QUANT))

import round6_12 as runner


REQUIRED_KEYS = {
    "schemaVersion",
    "version",
    "round",
    "mode",
    "permissions",
    "promotion",
    "productionAcceptance",
    "realTradingAuthorized",
    "serverVerification",
    "connectionAttemptedByRunner",
    "data",
    "evidenceRegistry",
    "readiness",
    "blockers",
    "q59StagedDelivery",
    "q60UnifiedSimulation",
    "q61ProfitabilityGates",
    "q62SeparateAcceptance",
    "q63TieredSimulation",
    "q64SingleShadow",
    "q65Lifecycle",
    "q66ResourceScheduling",
    "q67AiIsolation",
    "q68FaultRecovery",
    "q69ReleaseRollback",
    "q70FinalAcceptance",
    "q71Migration",
    "summary",
    "limitations",
}


class RoundSixRunnerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.round4_path = runner.DEFAULT / "round-four.json"
        cls.round5_path = runner.DEFAULT / "round-five.json"
        cls.round4, cls.round4_meta = runner._load_upstream(
            cls.round4_path,
            label="round-four",
            expected_schema="V12.4-round4-2",
            expected_version="V12.4",
        )
        cls.round5, cls.round5_meta = runner._load_upstream(
            cls.round5_path,
            label="round-five",
            expected_schema="V12.5-round5-1",
            expected_version="V12.5",
        )
        cls.identity = runner.experiment_identity(cls.round4_meta, cls.round5_meta)
        cls.report = runner.study(cls.round4_meta, cls.round5_meta)

    def test_report_contract_root_flags_and_offline_boundary(self):
        self.assertEqual(REQUIRED_KEYS - set(self.report), set())
        self.assertEqual(self.report["schemaVersion"], "V12.6-round6-1")
        self.assertEqual(self.report["version"], "V12.6")
        self.assertEqual(self.report["round"], 6)
        self.assertEqual(self.report["mode"], "offline")
        expected_permissions = {
            "network",
            "server",
            "database",
            "orders",
            "live",
            "releaseExecution",
            "rollbackExecution",
            "migrationExecution",
            "recoveryExecution",
            "aiOverride",
        }
        self.assertEqual(set(self.report["permissions"]), expected_permissions)
        self.assertTrue(all(value is False for value in self.report["permissions"].values()))
        self.assertIs(self.report["promotion"], False)
        self.assertIs(self.report["productionAcceptance"], False)
        self.assertIs(self.report["realTradingAuthorized"], False)
        self.assertEqual(
            self.report["serverVerification"],
            {
                "status": "UNKNOWN",
                "verified": False,
                "current": None,
                "reason": "offline_runner_no_server_access",
            },
        )
        self.assertIs(self.report["connectionAttemptedByRunner"], False)
        data = self.report["data"]
        for key in (
            "networkAccessAttempted",
            "serverAccessAttempted",
            "databaseAccessAttempted",
            "liveTradingAttempted",
            "releaseExecutionAttempted",
            "rollbackExecutionAttempted",
            "migrationExecutionAttempted",
            "recoveryExecutionAttempted",
            "aiProviderAccessAttempted",
        ):
            self.assertIs(data[key], False, key)
        self.assertTrue(data["fixtures"]["deterministic"])
        self.assertEqual(data["reportAsOf"], "2026-12-17T12:00:00+08:00")
        self.assertEqual(self.report["summary"]["serverVerification"], "UNKNOWN")
        self.assertEqual(self.report["summary"]["items"], [f"Q{q}" for q in range(59, 72)])
        self.assertEqual(self.report["summary"]["promoted"], [])
        self.assertEqual(self.report["summary"]["externalActionCount"], 0)
        self.assertIs(self.report["summary"]["offlineFixturesAreLiveEvidence"], False)
        self.assertEqual(len(self.report["limitations"]), 15)

    def test_upstream_source_and_selected_artifact_hashes_are_bound(self):
        data = self.report["data"]
        self.assertEqual(data["upstream"]["round4"], self.round4_meta)
        self.assertEqual(data["upstream"]["round5"], self.round5_meta)
        self.assertEqual(
            data["upstream"]["round4"]["fileSha256"],
            runner.digest(self.round4_path.read_bytes()),
        )
        self.assertEqual(
            data["upstream"]["round5"]["fileSha256"],
            runner.digest(self.round5_path.read_bytes()),
        )
        self.assertEqual(
            data["upstream"]["round4"]["id"],
            self.round4["id"],
        )
        self.assertEqual(
            data["upstream"]["round5"]["id"],
            self.round5["id"],
        )
        expected_source = {
            name: runner.digest((QUANT / name).read_bytes())
            for name in runner.SOURCE_FILES
        }
        self.assertEqual(data["source"], expected_source)
        self.assertEqual(
            self.identity["round6Sources"],
            {
                name: expected_source[name]
                for name in runner.ROUND6_SOURCE_FILES
            },
        )
        expected_artifacts = {
            name: runner.digest((ROOT / name).read_bytes())
            for name in runner.SELECTED_ARTIFACTS
        }
        self.assertEqual(data["selectedArtifacts"], expected_artifacts)
        self.assertEqual(self.identity["selectedArtifacts"], expected_artifacts)
        self.assertNotIn("docs/V12_Q1_Q71.md", runner.SELECTED_ARTIFACTS)
        self.assertNotIn("docs/V12_ROUND_SIX_LOCAL.md", runner.SELECTED_ARTIFACTS)
        self.assertNotIn("docs/V12_Q1_Q71.md", data["selectedArtifacts"])
        self.assertEqual(set(data["source"]), {
            "round6_12.py",
            "round6_model12.py",
            "unified12.py",
            "research_forward10.py",
            "evidence12.py",
        })

    def test_all_sections_exist_and_declare_unknown_server_state(self):
        sections = (
            "q59StagedDelivery",
            "q60UnifiedSimulation",
            "q61ProfitabilityGates",
            "q62SeparateAcceptance",
            "q63TieredSimulation",
            "q64SingleShadow",
            "q65Lifecycle",
            "q66ResourceScheduling",
            "q67AiIsolation",
            "q68FaultRecovery",
            "q69ReleaseRollback",
            "q70FinalAcceptance",
            "q71Migration",
        )
        for key in sections:
            self.assertIsInstance(self.report[key], dict, key)
        for key in sections:
            if key not in {"q61ProfitabilityGates", "q62SeparateAcceptance", "q63TieredSimulation", "q70FinalAcceptance"}:
                self.assertIn("serverCurrent", self.report[key], key)
                self.assertIsNone(self.report[key]["serverCurrent"], key)
        self.assertEqual(self.report["q59StagedDelivery"]["serverCurrent"], None)
        self.assertEqual(len(self.report["q59StagedDelivery"]["stages"]), 8)
        self.assertTrue(self.report["q59StagedDelivery"]["fixtureSelfCheck"]["passed"])
        q59_gate = self.report["q59StagedDelivery"]["gate"]
        self.assertFalse(q59_gate["allLocalChecksPassed"])
        self.assertTrue(q59_gate["partialReleaseAllowed"])
        self.assertTrue(
            any(
                "current-build test receipt is not registered" in reason
                for reason in q59_gate["reasons"]
            )
        )
        self.assertIn(
            "不代表测试未执行",
            next(item for item in self.report["limitations"] if "Q59" in item),
        )
        g59 = next(
            item for item in self.report["readiness"]["gates"]
            if item["question"] == "Q59"
        )
        self.assertEqual(g59["localStatus"], "BLOCKED")
        self.assertFalse(g59["localPassed"])
        self.assertFalse(g59["passed"])
        self.assertFalse(self.report["summary"]["keyResults"]["q59GateLocalPassed"])
        self.assertEqual(len(self.report["q60UnifiedSimulation"]["accountBoundaries"]), 2)
        self.assertFalse(self.report["q60UnifiedSimulation"]["pnlAggregation"]["additionAllowed"])
        self.assertIsNone(self.report["q60UnifiedSimulation"]["pnlAggregation"]["combinedPnlUsdt"])
        self.assertTrue(self.report["q60UnifiedSimulation"]["fixtureSelfCheck"]["passed"])

    def test_q61_full_gates_and_forward_review_contract(self):
        q61 = self.report["q61ProfitabilityGates"]
        self.assertEqual(len(q61["historicalGate"]["criteria"]), 12)
        self.assertEqual(len(q61["forwardReviewGate"]["criteria"]), 7)
        self.assertFalse(q61["historicalGate"]["passed"])
        self.assertFalse(q61["forwardReviewGate"]["formalReviewEligible"])
        self.assertTrue(all(item["status"] == "UNKNOWN" for item in q61["historicalGate"]["criteria"]))
        self.assertTrue(all(item["status"] == "UNKNOWN" for item in q61["forwardReviewGate"]["criteria"]))
        self.assertTrue(q61["fixtureSelfCheck"]["passed"])
        self.assertTrue(q61["fixtureSelfCheck"]["formalReviewOnlyStartsReview"])
        self.assertIs(q61["fixtureSelfCheck"]["longTermProfitVerified"], False)
        self.assertFalse(q61["actualObservation"]["formalReviewEligible"])
        self.assertFalse(q61["actualObservation"]["longTermProfitVerified"])
        self.assertEqual(len(q61["fixtureSelfCheck"]["thresholdBoundaryChecks"]), 15)
        self.assertTrue(
            all(
                check["atThresholdAccepted"] and check["belowThresholdRejected"]
                for check in q61["fixtureSelfCheck"]["thresholdBoundaryChecks"]
            )
        )
        self.assertIn("observationValidation", q61["forwardReviewGate"])
        self.assertIn("effectiveSampleReview", q61["forwardReviewGate"])
        thresholds = q61["thresholds"]
        self.assertEqual(thresholds["budgetUsdt"], 200.0)
        self.assertEqual(thresholds["opportunityCostRatePct"], 5.0)
        self.assertEqual(thresholds["maxDrawdownPct"], {"comparator": "<=", "value": 10.0})
        self.assertEqual(thresholds["profitFactor"], {"comparator": ">=", "value": 1.2})
        self.assertEqual(thresholds["annualizedSharpe"], {"comparator": ">=", "value": 1.0})
        self.assertEqual(thresholds["validObservationDays"], {"comparator": ">=", "value": 90})
        self.assertEqual(thresholds["closedTrades"], {"comparator": ">=", "value": 20})
        self.assertEqual(q61["forwardReviewGate"]["validDaysThreshold"], 90)
        self.assertEqual(q61["forwardReviewGate"]["closedTradesThreshold"], 20)
        self.assertTrue(q61["forwardReviewGate"]["effectiveSampleReviewRequired"])
        self.assertFalse(q61["forwardReviewGate"]["longTermProfitVerified"])
        self.assertFalse(q61["forwardReviewGate"]["promotion"])

    def test_q62_to_q69_model_results_are_explicit_fixtures(self):
        q62 = self.report["q62SeparateAcceptance"]
        self.assertTrue(q62["separated"])
        self.assertFalse(q62["productionAccepted"])
        self.assertEqual(q62["engineeringVerdict"]["status"], "UNKNOWN")
        self.assertEqual(q62["profitVerdict"]["status"], "UNKNOWN")
        self.assertTrue(all(q62["fixtureSelfCheck"][key] for key in (
            "engineeringPassProfitFailIndependent",
            "profitPassEngineeringFailIndependent",
        )))
        q63 = self.report["q63TieredSimulation"]
        self.assertEqual([item["tier"] for item in q63["tiers"]], ["exploration", "validation", "qualified"])
        self.assertTrue(all(item["permissions"]["realOrder"] is False for item in q63["tiers"]))
        self.assertEqual(
            [item["decision"] for item in q63["fixtureDecisions"]],
            ["ALLOWED", "ALLOWED", "ALLOWED", "DENIED"],
        )
        self.assertTrue(all(item["liveGranted"] is False for item in q63["fixtureDecisions"]))
        self.assertFalse(q63["actual"]["realAutoGranted"])
        self.assertEqual(q63["actual"]["qualifiedCandidates"], [])
        q64 = self.report["q64SingleShadow"]
        self.assertEqual(q64["policy"]["maxRunningShadowAccounts"], 1)
        self.assertTrue(q64["fixtureSelfCheck"]["passed"])
        self.assertEqual(len(q64["moduleConsolidation"]), 7)
        q65 = self.report["q65Lifecycle"]
        self.assertEqual(q65["policy"]["reviewIntervalDays"], 90)
        self.assertTrue(q65["policy"]["legacyIsolation"])
        self.assertTrue(all(item["passed"] for item in q65["fixtureScenarios"]))
        q65_by_key = {item["key"]: item for item in q65["fixtureScenarios"]}
        self.assertEqual(q65_by_key["multiIntervalNoReviews"]["actualDecision"], "PAUSE")
        self.assertEqual(q65_by_key["missedMiddleReview"]["actualDecision"], "PAUSE")
        self.assertEqual(q65_by_key["multiIntervalAdvance"]["actualDecision"], "RENEW")
        q66 = self.report["q66ResourceScheduling"]
        self.assertEqual(len(q66["priorities"]), 5)
        self.assertEqual([item["rank"] for item in q66["priorities"]], [1, 2, 3, 4, 5])
        self.assertEqual(q66["policy"]["heavyConcurrency"], 1)
        self.assertTrue(q66["policy"]["checkpointRequired"])
        self.assertTrue(q66["policy"]["dedupeRequired"])
        self.assertTrue(q66["policy"]["rateLimitRequired"])
        self.assertTrue(q66["policy"]["lowPriorityPause"])
        self.assertTrue(q66["fixturePassed"])
        q67 = self.report["q67AiIsolation"]
        self.assertEqual(len(q67["allowedActions"]), 7)
        self.assertEqual(len(q67["prohibitedActions"]), 7)
        self.assertFalse(q67["deterministicFallback"]["aiRequiredForRules"])
        self.assertTrue(q67["deterministicFallback"]["rulesContinue"])
        self.assertTrue(any(item["allowed"] is False for item in q67["fixtureAttempts"]))
        q68 = self.report["q68FaultRecovery"]
        self.assertEqual(len(q68["faultCases"]), 10)
        self.assertTrue(q68["fixturePassed"])
        self.assertTrue(all(item["failClosed"] for item in q68["faultCases"]))
        self.assertTrue(all(item["actionsTaken"] for item in q68["faultCases"]))
        q68_by_key = {item["key"]: item for item in q68["faultCases"]}
        self.assertEqual(
            q68_by_key["marketDisconnect"]["details"]["retryDelaySeconds"],
            60,
        )
        self.assertFalse(
            q68_by_key["orderTimeout"]["details"]["duplicateSubmissionAllowed"]
        )
        self.assertFalse(q68_by_key["positionMismatch"]["details"]["positionKnown"])
        self.assertTrue(q68_by_key["aiUnavailable"]["details"]["riskEngineContinues"])
        self.assertEqual(q68_by_key["researchCrash"]["details"]["resumeFromProgress"], 42)
        self.assertFalse(q68_by_key["serverRestart"]["newRiskAllowed"])
        self.assertTrue(q68_by_key["backupFailure"]["details"]["alertRequired"])
        self.assertEqual(
            q68_by_key["drawdownBreach"]["details"]["protectionState"],
            "protected",
        )
        allowed_policies = {
            "allow_per_validated_rules",
            "deterministic_rules_only",
            "resume_after_reconcile_and_authorization",
        }
        for item in q68["faultCases"]:
            self.assertEqual(
                item["newRiskPolicy"] in allowed_policies,
                item["newRiskAllowed"],
                item["key"],
            )
        q69 = self.report["q69ReleaseRollback"]
        self.assertEqual(len(q69["orderedChecklist"]), 12)
        self.assertEqual([item["order"] for item in q69["orderedChecklist"]], list(range(1, 13)))
        self.assertTrue(all(item["serverStatus"] == "UNKNOWN" for item in q69["orderedChecklist"]))
        self.assertFalse(q69["rollbackPolicy"]["oldDatabaseRestoreAfterNewFillAllowed"])
        self.assertTrue(all(q69["fixtureSelfCheck"][key] for key in (
            "completeChecklistAllowed",
            "reorderedChecklistRejected",
            "newFillOldDbRestoreRejected",
            "applicationRollbackPreservingLedgerAllowed",
        )))

    def test_q70_matrix_is_complete_and_zero_rows_accepted(self):
        q70 = self.report["q70FinalAcceptance"]
        self.assertEqual(q70["status"], "NOT_ACCEPTED")
        self.assertEqual(q70["itemCount"], 30)
        self.assertEqual(q70["criterionCount"], 7)
        self.assertEqual(q70["acceptedRows"], 0)
        self.assertEqual(len(q70["matrix"]), 30)
        self.assertEqual(len(q70["criteriaDefinitions"]), 7)
        self.assertEqual(
            [item["key"] for item in q70["criteriaDefinitions"]],
            [
                "realImplementation",
                "realOrLabeledTestData",
                "automatedVerification",
                "operableUiEntry",
                "exceptionHandling",
                "serverDeploymentEvidence",
                "unfinishedDisclosure",
            ],
        )
        categories = {}
        failure_notes = []
        for row in q70["matrix"]:
            categories.setdefault(row["category"], []).append(row["index"])
            self.assertEqual(set(row["criteria"]), {
                "realImplementation",
                "realOrLabeledTestData",
                "automatedVerification",
                "operableUiEntry",
                "exceptionHandling",
                "serverDeploymentEvidence",
                "unfinishedDisclosure",
            })
            self.assertFalse(row["accepted"])
            self.assertTrue(row["unfinished"])
            server = row["criteria"]["serverDeploymentEvidence"]
            self.assertFalse(server["passed"])
            self.assertEqual(server["status"], "UNKNOWN")
            self.assertEqual(server["evidenceKind"], "missing_server_evidence")
            self.assertEqual(
                row["unfinishedCriteria"],
                [
                    key for key in runner.model.Q70_CRITERIA_KEYS
                    if key != "unfinishedDisclosure" and not row["criteria"][key]["passed"]
                ],
            )
            self.assertEqual(len(row["unfinished"]), 6)
            self.assertTrue(all(row["unfinished"]))
            for index, key in enumerate(row["unfinishedCriteria"]):
                criterion = row["criteria"][key]
                self.assertTrue(criterion["evidenceIds"])
                self.assertTrue(criterion["missingEvidenceIds"])
                self.assertEqual(row["unfinished"][index], criterion["note"])
                failure_notes.append(criterion["note"])
        self.assertEqual(categories, {
            "tradingCore": list(range(1, 11)),
            "profitResearch": list(range(1, 11)),
            "pagesAndOperations": list(range(1, 11)),
        })
        self.assertEqual(len(failure_notes), len(set(failure_notes)))
        self.assertFalse(q70["acceptanceGate"]["allRowsAccepted"])
        self.assertEqual(q70["acceptanceGate"]["acceptedRows"], 0)

    def test_evidence_registry_is_valid_and_contains_no_server_verification(self):
        records = self.report["evidenceRegistry"]
        self.assertEqual(len(records), len({item["id"] for item in records}))
        self.assertEqual(len(records), self.report["summary"]["keyResults"]["evidenceRecordCount"])
        for record in records:
            self.assertEqual(record, runner.model.validate_evidence_record(record))
            self.assertIn(record["evidenceKind"], runner.model.EVIDENCE_KIND_LEVELS)
            self.assertEqual(
                record["evidenceLevel"],
                runner.model.EVIDENCE_KIND_LEVELS[record["evidenceKind"]],
            )
            self.assertFalse(record["supportsServerAcceptance"])
        for question in (f"Q{number}" for number in range(59, 72)):
            self.assertIn(f"EV-{question}-SERVER", {item["id"] for item in records})
        kinds = {item["evidenceKind"] for item in records}
        self.assertNotIn("authoritative_server_receipt", kinds)
        self.assertNotIn("server_receipt", kinds)
        self.assertNotIn("live_exchange_evidence", kinds)
        self.assertNotIn("docs/V12_Q1_Q71.md", {item["source"] for item in records})

    def test_readiness_blockers_and_summary_are_fail_closed(self):
        readiness = self.report["readiness"]
        self.assertEqual(readiness["status"], "NOT_READY")
        self.assertEqual(readiness["serverVerification"], "UNKNOWN")
        self.assertEqual(readiness["acceptedGateCount"], 0)
        self.assertEqual(len(readiness["gates"]), 13)
        self.assertEqual(
            [item["question"] for item in readiness["gates"]],
            [f"Q{number}" for number in range(59, 72)],
        )
        for gate in readiness["gates"]:
            self.assertEqual(gate["serverStatus"], "UNKNOWN")
            self.assertFalse(gate["serverVerified"])
            self.assertFalse(gate["passed"])
            self.assertTrue(gate["blocking"])
            self.assertTrue(gate["evidenceIds"])
            self.assertTrue(gate["missing"])
        self.assertEqual(readiness["gates"][11]["localStatus"], "BLOCKED")
        self.assertFalse(readiness["gates"][11]["localPassed"])
        blockers = self.report["blockers"]
        self.assertEqual(len(blockers), 13)
        self.assertTrue(all(item["blocking"] and not item["resolved"] for item in blockers))
        self.assertEqual(self.report["summary"]["openBlockerCount"], 13)
        key_results = self.report["summary"]["keyResults"]
        self.assertEqual(key_results["q61FormalReviewEligible"], False)
        self.assertEqual(key_results["q61LongTermProfitVerified"], False)
        self.assertEqual(key_results["q70AcceptedRows"], 0)
        self.assertEqual(key_results["networkCallCount"], 0)
        self.assertEqual(key_results["serverCommandCount"], 0)
        self.assertEqual(key_results["externalActionCount"], 0)

    def test_source_has_no_network_server_or_subprocess_execution_imports(self):
        forbidden = {
            "subprocess",
            "socket",
            "requests",
            "urllib",
            "http",
            "paramiko",
            "docker",
            "ftplib",
            "smtplib",
        }
        for name in runner.ROUND6_SOURCE_FILES:
            tree = ast.parse((QUANT / name).read_text(encoding="utf-8"))
            imported = set()
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    imported.update(alias.name.split(".")[0] for alias in node.names)
                elif isinstance(node, ast.ImportFrom) and node.module:
                    imported.add(node.module.split(".")[0])
            self.assertEqual(imported & forbidden, set(), name)


class RoundSixArchiveTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.round4_path = runner.DEFAULT / "round-four.json"
        cls.round5_path = runner.DEFAULT / "round-five.json"

    def _publish(self, folder):
        return runner.publish(
            folder=folder,
            round_four_path=self.round4_path,
            round_five_path=self.round5_path,
        )

    def test_publish_is_idempotent_and_tamper_fails_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            report = self._publish(folder)
            uid = report["id"]
            run = folder / "round6" / "runs" / uid
            report_path = run / "report.json"
            manifest_path = run / "manifest.json"
            root_report = folder / "round-six.json"
            self.assertTrue(report_path.is_file())
            self.assertTrue(manifest_path.is_file())
            self.assertEqual(report_path.read_bytes(), root_report.read_bytes())
            manifest = json.loads(manifest_path.read_bytes())
            self.assertTrue(manifest["immutable"])
            self.assertEqual(manifest["schemaVersion"], "V12.6-round6-1")
            self.assertEqual(manifest["version"], "V12.6")
            self.assertEqual(manifest["round"], 6)
            self.assertEqual(manifest["id"], uid)
            self.assertEqual(manifest["fingerprint"], uid)
            self.assertEqual(manifest["identity"]["source"], report["data"]["source"])
            self.assertEqual(
                manifest["identity"]["selectedArtifacts"],
                report["data"]["selectedArtifacts"],
            )
            self.assertEqual(
                manifest["hashes"]["report.json"],
                runner.digest(report_path.read_bytes()),
            )
            self.assertFalse(manifest["promotion"])
            self.assertFalse(manifest["productionAcceptance"])
            report_bytes = report_path.read_bytes()
            manifest_bytes = manifest_path.read_bytes()
            with patch.object(
                runner,
                "study",
                side_effect=AssertionError("verified archive should be reused"),
            ):
                second = self._publish(folder)
            self.assertEqual(second["id"], uid)
            self.assertEqual(report_path.read_bytes(), report_bytes)
            self.assertEqual(manifest_path.read_bytes(), manifest_bytes)
            tampered = json.loads(report_path.read_bytes())
            tampered["promotion"] = True
            report_path.write_bytes(runner.encode(tampered))
            with self.assertRaisesRegex(ValueError, "archived report hash mismatch"):
                self._publish(folder)

    def test_upstream_manifest_and_report_tampering_fail_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            for source, label, schema, version in (
                (self.round4_path, "round-four", "V12.4-round4-2", "V12.4"),
                (self.round5_path, "round-five", "V12.5-round5-1", "V12.5"),
            ):
                root = folder / f"{label}.json"
                shutil.copyfile(source, root)
                report = json.loads(root.read_bytes())
                relative_run = Path(report["manifest"]).parent
                run = folder / relative_run
                run.parent.mkdir(parents=True, exist_ok=True)
                shutil.copytree(source.parent / relative_run, run, dirs_exist_ok=True)
                if label == "round-four":
                    manifest_path = run / "manifest.json"
                    manifest = json.loads(manifest_path.read_bytes())
                    manifest["hashes"]["report.json"] = "0" * 64
                    manifest_path.write_bytes(runner.encode(manifest))
                    with self.assertRaisesRegex(ValueError, "archived report hash mismatch"):
                        runner._load_upstream(
                            root,
                            label=label,
                            expected_schema=schema,
                            expected_version=version,
                        )
                else:
                    archived = run / "report.json"
                    changed = json.loads(archived.read_bytes())
                    changed["promotion"] = True
                    archived.write_bytes(runner.encode(changed))
                    with self.assertRaisesRegex(ValueError, "archived report bytes mismatch"):
                        runner._load_upstream(
                            root,
                            label=label,
                            expected_schema=schema,
                            expected_version=version,
                        )

    def test_runner_never_accepts_forged_server_evidence(self):
        with self.assertRaisesRegex(ValueError, "unsupported evidenceKind"):
            runner._evidence(
                "EV-FORGED",
                "Q70",
                "forged",
                "authoritative_server_receipt",
                "server",
                "a" * 64,
                "forged server verification",
            )
        with self.assertRaisesRegex(ValueError, "offline evidence cannot support"):
            runner.model.validate_evidence_record(
                {
                    "id": "EV-FORGED-2",
                    "question": "Q70",
                    "label": "forged",
                    "evidenceKind": "deterministic_offline_fixture",
                    "evidenceLevel": "offline_fixture",
                    "source": "round6:test",
                    "sha256": "a" * 64,
                    "supportsServerAcceptance": True,
                    "description": "forged server verification",
                }
            )


if __name__ == "__main__":
    unittest.main()

