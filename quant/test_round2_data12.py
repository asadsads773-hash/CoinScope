"""Synthetic integrity fixtures, not research data."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import round1_data12 as r1
import round2_data12 as r2
from test_round1_data12 import fixture


def sample(source):
    start = r1.START
    end = start + 15 * r2.DAY + r2.STEP
    raw = fixture()
    raw.update(started=end + 1, asOf=end + 3, end=end)
    quarter_rows = [[str(t), '8', '10', '7', '9', '1', '1', '8', '1']
                    for t in range(start, end, r2.QUARTER)]
    for sym, asset in raw['assets'].items():
        asset['meta'].update(tickSz='0.1', instType='SWAP')
        asset['book']['ts'] = str(end + 2)
        asset['bars'] = [[str(t), '8', '10', '7', '9', '16', '16', '128', '1']
                         for t in range(start, end, r2.STEP)]
        asset['funding'] = [dict(instId=sym+'-USDT-SWAP', instType='SWAP', fundingTime=str(t),
                                 realizedRate='-.0001')
                            for t in range(start, end + 1, r1.INTERVAL)]
    (source.parent/'raw').mkdir()
    (source.parent/'raw'/f'{end+3}.json').write_bytes(r1._bytes(raw))
    r1.write_dataset(raw, source)
    return quarter_rows


class FramesTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.source = Path(tmp.name)/'market.json'
        self.path = Path(tmp.name)/'round2'/'frames.json'
        self.bars = sample(self.source)

    def fetch(self, endpoint, **params):
        self.assertEqual(endpoint, 'market/history-candles')
        self.assertEqual(params['bar'], '15m')
        self.assertIn(params['instId'][:-10], r1.SYMBOLS)
        self.assertGreaterEqual(params['before'], r1.START - 1)
        index = (params['after'] - r1.START) // r2.QUARTER
        return self.bars[max(0, index-params['limit']):index][::-1]

    def build(self):
        with patch.object(r2, '_public', self.fetch):
            return r2.build(self.path, self.source, refresh=True)

    def test_offline_roundtrip_and_calendar(self):
        with self.assertRaises(FileNotFoundError):
            r2.build(self.path, self.source)
        frames, audit = self.build()
        self.assertEqual(frames['4H'], r1.load_dataset(self.source))
        self.assertEqual(r2.load_frames(self.path), (frames, audit))
        self.assertEqual(r2.build(self.path, self.source), (frames, audit))
        self.assertEqual(set(frames), set(r2.STEPS))
        self.assertEqual(audit['periods']['1D']['count'], 14)
        self.assertEqual(audit['periods']['1W']['count'], 1)
        self.assertFalse(audit['assets']['QQQ']['eligible'])
        self.assertEqual(audit['assets']['QQQ']['activeHoursUTC'], list(range(24)))
        for p, frame in frames.items():
            b = frame['assets']['BTC']['bars']
            self.assertEqual(b[0][5], r2.STEPS[p] // r2.QUARTER)
            self.assertEqual(b[-1][0] + r2.STEPS[p], frame['end'])
            self.assertLessEqual(frame['assets']['SPY']['funding'][-1][0], frame['end'])
        self.assertEqual((frames['1D']['start']+r2.INTERVAL) % r2.DAY, 0)
        self.assertEqual((frames['1W']['start']+r2.INTERVAL) % (7*r2.DAY), 4*r2.DAY)

    def test_bad_download_never_publishes(self):
        for idx, value in [(8, '0'), (0, self.bars[-2][0]), (1, '11'), (6, '-1')]:
            with self.subTest(field=idx):
                old = self.bars[-1][idx]
                self.bars[-1][idx] = value
                with self.assertRaises(ValueError):
                    self.build()
                self.assertFalse(self.path.exists())
                self.bars[-1][idx] = old

    def test_download_must_match_4h(self):
        self.bars[-1][4] = '8'
        with self.assertRaisesRegex(ValueError, 'disagree'):
            self.build()
        self.assertFalse(self.path.exists())

    def test_bad_cache_does_not_overwrite_previous_snapshot(self):
        self.build()
        prior = self.path.read_bytes()
        page = next((self.path.parent/'raw').glob('BTC*.json'))
        value = json.loads(page.read_bytes())
        value['params']['instId'] = 'SPY-USDT-SWAP'
        page.write_bytes(r1._bytes(value))
        with self.assertRaisesRegex(ValueError, 'checksum'):
            r2.build(self.path, self.source)
        self.assertEqual(self.path.read_bytes(), prior)

    def test_checksum_funding_schedule_and_denominations(self):
        self.build()
        data = json.loads(self.path.read_bytes())
        data['base']['assets']['SPY']['funding'].pop(1)
        self.path.write_bytes(r1._bytes(data))
        with self.assertRaisesRegex(ValueError, 'checksum'):
            r2.load_frames(self.path)
        del data['base']['sha256']
        data['base']['sha256'] = r2.sha(data['base'])
        del data['sha256']
        data['sha256'] = r2.sha(data)
        self.path.write_bytes(r1._bytes(data))
        with self.assertRaisesRegex(ValueError, 'coverage'):
            r2.load_frames(self.path)
        self.build()
        data = json.loads(self.path.read_bytes())
        data['contracts']['XAU']['ctVal'] = '5'
        del data['sha256']
        data['sha256'] = r2.sha(data)
        self.path.write_bytes(r1._bytes(data))
        with self.assertRaisesRegex(ValueError, 'contract sizing'):
            r2.load_frames(self.path)


if __name__ == '__main__':
    unittest.main()
