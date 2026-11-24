import copy
from datetime import datetime, timedelta, timezone
import json
import math
import unittest

from research import funding_signal, order_flow_signal, run_research, statistical_arbitrage
from runner import InputError


NOW = datetime(2026, 10, 12, 8, 15, tzinfo=timezone.utc)


def candles(prices):
    start = NOW - timedelta(minutes=15 * len(prices))
    return [{"datetime": (start + timedelta(minutes=15 * i)).isoformat(), "open": price,
             "high": price * 1.002, "low": price * .998, "close": price,
             "volume": 100, "confirmed": True} for i, price in enumerate(prices)]


def payload(shock=0):
    x = [4 + .002 * i + .01 * math.sin(i / 7) for i in range(300)]
    y = [1.5 + .8 * value + .002 * math.sin(i / 3) for i, value in enumerate(x)]
    y[-1] += shock
    end = NOW - timedelta(minutes=5)
    points = [{"timestamp": (end - timedelta(minutes=5 * (12 - i))).isoformat(),
               "buyVolume": 8, "sellVolume": 2} for i in range(12)]
    return {"instId": "BTC-USDT-SWAP", "bar": "15m", "observedAt": NOW.isoformat(),
            "candles": candles([math.exp(value) for value in y]),
            "pairedInstId": "ETH-USDT-SWAP", "pairedCandles": candles([math.exp(value) for value in x]),
            "orderFlow": {"instId": "BTC-USDT-SWAP", "source": "OKX", "marketType": "CONTRACTS", "unit": "BTC", "period": "5m",
                          "windowEnd": end.isoformat(), "points": points},
            "funding": {"instId": "BTC-USDT-SWAP", "fundingRate": .0002, "stale": False,
                        "datetime": NOW.isoformat(), "fundingTime": (NOW + timedelta(hours=1)).isoformat(),
                        "nextFundingTime": (NOW + timedelta(hours=5)).isoformat()},
            "dataChecks": [{"key": "candles", "status": "ready", "detail": "实际已收盘数据"}]}


