"""Integration tests for the isolated fusion image and its publication rules."""
from importlib.util import find_spec
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from hashlib import sha256
import json
import math
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from fusion_health import check

HAS_FUSION = all(find_spec(pkg) for pkg in ('vectorbt', 'nautilus_trader', 'qlib', 'filelock'))
if HAS_FUSION:
    import fusion_worker
    from candidate_baseline import STEP, SYMBOL, WARM_RESERVE, WINDOW, validate_snapshot
    from fetch_research_snapshot import capture
    from fusion_depth import check_entry
    from fusion_experiment import trade_diagnostics
    from filelock import FileLock, Timeout
    from fusion_plan import CASES
    from fusion_signals import features, forecast
    from fusion_forward import advance, forward_ledger
    from fusion_worker import refresh, run_once


def fixture(offset=0):
    start = 1767225600000 + STEP * offset
    end = start + WINDOW * STEP * 3
    candles = []
    for index in range(-WARM_RESERVE, WINDOW * 3):
        close = round(50000 + 1800 * math.sin((index + offset) / 9.0), 1)
        candles.append([str(start + index * STEP), str(close), str(close + 400), str(close - 400),
                        str(close), '1000', '0', '0', '1'])
    spec = dict(instId=SYMBOL, ctType='linear', settleCcy='USDT', ctValCcy='BTC', state='live',
                ctVal='0.01', lotSz='0.01', minSz='0.01', tickSz='0.1')
    return dict(start=start, end=end, asOf=end, instrument=spec, candles=candles,
                markCandles=[[str(t), '50000', '', '', '', '1'] for t in range(start, end, STEP)],
                funding=[dict(instId=SYMBOL, fundingTime=str(t), realizedRate='0.0001')
                         for t in range(start, end, STEP) if t % (STEP * 2) == 0])


def public_feed(data, calls):
    """Public pages in reverse chronological order, including an older settlement."""
    funding = data['funding']
    older = dict(funding[0], fundingTime=str(int(funding[0]['fundingTime']) - 2 * STEP))
    sources = {'market/history-candles': data['candles'], 'market/history-mark-price-candles': data['markCandles'],
               'public/funding-rate-history': [older, *funding]}

    def fetch(path, **params):
        calls.append(path)
        if path == 'public/time':
            return [{'ts': data['asOf']}]
        if path == 'public/instruments':
            return [data['instrument']]
        rows = sources[path]
        return [row for row in reversed(rows)
                if int(row['fundingTime'] if isinstance(row, dict) else row[0]) < params['after']][:params['limit']]

    return fetch


class FusionHealthTest(unittest.TestCase):
    def test_health_grace_only_covers_the_immediately_previous_close(self):
        close = datetime(2026, 12, 12, 8, tzinfo=timezone.utc)
        with TemporaryDirectory() as folder:
            path = Path(folder) / 'report.json'

            def write(hours, mode='watch'):
                cutoff = (close + timedelta(hours=hours)).isoformat()
                path.write_text(json.dumps(dict(to=cutoff, mode=mode)))

            write(-4)
            check(path, close + timedelta(minutes=19, seconds=59))
            with self.assertRaises(ValueError):
                check(path, close + timedelta(minutes=20))
            for hours, mode in ((-8, 'watch'), (4, 'watch'), (0, 'replay')):
                write(hours, mode)
                with self.assertRaises(ValueError):
                    check(path, close)
            write(0)
            check(path, close + timedelta(hours=3, minutes=59))


