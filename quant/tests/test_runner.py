import copy
from datetime import datetime, timedelta, timezone
import math
import unittest

from runner import DatasetEngine, InputError, SPECS, run_backtest, templates, validate, warmup_count
from vnpy_ctastrategy.strategies.double_ma_strategy import DoubleMaStrategy


def request(template="double-ma", bar="15m", count=1000, flat=False, wave_period=8):
    seconds = {"1m": 60, "15m": 900, "1H": 3600, "4H": 14400}[bar]
    start = datetime(2025, 1, 1, tzinfo=timezone.utc)
    candles = []
    for index in range(count):
        close = 100 if flat else 100 + 20 * math.sin(index / wave_period) + index * 0.004
        previous = 100 if index == 0 else candles[-1]["close"]
        candles.append({"datetime": (start + timedelta(seconds=seconds * index)).isoformat(),
                        "open": previous, "high": max(previous, close) + 1,
                        "low": min(previous, close) - 1, "close": close,
                        "volume": 100, "confirmed": True})
    return {"templateId": template, "instId": "BTC-USDT", "bar": bar, "bars": count,
            "capital": 100000, "rate": 0.001, "slippage": 0, "size": 1, "priceTick": 0.01,
            "parameters": {}, "candles": candles, "dataSource": "test-fixture"}


