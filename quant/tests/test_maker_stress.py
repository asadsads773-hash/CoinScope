from datetime import datetime, timezone
from types import SimpleNamespace
import unittest
from unittest.mock import Mock

from maker_stress import HighFirstMaker, LowFirstMaker, compare_matching
from test_robustness import payload
from vnpy.trader.constant import Direction, Exchange, Offset
from vnpy.trader.object import BarData


def engine(engine_type=HighFirstMaker):
    model = engine_type([], 1, 1, 1)
    model.symbol = "BTC-USDT-SWAP"
    model.vt_symbol = "BTC-USDT-SWAP.LOCAL"
    model.exchange = Exchange.LOCAL
    model.pricetick = 1
    model.strategy = Mock(pos=0, strategy_name="fixture")
    return model


def bar(open_price=100, high=102, low=98, close=100, volume=1):
    return BarData(symbol="BTC-USDT-SWAP", exchange=Exchange.LOCAL, gateway_name="test",
                   datetime=datetime(2026, 1, 1, tzinfo=timezone.utc),
                   open_price=open_price, high_price=high, low_price=low, close_price=close, volume=volume)


class MakerStressTests(unittest.TestCase):
    def test_limit_fill_requires_penetration_and_keeps_limit_price(self):
        model = engine()
        model.new_bar(bar())
        order_id = model.send_limit_order(Direction.LONG, Offset.OPEN, 105, 1)
        self.assertEqual(model.limit_orders[order_id].price, 99)
        model.new_bar(bar(low=99))
        model.new_bar(bar(low=97, volume=0))
        self.assertFalse(model.trades)
        model.new_bar(bar(open_price=97))
        self.assertEqual([trade.price for trade in model.trades.values()], [99])

    def test_stop_child_cannot_fill_using_extreme_before_trigger(self):
        for engine_type, expected in ((HighFirstMaker, [103]), (LowFirstMaker, [])):
            with self.subTest(engine=engine_type):
                model = engine(engine_type)
                model.new_bar(bar())
                model.send_stop_order(Direction.LONG, Offset.OPEN, 104, 1)
                model.new_bar(bar(high=106, low=101, close=105))
                self.assertEqual([trade.price for trade in model.trades.values()], expected)

    def test_reduce_only_fill_uses_reducible_volume(self):
        model = engine()
        model.strategy.pos = 1
        model.trades["opening"] = SimpleNamespace(direction=Direction.LONG, volume=1)
        model.new_bar(bar())
        for _ in range(2):
            model.send_limit_order(Direction.SHORT, Offset.CLOSE, 99, 2)
        model.new_bar(bar(high=104))
        self.assertEqual(model.strategy.pos, 0)
        self.assertEqual([trade.volume for key, trade in model.trades.items() if key != "opening"], [1])

    def test_comparison_runs_all_engines_with_identical_inputs(self):
        report = compare_matching(payload(900))
        cases = [report[key] for key in ("standard", "makerHighFirst", "makerLowFirst")]
        self.assertEqual(len({case["inputDigest"] for case in cases}), 1)
        self.assertTrue(all(case["baseline"]["fillCount"] > 0 for case in cases))
        self.assertEqual(cases[1]["baseline"]["stressReturnPercent"], cases[2]["baseline"]["stressReturnPercent"])


if __name__ == "__main__":
    unittest.main()