@unittest.skipUnless(HAS_FUSION, 'requires isolated fusion dependencies')
class FusionTest(unittest.TestCase):
    def test_reject_invalid_series_and_contract_increments(self):
        for series, index, value in (('candles', 3, '9999999'), ('candles', 5, 'NaN'), ('markCandles', 1, '0')):
            with self.subTest(series=series, index=index), self.assertRaises(ValueError):
                data = fixture()
                data[series][-1][index] = value
                validate_snapshot(data)
        data = fixture()
        data['instrument']['tickSz'] = '0'
        with self.assertRaisesRegex(ValueError, 'increments'):
            validate_snapshot(data)
        data = fixture()
        data['funding'].pop(10)
        with self.assertRaisesRegex(ValueError, 'history has a gap'):
            validate_snapshot(data)

    def test_stress_attribution_reconciles_closed_and_marked_positions(self):
        def windows(net):
            return [{'paths': {'highFirst': {'stress': {'netUsdt': net}}}}]

        closed = dict(stressNetUsdt=-2.0, turnoverUsdt=200, costUsdt=0.28, markedExit=False)
        marked = dict(closed, stressNetUsdt=17.0, markedExit=True)
        result = trade_diagnostics([closed, marked], windows(15))
        self.assertEqual(result, dict(closedNetUsdt=-2, markedNetUsdt=17, markedExits=1,
                                      withoutBestUsdt=-2, breakEvenCostBps=389))
        self.assertEqual(trade_diagnostics([closed], windows(-2))['withoutBestUsdt'], -2)
        self.assertIsNone(trade_diagnostics([], windows(0))['breakEvenCostBps'])
        with self.assertRaisesRegex(ValueError, 'reconcile'):
            trade_diagnostics([closed], windows(0))

    def test_single_refresh_rejects_concurrent_writer_and_does_not_promise_a_retry(self):
        with TemporaryDirectory() as folder:
            directory = Path(folder)
            fetch = public_feed(fixture(), [])
            with FileLock(str(directory / 'writer.lock')):
                with self.assertRaises(Timeout):
                    refresh(directory, fetch, continuous=False)
            self.assertFalse((directory / 'worker-status.json').exists())
            with patch('fusion_worker.capture', side_effect=OSError('feed unavailable')):
                with self.assertRaisesRegex(OSError, 'feed unavailable'):
                    refresh(directory, fetch, continuous=False)
            status = json.loads((directory / 'worker-status.json').read_bytes())
            self.assertEqual(status['phase'], 'RETRY')
            self.assertNotIn('nextRetryAt', status)

    def test_incremental_history_matches_full_and_recaptures_revised_data(self):
        prior, current = fixture(), fixture(1)
        calls = []
        fetch = public_feed(current, calls)
        self.assertEqual(capture(fetch, previous=prior), current)
        self.assertEqual(len(calls), 5)
        calls.clear()
        current['candles'][-5][5] = '982'
        self.assertEqual(capture(fetch, previous=prior), current)
        self.assertGreater(calls.count('market/history-candles'), 1)
        self.assertEqual(calls.count('market/history-mark-price-candles'), 1)
        self.assertEqual(capture(fetch), current)

    def test_crash_reinstalls_full_batch_without_duplicate_forward_bars(self):
        with TemporaryDirectory() as folder:
            directory = Path(folder)
            first, second = fixture(), fixture(1)
            original = run_once(directory, first, live=True)
            save = fusion_worker.publish

            def interrupt_report(path, data):
                if path.name == 'report.json':
                    raise OSError('simulated interruption')
                save(path, data)

            with patch('fusion_worker.publish', side_effect=interrupt_report):
                with self.assertRaisesRegex(OSError, 'interruption'):
                    refresh(directory, public_feed(second, []))
            self.assertTrue((directory / 'pending.json').exists())
            self.assertEqual(json.loads((directory / 'report.json').read_bytes())['to'], original['to'])
            self.assertEqual(json.loads((directory / 'worker-status.json').read_bytes())['phase'], 'RETRY')
            calls = []
            with patch('fusion_worker.run_experiment', side_effect=AssertionError('duplicate run')):
                refresh(directory, public_feed(second, calls))
            self.assertEqual(calls, ['public/time'])
            self.assertFalse((directory / 'pending.json').exists())
            report = json.loads((directory / 'report.json').read_bytes())
            self.assertEqual(report['forward']['bars'], 1)
            self.assertEqual(report['forwardSha256'], sha256((directory / 'forward.json').read_bytes()).hexdigest())
            self.assertEqual(report['inputSha256'], sha256((directory / 'snapshot.json').read_bytes()).hexdigest())
            self.assertEqual(json.loads((directory / 'worker-status.json').read_bytes())['phase'], 'READY')
            state = json.loads((directory / 'forward.json').read_bytes())
            state['bars'][0]['missed'] = not state['bars'][0]['missed']
            save(directory / 'forward.json', state)
            with self.assertRaisesRegex(ValueError, 'checksum'):
                refresh(directory, public_feed(second, []))

    def test_late_capture_does_not_create_a_retroactive_entry(self):
        first, second = fixture(), fixture(1)
        prior = advance(None, first, {'signals': []})
        signal = {'barOpen': second['end'] - STEP, 'direction': 1, 'allow': dict.fromkeys(CASES, True)}
        result = advance(prior, second, {'signals': [signal]}, observed_at=second['end'] + 300001)
        self.assertTrue(result['bars'][-1]['missed'])
        self.assertNotIn('decision', result['bars'][-1])
        timely = advance(prior, second, {'signals': [signal]}, observed_at=second['end'] + 300000)
        self.assertIn('decision', timely['bars'][-1])

    def test_forward_mark_includes_both_costs_and_funding_before_reversal(self):
        history = advance(None, fixture(), {'signals': []})
        history['contracts'] = '1'
        start = history['start']
        for index in range(3):
            item = dict(start=start + index * STEP, high='105', low='95', close='100', volume='50', missed=False)
            if index < 2:
                item['decision'] = dict(direction=1 if not index else -1, allow=dict.fromkeys(CASES, True),
                                        reference='100', barOpen=item['start'])
            if index == 2:
                item.update(rate='0.01', mark='100')
            history['bars'].append(item)
        result = forward_ledger(history, 'baseline')
        self.assertEqual(result['closedTrades'], 1)
        self.assertEqual(result['fundingPnlRecordedUsdt'], Decimal('-0.01'))
        self.assertEqual(result['estimatedExitFeeUsdt'], Decimal('0.0007'))
        self.assertEqual(result['netMarkedPnlUsdt'], Decimal('0.003') - Decimal('0.01') - Decimal('4.001') * Decimal('0.0007'))
        self.assertEqual(result['stressMarkedPnlUsdt'], Decimal('0.003') - Decimal('0.01') - Decimal('4.001') * Decimal('0.0014'))
        self.assertEqual(result['maxMarkedDrawdownUsdt'], -result['netMarkedPnlUsdt'])
        self.assertFalse(result['reviewReady'])

    def test_review_counts_effective_bars_and_complete_exits(self):
        history = advance(None, fixture(), {'signals': []})
        for i in range(540):
            item = dict(start=history['start'] + i * STEP, high='105', low='95', close='100', volume='50', missed=False)
            if i <= 20:
                item['decision'] = dict(direction=1 if i % 2 == 0 else -1, allow=dict.fromkeys(CASES, True),
                                        reference='100', barOpen=item['start'])
            history['bars'].append(item)
        result = forward_ledger(history, 'baseline')
        self.assertEqual(result['closedTrades'], 20)
        self.assertTrue(result['reviewReady'])
        history['bars'][-1]['missed'] = True
        self.assertFalse(forward_ledger(history, 'baseline')['reviewReady'])
        history['bars'][-1]['missed'] = False
        del history['bars'][20]['decision']
        self.assertFalse(forward_ledger(history, 'baseline')['reviewReady'])

    def test_engines_compare_same_input_and_retry_does_not_duplicate(self):
        with TemporaryDirectory() as folder:
            directory = Path(folder)
            data = fixture()
            result = run_once(directory, data, live=True)
            self.assertGreater(result['matched'], 10)
            self.assertEqual(set(result['runs']), set(CASES))
            self.assertEqual(result['forward']['bars'], 0)
            self.assertEqual(result['runs']['baseline']['stressDelta'], 0)
            self.assertAlmostEqual(sum(t['stressNetUsdt'] for t in result['baselineEntries']),
                                   result['runs']['baseline']['vnStress'], places=4)
            replay = result['runs']['baseline']['nautilus']
            self.assertGreater(replay['normal']['orders'], 0)
            self.assertNotEqual(replay['normal']['stress'], replay['delay']['stress'])
            self.assertNotEqual(replay['normal']['stress'], replay['half']['stress'])
            self.assertNotEqual(replay['normal']['stress'], replay['miss']['stress'])
            with patch('fusion_worker.run_experiment', side_effect=AssertionError('duplicate run')):
                self.assertEqual(run_once(directory, data, live=True)['matched'], result['matched'])
            with self.assertRaises(ValueError):
                run_once(directory, data)
            newer = fixture(1)
            newer['candles'][-1][8] = '0'
            with self.assertRaisesRegex(ValueError, 'confirmed candles'):
                run_once(directory, newer, live=True)
            self.assertEqual(json.loads((directory / 'report.json').read_bytes())['to'], result['to'])

    def test_future_prices_do_not_change_earlier_forecast(self):
        data = fixture()
        frame = features(data['candles'])
        pred, prob, fold = forecast(frame, 300, 468)
        self.assertLess(fold['trainLabelEnd'], fold['testStart'])
        for row in data['candles'][310:]:
            row[4] = '55000'
        other, other_prob, _ = forecast(features(data['candles']), 300, 468)
        self.assertEqual(pred[:10].tolist(), other[:10].tolist())
        self.assertEqual(prob[:10].tolist(), other_prob[:10].tolist())

    def test_forward_starts_flat_freezes_signals_and_skips_missed_decisions(self):
        first, second, third = fixture(), fixture(1), fixture(3)
        history = advance(None, first, {'signals': []})
        signal = {'barOpen': second['end'] - STEP, 'direction': 1,
                  'allow': {key: key == 'baseline' for key in CASES}}
        history = advance(history, second, {'signals': [signal]})
        self.assertFalse(forward_ledger(history, 'baseline')['entries'])
        third['candles'][-2][3] = '40000'
        history = advance(history, third, {'signals': []})
        self.assertEqual(len(history['bars']), 3)
        self.assertEqual(sum(item['missed'] for item in history['bars']), 1)
        self.assertGreater(forward_ledger(history, 'baseline')['positionContracts'], 0)
        self.assertEqual(forward_ledger(history, 'qlib')['positionContracts'], 0)
        with self.assertRaises(ValueError):
            advance(history, first, {'signals': []})

    def test_book_trade_queue_and_sequence_gap(self):
        data = fixture()
        ts = data['end']
        row = data['candles'][-1]
        bid = str(round(float(row[4]) - 0.1, 1))
        events = [dict(type='snapshot', seqId=1, ts=ts-10, bids=[[bid, '1']], asks=[[row[4], '1']]),
                  dict(type='trade', ts=ts+20, tradeId='1', side='sell', px=bid, sz='3'),
                  dict(type='update', ts=ts+30, prevSeqId=1, seqId=2, bids=[[bid, '0']], asks=[])]
        with TemporaryDirectory() as folder:
            path = Path(folder) / 'depth.jsonl'
            def run():
                path.write_text('\n'.join(json.dumps(dict(e, instId=SYMBOL)) for e in events))
                return check_entry(path, data['instrument'], row, 1, 0.2)
            self.assertEqual(run()['fills'][0]['contracts'], 0.2)
            events[-1]['prevSeqId'] = 0
            with self.assertRaisesRegex(ValueError, 'sequence gap'):
                run()
