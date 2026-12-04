from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
import unittest
from unittest.mock import Mock

from runner import templates
from strategies import TrendPullbackStrategy


class TrendPullbackTests(unittest.TestCase):
    def test_entry_uses_recovery_and_never_adds_to_a_position(self):
        model = self.strategy()
        model.on_bar(self.bar(0, 105))
        model.buy.assert_called_once_with(105, 1)
        model.pending.clear()
        model.pos = 1
        model.on_bar(self.bar(1, 106))
        model.buy.assert_called_once()
        model.sell.assert_not_called()

    def test_triggered_exit_retries_after_price_recovers(self):
        model = self.strategy()
        model.pos = 0.5
        model.trail_anchor = 112
        model.on_bar(self.bar(0, 105))
        model.sell.assert_called_once_with(105, 0.5)
        model.pending.clear()
        model.on_bar(self.bar(1, 113))
        self.assertEqual(model.sell.call_count, 2)
        model.cover.assert_not_called()

    def test_template_is_limited_to_four_hour_paper_validation(self):
        row = next(row for row in templates()["templates"] if row["id"] == "trend-pullback")
        self.assertEqual(row["allowedBars"], ["4H"])
        self.assertTrue(row["paperOnly"])

    def test_long_trailing_level_never_loosens_as_the_atr_grows(self):
        model = self.strategy()
        model.pos = 1
        model.on_bar(self.bar(0, 110))
        self.assertEqual(model.trail_level, 104)
        model.am.atr.return_value = 8
        model.on_bar(self.bar(1, 103))
        self.assertEqual(model.trail_level, 104)
        model.sell.assert_called_once_with(103, 1)

    def strategy(self):
        model = TrendPullbackStrategy(None, "trial", "BTC-USDT-SWAP.LOCAL", {})
        model.am = Mock(inited=True, close=[100, 105])
        model.am.ema.side_effect = lambda window, array: [101, 102] if window == 20 else [98, 99]
        model.am.atr.return_value = 2
        model.buy = Mock(return_value=["opening"])
        model.sell = Mock(return_value=["closing"])
        model.cover = Mock(return_value=[])
        model.put_event = Mock()
        model.pending = set()
        model.last_bar = None
        model.trading = True
        return model

    @staticmethod
    def bar(index, close):
        return SimpleNamespace(datetime=datetime(2026, 1, 1, tzinfo=timezone.utc) + timedelta(hours=index * 4),
                               close_price=close)
