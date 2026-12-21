import json
import runpy
import sys
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

import evidence12
import unified12 as u
from reconcile12 import reconcile


class RetiredAccountTests(unittest.TestCase):
    def test_worker_cannot_start_even_with_legacy_configuration(self):
        with patch.dict('os.environ', {'V12_MODE': 'shadow'}), patch('sqlite3.connect') as connect:
            with self.assertRaisesRegex(SystemExit, 'retired'):
                runpy.run_path(u.__file__, run_name='__main__')
            connect.assert_not_called()

    def test_prepare_cannot_modify_old_ledger(self):
        script = Path(__file__).resolve().parents[1] / 'scripts' / 'upgrade-v12.py'
        with patch('sys.argv', [str(script), 'prepare']), patch('sys.path', sys.path.copy()), patch('sqlite3.connect') as connect:
            with self.assertRaisesRegex(SystemExit, 'retired'):
                runpy.run_path(str(script), run_name='__main__')
            connect.assert_not_called()


class Runtime(unittest.TestCase):
    def setUp(self):
        folder=tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path=Path(folder.name)/'shadow.sqlite'
        self.db=u.connect(self.path)
        self.addCleanup(self.db.close)
        self.t=101*u.STEP+60000
        self.quote=dict(bid=100, ask=100.01, bids=10000, asks=10000)
        self.study=dict(n=32,stress=.01,se=.002,side=1,zone=0,unit=.01,minimum=1,lot=1,atr=.01,context={'1H':1})
        for key,val in dict(ROOT=self.path.parent,now=lambda:self.t,quote=lambda s:dict(self.quote,ts=self.t),
                            fetch_study=lambda s,e:(self.study.copy(),{}),rates=lambda s,p:[]).items():
            context=patch.object(u,key,val)
            context.start()
            self.addCleanup(context.stop)

    def test_recheck_per_entry(self):
        e=[]
        m=u.advance(e,{s:self.study.copy() for s in u.ASSETS},
                    {s:u.quote(s) for s in u.ASSETS},self.t,203,202.95,203,True,{})
        self.assertLess(m['nav'],199.95)
        self.assertEqual(len(e),1)

    def test_outage_can_still_exit_other_market(self):
        u.run(self.db,True)
        self.t+=60000
        self.quote.update(bid=80,ask=80.01)
        def quote(s):
            if s=='BTC':
                raise OSError()
            return dict(self.quote,ts=self.t)
        with patch.object(u,'quote',quote):
            d=u.run(self.db,True)
        self.assertNotIn('nav',d)
        self.assertEqual(set(u.book(u.replay(self.db))[0]),{'BTC'})
        self.t+=60000
        d=u.run(self.db,True)
        self.assertEqual(d['trades'],3)
        self.assertEqual(d['gross'],0)
        self.assertEqual(reconcile(self.db)['partials'],1)

    def test_short_depth_no_fake_exit(self):
        u.run(self.db,True)
        self.t+=60000
        self.quote.update(bid=80,ask=80.01,bids=.001)
        self.assertIn('error',u.run(self.db,True))
        self.assertEqual(len(u.replay(self.db)),3)
        self.assertEqual(reconcile(self.db)['partials'],1)

    def test_cutoff_flat_and_identity(self):
        self.assertEqual(u.trend([[0]*5,[0]*5],1),0)
        self.t=u.STOP*1000-2*u.STEP
        self.assertEqual(u.run(self.db,True)['gross'],0)
        self.t+=2*u.STEP
        with self.assertRaises(ValueError):
            u.run(self.db,True)
        self.db.execute('DELETE FROM freeze')
        self.db.commit()
        with self.assertRaises(ValueError):
            u.connect(self.path)

    def test_daily_backups(self):
        for i in range(5):
            u.run(self.db,True)
            u.snapshot(self.db,self.path,self.t//u.DAY)
            self.t+=u.DAY
        folder=self.path.parent/'backup'
        self.assertEqual(len(list(folder.glob('*daily*.sqlite'))),2)
        for path in folder.glob('*.sqlite'):
            db=sqlite3.connect(path)
            self.assertGreater(reconcile(db)['ticks'],0)
            db.close()

    def test_development_embargo(self):
        bars=[[i*u.STEP,100+i,102+i,99+i,100+i,3] for i in range(150)]
        a=evidence12.screen(bars,u.FEE)
        self.assertGreater(a['trend']['stress'],0)
        self.assertEqual(a['trend']['n'],45)
        self.assertEqual(a['trend']['positive'],4)
        self.assertIsNone(a['volume']['stress'])
        bars[100][1]=1
        self.assertEqual(evidence12.screen(bars,u.FEE)['trend']['train'],a['trend']['train'])

    def test_decision_and_study_hashes(self):
        u.run(self.db,True)
        self.assertEqual(reconcile(self.db)['decisions'],1)
        row=json.loads(self.db.execute('SELECT data FROM decisions').fetchone()[0])
        row['BTC']['reason']='altered'
        self.db.execute('UPDATE decisions SET data=?',(u.encode(row),))
        with self.assertRaises(ValueError):
            reconcile(self.db)

