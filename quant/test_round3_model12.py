"""Deterministic golden scenarios for V12 round-three research."""
import copy
import json
import math
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import round3_12 as runner
import round3_model12 as model
import round3_ops12 as ops


def request(instance, symbol, side, notional, risk, **extra):
    cost_rate = float(extra.pop('roundTripCostRate', model.COST_POLICY['roundTripDirectRate']))
    stop_rate = extra.pop(
        'stopRate',
        (risk / notional - cost_rate) if notional > 0 else 0.0,
    )
    result = {
        'instance': instance,
        'signalId': extra.pop('signalId', instance),
        'symbol': symbol,
        'side': side,
        'notionalUsdt': notional,
        'plannedRiskUsdt': risk,
        'stopRate': stop_rate,
        'roundTripCostRate': cost_rate,
        'leverage': 1.0,
        'triggered': True,
        'costGatePass': True,
    }
    result.update(extra)
    return result


def bar_series(step, count, start=0, slope=0.001):
    rows = []
    for i in range(count):
        close = 100.0 * (1.0 + slope) ** i
        rows.append([
            start + i * step,
            close * 0.999,
            close * 1.002,
            close * 0.998,
            close,
            1_000_000.0 + i,
            1_000_000.0 + i,
            100_000_000.0 + i * 1000.0,
            '1',
        ])
    return rows


def role_frames(signal_at=70 * model.DAY):
    frames = {}
    counts = {
        '15m': (80, 10),
        '1H': (40, 10),
        '4H': (40, 10),
        '1D': (32, 10),
        '1W': (8, 4),
    }
    for period, (closed_count, future_count) in counts.items():
        step = model.STEPS[period]
        start = signal_at - closed_count * step
        count = closed_count + future_count
        frames[period] = {
            'start': start,
            'end': start + count * step,
            'assets': {
                symbol: {
                    'bars': bar_series(step, count, start=start, slope=0.001 * (index + 1)),
                    'unit': 1.0,
                    'lot': 0.01,
                    'minimum': 0.01,
                    'funding': [],
                }
                for index, symbol in enumerate(model.ASSETS)
            },
        }
    return frames


class CostGateTest(unittest.TestCase):
    def test_components_and_capital_cost(self):
        result = model.evaluate_cost_gate(
            100.0, 12.0, funding_cost_bps=2.0, uncertainty_bps=10.0,
            tail_reserve_bps=20.0, notional_usdt=50.0,
        )
        expected_opportunity = 0.05 * 12.0 / (365.0 * 24.0) * 10000.0
        self.assertEqual(result['pass'], True)
        self.assertAlmostEqual(result['componentsBps']['commission'], -10.0)
        self.assertAlmostEqual(result['componentsBps']['spread'], -8.0)
        self.assertAlmostEqual(result['componentsBps']['slippage'], -10.0)
        self.assertAlmostEqual(result['componentsBps']['failure'], -0.1)
        self.assertAlmostEqual(result['componentsBps']['funding'], -2.0)
        self.assertAlmostEqual(result['componentsBps']['capitalOpportunity'], -expected_opportunity)
        expected = 100.0 - 10.0 - 8.0 - 10.0 - 2.0 - 0.1 - expected_opportunity
        self.assertAlmostEqual(result['expectedNetBps'], expected)
        self.assertAlmostEqual(result['riskAdjustedNetBps'], expected - 30.0)
        self.assertAlmostEqual(result['expectedNetUsdt'], expected * 50.0 / 10000.0)

    def test_boundary_and_funding_credit(self):
        failed = model.evaluate_cost_gate(28.0, 12.0, notional_usdt=50.0)
        self.assertFalse(failed['pass'])
        self.assertIn('expected_net_not_positive', failed['reasons'])
        credited = model.evaluate_cost_gate(10.0, 12.0, funding_cost_bps=-20.0)
        self.assertTrue(credited['pass'])
        self.assertGreater(credited['expectedNetBps'], 0.0)

    def test_uncertainty_and_tail_block_positive_expected_net(self):
        result = model.evaluate_cost_gate(
            60.0, 12.0, uncertainty_bps=20.0, tail_reserve_bps=20.0,
        )
        self.assertGreater(result['expectedNetBps'], 0.0)
        self.assertLess(result['riskAdjustedNetBps'], 0.0)
        self.assertFalse(result['pass'])
        self.assertEqual(result['reasons'], ['risk_adjusted_net_not_positive'])

    def test_failure_and_holding_time(self):
        short_hold = model.evaluate_cost_gate(
            50.0, 4.0, failure_probability=0.1, failure_loss_bps=50.0,
        )
        long_hold = model.evaluate_cost_gate(
            50.0, 48.0, failure_probability=0.1, failure_loss_bps=50.0,
        )
        self.assertAlmostEqual(short_hold['componentsBps']['failure'], -5.0)
        self.assertGreater(
            abs(long_hold['componentsBps']['capitalOpportunity']),
            abs(short_hold['componentsBps']['capitalOpportunity']),
        )
        self.assertAlmostEqual(
            long_hold['componentsBps']['capitalOpportunity'],
            short_hold['componentsBps']['capitalOpportunity'] * 12.0,
        )

    def test_all_four_capital_opportunity_scenarios_are_computed(self):
        scenarios = model.evaluate_cost_gate_scenarios(
            40.0, 24.0, uncertainty_bps=0.0, tail_reserve_bps=0.0,
            notional_usdt=50.0,
        )
        self.assertEqual(list(scenarios), ['0%', '3%', '5%', '8%'])
        opportunity_costs = [
            -scenarios[key]['componentsBps']['capitalOpportunity']
            for key in ('0%', '3%', '5%', '8%')
        ]
        self.assertEqual(opportunity_costs[0], 0.0)
        self.assertLess(opportunity_costs[0], opportunity_costs[1])
        self.assertLess(opportunity_costs[1], opportunity_costs[2])
        self.assertLess(opportunity_costs[2], opportunity_costs[3])
        self.assertAlmostEqual(opportunity_costs[2], opportunity_costs[1] * 5.0 / 3.0)
        for key, rate in zip(('0%', '3%', '5%', '8%'), model.COST_SCENARIO_RATES):
            self.assertEqual(
                scenarios[key]['policy']['capitalOpportunityAnnual'],
                rate,
            )
            expected = 40.0 - 28.1 - rate * 24.0 / (365.0 * 24.0) * 10000.0
            self.assertAlmostEqual(scenarios[key]['expectedNetBps'], expected)


