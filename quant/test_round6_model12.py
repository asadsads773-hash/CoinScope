"""Threshold, fail-closed, and adversarial tests for V12 round-six model."""
from __future__ import annotations

import copy
import datetime as dt
import math
from pathlib import Path
import unittest

import round6_model12 as model


LOCAL_TEST_SIGNERS = {
    "offline-round6-test-signer": b"round6-offline-test-key-not-production",
}


def stage(version, **changes):
    value = {
        "version": version,
        "deliverable": model.STAGE_DELIVERABLES[version],
        "testsPassed": True,
        "approvalGranted": True,
        "deploymentRecorded": True,
        "rollbackTarget": "previous-stage",
        "serverVerified": False,
    }
    value.update(changes)
    return value


def simulation_account(environment):
    return {
        "environment": environment,
        "budgetUsdt": 200.0,
        "ledgerId": f"{environment}-independent-ledger",
        "assets": list(model.ASSETS),
        "grossExposureUsdt": 200.0,
        "singleRiskUsdt": 1.0,
        "portfolioRiskUsdt": 4.0,
        "maxDrawdownPct": 10.0,
        "netPnlUsdt": 3.0 if environment == "shadow" else 5.0,
        "bidirectional": True,
        "leverageConsistent": True,
    }


def sensitivity_evidence(down=0.12, up=0.15):
    parameter, base, threshold = "fast_window", 20.0, 0.0
    return {
        "parameter": parameter,
        "baseValue": base,
        "threshold": threshold,
        "neighbors": [
            {
                "direction": "down",
                "value": 18.0,
                "netPct": down,
                "evidenceDigest": model.parameter_sensitivity_neighbor_digest(
                    parameter, base, threshold, "down", 18.0, down
                ),
            },
            {
                "direction": "up",
                "value": 22.0,
                "netPct": up,
                "evidenceDigest": model.parameter_sensitivity_neighbor_digest(
                    parameter, base, threshold, "up", 22.0, up
                ),
            },
        ],
    }


def statistics_evidence(raw_p=0.025):
    serial = [1.0, 0.0, -1.0, 0.0, 1.0, 0.0, -1.0, 0.0]
    method = "acf_effective_sample"
    return {
        "method": method,
        "rawPValue": raw_p,
        "serialReturns": serial,
        "rawSeriesLength": len(serial),
        "comparisons": 2,
        "alpha": model.STATISTICAL_ALPHA,
        "evidenceDigest": model.statistics_evidence_digest(
            method, raw_p, serial, len(serial), 2, alpha=model.STATISTICAL_ALPHA
        ),
    }


def profit_evidence():
    return {
        "normalCostNetPct": 1.0,
        "doubleCostNetPct": 0.1,
        "opportunityCostAdjustedNetPct": 0.1,
        "maxDrawdownPct": 10.0,
        "profitFactor": 1.2,
        "annualizedSharpe": 1.0,
        "outOfSampleNetPct": 0.1,
        "sameRiskExcessPct": 0.1,
        "parameterSensitivity": sensitivity_evidence(),
        "removeBestStressNetPct": 0.1,
        "statistics": statistics_evidence(),
        "fusion": {
            "applicable": True,
            "phaseNetPct": [0.1, 0.2, 0.3],
            "totalClosed": 20,
            "lastPhaseClosed": 5,
        },
    }


def forward_evidence(days=90, trades=20):
    start = dt.date(2026, 1, 1)
    end = start + dt.timedelta(days=days - 1)
    dates = [(start + dt.timedelta(days=index)).isoformat() for index in range(days)]
    observation_days = []
    for date in dates:
        observation_days.append(
            {
                "date": date,
                "complete": True,
                "fresh": True,
                "reconciled": True,
                "evidenceDigest": model.observation_day_digest(date, True, True, True),
            }
        )
    raw_observations = max(120, days)
    raw_trades = max(20, trades)
    rho = 0.2
    conservative = raw_observations * (1.0 - abs(rho)) / (1.0 + abs(rho))
    effective = min(60.0, conservative)
    reviewed_at = dt.datetime.combine(
        end + dt.timedelta(days=1),
        dt.time(0, 0, tzinfo=dt.timezone.utc),
    )
    reviewed_text = model.iso_utc(reviewed_at)
    return {
        "observationWindowStart": start.isoformat(),
        "observationWindowEnd": end.isoformat(),
        "validObservationDates": dates,
        "observationDays": observation_days,
        "closedTrades": trades,
        "effectiveSampleReview": {
            "method": "acf_effective_sample",
            "rawObservationCount": raw_observations,
            "rawTradeCount": raw_trades,
            "autocorrelationLag1": rho,
            "effectiveSamples": effective,
            "reviewedAt": reviewed_text,
            "evidenceDigest": model.effective_sample_review_digest(
                "acf_effective_sample",
                raw_observations,
                raw_trades,
                rho,
                effective,
                reviewed_text,
            ),
        },
        "netAfterCostPct": 0.1,
        "frozenRiskRespected": True,
        "reconciliationDifferenceUsdt": 0.0,
        "duplicateOpenCount": 0,
        "unresolvedOrderFailureCount": 0,
    }


def lifecycle_receipt(start, index, *, resources=True, cost=True, value=True):
    start_dt = model._datetime(start, "start")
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


def checklist(status="VERIFIED"):
    return [
        {
            "order": order,
            "key": key,
            "label": label,
            "requiredEvidence": "receipt",
            "serverStatus": status,
            "completed": status == "VERIFIED",
        }
        for order, (key, label) in enumerate(model.RELEASE_CHECKLIST, 1)
    ]


