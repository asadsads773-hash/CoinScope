"""Deterministic regression scenarios for V12 round-four policy model."""
import itertools
import hashlib
import math
import unittest

try:
    import round4_model12 as model
except ImportError:
    from quant import round4_model12 as model


def make_leverage_check(**overrides):
    values = {
        'symbol': 'BTC-USDT-SWAP',
        'checkpoint': model.LeverageCheckpoint.PRE_ENTRY,
        'expected_leverage': 2.0,
        'observed_leverage': 2.0,
        'risk_action': model.LeverageRiskAction.OPEN,
        'exchange_query_ok': True,
        'strategy_requested_leverage': None,
    }
    values.update(overrides)
    return model.LeverageCheck(**values)


def make_dual_request(**overrides):
    values = {
        'symbol': 'BTC-USDT-SWAP',
        'existing_side': 1,
        'candidate_side': -1,
        'existing_signal_id': 'existing-signal',
        'candidate_signal_id': 'candidate-signal',
        'existing_instance_id': 'existing-instance',
        'candidate_instance_id': 'candidate-instance',
        'existing_mechanism': 'trend',
        'candidate_mechanism': 'reversal',
        'existing_timeframe': '4H',
        'candidate_timeframe': '1H',
        'existing_evidence_id': 'evidence-existing',
        'candidate_evidence_id': 'evidence-candidate',
        'existing_evidence_verified': True,
        'candidate_evidence_verified': True,
        'candidate_evidence_independent': True,
        'existing_sample_size': 40,
        'candidate_sample_size': 35,
        'existing_remaining_expected_pnl_usdt': 3.0,
        'existing_remaining_exit_cost_usdt': 0.2,
        'existing_mark_to_market_pnl_usdt': -0.5,
        'candidate_expected_gross_pnl_usdt': 2.5,
        'candidate_entry_exit_cost_usdt': 0.3,
        'candidate_incremental_holding_cost_usdt': 0.1,
        'reduce_existing_fraction': 0.5,
        'existing_reduce_cost_usdt': 0.1,
        'existing_close_cost_usdt': 0.2,
        'shared_budget_ok': True,
    }
    values.update(overrides)
    return model.DualPositionRequest(**values)


def make_batch_plan(**overrides):
    values = {
        'plan_id': 'plan-btc-long',
        'symbol': 'BTC-USDT-SWAP',
        'side': 1,
        'max_batches': 3,
        'total_risk_budget_usdt': 4.0,
        'round_trip_cost_rate': 0.002,
        'batches': (
            model.PlannedBatch(1, 60.0, 1.8),
            model.PlannedBatch(2, 40.0, 1.2),
            model.PlannedBatch(3, 30.0, 0.8),
        ),
    }
    values.update(overrides)
    return model.BatchPlan(**values)


def make_entry_request(**overrides):
    values = {
        'batch_number': 1,
        'evidence_id': 'evidence-1',
        'evidence_verified': True,
        'fill_price': 100.0,
        'mark_price': 100.0,
        'quantity': 0.5,
        'stop_price': 97.0,
    }
    values.update(overrides)
    return model.BatchEntryRequest(**values)


def make_sizing_request(**overrides):
    values = {
        'symbol': 'BTC-USDT-SWAP',
        'side': 1,
        'account_equity_usdt': 200.0,
        'allowed_loss_usdt': 1.0,
        'stop_rate': 0.02,
        'round_trip_cost_rate': 0.002,
        'price': 100.0,
        'contract_unit': 1.0,
        'lot': 0.01,
        'minimum': 0.01,
        'leverage': 1.0,
        'available_margin_usdt': 200.0,
        'minimum_cash_buffer_usdt': 60.0,
        'exposure_cap_usdt': 200.0,
        'existing_gross_exposure_usdt': 0.0,
        'gap_move_rate': 0.02,
        'top_level_depth_notional_usdt': 300.0,
        'max_depth_participation': 1.0,
    }
    values.update(overrides)
    return model.RiskSizingRequest(**values)


def make_risk_signal(**overrides):
    values = {
        'signal_id': 'signal-1',
        'side': 1,
        'entry_price': 100.0,
        'exit_price': 104.0,
        'stop_rate': 0.02,
        'round_trip_cost_rate': 0.002,
        'contract_unit': 1.0,
        'lot': 0.01,
        'minimum': 0.01,
        'funding_cost_rate': 0.0,
    }
    values.update(overrides)
    return model.RiskBudgetSignal(**values)


def make_portfolio_position(instance_id='position-1', **overrides):
    values = {
        'instance_id': instance_id,
        'symbol': 'BTC-USDT-SWAP',
        'side': 1,
        'notional_usdt': 50.0,
        'planned_risk_usdt': 0.5,
        'leverage': 1.0,
    }
    values.update(overrides)
    return model.PortfolioPosition(**values)


def make_circuit_metrics(**overrides):
    values = {
        'equity_usdt': 200.0,
        'day_start_equity_usdt': 200.0,
        'week_start_equity_usdt': 200.0,
        'peak_equity_usdt': 200.0,
        'operational_faults': (),
        'manual_reset_approved': False,
        'manual_reset_reference': '',
    }
    values.update(overrides)
    return model.CircuitMetrics(**values)


class LeveragePolicyTest(unittest.TestCase):
    def test_all_five_checkpoints_pass_with_actual_exchange_observation(self):
        self.assertEqual(
            model.LEVERAGE_CHECKPOINTS,
            ('startup', 'pre_entry', 'new_instance', 'recovery', 'config_change'),
        )
        for checkpoint in model.LeverageCheckpoint:
            with self.subTest(checkpoint=checkpoint):
                decision = model.evaluate_leverage_checkpoint(
                    make_leverage_check(checkpoint=checkpoint)
                )
                self.assertTrue(decision.matches)
                self.assertTrue(decision.allow_new_risk)
                self.assertTrue(decision.strategy_may_change_leverage is False)
                self.assertEqual(decision.reasons, ())

    def test_mismatch_blocks_new_risk_but_allows_reduce_and_close(self):
        for checkpoint in model.LeverageCheckpoint:
            for action in (
                model.LeverageRiskAction.OPEN,
                model.LeverageRiskAction.INCREASE,
                model.LeverageRiskAction.NEW_INSTANCE,
            ):
                with self.subTest(checkpoint=checkpoint, action=action):
                    decision = model.evaluate_leverage_checkpoint(
                        make_leverage_check(
                            checkpoint=checkpoint,
                            observed_leverage=3.0,
                            risk_action=action,
                        )
                    )
                    self.assertFalse(decision.matches)
                    self.assertFalse(decision.allow_new_risk)
                    self.assertFalse(decision.risk_action_allowed)
                    self.assertTrue(decision.allow_reduce)
                    self.assertTrue(decision.allow_close)
                    self.assertTrue(decision.manual_review_required)
                    self.assertIn('leverage_mismatch', decision.reasons)

        for action in (
            model.LeverageRiskAction.REDUCE,
            model.LeverageRiskAction.CLOSE,
        ):
            decision = model.evaluate_leverage_checkpoint(
                make_leverage_check(
                    observed_leverage=3.0,
                    risk_action=action,
                )
            )
            self.assertTrue(decision.risk_action_allowed)
            self.assertFalse(decision.allow_new_risk)
            self.assertTrue(decision.manual_review_required)

    def test_query_failure_and_strategy_change_fail_closed(self):
        query_failure = model.evaluate_leverage_checkpoint(
            make_leverage_check(
                observed_leverage=None,
                exchange_query_ok=False,
                risk_action=model.LeverageRiskAction.REDUCE,
            )
        )
        self.assertFalse(query_failure.matches)
        self.assertTrue(query_failure.risk_action_allowed)
        self.assertIn('exchange_query_unavailable', query_failure.reasons)

        requested_change = model.evaluate_leverage_checkpoint(
            make_leverage_check(
                strategy_requested_leverage=4.0,
                risk_action=model.LeverageRiskAction.OPEN,
            )
        )
        self.assertFalse(requested_change.allow_new_risk)
        self.assertTrue(requested_change.requested_leverage_change)
        self.assertFalse(requested_change.strategy_may_change_leverage)
        self.assertIn(
            'strategy_leverage_change_forbidden',
            requested_change.reasons,
        )

    def test_cycle_requires_every_checkpoint_and_blocks_missing_evidence(self):
        checks = [
            make_leverage_check(checkpoint=checkpoint)
            for checkpoint in model.LeverageCheckpoint
        ]
        complete = model.evaluate_leverage_cycle(checks)
        self.assertTrue(complete.allow_new_risk)
        self.assertEqual(complete.missing_checkpoints, ())

        incomplete = model.evaluate_leverage_cycle(checks[:-1])
        self.assertFalse(incomplete.allow_new_risk)
        self.assertEqual(incomplete.missing_checkpoints, ('config_change',))
        self.assertTrue(incomplete.manual_review_required)
        self.assertIn(
            'required_leverage_checkpoint_missing',
            incomplete.reasons,
        )

    def test_cycle_groups_checkpoints_by_symbol_without_cross_symbol_fill(self):
        btc_checks = [
            make_leverage_check(
                symbol='BTC-USDT-SWAP',
                checkpoint=checkpoint,
                expected_leverage=2.0,
                observed_leverage=2.0,
            )
            for checkpoint in model.LeverageCheckpoint
        ]
        eth_checks = [
            make_leverage_check(
                symbol='ETH-USDT-SWAP',
                checkpoint=checkpoint,
                expected_leverage=3.0,
                observed_leverage=3.0,
            )
            for checkpoint in model.LeverageCheckpoint
        ]
        complete = model.evaluate_leverage_cycle(btc_checks + eth_checks)
        self.assertTrue(complete.allow_new_risk)
        self.assertEqual(
            complete.required_symbols,
            ('BTC-USDT-SWAP', 'ETH-USDT-SWAP'),
        )
        self.assertEqual(complete.missing_checkpoints, ())
        self.assertEqual(complete.missing_by_symbol, ())
        self.assertEqual(
            tuple(item.symbol for item in complete.symbol_decisions),
            ('BTC-USDT-SWAP', 'ETH-USDT-SWAP'),
        )

        mixed = model.evaluate_leverage_cycle(btc_checks + eth_checks[:-1])
        self.assertFalse(mixed.allow_new_risk)
        self.assertEqual(
            mixed.missing_by_symbol,
            (('ETH-USDT-SWAP', ('config_change',)),),
        )
        self.assertEqual(
            mixed.missing_checkpoints,
            ('ETH-USDT-SWAP:config_change',),
        )
        eth_decision = next(
            item for item in mixed.symbol_decisions
            if item.symbol == 'ETH-USDT-SWAP'
        )
        self.assertFalse(eth_decision.allow_new_risk)
        self.assertEqual(eth_decision.missing_checkpoints, ('config_change',))

    def test_cycle_rejects_mixed_duplicate_and_missing_symbol_evidence(self):
        btc_checks = [
            make_leverage_check(
                symbol='BTC-USDT-SWAP',
                checkpoint=checkpoint,
                expected_leverage=2.0,
                observed_leverage=2.0,
            )
            for checkpoint in model.LeverageCheckpoint
        ]
        mixed_expected = btc_checks[:-1] + [
            make_leverage_check(
                symbol='BTC-USDT-SWAP',
                checkpoint=model.LeverageCheckpoint.CONFIG_CHANGE,
                expected_leverage=3.0,
                observed_leverage=3.0,
            )
        ]
        mixed = model.evaluate_leverage_cycle(mixed_expected)
        self.assertFalse(mixed.allow_new_risk)
        self.assertIn('BTC-USDT-SWAP:expected', mixed.mixed_checkpoints)
        self.assertIn('mixed_leverage_cycle_records', mixed.reasons)

        duplicate = model.evaluate_leverage_cycle(
            btc_checks + [btc_checks[1]]
        )
        self.assertFalse(duplicate.allow_new_risk)
        self.assertIn(
            'BTC-USDT-SWAP:pre_entry',
            duplicate.mixed_checkpoints,
        )
        self.assertIn(
            'mixed_checkpoint_records:BTC-USDT-SWAP',
            duplicate.reasons,
        )

        missing_symbol = model.evaluate_leverage_cycle(
            btc_checks,
            required_symbols=('BTC-USDT-SWAP', 'XAU-USDT-SWAP'),
        )
        self.assertFalse(missing_symbol.allow_new_risk)
        self.assertEqual(
            missing_symbol.missing_by_symbol[0][0],
            'XAU-USDT-SWAP',
        )
        self.assertEqual(
            missing_symbol.missing_by_symbol[0][1],
            model.LEVERAGE_CHECKPOINTS,
        )

        empty = model.evaluate_leverage_cycle(())
        self.assertFalse(empty.allow_new_risk)
        self.assertEqual(empty.reasons, ('no_leverage_checks',))


class DualPositionPolicyTest(unittest.TestCase):
    def test_independent_positive_expectancies_compare_net_scenarios(self):
        decision = model.evaluate_dual_positions(make_dual_request())
        self.assertTrue(decision.hold_both_allowed)
        self.assertEqual(decision.selected_action, 'hold_both')
        self.assertAlmostEqual(decision.existing_net_if_held_usdt, 2.8)
        self.assertAlmostEqual(decision.candidate_net_usdt, 2.1)
        self.assertAlmostEqual(decision.hold_both_net_usdt, 4.9)
        self.assertAlmostEqual(decision.reduce_existing_net_usdt, 1.3)
        self.assertAlmostEqual(decision.close_existing_net_usdt, -0.2)
        self.assertAlmostEqual(decision.hold_both_vs_reduce_usdt, 3.6)
        self.assertAlmostEqual(decision.hold_both_vs_close_usdt, 5.1)
        self.assertAlmostEqual(decision.incremental_hold_both_cost_usdt, 0.4)

    def test_duplicate_and_unverified_signals_are_rejected(self):
        duplicate = model.evaluate_dual_positions(
            make_dual_request(candidate_signal_id='existing-signal')
        )
        self.assertFalse(duplicate.hold_both_allowed)
        self.assertIn('duplicate_signal', duplicate.reasons)

        same_thesis = model.evaluate_dual_positions(
            make_dual_request(
                candidate_mechanism='trend',
                candidate_timeframe='4H',
            )
        )
        self.assertFalse(same_thesis.hold_both_allowed)
        self.assertIn('meaningless_hedge_not_independent', same_thesis.reasons)

        unverified = model.evaluate_dual_positions(
            make_dual_request(candidate_evidence_verified=False)
        )
        self.assertFalse(unverified.hold_both_allowed)
        self.assertIn('candidate_expectancy_unverified', unverified.reasons)

    def test_rejects_pure_loss_masking_even_if_combined_value_is_positive(self):
        decision = model.evaluate_dual_positions(
            make_dual_request(
                existing_remaining_expected_pnl_usdt=-5.0,
                existing_remaining_exit_cost_usdt=1.0,
                existing_mark_to_market_pnl_usdt=-10.0,
                candidate_expected_gross_pnl_usdt=10.0,
                candidate_entry_exit_cost_usdt=0.0,
                candidate_incremental_holding_cost_usdt=0.0,
            )
        )
        self.assertFalse(decision.hold_both_allowed)
        self.assertIn(
            'loss_masking_without_positive_existing_expectancy',
            decision.reasons,
        )
        self.assertIn('existing_expectancy_not_positive', decision.reasons)
        self.assertNotEqual(decision.selected_action, 'hold_both')

    def test_incremental_costs_and_shared_budget_can_veto_hold_both(self):
        cost_veto = model.evaluate_dual_positions(
            make_dual_request(
                candidate_expected_gross_pnl_usdt=0.4,
                candidate_entry_exit_cost_usdt=0.3,
                candidate_incremental_holding_cost_usdt=0.2,
            )
        )
        self.assertFalse(cost_veto.hold_both_allowed)
        self.assertIn(
            'candidate_not_positive_after_incremental_cost',
            cost_veto.reasons,
        )
        self.assertAlmostEqual(cost_veto.candidate_net_usdt, -0.1)

        budget_veto = model.evaluate_dual_positions(
            make_dual_request(shared_budget_ok=False)
        )
        self.assertFalse(budget_veto.hold_both_allowed)
        self.assertIn('shared_budget_unavailable', budget_veto.reasons)

    def test_candidate_side_must_be_opposite(self):
        with self.assertRaises(ValueError):
            make_dual_request(candidate_side=1)