class ContractSizingTest(unittest.TestCase):
    def test_lot_rounding_and_cost_aware_risk(self):
        sized = model.size_contract(
            600.0, 0.02, 1.0, 1.0, 0.01, 0.01,
            capital=200.0, gross_cap=140.0,
        )
        self.assertAlmostEqual(sized['requestedNotionalUsdt'], 1.0 / 0.0228)
        self.assertAlmostEqual(sized['contracts'], 0.07)
        self.assertAlmostEqual(sized['notionalUsdt'], 42.0)
        self.assertAlmostEqual(sized['plannedRiskUsdt'], 42.0 * 0.0228)
        self.assertLessEqual(sized['plannedRiskUsdt'], 1.0 + 1e-12)
        self.assertTrue(sized['feasible'])

    def test_minimum_order_fails_closed_instead_of_upsizing_risk(self):
        sized = model.size_contract(
            1000.0, 0.01, 0.1, 1.0, 1.0, 1.0,
            capital=200.0, gross_cap=140.0,
        )
        self.assertEqual(sized['contracts'], 0.0)
        self.assertFalse(sized['feasible'])
        self.assertEqual(sized['reason'], 'below_minimum_order')
        self.assertGreater(sized['minimumRiskUsdt'], 0.1)

    def test_gross_cap_limits_instrument_notional(self):
        sized = model.size_contract(
            100.0, 0.01, 50.0, 0.01, 1.0, 1.0,
            capital=200.0, gross_cap=35.0,
        )
        self.assertLessEqual(sized['notionalUsdt'], 35.0)
        self.assertTrue(sized['feasible'])


class PortfolioAllocatorTest(unittest.TestCase):
    def test_same_product_opposite_sides_share_product_risk(self):
        result = model.allocate_portfolio([
            request('btc-long', 'BTC', 1, 40.0, 1.0),
            request('btc-short', 'BTC', -1, 40.0, 1.0),
        ])
        self.assertEqual(result['status'], 'ok')
        self.assertEqual(len(result['decisions']), 2)
        self.assertEqual([item['decision'] for item in result['decisions']], ['approved', 'approved'])
        self.assertEqual(result['sameProductOppositeSides'], ['BTC'])
        self.assertAlmostEqual(result['used']['grossUsdt'], 80.0)
        self.assertAlmostEqual(result['used']['longUsdt'], 40.0)
        self.assertAlmostEqual(result['used']['shortUsdt'], 40.0)
        self.assertAlmostEqual(result['used']['signedNetUsdt'], 0.0)
        self.assertAlmostEqual(result['used']['productRiskUsdt']['BTC'], 2.0)

    def test_leverage_mismatch_blocks_all_new_risk(self):
        mismatch = model.allocate_portfolio([
            request('btc-a', 'BTC', 1, 20.0, 0.5, leverage=1.0),
            request('btc-b', 'BTC', -1, 20.0, 0.5, leverage=2.0),
        ])
        self.assertEqual(mismatch['status'], 'rejected')
        self.assertFalse(mismatch['leverageCheck']['consistent'])
        self.assertEqual(mismatch['decisions'], [])
        self.assertTrue(all('leverage_inconsistent' in item['reasons'] for item in mismatch['rejected']))
        configured = model.allocate_portfolio(
            [
                request('btc-a', 'BTC', 1, 20.0, 0.5, leverage=1.0),
                request('btc-b', 'BTC', -1, 20.0, 0.5, leverage=1.0),
            ],
            leverage_by_product={'BTC': 0.5},
        )
        self.assertEqual(configured['status'], 'rejected')
        existing = model.allocate_portfolio(
            [request('new', 'BTC', 1, 20.0, 0.5, leverage=2.0)],
            existing=[request('old', 'BTC', -1, 20.0, 0.5, leverage=1.0)],
        )
        self.assertEqual(existing['status'], 'rejected')

    def test_net_budget_reduces_or_rejects_with_quantization(self):
        first = request('qqq-long', 'QQQ', 1, 60.0, 1.0)
        second = request('btc-long', 'BTC', 1, 20.0, 0.5)
        rejected = model.allocate_portfolio([first, second])
        self.assertEqual(len(rejected['decisions']), 1)
        self.assertIn('budget_limit', rejected['rejected'][0]['reasons'])
        self.assertIn('net', rejected['rejected'][0]['binding'])
        reducible = request(
            'btc-long', 'BTC', 1, 20.0, 0.5,
            contracts=20.0, lot=1.0, minimum=1.0, allowScale=True,
        )
        reduced = model.allocate_portfolio([first, reducible])
        self.assertEqual(len(reduced['decisions']), 2)
        decision = reduced['decisions'][1]
        self.assertEqual(decision['decision'], 'reduced')
        self.assertEqual(decision['contracts'], 10.0)
        self.assertAlmostEqual(decision['notionalUsdt'], 10.0)
        self.assertAlmostEqual(decision['plannedRiskUsdt'], 0.25)
        self.assertLessEqual(reduced['used']['netUsdt'], 70.0 + 1e-12)
        too_small = request(
            'btc-small', 'BTC', 1, 20.0, 0.5,
            contracts=1.0, lot=1.0, minimum=1.0, allowScale=True,
        )
        failed_small = model.allocate_portfolio([first, too_small])
        self.assertIn('below_minimum_after_reduction', failed_small['rejected'][0]['reasons'])

    def test_product_and_correlated_group_risk_budgets(self):
        same_product = model.allocate_portfolio([
            request('btc-1', 'BTC', 1, 30.0, 1.2),
            request('btc-2', 'BTC', 1, 30.0, 1.2),
        ])
        self.assertEqual(len(same_product['decisions']), 1)
        self.assertIn('productRisk', same_product['rejected'][0]['binding'])
        correlated = model.allocate_portfolio([
            request('qqq', 'QQQ', 1, 40.0, 1.5),
            request('spy', 'SPY', -1, 40.0, 1.0),
        ])
        self.assertEqual(len(correlated['decisions']), 1)
        self.assertIn('correlatedRisk|QQQ|SPY', correlated['rejected'][0]['binding'])

    def test_long_short_and_cash_buffer_budgets(self):
        long_only = model.allocate_portfolio([
            request('btc-short', 'BTC', -1, 20.0, 0.5),
            request('qqq', 'QQQ', 1, 60.0, 1.0),
            request('xau', 'XAU', 1, 40.0, 1.0),
        ])
        self.assertEqual(len(long_only['decisions']), 2)
        self.assertIn('long', long_only['rejected'][0]['binding'])
        balanced = model.allocate_portfolio([
            request('btc', 'BTC', 1, 70.0, 1.0),
            request('xau', 'XAU', -1, 70.0, 1.0),
            request('qqq', 'QQQ', 1, 1.0, 0.1),
        ])
        self.assertEqual(len(balanced['decisions']), 2)
        self.assertIn('cashBuffer', balanced['rejected'][0]['binding'])
        self.assertGreaterEqual(balanced['remaining']['cashBufferUsdt'], 60.0 - 1e-12)

    def test_total_risk_budget(self):
        result = model.allocate_portfolio([
            request('btc-a', 'BTC', 1, 10.0, 0.8),
            request('btc-b', 'BTC', 1, 10.0, 0.8),
            request('xau', 'XAU', 1, 10.0, 1.0),
            request('qqq', 'QQQ', 1, 10.0, 1.0),
            request('spy', 'SPY', 1, 10.0, 1.0),
        ])
        self.assertEqual(len(result['decisions']), 4)
        self.assertIn('totalRisk', result['rejected'][0]['binding'])

    def test_duplicate_signal_rejected_even_if_first_was_not_eligible(self):
        result = model.allocate_portfolio([
            request('a', 'BTC', 1, 20.0, 0.5, signalId='same', costGatePass=False),
            request('b', 'BTC', -1, 20.0, 0.5, signalId='same', costGatePass=True),
        ])
        self.assertEqual(result['decisions'], [])
        self.assertIn('cost_gate_failed', result['rejected'][0]['reasons'])
        self.assertIn('duplicate_signal', result['rejected'][1]['reasons'])

    def test_existing_over_budget_fails_closed(self):
        result = model.allocate_portfolio(
            [request('new', 'BTC', 1, 1.0, 0.1)],
            existing=[request('old', 'XAU', 1, 141.0, 1.0)],
        )
        self.assertEqual(result['status'], 'rejected')
        self.assertEqual(result['rejected'][0]['reasons'], ['existing_over_budget'])

    def test_trigger_cost_gate_and_accounting_risk_are_fail_closed(self):
        missing_trigger = request('missing-trigger', 'BTC', 1, 20.0, 0.5)
        missing_trigger.pop('triggered')
        missing_cost = request('missing-cost', 'BTC', 1, 20.0, 0.5)
        missing_cost.pop('costGatePass')
        false_trigger = request('false-trigger', 'BTC', 1, 20.0, 0.5, triggered=False)
        false_cost = request('false-cost', 'BTC', 1, 20.0, 0.5, costGatePass=False)
        result = model.allocate_portfolio([
            missing_trigger, missing_cost, false_trigger, false_cost,
        ])
        self.assertEqual(result['decisions'], [])
        reasons = {item['instance']: item['reasons'] for item in result['rejected']}
        self.assertIn('triggered_unknown', reasons['missing-trigger'])
        self.assertIn('cost_gate_unknown', reasons['missing-cost'])
        self.assertIn('signal_not_triggered', reasons['false-trigger'])
        self.assertIn('cost_gate_failed', reasons['false-cost'])

    def test_planned_risk_is_recomputed_from_sizing_and_unknown_rejected(self):
        zero = request('zero', 'BTC', 1, 20.0, 0.5)
        zero['plannedRiskUsdt'] = 0.0
        missing = request('missing', 'BTC', 1, 20.0, 0.5)
        missing.pop('plannedRiskUsdt')
        missing_stop = request('missing-stop', 'BTC', 1, 20.0, 0.5)
        missing_stop.pop('stopRate')
        mismatch = request('mismatch', 'BTC', 1, 20.0, 0.5)
        mismatch['plannedRiskUsdt'] = 0.9
        result = model.allocate_portfolio([zero, missing, missing_stop, mismatch])
        self.assertEqual(result['decisions'], [])
        reasons = {item['instance']: item['reasons'] for item in result['rejected']}
        self.assertIn('planned_risk_not_positive', reasons['zero'])
        self.assertIn('planned_risk_missing', reasons['missing'])
        self.assertIn('sizing_data_missing', reasons['missing-stop'])
        self.assertIn('planned_risk_mismatch', reasons['mismatch'])
        mismatch_item = next(item for item in result['rejected'] if item['instance'] == 'mismatch')
        self.assertAlmostEqual(mismatch_item['computedPlannedRiskUsdt'], 0.5)


