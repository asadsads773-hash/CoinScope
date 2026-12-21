"""Small deterministic scenarios, never reported as market evidence."""
import copy
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import round2_12 as report
from round2_replay12 import (Q, allocate, available, calibrated, observations, replay,
                             settle)
from round2_signals12 import (ASSETS, DAY, FEATURES, HOUR, carry_at, choose, independent,
                             learn, price_plan, relative, snapshot)


def dataset(n=180):
    assets = {}
    for k,s in enumerate(ASSETS):
        bars = []
        for i in range(n):
            close = 100 + (i%11-5)*.1 + i*.001*(k+1)
            bars.append([i*Q,100.,102.,98.,close,1e5,1e5,1e7,'1'])
        assets[s] = dict(bars=bars,unit=.01,minimum=.01,lot=.01,
                         funding=[[i*Q,.0001] for i in range(0,n,32)])
    return dict(start=0,end=n*Q,assets=assets)


def example():
    data = dataset()
    row = observations(data,data,'15m',120*Q)[0][0]
    for m in row['markets'].values():
        m.update(distance=.005,liquidity=100000)
        m['signals']['breakout'] = 1
    return row


class Causality(unittest.TestCase):
    def test_offsets_partition_eligible_bars_without_moving_split_or_execution_delay(self):
        data = dataset()
        labels = set()
        for phase in range(4):
            train,test = observations(data,data,'15m',120*Q,phase)
            self.assertTrue(train and test)
            self.assertLess(train[-1]['end'],120*Q)
            self.assertGreaterEqual(test[0]['signalAt'],120*Q)
            for r in train+test:
                self.assertEqual((r['signalAt']//Q-1)%4,phase)
                self.assertEqual(r['at'],r['signalAt']+Q)
                self.assertNotIn(r['signalAt'],labels)
                labels.add(r['signalAt'])

    def test_funding_calendar_ignores_simultaneous_settlement(self):
        rates = [[i*8*HOUR,.001] for i in range(22)]
        rates[-1][1] = .99
        self.assertAlmostEqual(carry_at(rates,7*DAY,7),.021)
        self.assertAlmostEqual(carry_at(rates,7*DAY+Q,7),1.01)
        self.assertIsNone(carry_at(rates[1:],7*DAY,7))
        self.assertIsNone(carry_at(rates,7*DAY,28))

    def test_future_bars_and_simultaneous_funding_do_not_change_decision(self):
        data = dataset(800)
        before = snapshot(data,671,'15m')
        for a in data['assets'].values():
            a['funding'][21][1] = -.99
            for b in a['bars'][672:]:
                b[1:6] = [10,220,1,200,1]
        self.assertEqual(before,snapshot(data,671,'15m'))

    def test_chronology_and_no_observation_crosses_split(self):
        data = dataset()
        tr,te = observations(data,data,'15m',120*Q)
        self.assertLess(tr[-1]['end'],120*Q)
        self.assertGreaterEqual(te[0]['signalAt'],120*Q)
        for r in tr+te:
            self.assertEqual(r['at']-r['signalAt'],Q)
            self.assertEqual(r['end']-r['at'],3*Q)
            for m in r['markets'].values():
                self.assertTrue(all(r['at']<at<=r['end'] for at,_ in m['charges']))
        for a,b in zip(tr+te,(tr+te)[1:]):
            self.assertLessEqual(a['end'],b['signalAt'])

    def test_learn_excludes_concurrent_exit(self):
        data = dataset()
        tr,te = observations(data,data,'15m',120*Q)
        for row in tr:
            for market in row['markets'].values():
                market['signals']['trend'] = 1
                market['exit'] = 101.
        old = calibrated(tr,te,1)[0][-1]
        self.assertGreater(old['weights']['trend'],0)
        for m in tr[-2]['markets'].values():
            m['exit']=1
        self.assertEqual(old['weights'],calibrated(tr,te,1)[0][-1]['weights'])
        tr[-2]['end'] += Q
        with self.assertRaises(ValueError):
            calibrated(tr,te,1)

    def test_filter_is_rebuilt_after_ablation_and_stale_returns_decay(self):
        past = [{k:dict(net=.01,directions=[1,-1,0,1]) for k in FEATURES} for _ in range(12)]
        weights, conflicts = learn(past)
        self.assertEqual(independent(weights,conflicts),['trend'])
        self.assertEqual(independent(weights,conflicts,'trend'),['breakout'])
        for r in past[-6:]:
            r['trend']['net'] = -.005
        self.assertEqual(learn(past)[0]['trend'],0)

    def test_patterns_use_prior_boundaries(self):
        bars = [[0,100,110,90,100]]*21
        for bar,name,direction in (([0,100,111,98,110.5],'上破延续',1),
                                   ([0,97,99,88,98],'假跌破收回',1),
                                   ([0,108,110,104,106],'阻力回落',-1),
                                   ([0,99,111,89,101],'双侧穿越',0)):
            side,pattern,_,invalid,target = price_plan(bars+[bar],2.)
            self.assertEqual((pattern,side),(name,direction))
            if direction:
                self.assertGreater((target-invalid)*direction,0)
        self.assertEqual(price_plan(bars[:-1]+[[0,110,114,109,113],[0,110,113,109,112]],2.)[1],'突破回踩')

    def test_state_filter_and_one_direction(self):
        row = example()
        row.update(weights={'trend':1.},conflicts={'trend':[]})
        for i,m in enumerate(row['markets'].values()):
            m['signals']['trend'] = m['trend'] = 1 if i<2 else -1
            m.update(crowd=0,extreme=True)
        self.assertEqual(choose(row,'adaptive')[0],{})
        self.assertEqual(len(choose(row,'plain')[0]),4)
        for m in row['markets'].values():
            m['extreme']=False
        for k,side in [('long',1),('short',-1)]:
            self.assertEqual(set(choose(row,k)[0].values()),{side})


class Portfolio(unittest.TestCase):
    def test_market_attribution_reconciles_and_preserves_zero_fill_markets(self):
        row = example()
        book = replay([row],'breakout',0,row['end'])
        markets = report.market_attribution(book['fills'])
        self.assertEqual(len(markets),4)
        self.assertTrue(any(m['trades']==0 for m in markets))
        for k in ('net','longNet','shortNet','price','funding','fees','slippage','trades'):
            self.assertAlmostEqual(sum(m[k] for m in markets),book['stats'][k])
        with self.assertRaisesRegex(ValueError,'market attribution mismatch'):
            report.market_attribution([dict(book['fills'][0],symbol='UNKNOWN',net=1.)])

    def test_minimums_are_counted_separately_from_empty_budgets_and_pair_mismatch(self):
        row = example()
        row['markets']['BTC']['minimum'] = 1000
        result = replay([row],'breakout',0,row['end'])['stats']
        self.assertEqual(result['minimumBlocked'],1)
        self.assertEqual(result['rejected']['未达最小下单量 · 单品种额度'],1)
        self.assertEqual(result['trades'],result['longTrades']+result['shortTrades'])
        orders,why = allocate(row,dict(BTC=1,XAU=-1),True,200,1,False)
        self.assertFalse(orders)
        self.assertEqual(why,['未达最小下单量 · 单品种额度'])
        row['markets']['BTC']['liquidity'] = 0
        self.assertEqual(allocate(row,dict(BTC=1),False,200,1,False)[1],['无可用成交量'])

    def test_side_net_gross_and_common_risk(self):
        row = example()
        choices = dict(BTC=1,XAU=-1,QQQ=1,SPY=-1)
        orders,reasons = allocate(row,choices,False,200,1,False)
        self.assertNotIn('SPY',orders)
        self.assertIn('美股共同风险',reasons)
        self.assertAlmostEqual(sum(o[1] for o in orders.values()),140)
        orders,_ = allocate(row,dict.fromkeys(ASSETS,1),False,200,1,False)
        self.assertAlmostEqual(sum(o[1] for o in orders.values()),70)
        self.assertTrue(all(o[2]<=1 for o in orders.values()))

    def test_pair_fails_together_without_using_later_volume_for_sizing(self):
        row = example()
        for s,x in zip(ASSETS,(-1,1,.3,.4)):
            row['markets'][s]['rate7'] = x
        sides = relative(row['markets'],'carry7')
        self.assertEqual(sides,{'BTC':1,'XAU':-1})
        orders,_ = allocate(row,sides,True,200,1,True)
        self.assertEqual(len(orders),2)
        row['markets']['BTC']['bars'][0][5] = 0
        self.assertEqual(orders,allocate(row,sides,True,200,1,True)[0])
        self.assertEqual(available(orders,row['markets'],True,[]),{})
        row['markets']['XAU']['minimum'] = 1e12
        self.assertFalse(allocate(row,sides,True,200,1,True)[0])

    def test_exit_missing_is_never_replaced_with_mark(self):
        row = example()
        row['markets']['BTC']['exitAvailable']=False
        with self.assertRaisesRegex(ValueError,'unpriced exit'):
            replay([row],'breakout',0,row['end'])

    def test_cash_flow_funding_and_exec_friction(self):
        row = example()
        m = row['markets']['BTC']
        m.update(exit=105,charges=[(row['end'],.002)])
        long,path = settle(row,'BTC',1,(50,50,.49),1)
        short,_ = settle(row,'BTC',-1,(50,50,.49),2)
        self.assertAlmostEqual(path[-1],2.5-.1-102.5*.0014)
        self.assertAlmostEqual(long['funding'],-short['funding'])
        self.assertAlmostEqual(short['net'],-2.5+.1-102.5*.0028)
        cash = replay([row],'cash',0,row['end'])['stats']
        self.assertEqual(cash['net'],0)
        self.assertLess(cash['capitalCosts']['5'],0)

    def test_same_side_and_drawdown_latch_survives_recovery(self):
        row = example()
        row['markets']['BTC']['bars'][0][3] = 1
        row['markets']['BTC']['exit'] = 102
        other = copy.deepcopy(row)
        other.update(at=row['at']+DAY,end=row['end']+DAY,signalAt=row['signalAt']+DAY)
        result = replay([row,other],'breakout',0,other['end'])
        s = result['stats']
        self.assertTrue(s['halted'])
        self.assertEqual(s['active'],1)
        self.assertAlmostEqual(s['net'],s['longNet']+s['shortNet'])
        self.assertAlmostEqual(s['sameSide'],s['benchmark'])
        self.assertAlmostEqual(s['net'],s['sameSide']+s['directionExcess'])
        self.assertIn('暂停新增风险',s['rejected'])

    def test_holm_counts_insufficient_and_skip_cash(self):
        rows = [dict(key=k,p=v) for k,v in [('cash',None),('a',.01),('b',.011),('c',None)]]
        report.correct(rows)
        self.assertEqual(rows[1]['holm'],.03)
        self.assertEqual(rows[2]['holm'],.03)
        self.assertIsNone(report.bootstrap([dict(trades=0,matched=(0,0))]*30,'4H')[0])

    def test_immutable_cache_and_replay_dedup(self):
        frames = {'15m':dataset()}
        with tempfile.TemporaryDirectory() as folder, patch.object(report,'load_frames',return_value=(frames,{})), \
                patch.object(report,'archive',return_value=dict(sources={},missing=[])), \
                patch.object(report,'study',return_value=({'mode':'offline'},{})) as study:
            root = Path(folder)
            (root/'round2').mkdir()
            (root/'round2'/'frames.json').write_bytes(b'{}')
            r = report.publish(root)
            self.assertEqual(r,report.publish(root))
            self.assertEqual(study.call_count,1)
            (root/'round2'/'runs'/r['id']/'ledger.json').write_bytes(b'bad')
            with self.assertRaisesRegex(ValueError,'archive mismatch'):
                report.publish(root)
            self.assertEqual(json.loads((root/'round-two.json').read_bytes()),r)


if __name__=='__main__':
    unittest.main()
