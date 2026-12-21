import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from plan_shadow import STEP, decision, track, settle
from research_monitor10 import write


class PlanTest(unittest.TestCase):
    def setUp(self):
        self.t = 10*STEP
        self.s = dict(end=self.t, source='test', late=False, zones=dict(support=98,resistance=102),
                      zoneSide=1, close=100, atr=2)
        self.bars = {i*STEP:(100,101,99) for i in range(11,15)}
        self.rates = {12*STEP:.001,14*STEP:.002}

    def test_confirmation(self):
        self.assertEqual(decision(self.s,self.t)['side'],1)
        self.assertEqual(decision(self.s,self.t+900001)['state'],'MISSED')
        for kwargs in [dict(close=102),dict(close=98),dict(zones={'support':98}),dict(zoneSide=0)]:
            self.assertEqual(decision(dict(self.s,**kwargs),self.t)['side'],0)

    def test_cost_funding_and_adverse_first(self):
        for side in (1,-1):
            plan=decision(dict(self.s,zoneSide=side),self.t)
            r=settle(plan,self.bars,self.rates)
            self.assertEqual(r['state'],'TIME')
            self.assertAlmostEqual(r['net'],-.0014-side*.0015)
            bars=self.bars.copy()
            bars[11*STEP]=(100,104,96)
            r=settle(plan,bars,self.rates)
            self.assertEqual(r['state'],'STOP')
            self.assertLess(r['net'],0)
            bars[11*STEP]=(100,103,99) if side==1 else (100,101,97)
            self.assertEqual(settle(plan,bars,self.rates)['state'],'TARGET')
            bars[11*STEP]=(106,107,105)
            self.assertEqual(settle(plan,bars,self.rates)['state'],'SKIPPED')
            bars[11*STEP]=self.bars[11*STEP]
            gap=100-side*10
            bars[12*STEP]=(gap,gap+1,gap-1)
            self.assertEqual(settle(plan,bars,self.rates)['close'],gap)

    def test_freeze_restart_overlap_and_missing_funding(self):
        with TemporaryDirectory() as tmp:
            data=dict(cutoff=16*STEP,bars=[[t,*v,100,1,0,0,'1'] for t,v in self.bars.items()],funding=[])
            def run(signal,t):
                return track(Path(tmp),'BTC',signal,data,t,write)
            self.assertEqual(run(self.s,self.t)['pending'],1)
            self.assertEqual(run(dict(self.s,zoneSide=-1),self.t)['current']['side'],1)
            self.assertEqual(run(dict(self.s,end=11*STEP),11*STEP)['current']['state'],'OVERLAP')
            self.assertEqual(run(None,16*STEP)['gaps'],1)
            data['funding']=[dict(fundingTime=t,realizedRate=r) for t,r in self.rates.items()]
            result=run(None,16*STEP)
            self.assertEqual(result['trades'],1)
            data['bars']=[]
            self.assertEqual(run(None,16*STEP),result)