class OpportunityScoringTest(unittest.TestCase):
    def metrics(self, **overrides):
        values = dict(
            expected_net_usdt=0.8,
            potential_loss_usdt=1.0,
            spread_cost_usdt=0.04,
            reliability=0.6,
            liquidity=0.8,
            correlation=0.2,
            holding_hours=12.0,
            marginal_risk_usdt=0.7,
            gate_pass=True,
            triggered=True,
        )
        values.update(overrides)
        return values

    def test_required_components_and_eligibility(self):
        good = model.score_opportunity(**self.metrics())
        self.assertTrue(good['eligible'])
        self.assertAlmostEqual(good['score'], sum(good['components'].values()))
        required = {
            'edgeRatio', 'dailyEdge', 'reliability', 'liquidity',
            'correlationPenalty', 'spreadPenalty', 'holdingPenalty',
            'marginalRiskPenalty',
        }
        self.assertEqual(set(good['components']), required)
        blocked = model.score_opportunity(**self.metrics(gate_pass=False))
        self.assertFalse(blocked['eligible'])
        self.assertIn('成本后', blocked['reason'])
        self.assertLess(
            model.score_opportunity(**self.metrics(correlation=0.95))['score'],
            good['score'],
        )
        self.assertLess(
            model.score_opportunity(**self.metrics(marginal_risk_usdt=2.0))['score'],
            good['score'],
        )
        unknown_correlation = model.score_opportunity(**self.metrics(correlation=None))
        self.assertFalse(unknown_correlation['eligible'])
        self.assertIn('相关性', unknown_correlation['reason'])


