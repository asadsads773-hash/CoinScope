import unittest
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from types import SimpleNamespace

from development_audit import cb, crosscheck, diagnostics


class AuditTest(unittest.TestCase):
    def test_reversal_funding_and_mark(self):
        start = datetime(2026, 1, 1, tzinfo=timezone.utc)
        bars = [SimpleNamespace(datetime=start + timedelta(hours=4*i), close_price=100)
                for i in range(42)]
        trades = [dict(datetime=bars[i].datetime.isoformat(), direction=d, volume=v, price=p)
                  for i, d, v, p in [(0, 'LONG', 2, 100), (1, 'SHORT', 3, 105)]]
        t = cb.timestamp(trades[1]['datetime'])
        result = diagnostics(trades, bars, 1, {t: Decimal('.01')}, {t: Decimal(100)}, 10)
        self.assertAlmostEqual(result['expectancy'], 10 - 2 - .410)
        self.assertAlmostEqual(result['markedNet'], 5 - .205)
        self.assertAlmostEqual(result['net'], 12.385)
        self.assertEqual(result['closed'], 1)

    def test_missing_or_changed_short_bar(self):
        def row(i):
            return [i*900000, 2, 3, 1, 2, 1, 0, 0, '1']
        data = {'candles': [row(0)]}
        data['candles'][0][5] = 16
        short = dict(candles=[row(i) for i in range(16)], end=cb.STEP)
        self.assertEqual(crosscheck(data, short)['mismatches'], [])
        short['candles'][2][2] = 4
        self.assertEqual(crosscheck(data, short)['mismatches'], [0])
        short['candles'].pop(3)
        with self.assertRaises(ValueError):
            crosscheck(data, short)
