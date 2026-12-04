from datetime import datetime, timedelta, timezone
from decimal import Decimal
from types import SimpleNamespace
import unittest

from candidate_baseline import ledger, timestamp


class CandidateLedgerTest(unittest.TestCase):
    def test_funding_applies_to_pre_settlement_position_and_reverses_for_shorts(self):
        start = datetime(2026, 1, 1, tzinfo=timezone.utc)
        bars = [SimpleNamespace(datetime=start + timedelta(hours=4 * index), close_price=100)
                for index in range(3)]
        settlements = {timestamp(bar.datetime.isoformat()): Decimal('0.01') for bar in bars}
        marks = dict.fromkeys(settlements, Decimal(100))
        trades = [
            {'datetime': bars[0].datetime.isoformat(), 'direction': 'LONG', 'price': 100, 'volume': 1},
            {'datetime': bars[1].datetime.isoformat(), 'direction': 'SHORT', 'price': 100, 'volume': 3},
        ]

        result = ledger(trades, bars, 1, settlements, marks, 50)

        self.assertEqual(result, {'netUsdt': -2.0, 'fundingUsdt': 1.0, 'costUsdt': 3.0,
                                  'drawdownUsdt': 3.0, 'closedTrades': 1, 'fills': 2})
