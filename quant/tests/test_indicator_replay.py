"""Check that the validated replay path preserves historical strategy output."""
import copy
import unittest
from unittest.mock import patch

from indicators import _evaluate_validated_indicators, evaluate_indicators
from runner import CUSTOM_CLASSES, InputError, run_backtest, validate
from test_live import make_engine
from test_runner import request


class IndicatorReplayTests(unittest.TestCase):
    def test_every_snapshot_field_matches_validated_public_calculation(self):
        settings = (
            {},
            {"adx_window": 40, "momentum_window": 100, "zscore_window": 100,
             "atr_window": 100, "squeeze_window": 50, "volatility_window": 100},
            {"adx_window": 2, "atr_window": 2, "squeeze_window": 2,
             "target_volatility": 0},
        )
        for interval in ("1m", "15m", "1H", "4H"):
            for flat in (False, True):
                value = request("tsmom", interval, 360, flat=flat)
                _, bars, _ = validate(value)
                for count in (0, 19, 119, 120, 121, 250, 360):
                    for parameters in settings:
                        with self.subTest(interval=interval, flat=flat, count=count,
                                          parameters=parameters):
                            expected = evaluate_indicators(value["candles"][:count], interval, parameters)
                            self.assertEqual(_evaluate_validated_indicators(bars[:count], interval, parameters),
                                             expected)

    def test_all_custom_backtests_keep_exact_fills_equity_statistics_and_logs(self):
        for template in CUSTOM_CLASSES:
            value = request(template, "4H", 450)
            with self.subTest(template=template):
                actual = run_backtest(value)
                with patch("runner._evaluate_validated_indicators", evaluate_indicators):
                    reference = run_backtest(value)
                # A fresh report gets a new UUID, but all research output must agree.
                actual.pop("runId")
                reference.pop("runId")
                self.assertEqual(actual, reference)

    def test_invalid_request_is_rejected_before_any_replay(self):
        original = request("tsmom", "4H", 300)
        for fault in ("nan", "unconfirmed", "duplicate", "bad-price"):
            invalid = copy.deepcopy(original)
            if fault == "nan":
                invalid["candles"][40]["close"] = float("nan")
            elif fault == "unconfirmed":
                invalid["candles"][40]["confirmed"] = False
            elif fault == "duplicate":
                invalid["candles"][40] = copy.deepcopy(invalid["candles"][39])
            else:
                invalid["candles"][40]["high"] = 1
            with self.subTest(fault=fault):
                with patch("runner._evaluate_validated_indicators", side_effect=AssertionError("replay started")):
                    with self.assertRaises(InputError):
                        run_backtest(invalid)

    def test_live_sessions_keep_the_fully_validating_indicator_path(self):
        engine, _ = make_engine("tsmom", "15m")
        self.assertIs(engine.strategy.indicator_evaluator, evaluate_indicators)


if __name__ == "__main__":
    unittest.main()
