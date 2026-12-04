import copy
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import unittest
from unittest.mock import Mock

from btc_forward import STEP, PLAN_FILE, digest, millis, read, replay
from btc_paper import ProtectedBtcMaker
from trade_ledger import exchange_ledger
from vnpy.trader.constant import Direction, Exchange, Offset, Status
from vnpy.trader.object import BarData


SOURCE = {"instId": "BTC-USDT-SWAP", "state": "live", "ctType": "linear", "settleCcy": "USDT",
          "ctValCcy": "BTC", "ctVal": "1", "minSz": "1", "lotSz": "1", "tickSz": "1"}
PLAN = read(PLAN_FILE)
START = datetime(2026, 1, 1, tzinfo=timezone.utc)


def paper(**overrides):
    limits = dict(PLAN["limits"], maxNotionalUsdt=1000, maxTradeLossUsdt=100,
                  maxDrawdownUsdt=1000, volumeParticipation=1)
    limits.update(overrides)
    model = ProtectedBtcMaker([], exchange=SOURCE, limits=limits, funding={}, high_first=True)
    model.symbol = SOURCE["instId"]
    model.vt_symbol = model.symbol + ".LOCAL"
    model.exchange = Exchange.LOCAL
    model.pricetick = 1
    model.strategy = Mock(pos=0, strategy_name="risk-test")
    model.strategy.cancel_all.side_effect = lambda: model.cancel_all(model.strategy)
    return model


def candle(index, open_price=100, high=102, low=98, close=100, volume=100):
    return BarData(symbol=SOURCE["instId"], exchange=Exchange.LOCAL, gateway_name="test",
                   datetime=START + timedelta(hours=4 * index), open_price=open_price, high_price=high,
                   low_price=low, close_price=close, volume=volume)


class PaperProtectionTests(unittest.TestCase):
    def test_gap_protection_reduces_only_filled_contracts_and_retries_residual(self):
        model = paper()
        model.new_bar(candle(0))
        entry, = model.send_order(model.strategy, Direction.LONG, Offset.OPEN, 100, 1, False, False, False)
        model.new_bar(candle(1, volume=3))
        self.assertEqual(model.limit_orders[entry].status, Status.PARTTRADED)
        self.assertEqual(model.ledger.position, 3)

        model.new_bar(candle(2, open_price=90, high=92, low=87, close=90, volume=1))
        self.assertEqual(model.limit_orders[entry].status, Status.CANCELLED)
        self.assertEqual(model.ledger.position, 2)
        self.assertEqual(model.ledger.entries[-1]["reason"], "protective_exit")
        self.assertEqual(model.ledger.entries[-1]["price"], 89)
        self.assertFalse(model.send_order(model.strategy, Direction.LONG, Offset.OPEN, 90, 1, False, False, False))

        model.new_bar(candle(3, open_price=90, high=92, low=89, close=90, volume=5))
        self.assertEqual(model.ledger.position, 0)
        self.assertEqual(model.ledger.closed_trades, 1)
        self.assertEqual(len(model.events), 1)

    def test_unfilled_maker_close_times_out_and_flattens_without_reversing(self):
        model = paper()
        model.new_bar(candle(0))
        model.send_order(model.strategy, Direction.LONG, Offset.OPEN, 100, 1, False, False, False)
        model.new_bar(candle(1))
        close, = model.send_order(model.strategy, Direction.SHORT, Offset.CLOSE, 120, 100, False, False, False)
        model.new_bar(candle(2))
        self.assertGreater(model.ledger.position, 0)
        model.new_bar(candle(3))
        self.assertEqual(model.limit_orders[close].status, Status.CANCELLED)
        self.assertEqual(model.ledger.position, 0)
        self.assertEqual(model.events[-1]["event"], "maker_close_timeout")

    def test_drawdown_freezes_new_entries_after_position_is_closed(self):
        model = paper(maxDrawdownUsdt=2)
        model.new_bar(candle(0))
        model.send_order(model.strategy, Direction.LONG, Offset.OPEN, 100, 1, False, False, False)
        model.new_bar(candle(1))
        model.new_bar(candle(2))
        self.assertEqual(model.ledger.position, 0)
        self.assertIn("drawdown_halt", [event["event"] for event in model.events])
        self.assertFalse(model.send_order(model.strategy, Direction.SHORT, Offset.OPEN, 100, 1, False, False, False))


class LedgerAndForwardTests(unittest.TestCase):
    def test_import_reconciles_partial_fills_rebates_and_funding_without_double_deduction(self):
        fill = {"instId": SOURCE["instId"], "feeCcy": "USDT", "fillSz": "1", "clOrdId": "a"}
        opening = dict(fill, tradeId="1", fillTime="1100", side="buy", fillPx="100", fee="-0.1", fillSz="2")
        closing = dict(fill, tradeId="2", fillTime="1200", side="sell", fillPx="103", fee="0.02", clOrdId="b")
        settle = {"instId": SOURCE["instId"], "ccy": "USDT", "type": "8", "ts": "1150", "billId": "1", "pnl": "-0.4"}
        document = {"instId": SOURCE["instId"], "fromMillis": 1000, "toMillis": 1300, "openingContracts": 0,
                    "endingContracts": 1, "contractValue": "1", "fillsComplete": True, "fundingComplete": True,
                    "fills": [closing, opening, opening], "fundingBills": [settle, settle], "markPrice": 102,
                    "signalPriceByClientOrder": {"a": 99}}
        report = exchange_ledger(document)
        self.assertEqual(len(report["entries"]), 3)
        self.assertEqual(report["netRealizedPnlUsdt"], Decimal("2.52"))
        self.assertEqual(report["unrealizedPnlUsdt"], 2)
        self.assertEqual(report["executionReferencesMissing"], 1)
        self.assertIsNone(exchange_ledger(dict(document, fundingComplete=False))["netRealizedPnlUsdt"])
        with self.assertRaisesRegex(ValueError, "reconcile"):
            exchange_ledger(dict(document, endingContracts=0))

    def test_gap_halts_replay_then_repaired_capture_is_deterministic(self):
        start = millis(PLAN["firstBarOpen"])
        end = start + 2 * STEP
        snapshot = {"asOf": end, "planDigest": digest(PLAN), "exchange": SOURCE,
                    "candles": [[str(when), "100", "102", "98", "100", "10", "0", "0", "1"]
                                for when in range(end - 300 * STEP, end, STEP)],
                    "settlements": [[start + STEP, "0.0001", "100"]]}
        damaged = copy.deepcopy(snapshot)
        damaged["candles"].pop(-2)
        with self.assertRaisesRegex(ValueError, "gap"):
            replay(PLAN, damaged)
        result = replay(PLAN, snapshot)
        self.assertEqual(result["eligibleBars"], 2)
        self.assertEqual(result["status"], "ACCUMULATING_EVIDENCE")
        self.assertEqual(result, replay(PLAN, snapshot))
        no_funding = replay(PLAN, dict(snapshot, settlements=[]))
        self.assertEqual(no_funding["status"], "INCOMPLETE_FUNDING")
        self.assertIsNone(no_funding["highFirst"]["netRealizedPnlUsdt"])