class OpportunitySignalAndHorizonTest(unittest.TestCase):
    def price_frames(self):
        assets = {}
        for index, symbol in enumerate(model.ASSETS):
            bars = []
            for i in range(100):
                price = (
                    100.0 + (index + 1) * 25.0
                    + 0.4 * (index + 1) * i
                    + (index + 1) * 3.0 * math.sin(i * 0.55 + index * 0.2)
                )
                bars.append([
                    i * model.STEP,
                    price,
                    price * 1.01,
                    price * 0.99,
                    price * (1.0 + 0.001 * (i % 3 - 1)),
                    1_000_000.0,
                    1_000_000.0,
                    100_000_000.0,
                    '1',
                ])
            assets[symbol] = {
                'bars': bars,
                'funding': [],
                'unit': 1.0,
                'lot': 0.01,
                'minimum': 0.01,
            }
        return {'4H': {'assets': assets, 'start': 0, 'end': 100 * model.STEP}}

    def test_expected_returns_follow_full_opportunity_side_and_configured_horizon(self):
        frames = self.price_frames()
        rows = []
        for index in range(2, 12):
            rows.append({
                'symbol': 'BTC',
                'barIndex': index,
                'state': {'opportunitySide': 1 if index % 2 == 0 else -1},
                'factors': {'trend_momentum': -1.0 if index % 2 == 0 else 1.0},
            })
        samples = model.opportunity_return_samples(
            frames, rows, 'BTC', 1, 8.0, 50 * model.STEP
        )
        self.assertEqual([item['barIndex'] for item in samples], [2, 4, 6, 8, 10])
        first = samples[0]
        bars = frames['4H']['assets']['BTC']['bars']
        expected = bars[6][1] / bars[4][1] - 1.0
        self.assertAlmostEqual(first['priceReturn'], expected)
        self.assertEqual(first['holdingHours'], 8.0)
        with self.assertRaises(ValueError):
            model.opportunity_return_samples(
                frames, rows, 'BTC', 1, 10.0, 50 * model.STEP
            )

    def manual_correlation(self, frames, candidate_bars, existing_symbol,
                           existing_bars, split):
        candidate = frames['4H']['assets']['BTC']['bars']
        existing = frames['4H']['assets'][existing_symbol]['bars']
        maximum = min(len(candidate), len(existing))
        max_bars = max(candidate_bars, existing_bars)
        step = max(4, max_bars)
        left, right = [], []
        for start in range(0, maximum - 2 - max_bars + 1, step):
            entry = start + 2
            candidate_exit = entry + candidate_bars
            existing_exit = entry + existing_bars
            if max(candidate_exit, existing_exit) >= maximum:
                continue
            if max(candidate[candidate_exit][0], existing[existing_exit][0]) >= split:
                continue
            left.append(candidate[candidate_exit][1] / candidate[entry][1] - 1.0)
            right.append(existing[existing_exit][1] / existing[entry][1] - 1.0)
        return model.pearson(left, right), len(left)

    def test_existing_correlation_uses_provided_positions_and_each_horizon(self):
        frames = self.price_frames()
        split = 80 * model.STEP
        existing = [{'symbol': 'XAU', 'side': -1, 'holdingHours': 24.0}]
        result = model.existing_position_correlation(
            frames, 'BTC', 1, 12.0, existing, split
        )
        self.assertTrue(result['available'])
        self.assertEqual([peer['symbol'] for peer in result['peers']], ['XAU'])
        self.assertEqual(result['peers'][0]['holdingHours'], 24.0)
        self.assertEqual(result['peers'][0]['holdingBars'], 6)
        expected, expected_n = self.manual_correlation(frames, 3, 'XAU', 6, split)
        expected_signed = -expected
        self.assertEqual(result['peers'][0]['n'], expected_n)
        self.assertAlmostEqual(result['value'], expected_signed)
        shorter = model.existing_position_correlation(
            frames, 'BTC', 1, 8.0, existing, split
        )
        expected_short, expected_short_n = self.manual_correlation(
            frames, 2, 'XAU', 6, split
        )
        self.assertEqual(shorter['peers'][0]['n'], expected_short_n)
        self.assertAlmostEqual(shorter['value'], -expected_short)
        no_existing = model.existing_position_correlation(
            frames, 'BTC', 1, 12.0, [], split
        )
        self.assertEqual(no_existing['value'], 0.0)
        invalid = model.existing_position_correlation(
            frames, 'BTC', 1, 12.0, [{'symbol': 'XAU', 'side': -1}], split
        )
        self.assertFalse(invalid['available'])
        self.assertIn('horizon', invalid['reason'])


class RoleVerdictTest(unittest.TestCase):
    def variant(self, key, train, test):
        return {
            'key': key,
            'train': {'netUsdt': train},
            'test': {'netUsdt': test},
        }

    def test_verdicts_compare_full_against_single_role_ablations(self):
        results = [
            self.variant('full', 10.0, 10.0),
            self.variant('plusWeekly', 999.0, 999.0),
            self.variant('ablateWeekly', 4.0, 6.0),
            self.variant('ablateDaily', 11.0, 9.0),
            self.variant('ablateHourly', 12.0, 12.0),
            self.variant('ablateLiquidity', 9.0, 8.0),
        ]
        verdicts = {item['role']: item for item in model._role_marginal_verdicts(results)}
        self.assertEqual(verdicts['weekly']['control'], 'ablateWeekly')
        self.assertEqual(verdicts['weekly']['treatment'], 'full')
        self.assertAlmostEqual(verdicts['weekly']['trainDeltaUsdt'], 6.0)
        self.assertAlmostEqual(verdicts['weekly']['testDeltaUsdt'], 4.0)
        self.assertTrue(verdicts['weekly']['supportedInBothPeriods'])
        self.assertFalse(verdicts['daily']['supportedInBothPeriods'])
        self.assertAlmostEqual(verdicts['daily']['trainDeltaUsdt'], -1.0)
        self.assertFalse(verdicts['hourly']['supportedInBothPeriods'])
        self.assertTrue(verdicts['liquidity']['supportedInBothPeriods'])
        self.assertIn('full minus single-role ablation', verdicts['weekly']['comparisonBasis'])


