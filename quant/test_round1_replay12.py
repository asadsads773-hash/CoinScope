"""All manufactured prices here are isolated correctness fixtures, never research input."""
import copy
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import round1_12 as app
import round1_replay12 as sim
from round1_data12 import START, STEP, INTERVAL, write_dataset
from test_round1_data12 import fixture


def dataset(n=240):
    raw = fixture()
    end = START + n*STEP
    raw.update(end=end, started=end+1, asOf=end+3)
    for j, a in enumerate(raw['assets'].values()):
        a['bars'] = []
        for i in range(n):
            p = 100 + i*.4 + .1*((i+j)%4)
            a['bars'].append([START+i*STEP, p, p+1, p-1, p+.2, 100000, 100000, 100000*p, '1'])
        a['funding'] = [dict(a['funding'][0], fundingTime=t, realizedRate=(j-1)*.0001)
                        for t in range(START, end+1, INTERVAL)]
        a['book']['ts'] = end+1
        a['meta'].update(lotSz='.01', minSz='.01')
    return raw


class RoundOneTests(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        self.path = self.folder/'market.json'
        self.data = write_dataset(dataset(), self.path)

    def test_split_future_prices_and_funding_do_not_train(self):
        train, test, split = sim.windows(self.data)
        self.assertLess(train[-1]['end'], split)
        self.assertGreaterEqual(test[0]['signalAt'], split)
        self.assertEqual(test[0]['at']-test[0]['signalAt'], STEP)
        self.assertTrue(all(r['end']-r['at']==3*STEP for r in train+test))
        for k, row in enumerate(test[1:]):
            self.assertLess(test[k]['end'],row['at'])
        alt = copy.deepcopy(self.data)
        for a in alt['assets'].values():
            for b in a['bars']:
                if b[0] >= split:
                    b[1:5] = [v*3 for v in b[1:5]]
            for f in a['funding']:
                if f[0] >= split:
                    f[1] = -.1
        later, _, _ = sim.windows(alt)
        self.assertEqual(train,later)
        a = alt['assets']['BTC']
        i = 60
        initial = sim.factors(a,i)
        for f in a['funding']:
            if f[0] >= a['bars'][i][0]+STEP:
                f[1] = 99
        a['bars'][i+1][4] = 99999
        self.assertEqual(sim.factors(a,i), initial)

    def test_qualifying_simulated_legs_share_one_budget(self):
        # Fully artificial up/down trends exercise the positive path independently
        # of whether any real candidate qualified. Not written to output.
        raw = dataset()
        for symbol in ('XAU', 'SPY'):
            for bar in raw['assets'][symbol]['bars']:
                _, o, h, l, c = bar[:5]
                bar[1:5] = [300-o, 300-l, 300-h, 300-c]
        d = write_dataset(raw, self.path)
        summary, book = app.study(d)
        trades = book['pool']['test']['fills']
        self.assertTrue(trades)
        self.assertEqual({f['side'] for f in trades}, {-1,1})
        self.assertEqual(len({(f['entryAt'], f['symbol']) for f in trades}),len(trades))
        self.assertAlmostEqual(summary['pool']['test']['net'],sum(f['net'] for f in trades))
        self.assertFalse(summary['decision']['promotion'])
        self.assertFalse(summary['permissions']['orders'])
        if (d['end']//STEP-1) % 4:
            self.assertTrue(all(not s['side'] for s in summary['decision']['signals']))

    def test_rolling_source_extension_never_rewrites_settled_history(self):
        fresh = dataset(242)
        for a in fresh['assets'].values():
            a['funding'] = a['funding'][1:]
        merged = write_dataset(fresh,self.path,extend=True)
        self.assertEqual(merged['priorSha256'],self.data['sha256'])
        for symbol, a in merged['assets'].items():
            self.assertEqual(a['bars'][:-2],self.data['assets'][symbol]['bars'])
            self.assertEqual(a['funding'][:-1],self.data['assets'][symbol]['funding'])
        snapshot = self.path.read_bytes()
        fresh['assets']['BTC']['funding'][0]['realizedRate'] = .001
        with self.assertRaisesRegex(ValueError,'revised funding'):
            write_dataset(fresh,self.path,extend=True)
        with self.assertRaisesRegex(ValueError,'backwards'):
            write_dataset(dataset(),self.path,extend=True)
        self.assertEqual(self.path.read_bytes(),snapshot)

    def test_daily_budget_and_recovery_are_offline_by_default(self):
        calls = []
        def observe(folder, shadow):
            calls.append((folder,shadow))
            if len(calls)==1:
                raise ValueError('fixture unavailable')
            return {'runId':'fixture','pool':{'status':'idle','test':{'net':0}}}
        with (patch('sys.argv',['round1_12','--days','2']), patch('builtins.print'),
              patch.object(app.source,'capture', side_effect=AssertionError('network')),
              patch.object(app.source,'DEFAULT',self.folder), patch.object(app,'publish',observe),
              patch.object(app.time,'sleep') as wait):
            app.main()
        wait.assert_called_once_with(86400)
        self.assertEqual(calls,[(self.folder,None)]*2)
        self.assertFalse(json.loads((self.folder/'errors.jsonl').read_bytes())['orders'])

    def test_shared_pool_costs_and_rounding(self):
        train, _, split = sim.windows(self.data)
        r = sim.replay(train, ['trend','reverse','volume'], 200, train[0]['signalAt'], split)
        self.assertGreater(r['stats']['trades'],0)
        self.assertTrue(r['rejected'])
        for row in r['periods']:
            trades = [e for e in r['fills'] if e['entryAt']==row['at']]
            self.assertEqual(len(set(f['symbol'] for f in trades)), len(trades))
            self.assertLessEqual(row['gross'],140+1e-9)
            self.assertLessEqual(row['risk'],4+1e-9)
            self.assertLessEqual(sum(f['symbol'] in ('QQQ','SPY') for f in trades), 1)
            for f in trades:
                self.assertEqual(f['rule'],'trend')
                self.assertLessEqual(f['risk'], 1+1e-9)
                self.assertAlmostEqual(f['contracts']*100, round(f['contracts']*100))
                fee = (f['entry']+f['exit'])*f['contracts']*sim.FEE
                self.assertAlmostEqual(f['fees']+f['slippage'], fee)
                rates = self.data['assets'][f['symbol']]['funding']
                carry = sum(x for t,x in rates if f['entryAt'] < t <= f['at'])
                self.assertAlmostEqual(f['funding'], -f['side']*f['gross']*carry)
        self.assertAlmostEqual(r['stats']['net'],sum(f['net'] for f in r['fills']))

    def test_pair_is_not_filled_with_one_infeasible_leg(self):
        rows = sim.windows(self.data)[0][:1]
        row = rows[0]
        def run():
            return sim.replay(rows,['pair'],200,row['signalAt'],row['end'])
        pair = run()['fills']
        self.assertEqual([p['side'] for p in pair], [1,-1])
        self.assertGreaterEqual(min(p['gross'] for p in pair), .95*max(p['gross'] for p in pair))
        row['markets'][pair[0]['symbol']]['minimum'] = 9999
        self.assertFalse(run()['fills'])

    def test_midnight_and_persistent_halt(self):
        day = sim.DAY
        anchors = {}
        monday = (4+7*2900)*day-8*3600000
        sim.update_anchors(anchors,monday-STEP,200)
        sim.update_anchors(anchors,monday,199)
        self.assertEqual(sim.update_anchors(anchors,monday+STEP,195),(199,199))
        rows = sim.windows(self.data)[0][:3]
        for m in rows[0]['markets'].values():
            m['bars'][0][3] = .001
        result = sim.replay(rows, ['trend'], 200, rows[0]['signalAt'], rows[-1]['end'])
        self.assertTrue(result['halted'])
        self.assertTrue(all(p['gross']==0 for p in result['periods'][1:]))
        with patch.object(sim,'filter_reason',return_value=''):
            _, _, picks = sim.fit(rows,rows[0]['signalAt'],rows[-1]['end'])
            self.assertNotIn('trend',picks)

    def test_prior_volatility_matching_and_bootstrap(self):
        rows = sim.windows(self.data)[0]
        a = sim.replay(rows,['trend'],200,rows[0]['signalAt'],rows[-1]['end'])
        s = a['stats']
        self.assertAlmostEqual(s['riskNet']-s['riskBenchmark'],s['riskExcess'])
        self.assertEqual(sim.interval(a['periods']), sim.interval(a['periods']))
        self.assertIsNone(sim.interval(a['periods'][:8]))
        row = copy.deepcopy(rows[0])
        row['basketVol'] = 0
        self.assertIsNone(sim.match_risk(row,a['fills'][:1],200,1,2))

    def test_empty_pool_and_challenges(self):
        with patch.object(sim,'filter_reason',return_value='test veto'):
            report, ledger = app.study(self.data)
        self.assertEqual(len(report['capacity']),7)
        self.assertEqual(ledger['pool']['test']['fills'],[])
        self.assertTrue(all(a['net']==0 and a['capitalCosts']['5']<0 for a in report['capacity']))
        self.assertEqual(len(report['budgets']),5)
        self.assertEqual([g['status'] for b in report['budgets'] for g in b['goals']], ['insufficient']*25)
        self.assertFalse(any(report['permissions'].values()))
        self.assertFalse(report['decision']['promotion'])
        self.assertTrue(all(s['side']==0 for s in report['decision']['signals']))
        self.assertTrue(report['ranking'][0]['train']['trades'])
        stats = dict(dd=.06,annual=.20,trades=50)
        self.assertEqual([x['status'] for x in sim.challenge(.10,stats,stats,['trend'])['goals']],
                         ['met','met','missed','missed','missed'])
        self.assertTrue(all(x['status']=='breach' for x in sim.challenge(.05,stats,stats,[])['goals']))

    def test_closed_bar_dedupe_and_corruption(self):
        duplicate = copy.deepcopy(self.data)
        duplicate['asOf'] += 1
        duplicate['assets']['BTC']['quote']['ts'] += 1
        self.assertEqual(app.identity(self.data),app.identity(duplicate))
        duplicate['assets']['BTC']['lot'] *= 2
        self.assertNotEqual(app.identity(self.data),app.identity(duplicate))
        with patch.object(app.source, 'capture',side_effect=AssertionError('network')):
            first = app.publish(self.folder)
            with patch.object(app,'study',side_effect=AssertionError('repeated')):
                self.assertEqual(app.publish(self.folder)['runId'], first['runId'])
            last = (self.folder/'round-one.json').read_bytes()
            (self.folder/'runs'/first['runId']/'ledger.json').write_text('{}')
            with self.assertRaisesRegex(ValueError,'archived evidence'):
                app.publish(self.folder)
            self.assertEqual(last, (self.folder/'round-one.json').read_bytes())

    def test_shadow_is_read_only_and_separate(self):
        saved = self.folder/'saved.json'
        d = dict(version='V12-shadow-1',active=True,first=1,at=2,net=0,nav=200,fees=0,funding=0,
                 realized=0,floating=0,exitReserve=0,quotes={},events=[],trades=0,gross=0)
        saved.write_bytes(app.encode(d))
        self.assertEqual(app.saved_balance(saved)['net'],0)
        self.assertEqual(json.loads(saved.read_bytes()),d)
        for changes in [dict(nav=201),dict(active=False),dict(fees=1,funding=1),dict(trades=1)]:
            saved.write_bytes(app.encode(dict(d,**changes)))
            with self.assertRaises(ValueError):
                app.saved_balance(saved)