class PlannedBatchesTest(unittest.TestCase):
    def build_three_batch_state(self):
        plan = make_batch_plan()
        state = model.initial_batch_state(plan)
        first = model.evaluate_batch_entry(
            plan,
            state,
            make_entry_request(),
        )
        self.assertTrue(first.allowed)
        second = model.evaluate_batch_entry(
            plan,
            first.state_after,
            make_entry_request(
                batch_number=2,
                evidence_id='evidence-2',
                fill_price=101.0,
                mark_price=101.0,
                quantity=0.25,
                stop_price=97.5,
            ),
        )
        self.assertTrue(second.allowed)
        return plan, first, second

    def test_three_predeclared_batches_recalculate_full_position_risk(self):
        plan, first, second = self.build_three_batch_state()
        third = model.evaluate_batch_entry(
            plan,
            second.state_after,
            make_entry_request(
                batch_number=3,
                evidence_id='evidence-3',
                fill_price=102.0,
                mark_price=102.0,
                quantity=0.2,
                stop_price=98.5,
            ),
        )
        self.assertTrue(third.allowed)
        self.assertEqual(third.state_after.batches_filled, 3)
        expected_average = (50.0 + 25.25 + 20.4) / 0.95
        expected_risk = (
            0.95 * (expected_average - 98.5)
            + expected_average * 0.95 * 0.002
        )
        self.assertAlmostEqual(third.state_after.average_entry_price, expected_average)
        self.assertAlmostEqual(third.recalculated_total_risk_usdt, expected_risk)
        self.assertAlmostEqual(third.incremental_risk_usdt, expected_risk - second.recalculated_total_risk_usdt)
        self.assertLessEqual(expected_risk, plan.total_risk_budget_usdt)
        self.assertNotAlmostEqual(
            third.recalculated_total_risk_usdt,
            sum(batch.max_risk_usdt for batch in plan.batches),
        )

    def test_fourth_batch_plan_and_fourth_request_are_forbidden(self):
        with self.assertRaises(ValueError):
            make_batch_plan(
                max_batches=4,
                batches=tuple(
                    model.PlannedBatch(number, 20.0, 0.5)
                    for number in range(1, 5)
                ),
            )
        plan, _, second = self.build_three_batch_state()
        third = model.evaluate_batch_entry(
            plan,
            second.state_after,
            make_entry_request(
                batch_number=3,
                evidence_id='evidence-3',
                fill_price=102.0,
                mark_price=102.0,
                quantity=0.2,
                stop_price=98.5,
            ),
        )
        fourth = model.evaluate_batch_entry(
            plan,
            third.state_after,
            make_entry_request(
                batch_number=4,
                evidence_id='evidence-4',
                fill_price=103.0,
                mark_price=103.0,
                quantity=0.1,
                stop_price=99.0,
            ),
        )
        self.assertFalse(fourth.allowed)
        self.assertIn('maximum_three_batches', fourth.reasons)
        self.assertIsNone(fourth.state_after)

    def test_new_verified_evidence_and_sequence_are_required(self):
        plan, first, _ = self.build_three_batch_state()
        duplicate = model.evaluate_batch_entry(
            plan,
            first.state_after,
            make_entry_request(
                batch_number=2,
                evidence_id='evidence-1',
                fill_price=101.0,
                mark_price=101.0,
                quantity=0.25,
                stop_price=97.5,
            ),
        )
        self.assertFalse(duplicate.allowed)
        self.assertIn('evidence_not_new', duplicate.reasons)

        unverified = model.evaluate_batch_entry(
            plan,
            first.state_after,
            make_entry_request(
                batch_number=2,
                evidence_id='evidence-2',
                evidence_verified=False,
                fill_price=101.0,
                mark_price=101.0,
                quantity=0.25,
                stop_price=97.5,
            ),
        )
        self.assertFalse(unverified.allowed)
        self.assertIn('unverified_evidence', unverified.reasons)

        skipped = model.evaluate_batch_entry(
            plan,
            first.state_after,
            make_entry_request(
                batch_number=3,
                evidence_id='evidence-3',
                fill_price=102.0,
                mark_price=102.0,
                quantity=0.2,
                stop_price=98.5,
            ),
        )
        self.assertFalse(skipped.allowed)
        self.assertIn('batch_out_of_sequence', skipped.reasons)

    def test_no_averaging_down_no_loss_doubling_and_no_stop_widening(self):
        plan, first, _ = self.build_three_batch_state()
        averaging_down = model.evaluate_batch_entry(
            plan,
            first.state_after,
            make_entry_request(
                batch_number=2,
                evidence_id='evidence-2',
                fill_price=99.5,
                mark_price=99.0,
                quantity=0.25,
                stop_price=97.5,
            ),
        )
        self.assertFalse(averaging_down.allowed)
        self.assertTrue(averaging_down.averaging_down)
        self.assertIn('averaging_down_forbidden', averaging_down.reasons)
        self.assertIn('loss_doubling_forbidden', averaging_down.reasons)

        loss_doubling = model.evaluate_batch_entry(
            plan,
            first.state_after,
            make_entry_request(
                batch_number=2,
                evidence_id='evidence-2',
                fill_price=101.0,
                mark_price=99.0,
                quantity=0.25,
                stop_price=97.5,
            ),
        )
        self.assertFalse(loss_doubling.allowed)
        self.assertIn('loss_doubling_forbidden', loss_doubling.reasons)

        widened = model.evaluate_batch_entry(
            plan,
            first.state_after,
            make_entry_request(
                batch_number=2,
                evidence_id='evidence-2',
                fill_price=101.0,
                mark_price=101.0,
                quantity=0.25,
                stop_price=96.5,
            ),
        )
        self.assertFalse(widened.allowed)
        self.assertTrue(widened.stop_widened)
        self.assertIn('stop_widened', widened.reasons)

    def test_planned_notional_and_total_risk_limits_reject_oversize_batch(self):
        plan, first, second = self.build_three_batch_state()
        oversize_notional = model.evaluate_batch_entry(
            plan,
            first.state_after,
            make_entry_request(
                batch_number=2,
                evidence_id='evidence-2',
                fill_price=101.0,
                mark_price=101.0,
                quantity=0.5,
                stop_price=98.0,
            ),
        )
        self.assertFalse(oversize_notional.allowed)
        self.assertIn(
            'planned_batch_notional_exceeded',
            oversize_notional.reasons,
        )

        tight_plan = make_batch_plan(
            total_risk_budget_usdt=2.0,
            batches=(
                model.PlannedBatch(1, 60.0, 1.7),
                model.PlannedBatch(2, 40.0, 0.2),
                model.PlannedBatch(3, 30.0, 0.1),
            ),
        )
        self.assertAlmostEqual(first.recalculated_total_risk_usdt, 1.6)
        too_much = model.evaluate_batch_entry(
            tight_plan,
            first.state_after,
            make_entry_request(
                batch_number=2,
                evidence_id='evidence-2',
                fill_price=101.0,
                mark_price=101.0,
                quantity=0.25,
                stop_price=97.5,
            ),
        )
        self.assertFalse(too_much.allowed)
        self.assertIn('plan_total_risk_exceeded', too_much.reasons)
        self.assertIsNotNone(second.state_after)

    def test_partial_take_profit_and_derisk_reduce_only_open_risk(self):
        _, _, second = self.build_three_batch_state()
        state = second.state_after
        unreached = model.evaluate_partial_exit(
            state,
            model.PartialExitRequest(
                fraction=0.25,
                current_price=103.0,
                reason='partial_take_profit',
                target_price=105.0,
            ),
        )
        self.assertFalse(unreached.allowed)
        self.assertIn('take_profit_target_not_reached', unreached.reasons)

        full_take_profit = model.evaluate_partial_exit(
            state,
            model.PartialExitRequest(
                fraction=1.0,
                current_price=105.0,
                reason='partial_take_profit',
                target_price=105.0,
            ),
        )
        self.assertFalse(full_take_profit.allowed)
        self.assertIn(
            'partial_take_profit_must_be_partial',
            full_take_profit.reasons,
        )

        partial = model.evaluate_partial_exit(
            state,
            model.PartialExitRequest(
                fraction=0.4,
                current_price=105.0,
                reason='partial_take_profit',
                target_price=105.0,
            ),
        )
        self.assertTrue(partial.allowed)
        self.assertAlmostEqual(partial.remaining_quantity, state.quantity * 0.6)
        self.assertAlmostEqual(
            partial.state_after.planned_risk_usdt,
            state.planned_risk_usdt * 0.6,
        )
        self.assertEqual(partial.state_after.stop_price, state.stop_price)
        self.assertFalse(partial.stop_widened)
        expected_gross = (
            (105.0 - state.average_entry_price)
            * state.quantity
            * 0.4
        )
        self.assertAlmostEqual(partial.gross_realized_pnl_usdt, expected_gross)

        derisk = model.evaluate_partial_exit(
            partial.state_after,
            model.PartialExitRequest(
                fraction=0.25,
                current_price=95.0,
                reason='derisk',
            ),
        )
        self.assertTrue(derisk.allowed)
        self.assertFalse(derisk.stop_widened)

        closed = model.evaluate_partial_exit(
            derisk.state_after,
            model.PartialExitRequest(
                fraction=1.0,
                current_price=95.0,
                reason='close',
            ),
        )
        self.assertTrue(closed.allowed)
        self.assertTrue(closed.state_after.closed)
        self.assertEqual(closed.remaining_quantity, 0.0)
        self.assertEqual(closed.state_after.planned_risk_usdt, 0.0)


class RiskSizingTest(unittest.TestCase):
    def test_exact_risk_formula_and_lot_rounding(self):
        result = model.evaluate_risk_sizing(make_sizing_request())
        expected_requested = 1.0 / 0.022
        self.assertTrue(result.approved)
        self.assertAlmostEqual(
            result.formula_requested_notional_usdt,
            expected_requested,
        )
        self.assertAlmostEqual(result.raw_contracts, expected_requested / 100.0)
        self.assertAlmostEqual(result.rounded_contracts, 0.45)
        self.assertAlmostEqual(result.approved_notional_usdt, 45.0)
        self.assertAlmostEqual(result.planned_stop_risk_usdt, 0.99)
        self.assertAlmostEqual(result.gap_stress_loss_usdt, 0.99)
        self.assertLessEqual(result.planned_stop_risk_usdt, 1.0)
        self.assertLessEqual(result.gap_stress_loss_usdt, 1.0)
        self.assertEqual(result.reasons, ())

    def test_available_margin_buffer_and_depth_shrink_or_reject(self):
        margin_limited = model.evaluate_risk_sizing(
            make_sizing_request(
                available_margin_usdt=70.0,
                minimum_cash_buffer_usdt=60.0,
                top_level_depth_notional_usdt=20.0,
            )
        )
        self.assertTrue(margin_limited.approved)
        self.assertLessEqual(margin_limited.approved_notional_usdt, 10.0)
        self.assertIn('availableMargin', margin_limited.binding_constraints)
        self.assertIn('liquidityDepth', margin_limited.binding_constraints)
        self.assertGreaterEqual(margin_limited.cash_buffer_remaining_usdt, 60.0)

        depth_limited = model.evaluate_risk_sizing(
            make_sizing_request(
                top_level_depth_notional_usdt=15.0,
                max_depth_participation=0.5,
            )
        )
        self.assertTrue(depth_limited.approved)
        self.assertLessEqual(depth_limited.approved_notional_usdt, 7.5)
        self.assertIn('liquidityDepth', depth_limited.binding_constraints)

        exposure_limited = model.evaluate_risk_sizing(
            make_sizing_request(existing_gross_exposure_usdt=190.0)
        )
        self.assertTrue(exposure_limited.approved)
        self.assertLessEqual(exposure_limited.approved_notional_usdt, 10.0)
        self.assertIn('exposureHeadroom', exposure_limited.binding_constraints)

    def test_gap_stress_cap_is_enforced_without_upsizing(self):
        result = model.evaluate_risk_sizing(
            make_sizing_request(
                stop_rate=0.01,
                round_trip_cost_rate=0.002,
                gap_move_rate=0.05,
            )
        )
        expected_cap = 1.0 / 0.052
        self.assertTrue(result.approved)
        caps = dict(result.constraint_caps_usdt)
        self.assertAlmostEqual(caps['gapStress'], expected_cap)
        self.assertIn('gapStress', result.binding_constraints)
        self.assertLess(result.approved_notional_usdt, expected_cap)
        self.assertLessEqual(result.gap_stress_loss_usdt, 1.0)
        self.assertLessEqual(result.planned_stop_risk_usdt, 1.0)

    def test_below_minimum_fails_closed_instead_of_upsizing(self):
        result = model.evaluate_risk_sizing(
            make_sizing_request(
                allowed_loss_usdt=0.1,
                stop_rate=0.01,
                round_trip_cost_rate=0.0,
                price=1000.0,
                lot=1.0,
                minimum=1.0,
                gap_move_rate=0.01,
            )
        )
        self.assertFalse(result.approved)
        self.assertIn('below_minimum_order', result.reasons)
        self.assertEqual(result.approved_contracts, 0.0)
        self.assertEqual(result.approved_notional_usdt, 0.0)

    def test_available_margin_exhausted_and_invalid_alignment_fail_closed(self):
        exhausted = model.evaluate_risk_sizing(
            make_sizing_request(
                available_margin_usdt=59.0,
                minimum_cash_buffer_usdt=60.0,
            )
        )
        self.assertFalse(exhausted.approved)
        self.assertIn('below_minimum_order', exhausted.reasons)

        with self.assertRaises(ValueError):
            make_sizing_request(minimum=0.015, lot=0.01)
        with self.assertRaises(ValueError):
            make_sizing_request(gap_move_rate=0.0)


