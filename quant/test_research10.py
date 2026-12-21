"""Offline invariants only. Fixture prices do not enter research reports."""
import json
import tempfile
import unittest
from unittest.mock import patch
from research_monitor10 import tick
from pathlib import Path
from research_factors10 import DAY, STEP, SYMBOLS, events, run
from research_monitor10 import attribute, shadow, write


def fixture(days=96):
    return dict(cutoff=days*DAY,
                bars=[[i*STEP,100,101,99,100,1,0,0,'1'] for i in range(days*6)],
                funding=[dict(fundingTime=i*STEP,realizedRate=0) for i in range(0,days*6,2)])


class TestResearch(unittest.TestCase):
    def test_archive_cannot_resume_when_file_missing(self):
        with tempfile.TemporaryDirectory() as root, patch.dict('os.environ',V12_ARCHIVE='1'):
            state=Path(root)
            day=state/'daily'/'1'
            day.mkdir(parents=True)
            (day/'done').touch()
            write(state/'reports'/'1.json',{'coverage':{'BTC':{'end':STEP}}})
            with self.assertRaisesRegex(ValueError,'frozen V12'):
                tick(state,state,STEP)
            rows={s:{'pending':1} for s in SYMBOLS}
            write(state/'archive-v12.json',{'paper':rows,'plans':rows,'at':1000})
            d=tick(state,state,STEP)
            self.assertEqual(d['archivedAt'],1000)
            self.assertEqual(d['paper'],rows)
            self.assertFalse((state/'zones4h-v1').exists())

    def test_attribution_compounds_each_leg_on_previous_capital(self):
        rows=[(.1, .005, 1),(-.02, -.003, .8)]
        expected=(1+.1+.005-.0014)*(1-.02-.003-.00112)-1
        a=attribute(rows,{'net':expected},14)
        self.assertAlmostEqual(a['price']+a['carry']-a['cost'],expected)
        with self.assertRaises(ValueError):
            attribute(rows,{'net':expected+.01},14)

    def test_shadow_delayed_settlement_no_overlap_or_rewrite(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder)
            data=fixture()
            for i in (36,37,40):
                path=root/'signals'/'BTC'/f'{i*STEP}.json'
                item=dict(zoneSide=1,late=i==40,end=i*STEP,source='test')
                write(path,item,True)
                with self.assertRaises(FileExistsError):
                    write(path,item,True)
            data['bars'][40][1]=105
            data['funding'][19]['realizedRate']=.001
            self.assertEqual(shadow(root,'BTC',dict(data,cutoff=39*STEP))['pending'],1)
            self.assertEqual(shadow(root,'BTC',dict(data,funding=[]))['gaps'],1)
            pnl=shadow(root,'BTC',data)
            self.assertEqual(pnl['trades'],1)
            self.assertAlmostEqual(pnl['net'],.025-.0005-.0007*2.05)
            data['bars'][40][1]=120
            self.assertEqual(shadow(root,'BTC',data),pnl)

    def test_cash(self):
        with tempfile.TemporaryDirectory() as folder:
            for s in SYMBOLS:
                data=dict(fixture(),instId=s+'-USDT-SWAP')
                Path(folder,s+'.json').write_text(json.dumps(data))
            result=run(Path(folder))
            self.assertTrue(all(r['winner'] is None for r in result['folds']))
            self.assertEqual(result['normal']['net'],0)
            self.assertFalse(result['approved'])

    def test_execution(self):
        data=fixture()
        data['bars'][35][4]=101
        data['bars'][36][1]=99
        data['bars'][42][1]=101
        data['funding'][18]['realizedRate']=.5
        data['funding'][19]['realizedRate']=.001
        pnl,turnover=events(data)[6*DAY][0]
        self.assertAlmostEqual(pnl,.0045)
        self.assertAlmostEqual(turnover,1.005)
        data['bars'][43][1]=99
        self.assertEqual(events(data)[6*DAY][0],(pnl,turnover))

    def test_missing(self):
        data=fixture()
        data['funding'].pop(22)
        with self.assertRaises((ValueError,KeyError)):
            events(data)
        data=fixture()
        data['bars'][-1][8]='0'
        with self.assertRaises(ValueError):
            events(data)