class CausalityTest(unittest.TestCase):
    def test_auxiliary_timeframes_only_read_closed_bars(self):
        signal_at = 70 * model.DAY
        frames = role_frames(signal_at)
        roles = model.timeframe_roles_at(frames, 'BTC', signal_at, 1)
        self.assertTrue(roles['weekly']['available'])
        self.assertTrue(roles['daily']['available'])
        self.assertTrue(roles['hourly']['available'])
        self.assertTrue(roles['liquidity15m']['available'])
        mutated = copy.deepcopy(frames)
        for period, frame in mutated.items():
            step = model.STEPS[period]
            for asset in frame['assets'].values():
                for bar in asset['bars']:
                    if bar[0] + step > signal_at:
                        bar[1:8] = [1.0, 1000.0, 0.1, 500.0, 0.0, 0.0, 0.0]
        after = model.timeframe_roles_at(mutated, 'BTC', signal_at, 1)
        self.assertEqual(roles, after)

    def test_funding_factor_ignores_future_and_simultaneous_settlement(self):
        bars = bar_series(model.STEP, 220, start=0, slope=0.0005)
        asset = {
            'bars': bars,
            'funding': [[i * model.HOUR * 8, 0.0001] for i in range(700)],
            'unit': 0.01,
            'lot': 0.01,
            'minimum': 0.01,
        }
        index = 175
        trailing = [
            bars[j][4] / bars[j - 1][4] - 1.0
            for j in range(index - 41, index + 1)
        ]
        before = model._factor_state(asset, index, trailing)
        signal_at = bars[index][0] + model.STEP
        changed = copy.deepcopy(asset)
        for bar in changed['bars'][index + 1:]:
            bar[1:8] = [1.0, 1000.0, 0.5, 500.0, 0.0, 0.0, 0.0]
        for item in changed['funding']:
            if item[0] >= signal_at:
                item[1] = 0.9
        after = model._factor_state(changed, index, trailing)
        self.assertEqual(before, after)
        self.assertIsNotNone(before[0]['rate7'])
        self.assertIsNotNone(before[0]['rate28'])

    def test_price_action_factor_matches_documented_formula_without_hidden_floor(self):
        bars = [[i * model.STEP, 100.0, 100.5, 99.5, 100.0, 1.0, 1.0, 1.0, '1']
                for i in range(25)]
        asset = {'bars': bars, 'funding': []}
        fake_state = {
            'side': 1,
            'trigger': 100.02,
            'rate7': 0.001,
            'rate28': 0.001,
        }
        with patch.object(model, 'state', return_value=fake_state):
            _, factors = model._factor_state(asset, 24, [0.0] * 42)
        self.assertAlmostEqual(factors['price_action'], 0.02)
        self.assertIn('无有效形态时为 0', next(
            item for item in model.FACTOR_SPECS if item['id'] == 'price_action'
        )['formula'])

    def test_closed_prefix_excludes_unfinished_and_future_bars(self):
        bars = bar_series(1000, 10)
        closed = model._closed_prefix(bars, 6500, 1000, 3)
        self.assertEqual([bar[0] for bar in closed], [3000, 4000, 5000])


class FundingFactorTest(unittest.TestCase):
    def make_panel(self):
        rows = []
        for symbol_index, symbol in enumerate(model.ASSETS):
            for phase, shift in (('train', 0.0), ('test', 1.0)):
                for index in range(12):
                    positive = index % 2 == 0
                    trend = 1 if positive else -1
                    funding_side = 1 if index % 4 in (0, 1) else -1
                    rows.append({
                        'symbol': symbol,
                        'phase': phase,
                        'priceReturn': (0.01 if trend * funding_side > 0 else -0.012),
                        'fundingSum': 0.0001,
                        'costRate': 0.0028,
                        'distance': 0.02,
                        'factors': {
                            'trend_momentum': trend * 0.01,
                            'funding_7d': funding_side * 0.001,
                            'funding_28d': funding_side * 0.001,
                        },
                    })
        return {'rows': rows, 'split': 1}

    def test_per_product_lookback_incremental_and_no_promotion(self):
        result = model.funding_factor_study(self.make_panel())
        self.assertEqual(result['lookbacksDays'], [7, 28])
        self.assertFalse(result['summary']['promotion'])
        for symbol in model.ASSETS:
            product = result['products'][symbol]
            for lookback in ('lookback7d', 'lookback28d'):
                baseline = product['baselinePriceTrend']
                combined = product[lookback]['combinedWithPriceTrend']
                incremental = product[lookback]['incrementalOverBaseline']
                for phase in ('train', 'test', 'all'):
                    self.assertAlmostEqual(
                        incremental[phase],
                        combined[phase]['netUsdtAtRisk1'] - baseline[phase]['netUsdtAtRisk1'],
                    )
                self.assertIsNotNone(product[lookback]['ic']['train']['spearman'])


class FactorRegistryTest(unittest.TestCase):
    def test_fixed_registry_and_missing_data_x(self):
        self.assertLessEqual(len(model.FACTOR_SPECS), 12)
        self.assertEqual(len({item['id'] for item in model.FACTOR_SPECS}), 12)
        panel = FundingFactorTest().make_panel()
        for row in panel['rows']:
            row['decayReturns'] = {
                str(horizon): row['priceReturn'] * horizon
                for horizon in model.FACTOR_HORIZONS
            }
            row['factors'].update({
                'price_action': row['factors']['trend_momentum'] * 0.5,
                'short_term_reversal': -row['factors']['trend_momentum'],
                'cross_market_strength': row['factors']['trend_momentum'] * 0.25,
                'us_session_effect': row['factors']['trend_momentum'] * 0.75,
            })
        result = model.factor_registry_study(panel)
        self.assertEqual(result['hypothesisCount'], 12)
        self.assertEqual(result['missingCount'], 5)
        self.assertEqual(result['trialCount'], 7)
        self.assertEqual(result['registeredTrialCount'], 12)
        self.assertEqual(result['correlationBasis'], 'training rows only')
        self.assertEqual(result['holidayDataStatus'], 'X')
        self.assertFalse(result['holidayCalendarAuthoritative'])
        self.assertTrue(result['fixedBaselineRetained'])
        self.assertEqual(result['searchBudget']['maxHypotheses'], 12)
        self.assertEqual(result['searchBudget']['evaluatedHypotheses'], 7)
        self.assertEqual(result['multiplicity']['familySize'], 12)
        self.assertEqual(result['multiplicity']['testedCount'], 7)
        self.assertTrue(result['fixedBeforeEvaluation'])
        self.assertFalse(result['adaptiveSearchUsed'])
        missing = {
            'open_interest',
            'spot_perp_basis',
            'taker_imbalance',
            'macro_event_risk',
            'weekend_spot_deviation',
        }
        self.assertEqual(set(result['missingData']), missing)
        by_id = {item['id']: item for item in result['factors']}
        for factor_id in missing:
            item = by_id[factor_id]
            self.assertEqual(item['status'], 'X')
            self.assertEqual(item['grade'], 'X')
            self.assertFalse(item['available'])
            self.assertEqual(item['ic'], {'train': None, 'test': None})
            self.assertIsNone(item['costContribution'])
            self.assertIsNone(item['decay'])
            self.assertIsNone(item['correlation'])
            self.assertIsNone(item['multipleTesting'])
        for item in result['factors']:
            if item['available']:
                self.assertIn('train', item['ic'])
                self.assertIn('test', item['ic'])
                self.assertIn('decay', item)
                self.assertIn('correlation', item)
                multiple = item['multipleTesting']
                self.assertEqual(multiple['familySize'], 12)
                self.assertGreaterEqual(
                    multiple['train']['holmAdjustedPValue'],
                    multiple['train']['rawPValue'],
                )
                self.assertGreaterEqual(
                    multiple['test']['holmAdjustedPValue'],
                    multiple['test']['rawPValue'],
                )
                self.assertLessEqual(multiple['train']['holmAdjustedPValue'], 1.0)
        mutated = copy.deepcopy(panel)
        for row in mutated['rows']:
            if row['phase'] == 'test':
                for factor_id in ('trend_momentum', 'funding_7d', 'funding_28d'):
                    row['factors'][factor_id] = -row['factors'][factor_id] * 17.0
        mutated_result = model.factor_registry_study(mutated)
        self.assertEqual(result['correlations'], mutated_result['correlations'])

    def test_spearman_p_value_and_holm_adjustment(self):
        pvalue = model.spearman_p_value(0.5, 20)
        self.assertIsNotNone(pvalue)
        self.assertAlmostEqual(pvalue, 0.02484, places=3)
        adjusted = model.holm_adjust([0.01, 0.04, None], family_size=12)
        self.assertAlmostEqual(adjusted[0], 0.12)
        self.assertAlmostEqual(adjusted[1], 0.44)
        self.assertAlmostEqual(adjusted[2], 1.0)


