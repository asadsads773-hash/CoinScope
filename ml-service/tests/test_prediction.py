import copy
import json
import math
import os
from pathlib import Path
import tempfile
from threading import Event, Thread
import time
import unittest
from unittest.mock import patch

import numpy as np
import pandas as pd
from fastapi.testclient import TestClient

from config import DEFAULTS, config_hash, normalize_config
from engine import ModelMismatch, backtest, decide, load_model, new_classifier, predict, simulate, stop_or_take, train
from features import FEATURE_NAMES, HOUR, chronological_split, feature_frame, future_labels, prepared, validate_candles
from server import CPU_JOB, MAX_BODY_BYTES, app


def candles(count=800):
    last_time = int(time.time() * 1000) // HOUR * HOUR - HOUR
    start_time = last_time - (count - 1) * HOUR
    rows = []
    previous = 30000.0
    for index in range(count):
        close = 30000 + 1000 * math.sin(index / 7) + 400 * math.sin(index / 19) + index * 3
        volume = 100 + 20 * math.sin(index / 13)
        rows.append({"time": start_time + index * HOUR, "open": previous,
                     "high": max(previous, close) * 1.003, "low": min(previous, close) * .997,
                     "close": close, "volume": volume, "quoteVolume": volume * close})
        previous = close
    return rows


class ConfigurationTest(unittest.TestCase):
    def test_complete_defaults_and_canonical_hash(self):
        normalized = normalize_config({})
        self.assertEqual(set(normalized), set(DEFAULTS))
        self.assertEqual(config_hash({}), config_hash(normalized))
        self.assertEqual(config_hash({"feeRate": 0}), config_hash({"feeRate": 0.0}))

    def test_rejects_unknown_nonfinite_types_and_invalid_ranges(self):
        for invalid in [{"code": "eval()"}, {"horizon": True}, {"minProbability": float("nan")},
                        {"emaFast": 80, "emaSlow": 30}, {"riskFraction": 1},
                        {"allowShort": "false"}, {"rsiLongMin": 75, "rsiLongMax": 60}]:
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                normalize_config(invalid)