class RiskBudgetStudyTest(unittest.TestCase):
    def test_four_budgets_and_same_signal_net_and_drawdown(self):
        signals = (
            make_risk_signal(signal_id='gain', exit_price=104.0),
            make_risk_signal(signal_id='loss', exit_price=97.0),
            make_risk_signal(
                signal_id='short',
                side=-1,
                exit_price=99.0,
                entry_price=100.0,
            ),
        )
        study = model.run_risk_budget_comparison(signals)
        self.assertEqual(study.initial_capital_usdt, 200.0)
        self.assertEqual(
            tuple(scenario.risk_fraction for scenario in study.scenarios),
            model.RISK_BUDGET_FRACTIONS,
        )
        self.assertEqual(
            tuple(scenario.risk_budget_usdt for scenario in study.scenarios),
            (0.5, 1.0, 1.5, 2.0),
        )
        self.assertEqual(study.same_signals, ('gain', 'loss', 'short'))
        baseline = next(
            scenario for scenario in study.scenarios
            if scenario.risk_fraction == 0.005
        )
        net_deltas = dict(study.net_delta_vs_baseline_usdt)
        self.assertAlmostEqual(net_deltas[0.005], 0.0)
        for scenario in study.scenarios:
            self.assertEqual(scenario.trades_taken, 3)
            self.assertEqual(scenario.trades_skipped, 0)
            self.assertAlmostEqual(
                scenario.total_net_pnl_usdt,
                sum(trade.net_pnl_usdt for trade in scenario.trades),
            )
            self.assertGreater(scenario.max_drawdown_usdt, 0.0)
        self.assertGreater(
            study.scenarios[-1].total_net_pnl_usdt,
            baseline.total_net_pnl_usdt,
        )
        self.assertGreater(
            study.scenarios[-1].max_drawdown_usdt,
            baseline.max_drawdown_usdt,
        )

    def test_lot_minimum_can_skip_smaller_budget_on_same_signal_set(self):
        signal = make_risk_signal(
            signal_id='minimum-sensitive',
            exit_price=104.0,
            entry_price=30.0,
            lot=1.0,
            minimum=1.0,
        )
        study = model.run_risk_budget_comparison((signal,))
        self.assertFalse(study.scenarios[0].trades[0].taken)
        self.assertEqual(study.scenarios[0].trades[0].reason, 'below_minimum_order')
        for scenario in study.scenarios[1:]:
            self.assertTrue(scenario.trades[0].taken)
            self.assertGreater(scenario.trades[0].notional_usdt, 0.0)


class PortfolioLimitsTest(unittest.TestCase):
    def test_default_limits_are_exact_and_140_can_be_configured_stricter(self):
        limits = model.DEFAULT_PORTFOLIO_LIMITS
        self.assertEqual(limits.capital_usdt, 200.0)
        self.assertEqual(limits.trade_risk_usdt, 1.0)
        self.assertEqual(limits.total_risk_usdt, 4.0)
        self.assertEqual(limits.product_risk_usdt, 2.0)
        self.assertEqual(limits.correlated_group_risk_usdt, 2.0)
        self.assertEqual(limits.gross_exposure_usdt, 200.0)
        self.assertEqual(limits.minimum_cash_buffer_usdt, 60.0)
        stricter = model.PortfolioLimits(gross_exposure_usdt=140.0)
        self.assertEqual(stricter.gross_exposure_usdt, 140.0)
        with self.assertRaises(ValueError):
            model.PortfolioLimits(gross_exposure_usdt=200.01)
        with self.assertRaises(ValueError):
            model.PortfolioLimits(minimum_cash_buffer_usdt=59.99)

    def test_gross_net_and_cash_buffer_are_checked_separately(self):
        gross_net_positions = (
            make_portfolio_position(
                'long',
                symbol='BTC-USDT-SWAP',
                side=1,
                notional_usdt=100.0,
                planned_risk_usdt=1.0,
                leverage=1.0,
            ),
            make_portfolio_position(
                'short',
                symbol='ETH-USDT-SWAP',
                side=-1,
                notional_usdt=100.0,
                planned_risk_usdt=1.0,
                leverage=1.0,
            ),
        )
        levered = model.evaluate_portfolio(
            tuple(
                model.PortfolioPosition(
                    instance_id=position.instance_id,
                    symbol=position.symbol,
                    side=position.side,
                    notional_usdt=position.notional_usdt,
                    planned_risk_usdt=position.planned_risk_usdt,
                    leverage=2.0,
                )
                for position in gross_net_positions
            )
        )
        self.assertTrue(levered.valid)
        self.assertAlmostEqual(levered.metrics.gross_exposure_usdt, 200.0)
        self.assertAlmostEqual(levered.metrics.absolute_net_exposure_usdt, 0.0)
        self.assertAlmostEqual(levered.metrics.gross_margin_used_usdt, 100.0)
        self.assertAlmostEqual(levered.metrics.available_cash_buffer_usdt, 100.0)

        unlevered = model.evaluate_portfolio(gross_net_positions)
        self.assertFalse(unlevered.valid)
        self.assertEqual(
            tuple(violation.code for violation in unlevered.violations),
            ('cash_buffer',),
        )
        self.assertAlmostEqual(unlevered.metrics.available_cash_buffer_usdt, 0.0)

        overlapping = model.evaluate_portfolio((
            make_portfolio_position(
                'long-101',
                notional_usdt=101.0,
                planned_risk_usdt=0.5,
                leverage=2.0,
            ),
            make_portfolio_position(
                'short-101',
                symbol='ETH-USDT-SWAP',
                side=-1,
                notional_usdt=101.0,
                planned_risk_usdt=0.5,
                leverage=2.0,
            ),
        ))
        self.assertFalse(overlapping.valid)
        self.assertIn(
            'gross_exposure',
            {violation.code for violation in overlapping.violations},
        )

    def test_exact_risk_product_group_total_and_trade_boundaries(self):
        exact_four = (
            make_portfolio_position(
                'btc', symbol='BTC-USDT-SWAP', notional_usdt=50.0,
                planned_risk_usdt=1.0, leverage=2.0,
            ),
            make_portfolio_position(
                'eth', symbol='ETH-USDT-SWAP', notional_usdt=50.0,
                planned_risk_usdt=1.0, leverage=2.0,
            ),
            make_portfolio_position(
                'xau', symbol='XAU-USDT-SWAP', notional_usdt=50.0,
                planned_risk_usdt=1.0, leverage=2.0,
            ),
            make_portfolio_position(
                'qqq', symbol='QQQ-USDT-SWAP', notional_usdt=50.0,
                planned_risk_usdt=1.0, leverage=2.0,
            ),
        )
        evaluation = model.evaluate_portfolio(exact_four)
        self.assertTrue(evaluation.valid)
        self.assertAlmostEqual(evaluation.metrics.total_planned_risk_usdt, 4.0)
        self.assertAlmostEqual(evaluation.metrics.gross_exposure_usdt, 200.0)

        over_total = model.evaluate_portfolio(
            exact_four + (
                make_portfolio_position(
                    'spy-extra',
                    symbol='SPY-USDT-SWAP',
                    notional_usdt=1.0,
                    planned_risk_usdt=0.1,
                    leverage=2.0,
                ),
            )
        )
        self.assertIn(
            'total_risk',
            {violation.code for violation in over_total.violations},
        )

        over_product = model.evaluate_portfolio((
            make_portfolio_position(
                'btc-1', notional_usdt=20.0,
                planned_risk_usdt=0.7, leverage=2.0,
            ),
            make_portfolio_position(
                'btc-2', notional_usdt=20.0,
                planned_risk_usdt=0.7, leverage=2.0,
            ),
            make_portfolio_position(
                'btc-3', notional_usdt=20.0,
                planned_risk_usdt=0.7, leverage=2.0,
            ),
        ))
        self.assertEqual(
            [violation.code for violation in over_product.violations],
            ['product_risk'],
        )

        correlated_exact = model.evaluate_portfolio((
            make_portfolio_position(
                'qqq', symbol='QQQ', notional_usdt=50.0,
                planned_risk_usdt=1.0, leverage=2.0,
            ),
            make_portfolio_position(
                'spy', symbol='SPY', notional_usdt=50.0,
                planned_risk_usdt=1.0, leverage=2.0,
            ),
        ))
        self.assertTrue(correlated_exact.valid)
        self.assertAlmostEqual(
            dict(correlated_exact.metrics.correlated_group_risk_usdt)['QQQ|SPY'],
            2.0,
        )
        correlated_base = (
            model.PortfolioPosition(
                instance_id='qqq-base',
                symbol='QQQ',
                side=1,
                notional_usdt=50.0,
                planned_risk_usdt=1.0,
                leverage=2.0,
            ),
            model.PortfolioPosition(
                instance_id='spy-base',
                symbol='SPY',
                side=1,
                notional_usdt=50.0,
                planned_risk_usdt=1.0,
                leverage=2.0,
            ),
        )
        over_group = model.evaluate_portfolio_admission(
            make_portfolio_position(
                'qqq-2', symbol='QQQ', notional_usdt=20.0,
                planned_risk_usdt=0.1, leverage=2.0,
            ),
            correlated_base,
        )
        self.assertFalse(over_group.allowed)
        self.assertIn(
            'correlated_group_risk',
            over_group.binding_constraints,
        )

        over_trade = model.evaluate_portfolio((
            make_portfolio_position(planned_risk_usdt=1.01),
        ))
        self.assertEqual(
            [violation.code for violation in over_trade.violations],
            ['trade_risk'],
        )

    def test_optional_net_limit_and_stricter_gross_limit(self):
        net_limited = model.PortfolioLimits(
            gross_exposure_usdt=140.0,
            net_exposure_usdt=10.0,
        )
        positions = (
            make_portfolio_position(
                'long', notional_usdt=60.0,
                planned_risk_usdt=0.5, leverage=2.0,
            ),
            make_portfolio_position(
                'short', symbol='ETH-USDT-SWAP', side=-1,
                notional_usdt=60.0, planned_risk_usdt=0.5, leverage=2.0,
            ),
            make_portfolio_position(
                'long-enough', symbol='XAU-USDT-SWAP',
                notional_usdt=20.0, planned_risk_usdt=0.5, leverage=2.0,
            ),
        )
        result = model.evaluate_portfolio(positions, limits=net_limited)
        self.assertFalse(result.valid)
        self.assertEqual(
            [violation.code for violation in result.violations],
            ['net_exposure'],
        )
        self.assertAlmostEqual(result.metrics.absolute_net_exposure_usdt, 20.0)

        at_140 = model.evaluate_portfolio((
            make_portfolio_position(
                'strict-gross',
                notional_usdt=140.0,
                planned_risk_usdt=0.5,
                leverage=1.0,
            ),
        ), limits=model.PortfolioLimits(gross_exposure_usdt=140.0))
        self.assertTrue(at_140.valid)

    def test_invalid_existing_portfolio_and_duplicate_instance_fail_closed(self):
        invalid_existing = (
            make_portfolio_position(
                'bad',
                planned_risk_usdt=1.2,
            ),
        )
        admission = model.evaluate_portfolio_admission(
            make_portfolio_position('new'),
            invalid_existing,
        )
        self.assertFalse(admission.allowed)
        self.assertIn('existing_portfolio_invalid', admission.reasons)
        self.assertIn('trade_risk', admission.reasons)

        duplicate = model.evaluate_portfolio_admission(
            make_portfolio_position('same'),
            (make_portfolio_position('same'),),
        )
        self.assertFalse(duplicate.allowed)
        self.assertEqual(duplicate.reasons, ('duplicate_instance',))

    def test_portfolio_evaluation_is_permutation_invariant(self):
        positions = (
            make_portfolio_position(
                'btc', symbol='BTC-USDT-SWAP', notional_usdt=40.0,
                planned_risk_usdt=0.8, leverage=2.0,
            ),
            make_portfolio_position(
                'eth', symbol='ETH-USDT-SWAP', side=-1,
                notional_usdt=35.0, planned_risk_usdt=0.6, leverage=2.0,
            ),
            make_portfolio_position(
                'qqq', symbol='QQQ-USDT-SWAP', notional_usdt=30.0,
                planned_risk_usdt=0.4, leverage=2.0,
            ),
        )
        results = [
            model.evaluate_portfolio(order)
            for order in itertools.permutations(positions)
        ]
        self.assertTrue(all(result == results[0] for result in results))


class CircuitBreakerTest(unittest.TestCase):
    def test_exact_daily_weekly_drawdown_thresholds(self):
        below_daily = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                equity_usdt=197.01,
                day_start_equity_usdt=200.0,
                week_start_equity_usdt=197.01,
                peak_equity_usdt=197.01,
            )
        )
        self.assertEqual(below_daily.level, model.CircuitLevel.NORMAL)
        self.assertTrue(below_daily.allow_new_risk)

        daily = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                equity_usdt=197.0,
                day_start_equity_usdt=200.0,
                week_start_equity_usdt=197.0,
                peak_equity_usdt=197.0,
            )
        )
        self.assertEqual(daily.level, model.CircuitLevel.DAILY_PAUSED)
        self.assertFalse(daily.allow_new_risk)
        self.assertTrue(daily.allow_reduce)
        self.assertTrue(daily.allow_close)
        self.assertAlmostEqual(daily.daily_loss_pct, 1.5)

        weekly = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                equity_usdt=194.0,
                day_start_equity_usdt=194.0,
                week_start_equity_usdt=200.0,
                peak_equity_usdt=194.0,
            )
        )
        self.assertEqual(weekly.level, model.CircuitLevel.WEEKLY_PAUSED)
        self.assertFalse(weekly.allow_new_risk)
        self.assertAlmostEqual(weekly.weekly_loss_pct, 3.0)

        reduced = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                equity_usdt=190.0,
                day_start_equity_usdt=190.0,
                week_start_equity_usdt=190.0,
                peak_equity_usdt=200.0,
            )
        )
        self.assertEqual(reduced.level, model.CircuitLevel.RISK_REDUCED)
        self.assertTrue(reduced.allow_new_risk)
        self.assertEqual(reduced.risk_multiplier, 0.5)
        self.assertAlmostEqual(reduced.drawdown_pct, 5.0)

        halted = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                equity_usdt=184.0,
                day_start_equity_usdt=184.0,
                week_start_equity_usdt=184.0,
                peak_equity_usdt=200.0,
            )
        )
        self.assertEqual(halted.level, model.CircuitLevel.OPEN_HALTED)
        self.assertFalse(halted.allow_new_risk)
        self.assertAlmostEqual(halted.drawdown_pct, 8.0)

        protected = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                equity_usdt=180.0,
                day_start_equity_usdt=180.0,
                week_start_equity_usdt=180.0,
                peak_equity_usdt=200.0,
            )
        )
        self.assertEqual(protected.level, model.CircuitLevel.PROTECTED)
        self.assertTrue(protected.latched)
        self.assertTrue(protected.manual_reset_required)
        self.assertAlmostEqual(protected.drawdown_pct, 10.0)

    def test_every_operational_fault_blocks_new_risk_and_allows_reduction(self):
        self.assertEqual(len(model.OPERATIONAL_FAULTS), 8)
        self.assertEqual(
            model.SEVERE_OPERATIONAL_FAULTS,
            frozenset({
                model.OperationalFault.BALANCE_MISMATCH,
                model.OperationalFault.POSITION_MISMATCH,
                model.OperationalFault.EXTERNAL_LEVERAGE_CHANGE,
                model.OperationalFault.DUPLICATE_ORDER,
                model.OperationalFault.EXTREME_SLIPPAGE,
                model.OperationalFault.INSUFFICIENT_MARGIN,
            }),
        )
        for fault in model.OperationalFault:
            with self.subTest(fault=fault):
                decision = model.evaluate_circuit_breaker(
                    make_circuit_metrics(operational_faults=(fault,))
                )
                self.assertEqual(decision.level, model.CircuitLevel.PROTECTED)
                self.assertFalse(decision.allow_new_risk)
                self.assertTrue(decision.allow_reduce)
                self.assertTrue(decision.allow_close)
                self.assertTrue(decision.reduce_only_mode)
                self.assertTrue(decision.manual_review_required)
                self.assertIn(f'operational_fault:{fault.value}', decision.reasons)
                self.assertEqual(
                    decision.manual_reset_required,
                    fault in model.SEVERE_OPERATIONAL_FAULTS,
                )

    def test_severe_latch_requires_manual_reset_and_cannot_be_cleared_by_time(self):
        latched = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                operational_faults=(model.OperationalFault.BALANCE_MISMATCH,)
            )
        )
        self.assertTrue(latched.latched)

        still_latched = model.evaluate_circuit_breaker(
            make_circuit_metrics(),
            previous=latched,
        )
        self.assertEqual(still_latched.level, model.CircuitLevel.PROTECTED)
        self.assertTrue(still_latched.latched)
        self.assertFalse(still_latched.manual_reset_performed)
        self.assertIn('manual_reset_latch', still_latched.reasons)

        missing_reference = model.evaluate_circuit_breaker(
            make_circuit_metrics(manual_reset_approved=True),
            previous=latched,
        )
        self.assertTrue(missing_reference.latched)

        reset = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                manual_reset_approved=True,
                manual_reset_reference='manual-review-2026-12-17',
            ),
            previous=latched,
        )
        self.assertEqual(reset.level, model.CircuitLevel.NORMAL)
        self.assertFalse(reset.latched)
        self.assertTrue(reset.manual_reset_performed)
        self.assertTrue(reset.allow_new_risk)

    def test_ten_percent_protection_requires_recovery_and_manual_reset(self):
        protected = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                equity_usdt=180.0,
                day_start_equity_usdt=180.0,
                week_start_equity_usdt=180.0,
                peak_equity_usdt=200.0,
            )
        )
        reset_while_still_deep = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                equity_usdt=180.0,
                day_start_equity_usdt=180.0,
                week_start_equity_usdt=180.0,
                peak_equity_usdt=200.0,
                manual_reset_approved=True,
                manual_reset_reference='review-ref',
            ),
            previous=protected,
        )
        self.assertTrue(reset_while_still_deep.latched)

        recovered = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                equity_usdt=190.0,
                day_start_equity_usdt=190.0,
                week_start_equity_usdt=190.0,
                peak_equity_usdt=200.0,
                manual_reset_approved=True,
                manual_reset_reference='review-ref',
            ),
            previous=protected,
        )
        self.assertEqual(recovered.level, model.CircuitLevel.RISK_REDUCED)
        self.assertTrue(recovered.manual_reset_performed)
        self.assertTrue(recovered.allow_new_risk)
        self.assertEqual(recovered.risk_multiplier, 0.5)

    def test_transient_fault_recovers_only_after_fault_clears(self):
        faulted = model.evaluate_circuit_breaker(
            make_circuit_metrics(
                operational_faults=(model.OperationalFault.DISCONNECT,)
            )
        )
        self.assertTrue(faulted.manual_review_required)
        self.assertFalse(faulted.latched)
        recovered = model.evaluate_circuit_breaker(
            make_circuit_metrics(),
            previous=faulted,
        )
        self.assertEqual(recovered.level, model.CircuitLevel.NORMAL)
        self.assertTrue(recovered.transitioned)
        self.assertTrue(recovered.allow_new_risk)