class CrossMarketTest(unittest.TestCase):
    def test_us_eastern_dst_open_window(self):
        september_open = int(
            model.dt.datetime(2026, 9, 15, 13, 30, tzinfo=model.dt.timezone.utc).timestamp() * 1000
        )
        december_same_utc = int(
            model.dt.datetime(2026, 12, 15, 13, 30, tzinfo=model.dt.timezone.utc).timestamp() * 1000
        )
        december_open = int(
            model.dt.datetime(2026, 12, 15, 14, 30, tzinfo=model.dt.timezone.utc).timestamp() * 1000
        )
        september_close = int(
            model.dt.datetime(2026, 9, 15, 19, 45, tzinfo=model.dt.timezone.utc).timestamp() * 1000
        )
        september_after_close = int(
            model.dt.datetime(2026, 9, 15, 20, 15, tzinfo=model.dt.timezone.utc).timestamp() * 1000
        )
        thanksgiving = int(
            model.dt.datetime(2026, 11, 26, 15, 0, tzinfo=model.dt.timezone.utc).timestamp() * 1000
        )
        self.assertTrue(model._in_us_open_window(september_open))
        self.assertTrue(model._in_us_open_window(september_close))
        self.assertFalse(model._in_us_open_window(september_after_close))
        self.assertFalse(model._in_us_open_window(december_same_utc))
        self.assertTrue(model._in_us_open_window(december_open))
        self.assertEqual(model._us_session_bucket(thanksgiving), 'holiday_missing')
        self.assertFalse(model._in_us_open_window(thanksgiving))
        self.assertTrue(model.us_open_overlap(
            september_open - model.HOUR,
            september_open - model.HOUR + model.STEP,
        ))
        self.assertEqual(
            model._us_session_overlap_status(
                thanksgiving - model.HOUR,
                thanksgiving + model.HOUR,
            ),
            'holiday_missing',
        )

    def test_lead_lag_uses_prior_closed_return(self):
        frames = {'15m': {'assets': {}}}
        qqq = bar_series(model.STEPS['15m'], 80, start=0, slope=0.0)
        btc = copy.deepcopy(qqq)
        returns = [0.001 * ((i % 5) - 2) for i in range(79)]
        qqq[0][4] = 100.0
        for i, value in enumerate(returns, 1):
            qqq[i][4] = qqq[i - 1][4] * (1.0 + value)
        btc[0][4] = 100.0
        for i in range(1, 80):
            btc[i][4] = btc[i - 1][4] * (1.0 + (returns[i - 2] if i >= 2 else 0.0))
        frames['15m']['assets']['QQQ'] = {'bars': qqq}
        frames['15m']['assets']['BTC'] = {'bars': btc}
        split = 50 * model.STEPS['15m']
        result = model._lead_lag_side(frames, split, 'QQQ', 'BTC', 'test')
        self.assertEqual(result['bestTrainLagBars'], 1)
        self.assertGreater(result['trainBestIC'], 0.95)
        self.assertGreater(result['testAtBestLagIC'], 0.95)


class DeterministicNoAiTest(unittest.TestCase):
    def test_ai_observation_is_record_only_and_fails_closed(self):
        proposal = {
            'instance': 'x',
            'symbol': 'BTC',
            'side': 1,
            'leverage': 1.0,
            'plannedRiskUsdt': 0.5,
        }
        passing_gate = {'pass': True, 'reasons': []}
        allocation = {'decision': 'approved'}
        first = model.deterministic_decision(
            proposal,
            cost_gate=passing_gate,
            allocation=allocation,
            observations={'aiAvailable': False, 'aiConfidence': 0.0},
        )
        second = model.deterministic_decision(
            proposal,
            cost_gate=passing_gate,
            allocation=allocation,
            observations={'aiAvailable': True, 'aiConfidence': 0.999, 'override': True},
        )
        self.assertEqual(first, second)
        self.assertEqual(first['action'], 'approve')
        self.assertFalse(first['aiRequired'])
        self.assertFalse(first['aiOverride'])
        rejected = model.deterministic_decision(
            proposal,
            cost_gate={'pass': False, 'reasons': ['expected_net_not_positive']},
            allocation=allocation,
            observations={'aiAvailable': True, 'aiConfidence': 1.0},
        )
        self.assertEqual(rejected['action'], 'reject')
        self.assertFalse(rejected['approved'])
        reduced = model.deterministic_decision(
            proposal,
            cost_gate=passing_gate,
            allocation={'decision': 'reduced'},
        )
        self.assertEqual(reduced['action'], 'reduce')
        no_allocation = model.deterministic_decision(
            proposal,
            cost_gate=passing_gate,
            allocation=None,
        )
        self.assertEqual(no_allocation['action'], 'reject')


