"""Synthetic accounting fixtures, never market observations."""
import json
import unittest

from round1_stats12 import YEAR_MS, rank_key, summarize


HOUR = 3_600_000


def period(price=0.0, **changes):
    row = dict(price=price, fees=0., slippage=0., funding=0., gross=100., signed=100.,
               marketReturn=0., benchmark=0., trades=1, heldMs=12 * HOUR, path=[price])
    return dict(row, **changes)


def report(rows, span=None, reference=0.):
    return summarize(rows, 200., 0, span or len(rows) * 16 * HOUR, reference)


class RoundOneStatsTests(unittest.TestCase):
    def test_long_short_decomposition_and_net_of_cost_benchmark(self):
        rows = [period(12, fees=1., slippage=.5, funding=-.5, marketReturn=.1,
                       benchmark=8., path=[-5, 14, 10]),
                period(-2, fees=.5, slippage=.5, funding=1., gross=50., signed=-50.,
                       marketReturn=.05, benchmark=1., path=[2, -9, -2])]
        stats = report(rows, reference=20.)
        for name, value in dict(price=10., market=3., timing=4.5, alpha=2.5,
                                fees=1.5, slippage=1., funding=.5, net=8., rate=.04,
                                trades=2, benchmark=9., excess=-1., dd=13/214, tail=.01,
                                usage=.28125, stability=.03, efficiency=.04/.28125).items():
            with self.subTest(name=name):
                self.assertAlmostEqual(stats[name], value)
        self.assertIsNone(stats["annual"])
        training = report(rows)
        self.assertEqual(training["market"], 0)
        self.assertAlmostEqual(training["timing"], 7.5)
        self.assertEqual(training["alpha"], stats["alpha"])
        self.assertEqual(training["excess"], stats["excess"])
        json.dumps(stats, allow_nan=False)

    def test_idle_cash_still_has_opportunity_cost(self):
        cash = period(trades=0, gross=0, signed=0, heldMs=0, marketReturn=-.02)
        stats = report([cash], YEAR_MS, reference=100)
        self.assertEqual(stats["capitalCosts"], {"0": 0., "3": -6., "5": -10., "8": -16.})
        self.assertEqual(stats["market"], -2.)
        self.assertEqual(stats["timing"], 2.)
        for key in ("usage", "net", "dd", "trades", "tail", "efficiency", "annual", "alpha"):
            self.assertEqual(stats[key], 0.)
        self.assertAlmostEqual(report([cash], YEAR_MS // 2)["capitalCosts"]["5"], -5.)

    def test_annual_return_has_observation_and_solvency_guards(self):
        self.assertIsNone(report([period(42.)], YEAR_MS - 1)["annual"])
        self.assertAlmostEqual(report([period(42.)], YEAR_MS)["annual"], .21)
        self.assertAlmostEqual(report([period(42.)], 2 * YEAR_MS)["annual"], .1)
        breach = report([period(42., path=[-220., 42.])], YEAR_MS)
        self.assertAlmostEqual(breach["dd"], 1.1)
        self.assertIsNone(breach["annual"])

    def test_tail_counts_costs_and_all_periods(self):
        rows = [period(-3., fees=1., path=[-4.]), period(-2.)] + [period(1.)] * 19
        self.assertAlmostEqual(report(rows)["tail"], 3./200)
        self.assertEqual(report(rows[2:])["tail"], 0.)

    def test_rank_orders_only_the_training_account(self):
        flat = report([period(gross=0, signed=0, trades=0, heldMs=0)])
        loss = report([period(-1.)])
        safe = report([period(1.), period(1.)])
        rough = report([period(-2.), period(12.)])
        ruined = report([period(20., path=[-200., 20.])])
        self.assertEqual(sorted([flat, ruined, rough, safe, loss], key=rank_key),
                         [safe, rough, flat, loss, ruined])
        self.assertLess(rank_key(report([period(1.), period(2.)])), rank_key(safe))
        self.assertLess(rank_key(safe), rank_key(report([period(1., path=[-8., 1.]), period(1.)])))
        self.assertLess(rank_key(safe), rank_key(report([period(0.), period(2.)])))
        self.assertLess(rank_key(report([period(2., heldMs=HOUR), period()])),
                        rank_key(report([period(2.), period()])))

    def test_invalid_marks_cash_and_exposures_are_rejected(self):
        for changes in ({"gross": -1}, {"signed": -101}, {"fees": -1},
                        {"slippage": -1}, {"heldMs": -1}, {"heldMs": 17 * HOUR},
                        {"trades": 1.5}, {"trades": -1}, {"trades": True},
                        {"marketReturn": float("nan")}, {"funding": float("inf")},
                        {"path": []}, {"path": [float("nan"), 0.]}, {"path": [1.]},
                        {"fees": .2, "path": [0.]}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                report([period(**changes)])
        with self.assertRaises(ValueError):
            report([], YEAR_MS)
        for args in ((0., 0, YEAR_MS, 0.), (200., 0, 0, 0.), (200., 0, YEAR_MS, float("inf"))):
            with self.assertRaises(ValueError):
                summarize([period()], *args)
