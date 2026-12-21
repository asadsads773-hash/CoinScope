from copy import deepcopy
from hashlib import sha256
from http.client import HTTPConnection
from math import isclose
import json
from threading import Thread
import unittest
from unittest.mock import patch

from factor_scan import FACTOR_REGISTRY
from fusion_experiment import run_experiment
from multifactor_fusion import (
    ALGORITHM_VERSION,
    EXPERIMENT_TYPE,
    FIXED_CONDITIONS,
    LEGACY_ALGORITHM_VERSION,
    _evaluate,
    _subset_contribution,
    run_legacy_multifactor_experiment,
    run_multifactor_experiment,
)


STEP = 14_400_000
BARS = 300
IDS = ["BTC-USDT-SWAP", "ETH-USDT-SWAP", "SOL-USDT-SWAP", "XRP-USDT-SWAP"]


def fusion_data(reversing=False):
    closed_through = 1_000 * STEP
    start = closed_through - BARS * STEP
    returns = []
    for index in range(BARS):
        if not reversing:
            row = [0.0004 * (2.5 - asset) for asset in range(4)]
        elif index < 217:
            row = [0.002 * (2.5 - asset) for asset in range(4)]
        else:
            trailing = [sum(returns[offset][asset] for offset in range(max(0, index - 20), index))
                        for asset in range(4)]
            order = sorted(range(4), key=lambda asset: (-trailing[asset], asset))
            row = [0.0] * 4
            for rank, asset in enumerate(order):
                row[asset] = 0.004 * (rank - 1.5)
        returns.append(row)
    opens = [[100.0 * (asset + 1)] for asset in range(4)]
    for row in returns:
        for asset in range(4):
            opens[asset].append(opens[asset][-1] * (1.0 + row[asset]))
    series = []
    for asset, inst_id in enumerate(IDS):
        rows = []
        for index in range(BARS):
            opening = opens[asset][index]
            close = opens[asset][index + 1]
            rows.append([
                start + index * STEP,
                opening,
                max(opening, close) * 1.001,
                min(opening, close) * 0.999,
                close,
            ])
        series.append({"instId": inst_id, "rows": rows})
    return {
        "experimentType": EXPERIMENT_TYPE,
        "bar": "4H",
        "bars": BARS,
        "horizon": 6,
        "closedThrough": closed_through,
        "series": series,
    }


def group(report, group_id):
    return next(item for item in report["groups"] if item["id"] == group_id)


