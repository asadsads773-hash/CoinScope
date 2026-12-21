"""Small deterministic fixtures for the isolated alpha execution study."""
from collections import Counter
from datetime import datetime, timezone
from decimal import Decimal
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock

from alpha_execution import STEP15, SubBarMaker, cb, groups


class ExecutionTest(TestCase):
    def test_group_checks_before_matching(self):
        def row(i, volume):
            return [i*STEP15, 20, 22, 19, 21, volume, 0, 0, '1']
        source = dict(start=0, end=cb.STEP, candles=[row(0, 16)])
        small = dict(end=cb.STEP, candles=[row(i, 1) for i in range(16)])
        self.assertEqual(len(groups(source, small)[0]), 16)
        small['candles'][0][2] = 25
        with self.assertRaises(ValueError):
            groups(source, small)
        small['candles'].pop(3)
        with self.assertRaises(ValueError):
            groups(source, small)

    def engine(self, mode):
        engine = SubBarMaker([], Decimal('.12'), Decimal('.01'), Decimal('.01'),
                             children={0: [(20+i, 22+i, 19+i, 21+i, 1) for i in range(16)]},
                             mode=mode, high_first=True, audit=dict(counts=Counter(), fills=[]))
        engine.strategy = Mock()
        engine.update_daily_close = Mock()
        engine._observe_point = Mock()
        return engine

    def test_strategy_called_once_after_16_children(self):
        bar = SimpleNamespace(datetime=datetime.fromtimestamp(0, timezone.utc), close_price=36)
        for mode, first in [('full', 0), ('lag15', 1)]:
            engine = self.engine(mode)
            engine.mode = object()  # vn.py reserves this field for bar or tick mode.
            engine.new_bar(bar)
            engine.strategy.on_bar.assert_called_once_with(bar)
            prices = [call.args[1] for call in engine._observe_point.call_args_list]
            self.assertEqual(prices, [p+i for i in range(first,16) for p in [20,22,19,21]])
            self.assertEqual(engine.bucket, 15*STEP15)

    def test_missed_eligible_order_never_fills(self):
        engine = self.engine('missThird')
        engine.audit['counts']['eligible'] = 2
        engine.cancel_limit_order = Mock()
        engine._record_fill(SimpleNamespace(vt_orderid='x'), 1, 1)
        engine.cancel_limit_order.assert_called_once_with(engine.strategy, 'x')
        self.assertEqual(engine.audit['counts']['missed'], 1)
        self.assertEqual(engine.audit['fills'], [])
