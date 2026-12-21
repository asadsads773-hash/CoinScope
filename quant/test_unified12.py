import json
import sqlite3
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path
import unified12 as u


class UnifiedTests(unittest.TestCase):
    def setUp(self):
        self.t=100*u.STEP+120000
        self.q=dict(bid=100,ask=100.01,bids=10000,asks=10000,ts=self.t)
        self.d=dict(n=32,stress=.01,se=.002,side=1,zone=0,unit=.01,minimum=1,lot=1,atr=.01,context={'1H':1})
        self.events=[]

    def step(self, symbols=('BTC',), allow=True):
        return u.advance(self.events,{s:self.d.copy() for s in symbols},{s:self.q for s in symbols},
                         self.q['ts'],200,200,200,allow,{s:[] for s in symbols})

    def test_limits(self):
        self.assertTrue(u.limits(197,200,200,200)[0])
        self.assertTrue(u.limits(194,200,194,200)[0])
        self.assertTrue(u.limits(184,200,184,184)[0])
        self.assertEqual(u.limits(189,200,189,189),(False,.5))

    def test_combined(self):
        m=self.step(u.ASSETS)
        self.assertLessEqual(m['gross'],140)
        self.assertLessEqual(m['risk'],4)
        self.assertIn('QQQ',m['positions'])
        self.assertNotIn('SPY',m['positions'])
        self.step(u.ASSETS)
        self.assertEqual(len(self.events),3)

    def test_short_gap(self):
        self.d.update(side=-1,context={'1H':-1})
        self.step()
        self.q.update(ask=155,bid=154.99,ts=self.t+60000)
        m=self.step()
        self.assertLess(m['net'],-20)
        self.assertEqual(len(self.events),2)
        self.assertEqual(self.events[-1]['price'],155)

    def test_funding(self):
        self.step()
        self.q['ts']+=60000
        args=({'BTC':self.d},{'BTC':self.q},self.q['ts'],200,200,200,True,
              {'BTC':[dict(fundingTime=self.t+1,realizedRate=.001)]})
        u.advance(self.events,*args)
        m=u.advance(self.events,*args)
        self.assertEqual(len(self.events),2)
        self.assertAlmostEqual(m['funding'],-self.events[0]['qty']*100.01*.001)
        self.events[0]['cash']+=.01
        with self.assertRaises(ValueError):
            u.book(self.events)

    def test_guards(self):
        self.step(allow=False)
        for change in [dict(stress=0),dict(n=1),dict(minimum=99999),dict(zone=-1)]:
            before=self.d.copy()
            self.d.update(change)
            self.step()
            self.d=before
        self.assertFalse(self.events)

    def test_restart_restore_and_corruption(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(u,'public',return_value=[{'fundingTime':self.t-1}]), patch.object(u,'fetch_study',return_value=(self.d,{})),patch.object(u,'quote',return_value=self.q),patch.object(u,'now',side_effect=lambda:self.q['ts']):
            path=Path(folder)/'db'
            db=u.connect(path)
            u.run(db,True)
            db.close()
            db=u.connect(path)
            self.q['ts']+=60000
            u.run(db,True)
            self.assertEqual(u.audit(db),3)
            copy=sqlite3.connect(':memory:')
            db.backup(copy)
            self.assertEqual(u.audit(copy),3)
            copy.execute("UPDATE ticks SET nav=250")
            with self.assertRaises(ValueError):
                u.audit(copy)
            db.close()
            copy.close()

    def test_late_and_stale(self):
        db=u.connect(':memory:')
        with patch.object(u,'fetch_study',return_value=(self.d,{})),patch.object(u,'quote',return_value=self.q),patch.object(u,'now',return_value=self.t+1000000):
            self.assertIn('error',u.run(db,True))
            self.assertEqual(db.execute('select count(*) from decisions').fetchone()[0],0)
            self.q['ts']+=1000000
            with patch.object(u,'now',return_value=self.q['ts']+1):
                m=u.run(db,True)
            self.assertEqual(m['gross'],0)
        db.close()