class MultiFactorFusionTests(unittest.TestCase):
    def test_duplicate_factor_is_clustered_and_never_amplifies_weight(self):
        duplicate = dict(FACTOR_REGISTRY[0], id="momentum_copy")
        report = run_multifactor_experiment(fusion_data(), [FACTOR_REGISTRY[0], duplicate])
        self.assertEqual(report["correlations"]["matrix"], [[1.0, 1.0], [1.0, 1.0]])
        self.assertEqual(len(report["clusters"]), 1)
        self.assertEqual(report["clusters"][0]["members"], ["momentum", "momentum_copy"])
        self.assertAlmostEqual(report["clusters"][0]["weight"], 1.0)
        self.assertAlmostEqual(report["factors"][0]["weight"], 0.5)
        self.assertAlmostEqual(report["factors"][1]["weight"], 0.5)
        self.assertEqual(group(report, "fusion")["summary"], group(report, "single:momentum")["summary"])
        for factor in report["factors"]:
            self.assertEqual(factor["leaveOneOutDelta"], 0.0)
            self.assertEqual(factor["groupStrategyDelta"], 0.0)
            self.assertTrue(factor["noIncrement"])
            self.assertFalse(factor["negativeIncrement"])

    def test_negative_and_zero_increment_samples_are_retained(self):
        constant = dict(FACTOR_REGISTRY[0], id="constant", kind="constant", formula="0")
        report = run_multifactor_experiment(fusion_data(reversing=True),
                                            [FACTOR_REGISTRY[0], constant])
        momentum = next(item for item in report["factors"] if item["id"] == "momentum")
        zero = next(item for item in report["factors"] if item["id"] == "constant")
        self.assertEqual(momentum["trainIc"], 1.0)
        self.assertTrue(momentum["negativeIncrement"] or momentum["groupStrategyDelta"] < 0)
        self.assertLess(momentum["groupStrategyDelta"], 0)
        self.assertIsInstance(momentum["groupStrategyDelta"], float)
        self.assertAlmostEqual(momentum["coverageAndSkipDelta"],
                               momentum["groupStrategyDelta"] - momentum["leaveOneOutDelta"],
                               places=12)
        self.assertEqual(zero["weight"], 0.0)
        self.assertTrue(zero["noIncrement"])
        self.assertEqual(zero["leaveOneOutDelta"], 0.0)
        self.assertEqual(zero["groupStrategyDelta"], 0.0)
        self.assertTrue(group(report, "without:momentum"))
        self.assertTrue(group(report, "without:constant"))
        self.assertTrue(report["contribution"]["momentum"]["negativeIncrement"]
                        or report["contribution"]["momentum"]["coverageAndSkipDelta"] < 0)

    def test_evaluation_mutation_never_changes_training_weights_or_correlations(self):
        original_data = fusion_data(reversing=True)
        original = run_multifactor_experiment(original_data)
        changed_data = deepcopy(original_data)
        for series in changed_data["series"]:
            for row in series["rows"][217:]:
                row[1] *= 1.11
                row[2] *= 1.11
                row[3] *= 1.11
                row[4] *= 1.11
        changed = run_multifactor_experiment(changed_data)
        self.assertNotEqual(original["inputSha256"], changed["inputSha256"])
        self.assertEqual(original["registryDigest"], changed["registryDigest"])
        self.assertEqual(original["training"], changed["training"])
        self.assertEqual(original["correlations"], changed["correlations"])
        self.assertEqual(
            [(item["id"], item["trainIc"], item["orientation"], item["weight"]) for item in original["factors"]],
            [(item["id"], item["trainIc"], item["orientation"], item["weight"]) for item in changed["factors"]],
        )
        self.assertNotEqual(group(original, "fusion")["summary"], group(changed, "fusion")["summary"])
        self.assertLessEqual(original["training"]["toAt"], original["evaluation"]["fromAt"])

    def test_missing_values_are_counted_without_interpolation(self):
        data = fusion_data()
        for row in data["series"][-1]["rows"]:
            row[1] = row[2] = row[3] = row[4] = 100.0
        report = run_multifactor_experiment(data)
        deviation = next(item for item in report["factors"] if item["id"] == "deviation")
        self.assertGreater(deviation["missingTraining"], 0)
        self.assertGreater(deviation["missingEvaluation"], 0)
        self.assertTrue(any("deviation" in period["missingFactors"]
                            for item in report["groups"] for period in item["periods"]
                            if "deviation" in item["factorIds"]))

    def test_leave_one_out_and_same_direction_exposure_benchmark_reconcile_by_hand(self):
        report = run_multifactor_experiment(fusion_data(reversing=True))
        fusion = group(report, "fusion")
        for factor in report["factors"]:
            without = group(report, f"without:{factor['id']}")
            contribution = report["contribution"][factor["id"]]
            self.assertTrue(isclose(factor["groupStrategyDelta"], contribution["delta"],
                                    abs_tol=2e-12))
            fusion_periods = {item["sampleIndex"]: item for item in fusion["periods"]}
            without_periods = {item["sampleIndex"]: item for item in without["periods"]}
            expected = sum(left["net"] - right["net"]
                           for index, left in fusion_periods.items()
                           if index in without_periods
                           and {key for key, value in left["weights"].items() if value != 0}
                           == {key for key, value in without_periods[index]["weights"].items() if value != 0}
                           and all(isclose(left[key], without_periods[index][key], abs_tol=1e-12)
                                   for key in ("longExposure", "shortExposure",
                                               "grossExposure", "signedExposure"))
                           for right in [without_periods[index]])
            self.assertTrue(isclose(factor["leaveOneOutDelta"], expected, abs_tol=2e-12))
            self.assertTrue(isclose(contribution["subsetContribution"], expected,
                                    abs_tol=2e-12))
            self.assertTrue(isclose(contribution["coverageAndSkipDelta"],
                                    contribution["delta"] - expected, abs_tol=2e-12))

        cost_rate = FIXED_CONDITIONS["costBpsPerSide"] / 10_000.0
        open_rate = FIXED_CONDITIONS["openCostBps"] / 10_000.0
        close_rate = FIXED_CONDITIONS["closeCostBps"] / 10_000.0
        for item in report["groups"]:
            self.assertEqual(item["comparability"], report["groups"][0]["comparability"])
            for period in item["periods"]:
                weights = period["weights"]
                returns = period["returns"]
                gross = sum(abs(value) for value in weights.values())
                signed = sum(weights.values())
                long_exposure = sum(value for value in weights.values() if value > 0)
                short_exposure = -sum(value for value in weights.values() if value < 0)
                self.assertAlmostEqual(period["grossExposure"], gross, places=12)
                self.assertAlmostEqual(period["signedExposure"], signed, places=12)
                self.assertAlmostEqual(period["longExposure"], long_exposure, places=12)
                self.assertAlmostEqual(period["shortExposure"], short_exposure, places=12)
                self.assertAlmostEqual(gross, 1.0, places=12)
                self.assertAlmostEqual(signed, 0.0, places=12)
                self.assertEqual(period["entryAt"], period["signalAt"])
                self.assertEqual(period["exitAt"] - period["entryAt"],
                                 report["horizon"] * STEP)
                expected_gross = sum(weights[key] * returns[key] for key in weights)
                expected_cost = sum(abs(weights[key]) * (open_rate
                                                         + (1.0 + returns[key]) * close_rate)
                                    for key in weights)
                market = sum(returns.values()) / len(returns)
                expected_benchmark = signed * market - gross * (
                    open_rate + (1.0 + market) * close_rate)
                self.assertTrue(isclose(period["grossPnl"], expected_gross, abs_tol=2e-12))
                self.assertTrue(isclose(period["cost"], expected_cost, abs_tol=2e-12))
                self.assertTrue(isclose(period["net"], expected_gross - expected_cost, abs_tol=2e-12))
                self.assertTrue(isclose(period["benchmarkNet"], expected_benchmark, abs_tol=2e-12))
                self.assertTrue(isclose(period["deltaVsBaseline"],
                                        period["net"] - period["benchmarkNet"], abs_tol=2e-12))

    def test_zero_flat_and_up_down_periods_match_explicit_two_side_costs(self):
        step = 3_600_000
        registry = [{"id": "f", "version": 1, "kind": "constant", "lookback": 2, "formula": "1"}]
        cases = [
            ({"A-USDT-SWAP": 0.0, "B-USDT-SWAP": 0.0}, 0.0, 0.002, 0.0, 0.002, 0.0),
            ({"A-USDT-SWAP": 0.01, "B-USDT-SWAP": -0.002}, 0.006, 0.002004, 0.004, 0.002004, 0.006),
            ({"A-USDT-SWAP": -0.01, "B-USDT-SWAP": 0.02}, -0.015, 0.002005, 0.005, 0.002005, -0.015),
        ]
        for returns, gross, cost, market, benchmark_cost, delta in cases:
            series = []
            for index, inst_id in enumerate(("A-USDT-SWAP", "B-USDT-SWAP")):
                prices = [100.0, 100.0, 100.0 * (1.0 + returns[inst_id])]
                series.append({"instId": inst_id, "rows": [
                    [offset * step, price, price, price, price]
                    for offset, price in enumerate(prices)]})
            sample = {
                "index": 0,
                "returns": returns,
                "factors": {"f": {"raw": {"A-USDT-SWAP": 1.0, "B-USDT-SWAP": 0.0},
                                  "rank": {"A-USDT-SWAP": 1.0, "B-USDT-SWAP": -1.0}, "ic": None}},
            }
            evaluated = _evaluate(
                series, registry, [], [sample], ["f"], {"f": 1.0}, {"f": 1},
                "1H", 1, FIXED_CONDITIONS["costBpsPerSide"])
            period = evaluated["periods"][0]
            self.assertTrue(isclose(period["grossPnl"], gross, abs_tol=2e-12))
            self.assertTrue(isclose(period["cost"], cost, abs_tol=2e-12))
            self.assertTrue(isclose(period["net"], gross - cost, abs_tol=2e-12))
            self.assertTrue(isclose(period["marketReturn"], market, abs_tol=2e-12))
            self.assertTrue(isclose(period["benchmarkCost"], benchmark_cost, abs_tol=2e-12))
            self.assertTrue(isclose(period["benchmarkNet"], -benchmark_cost, abs_tol=2e-12))
            self.assertTrue(isclose(period["deltaVsBaseline"], delta, abs_tol=2e-12))

    def test_equal_exposure_subset_and_coverage_difference_are_separate(self):
        first_weights = {"A": 0.4, "B": 0.2, "C": -0.1, "D": -0.5}
        second_weights = {"A": 0.2, "B": 0.4, "C": -0.5, "D": -0.1}

        def period(index, net, weights, gross):
            return {"sampleIndex": index, "net": net, "weights": weights,
                    "longExposure": gross / 2, "shortExposure": gross / 2,
                    "grossExposure": gross, "signedExposure": 0.0}
        fusion = {"periods": [period(1, 0.04, first_weights, 1.2),
                              period(2, 0.02, first_weights, 1.2),
                              period(3, 0.03, first_weights, 1.2)],
                  "summary": {"net": 0.09, "periods": 3, "skippedPeriods": 0}}
        without = {"periods": [period(1, 0.03, second_weights, 1.2),
                               period(2, 0.01, second_weights, 1.0),
                               period(4, 0.0, second_weights, 1.2)],
                   "summary": {"net": 0.04, "periods": 3, "skippedPeriods": 1}}
        result = _subset_contribution(fusion, without, "f")
        self.assertEqual(result["matchedSamples"], 2)
        self.assertEqual(result["recomputedSamples"], 1)
        self.assertAlmostEqual(result["subsetContribution"], 0.01, places=12)
        self.assertAlmostEqual(result["groupStrategyDelta"], 0.05, places=12)
        self.assertAlmostEqual(result["coverageAndSkipDelta"], 0.04, places=12)
        disjoint = _subset_contribution(
            {"periods": [period(9, 0.01, first_weights, 1.2)],
             "summary": {"net": 0.01, "periods": 1, "skippedPeriods": 0}},
            {"periods": [period(10, 0.01, second_weights, 1.2)],
             "summary": {"net": 0.01, "periods": 1, "skippedPeriods": 0}},
            "f",
        )
        self.assertFalse(disjoint["comparable"])
        self.assertEqual(disjoint["recomputedSamples"], 0)
        self.assertFalse(disjoint["negativeIncrement"])
        self.assertFalse(disjoint["noIncrement"])

    def test_legacy_report_retains_old_formula_and_limitations(self):
        current_data = fusion_data()
        current_report = run_multifactor_experiment(current_data)
        current_period = group(current_report, "fusion")["periods"][0]
        self.assertAlmostEqual(current_period["cost"], 0.0020024, places=6)
        self.assertAlmostEqual(current_period["benchmarkCost"], 0.0020024, places=6)
        current = current_data
        legacy = run_legacy_multifactor_experiment(current)
        self.assertEqual(legacy["algorithmVersion"], LEGACY_ALGORITHM_VERSION)
        self.assertTrue(legacy["notCurrentAlgorithm"])
        self.assertIn("STRATEGY_CHARGES_EXIT_NOTIONAL_ONLY", legacy["legacyLimitations"])
        self.assertEqual(legacy["conditions"]["costBasis"], "EXIT_NOTIONAL_ONLY")
        self.assertTrue(any("LEGACY_COST" in item["benchmarkMethod"]
                            for item in legacy["groups"]))
        legacy_period = group(legacy, "fusion")["periods"][0]
        self.assertAlmostEqual(legacy_period["cost"], 0.0010024, places=6)
        self.assertAlmostEqual(legacy_period["benchmarkCost"], 0.0020024, places=6)
        self.assertEqual(run_experiment(dict(current, algorithmVersion=LEGACY_ALGORITHM_VERSION)),
                         legacy)
        self.assertNotEqual(legacy["groups"], run_multifactor_experiment(current)["groups"])
        with self.assertRaisesRegex(ValueError, "algorithm version"):
            run_experiment(dict(current, algorithmVersion="broken"))

    def test_missing_data_no_signal_and_skip_coverage_differences_are_retained(self):
        data = fusion_data()
        for row in data["series"][-1]["rows"]:
            row[1] = row[2] = row[3] = row[4] = 100.0
        report = run_multifactor_experiment(data)
        for group_item in report["groups"]:
            for period in group_item["periods"]:
                self.assertTrue(any(factor_id in period["missingFactors"]
                                    for factor_id in group_item["factorIds"])
                                or abs(period["weights"].get(IDS[-1], 0.0)) <= 0.25)
        self.assertTrue(any(item["missing"] > 0
                            for group_item in report["groups"] for item in group_item["skipped"])
                        or any(period["missingFactors"]
                               for group_item in report["groups"] for period in group_item["periods"]))
        for factor_id, meta in report["contribution"].items():
            self.assertEqual(meta["coverageAndSkipDelta"],
                             meta["delta"] - meta["subsetContribution"])
        constants = [
            dict(FACTOR_REGISTRY[0], id="constant_a", kind="constant", formula="0"),
            dict(FACTOR_REGISTRY[0], id="constant_b", kind="constant", formula="0"),
        ]
        flat = run_multifactor_experiment(fusion_data(), constants)
        for group_item in flat["groups"]:
            self.assertEqual(group_item["periods"], [])
            self.assertTrue(group_item["skipped"])
            self.assertTrue(all(item["reason"] == "NO_CROSS_SECTIONAL_SIGNAL"
                                for item in group_item["skipped"]))

    def test_dispatch_reuses_run_experiment_without_legacy_worker_and_is_deterministic(self):
        data = fusion_data()
        first = run_experiment(data)
        second = run_multifactor_experiment(data)
        self.assertEqual(first, second)
        self.assertEqual(first["algorithmVersion"], ALGORITHM_VERSION)
        self.assertEqual(first["factorScan"]["module"], "factor_scan.py")
        self.assertEqual(len(first["inputSha256"]), 64)
        self.assertEqual(len(first["registryDigest"]), 64)
        with patch.dict("sys.modules", {"fusion_worker": None}):
            again = run_experiment(data)
        self.assertEqual(again, first)
        sourced = deepcopy(data)
        canonical_snapshot = {key: sourced[key] for key in (
            "experimentType", "bar", "bars", "horizon", "closedThrough", "series")}
        sourced["sourceDigest"] = sha256(json.dumps(
            canonical_snapshot, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
        ).hexdigest()
        echoed = run_experiment(sourced)
        self.assertEqual(echoed["inputSha256"], sourced["sourceDigest"])
        self.assertEqual(echoed["normalizedInputSha256"], sourced["sourceDigest"])
        self.assertEqual(len(echoed["experimentSha256"]), 64)
        with self.assertRaisesRegex(ValueError, "sourceDigest"):
            run_experiment(dict(data, sourceDigest="not-a-digest"))

    def test_fixed_conditions_and_incomplete_input_are_rejected(self):
        data = fusion_data()
        data["conditions"] = {"costBpsPerSide": 1}
        with self.assertRaisesRegex(ValueError, "fixed"):
            run_multifactor_experiment(data)
        incomplete = fusion_data()
        incomplete["series"][0]["rows"].pop()
        with self.assertRaisesRegex(ValueError, "exactly"):
            run_multifactor_experiment(incomplete)


class MultiFactorHttpTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import sys
        import types

        cls.saved = {}
        stubs = {
            "runner": {"InputError": type("InputError", (Exception,), {}), "engine_info": lambda: {},
                       "run_backtest": lambda payload: {}, "templates": lambda: {}},
            "live": {"LiveRegistry": type("LiveRegistry", (), {"__init__": lambda self: None})},
            "research": {"run_research": lambda payload: {}},
            "robustness": {"run_robustness": lambda payload: {}},
            "out_of_sample": {"run_out_of_sample": lambda payload: {}},
            "candidate_workbench": {"compare": lambda payload: {}},
            "btc_breakout_events": {"from_project_history": lambda payload: {}},
            "public_sources": {"collect_public_source": lambda path: {},
                               "PublicSourceError": type("PublicSourceError", (Exception,), {})},
        }
        for name, attributes in stubs.items():
            cls.saved[name] = sys.modules.get(name)
            module = types.ModuleType(name)
            for key, value in attributes.items():
                setattr(module, key, value)
            sys.modules[name] = module
        cls.saved["server"] = sys.modules.get("server")
        sys.modules.pop("server", None)
        import server

        cls.server = server

        class QuietHandler(server.Handler):
            def log_message(self, *_):
                pass

        cls.http = server.QuantHttpServer(("127.0.0.1", 0), QuietHandler)
        cls.thread = Thread(target=cls.http.serve_forever, daemon=True)
        cls.thread.start()
        cls.port = cls.http.server_port

    @classmethod
    def tearDownClass(cls):
        import sys

        cls.http.shutdown()
        cls.http.server_close()
        cls.thread.join(timeout=3)
        for name, module in cls.saved.items():
            if module is None:
                sys.modules.pop(name, None)
            else:
                sys.modules[name] = module

    def post(self, path, payload):
        connection = HTTPConnection("127.0.0.1", self.port, timeout=15)
        body = json.dumps(payload).encode("utf-8")
        connection.request("POST", path, body, {"Content-Type": "application/json"})
        response = connection.getresponse()
        result = response.status, json.loads(response.read())
        connection.close()
        return result

    def test_real_route_runs_once_and_does_not_call_live_runtime(self):
        with patch.object(self.server, "LIVE") as live:
            status, report = self.post("/factors/fusion", fusion_data())
            self.assertEqual(status, 200)
            self.assertEqual(report["algorithmVersion"], ALGORITHM_VERSION)
            live.start.assert_not_called()
            live.perform.assert_not_called()
            self.server.FUSION_BUSY.acquire()
            try:
                status, detail = self.post("/factors/fusion", fusion_data())
                self.assertEqual(status, 429)
                self.assertIn("正在运行", detail["detail"])
            finally:
                self.server.FUSION_BUSY.release()


if __name__ == "__main__":
    unittest.main()