class ImmutableCacheTest(unittest.TestCase):
    def audit(self):
        return {
            'sha256': 'a' * 64,
            'baseSha256': 'b' * 64,
            'periods': {
                '4H': {'start': 0, 'end': 4, 'count': 1, 'sha256': 'c' * 64},
            },
            'assets': bucket()['assets'],
            'limitations': ['fixture'],
        }

    def report(self):
        return {
            'schemaVersion': runner.SCHEMA_VERSION,
            'version': model.ROUND3_VERSION,
            'round': 3,
            'mode': 'offline',
            'permissions': model.PERMISSIONS,
            'promotion': False,
            'summary': {'promotion': False},
        }

    def test_idempotent_publish_manifest_and_corruption_detection(self):
        audit = self.audit()
        with tempfile.TemporaryDirectory() as folder, \
                patch.object(runner, 'load_frames', return_value=({'fixture': True}, audit)), \
                patch.object(runner, 'study', return_value=self.report()) as study:
            root = Path(folder)
            (root / 'round2').mkdir()
            (root / 'round2' / 'frames.json').write_bytes(b'{}')
            file_sha = runner.digest(b'{}')
            first = runner.publish(root)
            uid = first['id']
            run = root / 'round3' / 'runs' / uid
            manifest = json.loads((run / 'manifest.json').read_bytes())
            report_bytes = (run / 'report.json').read_bytes()
            second = runner.publish(root)
            self.assertEqual(first, second)
            self.assertEqual(study.call_count, 1)
            self.assertEqual(uid, first['fingerprint'])
            self.assertEqual(manifest['id'], uid)
            self.assertTrue(manifest['immutable'])
            self.assertFalse(manifest['promotion'])
            self.assertEqual(manifest['permissions'], model.PERMISSIONS)
            self.assertEqual(manifest['input']['sha256'], audit['sha256'])
            self.assertEqual(manifest['input']['fileSha256'], file_sha)
            self.assertNotEqual(manifest['input']['fileSha256'], manifest['input']['sha256'])
            self.assertEqual(manifest['identity']['input']['fileSha256'], file_sha)
            self.assertEqual(manifest['hashes']['report.json'], runner.digest(report_bytes))
            self.assertEqual(
                uid,
                runner.digest(runner.encode(manifest['identity'])),
            )
            self.assertEqual((run / 'report.json').read_bytes(), report_bytes)
            self.assertEqual((root / 'round-three.json').read_bytes(), report_bytes)
            (run / 'report.json').write_bytes(b'corrupt')
            with self.assertRaisesRegex(ValueError, 'archive mismatch'):
                runner.publish(root)
            self.assertEqual(study.call_count, 1)


class OpsIntegrationTest(unittest.TestCase):
    def state_path(self):
        return Path(__file__).resolve().parents[1] / ops.DEFAULT_STATE_PATH

    def before_state(self):
        path = self.state_path()
        return path.read_bytes() if path.exists() else None

    def test_ops_views_align_with_full_fragment_without_state_write(self):
        self.assertIn('round3_ops12.py', runner.CODE_FILES)
        self.assertEqual(
            runner.code_hashes()['round3_ops12.py'],
            runner.digest(Path(ops.__file__).read_bytes()),
        )
        before = self.before_state()
        fragment = ops.build_ops_report(as_of=runner.OPS_REPORT_AS_OF)
        views = runner._ops_report_views(fragment)
        self.assertIs(views['ops'], fragment)
        self.assertEqual(fragment['items'], ['Q31', 'Q32', 'Q33', 'Q34'])
        research = views['aiResearch']
        self.assertEqual(research['source'], 'ops.proposalPipeline + ops.aiSeparation')
        self.assertEqual(research['status'], fragment['itemSummary']['Q31']['status'])
        self.assertEqual(research['status'], 'scaffold_contract_only')
        self.assertFalse(research['executionEvidence'])
        self.assertIn('scaffold', research['note'])
        self.assertTrue(research['proposalPipelineContractPresent'])
        self.assertFalse(research['proposalPipelineAvailable'])
        self.assertFalse(research['providerConfigured'])
        self.assertEqual(research['pipeline']['stages'], list(ops.PIPELINE_STAGES))
        self.assertEqual(research['pipeline']['stageCount'], 6)
        self.assertEqual(research['pipeline']['promotionTarget'], 'demo_candidate_only')
        self.assertFalse(research['pipeline']['realTradePromotion'])
        self.assertFalse(research['canExecute'])
        self.assertFalse(research['canModifyRisk'])
        self.assertFalse(research['canApproveLive'])
        cost = views['aiCost']
        self.assertEqual(cost['source'], 'ops.usageLedger + ops.aiSeparation')
        self.assertEqual(cost['currency'], 'USD')
        self.assertEqual(cost['dailyBudgetUsd'], 0.0)
        self.assertEqual(cost['paidBudgetUsd'], 0.0)
        self.assertEqual(cost['calls'], 0)
        self.assertEqual(cost['spentUsd'], 0.0)
        self.assertEqual(cost['remainingUsd'], 0.0)
        self.assertTrue(cost['budgetKnown'])
        self.assertIsNone(cost['serverCostUsd'])
        self.assertIsNone(cost['totalCostUsd'])
        self.assertTrue(all(value is None for value in cost['tokens'].values()))
        scheduler = views['scheduler']
        self.assertEqual(scheduler['source'], 'ops.scheduler')
        self.assertTrue(scheduler['implemented'])
        self.assertEqual(scheduler['cadences'], list(ops.CADENCES))
        self.assertEqual(len(scheduler['jobs']), len(fragment['scheduler']['jobs']))
        self.assertGreaterEqual(len(scheduler['jobs']), 6)
        self.assertEqual(scheduler['stopAt'], ops.STOP_AT)
        self.assertEqual(scheduler['statePath'], ops.DEFAULT_STATE_PATH.as_posix())
        self.assertFalse(scheduler['daemonRunning'])
        self.assertFalse(scheduler['thisRunPersistedState'])
        self.assertFalse(scheduler['serverTouched'])
        self.assertEqual(self.before_state(), before)

    @unittest.skipUnless(
        (runner.DEFAULT / 'round2' / 'frames.json').exists(),
        'verified local frames cache missing',
    )
    def test_full_study_includes_ops_fragment_and_keeps_promotion_false(self):
        before = self.before_state()
        frames, audit = runner.load_frames(runner.DEFAULT / 'round2' / 'frames.json')
        report = runner.study(frames, audit)
        self.assertEqual(report['mode'], 'offline')
        self.assertEqual(report['permissions'], model.PERMISSIONS)
        self.assertFalse(report['promotion'])
        self.assertFalse(report['summary']['promotion'])
        self.assertEqual(report['summary']['decision'], model.OFFLINE_POSITION_STATEMENT_ZH)
        self.assertEqual(
            report['summary']['statementEn'],
            model.OFFLINE_POSITION_STATEMENT_EN,
        )
        self.assertFalse(report['summary']['accountPositionsVerified'])
        self.assertFalse(report['accountPositionBoundary']['accountPositionsVerified'])
        self.assertEqual(
            report['accountPositionBoundary']['offlineRecommendation'],
            'no_new_positions',
        )
        self.assertNotIn('维持空仓', report['summary']['decision'])
        self.assertEqual(report['ops']['schemaVersion'], ops.OPS_REPORT_SCHEMA_VERSION)
        self.assertEqual(report['ops']['items'], ['Q31', 'Q32', 'Q33', 'Q34'])
        self.assertEqual(
            report['ops']['proposalPipeline']['stages'],
            list(ops.PIPELINE_STAGES),
        )
        self.assertEqual(report['aiResearch']['pipeline']['stageCount'], 6)
        self.assertEqual(report['aiResearch']['status'], 'scaffold_contract_only')
        self.assertFalse(report['aiResearch']['executionEvidence'])
        self.assertEqual(report['aiCost']['calls'], 0)
        self.assertEqual(report['aiCost']['paidBudgetUsd'], 0.0)
        self.assertIsNone(report['aiCost']['serverCostUsd'])
        self.assertEqual(
            len(report['scheduler']['jobs']),
            len(report['ops']['scheduler']['jobs']),
        )
        self.assertFalse(report['scheduler']['daemonRunning'])
        self.assertFalse(report['scheduler']['thisRunPersistedState'])
        self.assertEqual(report['summary']['ops']['proposalPipelineStages'], 6)
        self.assertEqual(
            report['summary']['ops']['aiPipelineAssessment'],
            'scaffold_contract_only_no_execution_evidence',
        )
        self.assertFalse(report['summary']['ops']['aiPipelineExecutionEvidence'])
        self.assertEqual(
            report['summary']['ops']['schedulerJobCount'],
            len(report['ops']['scheduler']['jobs']),
        )
        self.assertFalse(report['summary']['ops']['serverTouched'])
        self.assertEqual(set(report['q28CostGate']['capitalOpportunityScenarios']), {
            '0%', '3%', '5%', '8%',
        })
        self.assertEqual(
            report['q28CostGate']['capitalOpportunityRates'],
            [0.0, 0.03, 0.05, 0.08],
        )
        for scenario in report['q28CostGate']['capitalOpportunityScenarios'].values():
            self.assertEqual(scenario['evaluated'], 8)
        self.assertEqual(report['q29Factors']['correlationBasis'], 'training rows only')
        self.assertEqual(report['q29Factors']['holidayDataStatus'], 'X')
        self.assertFalse(report['q29Factors']['holidayCalendarAuthoritative'])
        self.assertEqual(report['q29Factors']['searchBudget']['maxHypotheses'], 12)
        self.assertEqual(report['q29Factors']['registeredTrialCount'], 12)
        self.assertIn('multiplicity', report['q29Factors'])
        self.assertEqual(report['q29Factors']['multiplicity']['familySize'], 12)
        self.assertTrue(
            all(
                item['treatment'] == 'full' and item['control'].startswith('ablate')
                for item in report['q27Timeframes']['roleVerdicts']
            )
        )
        self.assertEqual(
            report['q30CrossMarket']['usOpenBtcVolatility']['openWindowEastern'],
            'weekday 09:30-16:00',
        )
        self.assertIn(
            'not 09:30-16:00 UTC',
            report['q30CrossMarket']['usOpenBtcVolatility']['sessionTimezoneWarning'],
        )
        self.assertEqual(
            report['q30CrossMarket']['usOpenBtcVolatility']['holidayDataStatus'],
            'X',
        )
        self.assertFalse(
            report['q30CrossMarket']['usOpenBtcVolatility']['holidayCalendarAuthoritative']
        )
        self.assertGreater(
            report['q30CrossMarket']['usOpenBtcVolatility']['missingHolidayBars'],
            0,
        )
        self.assertEqual(
            report['q30CrossMarket']['usOpenBtcVolatility']['missingHolidayDates'],
            ['2026-11-26'],
        )
        self.assertEqual(report['q25Opportunity']['existingPositionsProvided'], 0)
        self.assertIn('unverified', report['q25Opportunity']['correlationBasis'])
        self.assertEqual(model._holding_bars(8.0), 2)
        self.assertEqual(self.before_state(), before)


