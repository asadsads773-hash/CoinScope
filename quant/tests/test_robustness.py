import copy
import json
import unittest
from datetime import datetime, timezone
from decimal import Decimal

from robustness import (ContractDatasetEngine, _drawdown, assess, run_robustness,
                        summarize)
from runner import InputError, run_backtest, validate
from strategies import TsmomStrategy
from test_runner import request
from vnpy.trader.constant import Direction, Offset
from unittest.mock import patch


def payload(count=900, bar="4H", flat=False):
    value = request("double-ma", bar, count, flat=flat)
    value.update(instId="BTC-USDT-SWAP", unitVolume=1, rate=.0005, slippageBps=2,
                 instrument={"instId": "BTC-USDT-SWAP", "ctType": "linear", "settleCcy": "USDT",
                             "ctValCcy": "BTC", "state": "live", "ctVal": .01,
                             "lotSz": .01, "minSz": .01, "tickSz": .01})
    return value


class RobustnessTests(unittest.TestCase):
    def test_robustness_rejects_retired_minute_period(self):
        with self.assertRaises(InputError) as failure:
            run_robustness(payload(bar="1m"))
        self.assertEqual(failure.exception.status, 400)

    def test_first_day_loss_counts_from_initial_capital_in_existing_backtest(self):
        value = request("test-strategy", "15m", 300, flat=True)
        value["parameters"] = {"test_trigger": 1}
        value["rate"] = .01
        report = run_backtest(value)
        self.assertLess(report["statistics"]["endBalance"], value["capital"])
        self.assertLess(report["statistics"]["maxDrawdown"], 0)
        self.assertGreaterEqual(abs(report["statistics"]["maxDrawdown"]),
                                value["capital"] - report["statistics"]["endBalance"] - 1e-8)

    def test_daily_costs_exit_reserve_and_initial_capital_drawdown(self):
        # Buy 2, partially reduce 1: only 1 remains, no completed round trip.
        result = {"data": {"start": "2025-01-01T00:00:00+00:00", "end": "2025-01-02T00:00:00+00:00"},
                  "trades": [{"datetime": "2025-01-01T00:00:00+00:00", "price": 100,
                              "volume": 2, "direction": "LONG"},
                             {"datetime": "2025-01-02T00:00:00+00:00", "price": 80,
                              "volume": 1, "direction": "SHORT"}],
                  "equity": [{"date": "2025-01-01", "balance": 1000},
                             {"date": "2025-01-02", "balance": 960}]}
        row = summarize(result, 1000, 1, .01, 100, 80, 14400)
        self.assertAlmostEqual(row["totalCost"], 7.2)  # (200+80+80) * 2%
        self.assertAlmostEqual(row["terminalExitCost"], 1.6)
        self.assertAlmostEqual(row["netReturnPercent"], -4.72)
        self.assertAlmostEqual(row["stressReturnPercent"], -5.44)
        self.assertAlmostEqual(row["maxDrawdownPercent"], 4.72)
        self.assertEqual(row["terminalPositionUnits"], 1)
        self.assertEqual(row["closedTradeCount"], 0)
        self.assertEqual(_drawdown([990, 980], 1000), 2)
        diagnostic = row["costDiagnostics"]
        self.assertEqual(diagnostic["tradedNotional"], 280)
        self.assertEqual(diagnostic["terminalExitNotional"], 80)
        self.assertEqual(diagnostic["evaluatedNotional"], 360)
        self.assertEqual(diagnostic["grossPnl"], -40)
        self.assertEqual(diagnostic["grossReturnPercent"], -4)
        self.assertAlmostEqual(diagnostic["breakEvenCostBps"], -40 / 360 * 10000)

    def test_break_even_cost_includes_short_terminal_exit_and_reconciles_to_zero(self):
        result = {"data": {"start": "2025-01-01T00:00:00+00:00", "end": "2025-01-02T00:00:00+00:00"},
                  "trades": [{"datetime": "2025-01-01T00:00:00+00:00", "price": 100,
                              "volume": 2, "direction": "SHORT"}],
                  "equity": [{"date": "2025-01-01", "balance": 1000},
                             {"date": "2025-01-02", "balance": 1040}]}
        row = summarize(result, 1000, 1, .0005, 2, 80, 14400)
        diagnostic = row["costDiagnostics"]
        self.assertEqual(diagnostic["evaluatedNotional"], 360)  # sell 200 + estimated cover 160
        self.assertEqual(diagnostic["assumedCostBps"], 7)
        self.assertEqual(diagnostic["grossPnl"], 40)
        threshold = diagnostic["breakEvenCostBps"]
        self.assertAlmostEqual(40 - 360 * threshold / 10000, 0)
        self.assertAlmostEqual(40 - row["totalCost"], row["netReturnPercent"] * 10)
        self.assertEqual(row["fillCount"], 1)  # reserved exit is not a fill

    def test_no_trades_have_no_break_even_threshold_and_zero_gross_has_zero_threshold(self):
        row = run_robustness(payload(600, "15m", flat=True))["baseline"]
        self.assertEqual(row["costDiagnostics"]["evaluatedNotional"], 0)
        self.assertIsNone(row["costDiagnostics"]["breakEvenCostBps"])
        result = {"data": {"start": "2025-01-01T00:00:00+00:00", "end": "2025-01-02T00:00:00+00:00"},
                  "trades": [{"datetime": "2025-01-01T00:00:00+00:00", "price": 100,
                              "volume": 1, "direction": "LONG"}],
                  "equity": [{"date": "2025-01-01", "balance": 1000}]}
        self.assertEqual(summarize(result, 1000, 1, .0005, 2, 100, 14400)
                         ["costDiagnostics"]["breakEvenCostBps"], 0)

    def test_nonpositive_equity_cannot_pass_even_after_profitable_recovery(self):
        healthy = dict(tradingDays=90, closedTradeCount=50, netReturnPercent=2,
                       stressReturnPercent=1, minimumBalance=90000)
        self.assertEqual(assess([healthy] * 3, healthy)["status"], "NO_FAILURE_DETECTED")
        for low in (0, -1):
            failed = dict(healthy, minimumBalance=low)
            for segments, baseline in (([healthy, failed, healthy], healthy), ([healthy] * 3, failed)):
                with self.subTest(minimum=low, baseline_failed=baseline is failed):
                    verdict = assess(segments, baseline)
                    self.assertEqual(verdict["status"], "FRAGILE")
                    self.assertTrue(any("非正权益" in reason for reason in verdict["reasons"]))

    def test_real_engine_three_segments_are_disjoint_and_stress_costs_are_doubled(self):
        value = payload()
        report = run_robustness(value)
        self.assertEqual(report["method"], "fixed-parameter-chronological")
        self.assertEqual(report["settings"]["contractSize"], .01)
        self.assertEqual(len(report["segments"]), 3)
        rows = [report["baseline"]] + report["segments"]
        for row in rows:
            self.assertGreater(row["fillCount"], 0)
            self.assertLessEqual(row["stressReturnPercent"], row["netReturnPercent"])
            self.assertAlmostEqual(row["stressTotalCost"], 2 * row["totalCost"])
            self.assertLessEqual(row["closedTradeCount"], row["fillCount"] // 2)
        self.assertEqual(report["segments"][0]["end"], report["segments"][1]["start"])
        self.assertEqual(report["segments"][1]["end"], report["segments"][2]["start"])
        self.assertEqual(report["segments"][0]["start"], report["baseline"]["start"])
        json.dumps(report, allow_nan=False)

    def test_future_prices_cannot_change_first_segment(self):
        original = payload(600)
        altered = copy.deepcopy(original)
        # First segment ends at index 265; change only the later two segments.
        for row in altered["candles"][300:]:
            for key in ("open", "high", "low", "close"):
                row[key] *= 2
        first = run_robustness(original)["segments"][0]
        second = run_robustness(altered)["segments"][0]
        self.assertEqual(first, second)

    def test_flat_short_or_no_trade_data_never_gets_positive_verdict(self):
        report = run_robustness(payload(600, "15m", flat=True))
        self.assertEqual(report["assessment"]["status"], "INSUFFICIENT_EVIDENCE")
        self.assertEqual(report["baseline"]["fillCount"], 0)
        self.assertTrue(any("30" in reason for reason in report["assessment"]["reasons"]))
        self.assertEqual(assess([dict(tradingDays=90, closedTradeCount=50,
                                     netReturnPercent=2, stressReturnPercent=-1, minimumBalance=90000)])
                         ["status"], "FRAGILE")

    def test_size_scales_pnl_and_costs_by_contract_value_not_spot_quantity(self):
        small, large = payload(600), payload(600)
        large["instrument"]["ctVal"] = .1
        a, b = run_robustness(small)["baseline"], run_robustness(large)["baseline"]
        self.assertEqual(a["fillCount"], b["fillCount"])
        self.assertAlmostEqual(b["totalCost"], 10 * a["totalCost"])
        self.assertAlmostEqual(b["netReturnPercent"], 10 * a["netReturnPercent"], places=7)

    def test_invalid_specs_zero_costs_future_or_short_data_rejected(self):
        for change in ({"rate": 0}, {"slippageBps": 0}, {"unitVolume": .015}):
            with self.subTest(change=change), self.assertRaises(InputError):
                run_robustness(dict(payload(600), **change))
        for key, value in (("ctValCcy", "ETH"), ("instId", "ETH-USDT-SWAP"), ("ctType", "inverse")):
            data = payload(600)
            data["instrument"][key] = value
            with self.subTest(key=key), self.assertRaises(InputError):
                run_robustness(data)
        with self.assertRaises(InputError):
            run_robustness(payload(300))
        future = payload(600)
        for index, row in enumerate(future["candles"]):
            row["datetime"] = datetime.fromtimestamp(4_000_003_200 + 14400 * index, timezone.utc).isoformat()
        with self.assertRaises(InputError):
            run_robustness(future)
        with self.assertRaisesRegex(InputError, "8 位小数"):
            run_robustness(dict(payload(600), unitVolume=1.000000001))

    def test_impossible_strategy_order_returns_actionable_validation_error(self):
        value = payload(600)
        value.update(templateId="tsmom", unitVolume=100,
                     parameters={"fixed_size": 2, "max_position": 2, "target_volatility": 0})
        with self.assertRaisesRegex(InputError, "100 张单笔上限") as error:
            run_robustness(value)
        self.assertEqual(error.exception.status, 422)

    def test_contract_rounding_matches_live_downward_lot_and_minimum(self):
        engine = ContractDatasetEngine([], .1, .01, .01)
        strategy = object.__new__(TsmomStrategy); strategy.pos = 0
        with patch("robustness.DatasetEngine.send_order", return_value=["test"]) as send:
            self.assertEqual(engine.send_order(strategy, Direction.LONG, Offset.OPEN, 100, .099, False, False, False), [])
            self.assertEqual(engine.send_order(strategy, Direction.LONG, Offset.OPEN, 100, .199, False, False, False), ["test"])
            self.assertAlmostEqual(send.call_args.args[4], .1)
            self.assertAlmostEqual(engine.round_strategy_volume(.199), .1)
            self.assertEqual(engine.round_strategy_volume(.099), 0)

    def test_original_contract_orders_reject_invalid_lots_minimum_and_single_order_limit(self):
        engine = ContractDatasetEngine([], 1, .1, .5)
        with patch("robustness.DatasetEngine.send_order", return_value=["valid"]) as send:
            for amount in (.55, .4, 100.1):
                with self.subTest(amount=amount), self.assertRaises(InputError):
                    engine.send_order(None, Direction.LONG, Offset.OPEN, 100, amount, False, False, False)
            send.assert_not_called()
            self.assertEqual(engine.send_order(None, Direction.LONG, Offset.OPEN, 100, .5, False, False, False), ["valid"])
        strategy = object.__new__(TsmomStrategy); strategy.pos = 0
        with self.assertRaises(InputError):
            engine.send_order(strategy, Direction.LONG, Offset.OPEN, 100, 100.1, False, False, False)

    def test_invalid_strategy_volume_rejected_before_upstream_order_creation(self):
        engine = ContractDatasetEngine([], 1, .01, .01)
        strategy = object.__new__(TsmomStrategy); strategy.pos = 0
        with patch("robustness.DatasetEngine.send_order") as send:
            for value in (True, None, float("nan"), float("inf"), -1, 1000001, "invalid"):
                for owner in (None, strategy):
                    with self.subTest(value=value, custom=owner is not None), self.assertRaises(InputError):
                        engine.send_order(owner, Direction.LONG, Offset.OPEN, 100, value, False, False, False)
            self.assertEqual(engine.send_order(strategy, Direction.LONG, Offset.OPEN, 100, 0, False, False, False), [])
            with self.assertRaises(InputError):
                engine.send_order(None, Direction.LONG, Offset.OPEN, 100, 0, False, False, False)
            send.assert_not_called()

    def test_fractional_units_close_exact_filled_contracts_for_limits_and_stops(self):
        for use_stop in (False, True):
            with self.subTest(stop=use_stop):
                spec, bars, settings = validate(request("tsmom", "15m", 300, flat=True))
                engine = ContractDatasetEngine([], 3, 1, 1)
                engine.set_parameters("BTC-USDT.LOCAL", bars[0].interval, bars[0].datetime,
                                      0, 0, .03, .01, 100000, bars[-1].datetime)
                engine.add_strategy(spec["class"], settings["parameters"])
                strategy = engine.strategy
                strategy.inited = strategy.trading = True
                engine.datetime = bars[0].datetime
                opened = engine.send_order(strategy, Direction.LONG, Offset.OPEN, 100, .4, use_stop, False, False)
                self.assertEqual(len(opened), 1)
                engine.new_bar(bars[1])
                self.assertEqual(engine._filled_contract_position(), Decimal(1))
                self.assertAlmostEqual(strategy.pos, 1 / 3)
                closed = engine.send_order(strategy, Direction.SHORT, Offset.CLOSE, 100, strategy.pos, use_stop, False, False)
                self.assertEqual(len(closed), 1)
                engine.new_bar(bars[2])
                self.assertEqual(engine._filled_contract_position(), Decimal(0))
                self.assertAlmostEqual(strategy.pos, 0)
                self.assertEqual(len(engine.trades), 2)

    def test_close_orders_use_owned_position_and_do_not_create_reverse_exposure(self):
        from types import SimpleNamespace
        engine = ContractDatasetEngine([], 1, .1, .1)
        engine.trades["owned"] = SimpleNamespace(direction=Direction.LONG, volume=.5)
        with patch("robustness.DatasetEngine.send_order", return_value=["close"]) as send:
            self.assertEqual(engine.send_order(None, Direction.LONG, Offset.CLOSE, 100, 1, False, False, False), [])
            send.assert_not_called()
            self.assertEqual(engine.send_order(None, Direction.SHORT, Offset.CLOSE, 100, 1, False, False, False), ["close"])
            self.assertEqual(send.call_args.args[4], .5)


if __name__ == "__main__":
    unittest.main()
