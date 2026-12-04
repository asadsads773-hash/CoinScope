from dataclasses import replace
import unittest

from btc_breakout_events import (
    Breakout, Candle, STEP, STEP_15M, WAIT_BARS, WARMUP_BARS, detect_breakouts,
    from_project_history, retest, retest_ranges,
)


class BtcBreakoutEventsTest(unittest.TestCase):
    def candles(self, second_pivot=30):
        bars = [Candle(i * STEP, 100, 103, 97, 100) for i in range(40)]
        bars[24] = replace(bars[24], high=110)
        bars[second_pivot] = replace(bars[second_pivot], high=110)
        for i in range(35, 40):
            bars[i] = Candle(i * STEP, 100, 114, 99, 113.5)
        return bars

    def test_both_directions_record_only_the_first_close(self):
        long_bars = self.candles()
        short_bars = [Candle(b.when, 200 - b.open, 200 - b.low, 200 - b.high,
                             200 - b.close) for b in long_bars]
        for direction, bars in ((1, long_bars), (-1, short_bars)):
            with self.subTest(direction=direction):
                event, = detect_breakouts(bars, 0)
                self.assertEqual(event.direction, direction)
                self.assertEqual(event.when, 36 * STEP)
                self.assertEqual(event.level_ready, 33 * STEP)
                self.assertEqual(list(detect_breakouts(bars, 36 * STEP)), [])

    def test_second_pivot_cannot_use_breakout_candle_for_confirmation(self):
        self.assertEqual(list(detect_breakouts(self.candles(second_pivot=33), 0)), [])

    def test_retest_ignores_bars_before_four_hour_close(self):
        start = STEP
        event = Breakout(1, start, 115, 0, 99, 101, 1, 0, 0.75)
        bars = {
            start - STEP_15M: Candle(start - STEP_15M, 99, 103, 98, 103),
            start: Candle(start, 105, 106, 103, 106),
            start + STEP_15M: Candle(start + STEP_15M, 104, 105, 100, 100),
            start + 2 * STEP_15M: Candle(start + 2 * STEP_15M, 100, 103, 100, 103),
        }
        self.assertEqual(retest(event, bars, start + STEP_15M), ("pending", None, None, None))
        self.assertEqual(retest(event, bars, start + 3 * STEP_15M),
                         ("confirmed", start + 2 * STEP_15M, start + 3 * STEP_15M, 103))

    def test_window_expires_at_96_candles_and_a_close_can_invalidate(self):
        start = STEP
        event = Breakout(-1, start, 96, 0, 99, 101, 1, 0, 0.75)
        end = start + WAIT_BARS * STEP_15M
        bars = {when: Candle(when, 96, 97, 95, 96) for when in range(start, end, STEP_15M)}
        self.assertEqual(retest(event, bars, end - STEP_15M)[0], "pending")
        self.assertEqual(retest(event, bars, end), ("expired", None, end, None))
        bars[start] = Candle(start, 99, 104, 98, 103)
        self.assertEqual(retest(event, bars, end)[0], "invalidated")
        self.assertEqual(retest_ranges([event, replace(event, when=start + STEP)], end), [(start, end)])

    def test_project_history_returns_pending_then_confirms_and_rejects_gaps(self):
        start = 100_000 * STEP
        end = start + 100 * STEP
        candle_rows = [[when, 100, 103, 97, 100]
                       for when in range(start - WARMUP_BARS * STEP, end, STEP)]
        candle_rows[-12][2] = 110
        candle_rows[-6][2] = 110
        candle_rows[-1][1:] = [100, 114, 99, 113.5]
        payload = {"scanStart": start, "end15m": end, "candles4h": candle_rows}
        self.assertEqual(from_project_history(payload), {"windows": []})
        pending, = from_project_history({**payload, "candles15m": []})["events"]
        self.assertEqual(pending["status"], "pending")

        payload["end15m"] += STEP_15M
        self.assertEqual(from_project_history(payload), {"windows": [{"start": end, "end": end + STEP_15M}]})
        confirmed, = from_project_history({**payload, "candles15m": [[end, 110, 113, 109, 112.5]]})["events"]
        self.assertEqual(confirmed["status"], "confirmed")
        self.assertEqual(confirmed["event_id"], pending["event_id"])
        with self.assertRaises(ValueError):
            from_project_history({**payload, "candles15m": [[end - STEP_15M, 110, 113, 109, 112.5]]})


if __name__ == "__main__":
    unittest.main()