class ModelContractTests(unittest.TestCase):
    def test_constants_and_permissions_are_fail_closed(self):
        self.assertEqual(model.ROUND6_VERSION, "V12.6")
        self.assertEqual(model.SCHEMA_VERSION, "V12.6-round6-1")
        self.assertEqual(len(model.PERMISSIONS), 10)
        self.assertTrue(all(value is False for value in model.PERMISSIONS.values()))
        self.assertEqual(model.LEGACY_DEADLINE_EPOCH, 1_812_844_800)
        self.assertEqual(len(model.PRIORITY_ORDER), 5)
        self.assertEqual(len(model.FAULT_CASES), 10)
        self.assertEqual(len(model.Q71_DISPOSITIONS), 8)

    def test_evidence_registry_rejects_forged_server_claims(self):
        valid = {
            "id": "EV-1",
            "question": "Q59",
            "label": "fixture",
            "evidenceKind": "deterministic_offline_fixture",
            "evidenceLevel": "offline_fixture",
            "source": "round6:fixture",
            "sha256": "a" * 64,
            "supportsServerAcceptance": False,
            "description": "offline only",
        }
        self.assertEqual(model.validate_evidence_record(valid), valid)
        missing = dict(
            valid,
            evidenceKind="missing_server_evidence",
            evidenceLevel="unverified",
            source="server",
            sha256=None,
        )
        self.assertEqual(model.validate_evidence_record(missing), missing)
        for changes in (
            {"supportsServerAcceptance": True},
            {"evidenceKind": "server_receipt", "evidenceLevel": "server_verified"},
            {"evidenceKind": "server_receipt", "evidenceLevel": "unverified"},
            {"evidenceLevel": "cached_historical"},
            {"sha256": None},
            {"serverVerified": True},
        ):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                model.validate_evidence_record(dict(valid, **changes))

    def test_staged_release_gate_order_tests_approval_and_server_boundary(self):
        stages = [stage(version) for version in model.STAGE_ORDER]
        decision = model.evaluate_staged_release(stages, "V12.6")
        self.assertTrue(decision["stageOrderValid"])
        self.assertTrue(decision["localAllowed"])
        self.assertFalse(decision["productionAllowed"])
        self.assertIn("server verification is UNKNOWN", decision["serverReasons"])
        verified = [stage(version, serverVerified=True) for version in model.STAGE_ORDER]
        self.assertTrue(model.evaluate_staged_release(verified, "V12.6")["productionAllowed"])
        for mutation, needle in (
            (
                lambda rows: rows[2].update(testsPassed=False),
                "current-build test receipt is not registered",
            ),
            (lambda rows: rows[2].update(approvalGranted=False), "approval missing"),
            (lambda rows: rows[2].update(rollbackTarget=""), "rollback target"),
            (lambda rows: rows[2].update(deploymentRecorded=False), "deployment is not recorded"),
        ):
            rows = copy.deepcopy(stages)
            mutation(rows)
            decision = model.evaluate_staged_release(rows, "V12.6")
            self.assertFalse(decision["localAllowed"])
            self.assertTrue(any(needle in reason for reason in decision["reasons"]))
        reordered = list(reversed(copy.deepcopy(stages)))
        self.assertFalse(model.evaluate_staged_release(reordered, "V12.6")["stageOrderValid"])

    def test_dual_simulation_budgets_are_separate_and_never_added(self):
        shadow, demo = simulation_account("shadow"), simulation_account("demo")
        result = model.evaluate_simulation_budgets(shadow, demo)
        self.assertTrue(result["passed"])
        self.assertTrue(result["separateLedgers"])
        self.assertFalse(result["pnlAdditionAllowed"])
        self.assertIsNone(result["combinedPnlUsdt"])
        self.assertEqual(result["comparisonDeltaUsdt"], 2.0)
        for field, value in (
            ("budgetUsdt", 200.01),
            ("grossExposureUsdt", 200.01),
            ("singleRiskUsdt", 1.01),
            ("portfolioRiskUsdt", 4.01),
            ("maxDrawdownPct", 10.01),
            ("bidirectional", False),
            ("leverageConsistent", False),
        ):
            changed = copy.deepcopy(shadow)
            changed[field] = value
            self.assertFalse(model.evaluate_simulation_budgets(changed, demo)["passed"], field)
        shared = copy.deepcopy(demo)
        shared["ledgerId"] = shadow["ledgerId"]
        result = model.evaluate_simulation_budgets(shadow, shared)
        self.assertFalse(result["passed"])
        self.assertIn("shadow and demo must have separate ledger IDs", result["violations"])

    def test_metric_helpers_and_exact_boundaries(self):
        self.assertAlmostEqual(model.profit_factor([12, -10]), 1.2)
        self.assertLess(model.profit_factor([11.9, -10]), 1.2)
        self.assertTrue(math.isinf(model.profit_factor([1, 2])))
        self.assertEqual(model.max_drawdown_pct([100, 90, 110]), 10.0)
        self.assertEqual(model.economic_net_usdt(10.0, elapsed_days=365), 0.0)
        self.assertGreater(model.economic_net_usdt(10.01, elapsed_days=365), 0)
        self.assertEqual(model.remove_best_stress_net_pct([-1, 2]), -1.0)
        self.assertEqual(model.remove_best_stress_net_pct([1, 2]), 1.0)
        self.assertIsNone(model.remove_best_stress_net_pct([2]))
        self.assertTrue(model.evaluate_parameter_sensitivity(sensitivity_evidence())["passed"])
        self.assertFalse(model.evaluate_parameter_sensitivity(sensitivity_evidence(0.0, 0.15))["passed"])
        self.assertFalse(model.evaluate_parameter_sensitivity(True)["passed"])
        forged_digest = sensitivity_evidence()
        forged_digest["neighbors"][0]["evidenceDigest"] = "0" * 64
        self.assertFalse(model.evaluate_parameter_sensitivity(forged_digest)["passed"])
        fusion = {"applicable": True, "phaseNetPct": [1, 1, 1], "totalClosed": 20, "lastPhaseClosed": 5}
        self.assertTrue(model.evaluate_fusion_filter(fusion)["passed"])
        for changes in (
            {"totalClosed": 19},
            {"lastPhaseClosed": 4},
            {"phaseNetPct": [1, 0, 1]},
        ):
            self.assertFalse(model.evaluate_fusion_filter(dict(fusion, **changes))["passed"])
        self.assertTrue(model.evaluate_fusion_filter({"applicable": False})["passed"])
        serial = [1, 0, -1, 0, 1, 0, -1, 0]
        exact = model.adjusted_statistical_significance(0.025, serial, 2)
        self.assertEqual(exact["adjustedPValue"], 0.05)
        self.assertTrue(exact["passed"])
        self.assertFalse(model.adjusted_statistical_significance(0.02501, serial, 2)["passed"])
        correlated = model.adjusted_statistical_significance(0.025, [1, 2, 3, 4, 5, 6, 7], 1)
        self.assertLess(correlated["effectiveSampleSize"], 7)
        self.assertGreater(correlated["adjustedPValue"], 0.025)
        self.assertTrue(model.evaluate_statistical_evidence(statistics_evidence())["passed"])
        self.assertFalse(model.evaluate_statistical_evidence(statistics_evidence(0.02501))["passed"])
        self.assertFalse(model.evaluate_statistical_evidence({"autocorrelationAdjustedPValue": 0.01})["passed"])
        forged_stats = statistics_evidence()
        forged_stats["evidenceDigest"] = "1" * 64
        self.assertFalse(model.evaluate_statistical_evidence(forged_stats)["passed"])
        self.assertFalse(model.evaluate_statistical_evidence({"method": "acf_effective_sample"})["passed"])
        receipt = {
            "receiptId": "AUDIT-1",
            "signer": "offline-round6-test-signer",
            "signedAt": "2026-04-02T00:00:00Z",
            "method": "block_bootstrap",
            "selectedRawPValue": 0.025,
            "rawPValues": [0.025, 0.2],
            "rawSeriesLength": 8,
            "comparisons": 2,
            "autocorrelationLag1": 0.0,
            "alpha": 0.05,
        }
        signed = model.sign_audit_receipt(
            receipt,
            LOCAL_TEST_SIGNERS["offline-round6-test-signer"],
        )
        self.assertTrue(
            model.evaluate_statistical_evidence(
                {"signedAuditReceipt": signed},
                trusted_signers=LOCAL_TEST_SIGNERS,
            )["passed"]
        )
        self.assertFalse(
            model.evaluate_statistical_evidence(
                {"signedAuditReceipt": signed},
            )["passed"]
        )
        unknown_signer = model.sign_audit_receipt(
            dict(receipt, signer="production-unregistered-signer"),
            LOCAL_TEST_SIGNERS["offline-round6-test-signer"],
        )
        self.assertFalse(
            model.evaluate_statistical_evidence(
                {"signedAuditReceipt": unknown_signer},
                trusted_signers=LOCAL_TEST_SIGNERS,
            )["passed"]
        )
        wrong_mac = dict(signed, hmacSha256="0" * 64)
        self.assertFalse(
            model.evaluate_statistical_evidence(
                {"signedAuditReceipt": wrong_mac},
                trusted_signers=LOCAL_TEST_SIGNERS,
            )["passed"]
        )
        body_mutation = dict(signed, comparisons=3)
        self.assertFalse(
            model.evaluate_statistical_evidence(
                {"signedAuditReceipt": body_mutation},
                trusted_signers=LOCAL_TEST_SIGNERS,
            )["passed"]
        )
        extra_body_field = dict(signed, injected=True)
        self.assertFalse(
            model.evaluate_statistical_evidence(
                {"signedAuditReceipt": extra_body_field},
                trusted_signers=LOCAL_TEST_SIGNERS,
            )["passed"]
        )
        wrong_key_registry = {
            "offline-round6-test-signer": b"different-offline-test-key-not-production",
        }
        self.assertFalse(
            model.evaluate_statistical_evidence(
                {"signedAuditReceipt": signed},
                trusted_signers=wrong_key_registry,
            )["passed"]
        )
        signed_profit = profit_evidence()
        signed_profit["statistics"] = {"signedAuditReceipt": signed}
        self.assertTrue(
            model.evaluate_profitability(
                signed_profit,
                forward_evidence=forward_evidence(),
                trusted_signers=LOCAL_TEST_SIGNERS,
            )["historicalGate"]["passed"]
        )
        self.assertFalse(
            model.evaluate_profitability(
                signed_profit,
                forward_evidence=forward_evidence(),
            )["historicalGate"]["passed"]
        )

    def test_full_historical_profitability_gates_at_each_exact_threshold(self):
        evidence = profit_evidence()
        passed = model.evaluate_profitability(evidence, forward_evidence=forward_evidence())
        self.assertTrue(passed["historicalGate"]["passed"])
        self.assertTrue(passed["formalReviewEligible"])
        self.assertEqual(passed["formalReviewStatus"], "ELIGIBLE_TO_START")
        self.assertFalse(passed["longTermProfitVerified"])
        self.assertFalse(passed["promotion"])
        self.assertEqual(len(passed["historicalGate"]["criteria"]), 12)
        criteria = {item["key"]: item for item in passed["historicalGate"]["criteria"]}
        self.assertTrue(criteria["maxDrawdownPct"]["passed"])
        self.assertTrue(criteria["profitFactor"]["passed"])
        self.assertTrue(criteria["annualizedSharpe"]["passed"])
        self.assertTrue(criteria["autocorrelationAdjustedSignificance"]["passed"])
        self.assertTrue(criteria["fusionValidation"]["passed"])

        failures = (
            ("normalCostNetPct", 0.0),
            ("doubleCostNetPct", 0.0),
            ("opportunityCostAdjustedNetPct", 0.0),
            ("maxDrawdownPct", 10.0001),
            ("profitFactor", 1.1999),
            ("annualizedSharpe", 0.9999),
            ("outOfSampleNetPct", 0.0),
            ("sameRiskExcessPct", 0.0),
            ("parameterSensitivity", sensitivity_evidence(0.0, 0.15)),
            ("removeBestStressNetPct", 0.0),
            ("statistics", statistics_evidence(0.02501)),
            ("fusion", {"applicable": True, "phaseNetPct": [1, 1, 1], "totalClosed": 19, "lastPhaseClosed": 5}),
            ("fusion", {"applicable": True, "phaseNetPct": [1, 1, 1], "totalClosed": 20, "lastPhaseClosed": 4}),
            ("fusion", {"applicable": True, "phaseNetPct": [1, 0, 1], "totalClosed": 20, "lastPhaseClosed": 5}),
        )
        for key, value in failures:
            changed = profit_evidence()
            changed[key] = value
            result = model.evaluate_profitability(changed, forward_evidence=forward_evidence())
            self.assertFalse(result["historicalGate"]["passed"], key)
        for key in list(evidence):
            missing = profit_evidence()
            missing.pop(key)
            result = model.evaluate_profitability(missing, forward_evidence=forward_evidence())
            self.assertFalse(result["historicalGate"]["passed"], f"missing {key}")
            self.assertTrue(
                any(item["status"] == "UNKNOWN" for item in result["historicalGate"]["criteria"]),
                key,
            )
        exact_dd = profit_evidence()
        exact_dd["opportunityCostAdjustedNetPct"] = 0.000001
        self.assertTrue(
            model.evaluate_profitability(exact_dd, forward_evidence=forward_evidence())["historicalGate"]["passed"]
        )

    def test_structured_profitability_evidence_cannot_be_self_attested(self):
        model_source = Path(model.__file__).read_text(encoding="utf-8")
        self.assertNotIn("round6-offline-test-key-not-production", model_source)
        self.assertNotIn("offline-round6-test-signer", model_source)
        self_attested_sensitivity = profit_evidence()
        self_attested_sensitivity["parameterSensitivity"] = {"passed": True}
        sensitivity_result = model.evaluate_profitability(
            self_attested_sensitivity,
            forward_evidence=forward_evidence(),
        )
        sensitivity_criterion = next(
            item
            for item in sensitivity_result["historicalGate"]["criteria"]
            if item["key"] == "parameterSensitivity"
        )
        self.assertFalse(sensitivity_result["historicalGate"]["passed"])
        self.assertFalse(sensitivity_criterion["passed"])
        self.assertEqual(sensitivity_criterion["status"], "FAIL")

        self_attested_stats = profit_evidence()
        self_attested_stats["statistics"] = {
            "method": "acf_effective_sample",
            "autocorrelationAdjustedPValue": 0.01,
            "passed": True,
        }
        stats_result = model.evaluate_profitability(
            self_attested_stats,
            forward_evidence=forward_evidence(),
        )
        stats_criterion = next(
            item
            for item in stats_result["historicalGate"]["criteria"]
            if item["key"] == "autocorrelationAdjustedSignificance"
        )
        self.assertFalse(stats_criterion["passed"])
        self.assertEqual(stats_criterion["status"], "FAIL")
        self.assertFalse(model.evaluate_statistical_evidence({"rawPValue": 0.001})["passed"])
        missing_digest = statistics_evidence()
        missing_digest.pop("evidenceDigest")
        self.assertFalse(model.evaluate_statistical_evidence(missing_digest)["passed"])

        forward = forward_evidence()
        forward["effectiveSampleReview"] = {
            "reviewed": True,
            "sufficient": True,
            "method": "acf_effective_sample",
            "effectiveSamples": 60,
        }
        self.assertFalse(model.evaluate_forward_review(forward)["formalReviewEligible"])

    def test_forward_review_thresholds_and_effective_sample_gate(self):
        exact = model.evaluate_forward_review(forward_evidence())
        self.assertTrue(exact["formalReviewEligible"])
        self.assertEqual(exact["formalReviewStatus"], "ELIGIBLE_TO_START")
        self.assertFalse(exact["longTermProfitVerified"])
        self.assertEqual(len(exact["criteria"]), 7)
        self.assertFalse(model.evaluate_forward_review(forward_evidence(days=89))["formalReviewEligible"])
        self.assertFalse(model.evaluate_forward_review(forward_evidence(trades=19))["formalReviewEligible"])

        def valid_days_criterion(values):
            return next(
                item for item in model.evaluate_forward_review(values)["criteria"]
                if item["key"] == "validObservationDays"
            )

        duplicate = forward_evidence()
        duplicate["validObservationDates"].append(duplicate["validObservationDates"][0])
        self.assertFalse(model.evaluate_forward_review(duplicate)["formalReviewEligible"])
        self.assertIsNone(valid_days_criterion(duplicate)["observed"])
        unsorted = forward_evidence()
        unsorted["validObservationDates"][1], unsorted["validObservationDates"][2] = (
            unsorted["validObservationDates"][2],
            unsorted["validObservationDates"][1],
        )
        self.assertIsNone(valid_days_criterion(unsorted)["observed"])
        invalid_date = forward_evidence()
        invalid_date["validObservationDates"][0] = "2026-02-30"
        self.assertIsNone(valid_days_criterion(invalid_date)["observed"])
        outside = forward_evidence()
        outside["validObservationDates"][0] = "2025-12-31"
        self.assertIsNone(valid_days_criterion(outside)["observed"])
        incomplete = forward_evidence()
        day = incomplete["observationDays"][10]
        day["complete"] = False
        day["evidenceDigest"] = model.observation_day_digest(day["date"], False, True, True)
        incomplete_result = model.evaluate_forward_review(incomplete)
        self.assertFalse(incomplete_result["formalReviewEligible"])
        self.assertEqual(valid_days_criterion(incomplete)["observed"], 89)
        self.assertEqual(valid_days_criterion(incomplete)["status"], "FAIL")
        stale = forward_evidence()
        day = stale["observationDays"][20]
        day["fresh"] = False
        day["evidenceDigest"] = model.observation_day_digest(day["date"], True, False, True)
        self.assertEqual(valid_days_criterion(stale)["observed"], 89)
        forged_day = forward_evidence()
        forged_day["observationDays"][0]["evidenceDigest"] = "0" * 64
        self.assertIsNone(valid_days_criterion(forged_day)["observed"])

        missing = forward_evidence()
        missing.pop("effectiveSampleReview")
        self.assertFalse(model.evaluate_forward_review(missing)["formalReviewEligible"])
        self.assertTrue(
            any(
                item["key"] == "effectiveSampleReview" and item["status"] == "UNKNOWN"
                for item in model.evaluate_forward_review(missing)["criteria"]
            )
        )
        self_asserted = forward_evidence()
        self_asserted["effectiveSampleReview"] = {
            "reviewed": True,
            "sufficient": True,
            "method": "manual",
            "effectiveSamples": 12,
        }
        self.assertFalse(model.evaluate_forward_review(self_asserted)["formalReviewEligible"])
        inflated = forward_evidence()
        review = inflated["effectiveSampleReview"]
        review["effectiveSamples"] = 120.0
        review["evidenceDigest"] = model.effective_sample_review_digest(
            review["method"],
            review["rawObservationCount"],
            review["rawTradeCount"],
            review["autocorrelationLag1"],
            review["effectiveSamples"],
            review["reviewedAt"],
        )
        self.assertFalse(model.evaluate_forward_review(inflated)["formalReviewEligible"])
        forged_review = forward_evidence()
        forged_review["effectiveSampleReview"]["evidenceDigest"] = "0" * 64
        self.assertFalse(model.evaluate_forward_review(forged_review)["formalReviewEligible"])
        early_review = forward_evidence()
        review = early_review["effectiveSampleReview"]
        review["reviewedAt"] = "2026-03-31T00:00:00Z"
        review["evidenceDigest"] = model.effective_sample_review_digest(
            review["method"],
            review["rawObservationCount"],
            review["rawTradeCount"],
            review["autocorrelationLag1"],
            review["effectiveSamples"],
            review["reviewedAt"],
        )
        self.assertFalse(model.evaluate_forward_review(early_review)["formalReviewEligible"])
        missing.pop("closedTrades") if "closedTrades" in missing else None
        missing["closedTrades"] = None
        self.assertFalse(model.evaluate_forward_review(missing)["formalReviewEligible"])

    def test_engineering_and_profit_verdicts_are_separate(self):
        engineering = {
            key: True
            for key in (
                "server",
                "marketData",
                "signal",
                "simulationExecution",
                "ledger",
                "riskControl",
                "restartRecovery",
                "researchBudget",
            )
        }
        profit = {key: False for key in (
            "independentNetReturn",
            "fullCosts",
            "capitalCost",
            "drawdown",
            "concentration",
            "executionDeviation",
            "statistics",
            "adversarialAudit",
        )}
        split = model.evaluate_separate_acceptance(engineering, profit)
        self.assertTrue(split["separated"])
        self.assertEqual(split["engineeringVerdict"]["status"], "PASS")
        self.assertEqual(split["profitVerdict"]["status"], "FAIL")
        self.assertFalse(split["productionAccepted"])
        unknown = model.evaluate_separate_acceptance(None, None)
        self.assertEqual(unknown["engineeringVerdict"]["status"], "UNKNOWN")
        self.assertEqual(unknown["profitVerdict"]["status"], "UNKNOWN")
        both = model.evaluate_separate_acceptance(
            {key: True for key in engineering},
            {key: True for key in profit},
            production_verified=True,
        )
        self.assertTrue(both["productionAccepted"])
        self.assertFalse(both["longTermProfitVerified"])

    def test_candidate_tiers_never_auto_grant_live(self):
        base = {
            "reasonableMechanism": True,
            "verifiableRule": True,
            "riskControl": True,
            "ledgerVerified": True,
        }
        exploration = model.evaluate_candidate_tier("exploration", base)
        self.assertTrue(exploration["allowed"])
        self.assertTrue(exploration["permissions"]["shadowSignal"])
        self.assertFalse(exploration["permissions"]["exchangeDemoOrder"])
        self.assertFalse(exploration["permissions"]["realOrder"])
        validation_evidence = dict(
            base,
            basicBacktest=True,
            costCheck=True,
            riskCheck=True,
        )
        validation = model.evaluate_candidate_tier("validation", validation_evidence)
        self.assertTrue(validation["permissions"]["exchangeDemoOrder"])
        self.assertFalse(validation["permissions"]["realOrder"])
        qualified_evidence = dict(
            validation_evidence,
            fullHistoricalValidation=True,
            fullForwardValidation=True,
            cleanReconciliation=True,
            noDuplicateOrOrderFailure=True,
        )
        qualified = model.evaluate_candidate_tier("qualified", qualified_evidence)
        self.assertTrue(qualified["permissions"]["manualApprovalQueue"])
        self.assertFalse(qualified["permissions"]["realOrder"])
        self.assertFalse(qualified["realTradingAuthorized"])
        self.assertFalse(qualified["liveGranted"])
        missing = model.evaluate_candidate_tier("qualified", validation_evidence)
        self.assertFalse(missing["allowed"])
        self.assertIn("fullHistoricalValidation", missing["missingEvidence"])
        with self.assertRaises(ValueError):
            model.evaluate_candidate_tier("automatic_live", {})

    def test_single_shadow_and_module_consolidation(self):
        modules = [
            {"module": key, "destination": destination}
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
            modules,
            [{"candidate": "c1", "capitalUsdt": 0}],
        )
        self.assertTrue(passed["passed"])
        self.assertEqual(passed["runningShadowAccountCount"], 1)
        self.assertEqual(passed["moduleCount"], 7)
        self.assertFalse(model.evaluate_single_shadow([account, copy.deepcopy(account)], modules)["passed"])
        expensive = dict(account, budgetUsdt=201)
        self.assertFalse(model.evaluate_single_shadow([expensive], modules)["passed"])
        self.assertFalse(model.evaluate_single_shadow([account], modules[:-1])["passed"])
        self.assertFalse(
            model.evaluate_single_shadow([account], modules, [{"candidate": "c1", "capitalUsdt": 1}])["passed"]
        )

    def test_independent_v12_lifecycle_renewal_cap_stop_and_legacy_isolation(self):
        start = "2026-01-01T00:00:00Z"
        before = {
            "periodStart": start,
            "asOf": "2026-03-31T23:59:59Z",
            "renewalCount": 0,
            "maxRenewals": 5,
            "reviews": [],
        }
        self.assertEqual(model.evaluate_lifecycle(before)["decision"], "CONTINUE")
        due = {
            "periodStart": start,
            "asOf": "2026-04-01T00:00:00Z",
            "renewalCount": 0,
            "maxRenewals": 5,
            "reviews": [],
        }
        self.assertEqual(model.evaluate_lifecycle(due)["decision"], "PAUSE")
        multi_missing = model.evaluate_lifecycle(
            {
                "periodStart": start,
                "asOf": "2026-12-01T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [],
            }
        )
        self.assertEqual(multi_missing["duePeriodCount"], 3)
        self.assertEqual(multi_missing["decision"], "PAUSE")
        self.assertEqual(multi_missing["renewalCountAfter"], 0)
        self.assertEqual(multi_missing["overduePeriods"], [0, 1, 2])
        self.assertNotEqual(multi_missing["decision"], "RENEW")
        missed_middle = model.evaluate_lifecycle(
            {
                "periodStart": start,
                "asOf": "2026-12-01T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [lifecycle_receipt(start, 0)],
            }
        )
        self.assertEqual(missed_middle["decision"], "PAUSE")
        self.assertEqual(missed_middle["renewalCountAfter"], 0)
        self.assertEqual(missed_middle["overduePeriods"], [1, 2])
        renewed = model.evaluate_lifecycle(
            dict(due, reviews=[lifecycle_receipt(start, 0)])
        )
        self.assertEqual(renewed["decision"], "RENEW")
        self.assertEqual(renewed["renewalCountAfter"], 1)
        self.assertEqual(renewed["nextReviewAt"], "2026-06-30T00:00:00Z")
        advanced = model.evaluate_lifecycle(
            {
                "periodStart": start,
                "asOf": "2026-12-01T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [lifecycle_receipt(start, index) for index in range(3)],
            }
        )
        self.assertEqual(advanced["decision"], "RENEW")
        self.assertEqual(advanced["renewalCountAfter"], 3)
        self.assertGreater(advanced["nextReviewAt"], "2026-12-01T00:00:00Z")
        capped = model.evaluate_lifecycle(
            {
                "periodStart": start,
                "asOf": "2026-10-01T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 2,
                "reviews": [lifecycle_receipt(start, index) for index in range(3)],
            }
        )
        self.assertEqual(capped["decision"], "STOP")
        invalid_value = model.evaluate_lifecycle(
            dict(due, reviews=[lifecycle_receipt(start, 0, value=False)])
        )
        self.assertEqual(invalid_value["decision"], "STOP")
        forged = dict(due, reviews=[lifecycle_receipt(start, 0)])
        forged["reviews"][0]["evidenceDigest"] = "0" * 64
        self.assertEqual(model.evaluate_lifecycle(forged)["decision"], "PAUSE")
        after_legacy = model.evaluate_lifecycle(
            {
                "periodStart": "2027-06-13T00:00:00Z",
                "asOf": "2027-09-11T00:00:00Z",
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [lifecycle_receipt("2027-06-13T00:00:00Z", 0)],
            }
        )
        self.assertEqual(after_legacy["decision"], "RENEW")
        self.assertTrue(after_legacy["legacyDeadlineReached"])
        self.assertFalse(after_legacy["legacyAffectsV12"])

    def test_multiple_lifecycle_intervals_are_advanced_atomically(self):
        start = "2026-01-01T00:00:00Z"
        as_of = "2026-12-01T00:00:00Z"
        missing = model.evaluate_lifecycle(
            {
                "periodStart": start,
                "asOf": as_of,
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [],
            }
        )
        self.assertEqual(missing["decision"], "PAUSE")
        self.assertNotEqual(missing["decision"], "RENEW")
        self.assertEqual(missing["renewalCountAfter"], 0)
        self.assertEqual(missing["overduePeriods"], [0, 1, 2])
        partial = model.evaluate_lifecycle(
            {
                "periodStart": start,
                "asOf": as_of,
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [lifecycle_receipt(start, 0), lifecycle_receipt(start, 2)],
            }
        )
        self.assertEqual(partial["decision"], "PAUSE")
        self.assertEqual(partial["renewalCountAfter"], 0)
        self.assertEqual(partial["overduePeriods"], [1])
        complete = model.evaluate_lifecycle(
            {
                "periodStart": start,
                "asOf": as_of,
                "renewalCount": 0,
                "maxRenewals": 5,
                "reviews": [lifecycle_receipt(start, index) for index in range(3)],
            }
        )
        self.assertEqual(complete["decision"], "RENEW")
        self.assertEqual(complete["renewalCountAfter"], 3)
        self.assertGreater(complete["nextReviewAt"], as_of)

    def test_resource_scheduler_priorities_concurrency_and_fail_closed(self):
        priorities = [key for key, _ in model.PRIORITY_ORDER]
        self.assertEqual(model.PRIORITY_RANKS, {key: index for index, key in enumerate(priorities, 1)})
        self.assertEqual(model.HEAVY_CONCURRENCY, 1)
        low = {
            "priority": "candidateFactorResearch",
            "timeoutSeconds": 300,
            "fingerprint": "fp-1",
            "checkpoint": {"valid": True},
        }
        self.assertTrue(model.evaluate_schedule(low)["allowed"])
        duplicate = model.evaluate_schedule(low, {"completedFingerprints": ["fp-1"]})
        self.assertEqual(duplicate["reason"], "duplicate fingerprint")
        rate_limited = model.evaluate_schedule(low, {"recentStarts": 30})
        self.assertEqual(rate_limited["reason"], "api rate limit reached")
        self.assertTrue(model.evaluate_schedule(low, {"recentStarts": 29})["allowed"])
        no_checkpoint = copy.deepcopy(low)
        no_checkpoint.pop("checkpoint")
        self.assertEqual(model.evaluate_schedule(no_checkpoint)["reason"], "valid checkpoint required")
        no_timeout = copy.deepcopy(low)
        no_timeout.pop("timeoutSeconds")
        self.assertEqual(model.evaluate_schedule(no_timeout)["reason"], "timeout required")
        too_long = dict(low, timeoutSeconds=1801)
        self.assertEqual(model.evaluate_schedule(too_long)["reason"], "timeout exceeds maximum")
        pressure = {"cpuUtilizationPct": 90, "freeDiskBytes": 6 * 1024**3, "availableMemoryMb": 256}
        self.assertEqual(
            model.evaluate_schedule(low, pressure)["reason"],
            "low priority paused under resource pressure",
        )
        high = {
            "priority": "accountRiskOrder",
            "timeoutSeconds": 60,
            "fingerprint": "fp-high",
        }
        self.assertTrue(model.evaluate_schedule(high, pressure)["allowed"])
        self.assertFalse(model.evaluate_schedule(high, {"freeDiskBytes": 1024})["allowed"])
        heavy = dict(low, priority="heavyHistoricalExperiment", heavy=True)
        self.assertTrue(model.evaluate_schedule(heavy, {"activeHeavy": 0})["allowed"])
        self.assertEqual(model.evaluate_schedule(heavy, {"activeHeavy": 1})["reason"], "heavy concurrency limit reached")
        self.assertFalse(model.evaluate_schedule(dict(high, priority="unknown"))["allowed"])

    def test_ai_actions_are_allowlisted_and_deterministic_fallback_holds(self):
        self.assertFalse(model.deterministic_fallback()["aiRequiredForRules"])
        for action, _ in model.AI_ALLOWED_ACTIONS:
            proposal = {"restricted": True} if action == "generateRestrictedFormula" else {"hypothesis": "momentum"}
            result = model.evaluate_ai_action(action, proposal)
            self.assertTrue(result["allowed"], action)
        self.assertTrue(model.evaluate_ai_action("recommendCandidate", {})["requiresHumanReview"])
        for action, _ in model.AI_PROHIBITED_ACTIONS:
            self.assertFalse(model.evaluate_ai_action(action, {})["allowed"], action)
        self.assertFalse(model.evaluate_ai_action("proposeHypothesis", "use __import__('os')")["allowed"])
        self.assertFalse(model.evaluate_ai_action("proposeHypothesis", {"apiKey": "x"})["allowed"])
        self.assertFalse(model.evaluate_ai_action("generateRestrictedFormula", {"formula": "x"})["allowed"])
        unavailable = model.evaluate_ai_action("explainSignals", {}, ai_available=False)
        self.assertFalse(unavailable["allowed"])
        self.assertTrue(unavailable["deterministicFallback"]["rulesContinue"])
        self.assertTrue(unavailable["deterministicFallback"]["riskEngineContinues"])

    def test_ten_fault_cases_fail_closed_with_required_recovery(self):
        rows = model.fault_recovery_cases()
        self.assertEqual(len(rows), 10)
        self.assertEqual({row["key"] for row in rows}, {item[0] for item in model.FAULT_CASES})
        self.assertTrue(all(row["failClosed"] for row in rows))
        self.assertTrue(all(row["actionsTaken"] for row in rows))
        by_key = {row["key"]: row for row in rows}
        allowed_policies = {
            "allow_per_validated_rules",
            "deterministic_rules_only",
            "resume_after_reconcile_and_authorization",
        }
        for key in (item[0] for item in model.FAULT_CASES):
            unknown = model.evaluate_fault_recovery(key, {})
            self.assertTrue(unknown["failClosed"], key)
            self.assertFalse(unknown["newRiskAllowed"], key)
            self.assertTrue(unknown["actionsTaken"], key)
            self.assertNotIn(unknown["newRiskPolicy"], allowed_policies, key)
        for row in rows:
            self.assertEqual(
                row["newRiskPolicy"] in allowed_policies,
                row["newRiskAllowed"],
                row["key"],
            )
        market_quote_unknown = model.evaluate_fault_recovery(
            "marketDisconnect",
            {"connected": True, "quoteFresh": None, "reconnectAttempts": 1},
        )
        self.assertFalse(market_quote_unknown["newRiskAllowed"])
        self.assertIn("scheduleBackoffReconnect", market_quote_unknown["actionsTaken"])
        market_healthy = model.evaluate_fault_recovery(
            "marketDisconnect",
            {"connected": True, "quoteFresh": True, "reconnectAttempts": 0},
        )
        self.assertTrue(market_healthy["newRiskAllowed"])
        self.assertEqual(market_healthy["newRiskPolicy"], "allow_per_validated_rules")
        self.assertIn("queryFinalOrderState", by_key["orderTimeout"]["requiredActions"])
        self.assertIn("forbidBlindRetry", by_key["orderTimeout"]["requiredActions"])
        self.assertIn("forbidSyntheticTrades", by_key["missingCandles"]["requiredActions"])
        self.assertEqual(by_key["aiUnavailable"]["newRiskPolicy"], "deterministic_rules_only")
        self.assertEqual(by_key["positionMismatch"]["newRiskPolicy"], "pause_until_reconciled")
        self.assertEqual(by_key["researchCrash"]["newRiskPolicy"], "research_only")
        self.assertEqual(
            by_key["serverRestart"]["newRiskPolicy"],
            "pause_until_reconciled_and_authorized",
        )
        self.assertEqual(
            by_key["drawdownBreach"]["newRiskPolicy"],
            "protection",
        )
        self.assertIn("requireRecoveryAuthorization", by_key["serverRestart"]["requiredActions"])
        self.assertIn("scheduleBackupRetry", by_key["backupFailure"]["requiredActions"])
        self.assertIn("blockNewRisk", by_key["drawdownBreach"]["requiredActions"])
        self.assertEqual(by_key["marketDisconnect"]["details"]["retryDelaySeconds"], 60)
        self.assertIn("scheduleBackoffReconnect", by_key["marketDisconnect"]["actionsTaken"])
        first_attempt = model.evaluate_fault_recovery(
            "marketDisconnect",
            {"connected": False, "quoteFresh": False, "reconnectAttempts": 0},
        )
        self.assertEqual(first_attempt["details"]["retryDelaySeconds"], 15)
        self.assertGreater(
            by_key["marketDisconnect"]["details"]["retryDelaySeconds"],
            first_attempt["details"]["retryDelaySeconds"],
        )
        self.assertFalse(by_key["marketDisconnect"]["newRiskAllowed"])
        self.assertEqual(by_key["missingCandles"]["details"]["syntheticTradesCreated"], 0)
        self.assertFalse(by_key["missingCandles"]["newRiskAllowed"])
        self.assertTrue(by_key["orderTimeout"]["details"]["lookupRequired"])
        self.assertFalse(by_key["orderTimeout"]["details"]["duplicateSubmissionAllowed"])
        self.assertFalse(by_key["orderTimeout"]["newRiskAllowed"])
        found_timeout = model.evaluate_fault_recovery(
            "orderTimeout",
            {"timedOut": True, "lookupResult": "FILLED"},
        )
        self.assertFalse(found_timeout["details"]["lookupRequired"])
        self.assertFalse(found_timeout["details"]["duplicateSubmissionAllowed"])
        self.assertFalse(by_key["leverageMismatch"]["newRiskAllowed"])
        self.assertIn("preserveReduceOnly", by_key["leverageMismatch"]["actionsTaken"])
        self.assertFalse(by_key["positionMismatch"]["details"]["positionKnown"])
        self.assertFalse(by_key["positionMismatch"]["newRiskAllowed"])
        self.assertIn("reconcileLedger", by_key["positionMismatch"]["actionsTaken"])
        self.assertTrue(by_key["aiUnavailable"]["newRiskAllowed"])
        self.assertTrue(by_key["aiUnavailable"]["details"]["deterministicRulesHealthy"])
        self.assertTrue(by_key["aiUnavailable"]["details"]["riskEngineContinues"])
        self.assertIn("runDeterministicRules", by_key["aiUnavailable"]["actionsTaken"])
        unhealthy_ai = model.evaluate_fault_recovery(
            "aiUnavailable",
            {"deterministicRulesHealthy": False},
        )
        self.assertFalse(unhealthy_ai["newRiskAllowed"])
        self.assertIn("pauseNewRisk", unhealthy_ai["actionsTaken"])
        self.assertIn("resumeResearch", by_key["researchCrash"]["actionsTaken"])
        self.assertEqual(by_key["researchCrash"]["details"]["resumeFromProgress"], 42)
        corrupt_checkpoint = model.evaluate_fault_recovery(
            "researchCrash",
            {"checkpoint": {"valid": False}, "currentMarketFingerprint": "x"},
        )
        self.assertIn("rejectCorruptCheckpoint", corrupt_checkpoint["actionsTaken"])
        self.assertFalse(by_key["serverRestart"]["newRiskAllowed"])
        self.assertIn("reconcileAccount", by_key["serverRestart"]["actionsTaken"])
        self.assertIn("requireRecoveryAuthorization", by_key["serverRestart"]["actionsTaken"])
        recovered_restart = model.evaluate_fault_recovery(
            "serverRestart",
            {"ledgerRestored": True, "accountReconciled": True, "recoveryAuthorized": True},
        )
        self.assertTrue(recovered_restart["newRiskAllowed"])
        self.assertFalse(by_key["backupFailure"]["newRiskAllowed"])
        self.assertTrue(by_key["backupFailure"]["details"]["alertRequired"])
        self.assertIn("sendBackupAlert", by_key["backupFailure"]["actionsTaken"])
        self.assertEqual(by_key["backupFailure"]["details"]["retryDelaySeconds"], 60)
        alert_sent = model.evaluate_fault_recovery(
            "backupFailure",
            {"backupVerified": False, "failedAttempts": 2, "alertDelivered": True},
        )
        self.assertNotIn("sendBackupAlert", alert_sent["actionsTaken"])
        self.assertIn("scheduleBackupRetry", alert_sent["actionsTaken"])
        recovered_backup = model.evaluate_fault_recovery(
            "backupFailure",
            {"backupVerified": True, "failedAttempts": 2, "alertDelivered": True},
        )
        self.assertTrue(recovered_backup["newRiskAllowed"])
        self.assertFalse(by_key["drawdownBreach"]["newRiskAllowed"])
        self.assertEqual(by_key["drawdownBreach"]["details"]["protectionState"], "protected")
        reduced = model.evaluate_fault_recovery("drawdownBreach", {"drawdownPct": 5.5})
        self.assertEqual(reduced["details"]["protectionState"], "reduced")
        self.assertEqual(reduced["details"]["riskScale"], 0.5)
        unknown_dd = model.evaluate_fault_recovery("drawdownBreach", {})
        self.assertFalse(unknown_dd["newRiskAllowed"])
        self.assertEqual(unknown_dd["details"]["protectionState"], "unknown_protect")

    def test_release_checklist_and_rollback_refuses_old_db_after_new_fill(self):
        complete = checklist()
        self.assertTrue(model.evaluate_release_checklist(complete)["allowed"])
        self.assertTrue(model.evaluate_release_checklist(complete)["serverVerified"])
        unknown = checklist("UNKNOWN")
        self.assertFalse(model.evaluate_release_checklist(unknown)["allowed"])
        reordered = list(reversed(copy.deepcopy(complete)))
        self.assertFalse(model.evaluate_release_checklist(reordered)["ordered"])
        refused = model.evaluate_rollback(
            {
                "newFillAfterSnapshot": True,
                "restoreOldDatabase": True,
                "preserveNewLedger": False,
                "schemaCompatible": True,
                "noActiveWriters": True,
                "backupVerified": True,
            }
        )
        self.assertFalse(refused["allowed"])
        self.assertEqual(refused["reason"], "old database restore after new fill is forbidden")
        safe_code_rollback = model.evaluate_rollback(
            {
                "newFillAfterSnapshot": True,
                "restoreOldDatabase": False,
                "preserveNewLedger": True,
                "schemaCompatible": True,
                "noActiveWriters": True,
                "backupVerified": True,
            }
        )
        self.assertTrue(safe_code_rollback["allowed"])
        self.assertTrue(safe_code_rollback["preserveNewLedger"])
        self.assertFalse(model.evaluate_rollback(None)["allowed"])
        for key in (
            "newFillAfterSnapshot",
            "restoreOldDatabase",
            "preserveNewLedger",
            "schemaCompatible",
            "noActiveWriters",
            "backupVerified",
        ):
            request = {
                "newFillAfterSnapshot": False,
                "restoreOldDatabase": False,
                "preserveNewLedger": True,
                "schemaCompatible": True,
                "noActiveWriters": True,
                "backupVerified": True,
            }
            request.pop(key)
            self.assertFalse(model.evaluate_rollback(request)["allowed"], key)

    def test_q70_matrix_is_thirty_by_seven_and_forged_claims_fail(self):
        rows = model.build_q70_matrix_rows()
        evaluation = model.evaluate_final_acceptance(rows)
        self.assertEqual(evaluation["itemCount"], 30)
        self.assertEqual(evaluation["criterionCount"], 7)
        self.assertEqual(evaluation["acceptedRows"], 0)
        self.assertFalse(evaluation["allRowsAccepted"])
        self.assertEqual(evaluation["forgedClaims"], [])
        self.assertTrue(evaluation["valid"])
        all_failure_notes = []
        for row in rows:
            self.assertEqual(set(row["criteria"]), set(model.Q70_CRITERIA_KEYS))
            self.assertFalse(row["accepted"])
            self.assertFalse(row["criteria"]["serverDeploymentEvidence"]["passed"])
            failed = [
                key for key in model.Q70_CRITERIA_KEYS
                if key != "unfinishedDisclosure" and not row["criteria"][key]["passed"]
            ]
            self.assertEqual(row["unfinishedCriteria"], failed)
            self.assertEqual(len(row["unfinished"]), len(failed))
            self.assertTrue(all(row["unfinished"]))
            notes = []
            missing_refs = []
            for index, key in enumerate(failed):
                item = row["criteria"][key]
                self.assertTrue(item["evidenceIds"])
                self.assertTrue(item["missingEvidenceIds"])
                self.assertTrue(item["note"])
                self.assertEqual(item["note"], row["unfinished"][index])
                notes.append(item["note"])
                missing_refs.extend(item["missingEvidenceIds"])
            self.assertEqual(len(missing_refs), len(set(missing_refs)))
            all_failure_notes.extend(notes)
        self.assertEqual(len(all_failure_notes), len(set(all_failure_notes)))
        incomplete = copy.deepcopy(rows)
        incomplete[0]["unfinished"].pop()
        incomplete_result = model.evaluate_final_acceptance(incomplete)
        self.assertFalse(incomplete_result["valid"])
        self.assertTrue(
            any("unfinished-disclosure-incomplete" in failure for failure in incomplete_result["criteriaFailures"])
        )
        forged = copy.deepcopy(rows)
        forged[0]["criteria"]["serverDeploymentEvidence"].update(
            passed=True,
            status="PASS",
            evidenceKind="deterministic_offline_fixture",
            evidenceLevel="offline_fixture",
        )
        result = model.evaluate_final_acceptance(forged)
        self.assertEqual(result["acceptedRows"], 0)
        self.assertTrue(result["forgedClaims"])
        static_fake = copy.deepcopy(rows)
        static_fake[0]["criteria"]["unfinishedDisclosure"].update(
            evidenceKind="static_fake_data",
            evidenceLevel="offline_fixture",
        )
        self.assertFalse(model.evaluate_final_acceptance(static_fake)["valid"])

        accepted = copy.deepcopy(rows)
        accepted[0]["unfinishedCriteria"] = []
        accepted[0]["unfinished"] = []
        for key, item in accepted[0]["criteria"].items():
            if key == "serverDeploymentEvidence":
                item.update(
                    passed=True,
                    status="PASS",
                    evidenceKind="authoritative_server_receipt",
                    evidenceLevel="server_verified",
                    evidenceIds=["SRV-TRUSTED"],
                )
            else:
                item.update(
                    passed=True,
                    status="PASS",
                    evidenceKind="deterministic_offline_fixture",
                    evidenceLevel="offline_fixture",
                    evidenceIds=["EV-TEST"],
                )
        self.assertEqual(model.evaluate_final_acceptance(accepted, verified_server_evidence=["SRV-TRUSTED"])["acceptedRows"], 1)
        self.assertEqual(model.evaluate_final_acceptance(accepted)["acceptedRows"], 0)

    def test_q70_disclosure_is_row_specific_and_complete(self):
        rows = model.build_q70_matrix_rows()
        notes = []
        missing_refs = []
        for row in rows:
            failed = row["unfinishedCriteria"]
            self.assertEqual(len(failed), 6)
            self.assertEqual(len(row["unfinished"]), 6)
            self.assertEqual(row["unfinished"], [row["criteria"][key]["note"] for key in failed])
            for key in failed:
                criterion = row["criteria"][key]
                self.assertEqual(
                    criterion["missingEvidenceIds"],
                    [f"REQ-{row['id']}-{key.upper()}"],
                )
                notes.append(criterion["note"])
                missing_refs.extend(criterion["missingEvidenceIds"])
        self.assertEqual(len(notes), len(set(notes)))
        self.assertEqual(len(missing_refs), len(set(missing_refs)))
        incomplete = copy.deepcopy(rows)
        incomplete[4]["unfinished"] = incomplete[4]["unfinished"][:-1]
        result = model.evaluate_final_acceptance(incomplete)
        self.assertFalse(result["valid"])
        self.assertTrue(
            any("unfinished-disclosure-incomplete" in issue for issue in result["criteriaFailures"])
        )

    def test_archive_immutability_detects_change_missing_and_extra_files(self):
        original = {"a.json": '{"a":1}', "b/c.json": "stable"}
        manifest = model.archive_manifest(original)
        self.assertTrue(model.verify_archive_immutability(original, original, manifest)["accepted"])
        changed = dict(original, a=None)
        changed["a.json"] = '{"a":2}'
        self.assertFalse(model.verify_archive_immutability(original, changed, manifest)["accepted"])
        missing = dict(original)
        missing.pop("b/c.json")
        self.assertIn("archive file missing", model.verify_archive_immutability(original, missing, manifest)["reasons"])
        extra = dict(original, extra="x")
        self.assertIn("unexpected archive file", model.verify_archive_immutability(original, extra, manifest)["reasons"])
        altered_manifest = dict(manifest, manifestSha256="0" * 64)
        self.assertFalse(model.verify_archive_immutability(original, original, altered_manifest)["accepted"])


if __name__ == "__main__":
    unittest.main()