class DataFeatureTest(unittest.TestCase):
    def setUp(self):
        self.rows = candles()
        self.config = normalize_config({})

    def test_closed_contiguous_unique_ohlc_and_finite_validation(self):
        cases = []
        for mutation in [lambda r: r[1].update(time=r[0]["time"]),
                         lambda r: r[1].update(time=r[1]["time"] + 1),
                         lambda r: r[1].update(high=1),
                         lambda r: r[1].update(volume=float("inf")),
                         lambda r: r[-1].update(time=int(time.time() * 1000) // HOUR * HOUR)]:
            rows = copy.deepcopy(self.rows)
            mutation(rows)
            cases.append(rows)
        cases.append(self.rows[:599])
        cases.append(self.rows[:100] + self.rows[101:])
        for rows in cases:
            with self.assertRaises(ValueError):
                validate_candles(rows)

    def test_all_features_are_causal_under_future_rewrite(self):
        original = validate_candles(self.rows)
        changed_rows = copy.deepcopy(self.rows)
        for row in changed_rows[400:]:
            for key in ("open", "high", "low", "close", "volume", "quoteVolume"):
                row[key] *= 3
        changed = validate_candles(changed_rows)
        pd.testing.assert_frame_equal(feature_frame(original, self.config).iloc[:400], feature_frame(changed, self.config).iloc[:400])

    def test_last_horizon_labels_are_unknown_and_purged_from_fit(self):
        frame = validate_candles(self.rows)
        _, labels, _, indices = prepared(frame, self.config)
        self.assertTrue(labels.iloc[-self.config["horizon"]:].isna().all())
        self.assertEqual(indices[-1], len(frame) - self.config["horizon"] - 1)
        train_indices, test_indices = chronological_split(indices, self.config["horizon"])
        self.assertLess(train_indices[-1] + self.config["horizon"], test_indices[0])

    def test_volume_reference_excludes_current_candle(self):
        frame = validate_candles(self.rows)
        frame["volume"] = 100
        frame.loc[100, "volume"] = 1000
        self.assertAlmostEqual(feature_frame(frame, self.config).loc[100, "volumeRatio"], 10)

    def test_holdout_rewrite_does_not_change_purged_training_labels_or_features(self):
        frame = validate_candles(self.rows)
        features, labels, _, indices = prepared(frame, self.config)
        train_indices, test_indices = chronological_split(indices, self.config["horizon"])
        changed = frame.copy()
        for key in ("open", "high", "low", "close"):
            changed.loc[test_indices[0]:, key] *= 2
        changed_features, changed_labels, _, _ = prepared(changed, self.config)
        pd.testing.assert_frame_equal(features.loc[train_indices], changed_features.loc[train_indices])
        pd.testing.assert_series_equal(labels.loc[train_indices], changed_labels.loc[train_indices])

    def test_flat_prices_have_finite_neutral_features(self):
        frame = validate_candles(self.rows)
        for key in ("open", "high", "low", "close"):
            frame[key] = 100
        frame["volume"] = 0
        features = feature_frame(frame, self.config).iloc[-1]
        self.assertTrue(np.isfinite(features[FEATURE_NAMES]).all())
        self.assertEqual(features["rsi"], 50)


class RuleTest(unittest.TestCase):
    def test_probability_does_not_override_failed_rule(self):
        config = normalize_config({})
        feature = {"emaFast": 99, "emaSlow": 100, "close": 101, "rsi": 50, "volumeRatio": 2, "atrRatio": .01}
        signal, reasons = decide({"up": .8, "down": .1, "sideways": .1}, feature, config)
        self.assertEqual(signal, "WAIT")
        self.assertFalse(next(reason for reason in reasons if reason["key"] == "longTrend")["passed"])
        config["useTrendFilter"] = False
        self.assertEqual(decide({"up": .8, "down": .1, "sideways": .1}, feature, config)[0], "LONG")

    def test_disabled_short_remains_wait(self):
        config = normalize_config({"allowShort": False})
        feature = {"emaFast": 99, "emaSlow": 100, "close": 98, "rsi": 50, "volumeRatio": 2, "atrRatio": .01}
        self.assertEqual(decide({"down": .8, "up": .1, "sideways": .1}, feature, config)[0], "WAIT")


class ModelTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory()
        cls.environment = patch.dict(os.environ, {"PREDICTION_MODEL_DIR": cls.directory.name})
        cls.environment.start()
        cls.rows = candles()
        cls.result = train({}, cls.rows)

    @classmethod
    def tearDownClass(cls):
        cls.environment.stop()
        cls.directory.cleanup()

    def test_real_training_metrics_artifact_and_refit_window(self):
        result = self.result
        self.assertTrue((Path(self.directory.name) / (result["modelId"] + ".joblib")).is_file())
        self.assertEqual(len(result["metrics"]["confusionMatrix"]), 3)
        self.assertEqual(sum(map(sum, result["metrics"]["confusionMatrix"])), result["training"]["testSamples"])
        self.assertLess(result["training"]["trainLabelEnd"], result["training"]["testStart"])
        self.assertEqual(result["training"]["finalLabelEnd"], self.rows[-1]["time"])
        self.assertFalse(new_classifier().early_stopping)

    def test_current_prediction_probabilities_clock_and_horizon(self):
        result = predict({}, self.result["modelId"], self.rows)
        self.assertAlmostEqual(sum(result["probabilities"].values()), 1)
        self.assertEqual(result["horizonTargetTime"], result["candleCloseTime"] + 4 * HOUR)
        self.assertGreaterEqual(result["signalTime"], result["candleCloseTime"])
        self.assertFalse(result["probabilitiesCalibrated"])

    def test_client_paths_config_mismatch_and_old_prediction_rejected(self):
        with self.assertRaises(ValueError):
            load_model("../../config.py", {})
        with self.assertRaises(ModelMismatch):
            predict({"riskFraction": .01}, self.result["modelId"], self.rows)
        old_rows = copy.deepcopy(self.rows)
        for row in old_rows:
            row["time"] -= 3 * HOUR
        with self.assertRaisesRegex(ValueError, "predates|stale"):
            predict({}, self.result["modelId"], old_rows)

    def test_current_model_cannot_be_used_for_an_earlier_candle(self):
        with self.assertRaisesRegex(ValueError, "predates"):
            predict({}, self.result["modelId"], self.rows[:-1])

    def test_backtest_uses_past_only_model_and_finite_cost_results(self):
        result = backtest({"minProbability": .34, "minProbabilityGap": 0, "useTrendFilter": False,
                           "useRsiFilter": False, "useVolumeFilter": False, "maxAtrRatio": .2}, self.rows)
        self.assertLess(result["training"]["trainLabelEnd"], result["backtestStart"])
        self.assertEqual(result["equityCurve"][0]["equity"], DEFAULTS["initialCapital"])
        self.assertEqual(result["equityCurve"][-1]["equity"], result["metrics"]["finalEquity"])
        self.assertFalse(result["fundingIncluded"])
        self.assertGreater(len(result["trades"]), 0)
        self.assertAlmostEqual(sum(trade["fees"] for trade in result["trades"]), result["metrics"]["totalFees"])
        self.assertAlmostEqual(DEFAULTS["initialCapital"] + sum(trade["pnl"] for trade in result["trades"]), result["metrics"]["finalEquity"])
        for trade in result["trades"]:
            self.assertGreaterEqual(trade["entryTime"], trade["signalTime"])
            self.assertGreaterEqual(trade["exitTime"], trade["entryTime"])


class FillTest(unittest.TestCase):
    def test_dual_touch_stops_first_and_gaps_fill_worse(self):
        position = {"direction": "LONG", "stop": 95, "take": 110}
        candle = {"time": HOUR, "open": 100, "low": 90, "high": 120}
        self.assertEqual(stop_or_take(position, candle)[:2], (95, "STOP_LOSS"))
        candle["open"] = 85
        self.assertEqual(stop_or_take(position, candle)[:2], (85, "GAP_STOP"))
        position = {"direction": "SHORT", "stop": 105, "take": 90}
        candle["open"] = 115
        self.assertEqual(stop_or_take(position, candle)[:2], (115, "GAP_STOP"))

    def test_next_open_costs_and_unlevered_notional_cap(self):
        class AlwaysLong:
            classes_ = np.array([0, 1, 2])
            def predict_proba(self, _):
                return np.array([[.01, .01, .98]])
        frame = pd.DataFrame([
            {"time": HOUR, "open": 100, "high": 101, "low": 99, "close": 100},
            {"time": HOUR * 2, "open": 110, "high": 111, "low": 109, "close": 110},
            {"time": HOUR * 3, "open": 110, "high": 113, "low": 109, "close": 112},
        ])
        features = pd.DataFrame([{**{key: 0 for key in FEATURE_NAMES}, "emaFast": 99, "emaSlow": 98,
                                  "close": 100, "rsi": 50, "volumeRatio": 2, "atrRatio": .0001, "atr": .01}] * 3)
        config = normalize_config({"initialCapital": 1000, "riskFraction": .05, "feeRate": .001,
                                   "slippageRate": .001, "stopAtr": 10, "maxHoldingBars": 120})
        result = simulate(frame, features, AlwaysLong(), 0, config)
        trade = result["trades"][0]
        self.assertAlmostEqual(trade["entryPrice"], 110 * 1.001)
        self.assertEqual(trade["entryTime"], HOUR * 2)
        self.assertLessEqual(trade["quantity"] * trade["entryPrice"] + trade["quantity"] * trade["entryPrice"] * config["feeRate"], 1000 + 1e-9)
        self.assertGreater(trade["fees"], 0)


class EndpointTest(unittest.TestCase):
    def setUp(self):
        self.client = TestClient(app)

    def test_validate_unknown_fields_and_malformed_data(self):
        self.assertEqual(self.client.post("/validate", json={"config": {}}).status_code, 200)
        self.assertEqual(self.client.post("/validate", json={"config": {"unknown": 1}}).status_code, 400)
        self.assertEqual(self.client.post("/train", json={"config": {}, "candles": []}).status_code, 400)
        self.assertEqual(self.client.post("/predict", json={"config": {}, "candles": []}).status_code, 400)
        self.assertEqual(self.client.post("/train", content="{malformed", headers={"content-type": "application/json"}).status_code, 422)

    def test_body_limit_precedes_json_parsing(self):
        response = self.client.post("/train", content=b"x" * (MAX_BODY_BYTES + 1), headers={"content-type": "application/json"})
        self.assertEqual(response.status_code, 413)

    def test_busy_fails_fast_while_health_remains_available(self):
        CPU_JOB.acquire()
        try:
            started = time.monotonic()
            self.assertEqual(self.client.post("/train", json={"config": {}, "candles": []}).status_code, 503)
            self.assertLess(time.monotonic() - started, 1)
            self.assertEqual(self.client.get("/health").json(), {"status": "ok"})
        finally:
            CPU_JOB.release()

    def test_cpu_handler_runs_in_threadpool_and_actual_job_does_not_block_health(self):
        entered, finish = Event(), Event()
        responses = []
        def slow_train(*_):
            entered.set()
            finish.wait(5)
            return {"completed": True}
        with patch("server.train", slow_train):
            thread = Thread(target=lambda: responses.append(self.client.post("/train", json={"config": {}, "candles": []})))
            thread.start()
            try:
                self.assertTrue(entered.wait(2))
                self.assertEqual(self.client.get("/health").status_code, 200)
                self.assertEqual(self.client.post("/backtest", json={"config": {}, "candles": []}).status_code, 503)
            finally:
                finish.set()
                thread.join(5)
            self.assertFalse(thread.is_alive())
            self.assertEqual(responses[0].status_code, 200)


if __name__ == "__main__":
    unittest.main()