class ArtifactManifestTest(unittest.TestCase):
    @unittest.skipUnless(
        (runner.DEFAULT / 'round-three.json').exists()
        and (runner.DEFAULT / 'round2' / 'frames.json').exists(),
        'live local round-three artifact missing',
    )
    def test_actual_output_and_manifest_hashes_and_account_boundary_wording(self):
        report_path = runner.DEFAULT / 'round-three.json'
        frames_path = runner.DEFAULT / 'round2' / 'frames.json'
        report_bytes = report_path.read_bytes()
        report = json.loads(report_bytes)
        manifest_path = runner.DEFAULT / report['manifest']
        manifest = json.loads(manifest_path.read_bytes())
        archived_report = manifest_path.with_name('report.json').read_bytes()
        input_file_sha = runner.digest(frames_path.read_bytes())
        input_canonical_sha = json.loads(frames_path.read_bytes())['sha256']
        self.assertEqual(report['schemaVersion'], runner.SCHEMA_VERSION)
        self.assertEqual(archived_report, report_bytes)
        self.assertEqual(manifest['hashes']['report.json'], runner.digest(report_bytes))
        self.assertEqual(manifest['input']['fileSha256'], input_file_sha)
        self.assertEqual(manifest['input']['sha256'], input_canonical_sha)
        self.assertNotEqual(manifest['input']['fileSha256'], manifest['input']['sha256'])
        self.assertEqual(manifest['identity']['input']['fileSha256'], input_file_sha)
        self.assertEqual(report['data']['framesFileSha256'], input_file_sha)
        self.assertEqual(manifest['id'], report['id'])
        self.assertEqual(manifest['id'], report['fingerprint'])
        self.assertEqual(manifest['id'], runner.digest(runner.encode(manifest['identity'])))
        self.assertFalse(report['permissions']['live'])
        self.assertFalse(report['permissions']['orders'])
        self.assertFalse(report['permissions']['aiOverride'])
        self.assertFalse(report['promotion'])
        self.assertEqual(report['summary']['decision'], model.OFFLINE_POSITION_STATEMENT_ZH)
        self.assertNotIn('维持空仓', report['summary']['decision'])
        self.assertFalse(report['summary']['accountPositionsVerified'])
        self.assertEqual(
            report['summary']['statementEn'],
            'offline does not recommend new positions; current account positions not verified',
        )


def bucket():
    return {
        'assets': {
            symbol: {
                'instrument': symbol + '-USDT-SWAP',
                'state': 'live',
                'unit': 1.0,
                'lot': 0.01,
                'minimum': 0.01,
                'tick': 0.01,
                'minNotional': 1.0,
                'spreadBps': 1.0,
                'zeroVolume15m': 0,
                'medianQuote15m': 1000.0,
                'weekendMedian15m': 500.0,
                'funding': 1,
                'eligible': False,
                'permission': 'fixture',
            }
            for symbol in model.ASSETS
        }
    }


if __name__ == '__main__':
    unittest.main()