def make_exit_bar(
    time=4,
    *,
    open_price=100.0,
    high=101.0,
    low=99.5,
    close=100.5,
    atr=1.0,
    support=99.0,
    resistance=102.0,
    regime='bull',
    signal_strength=0.9,
    funding_cost_rate=0.001,
):
    return model.ExitBar(
        time=time,
        open=open_price,
        high=high,
        low=low,
        close=close,
        atr=atr,
        support=support,
        resistance=resistance,
        regime=regime,
        signal_strength=signal_strength,
        funding_cost_rate=funding_cost_rate,
    )


def make_exit_trade(**overrides):
    default_bars = (
        make_exit_bar(
            4,
            open_price=100.0,
            high=101.0,
            low=99.5,
            close=100.5,
            atr=1.0,
            support=99.5,
            resistance=102.0,
            regime='bull',
            signal_strength=0.9,
        ),
        make_exit_bar(
            8,
            open_price=100.5,
            high=103.0,
            low=100.2,
            close=102.0,
            atr=0.5,
            support=101.0,
            resistance=104.0,
            regime='bull',
            signal_strength=0.8,
        ),
        make_exit_bar(
            12,
            open_price=102.0,
            high=103.5,
            low=99.8,
            close=100.0,
            atr=0.5,
            support=100.5,
            resistance=104.0,
            regime='bear',
            signal_strength=0.1,
        ),
    )
    values = {
        'trade_id': 'exit-trade-1',
        'symbol': 'BTC',
        'side': 1,
        'entry_time': 0,
        'entry_price': 100.0,
        'stop_price': 95.0,
        'notional_usdt': 100.0,
        'round_trip_cost_rate_per_side': 0.001,
        'entry_regime': 'bull',
        'bars': default_bars,
        'atr_stop_multiple': 1.5,
        'trailing_activation_rate': 0.03,
        'trailing_distance_rate': 0.02,
        'partial_take_profits': (
            model.PartialTakeProfit(102.0, 0.5),
            model.PartialTakeProfit(103.0, 0.25),
        ),
        'time_exit_bars': 2,
        'signal_decay_threshold': 0.2,
    }
    values.update(overrides)
    return model.ExitTrade(**values)


class DynamicExitTest(unittest.TestCase):
    def test_eight_exit_families_share_entry_sizing_cost_and_funding(self):
        self.assertEqual(
            model.EXIT_FAMILIES,
            (
                'fixed_stop',
                'atr_stop',
                'support_resistance_failure',
                'trailing_take_profit',
                'partial_take_profit',
                'time_exit',
                'market_regime_change',
                'signal_decay',
            ),
        )
        comparison = model.compare_exit_families((make_exit_trade(),))
        self.assertEqual(len(comparison.variants), 8)
        self.assertEqual(comparison.baseline_family, model.ExitFamily.FIXED_STOP)
        self.assertTrue(comparison.same_entries)
        self.assertTrue(comparison.same_sizing)
        self.assertTrue(comparison.same_cost_model)
        self.assertTrue(comparison.same_funding_schedule)
        results = {
            result.family: result for result in comparison.variants
        }
        self.assertEqual(
            results[model.ExitFamily.FIXED_STOP].trades[0].exit_reason,
            'end_of_data',
        )
        self.assertEqual(
            results[model.ExitFamily.ATR_STOP].trades[0].exit_reason,
            'stop_loss',
        )
        self.assertAlmostEqual(
            results[model.ExitFamily.ATR_STOP].trades[0].exit_price,
            101.25,
        )
        self.assertEqual(
            results[model.ExitFamily.SUPPORT_RESISTANCE_FAILURE]
            .trades[0].exit_reason,
            'support_failure',
        )
        self.assertEqual(
            results[model.ExitFamily.TRAILING_TAKE_PROFIT]
            .trades[0].exit_reason,
            'stop_loss',
        )
        partial_result = results[model.ExitFamily.PARTIAL_TAKE_PROFIT].trades[0]
        partial_fills = [
            fill for fill in partial_result.fills
            if fill.reason == 'partial_take_profit'
        ]
        self.assertEqual(len(partial_fills), 2)
        self.assertAlmostEqual(
            sum(fill.quantity for fill in partial_fills),
            0.75,
        )
        self.assertEqual(
            results[model.ExitFamily.TIME_EXIT].trades[0].exit_reason,
            'time_exit',
        )
        self.assertEqual(
            results[model.ExitFamily.MARKET_REGIME_CHANGE]
            .trades[0].exit_reason,
            'market_regime_change',
        )
        self.assertEqual(
            results[model.ExitFamily.SIGNAL_DECAY].trades[0].exit_reason,
            'signal_decay',
        )
        for result in comparison.variants:
            self.assertEqual(result.trade_count, 1)
            self.assertAlmostEqual(result.entry_cost_usdt, 0.1)
            self.assertAlmostEqual(result.trades[0].initial_notional_usdt, 100.0)
            self.assertFalse(result.trades[0].stop_widened)

        fixed = results[model.ExitFamily.FIXED_STOP]
        self.assertAlmostEqual(fixed.gross_pnl_usdt, 0.0)
        self.assertAlmostEqual(fixed.entry_cost_usdt, 0.1)
        self.assertAlmostEqual(fixed.exit_cost_usdt, 0.1)
        self.assertAlmostEqual(fixed.funding_cost_usdt, 0.3)
        self.assertAlmostEqual(fixed.net_pnl_usdt, -0.5)
        comparisons = {
            item.family: item for item in comparison.comparisons
        }
        self.assertAlmostEqual(
            comparisons[model.ExitFamily.FIXED_STOP].delta_net_pnl_usdt,
            0.0,
        )
        self.assertGreater(
            comparisons[model.ExitFamily.TIME_EXIT].delta_net_pnl_usdt,
            0.0,
        )

    def test_partial_take_profit_is_net_of_incremental_exit_cost_and_funding(self):
        comparison = model.compare_exit_families(
            (make_exit_trade(),),
            families=(model.ExitFamily.FIXED_STOP, model.ExitFamily.PARTIAL_TAKE_PROFIT),
        )
        partial = next(
            result for result in comparison.variants
            if result.family is model.ExitFamily.PARTIAL_TAKE_PROFIT
        )
        self.assertAlmostEqual(partial.gross_pnl_usdt, 1.75)
        self.assertAlmostEqual(partial.entry_cost_usdt, 0.1)
        self.assertAlmostEqual(partial.exit_cost_usdt, 0.10175)
        self.assertAlmostEqual(partial.funding_cost_usdt, 0.225)
        self.assertAlmostEqual(partial.net_pnl_usdt, 1.32325)
        trade = partial.trades[0]
        self.assertEqual(
            [fill.reason for fill in trade.fills],
            [
                'partial_take_profit',
                'partial_take_profit',
                'end_of_data',
            ],
        )
        self.assertAlmostEqual(
            sum(fill.quantity for fill in trade.fills),
            1.0,
        )

    def test_short_side_stops_only_tighten_and_failures_mirror_long(self):
        bars = (
            make_exit_bar(
                4,
                open_price=100.0,
                high=100.5,
                low=99.0,
                close=99.5,
                atr=1.0,
                support=98.0,
                resistance=101.0,
                regime='bear',
                signal_strength=0.9,
            ),
            make_exit_bar(
                8,
                open_price=99.5,
                high=100.0,
                low=97.0,
                close=98.0,
                atr=0.5,
                support=96.0,
                resistance=100.5,
                regime='bear',
                signal_strength=0.8,
            ),
            make_exit_bar(
                12,
                open_price=98.0,
                high=100.0,
                low=96.5,
                close=99.5,
                atr=0.5,
                support=96.0,
                resistance=99.0,
                regime='bull',
                signal_strength=0.1,
            ),
        )
        trade = make_exit_trade(
            trade_id='short-exit',
            side=-1,
            stop_price=105.0,
            entry_regime='bear',
            bars=bars,
            partial_take_profits=(
                model.PartialTakeProfit(98.0, 0.5),
                model.PartialTakeProfit(97.0, 0.25),
            ),
        )
        comparison = model.compare_exit_families((trade,))
        for variant in comparison.variants:
            history = variant.trades[0].stop_history
            stops = [record.stop_price for record in history]
            self.assertEqual(stops, sorted(stops, reverse=True))
            self.assertFalse(variant.trades[0].stop_widened)
        results = {variant.family: variant for variant in comparison.variants}
        self.assertEqual(
            results[model.ExitFamily.SUPPORT_RESISTANCE_FAILURE]
            .trades[0].exit_reason,
            'resistance_failure',
        )
        self.assertEqual(
            results[model.ExitFamily.PARTIAL_TAKE_PROFIT]
            .trades[0].fills[0].reason,
            'partial_take_profit',
        )

    def test_stops_never_widen_even_when_atr_or_trailing_rule_suggests_it(self):
        widening_bars = (
            make_exit_bar(
                4,
                open_price=100.0,
                high=101.0,
                low=99.5,
                close=100.0,
                atr=10.0,
                support=98.0,
                resistance=101.5,
                signal_strength=0.9,
                funding_cost_rate=0.0,
            ),
            make_exit_bar(
                8,
                open_price=100.0,
                high=101.0,
                low=99.5,
                close=100.0,
                atr=10.0,
                support=98.0,
                resistance=101.5,
                signal_strength=0.9,
                funding_cost_rate=0.0,
            ),
        )
        atr_trade = make_exit_trade(
            stop_price=90.0,
            bars=widening_bars,
            trailing_activation_rate=0.001,
            trailing_distance_rate=0.2,
        )
        atr_comparison = model.compare_exit_families((atr_trade,))
        atr_result = next(
            result for result in atr_comparison.variants
            if result.family is model.ExitFamily.ATR_STOP
        )
        self.assertGreater(atr_result.trades[0].stop_widening_blocked_count, 0)
        self.assertFalse(atr_result.trades[0].stop_widened)
        self.assertEqual(atr_result.trades[0].final_stop_price, 90.0)
        self.assertEqual(len(atr_result.trades[0].stop_history), 1)

        trailing_trade = make_exit_trade(
            stop_price=90.0,
            bars=(
                make_exit_bar(
                    4,
                    open_price=100.0,
                    high=101.0,
                    low=99.5,
                    close=100.0,
                    atr=1.0,
                    support=98.0,
                    resistance=101.5,
                    signal_strength=0.9,
                    funding_cost_rate=0.0,
                ),
                make_exit_bar(
                    8,
                    open_price=100.0,
                    high=101.0,
                    low=99.5,
                    close=100.0,
                    atr=1.0,
                    support=98.0,
                    resistance=101.5,
                    signal_strength=0.9,
                    funding_cost_rate=0.0,
                ),
            ),
            trailing_activation_rate=0.001,
            trailing_distance_rate=0.2,
        )
        trailing_result = model.compare_exit_families(
            (trailing_trade,),
            families=(
                model.ExitFamily.FIXED_STOP,
                model.ExitFamily.TRAILING_TAKE_PROFIT,
            ),
        ).variants[1].trades[0]
        self.assertGreater(trailing_result.stop_widening_blocked_count, 0)
        self.assertEqual(trailing_result.final_stop_price, 90.0)
        self.assertFalse(trailing_result.stop_widened)

    def test_future_bars_are_not_used_after_an_exit_is_already_caused(self):
        first_two = (
            make_exit_bar(
                4,
                open_price=100.0,
                high=101.0,
                low=99.0,
                close=100.0,
                support=98.0,
                resistance=102.0,
            ),
            make_exit_bar(
                8,
                open_price=100.0,
                high=100.5,
                low=94.0,
                close=95.0,
                support=93.0,
                resistance=101.0,
            ),
        )
        future_a = make_exit_bar(
            12,
            open_price=95.0,
            high=130.0,
            low=90.0,
            close=125.0,
            support=89.0,
            resistance=131.0,
            regime='other',
            signal_strength=0.0,
        )
        future_b = make_exit_bar(
            12,
            open_price=95.0,
            high=97.0,
            low=50.0,
            close=60.0,
            support=49.0,
            resistance=98.0,
            regime='other',
            signal_strength=0.0,
        )
        trade_a = make_exit_trade(
            trade_id='causal',
            bars=first_two + (future_a,),
        )
        trade_b = make_exit_trade(
            trade_id='causal',
            bars=first_two + (future_b,),
        )
        comparison_a = model.compare_exit_families((trade_a,))
        comparison_b = model.compare_exit_families((trade_b,))
        self.assertEqual(comparison_a.variants, comparison_b.variants)
        for variant in comparison_a.variants:
            self.assertEqual(variant.trades[0].exit_time, 8)

    def test_gap_stop_uses_open_not_stop_and_inputs_fail_closed(self):
        gap_trade = make_exit_trade(
            stop_price=95.0,
            bars=(
                make_exit_bar(
                    4,
                    open_price=94.0,
                    high=96.0,
                    low=93.0,
                    close=95.0,
                    support=92.0,
                    resistance=97.0,
                    funding_cost_rate=0.0,
                ),
            ),
        )
        fixed = model.compare_exit_families(
            (gap_trade,),
            families=(model.ExitFamily.FIXED_STOP,),
        ).variants[0].trades[0]
        self.assertEqual(fixed.exit_reason, 'gap_stop')
        self.assertEqual(fixed.exit_price, 94.0)
        self.assertAlmostEqual(fixed.gross_pnl_usdt, -6.0)

        with self.assertRaises(ValueError):
            make_exit_trade(
                bars=(make_exit_bar(0),),
            )
        with self.assertRaises(ValueError):
            model.compare_exit_families(())
        with self.assertRaises(ValueError):
            model.compare_exit_families(
                (gap_trade,),
                families=(model.ExitFamily.ATR_STOP,),
            )