class ResearchTests(unittest.TestCase):
    def test_research_rejects_retired_minute_period(self):
        with self.assertRaises(InputError) as failure:
            run_research({"instId": "BTC-USDT-SWAP", "bar": "1m"})
        self.assertEqual(failure.exception.status, 400)

    def test_read_only_snapshot_has_all_priority_modules_and_never_execution_commands(self):
        result = run_research(payload())
        self.assertEqual({item["id"] for item in result["signals"]}, {"adx-regime", "tsmom", "zscore-reversion", "supertrend", "squeeze"})
        self.assertEqual({item["id"] for item in result["research"]}, {"order-flow", "funding", "stat-arb"})
        self.assertEqual(result["executionMode"], "research")
        self.assertEqual(result["risk"]["targetVolatility"], .2)
        self.assertGreaterEqual(result["risk"]["positionFactor"], 0)
        self.assertLessEqual(result["risk"]["positionFactor"], 1)
        self.assertNotIn("commands", result)
        for item in result["research"]:
            self.assertEqual(item["executionMode"], "research")
            self.assertIs(item["inputs"]["executionReady"], False)
        json.dumps(result, allow_nan=False)

    def test_order_flow_uses_actual_last_twelve_buckets_and_explicit_unit(self):
        data = payload()
        value = order_flow_signal(data, NOW)
        self.assertTrue(value["dataReady"])
        self.assertEqual(value["signal"], "long")
        self.assertAlmostEqual(value["value"], .6)
        self.assertEqual(value["inputs"]["buyVolume"], 96)
        self.assertEqual(value["inputs"]["sellVolume"], 24)
        self.assertEqual(value["inputs"]["unit"], "BTC")
        data["orderFlow"]["points"].insert(0, {"timestamp": (NOW - timedelta(days=1)).isoformat(), "buyVolume": 0, "sellVolume": 9999})
        self.assertAlmostEqual(order_flow_signal(data, NOW)["value"], .6)

    def test_gaps_missing_and_stale_flow_cannot_produce_directional_signal(self):
        for mutation in (lambda p: p.update(orderFlow=None),
                         lambda p: p["orderFlow"].update(instId="ETH-USDT-SWAP"),
                         lambda p: p["orderFlow"].update(unit="USDT"),
                         lambda p: p["orderFlow"]["points"].pop(),
                         lambda p: p["orderFlow"]["points"][5].update(buyVolume=-1),
                         lambda p: p["orderFlow"].update(windowEnd=(NOW - timedelta(hours=1)).isoformat())):
            data = payload(); mutation(data)
            value = order_flow_signal(data, NOW)
            self.assertFalse(value["dataReady"])
            self.assertEqual(value["signal"], "unavailable")
            self.assertIsNone(value["value"])

    def test_funding_does_not_assume_fixed_eight_hour_settlement(self):
        data = payload()
        value = funding_signal(data, NOW)
        self.assertEqual(value["signal"], "short")
        self.assertEqual(value["inputs"]["intervalHours"], 4)
        data["funding"]["fundingRate"] = -.0002
        self.assertEqual(funding_signal(data, NOW)["signal"], "long")
        data["funding"]["fundingRate"] = 0
        self.assertEqual(funding_signal(data, NOW)["signal"], "flat")

    def test_stale_funding_and_invalid_settlement_disable_research(self):
        for changes in ({"stale": True}, {"datetime": (NOW - timedelta(seconds=121)).isoformat()},
                        {"nextFundingTime": NOW.isoformat()}, {"fundingRate": float("nan")}, {"instId": "ETH-USDT-SWAP"}):
            data = payload(); data["funding"].update(changes)
            value = funding_signal(data, NOW)
            self.assertEqual(value["signal"], "unavailable")
            self.assertFalse(value["dataReady"])

    def test_pair_hedge_fit_excludes_current_observation(self):
        ordinary = statistical_arbitrage(payload())
        changed = statistical_arbitrage(payload(.03))
        self.assertTrue(ordinary["dataReady"])
        self.assertTrue(changed["dataReady"])
        self.assertAlmostEqual(ordinary["inputs"]["hedgeRatio"], changed["inputs"]["hedgeRatio"], places=12)
        self.assertAlmostEqual(ordinary["inputs"]["alpha"], changed["inputs"]["alpha"], places=12)
        self.assertGreater(changed["value"], ordinary["value"] + 10)
        self.assertFalse(changed["inputs"]["cointegrationValidated"])
        self.assertFalse(changed["inputs"]["executionReady"])

    def test_pair_requires_synchronized_recent_closed_data_and_sufficient_variation(self):
        for mutation in (lambda p: p.update(pairedCandles=[]),
                         lambda p: p.update(pairedInstId="BTC-USDT-SWAP"),
                         lambda p: p["pairedCandles"].pop(),
                         lambda p: p["pairedCandles"][-1].update(confirmed=False),
                         lambda p: p["pairedCandles"].pop(-10),
                         lambda p: p.update(pairedCandles=candles([100] * 300))):
            data = payload(); mutation(data)
            value = statistical_arbitrage(data)
            self.assertEqual(value["signal"], "unavailable")
            self.assertFalse(value["dataReady"])

    def test_optional_p2_failures_do_not_disable_adx_or_other_candle_signals(self):
        data = payload(); data.update(orderFlow=None, funding=None, pairedCandles=[])
        result = run_research(data)
        self.assertEqual(len(result["signals"]), 5)
        self.assertTrue(all(item["dataReady"] for item in result["signals"]))
        self.assertTrue(all(item["signal"] == "unavailable" for item in result["research"]))

    def test_watchlist_contracts_keep_candle_signals_and_do_not_fit_btc_eth_pair(self):
        for symbol in ("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "DOGE-USDT-SWAP"):
            data = payload(); data.update(instId=symbol, orderFlow=None, funding=None, pairedInstId=None,
                                          pairedCandles=[], dataChecks=[{"key": "orderFlow", "status": "unsupported"},
                                          {"key": "funding", "status": "unavailable"}, {"key": "pairedCandles", "status": "unsupported"}])
            result = run_research(data)
            self.assertEqual(result["instId"], symbol)
            self.assertTrue(all(item["dataReady"] for item in result["signals"]))
            self.assertEqual(result["research"][0]["signal"], "unsupported")
            self.assertEqual(result["research"][1]["signal"], "unavailable")
            self.assertEqual(result["research"][2]["signal"], "unsupported")
            self.assertEqual(result["research"][2]["executionMode"], "research")
            self.assertFalse(result["research"][2]["dataReady"])
            self.assertNotIn("commands", result)
            json.dumps(result, allow_nan=False)

    def test_watchlist_contract_can_use_its_exact_funding_and_order_flow_inputs(self):
        data = payload(); data["instId"] = "XAU-USDT-SWAP"
        data["funding"]["instId"] = data["instId"]
        data["orderFlow"].update(instId=data["instId"], unit="XAU")
        result = run_research(data)
        self.assertTrue(result["research"][0]["dataReady"])
        self.assertEqual(result["research"][0]["inputs"]["unit"], "XAU")
        self.assertTrue(result["research"][1]["dataReady"])
        self.assertEqual(result["research"][2]["signal"], "unsupported")

    def test_bad_research_instrument_and_bar_are_validation_errors(self):
        for changes in ({"instId": "SOL-USDT-SWAP"}, {"instId": "XRP-USDT-SWAP"}, {"instId": "QQQ-USDT-SWAP?x=1"},
                        {"bar": "1D"}, {"instId": "BTC-USDT"}):
            data = payload(); data.update(changes)
            with self.assertRaises(InputError):
                run_research(data)


if __name__ == "__main__":
    unittest.main()
