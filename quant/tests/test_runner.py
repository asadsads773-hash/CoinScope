import copy
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import math
import random
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from runner import (DatasetEngine, ExecutionDatasetEngine, InputError, SPECS, _input_digest,
                    _request_digest, run_backtest, templates, validate, warmup_count)
from vnpy.trader.constant import Direction, Exchange, Interval, Offset
from vnpy.trader.object import BarData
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


def execution_engine(payload, allowed_symbols):
    spec, bars, settings = validate(payload, allowed_symbols)
    engine = ExecutionDatasetEngine([], settings)
    engine.set_parameters(
        f"{payload['instId']}.LOCAL", bars[0].interval, bars[0].datetime,
        settings["rate"], settings["slippage"], settings["size"],
        settings["priceTick"], settings["capital"], bars[-1].datetime)
    engine.strategy = SimpleNamespace(
        pos=0, on_order=lambda order: None, on_trade=lambda trade: None,
        on_bar=lambda bar: None, on_stop_order=lambda stop_order: None)
    engine.datetime = bars[0].datetime
    return engine, bars, settings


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
        signal_fields = ("tradeId", "datetime", "direction", "offset", "price", "volume",
                         "orderId", "submittedAt", "normalisedVolume")
        self.assertEqual([{key: trade[key] for key in signal_fields} for trade in free["trades"]],
                         [{key: trade[key] for key in signal_fields} for trade in costly["trades"]])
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

    def test_v23_repeatability_digest_and_ledger_reconciliation(self):
        payload = request()
        payload["seed"] = 20261218
        with patch("runner.random.seed", wraps=random.seed) as seed:
            first = run_backtest(payload)
        seed.assert_any_call(payload["seed"])
        second = run_backtest(copy.deepcopy(payload))
        self.assertEqual(first["inputDigest"], second["inputDigest"])
        self.assertEqual(first["requestDigest"], second["requestDigest"])
        self.assertEqual(first["trades"], second["trades"])
        self.assertEqual(first["statistics"], second["statistics"])
        self.assertEqual(first["strategyVersion"], "1.0.0")
        self.assertEqual(first["seed"], 20261218)
        self.assertEqual(first["budgetReferenceUsdt"], 200.0)
        self.assertEqual(first["startingBudget"], 100000.0)
        self.assertEqual(first["matchingRule"], "next-bar-open-ohlc-no-intrabar-ordering-v1")
        self.assertEqual(first["contract"]["instId"], "BTC-USDT")
        self.assertTrue(first["equityReconciliation"]["balanced"])
        self.assertLessEqual(first["equityReconciliation"]["maxDailyError"], 1e-7)
        self.assertEqual(first["equityReconciliation"]["identityError"], 0.0)
        for trade in first["trades"]:
            self.assertGreaterEqual(trade["barsToFill"], 1)
            self.assertGreater(trade["datetime"], trade["submittedAt"])
            self.assertAlmostEqual(trade["netPnl"], trade["grossPnl"] - trade["fee"] - trade["slippageCost"])
        identity = (first["startingBudget"] + first["statistics"]["tradeNetPnl"]
                    + first["funding"]["totalFee"] + first["statistics"]["endingUnrealizedPnl"])
        self.assertAlmostEqual(identity, first["statistics"]["endBalance"], places=7)

    def test_v23_strategy_version_budget_and_validation_guards(self):
        payload = request()
        payload.update(capital=200, strategyVersion="1.0.0")
        result = run_backtest(payload)
        self.assertEqual(result["startingBudget"], 200.0)
        self.assertEqual(result["budgetReferenceUsdt"], 200.0)
        self.assertEqual(result["equityReconciliation"]["startingEquity"], 200.0)
        ranged = dict(payload, startAt=payload["candles"][0]["datetime"],
                      endAt=payload["candles"][-1]["datetime"])
        self.assertEqual(run_backtest(ranged)["requestDigest"], run_backtest(ranged)["requestDigest"])
        with self.assertRaises(InputError):
            run_backtest(dict(payload, startAt=payload["candles"][1]["datetime"],
                              endAt=payload["candles"][-1]["datetime"]))
        with self.assertRaises(InputError):
            run_backtest(dict(payload, strategyVersion="9.9.9"))
        with self.assertRaises(InputError):
            run_backtest(dict(payload, matchingRule="lookahead-close"))
        with self.assertRaises(InputError) as failure:
            run_backtest(dict(payload, includeFunding=True))
        self.assertEqual(failure.exception.status, 422)
        with self.assertRaises(InputError):
            run_backtest(dict(payload, fundingEvents=[{"datetime": payload["candles"][0]["datetime"],
                                                       "rate": 0.001}]))
        with self.assertRaises(InputError):
            run_backtest(dict(payload, seed=-1))
        event_time = payload["candles"][100]["datetime"]
        with self.assertRaises(InputError):
            run_backtest(dict(payload, includeFunding=True, fundingEvents=[
                {"datetime": event_time, "rate": 0.001},
                {"datetime": event_time, "rate": 0.002},
            ]))

    def test_v23_contract_minimum_and_lot_step_are_recorded(self):
        payload = request("boll-channel")
        payload["parameters"] = {"fixed_size": 0.6, "boll_dev": 0.5}
        payload["minSize"] = 0.5
        payload["lotSize"] = 0.25
        result = run_backtest(payload)
        self.assertGreater(len(result["trades"]), 0)
        self.assertTrue(all(trade["volume"] == 0.5 for trade in result["trades"]))
        self.assertTrue(all(trade["normalisedVolume"] == 0.5 for trade in result["trades"]))
        self.assertTrue(any(trade["requestedVolume"] == 0.6 for trade in result["trades"]))
        self.assertEqual(result["contract"]["effectiveMinSize"], 0.5)
        self.assertEqual(result["contract"]["minSz"], 0.5)
        self.assertEqual(result["contract"]["lotSz"], 0.25)
        below = request("boll-channel")
        below["parameters"] = {"fixed_size": 0.4, "boll_dev": 0.5}
        below["minSize"] = 0.5
        below["lotSize"] = 0.25
        rejected = run_backtest(below)
        self.assertEqual(rejected["trades"], [])
        self.assertGreater(rejected["unfilledReasons"].get("BELOW_MIN_ORDER_SIZE", 0), 0)

    def test_v23_zero_volume_blocks_fill_and_records_unfilled_reason(self):
        payload = request()
        spec, bars, settings = validate(payload)
        engine = ExecutionDatasetEngine([], settings)
        engine.set_parameters("BTC-USDT.LOCAL", bars[0].interval, bars[0].datetime,
                              settings["rate"], settings["slippage"], settings["size"],
                              settings["priceTick"], settings["capital"], bars[-1].datetime)
        engine.strategy = SimpleNamespace(pos=0, on_order=lambda order: None,
                                          on_trade=lambda trade: None, on_bar=lambda bar: None)
        engine.datetime = bars[0].datetime
        order_ids = engine.send_order(engine.strategy, Direction.LONG, Offset.OPEN,
                                      1000, 1, False, False, False)
        self.assertEqual(len(order_ids), 1)
        blocked = copy.deepcopy(bars[1])
        blocked.volume = 0
        engine.new_bar(blocked)
        self.assertEqual(len(engine.trades), 0)
        pending = engine.unfilled()
        self.assertEqual(pending[0]["reasonCode"], "ZERO_VOLUME")
        self.assertEqual(pending[0]["zeroVolumeBars"], 1)
        engine.new_bar(bars[2])
        self.assertEqual(len(engine.trades), 1)
        self.assertEqual(next(iter(engine.trades.values())).datetime, bars[2].datetime)
        self.assertEqual(next(iter(engine._order_meta.values()))["zeroVolumeBars"], 1)
        missed = copy.deepcopy(bars[0])
        missed.volume = 0
        engine.datetime = bars[0].datetime
        engine.send_order(engine.strategy, Direction.LONG, Offset.OPEN,
                          50, 1, False, False, False)
        engine.new_bar(missed)
        engine.new_bar(bars[1])
        unmatched = next(row for row in engine.unfilled()
                         if row["price"] == 50.0)
        self.assertEqual(unmatched["reasonCode"], "ZERO_VOLUME_AND_NO_PRICE_CROSS")
        self.assertEqual(unmatched["zeroVolumeBars"], 1)
        self.assertEqual(unmatched["priceCheckedBars"], 1)

    def test_v23_funding_uses_pre_fill_position_once_at_boundary(self):
        payload = request("double-ma", "4H", 1000)
        payload["instId"] = "BTC-USDT-SWAP"
        payload["includeFunding"] = True
        payload["fundingEvents"] = [
            {"datetime": payload["candles"][102]["datetime"], "rate": 0.001},
            {"datetime": payload["candles"][102]["datetime"], "rate": 0.001},
            {"datetime": payload["candles"][104]["datetime"], "rate": 0.001},
        ]
        spec, bars, settings = validate(payload, lambda value: value == "BTC-USDT-SWAP")
        self.assertEqual(len(settings["fundingEvents"]), 2)
        engine = ExecutionDatasetEngine([], settings)
        engine.set_parameters("BTC-USDT-SWAP.LOCAL", bars[0].interval, bars[0].datetime,
                              settings["rate"], settings["slippage"], settings["size"],
                              settings["priceTick"], settings["capital"], bars[-1].datetime)
        engine.strategy = SimpleNamespace(pos=0, on_order=lambda order: None,
                                          on_trade=lambda trade: None, on_bar=lambda bar: None)
        engine.datetime = bars[101].datetime
        engine.send_order(engine.strategy, Direction.LONG, Offset.OPEN,
                          1000, 1, False, False, False)
        engine.new_bar(bars[102])
        engine.new_bar(bars[103])
        engine.new_bar(bars[104])
        self.assertEqual(len(engine.funding_events), 2)
        self.assertEqual(engine.funding_events[0]["positionBefore"], 0.0)
        self.assertEqual(engine.funding_events[0]["fee"], 0.0)
        self.assertEqual(engine.funding_events[1]["positionBefore"], 1.0)
        self.assertAlmostEqual(engine.funding_events[1]["fee"],
                               -1.0 * settings["size"] * bars[104].open_price * 0.001)
        self.assertEqual(engine.unfilled(), [])
        end_to_end = request("test-strategy", "15m", 400, flat=True)
        end_to_end["parameters"] = {"test_trigger": 1}
        end_to_end["includeFunding"] = True
        end_to_end["fundingEvents"] = [{"datetime": "2025-01-02T00:00:00+00:00", "rate": 0.001}]
        funded = run_backtest(end_to_end)
        self.assertEqual(funded["funding"]["chargedCount"], 1)
        self.assertAlmostEqual(funded["funding"]["totalFee"], -0.2)
        self.assertEqual(funded["funding"]["events"][0]["positionBefore"], 2.0)
        self.assertTrue(funded["equityReconciliation"]["balanced"])

    def test_v23_execution_modes_distinguish_research_from_200usdt_validation(self):
        payload = request()
        for candle in payload["candles"]:
            for key in ("open", "high", "low", "close"):
                candle[key] *= 107.03
        payload.update(instId="BTC-USDT-SWAP", capital=200, executionMode="research")
        research = run_backtest(payload)
        self.assertGreater(research["statistics"]["totalTradeCount"], 0)
        self.assertEqual(research["executionMode"], "research")
        boundary = research["executionValidation"]
        self.assertEqual(boundary["mode"], "research")
        self.assertFalse(boundary["capitalConstrained"])
        self.assertFalse(boundary["liquidityConstrained"])
        self.assertEqual(boundary["fundsModel"], "none")
        self.assertEqual(boundary["constraints"]["leverage"], 1.0)
        self.assertEqual(boundary["constraints"]["maxVolumeParticipationRate"], 0.0)
        self.assertEqual(boundary["matchingModel"], "next-bar-open-ohlc-all-or-none")
        self.assertTrue(boundary["idealizedMatching"])
        self.assertGreater(boundary["capitalUsage"]["peakOrderNotional"], 10000)
        self.assertTrue(any("无资金约束" in item for item in boundary["limitations"]))
        self.assertTrue(any("不可用于资金可行性判断" in item for item in research["data"]["warnings"]))

        frozen = copy.deepcopy(payload)
        frozen.update(leverage=5, maxVolumeParticipationRate=0.5)
        _, _, frozen_settings = validate(frozen, lambda value: value == "BTC-USDT-SWAP")
        self.assertEqual(frozen_settings["leverage"], 1)
        self.assertEqual(frozen_settings["maxVolumeParticipationRate"], 0.0)
        defaults = copy.deepcopy(payload)
        defaults["executionMode"] = "executable"
        _, _, executable_defaults = validate(
            defaults, lambda value: value == "BTC-USDT-SWAP")
        self.assertEqual(executable_defaults["leverage"], 1)
        self.assertEqual(executable_defaults["maxVolumeParticipationRate"], 0.01)

        executable_payload = copy.deepcopy(payload)
        executable_payload.update(
            executionMode="executable", leverage=1, maxVolumeParticipationRate=1)
        executable = run_backtest(executable_payload)
        self.assertEqual(executable["trades"], [])
        self.assertEqual(executable["executionMode"], "executable")
        validation = executable["executionValidation"]
        self.assertEqual(validation["mode"], "executable")
        self.assertTrue(validation["capitalConstrained"])
        self.assertTrue(validation["liquidityConstrained"])
        self.assertEqual(validation["fundsModel"], "isolated_margin")
        self.assertIsNone(validation["constraints"]["maxLeverage"])
        self.assertGreater(validation["counts"]["rejectedOrders"], 0)
        self.assertEqual(validation["counts"]["unfilledAtEnd"], 0)
        self.assertGreater(validation["capitalUsage"]["peakOrderNotional"], 10000)
        self.assertNotEqual(research["inputDigest"], executable["inputDigest"])
        self.assertTrue(any("资金规模可执行验证" in item for item in executable["data"]["warnings"]))
        rejected = next(
            row for row in executable["unfilledOrders"]
            if row["reasonCode"] == "INSUFFICIENT_MARGIN")
        self.assertEqual(rejected["status"], "REJECTED")
        self.assertGreater(rejected["requiredFunds"], 10000)
        self.assertAlmostEqual(rejected["availableFunds"], 200.0)
        self.assertEqual(rejected["occupiedFunds"], 0.0)
        self.assertEqual(rejected["reservedFunds"], 0.0)
        self.assertEqual(rejected["normalisedVolume"], 1.0)

        for invalid, update in (
            ("mode", {"executionMode": "paper"}),
            ("rate", {"executionMode": "executable", "maxVolumeParticipationRate": 0}),
        ):
            with self.subTest(invalid=invalid):
                bad = copy.deepcopy(payload)
                bad.update(update)
                with self.assertRaises(InputError):
                    validate(bad)

    def test_v23_executable_swap_reserves_margin_tracks_occupied_and_releases_on_close(self):
        payload = request("double-ma", "4H", 1000)
        payload.update(
            instId="BTC-USDT-SWAP", capital=200, executionMode="executable",
            leverage=2, maxLeverage=10, maxVolumeParticipationRate=1)
        engine, bars, _ = execution_engine(payload, lambda value: value == "BTC-USDT-SWAP")
        accepted = engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 100, 1, False, False, False)
        self.assertEqual(len(accepted), 1)
        first = engine._order_meta[accepted[0]]
        self.assertAlmostEqual(first["requiredFunds"], 50.1)
        self.assertAlmostEqual(first["availableFunds"], 200.0)
        self.assertAlmostEqual(float(engine._reserved_funds()), 50.1)

        rejected_ids = engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 100, 3, False, False, False)
        self.assertEqual(rejected_ids, [])
        rejected = engine._order_meta[f"REJECTED-{engine._order_sequence}"]
        self.assertEqual(rejected["status"], "REJECTED")
        self.assertEqual(rejected["reasonCode"], "INSUFFICIENT_MARGIN")
        self.assertAlmostEqual(rejected["requiredFunds"], 150.3)
        self.assertAlmostEqual(rejected["availableFunds"], 149.9)
        self.assertAlmostEqual(rejected["reservedFunds"], 50.1)

        engine.new_bar(bars[1])
        self.assertEqual(len(engine.trades), 1)
        self.assertAlmostEqual(float(engine._occupied_capital()), 50.0)
        self.assertAlmostEqual(float(engine._reserved_funds()), 0.0)
        expected_available = 149.9 + (bars[1].close_price - 100.0)
        self.assertAlmostEqual(float(engine._available_funds()), expected_available, places=7)
        self.assertEqual(engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 100, 4, False, False, False), [])
        occupied_reject = engine._order_meta[f"REJECTED-{engine._order_sequence}"]
        self.assertEqual(occupied_reject["reasonCode"], "INSUFFICIENT_MARGIN")
        self.assertAlmostEqual(occupied_reject["occupiedFunds"], 50.0)

        engine._fees += Decimal("300")
        self.assertLess(float(engine._available_funds()), 0)
        close_ids = engine.send_order(
            engine.strategy, Direction.SHORT, Offset.CLOSE, 100, 1, False, False, False)
        self.assertEqual(len(close_ids), 1)
        engine.new_bar(bars[2])
        self.assertEqual(engine.position, 0)
        self.assertAlmostEqual(float(engine._occupied_capital()), 0.0)
        self.assertAlmostEqual(float(engine._reserved_funds()), 0.0)
        validation = engine.execution_validation(engine.unfilled())
        self.assertEqual(validation["constraints"]["maxLeverage"], 10.0)

    def test_v23_executable_spot_checks_cash_and_forbids_opening_short(self):
        payload = request("double-ma", "4H", 1000)
        payload.update(
            capital=200, executionMode="executable", leverage=1,
            maxVolumeParticipationRate=1)
        engine, bars, settings = execution_engine(payload, lambda value: value == "BTC-USDT")
        self.assertEqual(settings["leverage"], 1)
        invalid_spot = copy.deepcopy(payload)
        invalid_spot["leverage"] = 2
        with self.assertRaises(InputError):
            validate(invalid_spot, lambda value: value == "BTC-USDT")

        self.assertEqual(engine.send_order(
            engine.strategy, Direction.SHORT, Offset.OPEN, 100, 1, False, False, False), [])
        short_reject = engine._order_meta[f"REJECTED-{engine._order_sequence}"]
        self.assertEqual(short_reject["reasonCode"], "SPOT_SHORT_NOT_ALLOWED")
        self.assertEqual(short_reject["status"], "REJECTED")

        self.assertEqual(engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 100, 2, False, False, False), [])
        cash_reject = engine._order_meta[f"REJECTED-{engine._order_sequence}"]
        self.assertEqual(cash_reject["reasonCode"], "INSUFFICIENT_BUYING_POWER")
        self.assertAlmostEqual(cash_reject["requiredFunds"], 200.2)
        self.assertAlmostEqual(cash_reject["availableFunds"], 200.0)

        accepted = engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 100, 1, False, False, False)
        self.assertEqual(len(accepted), 1)
        engine.new_bar(bars[1])
        self.assertEqual(len(engine.trades), 1)
        self.assertAlmostEqual(float(engine._occupied_capital()), 100.0)
        self.assertAlmostEqual(float(engine._available_funds()), 99.9)
        self.assertEqual(engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 100, 1, False, False, False), [])
        add_reject = engine._order_meta[f"REJECTED-{engine._order_sequence}"]
        self.assertEqual(add_reject["reasonCode"], "INSUFFICIENT_BUYING_POWER")
        self.assertAlmostEqual(add_reject["requiredFunds"], 100.1)
        self.assertAlmostEqual(add_reject["availableFunds"], 99.9)

        validation = engine.execution_validation(engine.unfilled())
        self.assertEqual(validation["fundsModel"], "spot_cash")
        self.assertEqual(validation["constraints"]["leverage"], 1.0)
        self.assertEqual(validation["constraints"]["spotBuyingPower"], 200.0)
        self.assertEqual(validation["constraints"]["volumeUnit"], "base")

    def test_v23_executable_low_volume_defers_fill_to_next_executable_bar(self):
        payload = request("double-ma", "4H", 1000)
        payload.update(
            instId="BTC-USDT-SWAP", capital=100000, executionMode="executable",
            leverage=1, maxVolumeParticipationRate=0.1)
        engine, bars, _ = execution_engine(payload, lambda value: value == "BTC-USDT-SWAP")
        accepted = engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 200, 1, False, False, False)
        self.assertEqual(len(accepted), 1)
        blocked = copy.deepcopy(bars[1])
        blocked.volume = 5
        engine.new_bar(blocked)
        self.assertEqual(len(engine.trades), 0)
        meta = engine._order_meta[accepted[0]]
        self.assertEqual(meta["status"], "PENDING")
        self.assertEqual(meta["reasonCode"], "LIQUIDITY_LIMIT")
        self.assertEqual(meta["liquidityBlockedBars"], 1)
        self.assertAlmostEqual(meta["liquidityCap"], 0.5)
        self.assertAlmostEqual(meta["fillableVolume"], 0.5)

        engine.new_bar(bars[2])
        self.assertEqual(len(engine.trades), 1)
        trade = next(iter(engine.trades.values()))
        self.assertEqual(trade.datetime, bars[2].datetime)
        self.assertEqual(meta["status"], "FILLED")
        self.assertEqual(meta["liquidityBlockedBars"], 1)
        self.assertEqual(engine.unfilled(), [])
        validation = engine.execution_validation([])
        self.assertEqual(validation["counts"]["liquidityDeferredOrders"], 1)
        self.assertEqual(validation["counts"]["unfilledAtEnd"], 0)

    def test_v23_executable_liquidity_cap_is_shared_and_unfilled_row_is_auditable(self):
        payload = request("double-ma", "4H", 1000)
        payload.update(
            instId="BTC-USDT-SWAP", capital=100000, executionMode="executable",
            leverage=1, maxVolumeParticipationRate=0.1)
        engine, bars, _ = execution_engine(payload, lambda value: value == "BTC-USDT-SWAP")
        first_ids = engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 200, 0.6, False, False, False)
        second_ids = engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 200, 0.6, False, False, False)
        third_ids = engine.send_order(
            engine.strategy, Direction.LONG, Offset.OPEN, 200, 2, False, False, False)
        self.assertTrue(first_ids and second_ids and third_ids)
        low = copy.deepcopy(bars[1])
        low.volume = 10
        engine.new_bar(low)
        first_meta = engine._order_meta[first_ids[0]]
        second_meta = engine._order_meta[second_ids[0]]
        third_meta = engine._order_meta[third_ids[0]]
        self.assertEqual(first_meta["status"], "FILLED")
        self.assertEqual(second_meta["status"], "PENDING")
        self.assertAlmostEqual(second_meta["liquidityCap"], 1.0)
        self.assertAlmostEqual(second_meta["fillableVolume"], 0.4)
        self.assertEqual(third_meta["liquidityBlockedBars"], 1)
        self.assertAlmostEqual(third_meta["fillableVolume"], 0.4)

        normal = copy.deepcopy(bars[2])
        normal.volume = 10
        engine.new_bar(normal)
        self.assertEqual(second_meta["status"], "FILLED")
        self.assertEqual(third_meta["status"], "PENDING")
        unfinished = engine.unfilled()
        deferred = next(row for row in unfinished if row["orderId"] == third_ids[0])
        self.assertEqual(deferred["status"], "OPEN_AT_END")
        self.assertEqual(deferred["reasonCode"], "LIQUIDITY_LIMIT")
        self.assertGreaterEqual(deferred["liquidityBlockedBars"], 2)
        self.assertAlmostEqual(deferred["liquidityCap"], 1.0)
        self.assertAlmostEqual(deferred["fillableVolume"], 0.4)
        self.assertGreater(deferred["availableFunds"], 0.0)
        validation = engine.execution_validation(unfinished)
        self.assertEqual(validation["counts"]["liquidityDeferredOrders"], 2)
        self.assertEqual(validation["counts"]["unfilledAtEnd"], 1)

    def test_v23_funding_times_are_exact_and_conflicting_settlements_are_rejected(self):
        payload = request("test-strategy", "15m", 400, flat=True)
        payload["parameters"] = {"test_trigger": 50}
        payload["includeFunding"] = True
        first_time = datetime.fromisoformat(payload["candles"][0]["datetime"])
        offset_time = first_time.astimezone(timezone(timedelta(hours=8))).isoformat()

        duplicate = copy.deepcopy(payload)
        duplicate["fundingEvents"] = [
            {"datetime": first_time.isoformat(), "rate": 0.001},
            {"datetime": offset_time, "rate": 0.001},
        ]
        _, _, settings = validate(duplicate)
        self.assertEqual(len(settings["fundingEvents"]), 1)
        self.assertEqual(settings["fundingEvents"][0]["datetime"], first_time.isoformat())

        conflict = copy.deepcopy(payload)
        conflict["fundingEvents"] = [
            {"datetime": first_time.isoformat(), "rate": 0.001},
            {"datetime": offset_time, "rate": 0.002},
        ]
        with self.assertRaises(InputError) as failure:
            run_backtest(conflict)
        self.assertEqual(failure.exception.status, 422)

        for label, event_time in (
            ("fractional", (first_time + timedelta(milliseconds=500)).isoformat()),
            ("nanosecond", "2025-01-01T00:00:00.000000001+00:00"),
            ("late", (first_time - timedelta(seconds=1)).isoformat()),
        ):
            with self.subTest(label=label), self.assertRaises(InputError) as failure:
                late = copy.deepcopy(payload)
                late["fundingEvents"] = [{"datetime": event_time, "rate": 0.001}]
                run_backtest(late)
            self.assertEqual(failure.exception.status, 422)

        nanosecond_candle = copy.deepcopy(payload)
        nanosecond_candle["candles"][0]["datetime"] = "2025-01-01T00:00:00.000000001+00:00"
        with self.assertRaises(InputError) as failure:
            run_backtest(nanosecond_candle)
        self.assertEqual(failure.exception.status, 422)

    def test_v23_executable_replay_is_deterministic(self):
        payload = request()
        payload.update(
            instId="BTC-USDT-SWAP", capital=1000000, executionMode="executable",
            leverage=2, maxLeverage=20,
            maxVolumeParticipationRate=0.5, seed=20261219)
        first = run_backtest(copy.deepcopy(payload))
        second = run_backtest(copy.deepcopy(payload))
        self.assertGreater(first["statistics"]["totalTradeCount"], 0)
        self.assertEqual(first["executionMode"], "executable")
        for key in (
            "inputDigest", "requestDigest", "statistics", "trades", "unfilledOrders",
            "unfilledReasons", "executionValidation",
        ):
            with self.subTest(key=key):
                self.assertEqual(first[key], second[key])
        self.assertTrue(first["executionValidation"]["idealizedMatching"])
        self.assertEqual(
            first["executionValidation"]["matchingModel"],
            "next-bar-open-ohlc-all-or-none")

    def test_v23_execution_digest_matches_java_v2_reference(self):
        bars = [
            BarData(
                symbol="BTC-USDT-SWAP", exchange=Exchange.LOCAL,
                datetime=datetime(2025, 1, 1, hour, tzinfo=timezone.utc),
                interval=Interval.HOUR, open_price=opening, high_price=high,
                low_price=low, close_price=close, volume=volume,
                gateway_name="COINSCOPE_HISTORY")
            for hour, opening, high, low, close, volume in (
                (0, 100.0, 101.0, 99.0, 100.5, 1.25),
                (4, 100.5, 102.0, 100.0, 101.5, 2.0),
            )
        ]
        payload = {"templateId": "double-ma", "instId": "BTC-USDT-SWAP", "bar": "4H"}
        settings = {
            "strategyVersion": "1.0.0", "capital": 200.0, "rate": 0.001,
            "slippage": 0.0, "size": 0.01, "priceTick": 0.1,
            "minSize": 0.01, "lotSize": 0.01, "seed": 7,
            "matchingRule": "next-bar-open-ohlc-no-intrabar-ordering-v1",
            "includeFunding": True,
            "fundingEvents": [{
                "datetime": "2025-01-01T04:00:00+00:00", "rate": 0.0001,
            }],
            "parameters": {"fast_window": 10, "slow_window": 20},
            "executionMode": "executable", "leverage": 5.0,
            "liquidityPolicy": "bar_volume_participation",
            "maxVolumeParticipationRate": 0.02,
        }
        with patch("runner.strategy_code_digest", return_value="a" * 64):
            self.assertEqual(
                _request_digest(payload, SPECS["double-ma"], bars, settings),
                "e0526fbe9dc5ee2029543fe04fb5c6301f8af57fa07cc8d301852d0a5ff211fe")
            self.assertEqual(
                _input_digest(payload, SPECS["double-ma"], bars, settings),
                "ee6435ff5c0f2253812222270d5adf52c3b2ed99d7ff94dba5874d8b2a414b96")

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