def make_opportunity(**overrides):
    values = {
        'opportunity_id': 'opportunity-1',
        'strategy_id': 'strategy-1',
        'signal_id': 'signal-1',
        'instance_id': 'instance-1',
        'symbol': 'BTC',
        'side': 1,
        'notional_usdt': 100.0,
        'planned_risk_usdt': 0.5,
        'leverage': 1.0,
        'expected_net_usdt': 10.0,
        'uncertainty_usdt': 0.5,
        'holding_hours': 4.0,
        'correlation': 0.1,
        'liquidity': 0.9,
        'reliability': 0.8,
        'estimated_execution_cost_usdt': 0.2,
        'market_regime': 'trend',
        'regime_fit': 1.0,
        'executable': True,
        'evidence_verified': True,
        'data_fresh': True,
        'evidence_id': 'evidence-1',
        'opposite_independent_evidence': None,
    }
    values.update(overrides)
    return model.TradeOpportunity(**values)


class OpportunityQueueTest(unittest.TestCase):
    def test_incremental_account_value_uses_all_competition_inputs(self):
        opportunity = make_opportunity()
        decision = model.rank_opportunity_queue(
            (opportunity,),
            current_regime='trend',
        )
        self.assertEqual(len(decision.selected), 1)
        record = decision.selected[0]
        risk_adjusted = 10.0 - 0.5
        opportunity_cost = 100.0 * 0.05 * 4.0 / (365.0 * 24.0)
        correlation_charge = 0.25 * 0.1 * 0.5
        expected_value = (
            risk_adjusted - opportunity_cost - correlation_charge
        )
        self.assertAlmostEqual(
            record.incremental_account_value_usdt,
            expected_value,
        )
        self.assertAlmostEqual(record.risk_adjusted_expected_net_usdt, 9.5)
        self.assertGreater(record.round3_score, 0.0)
        self.assertEqual(record.reasons[0], 'positive_incremental_account_value')
        self.assertTrue(decision.final_portfolio.valid)

        worse = make_opportunity(
            opportunity_id='opportunity-worse',
            strategy_id='strategy-2',
            signal_id='signal-2',
            instance_id='instance-2',
            notional_usdt=20.0,
            expected_net_usdt=9.9,
            uncertainty_usdt=0.8,
            correlation=0.9,
            regime_fit=0.0,
            evidence_id='evidence-2',
        )
        ranked = model.rank_opportunity_queue(
            (worse, opportunity),
            current_regime='trend',
        )
        self.assertEqual(
            [record.opportunity_id for record in ranked.selected],
            ['opportunity-1', 'opportunity-worse'],
        )

    def test_permutation_invariant_selection_and_displacement_reasons(self):
        low = make_opportunity(
            opportunity_id='low',
            strategy_id='strategy-low',
            signal_id='signal-low',
            instance_id='instance-low',
            expected_net_usdt=10.0,
            evidence_id='evidence-low',
        )
        high = make_opportunity(
            opportunity_id='high',
            strategy_id='strategy-high',
            signal_id='signal-high',
            instance_id='instance-high',
            expected_net_usdt=20.0,
            evidence_id='evidence-high',
        )
        results = [
            model.rank_opportunity_queue(order, current_regime='trend')
            for order in itertools.permutations((low, high))
        ]
        for result in results[1:]:
            self.assertEqual(result.selected, results[0].selected)
            self.assertEqual(result.displaced, results[0].displaced)
            self.assertEqual(result.rejected, results[0].rejected)
            self.assertEqual(
                result.final_portfolio,
                results[0].final_portfolio,
            )
        selected = results[0].selected
        displaced = results[0].displaced
        rejected = results[0].rejected
        self.assertEqual([record.opportunity_id for record in selected], ['high'])
        self.assertEqual([record.opportunity_id for record in displaced], ['low'])
        self.assertEqual(rejected, ())
        self.assertIn('cash_buffer', displaced[0].binding_constraints)
        self.assertEqual(displaced[0].displaced_by, ('high',))
        self.assertEqual(displaced[0].competing_selected_ids, ('high',))
        self.assertEqual(displaced[0].rank, 2)
        self.assertEqual(results[0].final_portfolio.metrics.gross_exposure_usdt, 100.0)

    def test_candidates_are_rejected_for_unexecutable_unverified_and_bad_edge(self):
        cases = (
            ({'executable': False}, 'not_executable'),
            ({'data_fresh': False}, 'data_not_fresh'),
            ({'evidence_verified': False}, 'evidence_unverified'),
            ({'expected_net_usdt': 0.0}, 'expected_net_not_positive'),
            ({'uncertainty_usdt': 10.0}, 'risk_adjusted_expected_net_not_positive'),
            ({'expected_net_usdt': 0.15, 'uncertainty_usdt': 0.14}, 'incremental_account_value_not_positive'),
        )
        for index, (overrides, reason) in enumerate(cases):
            with self.subTest(reason=reason):
                candidate = make_opportunity(
                    opportunity_id=f'bad-{index}',
                    strategy_id=f'bad-strategy-{index}',
                    signal_id=f'bad-signal-{index}',
                    instance_id=f'bad-instance-{index}',
                    evidence_id=f'bad-evidence-{index}',
                    **overrides,
                )
                decision = model.rank_opportunity_queue((candidate,))
                self.assertEqual(decision.selected, ())
                self.assertEqual(len(decision.rejected), 1)
                self.assertIn(reason, decision.rejected[0].reasons)

    def test_duplicate_signal_instance_evidence_and_leverage_conflict(self):
        duplicates = (
            make_opportunity(
                opportunity_id='dup-a',
                strategy_id='strategy-a',
                signal_id='shared-signal',
                instance_id='instance-a',
                evidence_id='evidence-a',
            ),
            make_opportunity(
                opportunity_id='dup-b',
                strategy_id='strategy-b',
                signal_id='shared-signal',
                instance_id='instance-b',
                evidence_id='evidence-b',
            ),
        )
        duplicate_decision = model.rank_opportunity_queue(duplicates)
        self.assertEqual(duplicate_decision.selected, ())
        self.assertEqual(len(duplicate_decision.rejected), 2)
        for record in duplicate_decision.rejected:
            self.assertIn('duplicate_signal', record.reasons)
        reordered = model.rank_opportunity_queue(tuple(reversed(duplicates)))
        self.assertEqual(duplicate_decision.rejected, reordered.rejected)

        same_id = (
            make_opportunity(
                opportunity_id='same-id',
                strategy_id='strategy-id-a',
                signal_id='signal-id-a',
                instance_id='instance-id-a',
                evidence_id='evidence-id-a',
                expected_net_usdt=11.0,
            ),
            make_opportunity(
                opportunity_id='same-id',
                strategy_id='strategy-id-b',
                signal_id='signal-id-b',
                instance_id='instance-id-b',
                evidence_id='evidence-id-b',
                expected_net_usdt=7.0,
            ),
        )
        same_id_forward = model.rank_opportunity_queue(same_id)
        same_id_reverse = model.rank_opportunity_queue(
            tuple(reversed(same_id))
        )
        self.assertEqual(
            same_id_forward.rejected,
            same_id_reverse.rejected,
        )
        self.assertTrue(all(
            'duplicate_opportunity_id' in record.reasons
            for record in same_id_forward.rejected
        ))

        existing = (
            model.PortfolioPosition(
                instance_id='existing-btc',
                symbol='BTC',
                side=1,
                notional_usdt=20.0,
                planned_risk_usdt=0.2,
                leverage=2.0,
            ),
        )
        mismatch = make_opportunity(
            notional_usdt=50.0,
            planned_risk_usdt=0.2,
            leverage=1.0,
        )
        mismatch_decision = model.rank_opportunity_queue(
            (mismatch,),
            existing_positions=existing,
        )
        self.assertIn(
            'product_leverage_inconsistent',
            mismatch_decision.rejected[0].reasons,
        )

        invalid_existing = (
            model.PortfolioPosition(
                instance_id='invalid-existing',
                symbol='ETH',
                side=1,
                notional_usdt=20.0,
                planned_risk_usdt=1.2,
                leverage=1.0,
            ),
        )
        invalid_decision = model.rank_opportunity_queue(
            (make_opportunity(symbol='BTC'),),
            existing_positions=invalid_existing,
        )
        self.assertIn(
            'existing_portfolio_invalid',
            invalid_decision.rejected[0].reasons,
        )

    def test_opposite_position_requires_independent_verified_expectancy(self):
        existing = (
            model.PortfolioPosition(
                instance_id='existing-short',
                symbol='BTC',
                side=-1,
                notional_usdt=20.0,
                planned_risk_usdt=0.2,
                leverage=1.0,
            ),
        )
        rejected = model.rank_opportunity_queue(
            (make_opportunity(),),
            existing_positions=existing,
            current_regime='trend',
        )
        self.assertIn(
            'opposite_position_requires_independent_evidence',
            rejected.rejected[0].reasons,
        )
        accepted = model.rank_opportunity_queue(
            (make_opportunity(opposite_independent_evidence=True),),
            existing_positions=existing,
            current_regime='trend',
        )
        self.assertEqual(len(accepted.selected), 1)
        self.assertTrue(accepted.final_portfolio.valid)

    def test_current_regime_authority_rejects_unknown_and_mismatched_entries(self):
        range_opportunity = make_opportunity(
            market_regime='range',
            regime_fit=1.0,
        )
        unknown = model.rank_opportunity_queue(
            (range_opportunity,),
            current_regime=None,
        )
        self.assertEqual(unknown.selected, ())
        self.assertIn(
            'current_regime_unknown',
            unknown.rejected[0].reasons,
        )
        self.assertEqual(
            unknown.rejected[0].binding_constraints,
            unknown.rejected[0].reasons,
        )

        mismatch = model.rank_opportunity_queue(
            (range_opportunity,),
            current_regime='trend',
        )
        self.assertEqual(mismatch.selected, ())
        self.assertIn(
            'market_regime_mismatch',
            mismatch.rejected[0].reasons,
        )
        aligned = model.rank_opportunity_queue(
            (range_opportunity,),
            current_regime='range',
        )
        self.assertEqual(len(aligned.selected), 1)
        self.assertGreater(
            aligned.selected[0].incremental_account_value_usdt,
            mismatch.rejected[0].incremental_account_value_usdt,
        )
        self.assertAlmostEqual(
            mismatch.rejected[0].incremental_account_value_usdt,
            (
                aligned.selected[0].incremental_account_value_usdt
                - 0.10 * range_opportunity.expected_net_usdt
            ),
        )

    def test_current_regime_and_fit_penalty_drive_ranking(self):
        fitted = make_opportunity(
            opportunity_id='fitted',
            strategy_id='strategy-fitted',
            signal_id='signal-fitted',
            instance_id='instance-fitted',
            evidence_id='evidence-fitted',
            notional_usdt=40.0,
            market_regime='trend',
            regime_fit=1.0,
        )
        mismatched_fit = make_opportunity(
            opportunity_id='poor-fit',
            strategy_id='strategy-poor-fit',
            signal_id='signal-poor-fit',
            instance_id='instance-poor-fit',
            evidence_id='evidence-poor-fit',
            notional_usdt=40.0,
            market_regime='trend',
            regime_fit=0.0,
        )
        decision = model.rank_opportunity_queue(
            (mismatched_fit, fitted),
            current_regime='trend',
        )
        self.assertEqual(
            [record.opportunity_id for record in decision.selected],
            ['fitted', 'poor-fit'],
        )
        self.assertAlmostEqual(
            decision.selected[0].incremental_account_value_usdt
            - decision.selected[1].incremental_account_value_usdt,
            1.0,
        )


def make_promotion_stage(
    stage,
    *,
    false_check=None,
    completed=True,
    evidence_id=None,
    metrics=None,
    details=None,
    drop_metric=None,
    drop_detail=None,
):
    checks = {
        check_name: check_name != false_check
        for check_name in model.PROMOTION_STAGE_CHECKS[stage]
    }
    default_metrics = {
        model.PromotionStage.L0: {
            'testablePredictionCount': 2.0,
        },
        model.PromotionStage.L1: {'benchmarkDeltaUsdt': 1.2},
        model.PromotionStage.L2: {
            'effectiveIndependentSamples': 80.0,
            'adjustedPValue': 0.02,
            'monthlyConcentrationPct': 35.0,
            'annualConcentrationPct': 70.0,
            'rollingOutOfSampleWindows': 4.0,
            'regimeCount': 4.0,
            'doubleCostNetPnlUsdt': 2.0,
            'removeBestNetPnlUsdt': 1.5,
            'requiredCapitalUsdt': 180.0,
            'minimumContractNotionalUsdt': 20.0,
        },
        model.PromotionStage.L3: {
            'prospectiveObservationCount': 20.0,
            'prospectiveTradingDays': 10.0,
            'prospectiveNetPnlUsdt': 2.0,
        },
        model.PromotionStage.L4: {
            'simulatedFillCount': 12.0,
            'reconciledTradeCount': 12.0,
            'reconciliationDifferenceUsdt': 0.001,
            'reconciliationToleranceUsdt': 0.01,
            'simulatedNetPnlUsdt': 15.0,
        },
        model.PromotionStage.L5: {
            'reviewedGateCount': 10.0,
            'reviewedEvidenceCount': 5.0,
            'openFindingCount': 0.0,
        },
    }.get(stage, {})
    if metrics:
        default_metrics = {**default_metrics, **metrics}
    if drop_metric is not None:
        default_metrics = {
            key: value for key, value in default_metrics.items()
            if key != drop_metric
        }
    if stage is model.PromotionStage.L1:
        default_metrics.setdefault('netPnlUsdt', 5.0)
        default_metrics.setdefault('costAdjustedReturnPct', 6.0)
        default_metrics.setdefault('sampleCount', 40.0)
    as_of_dates = {
        model.PromotionStage.L0: '2026-01-01',
        model.PromotionStage.L1: '2026-01-15',
        model.PromotionStage.L2: '2026-02-01',
        model.PromotionStage.L3: '2026-04-01',
        model.PromotionStage.L4: '2026-05-01',
        model.PromotionStage.L5: '2026-05-25',
    }
    default_details = {
        'asOfDate': as_of_dates[stage],
        'proofHash': hashlib.sha256(
            f'round4-proof-{stage.value}'.encode('utf-8')
        ).hexdigest(),
        'owner': 'round4-test',
    }
    if stage is model.PromotionStage.L3:
        default_details['freezeDate'] = '2026-02-15'
    if stage is model.PromotionStage.L5:
        default_details.update({
            'approvalDecision': 'approved',
            'evidenceBundleHash': hashlib.sha256(
                b'round4-evidence-bundle'
            ).hexdigest(),
            'reviewDate': '2026-05-25',
            'reviewProofHash': hashlib.sha256(
                b'round4-review-proof'
            ).hexdigest(),
            'reviewer': 'human-reviewer-1',
        })
    if details:
        default_details = {**default_details, **details}
    if drop_detail is not None:
        default_details = {
            key: value for key, value in default_details.items()
            if key != drop_detail
        }
    return model.PromotionStageEvidence.create(
        stage=stage,
        evidence_id=evidence_id or f'evidence-{stage.value}',
        completed=completed,
        checks=checks,
        metrics=default_metrics,
        details=default_details,
    )


