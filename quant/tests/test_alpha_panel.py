import unittest
import numpy as np
import pandas as pd
from alpha_panel import factors, labels, holm, observable


class TestPanel(unittest.TestCase):
    def test_labels_exclude_entry_settlement_include_exit(self):
        m = pd.DataFrame(dict(open=[90,95,100,101,102], paid=[0,0,7,7,8], volume=[1,1,1,1,1]))
        y, cost = labels(m,2)
        self.assertAlmostEqual(y[0],100)
        self.assertAlmostEqual(cost[0],2.02)
        self.assertTrue(observable(m,2)[0])
        m.loc[4,"volume"] = 0
        self.assertFalse(observable(m,2)[0])

    def test_future_changes_cannot_change_features(self):
        n = 1100
        r = np.random.default_rng(1213)
        m = pd.DataFrame(dict(close=np.exp(r.normal(size=n)*.01),volume=r.uniform(2,3,n),
                              buy=r.uniform(0,2,n),quote=r.uniform(4,8,n),
                              rate=r.normal(size=n),premium=r.normal(size=n)))
        orig = factors(m,m.copy())
        changed = m.copy()
        changed.loc[1000:] *= 4
        after = factors(changed,m)
        pd.testing.assert_frame_equal(orig[0][:1000],after[0][:1000])
        for i in (1,2):
            np.testing.assert_array_equal(orig[i][:1000],after[i][:1000])

    def test_holm_monotone(self):
        np.testing.assert_allclose(holm([.04,.01,.011,.9]),[.08,.04,.04,.9])
