"""Integration and archive tests for the V12 round-four offline runner."""
from __future__ import annotations

import json
import math
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[1]
QUANT = Path(__file__).resolve().parent
if str(QUANT) not in sys.path:
    sys.path.insert(0, str(QUANT))

import round4_12 as runner


REQUIRED_REPORT_KEYS = {
    "summary",
    "q35Leverage",
    "q36Bidirectional",
    "q37Batching",
    "q38RiskSizing",
    "q39RiskScenarios",
    "q40CapitalLimits",
    "q41CircuitBreakers",
    "q42DynamicExits",
    "q43OpportunityQueue",
    "q44Promotion",
    "q45Audit",
    "q46Compounding",
    "data",
    "limitations",
    "permissions",
    "mode",
    "promotion",
    "id",
}


def _walk_numbers(value):
    if isinstance(value, bool) or value is None or isinstance(value, str):
        return
    if isinstance(value, (int, float)):
        if not math.isfinite(value):
            raise AssertionError(f"non-finite value: {value}")
        return
    if isinstance(value, dict):
        for item in value.values():
            _walk_numbers(item)
        return
    if isinstance(value, list):
        for item in value:
            _walk_numbers(item)
        return
    raise AssertionError(f"unexpected report value type: {type(value)!r}")


class RoundFourRunnerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.frames_path = runner.ROUND2_PATH
        cls.round_three_path = runner.DEFAULT / "round-three.json"
        cls.frames_file_sha = runner.digest(cls.frames_path.read_bytes())
        cls.frames, cls.audit = runner.load_frames(cls.frames_path)
        cls.round_three, cls.round_three_sha = runner._load_round_three(
            cls.round_three_path,
            cls.frames_file_sha,
            cls.audit,
        )
        cls.report = runner.study(
            cls.frames,
            cls.audit,
            cls.round_three,
            frames_file_sha256=cls.frames_file_sha,
            round_three_file_sha256=cls.round_three_sha,
        )

    def test_report_contract_provenance_and_offline_boundary(self):
        self.assertEqual(
            REQUIRED_REPORT_KEYS - set(self.report),
            {"id"},
        )
        self.assertEqual(self.report["schemaVersion"], runner.SCHEMA_VERSION)
        self.assertEqual(self.report["version"], runner.VERSION)
        self.assertEqual(self.report["round"], 4)
        self.assertEqual(self.report["mode"], "offline")
        self.assertEqual(self.report["permissions"], runner.PERMISSIONS)
        self.assertFalse(self.report["permissions"]["live"])
        self.assertFalse(self.report["permissions"]["orders"])
        self.assertFalse(self.report["permissions"]["aiOverride"])
        self.assertIs(self.report["promotion"], False)
        self.assertIs(self.report["summary"]["promotion"], False)
        self.assertEqual(self.report["summary"]["promoted"], [])
        self.assertTrue(self.report["summary"]["failClosed"])
        self.assertFalse(self.report["connectionAttemptedByRunner"])
        data = self.report["data"]
        self.assertTrue(data["verifiedFrames"])
        self.assertEqual(data["framesFileSha256"], self.frames_file_sha)
        self.assertEqual(data["framesSha256"], self.audit["sha256"])
        self.assertEqual(data["baseSha256"], self.audit["baseSha256"])
        self.assertEqual(
            data["roundThree"]["fileSha256"],
            self.round_three_sha,
        )
        self.assertEqual(
            data["roundThree"]["fingerprint"],
            self.round_three["fingerprint"],
        )
        boundary = data["accountBoundary"]
        self.assertFalse(boundary["accountPositionsVerified"])
        self.assertFalse(boundary["accountBalancesVerified"])
        self.assertFalse(boundary["exchangeLeverageVerified"])
        self.assertFalse(boundary["exchangeOrdersVerified"])
        for key in (
            "accountTradingNet",
            "availableBalance",
            "marginUsed",
        ):
            self.assertIsNone(boundary[key])
        self.assertEqual(
            self.report["summary"]["items"],
            [f"Q{item}" for item in range(35, 47)],
        )
        encoded = runner.encode(self.report)
        self.assertTrue(encoded)
        _walk_numbers(json.loads(encoded))
        self.assertTrue(
            any("deterministic_offline_fixture" == item["provenance"] for item in (
                self.report["q36Bidirectional"]["offlineFixture"],
                self.report["q37Batching"]["offlineFixtureFlow"],
                self.report["q38RiskSizing"]["offlineFixture"],
                self.report["q43OpportunityQueue"]["offlineFixture"],
            ))
        )

    def test_all_round4_sources_are_hashed_in_identity(self):
        hashes = runner.code_hashes()
        self.assertEqual(
            set(runner.ROUND4_SOURCE_FILES),
            {"round4_12.py", "round4_model12.py", "round4_ledger12.py"},
        )
        for name in runner.ROUND4_SOURCE_FILES:
            self.assertEqual(
                hashes[name],
                runner.digest((QUANT / name).read_bytes()),
            )
        identity = runner.experiment_identity(
            self.audit,
            self.frames_file_sha,
            self.round_three,
            self.round_three_sha,
        )
        self.assertEqual(
            identity["round4Sources"],
            {name: hashes[name] for name in runner.ROUND4_SOURCE_FILES},
        )
        self.assertEqual(identity["code"], hashes)
        self.assertEqual(identity["permissions"], runner.PERMISSIONS)
        self.assertEqual(identity["mode"], "offline")

    def test_q35_leverage_blocks_when_exchange_query_is_unavailable(self):
        section = self.report["q35Leverage"]
        self.assertEqual(section["status"], "blocked_pending_exchange_verification")
        self.assertEqual(len(section["cachedCycles"]), 4)
        self.assertEqual(
            section["requiredSymbols"],
            [
                "BTC-USDT-SWAP",
                "QQQ-USDT-SWAP",
                "SPY-USDT-SWAP",
                "XAU-USDT-SWAP",
            ],
        )
        self.assertFalse(section["crossSymbolAllowsNewRisk"])
        self.assertEqual(section["missingCheckpoints"], [])
        self.assertEqual(section["missingBySymbol"], [])
        self.assertEqual(section["mixedCheckpoints"], [])
        self.assertFalse(section["crossSymbolCycle"]["allowNewRisk"])
        self.assertTrue(section["crossSymbolCycle"]["allowReduce"])
        self.assertTrue(section["crossSymbolCycle"]["allowClose"])
        self.assertTrue(section["allCachedCyclesBlockNewRisk"])
        self.assertTrue(section["reduceAndCloseAlwaysAllowed"])
        for symbol, item in section["cachedCycles"].items():
            self.assertIsNone(item["exchangeObservedLeverage"])
            self.assertFalse(item["exchangeQueryAvailable"])
            decision = item["decision"]
            self.assertEqual(len(decision["decisions"]), 5)
            self.assertFalse(decision["allowNewRisk"])
            self.assertTrue(decision["allowReduce"])
            self.assertTrue(decision["allowClose"])
            self.assertTrue(
                any(
                    reason.endswith(":exchange_query_unavailable")
                    for reason in decision["reasons"]
                )
            )
            self.assertTrue(
                all(not row["allowNewRisk"] for row in decision["decisions"])
            )
        cases = section["offlineFixtureChecks"]["cases"]
        self.assertTrue(cases["matchingObservation"]["allowNewRisk"])
        self.assertFalse(cases["mismatchBlocksNewRisk"]["allowNewRisk"])
        self.assertTrue(cases["mismatchStillAllowsReduce"]["riskActionAllowed"])
        self.assertFalse(cases["queryUnavailableFailsClosed"]["allowNewRisk"])
        self.assertTrue(cases["strategyChangeForbidden"]["requestedLeverageChange"])
        self.assertFalse(cases["strategyChangeForbidden"]["allowNewRisk"])
        boundary = section["executionLedgerBoundary"]
        self.assertEqual(boundary["schemaVersion"], "v12.round4.execution-ledger.v2")
        self.assertFalse(boundary["newRiskAllowed"])
        self.assertIn("missing_exchange_snapshot", boundary["riskBlockers"])
        self.assertIsNone(boundary["availableMargin"])

    def test_q36_bidirectional_cached_fail_closed_and_ledger_modes(self):
        section = self.report["q36Bidirectional"]
        cached = section["cachedScenario"]
        self.assertFalse(cached["holdBothAllowed"])
        self.assertNotEqual(cached["decision"]["selectedAction"], "hold_both")
        self.assertIn("existing_expectancy_unverified", cached["decision"]["reasons"])
        self.assertIn("candidate_expectancy_unverified", cached["decision"]["reasons"])
        fixture = section["offlineFixture"]
        self.assertTrue(fixture["decision"]["holdBothAllowed"])
        self.assertEqual(fixture["decision"]["selectedAction"], "hold_both")
        self.assertFalse(fixture["duplicateSignalDecision"]["holdBothAllowed"])
        self.assertIn(
            "duplicate_signal",
            fixture["duplicateSignalDecision"]["reasons"],
        )
        ledger = section["executionLedger"]
        self.assertTrue(ledger["offlineOnly"])
        self.assertFalse(ledger["accountDataVerified"])
        self.assertEqual(len(ledger["hedgeMode"]["positions"]), 2)
        self.assertEqual(
            {
                (row["symbol"], row["side"], row["strategyId"])
                for row in ledger["hedgeMode"]["positions"]
            },
            {
                ("BTC", "long", "fixture-long"),
                ("BTC", "short", "fixture-short"),
            },
        )
        self.assertTrue(ledger["hedgeMode"]["newRiskAllowed"])
        self.assertEqual(ledger["hedgeMode"]["riskBlockers"], [])
        post_long = ledger["hedgeMode"]["postLongReconciliation"]
        post_both = ledger["hedgeMode"]["postBothReconciliation"]
        self.assertTrue(post_long["reconciled"])
        self.assertTrue(post_long["complete"]["orders"])
        self.assertTrue(post_both["reconciled"])
        self.assertEqual(
            post_both["reconciledPositionRevision"],
            2,
        )
        self.assertTrue(ledger["netMode"]["oppositeNewRiskBlocked"])
        self.assertTrue(ledger["netMode"]["postLongReconciliation"]["reconciled"])
        self.assertEqual(len(ledger["netMode"]["positions"]), 1)

    def test_q37_batching_cached_evidence_gate_and_three_batch_fixture(self):
        section = self.report["q37Batching"]
        cached = section["cachedMarketPlan"]
        self.assertFalse(cached["decision"]["allowed"])
        self.assertEqual(cached["decision"]["reasons"], ["unverified_evidence"])
        self.assertEqual(cached["plan"]["maxBatches"], 3)
        fixture = section["offlineFixtureFlow"]
        self.assertEqual(len(fixture["entries"]), 3)
        self.assertTrue(all(item["decision"]["allowed"] for item in fixture["entries"]))
        self.assertEqual(
            [item["decision"]["action"] for item in fixture["entries"]],
            ["entry", "add", "add"],
        )
        self.assertTrue(fixture["partialTakeProfit"]["allowed"])
        self.assertLess(
            fixture["partialTakeProfit"]["remainingQuantity"],
            fixture["entries"][-1]["decision"]["stateAfter"]["quantity"],
        )
        self.assertTrue(fixture["derisk"]["allowed"])
        self.assertTrue(fixture["close"]["allowed"])
        self.assertTrue(fixture["close"]["stateAfter"]["closed"])
        self.assertEqual(fixture["close"]["stateAfter"]["plannedRiskUsdt"], 0.0)
        fourth = fixture["guardCases"]["fourthBatch"]
        self.assertFalse(fourth["allowed"])
        self.assertIn("maximum_three_batches", fourth["reasons"])
        averaging = fixture["guardCases"]["averagingDown"]
        self.assertFalse(averaging["allowed"])
        self.assertTrue(averaging["averagingDown"])
        self.assertIn("averaging_down_forbidden", averaging["reasons"])

    def test_q38_risk_sizing_fails_closed_on_unknown_exchange_fields(self):
        section = self.report["q38RiskSizing"]
        cached = section["cachedFailClosed"]
        self.assertTrue(cached["allRejected"])
        self.assertEqual(set(cached["products"]), {"BTC", "QQQ", "SPY", "XAU"})
        for symbol, item in cached["products"].items():
            self.assertFalse(item["decision"]["approved"])
            self.assertEqual(item["failClosedPlaceholders"]["availableMarginUsdt"], 0.0)
            self.assertTrue(
                all(value is None for value in item["unknownExchangeFields"].values())
            )
            formula = item["decision"]["formulaRequestedNotionalUsdt"]
            expected = 1.0 / (
                item["input"]["stop_rate"] + item["input"]["round_trip_cost_rate"]
            )
            self.assertAlmostEqual(formula, expected)
            self.assertIn("below_minimum_order", item["decision"]["reasons"])
        fixture = section["offlineFixture"]
        for symbol, item in fixture["products"].items():
            decision = item["decision"]
            self.assertTrue(decision["approved"], symbol)
            self.assertLessEqual(decision["plannedStopRiskUsdt"], 1.0 + 1e-9)
            self.assertLessEqual(decision["gapStressLossUsdt"], 1.0 + 1e-9)
            self.assertLessEqual(decision["exposureAfterUsdt"], 200.0 + 1e-9)

    def test_q39_risk_scenarios_use_four_exact_budgets(self):
        section = self.report["q39RiskScenarios"]
        self.assertEqual(section["riskFractions"], [0.0025, 0.005, 0.0075, 0.01])
        self.assertEqual(section["riskBudgetsUsdt"], [0.5, 1.0, 1.5, 2.0])
        self.assertEqual(section["initialCapitalUsdt"], 200.0)
        self.assertEqual(section["baselineRiskFraction"], 0.005)
        signal_count = section["sameSignalCount"]
        self.assertEqual(len(section["sameSignals"]), signal_count)
        self.assertEqual(len(set(section["sameSignals"])), signal_count)
        self.assertGreaterEqual(signal_count, 100)
        self.assertEqual(len(section["scenarios"]), 4)
        for scenario in section["scenarios"]:
            self.assertEqual(
                scenario["tradesTaken"] + scenario["tradesSkipped"],
                signal_count,
            )
            self.assertAlmostEqual(
                scenario["finalEquityUsdt"],
                200.0 + scenario["totalNetPnlUsdt"],
            )
            self.assertGreaterEqual(scenario["maxDrawdownUsdt"], 0.0)
        delta = dict(section["netDeltaVsBaselineUsdt"])
        self.assertAlmostEqual(delta[0.005], 0.0)
        self.assertAlmostEqual(
            delta[0.01],
            section["scenarios"][-1]["totalNetPnlUsdt"]
            - section["scenarios"][1]["totalNetPnlUsdt"],
        )

    def test_q40_capital_limits_and_boundary_violations(self):
        section = self.report["q40CapitalLimits"]
        policy = section["policy"]
        self.assertEqual(policy["capitalUsdt"], 200.0)
        self.assertEqual(policy["tradeRiskUsdt"], 1.0)
        self.assertEqual(policy["totalRiskUsdt"], 4.0)
        self.assertEqual(policy["productRiskUsdt"], 2.0)
        self.assertEqual(policy["correlatedGroupRiskUsdt"], 2.0)
        self.assertEqual(policy["grossExposureUsdt"], 200.0)
        self.assertEqual(policy["minimumCashBufferUsdt"], 60.0)
        half = section["cachedHalfRiskPortfolio"]
        self.assertTrue(half["evaluation"]["valid"])
        self.assertGreaterEqual(
            half["evaluation"]["metrics"]["availableCashBufferUsdt"],
            60.0,
        )
        self.assertTrue(section["cachedStricter140Portfolio"]["evaluation"]["valid"])
        base = section["cachedBaseRiskAllFour"]["evaluation"]
        self.assertFalse(base["valid"])
        self.assertEqual(
            [item["code"] for item in base["violations"]],
            ["cash_buffer"],
        )
        admission = section["cachedAdmissionProbe"]["decision"]
        self.assertFalse(admission["allowed"])
        self.assertEqual(admission["reasons"], ["cash_buffer"])
        cases = section["offlineBoundaryFixtures"]["cases"]
        expected = {
            "gross200AtLeverage1CashBufferViolation": ["cash_buffer"],
            "gross200AtLeverage2Valid": [],
            "correlatedGroupExceeded": ["correlated_group_risk"],
            "productRiskExceeded": ["product_risk"],
            "totalRiskExceeded": ["total_risk"],
            "tradeRiskExceeded": ["trade_risk"],
            "optionalNetLimitExceeded": ["net_exposure"],
        }
        for name, codes in expected.items():
            self.assertEqual(
                [item["code"] for item in cases[name]["violations"]],
                codes,
                name,
            )
            self.assertEqual(cases[name]["valid"], not codes, name)

    def test_q41_circuit_breakers_thresholds_faults_and_cached_curve(self):
        section = self.report["q41CircuitBreakers"]
        thresholds = section["thresholds"]
        self.assertEqual(thresholds["dailyLossPausePct"], 1.5)
        self.assertEqual(thresholds["weeklyLossPausePct"], 3.0)
        self.assertEqual(thresholds["drawdownRiskReductionPct"], 5.0)
        self.assertEqual(thresholds["drawdownOpenHaltPct"], 8.0)
        self.assertEqual(thresholds["drawdownProtectPct"], 10.0)
        self.assertEqual(thresholds["riskReductionMultiplier"], 0.5)
        self.assertEqual(len(thresholds["operationalFaults"]), 8)
        self.assertEqual(len(thresholds["severeOperationalFaults"]), 6)
        curve = section["cachedHypotheticalEquityCurve"]
        self.assertTrue(curve["notLiveAccountEquity"])
        self.assertFalse(curve["circuitBreakersAppliedToCurve"])
        self.assertEqual(curve["evaluatedPoints"], 176)
        self.assertEqual(curve["previousEndLevel"], "protected")
        self.assertGreaterEqual(curve["maxDrawdownPct"], 10.0)
        self.assertTrue(
            any(item["level"] == "protected" for item in curve["transitions"])
        )
        cases = section["offlineThresholdFixtures"]["cases"]
        expected = {
            "normal": ("normal", True, 1.0),
            "drawdown5RiskReduced": ("risk_reduced", True, 0.5),
            "dailyLoss1_5Paused": ("daily_paused", False, 1.0),
            "weeklyLoss3Paused": ("weekly_paused", False, 1.0),
            "drawdown8OpenHalted": ("open_halted", False, 0.5),
            "drawdown10Protected": ("protected", False, 0.5),
        }
        for name, (level, allow_new, multiplier) in expected.items():
            decision = cases[name]
            self.assertEqual(decision["level"], level, name)
            self.assertEqual(decision["allowNewRisk"], allow_new, name)
            self.assertEqual(decision["riskMultiplier"], multiplier, name)
            self.assertTrue(decision["allowReduce"])
            self.assertTrue(decision["allowClose"])
        faults = section["offlineOperationalFaultFixtures"]["cases"]
        self.assertEqual(set(faults), set(runner.model.OPERATIONAL_FAULTS))
        for name, decision in faults.items():
            self.assertEqual(decision["level"], "protected", name)
            self.assertFalse(decision["allowNewRisk"], name)
            self.assertTrue(decision["reduceOnlyMode"], name)
            self.assertTrue(decision["manualReviewRequired"], name)
        latch = section["offlineLatchFixtures"]
        self.assertTrue(latch["stillLatchedWithoutManualReset"]["latched"])
        reset = latch["manuallyResetOfflineFixture"]
        self.assertTrue(reset["manualResetPerformed"])
        self.assertFalse(reset["latched"])
        self.assertEqual(reset["level"], "risk_reduced")

    def test_q42_dynamic_exits_compare_all_eight_families_on_cached_bars(self):
        section = self.report["q42DynamicExits"]
        self.assertEqual(
            section["families"],
            [
                "fixed_stop",
                "atr_stop",
                "support_resistance_failure",
                "trailing_take_profit",
                "partial_take_profit",
                "time_exit",
                "market_regime_change",
                "signal_decay",
            ],
        )
        self.assertTrue(section["sameEntries"])
        self.assertTrue(section["sameSizing"])
        self.assertTrue(section["sameCostModel"])
        self.assertTrue(section["sameFundingSchedule"])
        summary = section["inputSummary"]
        self.assertEqual(summary["tradeCount"], 16)
        self.assertGreater(summary["bySide"]["long"], 0)
        self.assertGreater(summary["bySide"]["short"], 0)
        self.assertEqual(len(section["variants"]), 8)
        for family, result in section["variants"].items():
            self.assertEqual(result["tradeCount"], 16, family)
            self.assertFalse(result["stopWidened"], family)
            self.assertEqual(len(result["trades"]), 16, family)
        partial = section["variants"]["partial_take_profit"]
        self.assertGreater(partial["tradeCountWithMultipleFills"], 0)
        support = section["variants"]["support_resistance_failure"]["exitReasons"]
        self.assertTrue(
            support.get("support_failure", 0) > 0
            or support.get("resistance_failure", 0) > 0
        )
        self.assertEqual(
            section["variants"]["time_exit"]["exitReasons"],
            {"time_exit": 16},
        )
        self.assertGreater(
            section["variants"]["signal_decay"]["exitReasons"].get(
                "signal_decay",
                0,
            ),
            0,
        )

    def test_q43_queue_cached_rejections_and_fixture_displacement(self):
        section = self.report["q43OpportunityQueue"]
        cached = section["cachedCandidates"]
        self.assertEqual(cached["selectedCount"], 0)
        self.assertEqual(cached["rejectedCount"], 8)
        self.assertIsNone(cached["currentRegime"])
        self.assertEqual(
            cached["currentRegimeAuthority"],
            "unavailable_from_cached_frames",
        )
        self.assertEqual(len(cached["opportunities"]), 8)
        self.assertTrue(
            all(
                not opportunity["executable"]
                and not opportunity["evidenceVerified"]
                and not opportunity["dataFresh"]
                for opportunity in cached["opportunities"]
            )
        )
        for record in cached["decision"]["rejected"]:
            self.assertEqual(record["status"], "rejected")
            self.assertIn("not_executable", record["reasons"])
            self.assertIn("data_not_fresh", record["reasons"])
            self.assertIn("evidence_unverified", record["reasons"])
            self.assertIn("current_regime_unknown", record["reasons"])
        fixture = section["offlineFixture"]["decision"]
        self.assertEqual(fixture["currentRegime"], "trend")
        self.assertEqual(
            [item["opportunityId"] for item in fixture["selected"]],
            ["fixture-high"],
        )
        self.assertEqual(
            [item["opportunityId"] for item in fixture["displaced"]],
            ["fixture-low"],
        )
        self.assertIn("cash_buffer", fixture["displaced"][0]["reasons"])
        self.assertEqual(
            [item["opportunityId"] for item in fixture["rejected"]],
            ["fixture-unverified"],
        )
        self.assertIn("not_executable", fixture["rejected"][0]["reasons"])

    def test_q44_promotion_fails_closed_without_formal_evidence(self):
        section = self.report["q44Promotion"]
        self.assertEqual(section["requestedStage"], "L5")
        self.assertIsNone(section["highestStage"])
        self.assertFalse(section["approved"])
        self.assertFalse(section["formalEvidencePresent"])
        self.assertFalse(section["roundThreePromotion"])
        self.assertEqual(section["roundThreePromotedCandidates"], [])
        assessment = section["cachedEvidenceAssessment"]
        self.assertIsNone(assessment["highestStage"])
        self.assertEqual(assessment["highestRank"], -1)
        self.assertFalse(assessment["approvedForRequestedStage"])
        self.assertFalse(assessment["proofHashesVerified"])
        self.assertFalse(assessment["datesOrdered"])
        self.assertTrue(all(not stage["passed"] for stage in assessment["stages"]))
        self.assertEqual(len(section["requiredStages"]), 6)
        self.assertEqual(len(section["reviewGates"]), 10)
        self_check = section["evaluatorSelfCheckFixture"]
        self.assertTrue(self_check["notPromotionEvidence"])
        self.assertTrue(self_check["allSixStagesPassed"])
        self.assertEqual(self_check["highestStage"], "L5")
        self.assertTrue(self_check["tenReviewGatesPassed"])
        self.assertTrue(self_check["proofHashesVerified"])
        self.assertTrue(self_check["datesOrdered"])

    def test_q45_audit_fixture_is_explicit_and_real_exchange_data_stays_null(self):
        section = self.report["q45Audit"]
        actual = section["actualExchangeAccount"]
        self.assertFalse(actual["available"])
        self.assertFalse(actual["verified"])
        self.assertIsNone(actual["source"])
        self.assertIsNone(actual["account"])
        self.assertIsNone(actual["metrics"])
        self.assertIsNone(actual["strategies"])
        self.assertFalse(actual["riskAllowed"])
        fixture = section["offlineSimulatorFixture"]
        self.assertTrue(fixture["notLiveEvidence"])
        self.assertEqual(fixture["fixtureMode"], "deterministic_simulator")
        audit = fixture["audit"]
        self.assertEqual(audit["status"], "PASSED")
        self.assertTrue(audit["dataComplete"])
        self.assertTrue(audit["riskAllowed"])
        self.assertEqual(audit["account"]["tradingNet"], 40.2)
        self.assertEqual(audit["attribution"]["unexplainedDifference"], 0.0)
        self.assertFalse(
            audit["slippage"]["actualNetDeductsReferenceSlippageAgain"]
        )
        self.assertTrue(audit["slippage"]["doubleDeductionInvariant"])
        missing = section["missingSourceFailClosedFixture"]
        self.assertEqual(missing["status"], "BLOCKED")
        self.assertFalse(missing["dataComplete"])
        self.assertFalse(missing["riskAllowed"])
        self.assertIn("missing_source:positions", missing["riskBlockers"])
        self.assertTrue(missing["unrealizedPnlNull"])
        boundary = section["executionLedgerBoundary"]
        self.assertEqual(boundary["schemaVersion"], "v12.round4.execution-ledger.v2")
        self.assertFalse(boundary["newRiskAllowed"])
        self.assertIn("missing_exchange_snapshot", boundary["riskBlockers"])
        self.assertIsNone(boundary["availableMargin"])

    def test_q46_compounding_uses_settled_pnl_and_preserves_caps(self):
        section = self.report["q46Compounding"]
        self.assertEqual(
            section["scope"],
            "offline_reconciled_simulation_fixture_not_exchange_verified",
        )
        self.assertFalse(section["inputs"]["exchangeReconciliationAvailable"])
        self.assertEqual(
            section["inputs"]["reconciliationSource"],
            "deterministic_independent_path_histories_for_offline_fixture",
        )
        self.assertTrue(section["inputs"]["separateFixedAndCompoundReconciliations"])
        self.assertEqual(section["policy"]["initialCapitalUsdt"], 200.0)
        self.assertEqual(section["policy"]["riskFraction"], 0.005)
        self.assertEqual(section["policy"]["configuredLeverage"], 1.0)
        self.assertEqual(section["policy"]["maximumLeverage"], 1.0)
        self.assertFalse(section["policy"]["liveMode"])
        fixed = section["fixedPath"]
        compound = section["compoundPath"]
        self.assertAlmostEqual(fixed["finalRiskBasisUsdt"], 200.0)
        self.assertAlmostEqual(
            compound["finalRiskBasisUsdt"],
            compound["finalRealizedEquityUsdt"],
        )
        self.assertEqual(fixed["decisionCount"], 176)
        self.assertEqual(compound["decisionCount"], 176)
        self.assertLessEqual(fixed["maximumRiskBudgetUsdt"], 1.0 + 1e-9)
        self.assertLessEqual(compound["maximumRiskBudgetUsdt"], 1.0 + 1e-9)
        self.assertTrue(fixed["allCapsPreserved"])
        self.assertTrue(compound["allCapsPreserved"])
        self.assertTrue(fixed["leverageUnchanged"])
        self.assertTrue(compound["leverageUnchanged"])
        self.assertTrue(section["settledPnlOnlyForNextRisk"])
        self.assertTrue(section["unrealizedPnlExcluded"])
        self.assertTrue(section["depositsExcluded"])
        self.assertTrue(section["reconciledRiskBasisOnly"])
        self.assertTrue(section["allReconciliationsClean"])
        self.assertTrue(section["drawdownCircuitApplied"])
        self.assertTrue(section["leverageUnchanged"])
        self.assertTrue(section["capsPreserved"])
        placeholders = section["inputs"]["unrealizedAndDepositPlaceholders"]
        self.assertFalse(placeholders["exchangeValuesKnown"])
        self.assertEqual(placeholders["unrealizedPnlUsdt"], 0.0)
        self.assertEqual(placeholders["netDepositUsdt"], 0.0)
        guard = section["liveExpansionGuardFixture"]
        self.assertTrue(guard["liveMode"])
        self.assertTrue(guard["automaticExpansionBlocked"])
        self.assertAlmostEqual(guard["automaticRiskBudgetCapUsdt"], 1.0)
        self.assertAlmostEqual(
            section["compoundMinusFixedFinalEquityUsdt"],
            compound["finalRealizedEquityUsdt"]
            - fixed["finalRealizedEquityUsdt"],
        )
        failed = section["exchangeFailClosedScenario"]
        self.assertEqual(failed["reconciliationStatus"], "unknown")
        self.assertFalse(failed["allReconciliationsClean"])
        self.assertEqual(failed["tradesTaken"], 0)
        self.assertEqual(failed["fixedTradesTaken"], 0)
        self.assertEqual(failed["compoundTradesTaken"], 0)
        self.assertEqual(
            failed["compoundPath"]["reasonCounts"],
            {"reconciliation_unknown": 176},
        )
        self.assertEqual(
            failed["fixedPath"]["reasonCounts"],
            {"reconciliation_unknown": 176},
        )
        self.assertTrue(
            section["ignoredFlowBoundaryFixture"][
                "ignoredFlowsDidNotChangeRiskBasis"
            ]
        )
        self.assertTrue(section["provenance"]["notLiveEvidence"])
        self.assertFalse(section["provenance"]["exchangeReconciliationVerified"])

    def test_report_build_is_deterministic(self):
        second = runner.study(
            self.frames,
            self.audit,
            self.round_three,
            frames_file_sha256=self.frames_file_sha,
            round_three_file_sha256=self.round_three_sha,
        )
        self.assertEqual(runner.encode(self.report), runner.encode(second))

    def test_round_three_manifest_tampering_fails_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            copied_report = folder / "round-three.json"
            copied_report.write_bytes(self.round_three_path.read_bytes())
            source_manifest = (
                self.round_three_path.parent / self.round_three["manifest"]
            )
            target_manifest = folder / self.round_three["manifest"]
            target_manifest.parent.mkdir(parents=True)
            manifest = json.loads(source_manifest.read_bytes())
            manifest["promotion"] = True
            target_manifest.write_bytes(runner.encode(manifest))
            target_manifest.with_name("report.json").write_bytes(
                copied_report.read_bytes()
            )
            with self.assertRaisesRegex(
                ValueError,
                "manifest promotion must be false",
            ):
                runner._load_round_three(
                    copied_report,
                    self.frames_file_sha,
                    self.audit,
                )

    def test_publish_creates_immutable_archive_and_reuses_verified_run(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            report = runner.publish(
                folder=folder,
                frames_path=self.frames_path,
                round_three_path=self.round_three_path,
            )
            uid = report["id"]
            run = folder / "round4" / "runs" / uid
            manifest_path = run / "manifest.json"
            report_path = run / "report.json"
            root_report_path = folder / "round-four.json"
            self.assertTrue(manifest_path.is_file())
            self.assertTrue(report_path.is_file())
            self.assertTrue(root_report_path.is_file())
            manifest = json.loads(manifest_path.read_bytes())
            self.assertTrue(manifest["immutable"])
            self.assertEqual(manifest["schemaVersion"], runner.SCHEMA_VERSION)
            self.assertEqual(
                manifest["ledgerSchemaVersion"],
                "v12.round4.execution-ledger.v2",
            )
            self.assertEqual(manifest["id"], uid)
            self.assertEqual(manifest["fingerprint"], uid)
            self.assertEqual(manifest["permissions"], runner.PERMISSIONS)
            self.assertFalse(manifest["promotion"])
            self.assertEqual(
                manifest["hashes"]["report.json"],
                runner.digest(report_path.read_bytes()),
            )
            self.assertEqual(
                manifest["round4Sources"],
                {
                    name: runner.digest((QUANT / name).read_bytes())
                    for name in runner.ROUND4_SOURCE_FILES
                },
            )
            self.assertEqual(
                manifest["identity"],
                runner.experiment_identity(
                    self.audit,
                    self.frames_file_sha,
                    self.round_three,
                    self.round_three_sha,
                ),
            )
            self.assertEqual(
                manifest["identity"]["round4Sources"],
                manifest["round4Sources"],
            )
            self.assertEqual(root_report_path.read_bytes(), report_path.read_bytes())
            self.assertEqual(report["manifest"], f"round4/runs/{uid}/manifest.json")
            report_bytes_before = report_path.read_bytes()
            manifest_bytes_before = manifest_path.read_bytes()
            with patch.object(
                runner,
                "study",
                side_effect=AssertionError("verified archive should be reused"),
            ):
                second = runner.publish(
                    folder=folder,
                    frames_path=self.frames_path,
                    round_three_path=self.round_three_path,
                )
            self.assertEqual(second["id"], uid)
            self.assertEqual(report_path.read_bytes(), report_bytes_before)
            self.assertEqual(manifest_path.read_bytes(), manifest_bytes_before)
            tampered = json.loads(report_path.read_bytes())
            tampered["promotion"] = True
            report_path.write_bytes(runner.encode(tampered))
            with self.assertRaisesRegex(ValueError, "archived report hash mismatch"):
                runner.publish(
                    folder=folder,
                    frames_path=self.frames_path,
                    round_three_path=self.round_three_path,
                )

    def test_cli_writes_only_requested_temporary_folder(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            completed = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(QUANT / "round4_12.py"),
                    "--folder",
                    str(folder),
                    "--frames",
                    str(self.frames_path),
                    "--round-three",
                    str(self.round_three_path),
                ],
                cwd=str(ROOT),
                capture_output=True,
                text=True,
                encoding="utf-8",
                timeout=30,
                check=False,
            )
            self.assertEqual(completed.returncode, 0, completed.stderr)
            self.assertIn("offline False", completed.stdout)
            root_report = json.loads((folder / "round-four.json").read_bytes())
            self.assertEqual(root_report["mode"], "offline")
            self.assertFalse(root_report["promotion"])
            self.assertEqual(
                list((folder / "round4" / "runs").iterdir()),
                [folder / "round4" / "runs" / root_report["id"]],
            )


if __name__ == "__main__":
    unittest.main()
