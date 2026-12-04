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
        self.assertEqual(len(originals), 6)
        self.assertEqual(len(catalog["templates"]), 17)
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

    def test_all_supported_official_templates_execute_original_classes(self):
        for key, spec in SPECS.items():
            if spec.get("origin", "vnpy") != "vnpy":
                continue
            with self.subTest(template=key):
                bar = "15m"
                payload = request(key, bar, max(1000, spec["minimumBars"][bar]))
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

    def test_catalog_and_backtest_do_not_accept_minute_period_or_minute_only_templates(self):
        retired = {"king-keltner", "multi-signal", "multi-timeframe"}
        rows = templates()["templates"]
        self.assertTrue(retired.isdisjoint({row["id"] for row in rows}))
        for row in rows:
            exceptions = {"boll-channel": {"15m", "4H"}, "trend-pullback": {"4H"},
                          "rsi-trend-pullback": {"4H"}, "keltner-breakout": {"4H"}, "donchian-one": {"4H"},
                          "btc-drift-15m": {"15m"}}
            bars = exceptions.get(row["id"], {"15m", "1H", "4H"})
            self.assertEqual(set(row["allowedBars"]), bars)
            self.assertEqual(set(row["minimumBars"]), bars)
            self.assertEqual(set(row["warmupBars"]), bars)
            with self.subTest(template=row["id"]), self.assertRaises(InputError) as failure:
                run_backtest(request(row["id"], "1m", 3000))
            self.assertEqual(failure.exception.status, 400)
        for template in retired:
            for bar in ("1m", "15m"):
                with self.subTest(template=template, period=bar), self.assertRaises(InputError):
                    run_backtest(request(template, bar))

    def test_original_parameter_relationships_are_validated(self):
        for key, bar, count, parameters in (
            ("donchian-one", "4H", 300, {"entry_window": 20, "exit_window": 20}),
            ("atr-rsi", "15m", 1000, {"atr_length": 98, "atr_ma_length": 3}),
            ("test-strategy", "15m", 300, {"test_trigger": True}),
            ("test-strategy", "15m", 300, {"test_all_done": True}),
            ("turtle-signal", "15m", 1000, {"fixed_size": 0.7}),
        ):
            with self.subTest(template=key, parameters=parameters):
                payload = request(key, bar, count)
                payload["parameters"] = parameters
                with self.assertRaises(InputError):
                    validate(payload)

    def test_dual_thrust_uses_a_complete_prior_day(self):
        for bar, total in (("15m", 400), ("1H", 300), ("4H", 300)):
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

    def test_four_hour_ema_preset_uses_real_ema_with_separate_warmup(self):
        import numpy as np
        import talib
        payload = request("ema-cross", "4H")
        payload["parameters"] = {"fast_window": 20, "slow_window": 100}
        spec, bars, settings = validate(payload)
        count = warmup_count(spec, "4H")
        warmup = bars[:count]
        engine = DatasetEngine(warmup)
        engine.set_parameters("BTC-USDT.LOCAL", bars[0].interval, bars[count].datetime,
                              settings["rate"], 0, 1, 0.01, 100000, bars[-1].datetime)
        engine.add_strategy(spec["class"], settings["parameters"])
        engine.strategy.on_init()
        prices = np.array([bar.close_price for bar in warmup])
        self.assertAlmostEqual(engine.strategy.fast_ema, talib.EMA(prices, 20)[-1])
        self.assertAlmostEqual(engine.strategy.slow_ema, talib.EMA(prices, 100)[-1])
        self.assertFalse(engine.limit_orders)
        result = run_backtest(payload)
        self.assertEqual(result["data"]["warmupBars"], 200)
        self.assertGreater(result["statistics"]["totalTradeCount"], 0)

    def test_bollinger_preset_accepts_native_four_hour_candles(self):
        payload = request("boll-channel", "4H", 400)
        payload["parameters"] = {"boll_window": 20, "boll_dev": 2.2}
        result = run_backtest(payload)
        self.assertEqual(result["data"]["tradingBars"], 300)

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

if __name__ == "__main__":
    unittest.main()
