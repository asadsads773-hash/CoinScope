"""Synthetic causal research, vn.py backtests and acknowledged live-adapter tests."""
import copy
import math
import unittest
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import numpy as np

from indicators import adx_regime, evaluate_indicators, WARMUP_BARS, _supertrend
from runner import CUSTOM_CLASSES, InputError, SPECS, run_backtest, templates, validate
from strategies import AdxRegimeStrategy, ZscoreReversionStrategy
from live import LiveEngine
from test_runner import request
from test_live import make_engine, intents, place, acknowledge


class ExtendedStrategyTests(unittest.TestCase):
    def test_custom_catalog_metadata_bounds_and_original_examples_are_separate(self):
        catalog = templates()["templates"]
        self.assertEqual(len(catalog), 11)
        originals = [row for row in catalog if row["origin"] == "vnpy"]
        custom = [row for row in catalog if row["origin"] == "coinscope"]
        self.assertEqual(len(originals), 6); self.assertEqual(len(custom), 5)
        self.assertTrue(all("github.com/vnpy/" in row["sourceUrl"] for row in originals))
        self.assertEqual({row["id"] for row in custom}, set(CUSTOM_CLASSES))
        for row in custom:
            self.assertEqual(row["sourceUrl"], "")
            self.assertIn(row["priority"], ("P0", "P1"))
            self.assertEqual(set(row["allowedBars"]), {"15m", "1H", "4H"})
            self.assertTrue(all(value == 120 for value in row["warmupBars"].values()))
            self.assertTrue(all(value == 300 for value in row["minimumBars"].values()))
            self.assertEqual({field["key"] for field in row["parameters"]}, set(SPECS[row["id"]]["class"].parameters))

    def test_hysteresis_retains_prior_mode_and_unknown_band_stays_flat(self):
        self.assertEqual(adx_regime([float("nan"), 22, 24]), "UNKNOWN")
        self.assertEqual(adx_regime([10, 22, 24]), "RANGE")
        self.assertEqual(adx_regime([27, 22, 24]), "TREND")
        self.assertEqual(adx_regime([27, 22, 19, 22]), "RANGE")
        strategy = object.__new__(AdxRegimeStrategy); strategy.pos = 0
        for regime, zscore, momentum, expected in (("UNKNOWN", -3, .2, 0), ("TREND", -3, .2, 1), ("RANGE", -3, -.2, 1), ("RANGE", None, .2, 0)):
            self.assertEqual(strategy.signal({"regime": regime, "zscore": zscore, "momentum": momentum}), expected)

    def test_supertrend_initial_down_and_narrowing_current_band_cross(self):
        initial = _supertrend(np.array([11.]), np.array([9.]), np.array([10.]), np.array([10.]), 1)
        self.assertEqual(initial["direction"], "SHORT")
        crossed = _supertrend(np.array([11., 15.]), np.array([9., 9.]), np.array([10., 15.]), np.array([10., 2.]), 1)
        self.assertEqual(crossed["direction"], "LONG")
        self.assertEqual(crossed["value"], 10)

    def test_zscore_holding_exit_band_prevents_direct_reversal(self):
        strategy = object.__new__(ZscoreReversionStrategy)
        strategy.pos = 0; self.assertEqual(strategy.signal({"zscore": -2.5}), 1)
        strategy.pos = 1; self.assertEqual(strategy.signal({"zscore": -1}), 1)
        self.assertEqual(strategy.signal({"zscore": -.2}), 0)
        self.assertEqual(strategy.signal({"zscore": 3}), 0)
        strategy.pos = -1; self.assertEqual(strategy.signal({"zscore": 1}), -1)
        self.assertEqual(strategy.signal({"zscore": .2}), 0)

    def test_zero_return_deviation_and_short_warmup_have_finite_flat_risk(self):
        for count in (0, 20, 119, 120, 300):
            payload = request("tsmom", "15m", count, flat=True)
            state = evaluate_indicators(payload["candles"], "15m")
            self.assertEqual(state["riskFactor"], 0)
            self.assertIsNone(state["zscore"])
            self.assertEqual(state["ready"], count >= WARMUP_BARS)
        result = run_backtest(request("tsmom", "15m", 300, flat=True))
        self.assertEqual(result["trades"], [])

    def test_annualization_uses_sample_log_returns_and_selected_interval(self):
        payload = request("tsmom", "15m", 300)
        state = evaluate_indicators(payload["candles"], "15m")
        closing = np.array([row["close"] for row in payload["candles"]][-21:])
        expected = float(np.std(np.diff(np.log(closing)), ddof=1) * math.sqrt(365 * 86400 / 900))
        self.assertAlmostEqual(state["annualizedVol"], expected)
        self.assertAlmostEqual(state["riskFactor"], .2 / expected)
        hourly = copy.deepcopy(payload["candles"])
        start = datetime(2025, 1, 1, tzinfo=timezone.utc)
        for i, row in enumerate(hourly): row["datetime"] = (start + timedelta(hours=i)).isoformat()
        slower = evaluate_indicators(hourly, "1H")
        self.assertAlmostEqual(slower["annualizedVol"] / expected, math.sqrt(.25))
        with self.assertRaises(ValueError):
            evaluate_indicators([], "1m")
        disabled = evaluate_indicators(payload["candles"], "15m", {"target_volatility": 0})
        self.assertEqual(disabled["riskFactor"], 1)

    def test_unconfirmed_extreme_bar_is_excluded_and_bad_closed_history_rejected(self):
        candles = request("tsmom", "15m", 300)["candles"]
        baseline = evaluate_indicators(candles, "15m")
        future = copy.deepcopy(candles[-1]); future.update(confirmed=False, close=99999999)
        self.assertEqual(evaluate_indicators(candles + [future], "15m"), baseline)
        for changed in ("gap", "nan", "bad-time", "duplicate"):
            invalid = copy.deepcopy(candles)
            if changed == "gap": invalid.pop(10)
            elif changed == "nan": invalid[10]["close"] = float("nan")
            elif changed == "bad-time": invalid[10]["datetime"] = "no-time"
            else: invalid[10] = copy.deepcopy(invalid[9])
            with self.assertRaises(ValueError): evaluate_indicators(invalid, "15m")

    def test_maximum_supported_lookbacks_are_ready_after_120_real_observations(self):
        state = evaluate_indicators(request("adx-regime", "15m", 120)["candles"], "15m", {
            "adx_window": 40, "momentum_window": 100, "zscore_window": 100,
            "atr_window": 100, "squeeze_window": 50, "volatility_window": 100})
        self.assertTrue(state["ready"])
        for field in ("adx", "plusDi", "minusDi", "momentum", "zscore", "annualizedVol"):
            self.assertTrue(math.isfinite(state[field]), field)
        self.assertTrue(math.isfinite(state["squeeze"]["momentum"]))

    def test_custom_relationships_and_unknown_risk_fields_are_validated(self):
        for template, changes in (("adx-regime", {"adx_lower": 25, "adx_upper": 20}),
                                  ("zscore-reversion", {"entry_z": 1, "exit_z": 1}),
                                  ("tsmom", {"target_volatility": float("inf")}),
                                  ("supertrend", {"max_position": True}),
                                  ("squeeze", {"squeeze_window": 51}),
                                  ("tsmom", {"equity_budget": 10})):
            payload = request(template, "15m", 300); payload["parameters"] = changes
            with self.assertRaises(InputError): validate(payload)

    def test_four_directional_templates_backtest_with_fractional_capped_units_and_fees(self):
        for key in ("adx-regime", "tsmom", "zscore-reversion", "supertrend"):
            with self.subTest(template=key):
                payload = request(key, "15m", 500)
                parameters = {"fixed_size": 2, "max_position": .4, "target_volatility": 20}
                if key in ("adx-regime", "zscore-reversion"): parameters.update(entry_z=1, exit_z=.25)
                if key == "supertrend": parameters["atr_multiplier"] = 1
                payload["parameters"] = parameters
                result = run_backtest(payload)
                self.assertGreater(result["statistics"]["totalTradeCount"], 0)
                self.assertEqual(result["data"]["warmupBars"], 120)
                self.assertTrue(all(0 < trade["volume"] <= .4 + 1e-12 for trade in result["trades"]))
                first_fill = payload["candles"][121]["datetime"]
                self.assertTrue(all(trade["datetime"] >= first_fill for trade in result["trades"]))
                fees = sum(trade["price"] * trade["volume"] * payload["rate"] for trade in result["trades"])
                self.assertAlmostEqual(result["statistics"]["totalCommission"], fees)

    def test_squeeze_compression_release_creates_causal_breakout_trade(self):
        payload = request("squeeze", "15m", 350, flat=True)
        for index in range(200, 350):
            row = payload["candles"][index]
            price = 110 + (index - 200) * .1 + math.sin(index / 4)
            previous = payload["candles"][index - 1]["close"]
            row.update(open=previous, close=price, high=max(previous, price) + .1, low=min(previous, price) - .1)
        before = evaluate_indicators(payload["candles"][:200], "15m", {"atr_window": 20})
        self.assertTrue(before["squeeze"]["on"])
        release = evaluate_indicators(payload["candles"][:201], "15m", {"atr_window": 20})
        self.assertTrue(release["squeeze"]["release"])
        self.assertGreater(release["squeeze"]["momentum"], 0)
        result = run_backtest(payload)
        self.assertGreater(len(result["trades"]), 0)
        self.assertEqual(result["trades"][0]["direction"], "LONG")
        self.assertGreater(result["trades"][0]["datetime"], payload["candles"][200]["datetime"])

    def test_future_changes_cannot_change_earlier_strategy_fills(self):
        original = request("tsmom", "15m", 400)
        altered = copy.deepcopy(original)
        for index in range(300, 400):
            row = altered["candles"][index]
            prior = altered["candles"][index - 1]["close"]
            price = 200 + index * .1
            row.update(open=prior, close=price, high=max(prior, price) + 1, low=min(prior, price) - 1)
        a, b = run_backtest(original), run_backtest(altered)
        boundary = original["candles"][299]["datetime"]
        self.assertEqual([trade for trade in a["trades"] if trade["datetime"] <= boundary],
                         [trade for trade in b["trades"] if trade["datetime"] <= boundary])

    def test_all_project_live_warmup_never_places_or_fabricates_orders(self):
        for template in CUSTOM_CLASSES:
            engine, _ = make_engine(template, "15m")
            self.assertEqual(intents(engine), [])
            self.assertEqual(engine.position, 0)
            self.assertTrue(engine.strategy.snapshot["ready"])

    def test_custom_live_dynamic_contract_quantity_floors_and_below_min_skips(self):
        engine, _ = make_engine("tsmom", "15m", unitVolume=1, lotSize=.01, minSize=.01)
        place(engine, volume=.129999)
        self.assertEqual(intents(engine, "PLACE")[0]["volume"], .12)
        count = len(intents(engine)); self.assertEqual(place(engine, volume=.009999), [])
        self.assertEqual(len(intents(engine)), count)
        original, _ = make_engine("double-ma", "15m")
        with self.assertRaises(InputError): place(original, volume=.129999)

    def test_reverse_waits_for_actual_close_then_later_callback_opens_new_side(self):
        engine, clock = make_engine("tsmom", "15m")
        place(engine, volume=.5)
        opening = intents(engine, "PLACE")[0]
        acknowledge(engine, clock, opening, .5, 100, "ALLTRADED", .5)
        engine.strategy._rebalance(100, -.5)
        closing = intents(engine, "PLACE")[0]
        self.assertEqual(closing["offset"], "CLOSE"); self.assertEqual(closing["direction"], "SHORT")
        self.assertEqual(len(intents(engine, "PLACE")), 1)
        acknowledge(engine, clock, closing, .5, 100, "ALLTRADED", 0)
        self.assertEqual(engine.strategy.pos, 0); self.assertEqual(intents(engine), [])
        engine.strategy._rebalance(100, -.5)
        self.assertEqual(intents(engine, "PLACE")[0]["offset"], "OPEN")

    def test_full_close_preserves_exact_acknowledged_lots_after_unit_conversion(self):
        engine, _ = make_engine("tsmom", "15m", unitVolume=3, lotSize=.01, minSize=.01)
        engine.position = Decimal("0.01"); engine.strategy.pos = float(engine.position / engine.unit)
        engine.strategy._rebalance(100, 0)
        self.assertEqual(intents(engine, "PLACE")[0]["volume"], .01)


if __name__ == "__main__":
    unittest.main()
