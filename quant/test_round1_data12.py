"""Isolated data quality fixtures. These prices are not market evidence."""
import copy
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import round1_data12 as data


def fixture():
    start = data.START
    end = start + 6 * data.STEP
    assets = {}
    for symbol in data.SYMBOLS:
        name = symbol + '-USDT-SWAP'
        meta = dict(instId=name, settleCcy='USDT', ctValCcy=symbol, ctType='linear', ctVal='1',
                    ctMult='1', listTime=str(start), lotSz='.1', minSz='.1', state='live')
        bars = [[str(t), '8', '10', '7', '9', '3', '3', '24', '1']
                for t in range(start, end, data.STEP)]
        rates = [dict(instId=name, instType='SWAP', fundingTime=str(t), realizedRate='-.0001')
                 for t in range(start, end + 1, data.INTERVAL)]
        if symbol == 'XAU':
            rates.pop(0)
        book = dict(bids=[['8', '10']], asks=[['9', '10']], ts=str(end + 2))
        assets[symbol] = dict(meta=meta, bars=bars, funding=rates, book=book)
    return dict(started=end + 1, asOf=end + 3, end=end, assets=assets)


class MarketTests(unittest.TestCase):
    def test_common_window_offline_replay(self):
        raw = fixture()
        with tempfile.TemporaryDirectory() as directory, patch.object(
                data, 'urlopen', side_effect=AssertionError('network')):
            path = Path(directory) / 'market.json'
            first = data.write_dataset(raw, path)
            original = path.read_bytes()
            second = data.write_dataset(copy.deepcopy(raw), path)
            self.assertEqual(first, second)
            self.assertEqual(original, path.read_bytes())
            self.assertEqual(first, data.load_dataset(path))
            for asset in first['assets'].values():
                self.assertEqual(len(asset['bars']), 4)
                self.assertEqual(asset['bars'][0][0], data.START + data.INTERVAL)
                self.assertEqual(asset['funding'][-1], [raw['end'], -.0001])
                self.assertEqual(asset['quote']['bids'], 10)

    def test_malformed_or_incomplete_capture_does_not_replace_good_market(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'market.json'
            data.write_dataset(fixture(), path)
            original = path.read_bytes()
            for mutate in (
                lambda a: a['bars'].pop(2),
                lambda a: a['bars'][-1].__setitem__(8, '0'),
                lambda a: a['bars'][-1].__setitem__(0, a['bars'][-2][0]),
                lambda a: a['bars'][-1].__setitem__(2, '1'),
                lambda a: a['bars'][-1].__setitem__(5, '-1'),
                lambda a: a['bars'][-1].__setitem__(6, 'nan'),
                lambda a: a['funding'].pop(-1),
                lambda a: a['funding'].pop(1),
                lambda a: a['funding'].clear(),
                lambda a: a['funding'][-1].update(instId='OTHER', realizedRate='0'),
                lambda a: a['funding'][-1].update(realizedRate='nan'),
                lambda a: a['meta'].update(ctValCcy='OTHER'),
                lambda a: a['meta'].update(minSz='0'),
                lambda a: a['book'].update(ts='1'),
                lambda a: a['book'].update(bids=[['10', '3']]),
            ):
                with self.subTest(mutate=mutate):
                    raw = fixture()
                    mutate(raw['assets']['BTC'])
                    with self.assertRaises(ValueError):
                        data.write_dataset(raw, path)
                    self.assertEqual(path.read_bytes(), original)

    def test_reject_checksum_mismatch(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'market.json'
            d = data.write_dataset(fixture(), path)
            d['assets']['BTC']['bars'][0][4] += 0.1
            path.write_text(json.dumps(d))
            with self.assertRaisesRegex(ValueError, 'checksum'):
                data.load_dataset(path)

    def test_holdout_boundary_and_future_clock(self):
        raw = fixture()
        for asset in raw['assets'].values():
            asset['meta']['listTime'] = '0'
            row = asset['bars'][0].copy()
            row[0] = str(data.START - data.STEP)
            asset['bars'].insert(0, row)
        with self.assertRaisesRegex(ValueError, 'raw candles'):
            data.normalize(raw)
        with patch.object(data.time, 'time_ns', return_value=data.START * 1_000_000):
            with self.assertRaisesRegex(ValueError, 'window'):
                data.normalize(fixture())

    def test_reject_unconfirmed_venue_data(self):
        calls = []
        def fetch(path, **query):
            calls.append(query)
            return [[str(data.START - data.STEP)]]
        with self.assertRaisesRegex(ValueError, 'out-of-range'):
            data._pages(fetch, 'BTC-USDT-SWAP', data.START + data.STEP, False)
        self.assertEqual(calls[0]['before'], data.START - 1)
        self.assertEqual(calls[0]['after'], data.START + data.STEP)
        with self.assertRaisesRegex(ValueError, 'endpoint'):
            data._public('unsupported')

    def test_end_between_settlements_requires_no_future_rate(self):
        raw = fixture()
        raw['end'] -= data.STEP
        raw['started'] -= data.STEP
        raw['asOf'] -= data.STEP
        for asset in raw['assets'].values():
            asset['bars'].pop()
            asset['funding'].pop()
            asset['book']['ts'] = str(raw['asOf'])
        d = data.normalize(raw)
        self.assertEqual(d['assets']['BTC']['funding'][-1][0], raw['end'] - data.STEP)


if __name__ == '__main__':
    unittest.main()
