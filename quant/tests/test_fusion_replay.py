"""Accounting and market event boundary regressions for the offline fusion image."""
from decimal import Decimal
from importlib.util import find_spec
import json
from types import SimpleNamespace
import unittest

HAS_FUSION = all(find_spec(pkg) for pkg in ('vectorbt', 'nautilus_trader', 'qlib'))
if HAS_FUSION:
    import pandas as pd
    from candidate_baseline import STEP, SYMBOL, time_string
    from fusion_depth import depth_events
    from fusion_replay import perpetual, replay
    from fusion_signals import HORIZON, forecast


@unittest.skipUnless(HAS_FUSION, 'requires isolated fusion dependencies')
class FusionReplayTest(unittest.TestCase):
    def setUp(self):
        self.start = 1767225600000
        self.spec = dict(tickSz='0.1', lotSz='0.01', minSz='0.01', ctVal='0.01')
        self.rows = [[str(self.start + i * STEP), '100', '103', '97', '100', '50'] for i in range(4)]

    def test_delayed_decision_cannot_cross_flat_window_boundary(self):
        signal = self.start + STEP
        stale = replay(self.rows, self.spec, {self.start: (1, True)}, 1, {}, {}, 'delay')
        self.assertEqual(stale['orders'], 0)
        current = replay(self.rows, self.spec, {signal: (1, True)}, 1, {}, {}, 'delay')
        self.assertEqual(current['orders'], 1)
        fill, = current['trades']
        self.assertEqual(fill['signalAt'], time_string(signal))
        self.assertEqual(fill['submittedAt'], time_string(signal + STEP))
        self.assertEqual(fill['datetime'], fill['submittedAt'])
        self.assertEqual(fill['fillBarClose'], time_string(signal + 2 * STEP))

    def test_invalid_fold_cannot_wrap_purged_training_slice_into_future(self):
        # A negative iloc stop would take almost the entire input as training.
        with self.assertRaisesRegex(ValueError, 'history'):
            forecast(pd.DataFrame(index=range(500)), HORIZON - 1, 20)

    def test_bar_open_settlement_precedes_entry_and_reversal(self):
        a, b = self.start + STEP, self.start + 2 * STEP
        decisions = {a: (1, True), b: (-1, True)}
        rates = {a: Decimal('0.25'), b: Decimal('0.1'), b+STEP: Decimal('0.02')}
        marks = {t: Decimal(100) for t in rates}
        result = replay(self.rows, self.spec, decisions, 1, rates, marks)
        # Flat at a, long 0.01 BTC at b, short 0.01 BTC at b+STEP.
        self.assertEqual(result['base']['fundingUsdt'], -0.08)
        self.assertEqual(result['stress']['fundingUsdt'], -0.08)
        self.assertEqual(result['base']['closedTrades'], 1)

    def test_zero_volume_bar_expires_orders_and_still_takes_decisions(self):
        self.rows[1][5] = '0'
        decisions = {self.start + STEP: (1, True), self.start + 2 * STEP: (-1, True)}
        result = replay(self.rows, self.spec, decisions, 1, {}, {})
        self.assertEqual(result['orders'], 2)
        self.assertEqual([fill['direction'] for fill in result['trades']], ['SHORT'])

    def depth(self, records):
        instrument = perpetual(self.spec)
        signal = SimpleNamespace(ts_event=self.start * 1_000_000)
        stream = (json.dumps(dict(row, instId=SYMBOL)) for row in records)
        return list(depth_events(stream, instrument, signal))

    def test_only_book_events_refresh_book_age(self):
        book = dict(type='snapshot', seqId=8, ts=self.start - 2000, bids=[['99','1']], asks=[['101','1']])
        trade = dict(type='trade', ts=self.start, side='sell', tradeId='1', px='99', sz='1')
        later = dict(trade, ts=self.start + 1, tradeId='2')
        with self.assertRaisesRegex(ValueError, 'Missing book'):
            self.depth([book, trade, later])
        heartbeat = dict(type='update', seqId=8, prevSeqId=8, ts=self.start, bids=[], asks=[])
        self.depth([book, heartbeat, trade, later])

    def test_repeated_trade_or_repeated_nonempty_sequence_cannot_supply_liquidity(self):
        book = dict(type='snapshot', seqId=8, ts=self.start, bids=[['99','1']], asks=[['101','1']])
        trade = dict(type='trade', ts=self.start + 1, side='sell', tradeId='7', px='99', sz='1')
        with self.assertRaisesRegex(ValueError, 'duplicate trade'):
            self.depth([book, trade, trade])
        update = dict(type='update', seqId=8, prevSeqId=8, ts=self.start + 1, bids=[['99','2']], asks=[])
        with self.assertRaisesRegex(ValueError, 'sequence'):
            self.depth([book, update, trade])
        # A linked OKX maintenance reset may legitimately have a smaller seqId.
        self.depth([book, dict(update, seqId=2), trade])

    def test_rejects_off_tick_depth_before_rounding_changes_queue(self):
        book = dict(type='snapshot', seqId=1, ts=self.start, bids=[['99.03','1']], asks=[['101','1']])
        with self.assertRaisesRegex(ValueError, 'increments'):
            self.depth([book])