class RunnerTests(unittest.TestCase):
    def test_other_watchlist_spots_pass_validation_without_relaxing_market_or_bar_rules(self):
        for symbol in ("DOGE-USDT", "1INCH-USDT", "XAUT-USDT"):
            data = request(); data["instId"] = symbol
            _, bars, _ = validate(data)
            self.assertEqual(bars[0].symbol, symbol)
        for symbol in ("SOL-USDT", "XRP-USDT", "BTC-USD", "DOGE-USDT-SWAP", "QQQ-USDT?x=1"):
            data = request(); data["instId"] = symbol
            with self.assertRaises(InputError):
                validate(data)

    def test_catalog_uses_original_parameter_defaults(self):
        catalog = templates()
        originals = [item for item in catalog["templates"] if item.get("origin", "vnpy") == "vnpy"]
        self.assertEqual(len(originals), 9)
        self.assertEqual(len(catalog["templates"]), 14)
        ma = catalog["templates"][0]
        self.assertEqual(ma["className"], "DoubleMaStrategy")
        self.assertEqual(ma["parameters"][0]["default"], DoubleMaStrategy.fast_window)
        self.assertIn(catalog["engine"]["ctaCommit"], ma["sourceUrl"])
        for template in originals:
            original = SPECS[template["id"]]["class"]
            self.assertTrue(original.__module__.startswith("vnpy_ctastrategy.strategies."))
            self.assertEqual({field["key"] for field in template["parameters"]}, set(original.parameters))
            for field in template["parameters"]:
                self.assertEqual(field["default"], getattr(original, field["key"]))
            for bar in template["allowedBars"]:
                self.assertLess(template["warmupBars"][bar], template["minimumBars"][bar])

    def test_all_nine_templates_execute_original_classes(self):
        for key, spec in SPECS.items():
            if spec.get("origin", "vnpy") != "vnpy":
                continue
            with self.subTest(template=key):
                bar = "15m" if "15m" in spec["allowedBars"] else "1m"
                payload = request(key, bar, max(1000, spec["minimumBars"][bar]),
                                  wave_period=50 if key == "multi-timeframe" else 8)
                if key == "boll-channel":
                    payload["parameters"] = {"boll_dev": .5}
                result = run_backtest(payload)
                self.assertEqual(result["templateId"], key)
                self.assertEqual(result["data"]["warmupBars"], warmup_count(spec, bar))
                self.assertEqual(result["data"]["tradingBars"], payload["bars"] - warmup_count(spec, bar))
                self.assertTrue(result["equity"])
                self.assertGreater(result["statistics"]["totalTradeCount"], 0)
                self.assertAlmostEqual(result["statistics"]["endBalance"] - payload["capital"], result["statistics"]["totalNetPnl"])
                for trade in result["trades"]:
                    self.assertGreater(trade["datetime"], result["data"]["start"])
                expected_fees = sum(trade["price"] * trade["volume"] * payload["rate"] * payload["size"] for trade in result["trades"])
                self.assertAlmostEqual(result["statistics"]["totalCommission"], expected_fees)

    def test_aggregators_finish_warmup_without_orders(self):
        for key, managers in (("king-keltner", ["am"]), ("multi-signal", []),
                              ("multi-timeframe", ["am5", "am15"])):
            with self.subTest(template=key):
                payload = request(key, "1m", 1800)
                spec, bars, settings = validate(payload)
                count = warmup_count(spec, "1m")
                engine = DatasetEngine(bars[:count])
                engine.set_parameters("BTC-USDT.LOCAL", bars[0].interval, bars[count].datetime,
                                      settings["rate"], 0, 1, .01, 100000, bars[-1].datetime)
                engine.add_strategy(spec["class"], settings["parameters"])
                engine.strategy.on_init()
                self.assertIs(type(engine.strategy), spec["class"])
                for manager in managers:
                    self.assertTrue(getattr(engine.strategy, manager).inited)
                if key == "multi-signal":
                    for name in ("rsi_signal", "cci_signal", "ma_signal"):
                        self.assertTrue(getattr(engine.strategy, name).am.inited)
                self.assertFalse(engine.strategy.trading)
                self.assertFalse(engine.limit_orders)
                self.assertFalse(engine.stop_orders)

    def test_multi_period_and_atr_parameter_relationships_are_validated(self):
        for key, bar, count, parameters in (
            ("atr-rsi", "15m", 1000, {"atr_length": 98, "atr_ma_length": 3}),
            ("multi-signal", "1m", 1000, {"fast_window": 20, "slow_window": 20}),
            ("multi-timeframe", "1m", 1800, {"fast_window": 30, "slow_window": 20}),
            ("test-strategy", "15m", 300, {"test_trigger": True}),
            ("test-strategy", "15m", 300, {"test_all_done": True}),
            ("turtle-signal", "15m", 1000, {"fixed_size": 0.7}),
        ):
            with self.subTest(template=key, parameters=parameters):
                payload = request(key, bar, count)
                payload["parameters"] = parameters
                with self.assertRaises(InputError):
                    validate(payload)
        for key in ("king-keltner", "multi-signal", "multi-timeframe"):
            with self.subTest(unsupported_period=key):
                with self.assertRaises(InputError):
                    validate(request(key, "15m", 1800))

    def test_dual_thrust_uses_a_complete_prior_day(self):
        for bar, total in (("1m", 3000), ("15m", 400)):
            with self.subTest(bar=bar):
                payload = request("dual-thrust", bar, total)
                spec, bars, settings = validate(payload)
                count = warmup_count(spec, bar)
                engine = DatasetEngine(bars[:count])
                engine.set_parameters("BTC-USDT.LOCAL", bars[0].interval, bars[count].datetime,
                                      .001, 0, 1, .01, 100000, bars[-1].datetime)
                engine.add_strategy(spec["class"], settings["parameters"])
                engine.strategy.on_init()
                self.assertGreater(engine.strategy.day_low, 0)
                self.assertGreater(engine.strategy.day_range, 0)
                self.assertFalse(engine.limit_orders)
                self.assertFalse(engine.stop_orders)
                result = run_backtest(payload)
                self.assertEqual(result["data"]["warmupBars"], count)
                self.assertTrue(any("UTC" in warning for warning in result["data"]["warnings"]))

    def test_order_demo_executes_all_actions_and_explains_derived_ticks(self):
        for trigger in (1, 10, 50):
            with self.subTest(trigger=trigger):
                payload = request("test-strategy", "15m", 300, flat=True)
                payload["parameters"] = {"test_trigger": trigger}
                result = run_backtest(payload)
                logs = "\n".join(result["logs"])
                for action in ("执行市价单测试", "执行限价单测试", "执行全部撤单测试", "执行停止单测试", "测试已全部完成"):
                    self.assertIn(action, logs)
                self.assertEqual(result["data"]["warmupBars"], 0)
                self.assertTrue(any("不是真实 Tick" in warning for warning in result["data"]["warnings"]))
                self.assertEqual(len(result["trades"]), 2)
                self.assertTrue(all(trade["direction"] == "LONG" for trade in result["trades"]))

    def test_original_strategy_warmup_is_separate_and_cannot_trade(self):
        payload = request()
        spec, bars, settings = validate(payload)
        engine = DatasetEngine(bars[:100])
        engine.set_parameters("BTC-USDT.LOCAL", bars[0].interval, bars[100].datetime,
                              settings["rate"], 0, 1, 0.01, 100000, bars[-1].datetime)
        engine.add_strategy(spec["class"], settings["parameters"])
        self.assertIs(type(engine.strategy), DoubleMaStrategy)
        engine.strategy.on_init()
        self.assertTrue(engine.strategy.am.inited)
        self.assertEqual(engine.strategy.am.count, 100)
        self.assertEqual(len(engine.trades), 0)
        self.assertEqual(len(engine.limit_orders), 0)
        self.assertFalse(engine.strategy.trading)

    def test_next_bar_execution_and_repeatability(self):
        payload = request()
        first, second = run_backtest(payload), run_backtest(payload)
        self.assertGreater(first["statistics"]["totalTradeCount"], 0)
        self.assertEqual(first["statistics"], second["statistics"])
        self.assertEqual(first["trades"], second["trades"])
        first_possible_fill = payload["candles"][101]["datetime"]
        self.assertTrue(all(trade["datetime"] >= first_possible_fill for trade in first["trades"]))
        self.assertEqual(first["data"]["warmupBars"], 100)
        self.assertEqual(first["data"]["tradingBars"], 900)
        self.assertAlmostEqual(first["statistics"]["endBalance"] - 100000, first["statistics"]["totalNetPnl"])

    def test_fees_and_slippage_change_pnl_without_changing_signals(self):
        free_payload = request()
        free_payload["rate"] = 0
        free = run_backtest(free_payload)
        costly_payload = request()
        costly_payload["slippage"] = 0.2
        costly_payload["size"] = 2
        costly = run_backtest(costly_payload)
        self.assertEqual(free["trades"], costly["trades"])
        expected_fees = sum(t["price"] * t["volume"] * 2 * 0.001 for t in costly["trades"])
        expected_slippage = sum(t["volume"] * 2 * 0.2 for t in costly["trades"])
        self.assertAlmostEqual(costly["statistics"]["totalCommission"], expected_fees)
        self.assertAlmostEqual(costly["statistics"]["totalSlippage"], expected_slippage)
        self.assertAlmostEqual(costly["statistics"]["totalNetPnl"], free["statistics"]["totalNetPnl"] * 2 - expected_fees - expected_slippage)

    def test_no_signals_keep_funds_and_report_empty_trades(self):
        result = run_backtest(request(flat=True))
        self.assertEqual(result["trades"], [])
        self.assertEqual(result["statistics"]["endBalance"], 100000)
        self.assertEqual(result["statistics"]["totalReturn"], 0)
        self.assertTrue(any("没有触发成交" in item for item in result["data"]["warnings"]))

    def test_future_changes_cannot_change_prior_trades(self):
        original = request()
        altered = copy.deepcopy(original)
        for row in altered["candles"][800:]:
            for key in ("open", "high", "low", "close"):
                row[key] *= 2
        boundary = original["candles"][800]["datetime"]
        prior_a = [t for t in run_backtest(original)["trades"] if t["datetime"] < boundary]
        prior_b = [t for t in run_backtest(altered)["trades"] if t["datetime"] < boundary]
        self.assertGreater(len(prior_a), 0)
        self.assertEqual(prior_a, prior_b)

    def test_invalid_strategy_parameters_are_rejected(self):
        for parameters in ({"fast_window": 20, "slow_window": 10}, {"fast_window": True},
                           {"fast_window": float("nan")}, {"unknown": 1}, {"slow_window": 100}):
            with self.subTest(parameters=parameters):
                payload = request()
                payload["parameters"] = parameters
                with self.assertRaises(InputError):
                    validate(payload)

    def test_gaps_duplicates_and_unclosed_candles_are_rejected(self):
        for corruption in ("gap", "duplicate", "unconfirmed", "invalid-price"):
            with self.subTest(corruption=corruption):
                payload = request()
                if corruption == "gap":
                    payload["candles"][150]["datetime"] = payload["candles"][151]["datetime"]
                elif corruption == "duplicate":
                    payload["candles"][150] = payload["candles"][149]
                elif corruption == "unconfirmed":
                    payload["candles"][150]["confirmed"] = False
                else:
                    payload["candles"][150]["high"] = 1
                with self.assertRaises(InputError):
                    validate(payload)

    def test_wrong_json_types_and_oversized_integer_are_validation_errors(self):
        for key, value in (("templateId", []), ("instId", []), ("bar", {}), ("capital", 10**400)):
            with self.subTest(key=key):
                payload = request()
                payload[key] = value
                with self.assertRaises(InputError):
                    validate(payload)

    def test_boll_15_minute_callback_uses_original_signals(self):
        payload = request(template="boll-channel")
        payload["parameters"] = {"boll_dev": 0.5, "fixed_size": 0.1}
        result = run_backtest(payload)
        self.assertEqual(result["data"]["warmupBars"], 100)
        self.assertGreater(result["statistics"]["totalTradeCount"], 0)
        self.assertTrue(all(t["volume"] == 0.1 for t in result["trades"]))

    def test_boll_minute_data_requires_enough_warmup(self):
        with self.assertRaises(InputError):
            validate(request(template="boll-channel", bar="1m", count=1000))
        payload = request(template="boll-channel", bar="1m", count=1800)
        payload["parameters"] = {"boll_dev": 0.5}
        result = run_backtest(payload)
        self.assertEqual(result["data"]["warmupBars"], 1515)
        self.assertEqual(result["data"]["tradingBars"], 285)
        self.assertIsNone(result["statistics"]["sharpeRatio"])


if __name__ == "__main__":
    unittest.main()