def make_passing_evidence(*, omit=(), overrides=None):
    overrides = overrides or {}
    records = []
    for stage in model.PromotionStage:
        if stage in omit:
            continue
        options = dict(overrides.get(stage, {}))
        records.append(make_promotion_stage(stage, **options))
    return tuple(records)


class PromotionEvaluatorTest(unittest.TestCase):
    def test_all_six_stages_and_ten_review_gates_are_required_for_l5(self):
        self.assertEqual(len(model.REVIEW_GATES), 10)
        self.assertEqual(
            model.REVIEW_GATES,
            (
                'benchmark',
                'marketRegimes',
                'removeBestTrade',
                'doubleCost',
                'monthlyAndAnnualConcentration',
                'capital200Applicability',
                'effectiveIndependentSamples',
                'multiplicityAndSelectionBias',
                'l3Prospective',
                'l4SimulationReconciliation',
            ),
        )
        assessment = model.evaluate_promotion(make_passing_evidence())
        self.assertTrue(assessment.non_skippable)
        self.assertTrue(assessment.approved_for_requested_stage)
        self.assertEqual(assessment.highest_stage, model.PromotionStage.L5)
        self.assertEqual(assessment.highest_rank, 5)
        self.assertTrue(assessment.ten_review_gates_passed)
        self.assertTrue(assessment.l5_human_approval_present)
        self.assertFalse(assessment.skipped_evidence_detected)
        self.assertTrue(assessment.proof_hashes_verified)
        self.assertTrue(assessment.dates_ordered)
        self.assertEqual(assessment.invalid_evidence_reasons, ())
        self.assertTrue(all(stage.passed for stage in assessment.stages))
        self.assertTrue(all(gate.passed for gate in assessment.review_gates))

    def test_highest_stage_is_honest_and_later_evidence_cannot_skip_earlier_gap(self):
        missing_l2 = model.evaluate_promotion(
            make_passing_evidence(omit=(model.PromotionStage.L2,))
        )
        self.assertEqual(missing_l2.highest_stage, model.PromotionStage.L1)
        self.assertFalse(missing_l2.approved_for_requested_stage)
        self.assertTrue(missing_l2.skipped_evidence_detected)
        self.assertFalse(missing_l2.ten_review_gates_passed)

        missing_l1 = model.evaluate_promotion(
            make_passing_evidence(omit=(model.PromotionStage.L1,))
        )
        self.assertEqual(missing_l1.highest_stage, model.PromotionStage.L0)
        self.assertTrue(missing_l1.skipped_evidence_detected)

        only_l0 = model.evaluate_promotion(
            (make_promotion_stage(model.PromotionStage.L0),),
            requested_stage=model.PromotionStage.L2,
        )
        self.assertEqual(only_l0.highest_stage, model.PromotionStage.L0)
        self.assertTrue(only_l0.approved_for_requested_stage is False)
        self.assertFalse(only_l0.skipped_evidence_detected)

        no_l5 = model.evaluate_promotion(
            make_passing_evidence(omit=(model.PromotionStage.L5,))
        )
        self.assertEqual(no_l5.highest_stage, model.PromotionStage.L4)
        self.assertFalse(no_l5.approved_for_requested_stage)
        self.assertFalse(no_l5.l5_human_approval_present)
        self.assertTrue(
            model.evaluate_promotion(
                make_passing_evidence(omit=(model.PromotionStage.L5,)),
                requested_stage=model.PromotionStage.L4,
            ).approved_for_requested_stage
        )

        empty = model.evaluate_promotion(())
        self.assertIsNone(empty.highest_stage)
        self.assertEqual(empty.highest_rank, -1)
        self.assertFalse(empty.approved_for_requested_stage)

    def test_every_named_review_gate_fails_closed_independently(self):
        for spec in model.REVIEW_GATE_SPECS:
            with self.subTest(gate=spec.gate_id):
                override = {
                    spec.stage: {'false_check': spec.required_checks[0]}
                }
                assessment = model.evaluate_promotion(
                    make_passing_evidence(overrides=override)
                )
                gate = next(
                    item for item in assessment.review_gates
                    if item.gate_id == spec.gate_id
                )
                self.assertFalse(gate.passed)
                self.assertLess(
                    assessment.highest_rank,
                    model.STAGE_RANK[spec.stage],
                )
                self.assertFalse(assessment.approved_for_requested_stage)

    def test_l5_human_approval_and_complete_review_are_separate_mandatory_checks(self):
        for missing_check in ('humanApproved', 'fullEvidenceReviewed'):
            with self.subTest(check=missing_check):
                assessment = model.evaluate_promotion(
                    make_passing_evidence(
                        overrides={
                            model.PromotionStage.L5: {
                                'false_check': missing_check,
                            },
                        }
                    )
                )
                self.assertEqual(
                    assessment.highest_stage,
                    model.PromotionStage.L4,
                )
                self.assertFalse(assessment.l5_human_approval_present)
                self.assertFalse(assessment.approved_for_requested_stage)

    def test_inconsistent_metrics_incomplete_and_duplicate_evidence_fail(self):
        metric_cases = (
            (model.PromotionStage.L2, {'effectiveIndependentSamples': 0.0}, 'effective_independent_samples_below_minimum'),
            (model.PromotionStage.L2, {'adjustedPValue': 1.1}, 'adjusted_p_value_above_maximum'),
            (model.PromotionStage.L2, {'monthlyConcentrationPct': 101.0}, 'monthly_concentration_above_maximum'),
            (model.PromotionStage.L3, {'prospectiveObservationCount': 0.0}, 'prospective_observations_below_minimum'),
            (model.PromotionStage.L4, {'simulatedFillCount': 0.0}, 'simulated_fills_below_minimum'),
        )
        for stage, metrics, reason in metric_cases:
            with self.subTest(stage=stage, reason=reason):
                assessment = model.evaluate_promotion(
                    make_passing_evidence(
                        overrides={stage: {'metrics': metrics}}
                    )
                )
                stage_result = next(
                    item for item in assessment.stages
                    if item.stage is stage
                )
                self.assertFalse(stage_result.passed)
                self.assertIn(reason, stage_result.reasons)

        incomplete = model.evaluate_promotion(
            make_passing_evidence(
                overrides={
                    model.PromotionStage.L3: {'completed': False},
                }
            )
        )
        self.assertEqual(incomplete.highest_stage, model.PromotionStage.L2)
        self.assertIn('stage_incomplete', incomplete.stages[3].reasons)

        duplicate_records = list(make_passing_evidence())
        duplicate_records[4] = make_promotion_stage(
            model.PromotionStage.L4,
            evidence_id='evidence-L3',
        )
        duplicate = model.evaluate_promotion(duplicate_records)
        self.assertEqual(duplicate.highest_stage, model.PromotionStage.L2)
        self.assertTrue(duplicate.invalid_evidence_reasons)
        self.assertIn('duplicate_evidence_id', duplicate.stages[3].reasons)
        self.assertTrue(duplicate.skipped_evidence_detected)

        with self.assertRaises(ValueError):
            model.evaluate_promotion((object(),))

    def test_evidence_input_order_does_not_change_assessment(self):
        records = make_passing_evidence()
        forward = model.evaluate_promotion(records)
        reversed_assessment = model.evaluate_promotion(reversed(records))
        self.assertEqual(forward, reversed_assessment)

    def test_case_variant_sha256_hashes_are_normalized_before_deduplication(self):
        base_records = make_passing_evidence()
        l0_hash = dict(base_records[0].details)['proofHash']
        uppercase_record = make_promotion_stage(
            model.PromotionStage.L0,
            details={'proofHash': l0_hash.upper()},
        )
        self.assertEqual(
            dict(uppercase_record.details)['proofHash'],
            l0_hash.lower(),
        )
        records = tuple(
            make_promotion_stage(
                model.PromotionStage.L1,
                details={'proofHash': l0_hash.upper()},
            )
            if record.stage is model.PromotionStage.L1
            else record
            for record in base_records
        )
        assessment = model.evaluate_promotion(records)
        self.assertIsNone(assessment.highest_stage)
        self.assertFalse(assessment.proof_hashes_verified)
        self.assertIn(
            'duplicate_proof_hash:proofHash',
            assessment.stages[0].reasons,
        )
        self.assertIn(
            'duplicate_proof_hash:proofHash',
            assessment.stages[1].reasons,
        )
        self.assertTrue(any(
            reason.startswith('duplicate_proof_hash:')
            for reason in assessment.invalid_evidence_reasons
        ))

        duplicate_review_hash = make_promotion_stage(
            model.PromotionStage.L5,
            details={
                'reviewProofHash': dict(
                    base_records[5].details
                )['proofHash'].upper(),
            },
        )
        self.assertEqual(
            dict(duplicate_review_hash.details)['reviewProofHash'],
            dict(base_records[5].details)['proofHash'].lower(),
        )
        l5_records = tuple(
            duplicate_review_hash if record.stage is model.PromotionStage.L5
            else record
            for record in base_records
        )
        l5_assessment = model.evaluate_promotion(l5_records)
        self.assertEqual(
            l5_assessment.highest_stage,
            model.PromotionStage.L4,
        )
        self.assertFalse(l5_assessment.proof_hashes_verified)
        self.assertIn(
            'duplicate_proof_hash:reviewProofHash',
            l5_assessment.stages[5].reasons,
        )

    def test_empty_metrics_and_missing_required_stage_keys_fail_closed(self):
        for stage in model.PromotionStage:
            with self.subTest(stage=stage, case='empty-metrics'):
                base = make_promotion_stage(stage)
                empty = model.PromotionStageEvidence.create(
                    stage=stage,
                    evidence_id=base.evidence_id,
                    completed=True,
                    checks=dict(base.checks),
                    metrics={},
                    details=dict(base.details),
                )
                records = tuple(
                    empty if record.stage is stage else record
                    for record in make_passing_evidence()
                )
                assessment = model.evaluate_promotion(records)
                stage_result = next(
                    item for item in assessment.stages
                    if item.stage is stage
                )
                self.assertFalse(stage_result.passed)
                self.assertEqual(
                    set(stage_result.missing_metrics),
                    set(model.PROMOTION_STAGE_METRICS[stage]),
                )
                self.assertLess(
                    assessment.highest_rank,
                    model.STAGE_RANK[stage],
                )

        for metric_name in (
            'reviewedGateCount',
            'reviewedEvidenceCount',
            'openFindingCount',
        ):
            with self.subTest(stage='L5', metric=metric_name):
                assessment = model.evaluate_promotion(
                    make_passing_evidence(
                        overrides={
                            model.PromotionStage.L5: {
                                'drop_metric': metric_name,
                            },
                        }
                    )
                )
                self.assertEqual(
                    assessment.highest_stage,
                    model.PromotionStage.L4,
                )
                self.assertIn(
                    metric_name,
                    assessment.stages[5].missing_metrics,
                )

        for detail_name in (
            'approvalDecision',
            'evidenceBundleHash',
            'reviewDate',
            'reviewProofHash',
            'reviewer',
        ):
            with self.subTest(stage='L5', detail=detail_name):
                assessment = model.evaluate_promotion(
                    make_passing_evidence(
                        overrides={
                            model.PromotionStage.L5: {
                                'drop_detail': detail_name,
                            },
                        }
                    )
                )
                self.assertEqual(
                    assessment.highest_stage,
                    model.PromotionStage.L4,
                )
                self.assertIn(
                    detail_name,
                    assessment.stages[5].missing_details,
                )
                if detail_name in {
                    'evidenceBundleHash',
                    'reviewProofHash',
                }:
                    self.assertFalse(assessment.proof_hashes_verified)

    def test_promotion_minimum_thresholds_are_enforced(self):
        threshold_cases = (
            (model.PromotionStage.L2, {'effectiveIndependentSamples': 29.0}, 'effective_independent_samples_below_minimum'),
            (model.PromotionStage.L2, {'adjustedPValue': 0.051}, 'adjusted_p_value_above_maximum'),
            (model.PromotionStage.L2, {'annualConcentrationPct': 75.1}, 'annual_concentration_above_maximum'),
            (model.PromotionStage.L2, {'rollingOutOfSampleWindows': 2.0}, 'rolling_windows_below_minimum'),
            (model.PromotionStage.L2, {'requiredCapitalUsdt': 200.01}, 'required_capital_not_applicable_to_200'),
            (model.PromotionStage.L3, {'prospectiveTradingDays': 4.0}, 'prospective_trading_days_below_minimum'),
            (model.PromotionStage.L3, {'prospectiveNetPnlUsdt': 0.0}, 'prospective_net_not_above_minimum'),
            (model.PromotionStage.L4, {'reconciledTradeCount': 4.0}, 'reconciled_trades_below_minimum'),
            (model.PromotionStage.L4, {'reconciliationDifferenceUsdt': 0.02}, 'reconciliation_difference_exceeds_tolerance'),
            (model.PromotionStage.L5, {'reviewedGateCount': 9.0}, 'reviewed_gate_count_below_minimum'),
            (model.PromotionStage.L5, {'reviewedEvidenceCount': 4.0}, 'reviewed_evidence_count_below_minimum'),
            (model.PromotionStage.L5, {'openFindingCount': 1.0}, 'open_finding_count_above_maximum'),
        )
        for stage, metrics, reason in threshold_cases:
            with self.subTest(stage=stage, reason=reason):
                assessment = model.evaluate_promotion(
                    make_passing_evidence(
                        overrides={stage: {'metrics': metrics}}
                    )
                )
                self.assertLess(
                    assessment.highest_rank,
                    model.STAGE_RANK[stage],
                )
                self.assertIn(
                    reason,
                    assessment.stages[model.STAGE_RANK[stage]].reasons,
                )

        custom_threshold = model.PromotionThresholds(
            max_l2_adjusted_p_value=0.01,
        )
        custom = model.evaluate_promotion(
            make_passing_evidence(),
            thresholds=custom_threshold,
        )
        self.assertEqual(custom.highest_stage, model.PromotionStage.L1)
        self.assertIn(
            'adjusted_p_value_above_maximum',
            custom.stages[2].reasons,
        )

    def test_stage_dates_proof_hashes_and_l5_approval_provenance_fail_closed(self):
        invalid_detail_cases = (
            (model.PromotionStage.L3, {'asOfDate': '2026-02-30'}, 'invalid_iso_date:asOfDate'),
            (model.PromotionStage.L4, {'proofHash': 'abc'}, 'invalid_sha256:proofHash'),
            (model.PromotionStage.L5, {'approvalDecision': 'pending'}, 'approval_decision_not_approved'),
            (model.PromotionStage.L5, {'reviewProofHash': 'not-a-hash'}, 'invalid_sha256:reviewProofHash'),
        )
        for stage, details, reason in invalid_detail_cases:
            with self.subTest(stage=stage, reason=reason):
                assessment = model.evaluate_promotion(
                    make_passing_evidence(
                        overrides={stage: {'details': details}}
                    )
                )
                self.assertLess(
                    assessment.highest_rank,
                    model.STAGE_RANK[stage],
                )
                self.assertIn(
                    reason,
                    assessment.stages[model.STAGE_RANK[stage]].reasons,
                )
                self.assertFalse(assessment.dates_ordered and 'invalid_iso_date' in reason)

        l3_late_freeze = model.evaluate_promotion(
            make_passing_evidence(
                overrides={
                    model.PromotionStage.L3: {
                        'details': {'freezeDate': '2026-04-01'},
                    },
                }
            )
        )
        self.assertEqual(l3_late_freeze.highest_stage, model.PromotionStage.L2)
        self.assertIn(
            'freeze_date_not_before_observation',
            l3_late_freeze.stages[3].reasons,
        )
        self.assertFalse(l3_late_freeze.dates_ordered)

        l4_early = model.evaluate_promotion(
            make_passing_evidence(
                overrides={
                    model.PromotionStage.L4: {
                        'details': {'asOfDate': '2026-03-01'},
                    },
                }
            )
        )
        self.assertEqual(l4_early.highest_stage, model.PromotionStage.L3)
        self.assertIn(
            'stage_date_before_prior_stage',
            l4_early.stages[4].reasons,
        )
        self.assertFalse(l4_early.dates_ordered)

        l5_stale = model.evaluate_promotion(
            make_passing_evidence(
                overrides={
                    model.PromotionStage.L5: {
                        'details': {
                            'asOfDate': '2026-06-15',
                            'reviewDate': '2026-06-15',
                        },
                    },
                }
            )
        )
        self.assertEqual(l5_stale.highest_stage, model.PromotionStage.L4)
        self.assertIn(
            'review_lag_exceeds_maximum',
            l5_stale.stages[5].reasons,
        )
        self.assertFalse(l5_stale.dates_ordered)

        base_records = make_passing_evidence()
        l3_hash = dict(base_records[3].details)['proofHash']
        duplicate_hash_records = tuple(
            make_promotion_stage(
                model.PromotionStage.L4,
                details={'proofHash': l3_hash},
            )
            if record.stage is model.PromotionStage.L4
            else record
            for record in base_records
        )
        duplicate_hash = model.evaluate_promotion(
            duplicate_hash_records
        )
        self.assertEqual(
            duplicate_hash.highest_stage,
            model.PromotionStage.L2,
        )
        self.assertFalse(duplicate_hash.proof_hashes_verified)
        self.assertTrue(any(
            reason.startswith('duplicate_proof_hash')
            for reason in duplicate_hash.invalid_evidence_reasons
        ))

        reuse_review_hash = model.evaluate_promotion(
            make_passing_evidence(
                overrides={
                    model.PromotionStage.L5: {
                        'details': {
                            'reviewProofHash': dict(
                                base_records[5].details
                            )['proofHash'],
                        },
                    },
                }
            )
        )
        self.assertEqual(
            reuse_review_hash.highest_stage,
            model.PromotionStage.L4,
        )
        self.assertFalse(reuse_review_hash.proof_hashes_verified)


