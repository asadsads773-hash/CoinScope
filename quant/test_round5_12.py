"""Integration, dependency-validation, and archive tests for V12 round-five."""
from __future__ import annotations

import json
import math
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import urllib.request


ROOT = Path(__file__).resolve().parents[1]
QUANT = Path(__file__).resolve().parent
if str(QUANT) not in sys.path:
    sys.path.insert(0, str(QUANT))

import round5_12 as runner


REQUIRED_REPORT_KEYS = {
    "schemaVersion",
    "version",
    "round",
    "mode",
    "permissions",
    "promotion",
    "connectionAttemptedByRunner",
    "data",
    "summary",
    "limitations",
    "q47Workbench",
    "q48AutoTrading",
    "q49StrategyDetail",
    "q50DecisionTrace",
    "q51ChartLayers",
    "q52IncomeCenter",
    "q53AiResearch",
    "q54OperatingReports",
    "q55Notifications",
    "q56RiskControls",
    "q57ServerHealth",
    "q58VisualSystem",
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


def _walk_keys(value):
    if isinstance(value, dict):
        for key, item in value.items():
            yield key
            yield from _walk_keys(item)
    elif isinstance(value, list):
        for item in value:
            yield from _walk_keys(item)


class RoundFiveRunnerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.frames_path = runner.DEFAULT / "round2" / "frames.json"
        cls.round_two_path = runner.DEFAULT / "round-two.json"
        cls.round_three_path = runner.DEFAULT / "round-three.json"
        cls.round_four_path = runner.DEFAULT / "round-four.json"
        cls.local_status_path = runner.DEFAULT_LOCAL_STATUS
        cls.frames_file_sha = runner.digest(cls.frames_path.read_bytes())
        cls.frames, cls.audit = runner.load_frames(cls.frames_path)
        cls.round_two, cls.round_two_meta = runner._load_round_two(
            cls.round_two_path,
            frames_file_sha256=cls.frames_file_sha,
            audit=cls.audit,
        )
        cls.round_three, cls.round_three_meta = runner._load_round_three(
            cls.round_three_path,
            frames_file_sha256=cls.frames_file_sha,
            audit=cls.audit,
        )
        cls.round_four, cls.round_four_meta = runner._load_round_four(
            cls.round_four_path,
            frames_file_sha256=cls.frames_file_sha,
            audit=cls.audit,
            round_three_file_sha256=cls.round_three_meta["fileSha256"],
        )
        cls.local_status, cls.local_status_meta = runner._load_local_status(
            cls.local_status_path
        )
        cls.report = runner.study(
            cls.frames,
            cls.audit,
            cls.round_two,
            cls.round_three,
            cls.round_four,
            cls.local_status,
            frames_file_sha256=cls.frames_file_sha,
            round_two_meta=cls.round_two_meta,
            round_three_meta=cls.round_three_meta,
            round_four_meta=cls.round_four_meta,
            local_status_meta=cls.local_status_meta,
        )

    def test_report_contract_and_offline_boundary(self):
        self.assertEqual(REQUIRED_REPORT_KEYS - set(self.report), set())
        self.assertEqual(self.report["schemaVersion"], "V12.5-round5-1")
        self.assertEqual(self.report["version"], "V12.5")
        self.assertEqual(self.report["round"], 5)
        self.assertEqual(self.report["mode"], "offline")
        self.assertEqual(self.report["permissions"], runner.PERMISSIONS)
        self.assertTrue(all(value is False for value in self.report["permissions"].values()))
        self.assertTrue(all(value is False for value in (
            runner.PERMISSIONS["live"],
            runner.PERMISSIONS["orders"],
            runner.PERMISSIONS["aiOverride"],
            runner.PERMISSIONS["network"],
            runner.PERMISSIONS["database"],
            runner.PERMISSIONS["server"],
            runner.PERMISSIONS["externalNotifications"],
            runner.PERMISSIONS["riskExecution"],
        )))
        self.assertIs(self.report["promotion"], False)
        self.assertIs(self.report["summary"]["promotion"], False)
        self.assertIs(self.report["connectionAttemptedByRunner"], False)
        self.assertEqual(self.report["summary"]["promoted"], [])
        self.assertIs(self.report["summary"]["operationalCompliance"], False)
        self.assertIs(self.report["summary"]["liveOperationalVerified"], False)
        self.assertIs(self.report["summary"]["offlineFixturesAreLiveEvidence"], False)
        self.assertEqual(
            self.report["summary"]["items"],
            [f"Q{item}" for item in range(47, 59)],
        )
        data = self.report["data"]
        self.assertTrue(data["verifiedFrames"])
        self.assertEqual(data["framesFileSha256"], self.frames_file_sha)
        self.assertEqual(data["framesSha256"], self.audit["sha256"])
        self.assertEqual(data["baseSha256"], self.audit["baseSha256"])
        boundary = data["accountBoundary"]
        self.assertFalse(boundary["exchangeAccountVerified"])
        self.assertFalse(boundary["accountPositionsVerified"])
        self.assertFalse(boundary["accountBalancesVerified"])
        self.assertFalse(boundary["demoAccountVerified"])
        self.assertFalse(boundary["shadowRuntimeVerified"])
        self.assertIsNone(boundary["equityUsdt"])
        self.assertFalse(data["networkAccessAttempted"])
        self.assertFalse(data["databaseAccessAttempted"])
        self.assertFalse(data["serverAccessAttempted"])
        self.assertFalse(data["liveTradingAttempted"])
        _walk_numbers(json.loads(runner.encode(self.report)))

    def test_all_round5_sources_are_hashed_in_identity(self):
        hashes = runner.code_hashes()
        self.assertEqual(
            set(runner.ROUND5_SOURCE_FILES),
            {"round5_12.py", "round5_model12.py"},
        )
        for name in runner.CODE_FILES:
            self.assertEqual(
                hashes[name],
                runner.digest((QUANT / name).read_bytes()),
            )
        identity = runner.experiment_identity(
            audit=self.audit,
            frames_file_sha256=self.frames_file_sha,
            round_two_meta=self.round_two_meta,
            round_three_meta=self.round_three_meta,
            round_four_meta=self.round_four_meta,
            local_status_meta=self.local_status_meta,
        )
        self.assertEqual(
            identity["round5Sources"],
            {name: hashes[name] for name in runner.ROUND5_SOURCE_FILES},
        )
        self.assertEqual(identity["code"], hashes)
        self.assertEqual(identity["mode"], "offline")
        self.assertEqual(identity["permissions"], runner.PERMISSIONS)
        self.assertEqual(identity["input"]["frames"]["fileSha256"], self.frames_file_sha)
        self.assertEqual(identity["input"]["roundTwo"]["id"], self.round_two["id"])
        self.assertEqual(identity["input"]["roundThree"]["id"], self.round_three["id"])
        self.assertEqual(identity["input"]["roundFour"]["id"], self.round_four["id"])

    def test_q47_workbench_exposes_fixture_coverage_and_unknown_live_fields(self):
        section = self.report["q47Workbench"]
        self.assertEqual(section["fixtureCoverage"]["panelCount"], 12)
        self.assertTrue(section["fixtureCoverage"]["allRequiredAvailable"])
        self.assertEqual(section["currentDataAvailability"]["availableCount"], 6)
        self.assertFalse(section["currentDataAvailability"]["allRequiredAvailable"])
        self.assertEqual(len(section["currentUiDisplay"]), 12)
        self.assertEqual(section["currentUiSummary"]["presentPanelCount"], 5)
        self.assertEqual(section["currentUiSummary"]["completePanelCount"], 0)
        self.assertIn("does not describe whether", section["currentAvailabilityMeaning"])
        self.assertEqual(len(section["fixtureState"]["markets"]), 4)
        self.assertEqual(len(section["fixtureState"]["decisions"]), 8)
        self.assertTrue(section["fixtureState"]["serviceStatus"]["dataAgeSeconds"] > 0)
        self.assertEqual(section["fixtureState"]["environment"]["active"], "demo")
        self.assertIn("exchangeEquity", section["liveUnknownFields"])
        self.assertIn("runtimeRiskEvents", section["liveUnknownFields"])
        self.assertGreater(len(section["productionGaps"]), 0)

    def test_q48_environment_switch_never_starts_strategy_and_real_is_gated(self):
        section = self.report["q48AutoTrading"]
        self.assertEqual(section["defaultEnvironment"], "demo")
        self.assertEqual(section["environmentCount"], 3)
        self.assertTrue(section["switchNeverStartsStrategy"])
        self.assertTrue(section["switchNeverChangesRunningSessions"])
        self.assertTrue(section["explicitStartSeparate"])
        scenarios = {item["name"]: item["decision"] for item in section["switchScenarios"]}
        self.assertTrue(scenarios["defaultDemo"]["allowed"])
        self.assertFalse(scenarios["defaultDemo"]["switched"])
        self.assertTrue(scenarios["demoToShadow"]["switched"])
        self.assertFalse(scenarios["demoToRealWithoutAuthorization"]["allowed"])
        self.assertIn(
            "real_independent_authorization_required",
            scenarios["demoToRealWithoutAuthorization"]["reasons"],
        )
        self.assertTrue(scenarios["demoToRealWithIndependentAuthorization"]["allowed"])
        for decision in scenarios.values():
            self.assertFalse(decision["autoStarted"])
            self.assertEqual(decision["startedStrategyIds"], [])
            self.assertEqual(decision["stoppedStrategyIds"], [])
            self.assertEqual(decision["sessionIdsBefore"], ["fixture-demo-session-1"])
            self.assertEqual(decision["sessionIdsAfter"], ["fixture-demo-session-1"])
        self.assertFalse(section["isolation"]["shadowCanSendExchangeOrders"])
        self.assertFalse(section["isolation"]["demoCanSendRealOrders"])
        self.assertTrue(section["isolation"]["realRequiresIndependentAuthorization"])

    def test_q49_strategy_detail_hook_provenance(self):
        section = self.report["q49StrategyDetail"]
        strategy = section["cachedStrategy"]
        self.assertEqual(strategy["strategyId"], "strategy:4h-region-legacy")
        self.assertEqual(strategy["version"], "V12.2/legacy")
        self.assertIn("backtest", strategy)
        self.assertIn("outOfSample", strategy)
        self.assertIsNone(strategy["shadow"])
        self.assertIsNone(strategy["demo"])
        self.assertIsNone(strategy["live"])
        self.assertFalse(strategy["promotionRecord"]["approved"])
        self.assertEqual(len(strategy["eliminationRecords"]), 1)
        trace = section["orderTraceFixture"]["trace"]
        self.assertTrue(trace["traceable"])
        self.assertEqual(trace["strategyId"], strategy["strategyId"])
        self.assertEqual(trace["version"], strategy["version"])
        self.assertEqual(trace["definitionDigest"], strategy["definitionDigest"])
        self.assertEqual(trace["evidenceDigest"], strategy["evidenceDigest"])
        self.assertTrue(all(item["rejected"] for item in section["invalidTraceFixtures"]))
        self.assertTrue(section["versionSensitivity"]["definitionDigestChangesWithVersion"])
        self.assertTrue(section["versionSensitivity"]["evidenceDigestChangesWithEvidence"])
        self.assertFalse(section["liveOrderEvidenceAvailable"])

    def test_q50_decision_trace_has_trade_wait_reject_and_recompute(self):
        section = self.report["q50DecisionTrace"]
        fixtures = {item["name"]: item["trace"] for item in section["decisionFixtures"]}
        self.assertEqual(fixtures["trade"]["action"], "trade")
        self.assertEqual(fixtures["wait"]["action"], "wait")
        self.assertEqual(fixtures["reject"]["action"], "reject")
        self.assertEqual(
            fixtures["reject"]["failedChecks"],
            ["cost_coverage", "risk_budget"],
        )
        self.assertEqual(len(fixtures["trade"]["checks"]), 6)
        self.assertEqual(len(section["cachedRoundThreeDecisions"]), 8)
        self.assertTrue(all(item["action"] == "reject" for item in section["cachedRoundThreeDecisions"]))
        self.assertTrue(all(not item["rawChecksAvailable"] for item in section["cachedRoundThreeDecisions"]))
        self.assertEqual(section["cachedCostGateSummary"]["evaluated"], 8)
        self.assertEqual(section["cachedCostGateSummary"]["passedBothGates"], 0)
        self.assertTrue(section["historicalRecompute"]["matchesStoredTrace"])
        self.assertTrue(section["aiAdvisoryFixture"]["advisoryOnly"])
        self.assertTrue(section["aiAdvisoryFixture"]["decisionUnchanged"])
        self.assertFalse(section["dynamicTextPolicy"]["fixedNarrativeAllowed"])
        self.assertFalse(section["dynamicTextPolicy"]["aiMayGuessReasons"])
        self.assertFalse(section["liveDecisionHistoryAvailable"])

    def test_q51_chart_layers_have_evidence_defaults_and_clickback(self):
        section = self.report["q51ChartLayers"]
        matrix = section["matrix"]
        self.assertEqual(len(matrix["specs"]), 12)
        self.assertEqual(len(matrix["layers"]), 12)
        self.assertEqual(len(section["defaultEnabledLayers"]), 5)
        self.assertTrue(matrix["allMarkersCarryEvidence"])
        self.assertEqual(section["cachedMarkerCount"], 9)
        self.assertEqual(section["fixtureMarkerCount"], 3)
        self.assertEqual(section["cachedMarkerCount"] + section["fixtureMarkerCount"], 12)
        self.assertIn("ai_analysis_time", section["layersWithoutCachedEvidence"])
        clickbacks = section["clickbackFixtures"]
        self.assertEqual(clickbacks["actualFill"]["factorSnapshot"]["tradeId"], "cached:BTC:1791014400000:1")
        self.assertIsNotNone(clickbacks["actualFill"]["finalPnlUsdt"])
        self.assertEqual(
            clickbacks["actualFill"]["marker"]["fillClassification"],
            "historical_model_fill",
        )
        self.assertFalse(clickbacks["actualFill"]["marker"]["exchangeFill"])
        self.assertEqual(
            section["actualFillEvidenceBoundary"]["classification"],
            "historical_model_fill",
        )
        self.assertFalse(section["actualFillEvidenceBoundary"]["exchangeFill"])
        self.assertFalse(section["supportResistanceDerivation"]["usesPlanTriggerOrInvalidAsZone"])
        support = next(
            layer for layer in matrix["layers"]
            if layer["key"] == "support"
        )["markers"][0]
        resistance = next(
            layer for layer in matrix["layers"]
            if layer["key"] == "resistance"
        )["markers"][0]
        self.assertLess(support["zone"]["lower"], support["zone"]["center"])
        self.assertLess(support["zone"]["center"], support["zone"]["upper"])
        self.assertLess(resistance["zone"]["lower"], resistance["zone"]["center"])
        self.assertLess(resistance["zone"]["center"], resistance["zone"]["upper"])
        self.assertEqual(support["price"], support["zone"]["center"])
        self.assertEqual(resistance["price"], resistance["zone"]["center"])
        actual_fill_spec = next(
            item for item in matrix["specs"]
            if item["key"] == "actual_fill"
        )
        self.assertEqual(actual_fill_spec["label"], "模型历史成交")
        self.assertEqual(clickbacks["riskRejection"]["factorSnapshot"]["evidenceVerified"], False)
        self.assertFalse(section["liveTradeOverlayAvailable"])
        self.assertTrue(section["toggleFixture"]["withoutToggles"]["defaultOnly"])
        self.assertFalse(section["toggleFixture"]["custom"]["layers"]["support"])
        self.assertTrue(section["toggleFixture"]["custom"]["layers"]["ai_analysis_time"])

    def test_q52_income_center_boundaries_attribution_and_cached_evidence(self):
        section = self.report["q52IncomeCenter"]
        fixture = section["fixture"]
        self.assertEqual(len(fixture["periods"]), 5)
        self.assertAlmostEqual(fixture["periods"]["today"]["netPnlUsdt"], 1.18)
        self.assertAlmostEqual(fixture["periods"]["yesterday"]["netPnlUsdt"], 1.23)
        self.assertAlmostEqual(fixture["periods"]["week"]["netPnlUsdt"], 2.41)
        self.assertAlmostEqual(fixture["periods"]["month"]["netPnlUsdt"], 3.85)
        self.assertAlmostEqual(
            fixture["attribution"]["attributionResidualUsdt"],
            0.0,
            places=9,
        )
        self.assertEqual(set(fixture["attribution"]["byProduct"]), {"BTC", "XAU", "QQQ", "SPY"})
        self.assertEqual(
            set(fixture["periodAttribution"]),
            set(runner.model.INCOME_PERIODS),
        )
        self.assertEqual(
            set(fixture["periodAttribution"]["yesterday"]["byProduct"]),
            {"BTC", "XAU"},
        )
        self.assertEqual(
            set(fixture["periodAttribution"]["today"]["byProduct"]),
            {"QQQ", "SPY"},
        )
        self.assertEqual(section["cohortPolicy"]["fixtureAccountId"], "fixture-account-demo")
        self.assertEqual(section["cohortPolicy"]["fixtureEnvironment"], "demo")
        self.assertTrue(section["cohortPolicy"]["rejectsMixedAccounts"])
        self.assertTrue(section["cohortPolicy"]["rejectsMixedEnvironments"])
        self.assertEqual(fixture["accountId"], "fixture-account-demo")
        self.assertEqual(fixture["environment"], "demo")
        self.assertTrue(
            all(
                trade["accountId"] == "fixture-account-demo"
                and trade["environment"] == "demo"
                for trade in fixture["trades"]
            )
        )
        self.assertAlmostEqual(fixture["metrics"]["highestSingleTradeMarginUsdt"], 60.0)
        self.assertAlmostEqual(fixture["metrics"]["highestMarginUsedUsdt"], 95.0)
        self.assertAlmostEqual(fixture["metrics"]["maximumPortfolioRiskUsdt"], 1.5)
        self.assertAlmostEqual(fixture["metrics"]["riskBudgetUtilizationPct"], 37.5)
        self.assertEqual(len(fixture["calendar"]), 5)
        boundary = section["periodBoundaryFixture"]["boundaryTrade"]
        self.assertEqual(boundary["beijingDate"], "2026-12-16")
        self.assertEqual(boundary["utcDate"], "2026-12-15")
        self.assertEqual(boundary["settlementCycleStartUtc"], "2026-12-15T16:00:00Z")
        self.assertEqual(section["cachedQ45Attribution"]["totalNetUsdt"], 40.2)
        self.assertEqual(len(section["cachedQ45Attribution"]["rows"]), 3)
        self.assertTrue(section["cachedQ45Attribution"]["notLiveAccountEvidence"])
        self.assertTrue(section["modes"]["backtest"]["available"])
        self.assertTrue(section["modes"]["shadow"]["available"])
        self.assertFalse(section["modes"]["shadow"]["currentV12ShadowAvailable"])
        self.assertFalse(section["modes"]["demo"]["available"])
        self.assertFalse(section["modes"]["live"]["available"])
        self.assertGreater(len(section["requiredMetrics"]), 20)

    def test_q53_ai_research_keeps_actual_ai_tasks_empty_and_reasoning_private(self):
        section = self.report["q53AiResearch"]
        self.assertEqual(section["actualAiTasks"], [])
        self.assertFalse(section["actualAiState"]["providerConfigured"])
        self.assertFalse(section["actualAiState"]["executionEvidence"])
        self.assertEqual(section["actualAiState"]["calls"], 0)
        self.assertEqual(section["actualAiState"]["estimatedCostUsd"], 0.0)
        self.assertIsNone(section["actualAiState"]["serverCostUsd"])
        self.assertFalse(section["actualAiState"]["serverCostKnown"])
        task = section["cachedDeterministicResearchTask"]
        self.assertEqual(
            [item["stage"] for item in task["stages"]],
            list(runner.model.AI_RESEARCH_STAGES),
        )
        self.assertFalse(task["aiUsed"])
        self.assertEqual(task["apiCalls"], 0)
        self.assertIsNone(task["serverCostUsd"])
        self.assertFalse(task["executionTimestampsKnown"])
        self.assertFalse(task["internalReasoningExposed"])
        self.assertFalse(task["progressClaimed"])
        fixture = section["taskLedgerFixture"]
        self.assertEqual(len(fixture["stages"]), 7)
        self.assertEqual(fixture["status"], "completed")
        self.assertEqual(fixture["progressFraction"], 1.0)
        self.assertFalse(fixture["internalReasoningExposed"])
        self.assertEqual(
            runner.model.validate_ai_task(fixture)["taskDigest"],
            fixture["taskDigest"],
        )
        self.assertTrue(section["taskDigestReproducible"])
        chronology = section["fixtureChronology"]
        self.assertTrue(chronology["allStageTimestampsWithinReportAsOf"])
        self.assertTrue(chronology["monotonicChronology"])
        self.assertEqual(
            chronology["reportAsOfUtc"],
            "2026-12-17T00:00:00Z",
        )
        self.assertLessEqual(
            max(item["completedAt"] for item in chronology["stages"]),
            chronology["reportAsOfUtc"],
        )
        self.assertEqual(
            chronology["stages"][-1]["completedAt"],
            "2026-12-16T23:57:00Z",
        )
        rejection = section["validationRejections"]["plannedWithFailedStage"]
        self.assertTrue(rejection["rejected"])
        self.assertIn("planned task must keep every stage pending", rejection["error"])
        self.assertLessEqual(
            rejection["input"]["stages"][0]["failedAt"],
            chronology["reportAsOfUtc"],
        )
        self.assertEqual(rejection["input"]["status"], "planned")
        self.assertEqual(rejection["input"]["stages"][0]["status"], "failed")
        self.assertEqual(
            rejection["provenance"],
            "dynamic_validation_of_deterministic_offline_fixture",
        )
        normalized_keys = {
            re.sub(r"[^a-z]", "", str(key).lower())
            for key in _walk_keys(section)
        }
        self.assertEqual(
            normalized_keys & runner.model.AI_FORBIDDEN_REASONING_KEYS,
            set(),
        )

    def test_q54_operating_reports_use_beijing_0800_previous_days_and_weeks(self):
        section = self.report["q54OperatingReports"]
        self.assertEqual(section["dailyWindow"]["startUtc"], "2026-12-15T16:00:00Z")
        self.assertEqual(section["dailyWindow"]["endUtc"], "2026-12-16T16:00:00Z")
        self.assertEqual(section["dailyWindow"]["scheduledRunBeijing"], "2026-12-17T08:00:00+08:00")
        self.assertTrue(section["dailyWindow"]["onSchedule"])
        weekly_window = section["schedulePolicy"]["weeklyRunFixture"]["window"]
        self.assertEqual(weekly_window["startUtc"], "2026-12-13T16:00:00Z")
        self.assertEqual(weekly_window["endUtc"], "2026-12-20T16:00:00Z")
        self.assertTrue(weekly_window["onSchedule"])
        daily = section["dailyReportFixture"]
        weekly = section["weeklyReportFixture"]
        self.assertEqual(daily["tradeCount"], 2)
        self.assertAlmostEqual(daily["netPnlUsdt"], 1.23)
        self.assertTrue(daily["coverageComplete"])
        self.assertTrue(daily["complete"])
        self.assertTrue(daily["accountReconciled"])
        self.assertEqual(len(daily["abnormalFills"]), 1)
        self.assertEqual(len(daily["protectionTriggers"]), 1)
        self.assertEqual(len(daily["newFactors"]), 1)
        self.assertEqual(len(daily["failedExperiments"]), 1)
        self.assertEqual(len(daily["strategyHealth"]), 1)
        self.assertEqual(len(daily["followUpTasks"]), 1)
        self.assertFalse(daily["aiSupplement"]["used"])
        self.assertEqual(weekly["tradeCount"], 2)
        self.assertAlmostEqual(weekly["netPnlUsdt"], 0.49)
        self.assertTrue(weekly["scheduled"])
        self.assertTrue(weekly["coverageComplete"])
        self.assertTrue(section["coveragePolicy"]["requiresExplicitCoverageComplete"])
        self.assertTrue(section["coveragePolicy"]["duplicateTradeIdsRejected"])
        weekly_review = weekly["profitabilityReview"]
        self.assertFalse(weekly_review["profitabilityClaimed"])
        self.assertFalse(weekly_review["reviewComplete"])
        self.assertIsNone(weekly_review["drawdown"]["maxDrawdownUsdt"])
        self.assertFalse(weekly_review["fullCosts"]["complete"])
        self.assertIsNone(weekly_review["fullCosts"]["netTotalCostUsdt"])
        self.assertFalse(weekly_review["capitalOpportunity"]["available"])
        self.assertFalse(weekly_review["outOfSample"]["available"])
        self.assertFalse(weekly_review["concentration"]["available"])
        complete_review = section["weeklyProfitabilityCompleteFixture"]["profitabilityReview"]
        self.assertTrue(complete_review["reviewComplete"])
        self.assertTrue(complete_review["allComponentsAvailable"])
        self.assertTrue(complete_review["fullCosts"]["complete"])
        self.assertAlmostEqual(complete_review["fullCosts"]["netTotalCostUsdt"], 0.26)
        self.assertAlmostEqual(
            complete_review["fullCosts"]["netAfterFullCostsUsdt"],
            complete_review["grossPnlUsdt"] - 0.26,
        )
        self.assertTrue(complete_review["outOfSample"]["available"])
        self.assertAlmostEqual(complete_review["outOfSample"]["netPnlUsdt"], 0.21)
        self.assertTrue(complete_review["outOfSample"]["withinPlausibilityBounds"])
        self.assertAlmostEqual(
            complete_review["outOfSample"]["capitalUsdt"],
            200.0,
        )
        self.assertAlmostEqual(
            complete_review["outOfSample"]["elapsedDays"],
            7.0,
        )
        self.assertAlmostEqual(
            complete_review["outOfSample"]["maxAbsNetPnlUsdt"],
            200.0 * 10.0 * 7.0 / 365.0,
        )
        self.assertAlmostEqual(
            complete_review["concentration"]["maxProductRiskFraction"],
            0.25,
        )
        self.assertFalse(complete_review["profitabilityClaimed"])
        profitability_policy = section["profitabilityReviewPolicy"]
        self.assertTrue(profitability_policy["requiresAnnualRateInUnitInterval"])
        self.assertTrue(
            profitability_policy["requiresConcentrationInUnitInterval"]
        )
        self.assertTrue(
            profitability_policy["requiresDerivedDrawdownConsistency"]
        )
        self.assertTrue(
            profitability_policy["requiresCostsWithinCapitalAndPnlBound"]
        )
        self.assertTrue(
            profitability_policy["invalidInputMakesReviewIncomplete"]
        )
        self.assertTrue(
            profitability_policy["requiresOutOfSamplePeriodAndCapitalBounds"]
        )
        self.assertTrue(
            profitability_policy["outOfSampleAbsurdPnlInvalidatesReview"]
        )
        invalid_review = profitability_policy["invalidProbe"]
        self.assertFalse(invalid_review["reviewComplete"])
        self.assertTrue(invalid_review["validationErrors"])
        self.assertIn("capitalOpportunity", invalid_review["missingComponents"])
        self.assertIn("concentration", invalid_review["missingComponents"])
        oos_probe = profitability_policy["outOfSampleBoundProbe"]
        self.assertFalse(oos_probe["available"])
        self.assertEqual(oos_probe["status"], "invalid")
        self.assertIn("netPnlUsdt", oos_probe["invalidFields"])
        self.assertFalse(oos_probe["withinPlausibilityBounds"])
        no_trade = section["noTradeReportFixture"]
        self.assertTrue(no_trade["noTradeReasonKnown"])
        self.assertIn("cost_gate_not_passed x1", no_trade["noTradeReason"])
        self.assertFalse(section["schedulerStarted"])
        self.assertFalse(section["externalProviderCalled"])
        self.assertFalse(section["cachedExistingScheduler"]["daemonRunning"])
        self.assertEqual(len(section["cachedExistingScheduler"]["dailyAndWeeklyJobs"]), 2)
        self.assertFalse(section["monthlyReviewBoundary"]["isOperatingReport"])
        for key, covered in section["requiredContentCoverage"].items():
            self.assertTrue(covered, key)

    def test_q55_notifications_severity_dedupe_recovery_and_redaction(self):
        section = self.report["q55Notifications"]
        self.assertEqual(len(section["severityMap"]), 12)
        requirements = section["severityRequirements"]
        self.assertEqual(len(requirements["emergency"]), 5)
        self.assertEqual(len(requirements["important"]), 5)
        self.assertEqual(len(requirements["normal"]), 2)
        self.assertTrue(section["dedupeFixture"]["duplicateDeduplicated"])
        self.assertTrue(section["dedupeFixture"]["duplicateEscalated"])
        self.assertEqual(section["dedupeFixture"]["occurrenceCount"], 2)
        self.assertEqual(section["dedupeFixture"]["recordCountForIncident"], 1)
        self.assertTrue(section["escalationFixture"]["summaryUpdated"])
        self.assertEqual(section["escalationFixture"]["fromSeverity"], "important")
        self.assertEqual(section["escalationFixture"]["toSeverity"], "emergency")
        self.assertEqual(
            section["escalationFixture"]["blockedExternalChannelsUpdated"],
            ["email"],
        )
        monotonic = section["outOfOrderTimestampFixture"]
        self.assertEqual(monotonic["firstSeenAt"], "2026-12-17T00:02:00Z")
        self.assertEqual(monotonic["lastSeenAt"], "2026-12-17T00:20:00Z")
        self.assertEqual(monotonic["occurrenceCount"], 4)
        self.assertTrue(monotonic["newerContentPreserved"])
        self.assertEqual(monotonic["summary"], "latest observation 00:20")
        self.assertEqual(monotonic["details"], {"marker": "00:20"})
        self.assertEqual(monotonic["severity"], "emergency")
        self.assertEqual(monotonic["contentVersion"], 2)
        self.assertEqual(monotonic["ignoredOlderContentCount"], 2)
        self.assertTrue(monotonic["lastSeenMonotonic"])
        same_timestamp = section["sameTimestampConflictFixture"]
        record = same_timestamp["record"]
        self.assertTrue(same_timestamp["arrivalOrderBreaksTie"])
        self.assertTrue(same_timestamp["olderContentIgnored"])
        self.assertTrue(same_timestamp["deterministicReplayMatch"])
        self.assertEqual(record["summary"], "content version B")
        self.assertEqual(record["details"], {"version": "B"})
        self.assertEqual(record["firstSeenAt"], "2026-12-17T00:05:00Z")
        self.assertEqual(record["lastSeenAt"], "2026-12-17T00:10:00Z")
        self.assertEqual(record["occurrenceCount"], 3)
        self.assertEqual(record["contentVersion"], 2)
        self.assertEqual(record["contentUpdatedBySequence"], 2)
        self.assertEqual(
            record["contentUpdateReason"],
            "same_timestamp_arrival_order",
        )
        self.assertEqual(record["ignoredOlderContentCount"], 1)
        self.assertEqual(same_timestamp["contentHistoryVersions"], [1, 2])
        self.assertTrue(section["recoveryFixture"]["recoveryCreated"])
        self.assertEqual(section["recoveryFixture"]["baseStatus"], "resolved")
        self.assertTrue(section["recoveryFixture"]["repeatedRecoveryIdempotent"])
        self.assertTrue(section["redactionFixture"]["sensitiveValuesExcluded"])
        self.assertEqual(section["redactionFixture"]["leakedFields"], [])
        self.assertEqual(section["externalChannelFixture"]["delivered"], ["inApp"])
        self.assertEqual(section["externalChannelFixture"]["blocked"], ["email"])
        self.assertTrue(section["externalChannelsAuthorizationRequired"])
        self.assertFalse(section["defaultChannels"]["email"])
        self.assertFalse(section["defaultChannels"]["wecom"])
        self.assertFalse(section["defaultChannels"]["dingTalk"])
        encoded = runner.encode(section).decode("utf-8")
        for raw in (
            "123e4567-e89b-12d3-a456-426614174000",
            "trader@example.com",
            "13800138000",
            "fixture-credential-value-123",
        ):
            self.assertNotIn(raw, encoded)

    def test_q56_risk_controls_previews_all_eight_and_unknown_final_blocks(self):
        section = self.report["q56RiskControls"]
        self.assertEqual(section["actionMatrix"]["actionCount"], 8)
        self.assertEqual(
            section["orderStatusPolicy"]["backendStatuses"],
            ["NOTTRADED", "PARTTRADED", "SUBMITTING"],
        )
        self.assertTrue(section["orderStatusPolicy"]["unknownStatusBlocksPreview"])
        self.assertTrue(
            section["orderStatusPolicy"][
                "fullyFilledPartTradedNormalizedTerminal"
            ]
        )
        self.assertEqual(
            section["orderStatusPolicy"]["terminalizedProbe"],
            "ALLTRADED",
        )
        self.assertTrue(section["snapshotPolicy"]["requiresVerifiedSnapshot"])
        self.assertTrue(section["snapshotPolicy"]["requiresAccountId"])
        self.assertTrue(section["snapshotPolicy"]["enforcesSingleAccount"])
        self.assertTrue(section["snapshotPolicy"]["rechecksOnConfirmation"])
        evidence_policy = section["reconciliationEvidencePolicy"]
        self.assertTrue(evidence_policy["requiresUniqueOrderIds"])
        self.assertTrue(evidence_policy["requiresExactOneToOneOrderEvidence"])
        self.assertTrue(evidence_policy["requiresQuantityMatch"])
        self.assertTrue(evidence_policy["requiresActionSpecificTerminalStatus"])
        self.assertTrue(evidence_policy["requiresCancelFinallyCancelled"])
        self.assertTrue(
            evidence_policy["requiresCloseFinallyAllTradedWithFullFill"]
        )
        self.assertTrue(evidence_policy["requiresCancelPreviewFilledQuantity"])
        self.assertTrue(evidence_policy["requiresCancelFinalFilledQuantity"])
        self.assertTrue(evidence_policy["requiresCancelQuantityConservation"])
        self.assertTrue(
            evidence_policy[
                "requiresPositionRiskRereconciliationAfterLatencyFill"
            ]
        )
        self.assertTrue(
            evidence_policy["positionRiskRereconciliationProofValidated"]
        )
        self.assertTrue(
            evidence_policy[
                "validatesAuthorizationActionAndCommandMetadataConsistency"
            ]
        )
        self.assertTrue(
            evidence_policy["bindsFinalStateToAuthorizationAccountAndEnvironment"]
        )
        self.assertTrue(
            evidence_policy["bindsEachTargetOrderAndEquityEvidenceContext"]
        )
        self.assertTrue(evidence_policy["blockedResultNeverAllowsNewRisk"])
        self.assertTrue(evidence_policy["duplicateEvidenceCannotVerify"])
        self.assertEqual(len(section["previewFixtures"]), 8)
        self.assertEqual(len(section["confirmationFixtures"]), 8)
        for name, preview in section["previewFixtures"].items():
            self.assertTrue(preview["allowed"], name)
            self.assertFalse(preview["executed"], name)
            self.assertFalse(preview["networkCalled"], name)
            self.assertEqual(preview["exchangeFinalStatus"], "NOT_SUBMITTED")
            self.assertTrue(preview["snapshotId"])
            self.assertTrue(preview["reconciliationId"])
            self.assertEqual(preview["accountId"], "fixture-account-demo")
            for command in preview["plannedCommands"]:
                if command["kind"] == "close_position":
                    self.assertTrue(command["reduceOnly"])
                if command["kind"] == "cancel_order":
                    self.assertIn("quantity", command)
                    self.assertIn("previewFilledQuantity", command)
                    self.assertIn("remainingQuantity", command)
        self.assertFalse(section["previewFixtures"]["pause_open"]["newRiskAllowedAfter"])
        self.assertTrue(section["previewFixtures"]["pause_open"]["manageExistingAllowed"])
        self.assertTrue(section["previewFixtures"]["pause_research"]["researchPaused"])
        self.assertFalse(
            section["previewFixtures"]["close_all_strategies"]["newRiskAllowedAfter"]
        )
        kinds = section["closeAllCommandSequence"]
        last_stop = max(index for index, kind in enumerate(kinds) if kind == "stop_strategy")
        first_destructive = min(
            index for index, kind in enumerate(kinds)
            if kind in {"cancel_order", "close_position"}
        )
        self.assertLess(last_stop, first_destructive)
        self.assertEqual(
            section["strategyScopeFixture"]["excludedStrategyIds"],
            ["fixture-real-extra"],
        )
        self.assertNotIn(
            "fixture-real-extra",
            section["strategyScopeFixture"]["strategiesToStop"],
        )
        self.assertFalse(section["unknownOrderStatusFixture"]["allowed"])
        self.assertTrue(
            any(
                blocker.startswith("unknown_order_status:")
                for blocker in section["unknownOrderStatusFixture"]["blockers"]
            )
        )
        self.assertFalse(section["accountIsolationFixture"]["allowed"])
        self.assertIn("account_mismatch", section["accountIsolationFixture"]["blockers"])
        self.assertFalse(
            section["pausedReductionFixture"]["previewNewRiskAllowedAfter"]
        )
        self.assertFalse(
            section["pausedReductionFixture"]["finalNewRiskAllowed"]
        )
        self.assertEqual(
            {item["orderId"] for item in section["previewFixtures"]["cancel_unfilled_open_orders"]["ordersToCancel"]},
            {"demo-order-btc-open", "demo-order-btc-add", "demo-order-xau-open"},
        )
        self.assertEqual(
            {item["positionId"] for item in section["previewFixtures"]["close_long_only"]["positionsToClose"]},
            {"demo-btc-long"},
        )
        self.assertEqual(
            {item["positionId"] for item in section["previewFixtures"]["close_short_only"]["positionsToClose"]},
            {"demo-btc-short", "demo-xau-short"},
        )
        self.assertEqual(
            {item["positionId"] for item in section["previewFixtures"]["close_product"]["positionsToClose"]},
            {"demo-btc-long", "demo-btc-short"},
        )
        self.assertEqual(
            set(section["previewFixtures"]["close_all_strategies"]["strategiesToStop"]),
            {"strategy:demo-btc-long", "strategy:demo-btc-short", "strategy:demo-xau-short"},
        )
        emergency = section["previewFixtures"]["emergency_protect"]
        self.assertTrue(emergency["emergencyLatch"])
        self.assertTrue(emergency["pauseNewEntries"])
        self.assertEqual(emergency["positionsToClose"], [])
        self.assertTrue(section["manualProtection"]["defaultManualPositionsExcluded"])
        self.assertFalse(section["manualProtection"]["manualTouchedByAnyPreview"])
        self.assertTrue(section["manualProtection"]["takeoverAttemptBlocked"])
        self.assertFalse(section["realMoneyFixture"]["withoutExplicitConfirmation"]["allowed"])
        self.assertIn(
            "real_money_confirmation_required",
            section["realMoneyFixture"]["withoutExplicitConfirmation"]["reasons"],
        )
        self.assertTrue(section["realMoneyFixture"]["withExplicitConfirmation"]["allowed"])
        self.assertFalse(
            section["confirmationRecheckFixtures"]["expiredPreview"]["allowed"]
        )
        self.assertIn(
            "preview_expired",
            section["confirmationRecheckFixtures"]["expiredPreview"]["reasons"],
        )
        self.assertFalse(
            section["confirmationRecheckFixtures"]["changedState"]["allowed"]
        )
        self.assertIn(
            "snapshot_state_mismatch",
            section["confirmationRecheckFixtures"]["changedState"]["reasons"],
        )
        self.assertTrue(section["idempotencyFixture"]["sameStatePreviewIdEqual"])
        self.assertTrue(section["idempotencyFixture"]["changedStatePreviewIdDifferent"])
        finals = section["finalStateFixtures"]
        self.assertEqual(finals["unknown"]["status"], "BLOCKED_UNKNOWN_FINAL_STATUS")
        self.assertFalse(finals["unknown"]["newRiskAllowed"])
        self.assertFalse(finals["unknown"]["executionPerformedByModel"])
        self.assertEqual(finals["partial"]["status"], "PARTIAL_PENDING_RECONCILIATION")
        self.assertTrue(finals["partial"]["manualRetryAllowed"])
        self.assertTrue(finals["partial"]["retryRequiresReconciliation"])
        self.assertEqual(finals["failed"]["status"], "FAILED_MANUAL_REVIEW")
        self.assertEqual(finals["equityUnknown"]["status"], "BLOCKED_UNVERIFIED_FINAL_EVIDENCE")
        self.assertEqual(finals["reduceOnlyViolation"]["status"], "BLOCKED_REDUCE_ONLY_VIOLATION")
        self.assertEqual(finals["verifiedApplied"]["status"], "VERIFIED_APPLIED")
        self.assertFalse(finals["verifiedApplied"]["newRiskAllowed"])
        self.assertEqual(finals["missingEvidence"]["status"], "BLOCKED_UNVERIFIED_FINAL_EVIDENCE")
        self.assertEqual(
            finals["verifiedCancelAllowedNewRisk"]["status"],
            "VERIFIED_APPLIED",
        )
        self.assertTrue(finals["verifiedCancelAllowedNewRisk"]["newRiskAllowed"])
        latency_blocked = finals["latencyFillWithoutRereconciliation"]
        self.assertEqual(
            latency_blocked["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        self.assertTrue(latency_blocked["positionRiskReconciliationRequired"])
        self.assertFalse(latency_blocked["positionRiskReconciliationVerified"])
        self.assertFalse(latency_blocked["newRiskAllowed"])
        latency_verified = finals["latencyFillWithVerifiedRereconciliation"]
        self.assertEqual(latency_verified["status"], "VERIFIED_APPLIED")
        self.assertTrue(latency_verified["positionRiskReconciliationRequired"])
        self.assertTrue(latency_verified["positionRiskReconciliationVerified"])
        self.assertTrue(latency_verified["newRiskAllowed"])
        self.assertTrue(latency_verified["latencyFillOrderIds"])
        excessive_fill = finals["excessiveCancelFill"]
        self.assertEqual(
            excessive_fill["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        self.assertTrue(
            any(
                reason.startswith(
                    "order_evidence_filled_quantity_exceeds_quantity:"
                )
                for reason in excessive_fill["reasons"]
            )
        )
        self.assertFalse(excessive_fill["newRiskAllowed"])
        self.assertEqual(
            finals["invalidCancelAllTraded"]["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        self.assertTrue(
            any(
                reason.startswith("cancel_order_alltraded_contradiction:")
                for reason in finals["invalidCancelAllTraded"]["reasons"]
            )
        )
        self.assertFalse(finals["invalidCancelAllTraded"]["newRiskAllowed"])
        self.assertEqual(
            finals["invalidCloseCancelled"]["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        self.assertTrue(
            any(
                reason.startswith("close_position_terminal_not_applied:")
                for reason in finals["invalidCloseCancelled"]["reasons"]
            )
        )
        self.assertFalse(finals["invalidCloseCancelled"]["newRiskAllowed"])
        self.assertIn(
            "final_state_account_mismatch",
            finals["accountBindingMismatch"]["reasons"],
        )
        self.assertFalse(finals["accountBindingMismatch"]["newRiskAllowed"])
        self.assertIn(
            "final_state_environment_mismatch",
            finals["environmentBindingMismatch"]["reasons"],
        )
        self.assertFalse(finals["environmentBindingMismatch"]["newRiskAllowed"])
        self.assertEqual(section["modelExecutionCount"], 0)
        self.assertEqual(section["networkCallCount"], 0)
        self.assertTrue(section["allCloseOrdersReduceOnly"])

    def test_q57_server_health_keeps_unknown_and_stale_separate(self):
        section = self.report["q57ServerHealth"]
        actual = section["actualSnapshot"]
        self.assertEqual(actual["overallStatus"], "UNKNOWN")
        self.assertEqual(len(actual["checks"]), 14)
        self.assertEqual(len(section["requiredSignals"]), 14)
        self.assertEqual(len(section["unknownSignals"]), 10)
        self.assertEqual(len(section["staleSignals"]), 4)
        self.assertEqual(
            set(section["staleSignals"]),
            {"latest_candle", "market_collection", "research_queue", "disk"},
        )
        self.assertIn("websocket", section["unknownSignals"])
        self.assertIn("cpu", section["unknownSignals"])
        self.assertIn("successful_backup", section["unknownSignals"])
        fixtures = section["healthFixtures"]
        self.assertEqual(fixtures["fresh"]["overallStatus"], "HEALTHY")
        self.assertEqual(fixtures["stale"]["overallStatus"], "STALE")
        self.assertEqual(fixtures["criticalDown"]["overallStatus"], "DOWN")
        self.assertEqual(fixtures["missingField"]["overallStatus"], "UNKNOWN")
        invalid_checks = {
            item["key"]: item
            for item in fixtures["missingStatusAndEmptyValue"]["checks"]
        }
        self.assertEqual(invalid_checks["cpu"]["status"], "UNKNOWN")
        self.assertEqual(invalid_checks["cpu"]["reason"], "missing_reported_status")
        self.assertEqual(invalid_checks["memory"]["reason"], "missing_or_empty_value")
        self.assertEqual(invalid_checks["disk"]["reason"], "missing_or_empty_value")
        recovery = section["recoveryFixtures"]
        self.assertFalse(recovery["demoWithoutReconciliation"]["demo"]["resumeAllowed"])
        self.assertTrue(recovery["demoVerifiedAndAuthorized"]["demo"]["resumeAllowed"])
        self.assertFalse(recovery["liveVerifiedButUnauthorized"]["live"]["resumeAllowed"])
        self.assertTrue(recovery["liveVerifiedAndAuthorized"]["live"]["resumeAllowed"])
        self.assertFalse(recovery["liveVerifiedAndAuthorized"]["fabricateMissedTrades"])
        self.assertFalse(recovery["liveVerifiedAndAuthorized"]["windowsAutoStartEnabled"])
        self.assertTrue(section["localSnapshot"]["staleAtReport"])
        self.assertFalse(section["cachedEvidence"]["windowsAutoStartEnabled"])
        self.assertTrue(section["cachedEvidence"]["guardedBootRequiresZeroActiveSessions"])

    def test_q58_visual_system_matrix_is_honest(self):
        section = self.report["q58VisualSystem"]
        matrix = section["matrix"]
        self.assertEqual(matrix["checkCount"], 11)
        self.assertEqual(len(matrix["viewports"]), 6)
        self.assertFalse(section["browserAcceptanceVerified"])
        self.assertFalse(section["visualRegressionRun"])
        statuses = {item["key"]: item["status"] for item in matrix["checks"]}
        self.assertEqual(statuses["brand"], "existing")
        self.assertEqual(statuses["collapsibleMenu"], "missing")
        self.assertEqual(statuses["themes"], "partial")
        self.assertEqual(statuses["charts"], "partial")
        self.assertEqual(statuses["tables"], "partial")
        self.assertEqual(statuses["returns"], "partial")
        self.assertGreater(len(section["productionGaps"]), 0)
        self.assertTrue(all(item["acceptanceTest"] for item in matrix["gaps"]))
        self.assertEqual(section["policy"]["mainNavigation"], [
            "交易工作台",
            "量化研究",
            "自动交易",
            "收益分析",
            "系统管理",
        ])

    def test_summary_matches_sections_and_report_is_deterministic(self):
        keys = self.report["summary"]["keyResults"]
        self.assertEqual(keys["riskActionCount"], 8)
        self.assertEqual(keys["chartLayerCount"], 12)
        self.assertEqual(keys["environmentCount"], 3)
        self.assertEqual(keys["actualAiTaskCount"], 0)
        self.assertEqual(keys["modelExecutionCount"], 0)
        self.assertEqual(keys["networkCallCount"], 0)
        self.assertTrue(keys["environmentSwitchNeverStarts"])
        self.assertTrue(keys["dailyReportOnSchedule"])
        self.assertTrue(keys["weeklyReportOnSchedule"])
        self.assertTrue(keys["riskUnknownFinalBlocked"])
        second = runner.study(
            self.frames,
            self.audit,
            self.round_two,
            self.round_three,
            self.round_four,
            self.local_status,
            frames_file_sha256=self.frames_file_sha,
            round_two_meta=self.round_two_meta,
            round_three_meta=self.round_three_meta,
            round_four_meta=self.round_four_meta,
            local_status_meta=self.local_status_meta,
        )
        self.assertEqual(runner.encode(self.report), runner.encode(second))

    def test_no_network_or_database_access_during_study(self):
        with patch.object(
            urllib.request,
            "urlopen",
            side_effect=AssertionError("network access is forbidden"),
        ), patch.object(
            sqlite3,
            "connect",
            side_effect=AssertionError("database access is forbidden"),
        ):
            second = runner.study(
                self.frames,
                self.audit,
                self.round_two,
                self.round_three,
                self.round_four,
                self.local_status,
                frames_file_sha256=self.frames_file_sha,
                round_two_meta=self.round_two_meta,
                round_three_meta=self.round_three_meta,
                round_four_meta=self.round_four_meta,
                local_status_meta=self.local_status_meta,
            )
        self.assertNotIn("id", second)
        self.assertEqual(self.report["mode"], "offline")

    def test_dependency_tampering_fails_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            copied_frames = folder / "frames.json"
            shutil.copyfile(self.frames_path, copied_frames)

            round_two_copy = folder / "round-two.json"
            shutil.copyfile(self.round_two_path, round_two_copy)
            run2 = folder / "round2" / "runs" / self.round_two["id"]
            run2.mkdir(parents=True)
            for name in ("manifest.json", "report.json", "frames.json", "ledger.json"):
                shutil.copyfile(
                    self.round_two_path.parent / "round2" / "runs" / self.round_two["id"] / name,
                    run2 / name,
                )
            manifest2 = json.loads((run2 / "manifest.json").read_bytes())
            manifest2["hashes"]["ledger.json"] = "0" * 64
            (run2 / "manifest.json").write_bytes(runner.encode(manifest2))
            with self.assertRaisesRegex(ValueError, "round-two ledger hash mismatch"):
                runner._load_round_two(
                    round_two_copy,
                    frames_file_sha256=self.frames_file_sha,
                    audit=self.audit,
                )

            round_three_copy = folder / "round-three.json"
            shutil.copyfile(self.round_three_path, round_three_copy)
            run3 = folder / "round3"
            shutil.copytree(self.round_three_path.parent / "round3", run3)
            manifest3_path = round_three_copy.parent / self.round_three["manifest"]
            manifest3 = json.loads(manifest3_path.read_bytes())
            manifest3["immutable"] = False
            manifest3_path.write_bytes(runner.encode(manifest3))
            with self.assertRaisesRegex(ValueError, "round-three archive is not immutable"):
                runner._load_round_three(
                    round_three_copy,
                    frames_file_sha256=self.frames_file_sha,
                    audit=self.audit,
                )

            round_four_copy = folder / "round-four.json"
            shutil.copyfile(self.round_four_path, round_four_copy)
            shutil.copytree(self.round_four_path.parent / "round4", folder / "round4")
            manifest4_path = round_four_copy.parent / self.round_four["manifest"]
            manifest4 = json.loads(manifest4_path.read_bytes())
            manifest4["hashes"]["report.json"] = "3" * 64
            manifest4_path.write_bytes(runner.encode(manifest4))
            with self.assertRaisesRegex(ValueError, "round-four archive report hash mismatch"):
                runner._load_round_four(
                    round_four_copy,
                    frames_file_sha256=self.frames_file_sha,
                    audit=self.audit,
                    round_three_file_sha256=self.round_three_meta["fileSha256"],
                )

            bad_status = folder / "status.json"
            status = json.loads(self.local_status_path.read_bytes())
            status["accounts"] = {}
            bad_status.write_bytes(runner.encode(status))
            with self.assertRaisesRegex(ValueError, "local status accounts missing"):
                runner._load_local_status(bad_status)


class RoundFiveArchiveTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.frames_path = runner.DEFAULT / "round2" / "frames.json"
        cls.round_two_path = runner.DEFAULT / "round-two.json"
        cls.round_three_path = runner.DEFAULT / "round-three.json"
        cls.round_four_path = runner.DEFAULT / "round-four.json"
        cls.local_status_path = runner.DEFAULT_LOCAL_STATUS

    def _publish(self, folder):
        return runner.publish(
            folder=folder,
            frames_path=self.frames_path,
            round_two_path=self.round_two_path,
            round_three_path=self.round_three_path,
            round_four_path=self.round_four_path,
            local_status_path=self.local_status_path,
        )

    def test_publish_creates_immutable_archive_and_reuses_verified_run(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            report = self._publish(folder)
            uid = report["id"]
            run = folder / "round5" / "runs" / uid
            report_path = run / "report.json"
            manifest_path = run / "manifest.json"
            root_report_path = folder / "round-five.json"
            self.assertTrue(report_path.is_file())
            self.assertTrue(manifest_path.is_file())
            self.assertTrue(root_report_path.is_file())
            manifest = json.loads(manifest_path.read_bytes())
            self.assertTrue(manifest["immutable"])
            self.assertEqual(manifest["schemaVersion"], "V12.5-round5-1")
            self.assertEqual(manifest["id"], uid)
            self.assertEqual(manifest["fingerprint"], uid)
            self.assertEqual(manifest["permissions"], runner.PERMISSIONS)
            self.assertFalse(manifest["promotion"])
            self.assertEqual(
                manifest["hashes"]["report.json"],
                runner.digest(report_path.read_bytes()),
            )
            self.assertEqual(
                manifest["round5Sources"],
                {
                    name: runner.digest((QUANT / name).read_bytes())
                    for name in runner.ROUND5_SOURCE_FILES
                },
            )
            self.assertEqual(report_path.read_bytes(), root_report_path.read_bytes())
            report_bytes_before = report_path.read_bytes()
            manifest_bytes_before = manifest_path.read_bytes()
            with patch.object(
                runner,
                "study",
                side_effect=AssertionError("verified archive should be reused"),
            ):
                second = self._publish(folder)
            self.assertEqual(second["id"], uid)
            self.assertEqual(report_path.read_bytes(), report_bytes_before)
            self.assertEqual(manifest_path.read_bytes(), manifest_bytes_before)
            tampered = json.loads(report_path.read_bytes())
            tampered["promotion"] = True
            report_path.write_bytes(runner.encode(tampered))
            with self.assertRaisesRegex(ValueError, "archived report hash mismatch"):
                self._publish(folder)

    def test_cli_writes_only_requested_temporary_folder(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            completed = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(QUANT / "round5_12.py"),
                    "--folder",
                    str(folder),
                    "--frames",
                    str(self.frames_path),
                    "--round-two",
                    str(self.round_two_path),
                    "--round-three",
                    str(self.round_three_path),
                    "--round-four",
                    str(self.round_four_path),
                    "--local-status",
                    str(self.local_status_path),
                ],
                cwd=str(ROOT),
                capture_output=True,
                text=True,
                encoding="utf-8",
                timeout=60,
                check=False,
            )
            self.assertEqual(completed.returncode, 0, completed.stderr)
            self.assertIn("offline False", completed.stdout)
            self.assertIn("modelExecution 0 network 0", completed.stdout)
            root_report = json.loads((folder / "round-five.json").read_bytes())
            self.assertEqual(root_report["schemaVersion"], "V12.5-round5-1")
            self.assertEqual(root_report["mode"], "offline")
            self.assertIs(root_report["promotion"], False)
            self.assertEqual(
                list((folder / "round5" / "runs").iterdir()),
                [folder / "round5" / "runs" / root_report["id"]],
            )


if __name__ == "__main__":
    unittest.main()
