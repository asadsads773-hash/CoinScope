import unittest

from logic import (DAILY_BAR, MARKET_INDICES, QUARTER_HOUR, confirm_direction, initial_cpi, instant_ms, opening_reasons,
                   reaction_window, realized_volatility_rows, schedule_context, supported_market, vxn_available_at, vxn_context)


class ObservationRules(unittest.TestCase):
    release = instant_ms("2026-12-10T08:30:00-05:00")
    schedule = {"kind": "CPI", "period": "2026-11", "at": release}
    payload = {"name": "美国11月核心CPI月率", "time_period": "11月", "actual": "0.3", "unit": "%"}

    def test_calendar_windows_and_winter_conversion(self):
        self.assertEqual(self.release, instant_ms("2026-12-10T13:30:00Z"))
        self.assertIsNone(schedule_context([self.schedule], self.release - 2 * QUARTER_HOUR - 1)[0])
        self.assertEqual(self.schedule, schedule_context([self.schedule], self.release - 2 * QUARTER_HOUR)[0])
        self.assertIsNone(schedule_context([self.schedule], self.release + 4 * QUARTER_HOUR)[0])
        self.assertEqual(instant_ms("2026-10-14T12:30:00Z"), instant_ms("2026-10-14T08:30:00-04:00"))

    def test_duplicate_or_future_consensus_cannot_validate_an_initial_label(self):
        future = {"recordedMs": self.release, "period": "2026-11", "value": "0.2"}
        self.assertEqual("PENDING", self.decision(future)["status"])
        prior = {**future, "recordedMs": self.release - 1}
        self.assertEqual("INITIAL_BEARISH", self.decision(prior)["status"])
        self.assertEqual("INITIAL_BULLISH", self.decision({**prior, "value": "0.4"})["status"])
        self.assertEqual("NEUTRAL", self.decision({**prior, "value": "0.3"})["status"])
        self.assertEqual("PENDING", self.decision({**prior, "period": "2026-10"})["status"])
        self.assertEqual("PENDING", self.decision(prior, {**self.payload, "time_period": "10月"})["status"])
        self.assertEqual("PENDING", self.decision(prior, {**self.payload, "unit": "basis points"})["status"])
        self.assertIsNone(self.decision(prior, {**self.payload, "locked": True}))

    def test_late_news_and_first_complete_bar(self):
        result = initial_cpi(self.payload, self.release, self.release + QUARTER_HOUR + 1, self.schedule, None)
        self.assertEqual("PENDING", result["status"])
        self.assertEqual((self.release, self.release + QUARTER_HOUR), reaction_window(self.release))
        self.assertEqual((self.release + QUARTER_HOUR, self.release + 2 * QUARTER_HOUR), reaction_window(self.release + 1))

    def test_confirmation_requires_both_price_and_yield(self):
        self.assertEqual("PENDING", confirm_direction("INITIAL_BEARISH", -0.3, None)["status"])
        self.assertEqual("CONFIRMED_BEARISH", confirm_direction("INITIAL_BEARISH", -0.3, 2)["status"])
        self.assertEqual("DIVERGENT", confirm_direction("INITIAL_BEARISH", 0.2, 2)["status"])
        self.assertEqual("CONFIRMED_BULLISH", confirm_direction("INITIAL_BULLISH", 0.3, -2)["status"])

    def test_vxn_excludes_unavailable_close_and_times_out(self):
        rows = [{"date": str(i), "close": i, "availableMs": i} for i in range(1, 23)]
        self.assertEqual("PENDING", vxn_context(rows, 20)["status"])
        seen = vxn_context(rows, 21)
        self.assertEqual((21, 16, True), (seen["close"], seen["threshold"], seen["high"]))
        self.assertEqual("STALE", vxn_context(rows, 6 * 86_400_000)["status"])

    def test_vxn_uses_next_day_at_ten_new_york_and_does_not_refresh_old_closes(self):
        cutoff = vxn_available_at("2026-10-31")
        self.assertEqual(instant_ms("2026-11-01T15:00:00Z"), cutoff)
        self.assertEqual(instant_ms("2026-10-30T14:00:00Z"), vxn_available_at("2026-10-29"))
        rows = [{"date": str(i), "close": i, "availableMs": cutoff - (22 - i) * 86_400_000}
                for i in range(1, 22)]
        rows.append({"date": "22", "close": 22, "availableMs": cutoff})
        self.assertEqual(21, vxn_context(rows, cutoff - 1)["close"])
        self.assertEqual(22, vxn_context(rows, cutoff)["close"])

        received = cutoff + 6 * 86_400_000
        backfill = [{**row, "policyAvailableMs": row["availableMs"], "availableMs": received} for row in rows]
        self.assertEqual("STALE", vxn_context(backfill, received)["status"])

    def test_opening_reasons_follow_each_market_and_available_data(self):
        self.assertEqual({"QQQ-USDT-SWAP": "VXN", "SPY-USDT-SWAP": "VIX", "XAU-USDT-SWAP": "GVZ"}, MARKET_INDICES)
        self.assertTrue(supported_market("NEW1-USDT-SWAP"))
        self.assertFalse(supported_market("XRP-USDT-SWAP"))
        self.assertEqual(["CALENDAR"], opening_reasons(True, {"status": "STALE", "high": True, "source": "VIX"}))
        self.assertEqual(["GVZ"], opening_reasons(False, {"status": "READY", "high": True, "source": "GVZ"}))
        self.assertEqual(["CALENDAR", "REALIZED_VOL"],
                         opening_reasons(True, {"status": "READY", "high": True, "source": "REALIZED_VOL"}))

    def test_own_market_volatility_needs_consecutive_closed_days(self):
        raw = [[str(day * DAILY_BAR), "100", "110", "90", str(100 * 1.01**day), "2", "2", "200",
                "1" if day != 9 else "0"] for day in range(10)]
        result = list(realized_volatility_rows(reversed(raw), 9 * DAILY_BAR + 1))
        self.assertEqual([8 * DAILY_BAR, 9 * DAILY_BAR], [stamp for stamp, _ in result])
        self.assertAlmostEqual(0.995033, result[-1][1]["close"], places=6)
        self.assertEqual([], list(realized_volatility_rows(raw[:4] + raw[5:], 12 * DAILY_BAR)))

    def decision(self, forecast, payload=None):
        return initial_cpi(payload or self.payload, self.release, self.release + 1000, self.schedule, forecast)


if __name__ == "__main__":
    unittest.main()
