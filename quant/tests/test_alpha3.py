import unittest
import numpy as np
import pandas as pd
from alpha3_carry import simulate, decisions
from alpha3_registry import stage,GATES
from alpha3_crowd import ridge,bootstrap
from alpha3_observe import select


class ThirdRound(unittest.TestCase):
    def setUp(self):
        self.h = pd.DataFrame(dict(cash=100.,perp=100.,mark=100.,forecast=.01,basis=.01,
                                   flow=0.),index=pd.date_range("2025",periods=673,freq="h"))

    def test_settlement_and_cost(self):
        self.h.iloc[[0,-1],self.h.columns.get_loc("flow")] = 1.
        ledger,r = simulate(self.h,"hold")
        self.assertAlmostEqual(r["funding"],1.)
        self.assertAlmostEqual(r["net"],.44)
        self.assertAlmostEqual(r["capital"],250.)
        self.assertEqual(ledger.position.iloc[-1],0)

    def test_risk(self):
        self.h.iloc[10,self.h.columns.get_loc("mark")] = 300
        _,r = simulate(self.h,"hold")
        self.assertEqual(r["failHours"],1)
        self.assertEqual(simulate(self.h,"flat")[1]["net"],0)

    def test_prefix(self):
        x = decisions(self.h,"basis")
        self.h.loc[self.h.index[100]:,"basis"] = -.1
        np.testing.assert_array_equal(x[:100],decisions(self.h,"basis")[:100])

    def test_no_future_fit(self):
        a = pd.DataFrame(dict(x=np.arange(10.),y=np.arange(10.)))
        b = a.copy()
        b.y *= -100
        np.testing.assert_allclose(ridge(a,b,["x"])[1],ridge(a,a,["x"])[1])
        self.assertEqual(bootstrap(np.ones(10))[:2],(1.,1.))

    def test_stale(self):
        with self.assertRaises(ValueError):
            select({"usOut":0},1000)

    def test_no_automatic_approval(self):
        gates = dict.fromkeys(GATES,True)
        self.assertEqual(stage(gates),"manual_review")
        self.assertEqual(stage({**gates,"unseen":False}),"independent")
        self.assertEqual(stage({**gates,"invalidated":True}),"review")
