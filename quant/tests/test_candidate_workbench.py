from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
import unittest

from candidate_workbench import compare
from robustness import funding_cashflows
from strategy_competition import run_competition
from test_robustness import payload


class CandidateWorkbenchTests(unittest.TestCase):
    def test_selected_templates_use_common_start_and_keep_chosen_parameters(self):
        source = payload(510, bar="15m")
        source["cases"] = [
            {"templateId": "double-ma", "parameters": {"fast_window": 12, "slow_window": 34}},
            {"templateId": "ema-cross", "parameters": {"fast_window": 8, "slow_window": 23}},
            {"candidateId": "breakout-filter", "templateId": "double-ma",
             "parameters": {"fast_window": 12, "slow_window": 34},
             "derivedKind": "breakout-filter", "strategyVersion": "v-breakout"},
        ]
        source["breakoutWindow"] = 14
        result = compare(source)
        self.assertEqual(result["warmupBars"], 200)
        self.assertEqual(result["breakoutWindow"], 14)
        self.assertEqual([item["id"] for item in result["cases"]], ["double-ma", "ema-cross", "breakout-filter"])
        self.assertEqual(result["cases"][0]["parameters"]["slow_window"], 34)
        starts = {row["segments"][0]["start"] for row in result["cases"]}
        self.assertEqual(starts, {result["start"]})

    def test_unregistered_derived_candidate_is_rejected(self):
        source = payload(510, bar="15m")
        source["cases"] = [
            {"templateId": "double-ma", "parameters": {"fast_window": 12, "slow_window": 34}},
            {"templateId": "ema-cross", "parameters": {"fast_window": 8, "slow_window": 23}},
        ]
        source["breakoutWindow"] = 14
        with self.assertRaisesRegex(Exception, "先在请求中登记"):
            compare(source)

    def test_same_template_different_parameters_keep_distinct_identities(self):
        source = payload(510, bar="15m")
        source["cases"] = [
            {"candidateId": "double-ma-fast", "templateId": "double-ma",
             "parameters": {"fast_window": 12, "slow_window": 34}},
            {"candidateId": "double-ma-slow", "templateId": "double-ma",
             "parameters": {"fast_window": 20, "slow_window": 50}},
        ]
        result = compare(source)
        self.assertEqual([item["id"] for item in result["cases"]],
                         ["double-ma-fast", "double-ma-slow"])
        self.assertNotEqual(result["cases"][0]["parameters"],
                            result["cases"][1]["parameters"])

    def test_funding_uses_position_before_orders_on_the_settlement_bar(self):
        start = datetime(2025, 1, 1, tzinfo=timezone.utc)
        bars = [SimpleNamespace(datetime=start + timedelta(hours=i), open_price=100) for i in range(3)]
        trades = [{"datetime": bars[0].datetime.isoformat(), "direction": "LONG", "volume": 2},
                  {"datetime": bars[1].datetime.isoformat(), "direction": "SHORT", "volume": 2}]
        rates = [(int(bar.datetime.timestamp()), .01) for bar in bars]
        self.assertEqual(funding_cashflows(trades, bars, 1, 3600, rates), {"2025-01-01": -2.0})

    def test_competition_reuses_real_compare_and_recomputes_after_reordering(self):
        cases = [
            {"templateId": "double-ma", "parameters": {"fast_window": 12, "slow_window": 34}},
            {"templateId": "ema-cross", "parameters": {"fast_window": 8, "slow_window": 23}},
        ]
        risk = {"minClosedTrades": 0, "minTradingDays": 0, "maxDrawdownPercent": 100}

        def request(items):
            source = payload(510, bar="15m")
            source.update(cases=items, baselineId="double-ma", risk=risk)
            return source

        first = run_competition(request(cases))
        second = run_competition(request(list(reversed(cases))))
        self.assertEqual(first["ranking"], second["ranking"])
        self.assertEqual(first["inputDigest"], second["inputDigest"])
        self.assertEqual(first["outputDigest"], second["outputDigest"])
        self.assertEqual({row["candidateId"] for row in first["candidates"]},
                         {"double-ma", "ema-cross"})
        self.assertTrue(first["capital"]["amountUsdt"] > 0)
        self.assertFalse(first["capital"]["merged"])
        self.assertFalse(first["paperFillsConfirmedByExchange"])