def make_compound_signal(**overrides):
    reconciliation = overrides.pop('reconciliation', None)
    fixed_reconciliation = overrides.pop('fixed_reconciliation', None)
    if reconciliation is None:
        reconciliation_equity = overrides.pop(
            'reconciliation_equity',
            200.0,
        )
        reconciliation_status = overrides.pop(
            'reconciliation_status',
            model.ReconciliationStatus.CLEAN,
        )
        manual_reset_approved = overrides.pop(
            'manual_reset_approved',
            False,
        )
        manual_reset_reference = overrides.pop(
            'manual_reset_reference',
            '',
        )
        reconciliation = model.RiskBasisReconciliation(
            status=reconciliation_status,
            reconciled_settled_equity_usdt=reconciliation_equity,
            manual_reset_approved=manual_reset_approved,
            manual_reset_reference=manual_reset_reference,
        )
    if fixed_reconciliation is None:
        fixed_reconciliation_equity = overrides.pop(
            'fixed_reconciliation_equity',
            reconciliation.reconciled_settled_equity_usdt,
        )
        fixed_reconciliation_status = overrides.pop(
            'fixed_reconciliation_status',
            reconciliation.status,
        )
        fixed_manual_reset_approved = overrides.pop(
            'fixed_manual_reset_approved',
            reconciliation.manual_reset_approved,
        )
        fixed_manual_reset_reference = overrides.pop(
            'fixed_manual_reset_reference',
            reconciliation.manual_reset_reference,
        )
        fixed_reconciliation = model.RiskBasisReconciliation(
            status=fixed_reconciliation_status,
            reconciled_settled_equity_usdt=fixed_reconciliation_equity,
            manual_reset_approved=fixed_manual_reset_approved,
            manual_reset_reference=fixed_manual_reset_reference,
        )
    values = {
        'signal_id': 'compound-1',
        'side': 1,
        'entry_price': 25.0,
        'exit_price': 26.0,
        'stop_rate': 0.02,
        'round_trip_cost_rate': 0.002,
        'contract_unit': 1.0,
        'lot': 0.01,
        'minimum': 0.01,
        'requested_leverage': 1.0,
        'reconciliation': reconciliation,
        'fixed_reconciliation': fixed_reconciliation,
        'unrealized_pnl_usdt': 0.0,
        'net_deposit_usdt': 0.0,
        'funding_cost_rate': 0.0,
    }
    values.update(overrides)
    return model.CompoundSignal(**values)


