import json
from math import exp
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import factor_scan
from factor_scan import INTERVALS, scan, search


def snapshot(closes):
    return {"bar": "4H", "bars": 300, "horizon": 6, "closedThrough": 125_000 * INTERVALS["4H"],
            "series": [{"instId": "BTC-USDT-SWAP", "closes": closes}]}


def hypothesis(formula_id="momentum", direction=1, cost_bps=5, lookback=20, version=1):
    return {"formulaId": formula_id, "formulaVersion": version, "lookback": lookback,
            "direction": direction, "costBps": cost_bps}


def request_for(closes, hypotheses=None, **overrides):
    data = snapshot(closes)
    request = {
        "snapshot": data,
        "searchVersion": 2,
        "familySize": 24,
        "alpha": 0.05,
        "maxWallMs": 30_000,
        "budget": {"maxTrials": 24, "remainingMs": 30_000},
        "hypotheses": hypotheses or [hypothesis()],
    }
    request.update(overrides)
    return data, request


class FactorScanTest(unittest.TestCase):
    def test_holdout_never_influences_development_and_windows_do_not_overlap(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        original = scan(snapshot(closes))
        modified = scan(snapshot(closes[:216] + list(reversed(closes[216:]))))
        reference = original["results"][0]["factors"][0]
        updated = modified["results"][0]["factors"][0]
        self.assertEqual(reference["development"], {"samples": 32, "rankIc": 1.0})
        self.assertEqual(reference["development"], updated["development"])
        self.assertEqual(reference["holdout"], {"samples": 13, "rankIc": 1.0})
        self.assertNotEqual(reference["holdout"], updated["holdout"])
        self.assertNotEqual(original["inputSha256"], modified["inputSha256"])

    def test_flat_prices_have_no_ic_and_rank_ties_are_midpoint(self):
        rows = scan(snapshot([50] * 300))["results"][0]["factors"]
        self.assertEqual(rows[0]["latestPercentile"], 0.5)
        self.assertIsNone(rows[0]["development"]["rankIc"])
        self.assertEqual(rows[1]["holdout"], {"samples": 0, "rankIc": None})

    def test_replays_a_downloaded_snapshot(self):
        data = snapshot([1 + index / 7 for index in range(300)])
        with TemporaryDirectory() as temp:
            path = Path(temp) / "report.json"
            path.write_text(json.dumps({"snapshot": data}), encoding="utf-8")
            command = [sys.executable, str(Path(__file__).resolve().parents[1] / "factor_scan.py"), str(path)]
            completed = subprocess.run(command, check=True, capture_output=True)
            self.assertEqual(json.loads(completed.stdout), scan(data))

    def test_rejects_partial_and_nonfinite_snapshots(self):
        for closes in ([1] * 299, [1] * 299 + [float("inf")]):
            with self.subTest(closes=len(closes)), self.assertRaises(ValueError):
                scan(snapshot(closes))


class FactorSearchTest(unittest.TestCase):
    def test_rejects_unknown_fields_formulas_and_parameters(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        cases = {
            "unknown request field": lambda data, request: request.update({"extra": 1}),
            "unknown snapshot field": lambda data, request: data.update({"code": "system('x')"}),
            "unknown formula": lambda data, request: request["hypotheses"].append(hypothesis("__import__('os')")),
            "formula version": lambda data, request: request["hypotheses"].append(hypothesis(version=2)),
            "lookback": lambda data, request: request["hypotheses"].append(hypothesis(lookback=21)),
            "direction": lambda data, request: request["hypotheses"].append(hypothesis(direction=0)),
            "cost": lambda data, request: request["hypotheses"].append(hypothesis(cost_bps=51)),
            "extra hypothesis field": lambda data, request: request["hypotheses"][0].update({"formula": "close - open"}),
            "search version": lambda data, request: request.update({"searchVersion": 1}),
            "alpha": lambda data, request: request.update({"alpha": 1.5}),
            "family size": lambda data, request: request.update({"familySize": 0}),
            "wall budget": lambda data, request: request.update({"maxWallMs": 0}),
            "trial budget": lambda data, request: request.update({"budget": {"maxTrials": 97}}),
            "too many hypotheses": lambda data, request: request.update(
                {"hypotheses": [hypothesis() for _ in range(25)]}),
            "empty hypotheses": lambda data, request: request.update({"hypotheses": []}),
        }
        for name, mutate in cases.items():
            with self.subTest(case=name):
                data, request = request_for(closes)
                mutate(data, request)
                with self.assertRaises(ValueError):
                    search(data, request)

    def test_rejects_snapshot_mismatch_and_missing_series(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        data, request = request_for(closes)
        request["snapshot"]["series"] = []
        with self.assertRaises(ValueError):
            search(data, request)
        data, request = request_for(closes)
        request["snapshot"] = snapshot(closes)
        request["snapshot"]["closedThrough"] += INTERVALS["4H"]
        with self.assertRaises(ValueError):
            search(data, request)

    def test_development_gate_is_unaffected_by_holdout_perturbation(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        original = search(*request_for(closes))
        perturbed_closes = closes[:216] + list(reversed(closes[216:]))
        perturbed = search(*request_for(perturbed_closes))
        first, second = original["trials"][0], perturbed["trials"][0]
        self.assertEqual(first["development"], second["development"])
        self.assertEqual(first["stage"], "HOLDOUT")
        self.assertNotEqual(first["holdout"], second["holdout"])
        self.assertNotEqual(original["inputSha256"], perturbed["inputSha256"])
        self.assertNotEqual(first["evaluationKey"], second["evaluationKey"])
        rejected = search(*request_for(closes, hypotheses=[hypothesis(direction=-1)]))
        rejected_perturbed = search(*request_for(
            perturbed_closes, hypotheses=[hypothesis(direction=-1)]))
        for result in (rejected, rejected_perturbed):
            trial = result["trials"][0]
            self.assertEqual(trial["status"], "ELIMINATED")
            self.assertEqual(trial["stage"], "DEVELOPMENT")
            self.assertIsNone(trial["holdout"])
        self.assertEqual(rejected["trials"][0]["development"],
                         rejected_perturbed["trials"][0]["development"])

    def test_leakage_check_reports_non_overlapping_windows(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        report = search(*request_for(closes))
        leakage = report["leakageCheck"]
        self.assertTrue(leakage["passed"])
        self.assertFalse(leakage["overlap"])
        self.assertTrue(leakage["developmentEndsBeforeHoldout"])
        self.assertFalse(leakage["selectionUsesHoldout"])
        self.assertTrue(leakage["holdoutReadOnlyAfterDevelopmentGate"])
        self.assertEqual(leakage["developmentSamples"], 32)
        self.assertEqual(leakage["holdoutSamples"], 13)
        self.assertGreaterEqual(leakage["embargoedSamples"], 0)

    def test_evaluation_key_is_stable_and_hypothesis_key_survives_new_window(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        first = search(*request_for(closes))
        second = search(*request_for(closes))
        self.assertEqual(first["trials"][0]["evaluationKey"], second["trials"][0]["evaluationKey"])
        later = snapshot(closes)
        later["closedThrough"] += 12 * INTERVALS["4H"]
        third = search(later, {
            **request_for(closes)[1],
            "snapshot": later,
        })
        self.assertEqual(first["trials"][0]["hypothesisKey"], third["trials"][0]["hypothesisKey"])
        self.assertNotEqual(first["trials"][0]["evaluationKey"], third["trials"][0]["evaluationKey"])
        self.assertNotEqual(first["inputSha256"], third["inputSha256"])

    def test_keys_use_the_shared_deterministic_format(self):
        from hashlib import sha256

        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        report = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=8.0)]))
        trial = report["trials"][0]
        self.assertEqual(trial["hypothesisKey"], "momentum:1:20:1:8:BTC-USDT-SWAP:4H:6:3:2")
        selection = "selection:familySize=24;alpha=0x1.999999999999ap-5;decisionPolicy=1"
        expected = sha256(
            f"{report['inputSha256']}|{trial['hypothesisKey']}|{selection}".encode()
        ).hexdigest()
        self.assertEqual(trial["evaluationKey"], expected)
        self.assertEqual(
            trial["rawMetricsKey"],
            sha256(f"{report['inputSha256']}|{trial['hypothesisKey']}".encode()).hexdigest(),
        )
        self.assertEqual(len(trial["evaluationKey"]), 64)
        self.assertEqual(trial["evaluationKey"], trial["evaluationKey"].lower())

    def test_cost_bps_compact_token_matches_an_integer_cost(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        integer = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=8)]))
        floating = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=8.0)]))
        self.assertEqual(integer["trials"][0]["hypothesisKey"], floating["trials"][0]["hypothesisKey"])
        self.assertEqual(integer["trials"][0]["evaluationKey"], floating["trials"][0]["evaluationKey"])
        self.assertTrue(integer["trials"][0]["hypothesisKey"].split(":")[4].isdigit())

    def test_target_inst_ids_restricts_trials_without_changing_frozen_input_digest(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        data = snapshot(closes)
        data["series"].append({"instId": "ETH-USDT-SWAP", "closes": closes})
        _, full_request = request_for(closes, familySize=4)
        full_request["snapshot"] = data
        _, filtered_request = request_for(closes, familySize=2)
        filtered_request["snapshot"] = data
        filtered_request["targetInstIds"] = ["ETH-USDT-SWAP"]
        full = search(data, full_request)
        filtered = search(data, filtered_request)
        self.assertEqual(full["inputSha256"], filtered["inputSha256"])
        self.assertEqual(1, len(filtered["trials"]))
        self.assertEqual("ETH-USDT-SWAP", filtered["trials"][0]["instId"])
        self.assertEqual(filtered["plan"]["registeredMarkets"], 1)

    def test_duplicate_hypothesis_is_eliminated_and_points_at_the_first_trial(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        report = search(*request_for(closes, hypotheses=[hypothesis(), hypothesis()]))
        first, second = report["trials"]
        self.assertEqual(first["status"], "CANDIDATE")
        self.assertIsNone(first["duplicateOf"])
        self.assertEqual(second["status"], "ELIMINATED")
        self.assertEqual(second["stage"], "DEDUPLICATION")
        self.assertEqual(second["duplicateOf"], first["trialId"])
        self.assertEqual(second["evaluationKey"], first["evaluationKey"])
        self.assertEqual(report["budget"]["attemptedTrials"], 1)

    def test_cost_after_contribution_and_multiplicity_control_are_recorded(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        report = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=0)], familySize=10))
        trial = report["trials"][0]
        self.assertEqual(trial["development"]["samples"], 32)
        self.assertAlmostEqual(trial["pValue"], 0.0)
        self.assertAlmostEqual(trial["adjustedPValue"], 0.0)
        self.assertGreater(trial["costAdjustedContribution"], 0)
        self.assertEqual(trial["costBps"], 0)
        expensive = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=50)]))
        self.assertLess(expensive["trials"][0]["costAdjustedContribution"],
                        trial["costAdjustedContribution"])
        wrong_direction = search(*request_for(closes, hypotheses=[hypothesis(direction=-1)]))
        self.assertEqual(wrong_direction["trials"][0]["status"], "ELIMINATED")
        self.assertEqual(wrong_direction["trials"][0]["stage"], "DEVELOPMENT")
        self.assertIsNone(wrong_direction["trials"][0]["holdout"])

    def test_family_size_multiplies_the_adjusted_p_value(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        small = search(*request_for(closes, familySize=1))
        large = search(*request_for(closes, familySize=50))
        self.assertEqual(small["trials"][0]["pValue"], large["trials"][0]["pValue"])
        self.assertAlmostEqual(large["trials"][0]["adjustedPValue"],
                               min(1.0, large["trials"][0]["pValue"] * 50))
        self.assertNotEqual(small["planSha256"], large["planSha256"])

    def test_tied_samples_inside_buckets_are_order_independent_with_complete_evidence(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        values = [0, 0, 1, 1, 2, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 11, 12, 13]
        observations = [(index, float(value), index * 0.0001)
                        for index, value in enumerate(values)]
        holdout = [(index, float(index), index * 0.0001) for index in range(18, 30)]

        with patch.object(factor_scan, "_sample_pairs", return_value=(observations, holdout)):
            forward = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=2)]))
        with patch.object(factor_scan, "_sample_pairs",
                          return_value=(list(reversed(observations)), holdout)):
            reversed_result = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=2)]))

        first = forward["trials"][0]
        second = reversed_result["trials"][0]
        self.assertEqual(first["development"]["rankIc"], second["development"]["rankIc"])
        self.assertEqual(first["costAdjustedContribution"], second["costAdjustedContribution"])
        self.assertEqual(first["development"]["costEvidence"], second["development"]["costEvidence"])
        evidence = first["development"]["costEvidence"]
        self.assertEqual(evidence["bucketRule"]["method"], "disjoint_equal_count_tertiles_v1")
        self.assertFalse(evidence["bucketRule"]["orderDependent"])
        self.assertEqual(evidence["effectiveSamples"], 12)
        self.assertEqual(evidence["resultSummary"]["status"], "IDENTIFIED")
        self.assertEqual(len(evidence["resultSha256"]), 64)
        self.assertEqual(len(first["development"]["sampleWindow"]["sampleIndices"]), 18)
        self.assertEqual(first["development"]["sampleWindow"]["sampleIndicesSha256"],
                         second["development"]["sampleWindow"]["sampleIndicesSha256"])
        self.assertTrue(first["evidenceSummary"]["independentHoldout"])
        self.assertEqual(forward["resultSummary"]["trialCounts"]["CANDIDATE"], 1)

    def test_boundary_ties_omit_cost_contribution_and_eliminate_without_using_order(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        lower_boundary = [0, 0, 1, 1, 1, 1, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12]
        upper_boundary = [0, 1, 2, 3, 4, 5, 6, 7, 8, 11, 11, 11, 11, 11, 12, 13, 14, 15]
        for name, values in (("lower", lower_boundary), ("upper", upper_boundary)):
            with self.subTest(boundary=name):
                observations = [(index, float(value), index * 0.0001)
                                for index, value in enumerate(values)]
                with patch.object(factor_scan, "_sample_pairs",
                                  return_value=(observations, observations)):
                    report = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=0)]))
                with patch.object(factor_scan, "_sample_pairs",
                                  return_value=(list(reversed(observations)), observations)):
                    reversed_report = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=0)]))
                trial = report["trials"][0]
                reversed_trial = reversed_report["trials"][0]
                self.assertEqual(trial["status"], "ELIMINATED")
                self.assertEqual(trial["stage"], "DEVELOPMENT")
                self.assertEqual(trial["reason"], "DEVELOPMENT_TERTILE_BOUNDARY_TIE")
                self.assertIsNone(trial["costAdjustedContribution"])
                evidence = trial["development"]["costEvidence"]
                self.assertEqual(evidence["resultSummary"]["status"], "INDETERMINATE_BOUNDARY_TIE")
                self.assertEqual(evidence["effectiveSamples"], 0)
                self.assertTrue(
                    evidence["resultSummary"]["lowerBoundaryTie"]
                    or evidence["resultSummary"]["upperBoundaryTie"]
                )
                self.assertEqual(trial["development"]["rankIc"],
                                 reversed_trial["development"]["rankIc"])
                self.assertIsNone(reversed_trial["costAdjustedContribution"])
                self.assertEqual(evidence, reversed_trial["development"]["costEvidence"])

    def test_family_size_and_alpha_change_derived_key_and_elimination_under_same_raw_metrics(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        development = [(index, float(index), index * 0.0002) for index in range(24)]
        holdout = [(index, float(index), index * 0.0001) for index in range(24, 36)]
        fixed_rank = lambda pairs: {"samples": len(pairs), "rankIc": 0.5, "pValue": 0.01}

        with patch.object(factor_scan, "_sample_pairs", return_value=(development, holdout)), \
                patch.object(factor_scan, "_rank_ic_and_p_value", side_effect=fixed_rank):
            one = search(*request_for(closes, familySize=1, alpha=0.02))
            large_family = search(*request_for(closes, familySize=100, alpha=0.02))
            stricter_alpha = search(*request_for(closes, familySize=1, alpha=0.005))

        first = one["trials"][0]
        second = large_family["trials"][0]
        third = stricter_alpha["trials"][0]
        self.assertEqual(first["hypothesisKey"], second["hypothesisKey"])
        self.assertEqual(first["rawMetricsKey"], second["rawMetricsKey"])
        self.assertNotEqual(first["evaluationKey"], second["evaluationKey"])
        self.assertNotEqual(first["evaluationKey"], third["evaluationKey"])
        self.assertEqual(first["status"], "CANDIDATE")
        self.assertEqual(first["reason"], "DEVELOPMENT_AND_HOLDOUT_CONFIRMED")
        self.assertEqual(second["status"], "ELIMINATED")
        self.assertEqual(second["reason"], "ADJUSTED_P_VALUE_ABOVE_ALPHA")
        self.assertEqual(third["status"], "ELIMINATED")
        self.assertEqual(third["reason"], "ADJUSTED_P_VALUE_ABOVE_ALPHA")
        self.assertEqual(first["adjustedPValue"], 0.01)
        self.assertEqual(second["adjustedPValue"], 1.0)
        self.assertEqual(first["selectionPolicy"]["familySize"], 1)
        self.assertEqual(second["selectionPolicy"]["familySize"], 100)
        self.assertEqual(one["resultSummary"]["independentCandidateCount"], 1)

    def test_non_positive_holdout_increment_is_eliminated_and_keeps_cost_evidence(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        development = [(index, float(index), index * 0.0002) for index in range(24)]
        holdout = [(index, float(index), index * 0.00005) for index in range(24, 36)]

        with patch.object(factor_scan, "_sample_pairs", return_value=(development, holdout)):
            report = search(*request_for(closes, hypotheses=[hypothesis(cost_bps=20)], familySize=1))

        trial = report["trials"][0]
        self.assertGreater(trial["costAdjustedContribution"], 0)
        self.assertLessEqual(trial["holdout"]["costAdjustedContribution"], 0)
        self.assertEqual(trial["status"], "ELIMINATED")
        self.assertEqual(trial["stage"], "HOLDOUT")
        self.assertEqual(trial["reason"], "HOLDOUT_COST_NOT_POSITIVE")
        self.assertEqual(trial["holdout"]["costEvidence"]["resultSummary"]["status"], "IDENTIFIED")
        self.assertFalse(trial["evidenceSummary"]["independentHoldout"])

    def test_expanded_window_overlapping_holdout_records_range_for_independent_period_check(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        earlier = search(*request_for(closes))
        later_snapshot = snapshot(closes)
        later_snapshot["closedThrough"] += INTERVALS["4H"]
        later_request = request_for(closes)[1]
        later_request["snapshot"] = later_snapshot
        later = search(later_snapshot, later_request)

        earlier_trial = earlier["trials"][0]
        later_trial = later["trials"][0]
        earlier_window = earlier_trial["holdout"]["sampleWindow"]
        later_window = later_trial["holdout"]["sampleWindow"]
        self.assertEqual(earlier_trial["hypothesisKey"], later_trial["hypothesisKey"])
        self.assertNotEqual(earlier_trial["evaluationKey"], later_trial["evaluationKey"])
        self.assertLessEqual(earlier_window["firstFeatureAtMs"], later_window["lastFeatureAtMs"])
        self.assertLessEqual(later_window["firstFeatureAtMs"], earlier_window["lastFeatureAtMs"])
        self.assertEqual(earlier_window["bar"], "4H")
        self.assertGreaterEqual(len(earlier_window["sampleIndices"]), 8)

    def test_budget_exhaustion_records_every_remaining_trial(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        hypotheses = [hypothesis(formula_id=name) for name in ("momentum", "deviation", "volatility")]
        report = search(*request_for(closes, hypotheses=hypotheses, budget={"maxTrials": 1, "remainingMs": 30_000}))
        self.assertEqual(len(report["trials"]), 3)
        self.assertEqual(report["trials"][0]["status"], "CANDIDATE")
        self.assertEqual(report["trials"][1]["status"], "BUDGET_EXHAUSTED")
        self.assertEqual(report["trials"][2]["status"], "BUDGET_EXHAUSTED")
        self.assertEqual(report["trials"][1]["reason"], "TRIAL_BUDGET")
        self.assertTrue(report["budget"]["exhausted"])
        self.assertEqual(report["budget"]["attemptedTrials"], 1)
        self.assertEqual(report["budget"]["completedTrials"], 1)

    def test_budget_exhaustion_covers_all_pre_registered_market_trials(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        hypotheses = [hypothesis(formula_id=name) for name in ("momentum", "deviation", "volatility")]
        data, request = request_for(
            closes, hypotheses=hypotheses, familySize=6,
            budget={"maxTrials": 2, "remainingMs": 30_000})
        data["series"].append({"instId": "ETH-USDT-SWAP", "closes": closes})
        report = search(data, request)
        self.assertEqual(len(report["trials"]), 6)
        self.assertEqual([trial["instId"] for trial in report["trials"][:2]],
                         ["BTC-USDT-SWAP", "ETH-USDT-SWAP"])
        self.assertTrue(all(trial["status"] == "BUDGET_EXHAUSTED" for trial in report["trials"][2:]))
        self.assertEqual(report["budget"]["attemptedTrials"], 2)

    def test_wall_clock_budget_marks_the_running_trial_and_the_rest(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        hypotheses = [hypothesis(formula_id=name) for name in ("momentum", "deviation", "volatility")]
        initial = [0.0, 0.0]

        def clock():
            return initial.pop(0) if initial else 5.0

        report = search(*request_for(closes, hypotheses=hypotheses,
                                      budget={"maxTrials": 3, "remainingMs": 1}),
                        monotonic=clock)
        statuses = [trial["status"] for trial in report["trials"]]
        self.assertEqual(statuses[0], "TIMED_OUT")
        self.assertEqual(statuses[1], "BUDGET_EXHAUSTED")
        self.assertEqual(statuses[2], "BUDGET_EXHAUSTED")
        self.assertEqual(report["trials"][0]["reason"], "WALL_TIME_BUDGET")
        self.assertEqual(report["budget"]["reason"], "WALL_TIME_BUDGET")

    def test_failed_trial_is_reported_without_dropping_other_trials(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        real = factor_scan._evaluate_search_trial

        def evaluate(snapshot, item, series, family_size, alpha):
            if item["formulaId"] == "deviation":
                raise RuntimeError("fixture failure")
            return real(snapshot, item, series, family_size, alpha)

        with patch.object(factor_scan, "_evaluate_search_trial", side_effect=evaluate):
            report = search(*request_for(
                closes, hypotheses=[hypothesis(), hypothesis(formula_id="deviation"),
                                    hypothesis(formula_id="volatility")]))
        self.assertEqual(report["trials"][0]["status"], "CANDIDATE")
        self.assertIn(report["trials"][2]["status"], {"CANDIDATE", "ELIMINATED"})
        self.assertIsNotNone(report["trials"][2]["development"])
        failed = report["trials"][1]
        self.assertEqual(failed["stage"], "EVALUATION")
        self.assertEqual(failed["reason"], "EVALUATION_FAILED:RuntimeError")
        self.assertIsNone(failed["development"])
        self.assertIsNone(failed["holdout"])
        self.assertTrue(failed["invalidationCondition"])
        self.assertEqual(report["budget"]["attemptedTrials"], 3)
        self.assertEqual(report["budget"]["completedTrials"], 2)

    def test_search_reports_registration_metadata_for_every_trial(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        report = search(*request_for(closes))
        self.assertEqual(report["methodVersion"], 3)
        self.assertEqual(report["searchVersion"], 2)
        self.assertEqual(len(report["inputSha256"]), 64)
        self.assertEqual(len(report["planSha256"]), 64)
        trial = report["trials"][0]
        for field in ("evaluationKey", "hypothesisKey", "formulaId", "formulaVersion", "instId", "source",
                      "applicableMarket", "predictionTarget", "direction", "lookbackBars", "costBps", "status",
                      "stage", "reason", "development", "holdout", "pValue", "adjustedPValue",
                      "costAdjustedContribution", "invalidationCondition", "duplicateOf"):
            self.assertIn(field, trial)
        self.assertEqual(trial["source"], "snapshot.closes")
        self.assertEqual(trial["applicableMarket"], "USDT_PERPETUAL")
        self.assertEqual(trial["lookbackBars"], 20)


class FactorServerTest(unittest.TestCase):
    def setUp(self):
        import sys
        import types

        self.saved = {}
        stubs = {
            "runner": {"InputError": type("InputError", (Exception,), {}), "engine_info": lambda: {},
                       "run_backtest": lambda payload: {}, "templates": lambda: {}},
            "live": {"LiveRegistry": type("LiveRegistry", (), {"__init__": lambda self: None})},
            "research": {"run_research": lambda payload: {}},
            "robustness": {"run_robustness": lambda payload: {}},
            "out_of_sample": {"run_out_of_sample": lambda payload: {}},
            "candidate_workbench": {"compare": lambda payload: {}},
            "fusion_experiment": {"run_experiment": lambda payload: {}},
            "btc_breakout_events": {"from_project_history": lambda payload: {}},
            "public_sources": {"collect_public_source": lambda path: {},
                               "PublicSourceError": type("PublicSourceError", (Exception,), {})},
        }
        for name, attributes in stubs.items():
            self.saved[name] = sys.modules.get(name)
            module = types.ModuleType(name)
            for key, value in attributes.items():
                setattr(module, key, value)
            sys.modules[name] = module
        self.saved["server"] = sys.modules.get("server")
        sys.modules.pop("server", None)
        import server
        self.server = server

    def tearDown(self):
        import sys

        for name, module in self.saved.items():
            if module is None:
                sys.modules.pop(name, None)
            else:
                sys.modules[name] = module

    def test_server_exposes_scan_and_search_without_touching_live_paths(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        data, request = request_for(closes)
        report = self.server.run_factor_search(data, request)
        self.assertEqual(report["methodVersion"], 3)
        self.assertEqual(len(report["trials"]), 1)
        self.assertTrue(self.server.FACTOR_SEARCH_SLOTS.acquire(blocking=False))
        self.server.FACTOR_SEARCH_SLOTS.release()

    def test_server_rejects_invalid_search_payloads(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        data, request = request_for(closes)
        request["hypotheses"][0]["formulaId"] = "unknown"
        with self.assertRaises(ValueError):
            self.server.run_factor_search(data, request)

    def test_http_bridge_keeps_scan_and_adds_bounded_search(self):
        import threading
        import urllib.error
        import urllib.request

        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        data, request = request_for(closes)
        httpd = self.server.QuantHttpServer(("127.0.0.1", 0), self.server.Handler)
        thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        thread.start()
        base = f"http://127.0.0.1:{httpd.server_address[1]}"

        def post(path, payload):
            encoded = json.dumps(payload).encode()
            operation = urllib.request.Request(base + path, data=encoded, method="POST",
                                               headers={"Content-Type": "application/json"})
            with urllib.request.urlopen(operation, timeout=5) as response:
                return response.status, json.loads(response.read())

        try:
            status, report = post("/factors/search", request)
            self.assertEqual(status, 200)
            self.assertEqual(report["methodVersion"], 3)
            status, legacy = post("/factors/scan", data)
            self.assertEqual(status, 200)
            self.assertEqual(legacy["methodVersion"], 1)
            invalid = {**request, "hypotheses": [hypothesis(formula_id="not-allowed")]}
            with self.assertRaises(urllib.error.HTTPError) as rejected:
                post("/factors/search", invalid)
            self.assertEqual(rejected.exception.code, 422)
        finally:
            httpd.shutdown()
            httpd.server_close()
            thread.join(5)
