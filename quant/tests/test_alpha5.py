import unittest
import numpy as np
import pandas as pd
from alpha5_compare import signals,replay
from alpha5_paper import fill
from alpha5_allocation import allocation


class PaperResearch(unittest.TestCase):
    def test_history_is_causal(self):
        ix=pd.date_range("2017-09-01","2019-05-31")
        c=pd.DataFrame({"BTCUSDT":np.arange(len(ix))+100,"ETHUSDT":np.arange(len(ix))+10},index=ix,dtype=float)
        a=signals(c,"spot","risk3")
        c.loc["2019-02-01":]*=.1
        b=signals(c,"spot","risk3")
        self.assertEqual(min(a),pd.Timestamp("2019-01-02"))
        np.testing.assert_equal(a[pd.Timestamp("2019-02-02")],b[pd.Timestamp("2019-02-02")])

    def test_costs_both_sides(self):
        d=pd.DataFrame({"A":[10.,10.]},index=pd.date_range("2023-01-01",periods=2))
        s,_=replay(d,d,{d.index[0]:np.array([.5])},10)
        self.assertAlmostEqual(s["fees"],10)
        self.assertAlmostEqual(s["profit"],-10)

    def test_caps(self):
        d={"BTCUSDT":list(range(1000,1081)),"ETHUSDT":list(range(2000,2081))}
        for key in ("volOnly","volBTC","risk3","risk3band","equal"):
            w=allocation(key,d,d)
            self.assertLessEqual(sum(w.values()),.98)
            self.assertGreaterEqual(min(w.values()),0)

    def test_orderbook(self):
        book={"bids":[["99999","1"]],"asks":[["100000",".01"],["100100",".01"]]}
        a=fill("BTCUSDT",.02,book)
        self.assertAlmostEqual(a["price"],100050*1.0004)
        self.assertEqual(fill("BTCUSDT",.021,book)["status"],"UNFILLED_DEPTH")
        self.assertEqual(fill("BTCUSDT",.00001,book)["status"],"UNFILLED_MINIMUM")
        self.assertLess(fill("BTCUSDT",-.02,book)["price"],99999)