class CompoundingComparisonTest(unittest.TestCase):
    def test_settled_profit_changes_only_next_risk_and_fixed_stays_at_200(self):
        signals = (
            make_compound_signal(signal_id='first'),
            make_compound_signal(
                signal_id='second',
                reconciliation_equity=201.7195,
            ),
        )
        study = model.compare_fixed_and_compound(signals)
        fixed = study.fixed_path.decisions
        compound = study.compound_path.decisions
        self.assertAlmostEqual(fixed[0].risk_basis_before_usdt, 200.0)
        self.assertAlmostEqual(compound[0].risk_basis_before_usdt, 200.0)
        self.assertAlmostEqual(fixed[0].effective_risk_budget_usdt, 1.0)
        self.assertAlmostEqual(compound[0].effective_risk_budget_usdt, 1.0)
        self.assertAlmostEqual(fixed[0].settled_pnl_usdt, 1.7195)
        self.assertAlmostEqual(compound[0].settled_pnl_usdt, 1.7195)
        self.assertAlmostEqual(fixed[0].risk_basis_after_usdt, 200.0)
        self.assertAlmostEqual(compound[0].risk_basis_after_usdt, 200.0)
        self.assertAlmostEqual(
            compound[0].pending_reconciled_settled_equity_usdt,
            201.7195,
        )

        self.assertAlmostEqual(fixed[1].risk_basis_before_usdt, 200.0)
        self.assertAlmostEqual(fixed[1].effective_risk_budget_usdt, 1.0)
        self.assertAlmostEqual(compound[1].risk_basis_before_usdt, 201.7195)
        self.assertAlmostEqual(compound[1].risk_basis_after_usdt, 201.7195)
        self.assertAlmostEqual(
            compound[1].pending_reconciled_settled_equity_usdt,
            203.458,
        )
        self.assertAlmostEqual(
            compound[1].risk_budget_before_cap_usdt,
            201.7195 * 0.005,
        )
        self.assertAlmostEqual(fixed[1].settled_pnl_usdt, 1.7195)
        self.assertAlmostEqual(compound[1].settled_pnl_usdt, 1.7385)
        self.assertGreater(
            study.compound_path.final_realized_equity_usdt,
            study.fixed_path.final_realized_equity_usdt,
        )
        self.assertTrue(study.settled_pnl_only_for_next_risk)
        self.assertTrue(study.unrealized_pnl_excluded)
        self.assertTrue(study.deposits_excluded)
        self.assertTrue(study.leverage_unchanged)
        self.assertTrue(study.caps_preserved)
        self.assertTrue(study.reconciled_risk_basis_only)
        self.assertTrue(study.all_reconciliations_clean)
        self.assertTrue(study.drawdown_circuit_applied)

    def test_loss_reduces_next_compound_risk_while_fixed_remains_constant(self):
        signals = (
            make_compound_signal(exit_price=24.0),
            make_compound_signal(
                signal_id='second-loss',
                exit_price=24.0,
                reconciliation_equity=198.0995,
            ),
        )
        study = model.compare_fixed_and_compound(signals)
        first = study.compound_path.decisions[0]
        second = study.compound_path.decisions[1]
        self.assertLess(first.settled_pnl_usdt, 0.0)
        self.assertLess(second.risk_basis_before_usdt, 200.0)
        self.assertLess(
            second.effective_risk_budget_usdt,
            study.fixed_path.decisions[1].effective_risk_budget_usdt,
        )
        self.assertLess(second.notional_usdt, study.fixed_path.decisions[1].notional_usdt)
        self.assertAlmostEqual(
            study.fixed_path.decisions[1].risk_basis_before_usdt,
            200.0,
        )
        self.assertGreater(study.fixed_path.max_drawdown_usdt, 0.0)
        self.assertGreater(study.compound_path.max_drawdown_usdt, 0.0)

    def test_fixed_and_compound_reconcile_independent_trajectories(self):
        signals = (
            make_compound_signal(signal_id='first'),
            make_compound_signal(
                signal_id='second',
                reconciliation_equity=201.7195,
                fixed_reconciliation_equity=201.7195,
            ),
            make_compound_signal(
                signal_id='third',
                reconciliation_equity=203.458,
                fixed_reconciliation_equity=203.439,
            ),
        )
        study = model.compare_fixed_and_compound(signals)
        fixed_third = study.fixed_path.decisions[2]
        compound_third = study.compound_path.decisions[2]
        self.assertAlmostEqual(
            fixed_third.expected_reconciled_settled_equity_usdt,
            203.439,
        )
        self.assertAlmostEqual(
            fixed_third.provided_reconciled_settled_equity_usdt,
            203.439,
        )
        self.assertAlmostEqual(
            compound_third.expected_reconciled_settled_equity_usdt,
            203.458,
        )
        self.assertAlmostEqual(
            compound_third.provided_reconciled_settled_equity_usdt,
            203.458,
        )
        self.assertTrue(fixed_third.reconciliation_clean)
        self.assertTrue(compound_third.reconciliation_clean)
        self.assertTrue(fixed_third.trade_taken)
        self.assertTrue(compound_third.trade_taken)
        self.assertAlmostEqual(fixed_third.risk_basis_before_usdt, 200.0)
        self.assertAlmostEqual(
            compound_third.risk_basis_before_usdt,
            203.458,
        )
        self.assertTrue(study.all_reconciliations_clean)

        swapped = (
            signals[0],
            signals[1],
            make_compound_signal(
                signal_id='third-swapped',
                reconciliation_equity=203.439,
                fixed_reconciliation_equity=203.458,
            ),
        )
        rejected = model.compare_fixed_and_compound(swapped)
        self.assertEqual(
            rejected.fixed_path.decisions[2].reason,
            'reconciliation_mismatch',
        )
        self.assertEqual(
            rejected.compound_path.decisions[2].reason,
            'reconciliation_mismatch',
        )
        self.assertFalse(rejected.all_reconciliations_clean)

        independent = model.compare_fixed_and_compound((
            signals[0],
            make_compound_signal(
                signal_id='compound-unknown-fixed-clean',
                reconciliation_equity=201.7195,
                reconciliation_status=model.ReconciliationStatus.UNKNOWN,
                fixed_reconciliation_equity=201.7195,
                fixed_reconciliation_status=model.ReconciliationStatus.CLEAN,
            ),
        ))
        self.assertEqual(
            independent.compound_path.decisions[1].reason,
            'reconciliation_unknown',
        )
        self.assertTrue(independent.fixed_path.decisions[1].trade_taken)
        self.assertFalse(independent.all_reconciliations_clean)

    def test_unrealized_pnl_and_deposits_never_expand_next_risk(self):
        zero_flows = model.compare_fixed_and_compound((
            make_compound_signal(signal_id='first'),
            make_compound_signal(
                signal_id='second',
                reconciliation_equity=201.7195,
            ),
        ))
        with_flows = model.compare_fixed_and_compound((
            make_compound_signal(
                signal_id='first',
                unrealized_pnl_usdt=1000.0,
                net_deposit_usdt=5000.0,
            ),
            make_compound_signal(
                signal_id='second',
                reconciliation_equity=201.7195,
                unrealized_pnl_usdt=-2000.0,
                net_deposit_usdt=3000.0,
            ),
        ))
        for path_name in ('fixed_path', 'compound_path'):
            baseline_path = getattr(zero_flows, path_name)
            flow_path = getattr(with_flows, path_name)
            self.assertAlmostEqual(
                baseline_path.final_realized_equity_usdt,
                flow_path.final_realized_equity_usdt,
            )
            self.assertAlmostEqual(
                baseline_path.final_risk_basis_usdt,
                flow_path.final_risk_basis_usdt,
            )
            for baseline_decision, flow_decision in zip(
                baseline_path.decisions,
                flow_path.decisions,
            ):
                self.assertAlmostEqual(
                    baseline_decision.effective_risk_budget_usdt,
                    flow_decision.effective_risk_budget_usdt,
                )
                self.assertAlmostEqual(
                    baseline_decision.notional_usdt,
                    flow_decision.notional_usdt,
                )
                self.assertAlmostEqual(
                    baseline_decision.risk_basis_after_usdt,
                    flow_decision.risk_basis_after_usdt,
                )
        self.assertEqual(
            with_flows.compound_path.decisions[1].ignored_unrealized_pnl_usdt,
            -2000.0,
        )
        self.assertEqual(
            with_flows.compound_path.decisions[1].ignored_deposit_usdt,
            3000.0,
        )
        self.assertAlmostEqual(
            model.calculate_risk_basis(
                200.0,
                settled_pnl_history=(10.0, -5.0),
                unrealized_pnl_usdt=999.0,
                net_deposit_usdt=999.0,
                reconciliation_status=model.ReconciliationStatus.CLEAN,
                reconciled_settled_equity_usdt=205.0,
            ),
            205.0,
        )
        self.assertEqual(
            model.calculate_risk_basis(
                200.0,
                settled_pnl_history=(-500.0),
                reconciliation_status=model.ReconciliationStatus.CLEAN,
                reconciled_settled_equity_usdt=0.0,
            ),
            0.0,
        )

    def test_leverage_change_is_forbidden_and_caps_remain_preserved(self):
        mismatch = model.compare_fixed_and_compound((
            make_compound_signal(
                signal_id='leverage-attempt',
                requested_leverage=2.0,
            ),
            make_compound_signal(
                signal_id='after-mismatch',
                reconciliation_equity=200.0,
            ),
        ))
        self.assertFalse(mismatch.leverage_unchanged)
        for path in (mismatch.fixed_path, mismatch.compound_path):
            first = path.decisions[0]
            self.assertFalse(first.trade_taken)
            self.assertEqual(first.reason, 'leverage_change_forbidden')
            self.assertFalse(first.leverage_unchanged)
            self.assertEqual(first.configured_leverage, 1.0)
            self.assertEqual(first.requested_leverage, 2.0)
            self.assertTrue(path.decisions[1].trade_taken)

        compound_caps = model.compare_fixed_and_compound((
            make_compound_signal(
                signal_id='large-profit',
                entry_price=25.0,
                exit_price=50.0,
                stop_rate=0.005,
                round_trip_cost_rate=0.0,
            ),
            make_compound_signal(
                signal_id='after-profit',
                entry_price=25.0,
                exit_price=26.0,
                stop_rate=0.005,
                round_trip_cost_rate=0.0,
                reconciliation_equity=340.0,
            ),
        ))
        self.assertTrue(compound_caps.caps_preserved)
        self.assertTrue(compound_caps.leverage_unchanged)
        for path in (compound_caps.fixed_path, compound_caps.compound_path):
            for decision in path.decisions:
                self.assertLessEqual(
                    decision.notional_usdt,
                    decision.exposure_cap_usdt + 1e-9,
                )
                self.assertGreaterEqual(
                    decision.cash_after_trade_usdt,
                    60.0 - 1e-9,
                )
                self.assertLessEqual(
                    decision.requested_leverage,
                    1.0,
                )
        self.assertGreater(
            compound_caps.compound_path.decisions[1].notional_usdt,
            compound_caps.fixed_path.decisions[1].notional_usdt,
        )
        self.assertLessEqual(
            compound_caps.compound_path.decisions[1].notional_usdt,
            200.0,
        )

    def test_live_mode_and_explicit_cap_prevent_automatic_risk_expansion(self):
        signals = (
            make_compound_signal(signal_id='first'),
            make_compound_signal(
                signal_id='second',
                reconciliation_equity=201.7195,
            ),
        )
        simulation = model.compare_fixed_and_compound(
            signals,
            policy=model.CompoundingPolicy(),
        )
        live = model.compare_fixed_and_compound(
            signals,
            policy=model.CompoundingPolicy(live_mode=True),
        )
        self.assertGreater(
            simulation.compound_path.decisions[1].effective_risk_budget_usdt,
            1.0,
        )
        self.assertAlmostEqual(
            live.compound_path.decisions[1].effective_risk_budget_usdt,
            1.0,
        )
        self.assertAlmostEqual(
            live.policy.risk_budget_cap_usdt,
            1.0,
        )
        capped = model.compare_fixed_and_compound(
            signals,
            policy=model.CompoundingPolicy(risk_budget_cap_usdt=1.005),
        )
        self.assertAlmostEqual(
            capped.compound_path.decisions[1].effective_risk_budget_usdt,
            1.005,
        )
        with self.assertRaises(ValueError):
            model.CompoundingPolicy(
                live_mode=True,
                risk_budget_cap_usdt=1.1,
            )

    def test_cash_buffer_binds_against_actual_realized_account_equity(self):
        signals = (
            make_compound_signal(
                signal_id='near-total-loss',
                entry_price=100.0,
                exit_price=0.001,
                stop_rate=0.005,
                round_trip_cost_rate=0.0,
            ),
            make_compound_signal(
                signal_id='must-not-upsize',
                reconciliation_equity=60.0014,
            ),
        )
        study = model.compare_fixed_and_compound(signals)
        for path in (study.fixed_path, study.compound_path):
            first, second = path.decisions
            self.assertTrue(first.trade_taken)
            self.assertAlmostEqual(first.notional_usdt, 140.0)
            self.assertGreaterEqual(first.cash_after_trade_usdt, 60.0)
            self.assertFalse(second.trade_taken)
            self.assertEqual(second.reason, 'drawdown_10pct_protection')
            self.assertEqual(
                second.circuit_level,
                model.CircuitLevel.PROTECTED,
            )
            self.assertTrue(second.manual_reset_required)
            self.assertTrue(second.manual_review_required)
            self.assertGreaterEqual(second.cash_after_trade_usdt, 60.0)
        self.assertTrue(study.caps_preserved)
        self.assertTrue(study.all_reconciliations_clean)
        self.assertAlmostEqual(
            study.fixed_path.final_risk_basis_usdt,
            200.0,
        )

    def test_drawdown_circuit_halves_risk_at_five_percent_on_next_entry(self):
        signals = (
            make_compound_signal(
                signal_id='five-percent-loss',
                entry_price=100.0,
                exit_price=50.0,
                stop_rate=0.05,
                round_trip_cost_rate=0.0,
            ),
            make_compound_signal(
                signal_id='after-five-percent',
                entry_price=100.0,
                exit_price=101.0,
                stop_rate=0.05,
                round_trip_cost_rate=0.0,
                reconciliation_equity=190.0,
            ),
        )
        study = model.compare_fixed_and_compound(signals)
        first_compound, second_compound = study.compound_path.decisions
        first_fixed, second_fixed = study.fixed_path.decisions
        self.assertAlmostEqual(first_compound.settled_pnl_usdt, -10.0)
        self.assertAlmostEqual(first_fixed.settled_pnl_usdt, -10.0)
        self.assertEqual(
            second_compound.circuit_level,
            model.CircuitLevel.RISK_REDUCED,
        )
        self.assertAlmostEqual(second_compound.drawdown_pct_from_peak, 5.0)
        self.assertEqual(second_compound.circuit_risk_multiplier, 0.5)
        self.assertTrue(second_compound.allow_new_risk)
        self.assertTrue(second_compound.trade_taken)
        self.assertAlmostEqual(
            second_compound.risk_basis_before_usdt,
            190.0,
        )
        self.assertAlmostEqual(
            second_compound.risk_budget_before_cap_usdt,
            0.95,
        )
        self.assertAlmostEqual(
            second_compound.effective_risk_budget_usdt,
            0.475,
        )
        self.assertAlmostEqual(
            second_fixed.effective_risk_budget_usdt,
            0.5,
        )
        self.assertIn(
            'drawdown_5pct_risk_reduction',
            second_compound.circuit_reasons,
        )
        self.assertTrue(all(
            decision.reconciliation_clean
            for decision in study.compound_path.decisions
        ))

    def test_drawdown_circuit_halts_entries_at_eight_percent(self):
        signals = (
            make_compound_signal(
                signal_id='eight-percent-loss',
                entry_price=100.0,
                exit_price=20.0,
                stop_rate=0.05,
                round_trip_cost_rate=0.0,
            ),
            make_compound_signal(
                signal_id='after-eight-percent',
                entry_price=100.0,
                exit_price=101.0,
                stop_rate=0.05,
                round_trip_cost_rate=0.0,
                reconciliation_equity=184.0,
            ),
        )
        study = model.compare_fixed_and_compound(signals)
        for path in (study.fixed_path, study.compound_path):
            first, second = path.decisions
            self.assertAlmostEqual(first.settled_pnl_usdt, -16.0)
            self.assertAlmostEqual(second.drawdown_pct_from_peak, 8.0)
            self.assertEqual(
                second.circuit_level,
                model.CircuitLevel.OPEN_HALTED,
            )
            self.assertFalse(second.allow_new_risk)
            self.assertFalse(second.trade_taken)
            self.assertEqual(
                second.reason,
                'drawdown_8pct_open_halt',
            )
            self.assertEqual(second.effective_risk_budget_usdt, 0.0)
            self.assertIn(
                'drawdown_8pct_open_halt',
                second.circuit_reasons,
            )
            self.assertEqual(
                second.risk_basis_after_usdt,
                (
                    184.0
                    if path.profile is model.CompoundingProfile.COMPOUND
                    else 200.0
                ),
            )

    def test_drawdown_circuit_protects_and_latches_at_ten_percent(self):
        signals = (
            make_compound_signal(
                signal_id='large-loss',
                entry_price=100.0,
                exit_price=20.0,
                stop_rate=0.03,
                round_trip_cost_rate=0.0,
            ),
            make_compound_signal(
                signal_id='after-protection',
                reconciliation_equity=173.6,
            ),
            make_compound_signal(
                signal_id='manual-reset-still-deep',
                reconciliation_equity=173.6,
                manual_reset_approved=True,
                manual_reset_reference='manual-review-ref',
            ),
        )
        study = model.compare_fixed_and_compound(signals)
        for path in (study.fixed_path, study.compound_path):
            protected = path.decisions[1]
            attempted_reset = path.decisions[2]
            self.assertAlmostEqual(protected.drawdown_pct_from_peak, 13.2)
            self.assertEqual(
                protected.circuit_level,
                model.CircuitLevel.PROTECTED,
            )
            self.assertTrue(protected.latched)
            self.assertTrue(protected.manual_review_required)
            self.assertTrue(protected.manual_reset_required)
            self.assertFalse(protected.trade_taken)
            self.assertEqual(
                protected.reason,
                'drawdown_10pct_protection',
            )
            self.assertTrue(attempted_reset.latched)
            self.assertEqual(
                attempted_reset.circuit_level,
                model.CircuitLevel.PROTECTED,
            )
            self.assertFalse(attempted_reset.trade_taken)
        self.assertTrue(study.compound_path.protected_latched)
        self.assertTrue(study.compound_path.manual_review_required)
        self.assertTrue(study.drawdown_circuit_applied)

    def test_unreconciled_or_unknown_equity_blocks_entry_until_clean(self):
        for status, expected_reason in (
            (model.ReconciliationStatus.UNKNOWN, 'reconciliation_unknown'),
            (
                model.ReconciliationStatus.UNRECONCILED,
                'reconciliation_unreconciled',
            ),
        ):
            with self.subTest(status=status):
                signals = (
                    make_compound_signal(signal_id='first'),
                    make_compound_signal(
                        signal_id='blocked',
                        reconciliation_status=status,
                        reconciliation_equity=201.7195,
                    ),
                    make_compound_signal(
                        signal_id='clean-again',
                        reconciliation_equity=201.7195,
                    ),
                )
                study = model.compare_fixed_and_compound(signals)
                for path in (study.fixed_path, study.compound_path):
                    first, blocked, recovered = path.decisions
                    self.assertTrue(first.trade_taken)
                    self.assertFalse(blocked.reconciliation_clean)
                    self.assertEqual(blocked.reason, expected_reason)
                    self.assertFalse(blocked.trade_taken)
                    self.assertEqual(blocked.effective_risk_budget_usdt, 0.0)
                    self.assertAlmostEqual(
                        blocked.pending_reconciled_settled_equity_usdt,
                        201.7195,
                    )
                    self.assertTrue(recovered.reconciliation_clean)
                    self.assertAlmostEqual(
                        recovered.risk_basis_before_usdt,
                        (
                            201.7195
                            if path.profile is model.CompoundingProfile.COMPOUND
                            else 200.0
                        ),
                    )
                    self.assertTrue(recovered.trade_taken)
                self.assertFalse(study.all_reconciliations_clean)
                self.assertTrue(study.reconciled_risk_basis_only)

    def test_clean_reconciliation_mismatch_is_rejected_and_not_used(self):
        signals = (
            make_compound_signal(signal_id='first'),
            make_compound_signal(
                signal_id='mismatch',
                reconciliation_equity=201.0,
            ),
        )
        study = model.compare_fixed_and_compound(signals)
        for path in (study.fixed_path, study.compound_path):
            blocked = path.decisions[1]
            self.assertFalse(blocked.reconciliation_clean)
            self.assertEqual(blocked.reason, 'reconciliation_mismatch')
            self.assertFalse(blocked.trade_taken)
            self.assertEqual(blocked.effective_risk_budget_usdt, 0.0)
        self.assertEqual(
            study.compound_path.decisions[0].risk_basis_after_usdt,
            200.0,
        )
        self.assertEqual(
            study.compound_path.decisions[1].risk_basis_before_usdt,
            200.0,
        )
        self.assertFalse(study.all_reconciliations_clean)

        with self.assertRaises(ValueError):
            model.calculate_risk_basis(
                200.0,
                settled_pnl_history=(1.0,),
                reconciliation_status=model.ReconciliationStatus.UNKNOWN,
                reconciled_settled_equity_usdt=201.0,
            )
        with self.assertRaises(ValueError):
            model.calculate_risk_basis(
                200.0,
                settled_pnl_history=(1.0,),
                reconciliation_status=model.ReconciliationStatus.UNRECONCILED,
                reconciled_settled_equity_usdt=201.0,
            )
        with self.assertRaises(ValueError):
            model.calculate_risk_basis(
                200.0,
                settled_pnl_history=(1.0,),
                reconciliation_status=model.ReconciliationStatus.CLEAN,
                reconciled_settled_equity_usdt=200.0,
            )
        with self.assertRaises(ValueError):
            model.RiskBasisReconciliation(
                status=model.ReconciliationStatus.CLEAN,
                reconciled_settled_equity_usdt=None,
            )
        with self.assertRaises(ValueError):
            model.calculate_risk_basis(
                200.0,
                settled_pnl_history=(1.0,),
            )
        with self.assertRaises(ValueError):
            model.RiskBasisReconciliation(
                status=model.ReconciliationStatus.CLEAN,
                reconciled_settled_equity_usdt=200.0,
                manual_reset_approved=True,
                manual_reset_reference='',
            )

    def test_initial_unknown_reconciliation_and_reconciled_alias(self):
        unknown = model.compare_fixed_and_compound((
            make_compound_signal(
                signal_id='initial-unknown',
                reconciliation_status=model.ReconciliationStatus.UNKNOWN,
                reconciliation_equity=200.0,
            ),
        ))
        for path in (unknown.fixed_path, unknown.compound_path):
            decision = path.decisions[0]
            self.assertFalse(decision.reconciliation_clean)
            self.assertEqual(decision.reason, 'reconciliation_unknown')
            self.assertFalse(decision.trade_taken)
            self.assertEqual(decision.effective_risk_budget_usdt, 0.0)
        self.assertFalse(unknown.all_reconciliations_clean)

        alias = model.compare_fixed_and_compound((
            make_compound_signal(
                signal_id='reconciled-alias',
                reconciliation_status=model.ReconciliationStatus.RECONCILED,
                reconciliation_equity=200.0,
            ),
        ))
        self.assertTrue(alias.compound_path.decisions[0].trade_taken)
        self.assertTrue(alias.all_reconciliations_clean)

    def test_invalid_policy_and_duplicate_signal_ids_fail_closed(self):
        with self.assertRaises(ValueError):
            model.CompoundingPolicy(initial_capital_usdt=150.0)
        with self.assertRaises(ValueError):
            model.CompoundingPolicy(
                configured_leverage=2.0,
                maximum_leverage=1.0,
            )
        with self.assertRaises(ValueError):
            model.compare_fixed_and_compound((
                make_compound_signal(signal_id='same'),
                make_compound_signal(signal_id='same'),
            ))


if __name__ == '__main__':
    unittest.main()
