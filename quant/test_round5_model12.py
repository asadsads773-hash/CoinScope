"""Deterministic tests for the V12 Q47-Q58 policy model."""
from __future__ import annotations

import copy
import datetime as dt
from dataclasses import replace
import math
from pathlib import Path
import sys
import unittest


QUANT = Path(__file__).resolve().parent
if str(QUANT) not in sys.path:
    sys.path.insert(0, str(QUANT))

import round5_model12 as model


def _trade(
    trade_id,
    symbol,
    side,
    closed_at,
    *,
    gross,
    fees,
    funding=0.0,
    deviation=0.0,
    expected=None,
    margin=40.0,
    risk=0.5,
    abnormal=False,
    abnormal_reason=None,
    account_id="fixture-account-demo",
    environment="demo",
):
    return {
        "tradeId": trade_id,
        "openedAt": closed_at,
        "closedAt": closed_at,
        "symbol": symbol,
        "side": side,
        "grossPnlUsdt": gross,
        "feesUsdt": fees,
        "fundingUsdt": funding,
        "executionDeviationUsdt": deviation,
        "expectedNetPnlUsdt": expected,
        "marginUsdt": margin,
        "plannedRiskUsdt": risk,
        "orderIds": [f"order-{trade_id}"],
        "reason": "fixture_reason",
        "strategyId": "strategy:fixture",
        "strategyVersion": "1.0.0",
        "accountId": account_id,
        "environment": environment,
        "abnormalFill": abnormal,
        "abnormalReason": abnormal_reason,
    }


def _plan(side):
    if side == 1:
        return {
            "trigger": 86_000.0,
            "stop": 84_600.0,
            "targets": [88_800.0, 90_200.0],
            "quantity": 0.05,
            "exitRules": ["stop_loss", "time_exit"],
        }
    return {
        "trigger": 86_000.0,
        "stop": 87_400.0,
        "targets": [83_200.0, 82_000.0],
        "quantity": 0.05,
        "exitRules": ["stop_loss", "time_exit"],
    }


def _marker(marker_id, layer, *, provenance="cached_evidence", final_pnl=None):
    marker = {
        "id": marker_id,
        "layer": layer,
        "symbol": "BTC",
        "at": "2026-12-16T04:00:00Z",
        "provenance": provenance,
        "evidenceRefs": [f"fixture#{marker_id}"],
        "evidence": {
            "factorSnapshot": {"factor": 1},
            "marketSnapshot": {"close": 86000.0},
            "orderRefs": [f"order-{marker_id}"] if final_pnl is not None else [],
            "finalPnlUsdt": final_pnl,
        },
        "stateAtMarker": {"factorValue": 1, "marketClose": 86000.0},
    }
    if layer in {"support", "resistance"}:
        marker["zone"] = {"lower": 85000.0, "center": 86000.0, "upper": 87000.0}
        marker["price"] = 86000.0
        marker["zoneLevelSource"] = {
            "method": "prior_cached_bars",
            "barIndex": 10,
        }
    if layer == "actual_fill":
        marker["fillClassification"] = (
            "historical_model_fill"
            if provenance == "cached_evidence"
            else "fixture_fill"
        )
        marker["exchangeFill"] = False
    return marker


def _strategy(
    *,
    version="1.0.0",
    train_net=10.0,
    evidence_ref="fixture#strategy",
):
    return model.build_strategy_version(
        strategy_id="strategy:test",
        name="Test Strategy",
        version=version,
        mechanism="Deterministic fixture mechanism",
        factors=("trend", "volume"),
        entry_rules=("trigger above level",),
        exit_rules=("fixed stop", "time exit"),
        products=("BTC", "XAU"),
        timeframes=("4H",),
        invalidation_conditions=("drawdown exceeds budget",),
        backtest={"trainNetUsdt": train_net},
        out_of_sample={"independent": False, "testNetUsdt": 2.0},
        shadow=None,
        demo=None,
        live=None,
        drawdown={"max": 0.02},
        positions=(),
        promotion_record={"approved": False},
        elimination_records=({"reason": "insufficient_evidence"},),
        evidence_refs=(evidence_ref,),
    )


def _risk_proof(
    environment,
    positions,
    orders,
    *,
    now="2026-12-17T00:00:00Z",
    paused=False,
    strategy_ids=(),
    snapshot_id="test-snapshot",
    reconciliation_id="test-reconciliation",
    snapshot_age=10,
    reconciliation_age=5,
    account_id=None,
):
    account_value = account_id or f"test-account-{environment}"
    state_digest = model.risk_state_digest(
        environment,
        positions,
        orders,
        strategy_ids=strategy_ids,
        new_entries_paused=paused,
        account_id=account_value,
    )
    now_utc = model.to_utc(now)
    captured = now_utc - dt.timedelta(seconds=snapshot_age)
    completed = now_utc - dt.timedelta(seconds=reconciliation_age)
    snapshot = {
        "snapshotId": snapshot_id,
        "environment": environment,
        "accountId": account_value,
        "verified": True,
        "connected": True,
        "complete": True,
        "positionsComplete": True,
        "ordersComplete": True,
        "strategiesComplete": True,
        "newEntriesPaused": paused,
        "capturedAt": model.iso_utc(captured),
        "expiresAt": model.iso_utc(captured + dt.timedelta(seconds=30)),
        "stateDigest": state_digest,
    }
    reconciliation = {
        "reconciliationId": reconciliation_id,
        "environment": environment,
        "accountId": account_value,
        "verified": True,
        "complete": True,
        "completedAt": model.iso_utc(completed),
        "stateDigest": state_digest,
    }
    return snapshot, reconciliation


def _final_evidence(authorization, status, *, now, equity_verified=True, equity_value=203.85):
    observed = model.iso_utc(model.to_utc(now) - dt.timedelta(seconds=1))
    account_id = authorization.account_id
    environment = authorization.environment.value
    commands = {
        model._command_target_id(command): command
        for command in authorization.planned_commands
    }
    targets = []
    target_statuses = {}
    for index, target_id in enumerate(authorization.target_ids):
        if status == "applied":
            target_status = "applied"
        elif status == "partially_applied":
            target_status = "applied" if index == 0 else "pending"
        else:
            target_status = "failed"
        target_statuses[target_id] = target_status
        entry = {
            "targetId": target_id,
            "status": target_status,
            "evidenceRef": f"test-final#{target_id}",
            "observedAt": observed,
            "accountId": account_id,
            "environment": environment,
        }
        command = commands[target_id]
        if command["kind"] == "cancel_order":
            entry["quantity"] = command["remainingQuantity"]
        elif command["kind"] == "close_position":
            entry["quantity"] = command["quantity"]
        targets.append(entry)
    orders = []
    for target_id in authorization.target_ids:
        command = commands[target_id]
        target_status = target_statuses[target_id]
        if command["kind"] == "cancel_order":
            order_id = command["orderId"]
            order_status = (
                "CANCELLED"
                if target_status == "applied"
                else "REJECTED"
                if target_status == "failed"
                else "NOTTRADED"
            )
            entry = {
                "targetId": target_id,
                "orderId": order_id,
                "quantity": command["quantity"],
                "previewFilledQuantity": command["previewFilledQuantity"],
                "filledQuantity": command["previewFilledQuantity"],
                "canceledQuantity": (
                    command["remainingQuantity"]
                    if target_status == "applied"
                    else 0.0
                ),
                "status": order_status,
                "evidenceRef": f"test-final#order/{order_id}",
                "observedAt": observed,
                "accountId": account_id,
                "environment": environment,
            }
        elif command["kind"] == "close_position":
            order_id = "close-" + command["positionId"]
            order_status = (
                "ALLTRADED"
                if target_status == "applied"
                else "PARTTRADED"
                if target_status == "pending"
                else "REJECTED"
            )
            filled_quantity = (
                command["quantity"]
                if target_status == "applied"
                else command["quantity"] / 2.0
                if target_status == "pending"
                else 0.0
            )
            entry = {
                "targetId": target_id,
                "orderId": order_id,
                "positionId": command["positionId"],
                "orderSide": command["orderSide"],
                "quantity": command["quantity"],
                "filledQuantity": filled_quantity,
                "reduceOnly": True,
                "status": order_status,
                "evidenceRef": f"test-final#order/{order_id}",
                "observedAt": observed,
                "accountId": account_id,
                "environment": environment,
            }
        else:
            continue
        orders.append(entry)
    remaining = sum(item["status"] in {"pending", "failed"} for item in targets)
    return {
        "known": True,
        "status": status,
        "observedAt": observed,
        "evidenceComplete": True,
        "accountId": account_id,
        "environment": environment,
        "targetEvidence": targets,
        "orderEvidence": {
            "complete": True,
            "observedAt": observed,
            "source": "test_final_order_snapshot",
            "accountId": account_id,
            "environment": environment,
            "orders": orders,
        },
        "equityEvidence": {
            "verified": equity_verified,
            "valueUsdt": equity_value,
            "observedAt": observed,
            "source": "test_final_equity_snapshot",
            "accountId": account_id,
            "environment": environment,
        },
        "remainingTargets": remaining,
        "reduceOnlyViolation": False,
    }


def _position_risk_reconciliation_proof(
    authorization,
    order_ids,
    *,
    observed_at,
    reconciliation_id="test-position-risk-reconciliation",
):
    return {
        "reconciliationId": reconciliation_id,
        "evidenceRef": f"test#position-risk/{reconciliation_id}",
        "source": "test_position_risk_reconciliation_snapshot",
        "verified": True,
        "complete": True,
        "positionReconciled": True,
        "riskReconciled": True,
        "accountId": authorization.account_id,
        "environment": authorization.environment.value,
        "observedAt": observed_at,
        "reconciledOrderIds": list(order_ids),
    }


class TimeAndReportTests(unittest.TestCase):
    def test_beijing_0800_daily_window_is_previous_natural_day(self):
        window = model.report_window("2026-12-17T08:00:00+08:00", "daily")
        self.assertEqual(window.kind, "daily")
        self.assertEqual(window.start_utc, "2026-12-15T16:00:00Z")
        self.assertEqual(window.end_utc, "2026-12-16T16:00:00Z")
        self.assertEqual(window.start_beijing, "2026-12-16T00:00:00+08:00")
        self.assertEqual(window.end_beijing, "2026-12-17T00:00:00+08:00")
        self.assertTrue(window.on_schedule)
        self.assertEqual(window.scheduled_run_beijing, "2026-12-17T08:00:00+08:00")
        self.assertTrue(window.complete)

    def test_beijing_0800_weekly_window_is_previous_complete_week(self):
        window = model.report_window("2026-12-21T08:00:00+08:00", "weekly")
        self.assertEqual(window.kind, "weekly")
        self.assertEqual(window.start_utc, "2026-12-13T16:00:00Z")
        self.assertEqual(window.end_utc, "2026-12-20T16:00:00Z")
        self.assertEqual(window.start_beijing, "2026-12-14T00:00:00+08:00")
        self.assertEqual(window.end_beijing, "2026-12-21T00:00:00+08:00")
        self.assertTrue(window.on_schedule)
        self.assertTrue(window.complete)
        late = model.report_window("2026-12-21T08:01:00+08:00", "weekly")
        self.assertFalse(late.on_schedule)

    def test_next_report_run_is_strict_by_default(self):
        before = model.next_report_run("2026-12-17T07:59:59+08:00", "daily")
        self.assertEqual(before["runAtBeijing"], "2026-12-17T08:00:00+08:00")
        at_exact = model.next_report_run("2026-12-17T08:00:00+08:00", "daily")
        self.assertEqual(at_exact["runAtBeijing"], "2026-12-18T08:00:00+08:00")
        inclusive = model.next_report_run(
            "2026-12-17T08:00:00+08:00",
            "daily",
            inclusive=True,
        )
        self.assertEqual(inclusive["runAtBeijing"], "2026-12-17T08:00:00+08:00")
        weekly = model.next_report_run("2026-12-17T08:00:00+08:00", "weekly")
        self.assertEqual(weekly["runAtBeijing"], "2026-12-21T08:00:00+08:00")

    def test_period_bounds_and_settlement_cycle_preserve_utc_and_beijing_distinction(self):
        as_of = "2026-12-17T12:00:00+08:00"
        today = model.period_bounds(as_of, "today")
        yesterday = model.period_bounds(as_of, "yesterday")
        week = model.period_bounds(as_of, "week")
        month = model.period_bounds(as_of, "month")
        cumulative = model.period_bounds(
            as_of,
            "cumulative",
            inception="2026-12-13T00:00:00+08:00",
        )
        self.assertEqual(today.start_utc, "2026-12-16T16:00:00Z")
        self.assertFalse(today.complete)
        self.assertEqual(yesterday.start_utc, "2026-12-15T16:00:00Z")
        self.assertEqual(yesterday.end_utc, "2026-12-16T16:00:00Z")
        self.assertTrue(yesterday.complete)
        self.assertEqual(week.start_utc, "2026-12-13T16:00:00Z")
        self.assertEqual(month.start_utc, "2026-11-30T16:00:00Z")
        self.assertTrue(cumulative.complete)
        cycle = model.settlement_cycle("2026-12-15T16:30:00Z")
        self.assertEqual(cycle["startUtc"], "2026-12-15T16:00:00Z")
        self.assertEqual(cycle["endUtc"], "2026-12-16T00:00:00Z")
        self.assertEqual(model.to_beijing("2026-12-15T16:30:00Z").date().isoformat(), "2026-12-16")
        self.assertEqual(model.to_utc("2026-12-15T16:30:00Z").date().isoformat(), "2026-12-15")
        with self.assertRaises(ValueError):
            model.period_bounds(as_of, "cumulative")

    def test_operating_report_contains_required_content_and_boundaries(self):
        trades = [
            _trade(
                "start-included",
                "BTC",
                "long",
                "2026-12-15T16:00:00Z",
                gross=2.0,
                fees=0.1,
                funding=0.02,
                deviation=0.05,
                expected=1.5,
            ),
            _trade(
                "inside-abnormal",
                "XAU",
                "short",
                "2026-12-16T08:00:00Z",
                gross=-1.0,
                fees=0.1,
                expected=-0.8,
                abnormal=True,
                abnormal_reason="partial_fill",
            ),
            _trade(
                "end-excluded",
                "QQQ",
                "long",
                "2026-12-16T16:00:00Z",
                gross=2.5,
                fees=0.1,
                expected=2.2,
            ),
        ]
        report = model.build_operating_report(
            "daily",
            "2026-12-17T08:00:00+08:00",
            {
                "accountStartEquityUsdt": 200.0,
                "accountEndEquityUsdt": 203.77,
                "coverageComplete": True,
                "trades": trades,
                "capitalFlows": [
                    {
                        "at": "2026-12-16T01:00:00Z",
                        "amountUsdt": 3.0,
                        "type": "deposit",
                    }
                ],
                "protectionEvents": [
                    {
                        "at": "2026-12-16T09:00:00Z",
                        "level": "risk_reduced",
                        "reason": "drawdown_5pct",
                    }
                ],
                "newFactors": [{"at": "2026-12-16T10:00:00Z", "id": "factor-a"}],
                "failedExperiments": [{"at": "2026-12-16T11:00:00Z", "id": "exp-fail"}],
                "strategyHealth": [{"strategyId": "strategy:test", "status": "paused"}],
                "followUpTasks": [{"taskId": "task-a", "status": "open"}],
                "decisions": [],
            },
        )
        self.assertTrue(report["complete"])
        self.assertTrue(report["scheduled"])
        self.assertEqual(report["tradeCount"], 2)
        self.assertAlmostEqual(report["netPnlUsdt"], 0.77)
        self.assertAlmostEqual(report["feesUsdt"], 0.2)
        self.assertAlmostEqual(report["capitalChangeUsdt"], 3.77)
        self.assertTrue(report["accountReconciled"])
        self.assertEqual(report["bestTrade"]["tradeId"], "start-included")
        self.assertEqual(report["worstTrade"]["tradeId"], "inside-abnormal")
        self.assertAlmostEqual(report["expectationDeviationUsdt"], 0.07)
        self.assertEqual(len(report["abnormalFills"]), 1)
        self.assertEqual(len(report["protectionTriggers"]), 1)
        self.assertEqual(len(report["newFactors"]), 1)
        self.assertEqual(len(report["failedExperiments"]), 1)
        self.assertEqual(len(report["strategyHealth"]), 1)
        self.assertEqual(len(report["followUpTasks"]), 1)
        self.assertFalse(report["aiSupplement"]["used"])
        for key in (
            "netPnlUsdt",
            "capitalChangeUsdt",
            "feesUsdt",
            "bestTrade",
            "worstTrade",
            "expectationDeviationUsdt",
            "abnormalFills",
            "protectionTriggers",
            "newFactors",
            "failedExperiments",
            "strategyHealth",
            "followUpTasks",
            "noTradeReason",
        ):
            self.assertIn(key, report)

    def test_weekly_report_and_no_trade_reason_never_fabricate(self):
        weekly = model.build_operating_report(
            "weekly",
            "2026-12-21T08:00:00+08:00",
            {
                "accountStartEquityUsdt": 200.0,
                "accountEndEquityUsdt": 200.0,
                "trades": [],
                "decisions": [],
            },
        )
        self.assertTrue(weekly["scheduled"])
        self.assertFalse(weekly["noTradeReasonKnown"])
        self.assertEqual(weekly["noTradeReason"], "unknown_no_trade_reason")
        review = weekly["profitabilityReview"]
        self.assertFalse(review["profitabilityClaimed"])
        self.assertFalse(review["reviewComplete"])
        self.assertFalse(review["allComponentsAvailable"])
        self.assertFalse(review["components"]["drawdown"])
        self.assertFalse(review["components"]["fullCosts"])
        self.assertFalse(review["components"]["capitalOpportunity"])
        self.assertFalse(review["components"]["outOfSample"])
        self.assertFalse(review["components"]["concentration"])
        self.assertIsNone(review["drawdown"]["maxDrawdownUsdt"])
        self.assertIsNone(review["drawdown"]["maxDrawdownPct"])
        self.assertFalse(review["fullCosts"]["complete"])
        self.assertIsNone(review["fullCosts"]["capitalOpportunityUsdt"])
        self.assertIsNone(review["fullCosts"]["operatingCostUsd"])
        self.assertIsNone(review["fullCosts"]["netTotalCostUsdt"])
        self.assertFalse(review["capitalOpportunity"]["available"])
        self.assertIsNone(review["capitalOpportunity"]["costUsdt"])
        self.assertFalse(review["outOfSample"]["available"])
        self.assertIsNone(review["outOfSample"]["netPnlUsdt"])
        self.assertFalse(review["concentration"]["available"])
        self.assertIsNone(review["concentration"]["maxProductRiskFraction"])
        explained = model.build_operating_report(
            "daily",
            "2026-12-17T08:00:00+08:00",
            {
                "accountStartEquityUsdt": 200.0,
                "accountEndEquityUsdt": 200.0,
                "trades": [],
                "decisions": [
                    {
                        "at": "2026-12-16T01:00:00Z",
                        "symbol": "BTC",
                        "decision": "wait",
                        "reason": "cost_gate_not_passed",
                    },
                    {
                        "at": "2026-12-16T02:00:00Z",
                        "symbol": "XAU",
                        "decision": "reject",
                        "reason": "risk_budget_insufficient",
                    },
                ],
            },
        )
        self.assertTrue(explained["noTradeReasonKnown"])
        self.assertIn("cost_gate_not_passed x1", explained["noTradeReason"])
        self.assertIn("risk_budget_insufficient x1", explained["noTradeReason"])

    def test_weekly_profitability_review_requires_and_reports_complete_components(self):
        inputs = {
            "drawdown": {
                "maxDrawdownUsdt": 1.2,
                "maxDrawdownPct": 0.6,
                "evidenceRef": "fixture#drawdown",
            },
            "capitalOpportunity": {
                "annualRate": 0.05,
                "costUsdt": 0.05,
                "evidenceRef": "fixture#capital",
            },
            "operatingCostUsd": 0.0,
            "outOfSample": {
                "available": True,
                "independent": True,
                "netPnlUsdt": 0.21,
                "capitalUsdt": 200.0,
                "elapsedDays": 7.0,
                "evidenceRef": "fixture#oos",
            },
            "concentration": {
                "maxProductRiskFraction": 0.25,
                "maxTradePnlShare": 0.4,
                "evidenceRef": "fixture#concentration",
            },
        }
        source = {
            "accountStartEquityUsdt": 200.0,
            "accountEndEquityUsdt": 200.0,
            "coverageComplete": True,
            "trades": [],
            "profitabilityReviewInputs": inputs,
        }
        review = model.build_operating_report(
            "weekly",
            "2026-12-21T08:00:00+08:00",
            source,
        )["profitabilityReview"]
        self.assertTrue(review["reviewComplete"])
        self.assertTrue(review["allComponentsAvailable"])
        self.assertEqual(review["missingComponents"], [])
        self.assertFalse(review["profitabilityClaimed"])
        self.assertTrue(review["drawdown"]["available"])
        self.assertAlmostEqual(review["drawdown"]["maxDrawdownUsdt"], 1.2)
        self.assertAlmostEqual(review["drawdown"]["maxDrawdownPct"], 0.6)
        self.assertTrue(review["capitalOpportunity"]["available"])
        self.assertAlmostEqual(review["capitalOpportunity"]["costUsdt"], 0.05)
        self.assertTrue(review["fullCosts"]["complete"])
        self.assertAlmostEqual(review["fullCosts"]["capitalOpportunityUsdt"], 0.05)
        self.assertAlmostEqual(review["fullCosts"]["operatingCostUsd"], 0.0)
        self.assertAlmostEqual(review["fullCosts"]["netTotalCostUsdt"], 0.05)
        self.assertTrue(review["outOfSample"]["available"])
        self.assertTrue(review["outOfSample"]["independent"])
        self.assertAlmostEqual(review["outOfSample"]["netPnlUsdt"], 0.21)
        oos_plausibility_bound = 200.0 * 10.0 * 7.0 / 365.0
        self.assertAlmostEqual(
            review["outOfSample"]["maxAbsNetPnlUsdt"],
            oos_plausibility_bound,
        )
        self.assertTrue(review["outOfSample"]["withinPlausibilityBounds"])
        self.assertAlmostEqual(
            review["outOfSample"]["annualizedReturnRate"],
            0.21 / 200.0 * 365.0 / 7.0,
        )
        self.assertAlmostEqual(review["concentration"]["maxProductRiskFraction"], 0.25)
        self.assertAlmostEqual(review["concentration"]["maxTradePnlShare"], 0.4)
        incomplete_inputs = {
            **inputs,
            "outOfSample": {
                **inputs["outOfSample"],
                "independent": False,
            },
        }
        incomplete_inputs.pop("operatingCostUsd")
        incomplete = model.build_operating_report(
            "weekly",
            "2026-12-21T08:00:00+08:00",
            {**source, "profitabilityReviewInputs": incomplete_inputs},
        )["profitabilityReview"]
        self.assertFalse(incomplete["reviewComplete"])
        self.assertIn("outOfSample", incomplete["missingComponents"])
        self.assertIn("fullCosts", incomplete["missingComponents"])
        self.assertFalse(incomplete["outOfSample"]["available"])
        self.assertIn("independent", incomplete["outOfSample"]["missingFields"])
        self.assertFalse(incomplete["fullCosts"]["complete"])
        self.assertIsNone(incomplete["fullCosts"]["netTotalCostUsdt"])
        self.assertAlmostEqual(
            review["fullCosts"]["netAfterFullCostsUsdt"],
            -0.05,
        )

        def with_inputs(mutator, *, source_override=None):
            candidate_inputs = copy.deepcopy(inputs)
            mutator(candidate_inputs)
            candidate_source = copy.deepcopy(source_override or source)
            candidate_source["profitabilityReviewInputs"] = candidate_inputs
            return model.build_operating_report(
                "weekly",
                "2026-12-21T08:00:00+08:00",
                candidate_source,
            )["profitabilityReview"]

        invalid_cases = (
            (
                "drawdown_pct_range",
                lambda value: value["drawdown"].update(maxDrawdownPct=101.0),
                "drawdown",
            ),
            (
                "drawdown_derived_mismatch",
                lambda value: value["drawdown"].update(maxDrawdownPct=5.0),
                "drawdown",
            ),
            (
                "annual_rate_range",
                lambda value: value["capitalOpportunity"].update(annualRate=1.01),
                "capitalOpportunity",
            ),
            (
                "capital_cost_rate_cap",
                lambda value: value["capitalOpportunity"].update(costUsdt=0.3),
                "capitalOpportunity",
            ),
            (
                "operating_cost_range",
                lambda value: value.update(operatingCostUsd=201.0),
                "fullCosts",
            ),
            (
                "concentration_range",
                lambda value: value["concentration"].update(
                    maxTradePnlShare=1.01
                ),
                "concentration",
            ),
            (
                "malformed_rate",
                lambda value: value["capitalOpportunity"].update(
                    annualRate="not-a-number"
                ),
                "capitalOpportunity",
            ),
            (
                "out_of_sample_absurd_positive",
                lambda value: value["outOfSample"].update(
                    netPnlUsdt=1e12
                ),
                "outOfSample",
            ),
            (
                "out_of_sample_absurd_negative",
                lambda value: value["outOfSample"].update(
                    netPnlUsdt=-1e12
                ),
                "outOfSample",
            ),
            (
                "out_of_sample_capital_range",
                lambda value: value["outOfSample"].update(
                    capitalUsdt=1_000_001.0
                ),
                "outOfSample",
            ),
            (
                "out_of_sample_period_range",
                lambda value: value["outOfSample"].update(
                    elapsedDays=4000.0
                ),
                "outOfSample",
            ),
        )
        for name, mutator, component in invalid_cases:
            invalid = with_inputs(mutator)
            self.assertFalse(invalid["reviewComplete"], name)
            self.assertFalse(invalid["allComponentsAvailable"], name)
            self.assertIn(component, invalid["missingComponents"], name)
            self.assertTrue(invalid["validationErrors"], name)
            self.assertFalse(invalid["profitabilityClaimed"], name)

        zero_boundary = with_inputs(
            lambda value: (
                value["drawdown"].update(
                    maxDrawdownUsdt=0.0,
                    maxDrawdownPct=0.0,
                ),
                value["capitalOpportunity"].update(
                    annualRate=0.0,
                    costUsdt=0.0,
                ),
                value.update(operatingCostUsd=0.0),
                value["concentration"].update(
                    maxProductRiskFraction=0.0,
                    maxTradePnlShare=0.0,
                ),
            )
        )
        self.assertTrue(zero_boundary["reviewComplete"])
        maximum_boundary = with_inputs(
            lambda value: (
                value["drawdown"].update(
                    maxDrawdownUsdt=200.0,
                    maxDrawdownPct=100.0,
                ),
                value["capitalOpportunity"].update(
                    annualRate=1.0,
                    costUsdt=200.0 * 7.0 / 365.0,
                ),
                value.update(operatingCostUsd=0.0),
                value["concentration"].update(
                    maxProductRiskFraction=1.0,
                    maxTradePnlShare=1.0,
                ),
            )
        )
        self.assertTrue(maximum_boundary["reviewComplete"])

        positive_oos_bound = with_inputs(
            lambda value: value["outOfSample"].update(
                netPnlUsdt=oos_plausibility_bound
            )
        )
        self.assertTrue(positive_oos_bound["reviewComplete"])
        negative_oos_bound = with_inputs(
            lambda value: value["outOfSample"].update(
                netPnlUsdt=-oos_plausibility_bound
            )
        )
        self.assertTrue(negative_oos_bound["reviewComplete"])
        beyond_oos_bound = with_inputs(
            lambda value: value["outOfSample"].update(
                netPnlUsdt=oos_plausibility_bound + 0.01
            )
        )
        self.assertFalse(beyond_oos_bound["reviewComplete"])
        self.assertIn("outOfSample", beyond_oos_bound["missingComponents"])

        missing_oos_bounds = with_inputs(
            lambda value: (
                value["outOfSample"].pop("capitalUsdt"),
                value["outOfSample"].pop("elapsedDays"),
            )
        )
        self.assertFalse(missing_oos_bounds["reviewComplete"])
        self.assertFalse(missing_oos_bounds["outOfSample"]["available"])
        self.assertEqual(
            missing_oos_bounds["outOfSample"]["reason"],
            "independent_oos_bounds_missing",
        )
        self.assertIn(
            "capitalUsdt",
            missing_oos_bounds["outOfSample"]["missingFields"],
        )
        self.assertIn(
            "elapsedDays",
            missing_oos_bounds["outOfSample"]["missingFields"],
        )

    def test_operating_report_requires_explicit_coverage_and_unique_trade_ids(self):
        missing_coverage = model.build_operating_report(
            "daily",
            "2026-12-17T08:00:00+08:00",
            {
                "accountStartEquityUsdt": 200.0,
                "accountEndEquityUsdt": 200.0,
                "trades": [],
            },
        )
        self.assertFalse(missing_coverage["coverageComplete"])
        self.assertFalse(missing_coverage["complete"])
        duplicate_trade = _trade(
            "duplicate",
            "BTC",
            "long",
            "2026-12-16T02:00:00Z",
            gross=1.0,
            fees=0.1,
            expected=0.8,
        )
        with self.assertRaisesRegex(ValueError, "tradeIds must be unique"):
            model.build_operating_report(
                "daily",
                "2026-12-17T08:00:00+08:00",
                {
                    "accountStartEquityUsdt": 200.0,
                    "accountEndEquityUsdt": 200.0,
                    "coverageComplete": True,
                    "trades": [duplicate_trade, dict(duplicate_trade)],
                },
            )
        other_environment = dict(duplicate_trade)
        other_environment["tradeId"] = "other-environment"
        other_environment["environment"] = "live"
        with self.assertRaisesRegex(ValueError, "mixed_environments"):
            model.build_operating_report(
                "daily",
                "2026-12-17T08:00:00+08:00",
                {
                    "accountStartEquityUsdt": 200.0,
                    "accountEndEquityUsdt": 200.0,
                    "coverageComplete": True,
                    "trades": [duplicate_trade, other_environment],
                },
            )


class EnvironmentAndDecisionTests(unittest.TestCase):
    def test_environment_switch_never_starts_or_stops_sessions(self):
        sessions = ({"sessionId": "demo-1", "environment": "demo"},)
        decision = model.switch_environment(
            "demo",
            "shadow",
            running_sessions=sessions,
        )
        self.assertTrue(decision.allowed)
        self.assertTrue(decision.switched)
        self.assertFalse(decision.auto_started)
        self.assertFalse(decision.auto_stopped)
        self.assertEqual(decision.started_strategy_ids, ())
        self.assertEqual(decision.stopped_strategy_ids, ())
        self.assertEqual(decision.session_ids_before, ("demo-1",))
        self.assertEqual(decision.session_ids_after, ("demo-1",))
        policies = {
            env: model.environment_policy(env)
            for env in model.TradingEnvironment
        }
        self.assertFalse(policies[model.TradingEnvironment.SHADOW].shadow_orders)
        self.assertTrue(policies[model.TradingEnvironment.DEMO].demo_orders)
        self.assertFalse(policies[model.TradingEnvironment.DEMO].real_orders)
        self.assertTrue(policies[model.TradingEnvironment.REAL].real_orders)
        self.assertTrue(policies[model.TradingEnvironment.REAL].requires_independent_authorization)
        self.assertEqual(model.DEFAULT_ENVIRONMENT, model.TradingEnvironment.DEMO)

    def test_real_environment_requires_independent_authorization_and_permission(self):
        no_auth = model.switch_environment("demo", "real")
        self.assertFalse(no_auth.allowed)
        self.assertFalse(no_auth.switched)
        self.assertEqual(no_auth.active_environment, model.TradingEnvironment.DEMO)
        self.assertIn("real_independent_authorization_required", no_auth.reasons)
        no_permission = model.switch_environment(
            "demo",
            "real",
            real_authorization=True,
            actor_can_trade=False,
        )
        self.assertFalse(no_permission.allowed)
        self.assertIn("trade_permission_required", no_permission.reasons)
        allowed = model.switch_environment(
            "demo",
            "real",
            real_authorization=True,
            actor_can_trade=True,
        )
        self.assertTrue(allowed.allowed)
        self.assertEqual(allowed.active_environment, model.TradingEnvironment.REAL)
        self.assertFalse(allowed.auto_started)

    def test_decision_trace_explains_trade_wait_and_reject_from_real_checks(self):
        trade = model.evaluate_decision(
            symbol="BTC",
            side=1,
            signal_at="2026-12-16T00:00:00Z",
            triggered=True,
            data_fresh=True,
            evidence_verified=True,
            cost_coverage_usdt=18.0,
            minimum_cost_coverage_usdt=12.0,
            required_risk_usdt=1.0,
            available_risk_usdt=2.0,
            trade_plan=_plan(1),
        )
        wait = model.evaluate_decision(
            symbol="QQQ",
            side=1,
            signal_at="2026-12-16T04:00:00Z",
            triggered=False,
            pending_conditions=("close_above_resistance", "confirm_volume"),
            data_fresh=True,
            evidence_verified=True,
            cost_coverage_usdt=15.0,
            minimum_cost_coverage_usdt=12.0,
            required_risk_usdt=1.0,
            available_risk_usdt=2.0,
            trade_plan=None,
        )
        reject = model.evaluate_decision(
            symbol="XAU",
            side=-1,
            signal_at="2026-12-16T08:00:00Z",
            triggered=True,
            data_fresh=True,
            evidence_verified=True,
            cost_coverage_usdt=4.0,
            minimum_cost_coverage_usdt=12.0,
            required_risk_usdt=1.0,
            available_risk_usdt=0.4,
            trade_plan=_plan(-1),
        )
        self.assertEqual(trade.action, model.DecisionAction.TRADE)
        self.assertTrue(trade.execution_allowed)
        self.assertEqual(wait.action, model.DecisionAction.WAIT)
        self.assertFalse(wait.execution_allowed)
        self.assertEqual(
            wait.pending_conditions,
            ("close_above_resistance", "confirm_volume"),
        )
        self.assertEqual(reject.action, model.DecisionAction.REJECT)
        self.assertEqual(
            reject.failed_checks,
            ("cost_coverage", "risk_budget"),
        )
        self.assertEqual(
            tuple(check.key for check in trade.checks),
            (
                "signal_triggered",
                "data_fresh",
                "evidence_verified",
                "cost_coverage",
                "risk_budget",
                "trade_plan",
            ),
        )
        self.assertIn("18.0000/12.0000", trade.summary)
        self.assertIn("close_above_resistance", wait.summary)
        self.assertIn("cost_coverage,risk_budget", reject.summary)
        stale = model.evaluate_decision(
            symbol="BTC",
            side=1,
            signal_at="2026-12-16T00:00:00Z",
            triggered=False,
            data_fresh=False,
            evidence_verified=True,
            cost_coverage_usdt=20.0,
            minimum_cost_coverage_usdt=10.0,
            required_risk_usdt=0.5,
            available_risk_usdt=1.0,
            trade_plan=None,
        )
        self.assertEqual(stale.action, model.DecisionAction.REJECT)
        self.assertEqual(stale.failed_checks, ("signal_triggered", "data_fresh"))

    def test_decision_recomputation_and_ai_note_do_not_mutate_canonical_decision(self):
        wait = model.evaluate_decision(
            symbol="QQQ",
            side=1,
            signal_at="2026-12-16T04:00:00Z",
            triggered=False,
            pending_conditions=("confirm_volume",),
            data_fresh=True,
            evidence_verified=True,
            cost_coverage_usdt=15.0,
            minimum_cost_coverage_usdt=12.0,
            required_risk_usdt=1.0,
            available_risk_usdt=2.0,
        )
        again = model.evaluate_decision(
            symbol="QQQ",
            side=1,
            signal_at="2026-12-16T04:00:00Z",
            triggered=False,
            pending_conditions=("confirm_volume",),
            data_fresh=True,
            evidence_verified=True,
            cost_coverage_usdt=15.0,
            minimum_cost_coverage_usdt=12.0,
            required_risk_usdt=1.0,
            available_risk_usdt=2.0,
        )
        different = model.evaluate_decision(
            symbol="QQQ",
            side=1,
            signal_at="2026-12-16T04:00:00Z",
            triggered=False,
            pending_conditions=("close_above_resistance",),
            data_fresh=True,
            evidence_verified=True,
            cost_coverage_usdt=15.0,
            minimum_cost_coverage_usdt=12.0,
            required_risk_usdt=1.0,
            available_risk_usdt=2.0,
        )
        self.assertEqual(wait.trace_digest, again.trace_digest)
        self.assertNotEqual(wait.trace_digest, different.trace_digest)
        self.assertNotEqual(wait.summary, different.summary)
        note = model.attach_ai_note(wait, "advisory text", provider="fixture")
        self.assertTrue(note["advisoryOnly"])
        self.assertTrue(note["decisionUnchanged"])
        self.assertEqual(note["canonicalTraceDigest"], wait.trace_digest)

    def test_decision_trade_plan_direction_and_completeness_are_validated(self):
        wrong_side_plan = model.evaluate_decision(
            symbol="BTC",
            side=-1,
            signal_at="2026-12-16T00:00:00Z",
            triggered=True,
            data_fresh=True,
            evidence_verified=True,
            cost_coverage_usdt=18.0,
            minimum_cost_coverage_usdt=12.0,
            required_risk_usdt=1.0,
            available_risk_usdt=2.0,
            trade_plan=_plan(1),
        )
        self.assertEqual(wrong_side_plan.action, model.DecisionAction.REJECT)
        self.assertIn("trade_plan", wrong_side_plan.failed_checks)
        no_exit_plan = {**_plan(1), "exitRules": []}
        missing_exit = model.evaluate_decision(
            symbol="BTC",
            side=1,
            signal_at="2026-12-16T00:00:00Z",
            triggered=True,
            data_fresh=True,
            evidence_verified=True,
            cost_coverage_usdt=18.0,
            minimum_cost_coverage_usdt=12.0,
            required_risk_usdt=1.0,
            available_risk_usdt=2.0,
            trade_plan=no_exit_plan,
        )
        self.assertEqual(missing_exit.action, model.DecisionAction.REJECT)
        self.assertIn("trade_plan", missing_exit.failed_checks)


class StrategyProvenanceTests(unittest.TestCase):
    def test_strategy_version_and_order_trace_are_deterministic_and_fail_closed(self):
        version = _strategy()
        payload = {
            "orderId": "order-1",
            "strategyId": version.strategy_id,
            "version": version.version,
            "quantity": 0.01,
        }
        order = {
            "orderId": "order-1",
            "strategyId": version.strategy_id,
            "version": version.version,
            "definitionDigest": version.definition_digest,
            "evidenceDigest": version.evidence_digest,
            "payload": payload,
            "payloadDigest": model.digest_value(payload),
            "createdAt": "2026-12-16T00:00:00Z",
        }
        traced = model.trace_order(order, (version,))
        self.assertTrue(traced["traceable"])
        self.assertEqual(traced["versionFingerprint"], version.version_fingerprint)
        self.assertEqual(traced["evidenceRefs"], ["fixture#strategy"])
        for key, value in (
            ("definitionDigest", "0" * 64),
            ("evidenceDigest", "1" * 64),
            ("payloadDigest", "2" * 64),
        ):
            invalid = dict(order)
            invalid[key] = value
            with self.assertRaises(model.StrategyTraceError):
                model.trace_order(invalid, (version,))
        with self.assertRaises(model.StrategyTraceError):
            model.trace_order({**order, "version": "9.9.9"}, (version,))

    def test_version_change_and_evidence_change_have_distinct_provenance(self):
        original = _strategy()
        next_version = _strategy(version="1.0.1")
        changed_evidence = _strategy(train_net=11.0)
        self.assertEqual(original.strategy_id, next_version.strategy_id)
        self.assertNotEqual(original.definition_digest, next_version.definition_digest)
        self.assertEqual(original.evidence_digest, next_version.evidence_digest)
        self.assertNotEqual(original.version_fingerprint, next_version.version_fingerprint)
        self.assertEqual(original.definition_digest, changed_evidence.definition_digest)
        self.assertNotEqual(original.evidence_digest, changed_evidence.evidence_digest)


class IncomeCenterTests(unittest.TestCase):
    def _trades(self):
        return [
            _trade(
                "prior",
                "BTC",
                "long",
                "2026-12-13T15:00:00Z",
                gross=1.5,
                fees=0.05,
                funding=0.02,
                deviation=0.03,
                expected=1.3,
                margin=40,
                risk=0.6,
            ),
            _trade(
                "btc",
                "BTC",
                "long",
                "2026-12-15T16:30:00Z",
                gross=3.0,
                fees=0.1,
                funding=0.02,
                deviation=0.05,
                expected=2.5,
                margin=60,
                risk=0.8,
            ),
            _trade(
                "xau",
                "XAU",
                "short",
                "2026-12-16T02:00:00Z",
                gross=-1.5,
                fees=0.08,
                funding=-0.02,
                deviation=0.04,
                expected=-1.2,
                margin=35,
                risk=0.7,
            ),
            _trade(
                "qqq",
                "QQQ",
                "long",
                "2026-12-16T16:00:00Z",
                gross=2.2,
                fees=0.07,
                funding=0.03,
                deviation=0.03,
                expected=2.0,
                margin=45,
                risk=0.75,
            ),
            _trade(
                "spy",
                "SPY",
                "short",
                "2026-12-17T00:00:00Z",
                gross=-0.8,
                fees=0.1,
                funding=-0.01,
                deviation=0.04,
                expected=-0.6,
                margin=30,
                risk=0.65,
            ),
        ]

    def test_income_periods_calendar_attribution_metrics_and_boundaries(self):
        result = model.calculate_income_center(
            "2026-12-17T04:00:00Z",
            self._trades(),
            inception="2026-12-12T16:00:00Z",
            principal_usdt=200.0,
            risk_budget_usdt=4.0,
            decisions=[
                {
                    "at": "2026-12-14T02:00:00Z",
                    "symbol": "BTC",
                    "decision": "wait",
                    "reason": "signal_not_triggered",
                }
            ],
        )
        periods = result["periods"]
        self.assertEqual(set(periods), set(model.INCOME_PERIODS))
        self.assertAlmostEqual(periods["today"]["netPnlUsdt"], 1.18)
        self.assertAlmostEqual(periods["yesterday"]["netPnlUsdt"], 1.23)
        self.assertAlmostEqual(periods["week"]["netPnlUsdt"], 2.41)
        self.assertAlmostEqual(periods["month"]["netPnlUsdt"], 3.85)
        self.assertAlmostEqual(periods["cumulative"]["netPnlUsdt"], 3.85)
        self.assertTrue(periods["yesterday"]["complete"])
        self.assertFalse(periods["today"]["complete"])
        self.assertAlmostEqual(periods["cumulative"]["actualPrincipalReturnPct"], 1.925)
        self.assertAlmostEqual(periods["cumulative"]["totalEquityUsdt"], 203.85)
        total = result["attribution"]["total"]
        self.assertAlmostEqual(total["netPnlUsdt"], 3.85)
        self.assertAlmostEqual(total["grossPnlUsdt"], 4.4)
        self.assertAlmostEqual(total["feesUsdt"], 0.4)
        self.assertAlmostEqual(total["fundingUsdt"], 0.04)
        self.assertAlmostEqual(total["executionDeviationUsdt"], 0.19)
        self.assertTrue(
            math.isclose(
                total["netPnlUsdt"],
                total["grossPnlUsdt"]
                - total["feesUsdt"]
                + total["fundingUsdt"]
                - total["executionDeviationUsdt"],
                abs_tol=1e-12,
            )
        )
        self.assertAlmostEqual(result["attribution"]["bySide"]["long"]["netPnlUsdt"], 6.44)
        self.assertAlmostEqual(result["attribution"]["bySide"]["short"]["netPnlUsdt"], -2.59)
        self.assertEqual(
            set(result["attribution"]["byProduct"]),
            {"BTC", "XAU", "QQQ", "SPY"},
        )
        metrics = result["metrics"]
        self.assertAlmostEqual(metrics["maxDrawdownUsdt"], 1.64)
        self.assertEqual(metrics["longestLosingStreak"], 1)
        self.assertEqual(metrics["worstTradeId"], "xau")
        self.assertAlmostEqual(metrics["worstTradeNetPnlUsdt"], -1.64)
        self.assertAlmostEqual(metrics["highestMarginUsedUsdt"], 60.0)
        self.assertAlmostEqual(metrics["maximumSingleTradeRiskUsdt"], 0.8)
        self.assertAlmostEqual(metrics["riskBudgetUtilizationPct"], 20.0)
        self.assertAlmostEqual(metrics["adverseLossStressFixture"]["stressLossUsdt"], -7.77)
        self.assertEqual(len(result["calendar"]), 5)
        boundary = next(item for item in result["trades"] if item["tradeId"] == "btc")
        self.assertEqual(boundary["beijingDate"], "2026-12-16")
        self.assertEqual(boundary["utcDate"], "2026-12-15")
        self.assertEqual(boundary["settlementCycleStartUtc"], "2026-12-15T16:00:00Z")
        day14 = next(item for item in result["calendar"] if item["beijingDate"] == "2026-12-14")
        self.assertEqual(day14["tradeCount"], 0)
        self.assertEqual(day14["noTradeReason"], ["signal_not_triggered"])
        self.assertEqual(len(result["settlementCycles"]), 5)

    def test_consecutive_loss_streak_and_invalid_income_are_handled(self):
        trades = [
            _trade("l1", "BTC", "long", "2026-12-16T01:00:00Z", gross=-1, fees=0.1),
            _trade("l2", "BTC", "long", "2026-12-16T02:00:00Z", gross=-0.5, fees=0.1),
            _trade("l3", "BTC", "long", "2026-12-16T03:00:00Z", gross=-0.2, fees=0.1),
            _trade("w", "BTC", "long", "2026-12-16T04:00:00Z", gross=2.0, fees=0.1),
            _trade("l4", "BTC", "long", "2026-12-16T05:00:00Z", gross=-0.3, fees=0.1),
        ]
        result = model.calculate_income_center(
            "2026-12-17T00:00:00Z",
            trades,
            inception="2026-12-16T00:00:00Z",
        )
        self.assertEqual(result["metrics"]["longestLosingStreak"], 3)
        bad = dict(trades[0])
        bad["netPnlUsdt"] = 99.0
        with self.assertRaises(ValueError):
            model.calculate_income_center(
                "2026-12-17T00:00:00Z",
                [bad],
                inception="2026-12-16T00:00:00Z",
            )
        negative_fee = dict(trades[0])
        negative_fee["feesUsdt"] = -1.0
        with self.assertRaises(ValueError):
            model.calculate_income_center(
                "2026-12-17T00:00:00Z",
                [negative_fee],
                inception="2026-12-16T00:00:00Z",
            )

    def test_period_end_is_exclusive_for_yesterday_and_inclusive_for_today(self):
        trades = [
            _trade(
                "midnight",
                "BTC",
                "long",
                "2026-12-16T16:00:00Z",
                gross=1.0,
                fees=0.0,
            )
        ]
        result = model.calculate_income_center(
            "2026-12-17T12:00:00+08:00",
            trades,
            inception="2026-12-15T16:00:00Z",
        )
        self.assertEqual(result["periods"]["yesterday"]["tradeCount"], 0)
        self.assertEqual(result["periods"]["today"]["tradeCount"], 1)

    def test_portfolio_exposure_uses_overlapping_intervals_and_period_attribution(self):
        first = _trade(
            "overlap-a",
            "BTC",
            "long",
            "2026-12-16T01:00:00Z",
            gross=2.0,
            fees=0.1,
            margin=60.0,
            risk=0.8,
        )
        first["openedAt"] = "2026-12-15T20:00:00Z"
        second = _trade(
            "overlap-b",
            "XAU",
            "short",
            "2026-12-16T02:00:00Z",
            gross=-1.0,
            fees=0.1,
            margin=40.0,
            risk=0.6,
        )
        second["openedAt"] = "2026-12-15T23:00:00Z"
        third = _trade(
            "today-c",
            "SPY",
            "long",
            "2026-12-16T18:00:00Z",
            gross=1.0,
            fees=0.1,
            margin=90.0,
            risk=0.2,
        )
        third["openedAt"] = "2026-12-16T17:00:00Z"
        result = model.calculate_income_center(
            "2026-12-17T12:00:00+08:00",
            [first, second, third],
            inception="2026-12-15T16:00:00Z",
            risk_budget_usdt=4.0,
        )
        metrics = result["metrics"]
        self.assertAlmostEqual(metrics["highestSingleTradeMarginUsdt"], 90.0)
        self.assertAlmostEqual(metrics["highestMarginUsedUsdt"], 100.0)
        self.assertAlmostEqual(metrics["maximumSingleTradeRiskUsdt"], 0.8)
        self.assertAlmostEqual(metrics["maximumPortfolioRiskUsdt"], 1.4)
        self.assertAlmostEqual(metrics["riskBudgetUtilizationPct"], 35.0)
        self.assertEqual(
            set(result["periodAttribution"]["yesterday"]["byProduct"]),
            {"BTC", "XAU"},
        )
        self.assertEqual(
            set(result["periodAttribution"]["today"]["byProduct"]),
            {"SPY"},
        )
        self.assertEqual(
            set(result["periodAttribution"]["cumulative"]["byProduct"]),
            {"BTC", "XAU", "SPY"},
        )

    def test_income_cohort_requires_account_environment_and_rejects_mixed_sources(self):
        first = _trade(
            "cohort-a",
            "BTC",
            "long",
            "2026-12-16T01:00:00Z",
            gross=1.0,
            fees=0.1,
        )
        second = _trade(
            "cohort-b",
            "XAU",
            "short",
            "2026-12-16T02:00:00Z",
            gross=-0.5,
            fees=0.1,
        )
        missing_account = {key: value for key, value in first.items() if key != "accountId"}
        self.assertFalse(model.validate_income_trade_cohort([missing_account])["ok"])
        with self.assertRaisesRegex(ValueError, "missing_account_id"):
            model.calculate_income_center(
                "2026-12-17T00:00:00Z",
                [missing_account],
                inception="2026-12-16T00:00:00Z",
            )
        missing_environment = {key: value for key, value in first.items() if key != "environment"}
        with self.assertRaisesRegex(ValueError, "missing_or_invalid_environment"):
            model.calculate_income_center(
                "2026-12-17T00:00:00Z",
                [missing_environment],
                inception="2026-12-16T00:00:00Z",
            )
        other_account = {**second, "accountId": "other-account"}
        cohort = model.validate_income_trade_cohort([first, other_account])
        self.assertFalse(cohort["ok"])
        self.assertEqual(cohort["blockers"], ["mixed_accounts"])
        with self.assertRaisesRegex(ValueError, "mixed_accounts"):
            model.calculate_income_center(
                "2026-12-17T00:00:00Z",
                [first, other_account],
                inception="2026-12-16T00:00:00Z",
            )
        other_environment = {**second, "environment": "live"}
        mixed_environment_cohort = model.validate_income_trade_cohort(
            [first, other_environment]
        )
        self.assertEqual(
            mixed_environment_cohort["blockers"],
            ["mixed_environments"],
        )
        with self.assertRaisesRegex(ValueError, "mixed_environments"):
            model.calculate_income_center(
                "2026-12-17T00:00:00Z",
                [first, other_environment],
                inception="2026-12-16T00:00:00Z",
            )
        live_first = {**first, "environment": "real"}
        aliased = {**second, "environment": "live"}
        valid = model.calculate_income_center(
            "2026-12-17T00:00:00Z",
            [live_first, aliased],
            inception="2026-12-16T00:00:00Z",
        )
        self.assertEqual(valid["accountId"], "fixture-account-demo")
        self.assertEqual(valid["environment"], "live")
        self.assertTrue(valid["cohort"]["ok"])
        with self.assertRaisesRegex(ValueError, "missing_account_id"):
            model.calculate_income_center(
                "2026-12-17T00:00:00Z",
                [],
                inception="2026-12-16T00:00:00Z",
            )
        empty = model.calculate_income_center(
            "2026-12-17T00:00:00Z",
            [],
            inception="2026-12-16T00:00:00Z",
            account_id="empty-account",
            environment="backtest",
        )
        self.assertTrue(empty["cohort"]["ok"])
        self.assertEqual(empty["accountId"], "empty-account")
        self.assertEqual(empty["environment"], "backtest")
        self.assertEqual(empty["periods"]["today"]["tradeCount"], 0)
        self.assertEqual(empty["metrics"]["endingEquityUsdt"], 200.0)
        with self.assertRaisesRegex(ValueError, "account_mismatch"):
            model.calculate_income_center(
                "2026-12-17T00:00:00Z",
                [first],
                inception="2026-12-16T00:00:00Z",
                account_id="other-account",
                environment="demo",
            )
        with self.assertRaisesRegex(ValueError, "environment_mismatch"):
            model.calculate_income_center(
                "2026-12-17T00:00:00Z",
                [first],
                inception="2026-12-16T00:00:00Z",
                account_id="fixture-account-demo",
                environment="live",
            )
        missing_with_expectation = model.validate_income_trade_cohort(
            [missing_account],
            account_id="fixture-account-demo",
            environment="demo",
        )
        self.assertEqual(
            missing_with_expectation["blockers"],
            ["missing_account_id:0"],
        )


class ChartLayerAndAiTaskTests(unittest.TestCase):
    def test_chart_layer_matrix_requires_evidence_and_clickback(self):
        markers = [
            _marker(
                f"marker-{spec.key}",
                spec.key,
                provenance=(
                    "cached_evidence"
                    if spec.key == "actual_fill" or index % 2 == 0
                    else "deterministic_offline_fixture"
                ),
                final_pnl=1.25 if spec.key == "actual_fill" else None,
            )
            for index, spec in enumerate(model.CHART_LAYER_SPECS)
        ]
        matrix = model.chart_layer_matrix(markers)
        self.assertEqual(matrix["markerCount"], 12)
        self.assertEqual(len(matrix["layers"]), 12)
        self.assertEqual(len(matrix["defaultEnabled"]), 5)
        self.assertTrue(matrix["allMarkersCarryEvidence"])
        self.assertTrue(all(item["markerCount"] == 1 for item in matrix["layers"]))
        clickback = model.chart_marker_clickback("marker-actual_fill", markers)
        self.assertEqual(clickback["finalPnlUsdt"], 1.25)
        self.assertEqual(clickback["orderRefs"], ["order-marker-actual_fill"])
        self.assertEqual(
            clickback["marker"]["fillClassification"],
            "historical_model_fill",
        )
        self.assertFalse(clickback["marker"]["exchangeFill"])
        toggles = model.enabled_chart_layers({"support": False, "trend": True})
        self.assertFalse(toggles["layers"]["support"])
        self.assertTrue(toggles["layers"]["trend"])
        self.assertFalse(toggles["defaultOnly"])
        with self.assertRaises(ValueError):
            model.enabled_chart_layers({"unknown": True})
        broken = dict(markers[0])
        broken["evidence"] = {"factorSnapshot": {}}
        with self.assertRaises(model.LayerEvidenceError):
            model.chart_layer_matrix([broken])
        empty_market = dict(markers[1])
        empty_market["evidence"] = {
            **markers[1]["evidence"],
            "marketSnapshot": {},
        }
        with self.assertRaises(model.LayerEvidenceError):
            model.chart_layer_matrix([empty_market])
        missing_zone = dict(markers[0])
        missing_zone.pop("zone")
        with self.assertRaises(model.LayerEvidenceError):
            model.chart_layer_matrix([missing_zone])
        wrong_fill = dict(markers[5])
        wrong_fill["fillClassification"] = "exchange_fill"
        wrong_fill["exchangeFill"] = False
        with self.assertRaises(model.LayerEvidenceError):
            model.chart_layer_matrix([wrong_fill])
        with self.assertRaises(model.LayerEvidenceError):
            model.chart_marker_clickback("missing", markers)

    def test_ai_task_fixture_has_all_stages_no_reasoning_and_no_fabricated_progress(self):
        task = model.build_ai_task_fixture()
        self.assertEqual([item["stage"] for item in task["stages"]], list(model.AI_RESEARCH_STAGES))
        self.assertEqual(task["status"], "completed")
        self.assertEqual(task["progressFraction"], 1.0)
        self.assertEqual(task["apiCalls"], 2)
        self.assertEqual(task["estimatedCostUsd"], 0.02)
        self.assertFalse(task["internalReasoningExposed"])
        completed_times = [
            model.to_utc(stage["completedAt"]) for stage in task["stages"]
        ]
        self.assertLessEqual(
            max(completed_times),
            model.to_utc("2026-12-17T00:00:00Z"),
        )
        self.assertEqual(completed_times, sorted(completed_times))
        for previous, current in zip(task["stages"], task["stages"][1:]):
            self.assertLessEqual(
                model.to_utc(previous["completedAt"]),
                model.to_utc(current["startedAt"]),
            )
        revalidated = model.validate_ai_task(task)
        self.assertEqual(revalidated["taskDigest"], task["taskDigest"])
        tampered = {**task, "taskDigest": "0" * 64}
        with self.assertRaises(ValueError):
            model.validate_ai_task(tampered)
        base = {
            key: value
            for key, value in task.items()
            if key not in {"taskDigest", "progressFraction", "completedStageCount"}
        }
        planned_failed = {**base, "status": "planned"}
        planned_failed["stages"] = [
            {
                "stage": "input",
                "status": "failed",
                "startedAt": "2026-12-16T23:59:00Z",
                "failedAt": "2026-12-16T23:59:00Z",
                "reason": "fixture_failure",
            },
            *[
                {"stage": stage, "status": "pending"}
                for stage in model.AI_RESEARCH_STAGES[1:]
            ],
        ]
        with self.assertRaises(ValueError):
            model.validate_ai_task(planned_failed)
        reversed_completion = {**base, "status": "completed"}
        reversed_completion["stages"] = [dict(stage) for stage in task["stages"]]
        reversed_completion["stages"][0]["startedAt"] = "2026-12-16T23:51:00Z"
        reversed_completion["stages"][0]["completedAt"] = "2026-12-16T23:50:00Z"
        with self.assertRaisesRegex(ValueError, "completedAt precedes startedAt"):
            model.validate_ai_task(reversed_completion)
        out_of_order = {**base, "status": "completed"}
        out_of_order["stages"] = [dict(stage) for stage in task["stages"]]
        out_of_order["stages"][1]["startedAt"] = "2026-12-16T23:49:00Z"
        out_of_order["stages"][1]["completedAt"] = "2026-12-16T23:49:30Z"
        with self.assertRaisesRegex(ValueError, "timestamps are not monotonic"):
            model.validate_ai_task(out_of_order)
        failed_before_start = {**base, "status": "failed"}
        failed_before_start["stages"] = [
            task["stages"][0],
            {
                "stage": "data_check",
                "status": "failed",
                "startedAt": "2026-12-16T23:52:00Z",
                "failedAt": "2026-12-16T23:51:00Z",
                "reason": "fixture_failure",
            },
            *[
                {"stage": stage, "status": "pending"}
                for stage in model.AI_RESEARCH_STAGES[2:]
            ],
        ]
        with self.assertRaisesRegex(ValueError, "failedAt precedes startedAt"):
            model.validate_ai_task(failed_before_start)
        running_complete = {**base, "status": "running"}
        with self.assertRaises(ValueError):
            model.validate_ai_task(running_complete)
        jumped = {**base, "status": "running"}
        jumped["stages"] = [
            task["stages"][0],
            {"stage": "data_check", "status": "pending"},
            task["stages"][2],
            *[
                task["stages"][index]
                for index in range(3, len(task["stages"]))
            ],
        ]
        with self.assertRaises(ValueError):
            model.validate_ai_task(jumped)
        bad_progress = {**task, "progressFraction": 0.5}
        with self.assertRaises(ValueError):
            model.validate_ai_task(bad_progress)
        bad_completed = {**task, "completedStageCount": 2}
        with self.assertRaises(ValueError):
            model.validate_ai_task(bad_completed)
        reasoning = {**task, "chainOfThought": "hidden"}
        with self.assertRaises(ValueError):
            model.validate_ai_task(reasoning)
        unknown_cost = {**base, "serverCostUsd": None}
        validated = model.validate_ai_task(unknown_cost)
        self.assertIsNone(validated["serverCostUsd"])
        self.assertEqual(
            validated["taskDigest"],
            model.validate_ai_task(validated)["taskDigest"],
        )


class NotificationTests(unittest.TestCase):
    def test_severity_mapping_and_dedupe_recovery_are_deterministic(self):
        expected = {
            "leverage_mismatch": "emergency",
            "reconciliation_anomaly": "emergency",
            "market_disconnect": "emergency",
            "drawdown_circuit": "emergency",
            "insufficient_margin": "emergency",
            "position_opened": "important",
            "position_closed": "important",
            "take_profit_hit": "important",
            "stop_loss_hit": "important",
            "strategy_paused": "important",
            "candidate_validated": "normal",
            "operating_report_ready": "normal",
        }
        self.assertEqual(
            {key: value.value for key, value in model.NOTIFICATION_KIND_SEVERITY.items()},
            expected,
        )
        center = model.NotificationCenter()
        event = {
            "kind": "strategy_paused",
            "occurredAt": "2026-12-17T00:00:00Z",
            "environment": "demo",
            "scope": "BTC-USDT-SWAP",
            "incidentKey": "pause-1",
            "summary": "strategy paused",
            "details": {"reason": "fixture"},
        }
        first = center.ingest(event)
        duplicate = center.ingest({**event, "occurredAt": "2026-12-17T00:01:00Z"})
        other_scope = center.ingest({**event, "scope": "XAU-USDT-SWAP"})
        self.assertTrue(first["created"])
        self.assertFalse(duplicate["created"])
        self.assertTrue(duplicate["deduplicated"])
        self.assertEqual(duplicate["record"]["occurrenceCount"], 2)
        self.assertTrue(other_scope["created"])
        self.assertEqual(other_scope["record"]["id"] == first["record"]["id"], False)
        recovery = center.recover(
            kind="strategy_paused",
            environment="demo",
            scope="BTC-USDT-SWAP",
            incident_key="pause-1",
            occurred_at="2026-12-17T00:02:00Z",
        )
        repeated = center.recover(
            kind="strategy_paused",
            environment="demo",
            scope="BTC-USDT-SWAP",
            incident_key="pause-1",
            occurred_at="2026-12-17T00:03:00Z",
        )
        self.assertTrue(recovery["created"])
        self.assertTrue(recovery["matched"])
        self.assertEqual(recovery["record"]["notificationType"], "recovery")
        self.assertEqual(recovery["record"]["recoveryOf"], first["record"]["id"])
        self.assertTrue(repeated["deduplicated"])
        self.assertFalse(repeated["created"])
        recurred = center.ingest({**event, "occurredAt": "2026-12-17T00:06:00Z"})
        self.assertTrue(recurred["created"])
        self.assertNotEqual(recurred["record"]["id"], first["record"]["id"])
        recovered_again = center.recover(
            kind="strategy_paused",
            environment="demo",
            scope="BTC-USDT-SWAP",
            incident_key="pause-1",
            occurred_at="2026-12-17T00:07:00Z",
        )
        self.assertTrue(recovered_again["created"])
        self.assertNotEqual(recovered_again["record"]["id"], recovery["record"]["id"])
        no_incident = center.recover(
            kind="strategy_paused",
            environment="demo",
            scope="BTC-USDT-SWAP",
            incident_key="missing",
            occurred_at="2026-12-17T00:04:00Z",
        )
        self.assertFalse(no_incident["matched"])
        downgrade = {
            **event,
            "severity": "normal",
            "incidentKey": "pause-2",
        }
        with self.assertRaises(ValueError):
            center.ingest(downgrade)
        read = center.mark_read(first["record"]["id"], "2026-12-17T00:05:00Z")
        self.assertEqual(read["readAt"], "2026-12-17T00:05:00Z")

    def test_redaction_recovery_permissions_and_external_channels(self):
        account = "123e4567-e89b-12d3-a456-426614174000"
        email = "trader@example.com"
        phone = "13800138000"
        secret = "fixture-credential-value-123"
        center = model.NotificationCenter(secrets=(account, email, phone, secret))
        result = center.ingest(
            {
                "kind": "leverage_mismatch",
                "occurredAt": "2026-12-17T00:00:00Z",
                "environment": "real",
                "scope": "BTC-USDT-SWAP",
                "incidentKey": "lev-1",
                "summary": f"{account} {email} {phone} {secret}",
                "details": {
                    "accountId": account,
                    "apiKey": secret,
                    "email": email,
                    "phone": phone,
                    "symbol": "BTC",
                },
                "channels": ["inApp", "email"],
            }
        )
        snapshot = center.snapshot()
        encoded = model.canonical_json(snapshot)
        for raw in (account, email, phone, secret):
            self.assertNotIn(raw, encoded)
        self.assertEqual(result["record"]["severity"], "emergency")
        self.assertEqual(result["record"]["deliveredChannels"], ["inApp"])
        self.assertEqual(result["record"]["blockedExternalChannels"], ["email"])
        self.assertTrue(result["record"]["externalAuthorizationRequired"])
        self.assertEqual(result["record"]["details"]["accountId"], "[redacted]")
        with self.assertRaises(ValueError):
            model.NotificationCenter(channels={"email": True})
        authorized = model.NotificationCenter(
            channels={"email": True},
            external_authorized=True,
        )
        delivered = authorized.ingest(
            {
                "kind": "operating_report_ready",
                "occurredAt": "2026-12-17T00:00:00Z",
                "environment": "demo",
                "scope": "daily-report",
                "incidentKey": "report-1",
                "summary": "report ready",
                "channels": ["email"],
            }
        )
        self.assertEqual(delivered["record"]["deliveredChannels"], ["email"])
        self.assertEqual(delivered["record"]["blockedExternalChannels"], [])

    def test_dedupe_updates_summary_channels_and_records_escalation(self):
        center = model.NotificationCenter()
        first = center.ingest(
            {
                "kind": "strategy_paused",
                "occurredAt": "2026-12-17T00:00:00Z",
                "environment": "demo",
                "scope": "BTC-USDT-SWAP",
                "incidentKey": "pause-escalation",
                "summary": "initial important notice",
                "channels": ["inApp"],
            }
        )
        duplicate = center.ingest(
            {
                "kind": "strategy_paused",
                "occurredAt": "2026-12-17T00:01:00Z",
                "environment": "demo",
                "scope": "BTC-USDT-SWAP",
                "incidentKey": "pause-escalation",
                "summary": "updated emergency summary",
                "severity": "emergency",
                "channels": ["inApp", "email"],
            }
        )
        self.assertTrue(duplicate["deduplicated"])
        self.assertTrue(duplicate["escalated"])
        record = duplicate["record"]
        self.assertEqual(record["id"], first["record"]["id"])
        self.assertEqual(record["occurrenceCount"], 2)
        self.assertEqual(record["severity"], "emergency")
        self.assertEqual(record["summary"], "updated emergency summary")
        self.assertEqual(record["deliveredChannels"], ["inApp"])
        self.assertEqual(record["blockedExternalChannels"], ["email"])
        self.assertTrue(record["escalated"])
        self.assertEqual(record["severityHistory"][-1]["from"], "important")
        self.assertEqual(record["severityHistory"][-1]["to"], "emergency")
        self.assertTrue(record["severityHistory"][-1]["escalated"])
        self.assertEqual(center.snapshot()["recordCount"], 1)

    def test_out_of_order_notifications_never_move_first_or_last_backward(self):
        center = model.NotificationCenter()
        event = {
            "kind": "position_opened",
            "environment": "demo",
            "scope": "BTC-USDT-SWAP",
            "incidentKey": "monotonic-time",
            "summary": "latest 00:10",
            "details": {"marker": "00:10"},
        }
        first = center.ingest({**event, "occurredAt": "2026-12-17T00:10:00Z"})
        earlier = center.ingest(
            {
                **event,
                "occurredAt": "2026-12-17T00:05:00Z",
                "summary": "stale 00:05",
                "details": {"marker": "00:05"},
                "severity": "emergency",
            }
        )
        self.assertEqual(earlier["record"]["firstSeenAt"], "2026-12-17T00:05:00Z")
        self.assertEqual(earlier["record"]["lastSeenAt"], "2026-12-17T00:10:00Z")
        self.assertEqual(earlier["record"]["summary"], "latest 00:10")
        self.assertEqual(earlier["record"]["details"], {"marker": "00:10"})
        self.assertTrue(earlier["escalated"])
        self.assertEqual(
            earlier["record"]["severityHistory"],
            [
                {
                    "at": "2026-12-17T00:10:00Z",
                    "from": None,
                    "to": "important",
                    "escalated": False,
                },
                {
                    "at": "2026-12-17T00:10:00Z",
                    "occurredAt": "2026-12-17T00:05:00Z",
                    "from": "important",
                    "to": "emergency",
                    "escalated": True,
                },
            ],
        )
        later = center.ingest(
            {
                **event,
                "occurredAt": "2026-12-17T00:20:00Z",
                "summary": "latest 00:20",
                "details": {"marker": "00:20"},
            }
        )
        self.assertEqual(later["record"]["firstSeenAt"], "2026-12-17T00:05:00Z")
        self.assertEqual(later["record"]["lastSeenAt"], "2026-12-17T00:20:00Z")
        self.assertEqual(later["record"]["summary"], "latest 00:20")
        self.assertEqual(later["record"]["details"], {"marker": "00:20"})
        oldest = center.ingest(
            {
                **event,
                "occurredAt": "2026-12-17T00:02:00Z",
                "summary": "stale 00:02",
                "details": {"marker": "00:02"},
            }
        )
        self.assertEqual(oldest["record"]["firstSeenAt"], "2026-12-17T00:02:00Z")
        self.assertEqual(oldest["record"]["lastSeenAt"], "2026-12-17T00:20:00Z")
        self.assertEqual(oldest["record"]["occurrenceCount"], 4)
        self.assertEqual(oldest["record"]["summary"], "latest 00:20")
        self.assertEqual(oldest["record"]["details"], {"marker": "00:20"})
        self.assertEqual(oldest["record"]["severity"], "emergency")
        recovery = center.recover(
            kind="position_opened",
            environment="demo",
            scope="BTC-USDT-SWAP",
            incident_key="monotonic-time",
            occurred_at="2026-12-17T00:01:00Z",
        )
        self.assertEqual(recovery["record"]["resolvedAt"], "2026-12-17T00:20:00Z")
        self.assertEqual(recovery["record"]["lastSeenAt"], "2026-12-17T00:20:00Z")
        self.assertEqual(
            center.snapshot()["records"][0]["resolvedAt"],
            "2026-12-17T00:20:00Z",
        )
        self.assertEqual(first["record"]["firstSeenAt"], "2026-12-17T00:10:00Z")

    def test_same_timestamp_content_conflict_uses_deterministic_arrival_order(self):
        event = {
            "kind": "position_opened",
            "environment": "demo",
            "scope": "BTC-USDT-SWAP",
            "incidentKey": "same-timestamp-conflict",
            "occurredAt": "2026-12-17T00:10:00Z",
        }

        def replay_sequence():
            center = model.NotificationCenter()
            first = center.ingest(
                {
                    **event,
                    "summary": "content version A",
                    "details": {"version": "A"},
                }
            )
            same_timestamp = center.ingest(
                {
                    **event,
                    "summary": "content version B",
                    "details": {"version": "B"},
                }
            )
            older = center.ingest(
                {
                    **event,
                    "occurredAt": "2026-12-17T00:05:00Z",
                    "summary": "stale content version C",
                    "details": {"version": "C"},
                }
            )
            return first, same_timestamp, older, center.snapshot()

        first, same_timestamp, older, snapshot = replay_sequence()
        self.assertEqual(first["record"]["contentVersion"], 1)
        self.assertEqual(same_timestamp["record"]["summary"], "content version B")
        self.assertEqual(
            same_timestamp["record"]["details"],
            {"version": "B"},
        )
        self.assertEqual(same_timestamp["record"]["firstSeenAt"], event["occurredAt"])
        self.assertEqual(same_timestamp["record"]["lastSeenAt"], event["occurredAt"])
        self.assertEqual(same_timestamp["record"]["occurrenceCount"], 2)
        self.assertEqual(same_timestamp["record"]["contentVersion"], 2)
        self.assertEqual(
            same_timestamp["record"]["contentUpdatedBySequence"],
            2,
        )
        self.assertEqual(
            same_timestamp["record"]["contentUpdateReason"],
            "same_timestamp_arrival_order",
        )
        self.assertTrue(
            same_timestamp["record"]["contentHistory"][-1][
                "updateReason"
            ]
            == "same_timestamp_arrival_order"
        )
        self.assertEqual(
            [item["version"] for item in same_timestamp["record"]["contentHistory"]],
            [1, 2],
        )

        self.assertEqual(older["record"]["summary"], "content version B")
        self.assertEqual(older["record"]["details"], {"version": "B"})
        self.assertEqual(older["record"]["firstSeenAt"], "2026-12-17T00:05:00Z")
        self.assertEqual(older["record"]["lastSeenAt"], "2026-12-17T00:10:00Z")
        self.assertEqual(older["record"]["occurrenceCount"], 3)
        self.assertEqual(older["record"]["contentVersion"], 2)
        self.assertEqual(older["record"]["ignoredOlderContentCount"], 1)

        _, _, _, replayed_snapshot = replay_sequence()
        self.assertEqual(
            model.canonical_json(snapshot),
            model.canonical_json(replayed_snapshot),
        )


class RiskControlTests(unittest.TestCase):
    def _state(self):
        return (
            (
                {
                    "positionId": "btc-long",
                    "environment": "demo",
                    "symbol": "BTC",
                    "side": "long",
                    "contracts": 0.05,
                    "averagePrice": 85000.0,
                    "ownerType": "strategy",
                    "strategyId": "s-btc-long",
                },
                {
                    "positionId": "btc-short",
                    "environment": "demo",
                    "symbol": "BTC",
                    "side": "short",
                    "contracts": 0.04,
                    "averagePrice": 87000.0,
                    "ownerType": "strategy",
                    "strategyId": "s-btc-short",
                },
                {
                    "positionId": "xau-short",
                    "environment": "demo",
                    "symbol": "XAU",
                    "side": "short",
                    "contracts": 1.0,
                    "averagePrice": 4100.0,
                    "ownerType": "strategy",
                    "strategyId": "s-xau-short",
                },
                {
                    "positionId": "manual-spy-long",
                    "environment": "demo",
                    "symbol": "SPY",
                    "side": "long",
                    "contracts": 0.1,
                    "averagePrice": 690.0,
                    "ownerType": "manual",
                },
                {
                    "positionId": "real-btc-long",
                    "environment": "real",
                    "symbol": "BTC",
                    "side": "long",
                    "contracts": 0.02,
                    "averagePrice": 86000.0,
                    "ownerType": "strategy",
                    "strategyId": "s-real-btc",
                },
            ),
            (
                {
                    "orderId": "btc-open",
                    "environment": "demo",
                    "symbol": "BTC",
                    "side": "long",
                    "purpose": "open",
                    "status": "open",
                    "quantity": 0.01,
                    "reduceOnly": False,
                    "ownerType": "strategy",
                    "strategyId": "s-btc-long",
                },
                {
                    "orderId": "btc-add",
                    "environment": "demo",
                    "symbol": "BTC",
                    "side": "long",
                    "purpose": "increase",
                    "status": "partially_filled",
                    "quantity": 0.02,
                    "filledQuantity": 0.01,
                    "reduceOnly": False,
                    "ownerType": "strategy",
                    "strategyId": "s-btc-long",
                },
                {
                    "orderId": "xau-open",
                    "environment": "demo",
                    "symbol": "XAU",
                    "side": "short",
                    "purpose": "open",
                    "status": "open",
                    "quantity": 1.0,
                    "reduceOnly": False,
                    "ownerType": "strategy",
                    "strategyId": "s-xau-short",
                },
                {
                    "orderId": "btc-protect",
                    "environment": "demo",
                    "symbol": "BTC",
                    "side": "long",
                    "purpose": "protect",
                    "status": "open",
                    "quantity": 0.05,
                    "reduceOnly": True,
                    "ownerType": "strategy",
                    "strategyId": "s-btc-long",
                },
                {
                    "orderId": "manual-open",
                    "environment": "demo",
                    "symbol": "SPY",
                    "side": "long",
                    "purpose": "open",
                    "status": "open",
                    "quantity": 0.03,
                    "reduceOnly": False,
                    "ownerType": "manual",
                },
                {
                    "orderId": "real-open",
                    "environment": "real",
                    "symbol": "BTC",
                    "side": "long",
                    "purpose": "open",
                    "status": "open",
                    "quantity": 0.01,
                    "reduceOnly": False,
                    "ownerType": "strategy",
                    "strategyId": "s-real-btc",
                },
            ),
        )

    def _preview(
        self,
        action,
        environment="demo",
        positions=None,
        orders=None,
        *,
        product=None,
        controls_manual_positions=False,
        operator_authorized=True,
        paused=False,
        strategy_ids=(),
        now="2026-12-17T00:00:00Z",
    ):
        if positions is None or orders is None:
            default_positions, default_orders = self._state()
            positions = default_positions if positions is None else positions
            orders = default_orders if orders is None else orders
        snapshot, reconciliation = _risk_proof(
            environment,
            positions,
            orders,
            now=now,
            paused=paused,
            strategy_ids=strategy_ids,
        )
        return model.preview_risk_action(
            action,
            environment,
            positions,
            orders,
            strategy_ids=strategy_ids,
            product=product,
            controls_manual_positions=controls_manual_positions,
            operator_authorized=operator_authorized,
            snapshot=snapshot,
            reconciliation=reconciliation,
            now=now,
        )

    def _confirm(
        self,
        preview,
        positions=None,
        orders=None,
        *,
        confirmed=True,
        scope_confirmed=True,
        real_money_confirmed=False,
        paused=False,
        strategy_ids=(),
        now="2026-12-17T00:00:05Z",
    ):
        if positions is None or orders is None:
            default_positions, default_orders = self._state()
            positions = default_positions if positions is None else positions
            orders = default_orders if orders is None else orders
        snapshot, reconciliation = _risk_proof(
            preview.environment.value,
            positions,
            orders,
            now=now,
            paused=paused,
            strategy_ids=strategy_ids,
            snapshot_id="test-current-snapshot",
            reconciliation_id="test-current-reconciliation",
            snapshot_age=2,
            reconciliation_age=1,
        )
        return model.confirm_risk_action(
            preview,
            confirmed=confirmed,
            scope_confirmed=scope_confirmed,
            real_money_confirmed=real_money_confirmed,
            current_snapshot=snapshot,
            current_reconciliation=reconciliation,
            now=now,
        )

    def test_matrix_contains_exactly_eight_actions(self):
        matrix = model.risk_control_matrix()
        self.assertEqual(matrix["actionCount"], 8)
        self.assertEqual(
            {item["action"] for item in matrix["actions"]},
            {item.value for item in model.RiskAction},
        )
        self.assertEqual(matrix["defaultManualPositionPolicy"], "excluded_and_untouched")
        self.assertFalse(matrix["modelExecutionAllowed"])

    def test_all_eight_previews_have_scoped_behavior_and_no_execution(self):
        positions, orders = self._state()
        previews = {}
        for action in model.RiskAction:
            product = "BTC" if action is model.RiskAction.CLOSE_PRODUCT else None
            preview = self._preview(
                action,
                "demo",
                positions,
                orders,
                product=product,
            )
            previews[action] = preview
            self.assertTrue(preview.allowed, action)
            self.assertFalse(preview.executed)
            self.assertFalse(preview.network_called)
            self.assertEqual(preview.exchange_final_status, "NOT_SUBMITTED")
            self.assertTrue(preview.manage_existing_allowed)
            for command in preview.planned_commands:
                if command["kind"] == "close_position":
                    self.assertTrue(command["reduceOnly"])
        pause = previews[model.RiskAction.PAUSE_OPEN]
        self.assertFalse(pause.new_risk_allowed_after)
        self.assertFalse(pause.orders_to_cancel)
        research = previews[model.RiskAction.PAUSE_RESEARCH]
        self.assertTrue(research.research_paused)
        self.assertFalse(research.pause_new_entries)
        cancel = previews[model.RiskAction.CANCEL_UNFILLED_OPEN_ORDERS]
        self.assertEqual(
            {item["orderId"] for item in cancel.orders_to_cancel},
            {"btc-open", "btc-add", "xau-open"},
        )
        self.assertNotIn("btc-protect", {item["orderId"] for item in cancel.orders_to_cancel})
        long_only = previews[model.RiskAction.CLOSE_LONG_ONLY]
        self.assertEqual({item["positionId"] for item in long_only.positions_to_close}, {"btc-long"})
        short_only = previews[model.RiskAction.CLOSE_SHORT_ONLY]
        self.assertEqual(
            {item["positionId"] for item in short_only.positions_to_close},
            {"btc-short", "xau-short"},
        )
        product = previews[model.RiskAction.CLOSE_PRODUCT]
        self.assertEqual(
            {item["positionId"] for item in product.positions_to_close},
            {"btc-long", "btc-short"},
        )
        close_all = previews[model.RiskAction.CLOSE_ALL_STRATEGIES]
        self.assertEqual(
            set(close_all.strategies_to_stop),
            {"s-btc-long", "s-btc-short", "s-xau-short"},
        )
        self.assertIn(
            "stop_strategy",
            {item["kind"] for item in close_all.planned_commands},
        )
        self.assertFalse(close_all.new_risk_allowed_after)
        kinds = [item["kind"] for item in close_all.planned_commands]
        last_stop = max(index for index, kind in enumerate(kinds) if kind == "stop_strategy")
        first_destructive = min(
            index for index, kind in enumerate(kinds)
            if kind in {"cancel_order", "close_position"}
        )
        self.assertLess(last_stop, first_destructive)
        emergency = previews[model.RiskAction.EMERGENCY_PROTECT]
        self.assertTrue(emergency.emergency_latch)
        self.assertTrue(emergency.pause_new_entries)
        self.assertFalse(emergency.positions_to_close)
        self.assertEqual(
            {item["orderId"] for item in emergency.orders_to_cancel},
            {"btc-open", "btc-add", "xau-open"},
        )
        self.assertNotIn("manual-spy-long", {item["positionId"] for item in close_all.positions_to_close})
        self.assertNotIn("manual-open", {item["orderId"] for item in close_all.orders_to_cancel})

    def test_confirmation_real_money_manual_protection_and_idempotency(self):
        positions, orders = self._state()
        preview = self._preview(
            "close_all_strategies",
            "demo",
            positions,
            orders,
        )
        refused = self._confirm(
            preview,
            positions,
            orders,
            confirmed=False,
            scope_confirmed=True,
        )
        self.assertFalse(refused.allowed)
        self.assertIn("confirmation_required", refused.reasons)
        missing_scope = self._confirm(
            preview,
            positions,
            orders,
            confirmed=True,
            scope_confirmed=False,
        )
        self.assertFalse(missing_scope.allowed)
        self.assertIn("scope_confirmation_required", missing_scope.reasons)
        allowed = self._confirm(
            preview,
            positions,
            orders,
            confirmed=True,
            scope_confirmed=True,
        )
        self.assertTrue(allowed.allowed)
        self.assertFalse(allowed.executed)
        self.assertFalse(allowed.network_called)
        self.assertFalse(allowed.new_risk_allowed_after)
        real = self._preview(
            "close_long_only",
            "real",
            positions,
            orders,
        )
        self.assertTrue(real.allowed)
        self.assertTrue(real.real_money_confirmation_required)
        no_real_confirm = self._confirm(
            real,
            positions,
            orders,
            confirmed=True,
            scope_confirmed=True,
            real_money_confirmed=False,
        )
        self.assertFalse(no_real_confirm.allowed)
        self.assertIn("real_money_confirmation_required", no_real_confirm.reasons)
        yes_real_confirm = self._confirm(
            real,
            positions,
            orders,
            confirmed=True,
            scope_confirmed=True,
            real_money_confirmed=True,
        )
        self.assertTrue(yes_real_confirm.allowed)
        takeover = self._preview(
            "close_all_strategies",
            "demo",
            positions,
            orders,
            controls_manual_positions=True,
        )
        self.assertFalse(takeover.allowed)
        self.assertIn("manual_position_takeover_forbidden", takeover.blockers)
        self.assertIn("manual-spy-long", takeover.manual_positions_excluded)
        self.assertEqual(
            len(takeover.positions_to_close),
            len(preview.positions_to_close),
        )
        repeated = self._preview(
            "close_all_strategies",
            "demo",
            positions,
            orders,
        )
        self.assertEqual(repeated.preview_id, preview.preview_id)
        self.assertEqual(repeated.idempotency_key, preview.idempotency_key)
        changed = [dict(item) for item in positions]
        changed[0]["contracts"] = 0.06
        changed_preview = self._preview(
            "close_all_strategies",
            "demo",
            changed,
            orders,
        )
        self.assertNotEqual(changed_preview.preview_id, preview.preview_id)

    def test_unknown_final_state_partial_equity_violation_and_verified_reconciliation(self):
        positions, orders = self._state()
        preview = self._preview(
            "close_all_strategies",
            "demo",
            positions,
            orders,
        )
        authorization = self._confirm(
            preview,
            positions,
            orders,
            confirmed=True,
            scope_confirmed=True,
        )
        now = "2026-12-17T00:00:10Z"
        unknown = model.reconcile_risk_action(authorization, {"known": False}, now=now)
        self.assertEqual(unknown["status"], "BLOCKED_UNKNOWN_FINAL_STATUS")
        self.assertTrue(unknown["blocked"])
        self.assertFalse(unknown["newRiskAllowed"])
        self.assertFalse(unknown["executionPerformedByModel"])
        self.assertFalse(unknown["networkCalled"])
        partial = model.reconcile_risk_action(
            authorization,
            _final_evidence(authorization, "partially_applied", now=now, equity_value=201.0),
            now=now,
        )
        self.assertEqual(partial["status"], "PARTIAL_PENDING_RECONCILIATION")
        self.assertFalse(partial["automaticRetryAllowed"])
        self.assertTrue(partial["manualRetryAllowed"])
        self.assertTrue(partial["retryRequiresReconciliation"])
        equity_payload = _final_evidence(authorization, "applied", now=now)
        equity_payload["equityEvidence"]["verified"] = False
        equity_payload["equityEvidence"]["valueUsdt"] = None
        equity = model.reconcile_risk_action(authorization, equity_payload, now=now)
        self.assertEqual(equity["status"], "BLOCKED_UNVERIFIED_FINAL_EVIDENCE")
        violation_payload = _final_evidence(authorization, "applied", now=now)
        violation_payload["reduceOnlyViolation"] = True
        violation = model.reconcile_risk_action(authorization, violation_payload, now=now)
        self.assertEqual(violation["status"], "BLOCKED_REDUCE_ONLY_VIOLATION")
        verified = model.reconcile_risk_action(
            authorization,
            _final_evidence(authorization, "applied", now=now),
            now=now,
        )
        self.assertEqual(verified["status"], "VERIFIED_APPLIED")
        self.assertFalse(verified["newRiskAllowed"])
        self.assertFalse(verified["executionPerformedByModel"])
        self.assertFalse(verified["networkCalled"])
        failed = model.reconcile_risk_action(
            authorization,
            _final_evidence(authorization, "failed", now=now, equity_value=200.0),
            now=now,
        )
        self.assertEqual(failed["status"], "FAILED_MANUAL_REVIEW")
        self.assertFalse(failed["automaticRetryAllowed"])
        self.assertTrue(failed["manualRetryAllowed"])
        missing = model.reconcile_risk_action(
            authorization,
            {"known": True, "status": "applied", "evidenceComplete": False},
            now=now,
        )
        self.assertEqual(missing["status"], "BLOCKED_UNVERIFIED_FINAL_EVIDENCE")

    def test_scope_and_operator_permissions_fail_closed(self):
        product_missing = self._preview(
            "close_product",
            "demo",
            positions=(),
            orders=(),
        )
        self.assertFalse(product_missing.allowed)
        self.assertIn("product_scope_required", product_missing.blockers)
        unauthorized = self._preview(
            "pause_open",
            "real",
            operator_authorized=False,
        )
        self.assertFalse(unauthorized.allowed)
        self.assertIn("operator_authorization_required", unauthorized.blockers)
        refused = self._confirm(
            unauthorized,
            confirmed=True,
            scope_confirmed=True,
            real_money_confirmed=True,
        )
        self.assertFalse(refused.allowed)
        blocked = model.reconcile_risk_action(
            refused,
            {"known": True, "status": "applied"},
            now="2026-12-17T00:00:10Z",
        )
        self.assertEqual(blocked["status"], "BLOCKED_NOT_AUTHORIZED")

    def test_order_status_aliases_unknown_status_blocks_and_strategy_owner_requires_id(self):
        expected = {
            "NOTTRADED": "NOTTRADED",
            "open": "NOTTRADED",
            "PARTTRADED": "PARTTRADED",
            "partially_filled": "PARTTRADED",
            "SUBMITTING": "SUBMITTING",
            "submitted": "SUBMITTING",
            "ALLTRADED": "ALLTRADED",
            "CANCELLED": "CANCELLED",
            "REJECTED": "REJECTED",
        }
        for raw, canonical in expected.items():
            self.assertEqual(model.normalize_order_status(raw), canonical, raw)
        self.assertEqual(
            model.normalize_order_status(
                "PARTTRADED",
                filled_quantity=1.0,
                quantity=1.0,
            ),
            "ALLTRADED",
        )
        self.assertEqual(model.normalize_order_status("PARTTRADED"), "PARTTRADED")
        self.assertIsNone(model.normalize_order_status("MYSTERY_STATE"))
        orders = [
            {
                "orderId": "nottraded",
                "environment": "demo",
                "symbol": "BTC",
                "side": "long",
                "purpose": "open",
                "status": "NOTTRADED",
                "quantity": 1.0,
                "reduceOnly": False,
                "ownerType": "strategy",
                "strategyId": "s-btc",
            },
            {
                "orderId": "parttraded",
                "environment": "demo",
                "symbol": "BTC",
                "side": "long",
                "purpose": "increase",
                "status": "PARTTRADED",
                "quantity": 1.0,
                "filledQuantity": 0.4,
                "reduceOnly": False,
                "ownerType": "strategy",
                "strategyId": "s-btc",
            },
            {
                "orderId": "submitting",
                "environment": "demo",
                "symbol": "BTC",
                "side": "long",
                "purpose": "open",
                "status": "SUBMITTING",
                "quantity": 1.0,
                "reduceOnly": False,
                "ownerType": "strategy",
                "strategyId": "s-btc",
            },
            {
                "orderId": "parttraded-fully-filled",
                "environment": "demo",
                "symbol": "BTC",
                "side": "long",
                "purpose": "open",
                "status": "PARTTRADED",
                "quantity": 1.0,
                "filledQuantity": 1.0 - 1e-10,
                "reduceOnly": False,
                "ownerType": "strategy",
                "strategyId": "s-btc",
            },
            {
                "orderId": "filled",
                "environment": "demo",
                "symbol": "BTC",
                "side": "long",
                "purpose": "open",
                "status": "ALLTRADED",
                "quantity": 1.0,
                "filledQuantity": 1.0,
                "reduceOnly": False,
                "ownerType": "strategy",
                "strategyId": "s-btc",
            },
        ]
        terminalized = model.RiskOrder(
            order_id="direct-parttraded-fully-filled",
            environment="demo",
            symbol="BTC",
            side="long",
            purpose="open",
            status="PARTTRADED",
            quantity=1.0,
            filled_quantity=1.0,
            reduce_only=False,
            owner_type="strategy",
            strategy_id="s-btc",
        )
        self.assertEqual(terminalized.status, "ALLTRADED")
        preview = self._preview(
            "cancel_unfilled_open_orders",
            "demo",
            positions=(),
            orders=orders,
        )
        self.assertTrue(preview.allowed)
        self.assertEqual(
            {item["orderId"] for item in preview.orders_to_cancel},
            {"nottraded", "parttraded", "submitting"},
        )
        commands = {
            command["orderId"]: command
            for command in preview.planned_commands
            if command["kind"] == "cancel_order"
        }
        self.assertAlmostEqual(commands["parttraded"]["remainingQuantity"], 0.6)
        self.assertNotIn("parttraded-fully-filled", commands)
        self.assertNotIn(
            "parttraded-fully-filled",
            {item["orderId"] for item in preview.orders_to_cancel},
        )
        unknown_orders = [
            *orders,
            {
                **orders[0],
                "orderId": "unknown",
                "status": "MYSTERY_STATE",
            },
        ]
        blocked = self._preview(
            "cancel_unfilled_open_orders",
            "demo",
            positions=(),
            orders=unknown_orders,
        )
        self.assertFalse(blocked.allowed)
        self.assertIn("unknown_order_status:unknown:MYSTERY_STATE", blocked.blockers)
        self.assertEqual(
            blocked.unknown_order_statuses,
            ({"orderId": "unknown", "rawStatus": "MYSTERY_STATE"},),
        )
        with self.assertRaisesRegex(ValueError, "requires strategyId"):
            model.preview_risk_action(
                "pause_open",
                "demo",
                positions=[{
                    "positionId": "bad",
                    "environment": "demo",
                    "symbol": "BTC",
                    "side": "long",
                    "contracts": 0.1,
                    "averagePrice": 80000.0,
                    "ownerType": "strategy",
                }],
            )
        with self.assertRaisesRegex(ValueError, "requires strategyId"):
            model.risk_state_digest(
                "demo",
                orders=[{
                    **orders[0],
                    "strategyId": None,
                }],
            )

    def test_risk_dataclasses_normalize_environment_identically_and_do_not_mix(self):
        position = model.RiskPosition(
            position_id="dc-position",
            environment="demo",
            symbol="BTC",
            side="long",
            contracts=0.1,
            average_price=80000.0,
            owner_type="strategy",
            strategy_id="s-dc",
        )
        order = model.RiskOrder(
            order_id="dc-order",
            environment="demo",
            symbol="BTC",
            side="long",
            purpose="open",
            status="NOTTRADED",
            quantity=0.1,
            reduce_only=False,
            owner_type="strategy",
            strategy_id="s-dc",
        )
        self.assertEqual(position.environment, model.TradingEnvironment.DEMO)
        self.assertEqual(order.environment, model.TradingEnvironment.DEMO)
        position_mapping = {
            "positionId": "dc-position",
            "environment": "demo",
            "symbol": "BTC",
            "side": "long",
            "contracts": 0.1,
            "averagePrice": 80000.0,
            "ownerType": "strategy",
            "strategyId": "s-dc",
        }
        order_mapping = {
            "orderId": "dc-order",
            "environment": "demo",
            "symbol": "BTC",
            "side": "long",
            "purpose": "open",
            "status": "NOTTRADED",
            "quantity": 0.1,
            "reduceOnly": False,
            "ownerType": "strategy",
            "strategyId": "s-dc",
        }
        self.assertEqual(
            model.risk_state_digest(
                "demo",
                [position],
                [order],
                account_id="acct-demo",
            ),
            model.risk_state_digest(
                "demo",
                [position_mapping],
                [order_mapping],
                account_id="acct-demo",
            ),
        )
        self.assertEqual(
            model.risk_state_digest(
                "real",
                [position],
                [order],
                account_id="acct-real",
            ),
            model.risk_state_digest(
                "real",
                (),
                (),
                account_id="acct-real",
            ),
        )
        real_preview = self._preview(
            "close_long_only",
            "real",
            positions=[position],
            orders=[order],
        )
        self.assertTrue(real_preview.allowed)
        self.assertEqual(real_preview.positions_to_close, ())
        self.assertEqual(real_preview.orders_to_cancel, ())
        with self.assertRaisesRegex(ValueError, "environment must be"):
            model.RiskPosition(
                position_id="bad",
                environment="unknown-env",
                symbol="BTC",
                side="long",
                contracts=0.1,
                average_price=80000.0,
                owner_type="manual",
            )
        with self.assertRaisesRegex(ValueError, "environment must be"):
            model.risk_state_digest(
                "demo",
                orders=[{
                    **order_mapping,
                    "environment": "unknown-env",
                }],
            )

    def test_preview_requires_verified_fresh_proof_and_confirm_rechecks_it(self):
        unproved = model.preview_risk_action(
            "pause_open",
            "demo",
            (),
            (),
            now="2026-12-17T00:00:00Z",
        )
        self.assertFalse(unproved.allowed)
        self.assertIn("snapshot_missing", unproved.blockers)
        self.assertIn("reconciliation_missing", unproved.blockers)
        snapshot, reconciliation = _risk_proof("demo", (), ())
        valid = model.preview_risk_action(
            "pause_open",
            "demo",
            (),
            (),
            snapshot=snapshot,
            reconciliation=reconciliation,
            now="2026-12-17T00:00:00Z",
        )
        self.assertTrue(valid.allowed)
        mutations = (
            ("verified", False, "snapshot_not_verified"),
            ("connected", False, "snapshot_not_connected"),
            ("complete", False, "snapshot_incomplete"),
            ("positionsComplete", False, "snapshot_positions_incomplete"),
            ("ordersComplete", False, "snapshot_orders_incomplete"),
            ("strategiesComplete", False, "snapshot_strategies_incomplete"),
            ("stateDigest", "0" * 64, "snapshot_state_mismatch"),
        )
        for field, value, blocker in mutations:
            changed_snapshot = {**snapshot, field: value}
            preview = model.preview_risk_action(
                "pause_open",
                "demo",
                (),
                (),
                snapshot=changed_snapshot,
                reconciliation=reconciliation,
                now="2026-12-17T00:00:00Z",
            )
            self.assertFalse(preview.allowed, field)
            self.assertIn(blocker, preview.blockers, field)
        missing_snapshot_time = {
            key: value
            for key, value in snapshot.items()
            if key != "capturedAt"
        }
        missing_time_preview = model.preview_risk_action(
            "pause_open",
            "demo",
            (),
            (),
            snapshot=missing_snapshot_time,
            reconciliation=reconciliation,
            now="2026-12-17T00:00:00Z",
        )
        self.assertIn("snapshot_timestamp_missing", missing_time_preview.blockers)
        bad_reconciliation = {
            **reconciliation,
            "complete": False,
            "stateDigest": "0" * 64,
        }
        bad_req_preview = model.preview_risk_action(
            "pause_open",
            "demo",
            (),
            (),
            snapshot=snapshot,
            reconciliation=bad_reconciliation,
            now="2026-12-17T00:00:00Z",
        )
        self.assertIn("reconciliation_incomplete", bad_req_preview.blockers)
        self.assertIn("reconciliation_state_mismatch", bad_req_preview.blockers)
        no_pause = {k: v for k, v in snapshot.items() if k != "newEntriesPaused"}
        preview = model.preview_risk_action(
            "pause_open",
            "demo",
            (),
            (),
            snapshot=no_pause,
            reconciliation=reconciliation,
            now="2026-12-17T00:00:00Z",
        )
        self.assertIn("snapshot_pause_state_missing", preview.blockers)
        no_account = {k: v for k, v in snapshot.items() if k != "accountId"}
        account_missing = model.preview_risk_action(
            "pause_open",
            "demo",
            (),
            (),
            snapshot=no_account,
            reconciliation=reconciliation,
            now="2026-12-17T00:00:00Z",
        )
        self.assertIn("snapshot_account_id_missing", account_missing.blockers)
        account_mixed = model.preview_risk_action(
            "pause_open",
            "demo",
            (),
            (),
            snapshot=snapshot,
            reconciliation={**reconciliation, "accountId": "other-account"},
            now="2026-12-17T00:00:00Z",
        )
        self.assertIn("account_mismatch", account_mixed.blockers)
        unverified = model.preview_risk_action(
            "pause_open",
            "demo",
            (),
            (),
            snapshot=snapshot,
            reconciliation={**reconciliation, "verified": False},
            now="2026-12-17T00:00:00Z",
        )
        self.assertIn("reconciliation_not_verified", unverified.blockers)
        stale_snapshot, stale_reconciliation = _risk_proof(
            "demo",
            (),
            (),
            now="2026-12-17T00:00:00Z",
            snapshot_age=40,
            reconciliation_age=70,
        )
        stale = model.preview_risk_action(
            "pause_open",
            "demo",
            (),
            (),
            snapshot=stale_snapshot,
            reconciliation=stale_reconciliation,
            now="2026-12-17T00:00:00Z",
        )
        self.assertIn("snapshot_stale", stale.blockers)
        self.assertIn("reconciliation_stale", stale.blockers)
        no_current = model.confirm_risk_action(
            valid,
            confirmed=True,
            scope_confirmed=True,
            now="2026-12-17T00:00:05Z",
        )
        self.assertFalse(no_current.allowed)
        self.assertIn("snapshot_missing", no_current.reasons)
        current_snapshot, current_reconciliation = _risk_proof(
            "demo",
            (),
            (),
            now="2026-12-17T00:00:05Z",
            snapshot_id="current",
            reconciliation_id="current-recon",
            snapshot_age=2,
            reconciliation_age=1,
        )
        expired = model.confirm_risk_action(
            valid,
            confirmed=True,
            scope_confirmed=True,
            current_snapshot=current_snapshot,
            current_reconciliation=current_reconciliation,
            now="2026-12-17T00:00:25Z",
        )
        self.assertFalse(expired.allowed)
        self.assertIn("preview_expired", expired.reasons)
        changed_snapshot, changed_reconciliation = _risk_proof(
            "demo",
            [{
                "positionId": "new",
                "environment": "demo",
                "symbol": "BTC",
                "side": "long",
                "contracts": 0.1,
                "averagePrice": 80000.0,
                "ownerType": "strategy",
                "strategyId": "s-new",
            }],
            (),
            now="2026-12-17T00:00:05Z",
            snapshot_id="changed",
            reconciliation_id="changed-recon",
            snapshot_age=2,
            reconciliation_age=1,
        )
        changed = model.confirm_risk_action(
            valid,
            confirmed=True,
            scope_confirmed=True,
            current_snapshot=changed_snapshot,
            current_reconciliation=changed_reconciliation,
            now="2026-12-17T00:00:05Z",
        )
        self.assertFalse(changed.allowed)
        self.assertIn("snapshot_state_mismatch", changed.reasons)
        wrong_account_snapshot = {**current_snapshot, "accountId": "other-account"}
        wrong_account_reconciliation = {
            **current_reconciliation,
            "accountId": "other-account",
        }
        wrong_account = model.confirm_risk_action(
            valid,
            confirmed=True,
            scope_confirmed=True,
            current_snapshot=wrong_account_snapshot,
            current_reconciliation=wrong_account_reconciliation,
            now="2026-12-17T00:00:05Z",
        )
        self.assertFalse(wrong_account.allowed)
        self.assertIn("snapshot_account_mismatch", wrong_account.reasons)
        self.assertIn("reconciliation_account_mismatch", wrong_account.reasons)
        confirmed = model.confirm_risk_action(
            valid,
            confirmed=True,
            scope_confirmed=True,
            current_snapshot=current_snapshot,
            current_reconciliation=current_reconciliation,
            now="2026-12-17T00:00:05Z",
        )
        self.assertTrue(confirmed.allowed)

    def test_environment_scoped_close_all_and_pause_state_consistency(self):
        positions, orders = self._state()
        scopes = (
            {"strategyId": "s-demo-extra", "environment": "demo"},
            {"strategyId": "s-real-extra", "environment": "real"},
        )
        preview = self._preview(
            "close_all_strategies",
            "demo",
            positions,
            orders,
            strategy_ids=scopes,
        )
        self.assertIn("s-demo-extra", preview.strategies_to_stop)
        self.assertNotIn("s-real-extra", preview.strategies_to_stop)
        self.assertIn("s-real-extra", preview.excluded_strategy_ids)
        for command in preview.planned_commands:
            if command["kind"] == "stop_strategy":
                self.assertEqual(command["environment"], "demo")
        self.assertFalse(preview.new_risk_allowed_after)
        authorization = self._confirm(
            preview,
            positions,
            orders,
            strategy_ids=scopes,
        )
        final = model.reconcile_risk_action(
            authorization,
            _final_evidence(authorization, "applied", now="2026-12-17T00:00:10Z"),
            now="2026-12-17T00:00:10Z",
        )
        self.assertFalse(final["newRiskAllowed"])
        paused_preview = self._preview(
            "close_long_only",
            "demo",
            positions,
            orders,
            paused=True,
        )
        self.assertFalse(paused_preview.new_risk_allowed_after)
        paused_auth = self._confirm(
            paused_preview,
            positions,
            orders,
            paused=True,
        )
        paused_final = model.reconcile_risk_action(
            paused_auth,
            _final_evidence(paused_auth, "applied", now="2026-12-17T00:00:10Z"),
            now="2026-12-17T00:00:10Z",
        )
        self.assertFalse(paused_final["newRiskAllowed"])
        unpaused_reduction = self._preview(
            "close_long_only",
            "demo",
            positions,
            orders,
        )
        self.assertTrue(unpaused_reduction.new_risk_allowed_after)

    def test_reconciliation_requires_fresh_target_order_and_equity_evidence(self):
        positions, orders = self._state()
        preview = self._preview("close_all_strategies", "demo", positions, orders)
        authorization = self._confirm(preview, positions, orders)
        now = "2026-12-17T00:00:10Z"
        base = _final_evidence(authorization, "applied", now=now)
        for field in ("targetEvidence", "orderEvidence", "equityEvidence"):
            invalid = {key: value for key, value in base.items() if key != field}
            result = model.reconcile_risk_action(authorization, invalid, now=now)
            self.assertEqual(result["status"], "BLOCKED_UNVERIFIED_FINAL_EVIDENCE", field)
        incomplete = {**base, "evidenceComplete": False}
        self.assertEqual(
            model.reconcile_risk_action(authorization, incomplete, now=now)["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        stale = {**base, "observedAt": "2026-12-16T23:58:00Z"}
        stale_result = model.reconcile_risk_action(authorization, stale, now=now)
        self.assertIn("final_observation_stale", stale_result["reasons"])
        missing_now = model.reconcile_risk_action(authorization, base)
        self.assertIn(
            "reconciliation_evaluation_timestamp_missing",
            missing_now["reasons"],
        )
        unknown_order = _final_evidence(authorization, "applied", now=now)
        unknown_order["orderEvidence"]["orders"][0]["status"] = "MYSTERY"
        self.assertIn(
            "order_evidence_status_unknown:",
            " ".join(
                model.reconcile_risk_action(
                    authorization,
                    unknown_order,
                    now=now,
                )["reasons"]
            ),
        )
        pending_order = _final_evidence(authorization, "applied", now=now)
        pending_order["orderEvidence"]["orders"][0]["status"] = "NOTTRADED"
        pending_result = model.reconcile_risk_action(authorization, pending_order, now=now)
        self.assertIn(
            "applied_status_pending_order_contradiction",
            pending_result["reasons"],
        )
        duplicate_target = _final_evidence(authorization, "applied", now=now)
        duplicate_target["targetEvidence"].append(
            dict(duplicate_target["targetEvidence"][0])
        )
        duplicate_target_result = model.reconcile_risk_action(
            authorization,
            duplicate_target,
            now=now,
        )
        self.assertIn(
            "target_evidence_duplicate:strategy:s-btc-long",
            duplicate_target_result["reasons"],
        )
        duplicate_order = _final_evidence(authorization, "applied", now=now)
        position_entries = [
            item
            for item in duplicate_order["orderEvidence"]["orders"]
            if item["targetId"].startswith("position:")
        ]
        position_entries[1]["orderId"] = position_entries[0]["orderId"]
        duplicate_order_result = model.reconcile_risk_action(
            authorization,
            duplicate_order,
            now=now,
        )
        self.assertTrue(
            any(
                reason.startswith("order_evidence_duplicate_id:")
                for reason in duplicate_order_result["reasons"]
            )
        )
        wrong_target_quantity = _final_evidence(authorization, "applied", now=now)
        quantity_target = next(
            item
            for item in wrong_target_quantity["targetEvidence"]
            if "quantity" in item
        )
        quantity_target["quantity"] += 0.01
        wrong_target_result = model.reconcile_risk_action(
            authorization,
            wrong_target_quantity,
            now=now,
        )
        self.assertIn(
            f"target_evidence_quantity_mismatch:{quantity_target['targetId']}",
            wrong_target_result["reasons"],
        )
        wrong_order_quantity = _final_evidence(authorization, "applied", now=now)
        quantity_order = next(
            item
            for item in wrong_order_quantity["orderEvidence"]["orders"]
            if item["targetId"].startswith("position:")
        )
        quantity_order["quantity"] += 0.01
        wrong_order_result = model.reconcile_risk_action(
            authorization,
            wrong_order_quantity,
            now=now,
        )
        self.assertIn(
            f"order_evidence_quantity_mismatch:{quantity_order['targetId']}",
            wrong_order_result["reasons"],
        )
        missing_position = _final_evidence(authorization, "applied", now=now)
        removed_target = next(
            item["targetId"]
            for item in missing_position["orderEvidence"]["orders"]
            if item["targetId"].startswith("position:")
        )
        missing_position["orderEvidence"]["orders"] = [
            item
            for item in missing_position["orderEvidence"]["orders"]
            if item["targetId"] != removed_target
        ]
        missing_position_result = model.reconcile_risk_action(
            authorization,
            missing_position,
            now=now,
        )
        self.assertIn(
            f"order_evidence_missing:{removed_target}",
            missing_position_result["reasons"],
        )
        duplicate_order_entry = _final_evidence(authorization, "applied", now=now)
        duplicate_entry = next(
            item
            for item in duplicate_order_entry["orderEvidence"]["orders"]
            if item["targetId"].startswith("order:")
        )
        duplicate_order_entry["orderEvidence"]["orders"].append(dict(duplicate_entry))
        duplicate_entry_result = model.reconcile_risk_action(
            authorization,
            duplicate_order_entry,
            now=now,
        )
        self.assertIn(
            f"order_evidence_duplicate_target:{duplicate_entry['targetId']}",
            duplicate_entry_result["reasons"],
        )
        self.assertIn(
            f"order_evidence_duplicate_id:{duplicate_entry['orderId']}",
            duplicate_entry_result["reasons"],
        )

    def test_reconciliation_cross_validates_cancel_and_close_terminal_evidence(self):
        positions, orders = self._state()
        now = "2026-12-17T00:00:10Z"

        cancel_preview = self._preview(
            "cancel_unfilled_open_orders",
            "demo",
            positions,
            orders,
        )
        cancel_auth = self._confirm(
            cancel_preview,
            positions,
            orders,
        )
        self.assertTrue(cancel_auth.new_risk_allowed_after)
        cancel_base = _final_evidence(cancel_auth, "applied", now=now)
        cancel_verified = model.reconcile_risk_action(
            cancel_auth,
            cancel_base,
            now=now,
        )
        self.assertEqual(cancel_verified["status"], "VERIFIED_APPLIED")
        self.assertTrue(cancel_verified["newRiskAllowed"])
        cancel_alltraded = copy.deepcopy(cancel_base)
        cancel_order = next(
            item
            for item in cancel_alltraded["orderEvidence"]["orders"]
            if item["targetId"].startswith("order:")
        )
        cancel_order["status"] = "ALLTRADED"
        blocked_cancel = model.reconcile_risk_action(
            cancel_auth,
            cancel_alltraded,
            now=now,
        )
        self.assertEqual(
            blocked_cancel["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        self.assertTrue(blocked_cancel["blocked"])
        self.assertFalse(blocked_cancel["newRiskAllowed"])
        self.assertIn(
            f"cancel_order_alltraded_contradiction:{cancel_order['targetId']}",
            blocked_cancel["reasons"],
        )

        close_preview = self._preview(
            "close_long_only",
            "demo",
            positions,
            orders,
        )
        close_auth = self._confirm(
            close_preview,
            positions,
            orders,
        )
        close_base = _final_evidence(close_auth, "applied", now=now)
        close_verified = model.reconcile_risk_action(
            close_auth,
            close_base,
            now=now,
        )
        self.assertEqual(close_verified["status"], "VERIFIED_APPLIED")
        self.assertTrue(close_verified["newRiskAllowed"])

        for status, expected_reason in (
            ("CANCELLED", "close_position_terminal_not_applied"),
            ("REJECTED", "close_position_terminal_not_applied"),
            ("PARTTRADED", "close_position_applied_requires_alltraded"),
        ):
            invalid = copy.deepcopy(close_base)
            close_order = next(
                item
                for item in invalid["orderEvidence"]["orders"]
                if item["targetId"].startswith("position:")
            )
            close_order["status"] = status
            result = model.reconcile_risk_action(
                close_auth,
                invalid,
                now=now,
            )
            self.assertEqual(
                result["status"],
                "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
                status,
            )
            self.assertFalse(result["newRiskAllowed"], status)
            self.assertIn(
                f"{expected_reason}:{close_order['targetId']}",
                result["reasons"],
                status,
            )

        missing_filled = copy.deepcopy(close_base)
        close_order = next(
            item
            for item in missing_filled["orderEvidence"]["orders"]
            if item["targetId"].startswith("position:")
        )
        close_order.pop("filledQuantity")
        missing_filled_result = model.reconcile_risk_action(
            close_auth,
            missing_filled,
            now=now,
        )
        self.assertIn(
            f"order_evidence_filled_quantity_missing:{close_order['targetId']}",
            missing_filled_result["reasons"],
        )
        self.assertFalse(missing_filled_result["newRiskAllowed"])

        partial_fill = copy.deepcopy(close_base)
        close_order = next(
            item
            for item in partial_fill["orderEvidence"]["orders"]
            if item["targetId"].startswith("position:")
        )
        close_order["filledQuantity"] = close_order["quantity"] / 2.0
        partial_fill_result = model.reconcile_risk_action(
            close_auth,
            partial_fill,
            now=now,
        )
        self.assertIn(
            f"order_evidence_filled_quantity_mismatch:{close_order['targetId']}",
            partial_fill_result["reasons"],
        )
        self.assertFalse(partial_fill_result["newRiskAllowed"])

    def test_cancel_fill_progress_and_latency_reconciliation_are_fail_closed(self):
        order = {
            "orderId": "latency-fill-order",
            "environment": "demo",
            "symbol": "BTC",
            "side": "long",
            "purpose": "open",
            "status": "PARTTRADED",
            "quantity": 1.0,
            "filledQuantity": 0.1,
            "reduceOnly": False,
            "ownerType": "strategy",
            "strategyId": "s-latency",
        }
        preview = self._preview(
            "cancel_unfilled_open_orders",
            "demo",
            positions=(),
            orders=(order,),
        )
        cancel_command = next(
            command
            for command in preview.planned_commands
            if command["kind"] == "cancel_order"
        )
        self.assertEqual(cancel_command["quantity"], 1.0)
        self.assertEqual(cancel_command["previewFilledQuantity"], 0.1)
        self.assertEqual(cancel_command["remainingQuantity"], 0.9)

        authorization = self._confirm(
            preview,
            positions=(),
            orders=(order,),
        )
        now = "2026-12-17T00:00:10Z"
        base = _final_evidence(authorization, "applied", now=now)
        cancel_evidence = base["orderEvidence"]["orders"][0]
        self.assertEqual(cancel_evidence["quantity"], 1.0)
        self.assertEqual(cancel_evidence["previewFilledQuantity"], 0.1)
        self.assertEqual(cancel_evidence["filledQuantity"], 0.1)
        self.assertEqual(cancel_evidence["canceledQuantity"], 0.9)

        unchanged = model.reconcile_risk_action(
            authorization,
            base,
            now=now,
        )
        self.assertEqual(unchanged["status"], "VERIFIED_APPLIED")
        self.assertTrue(unchanged["newRiskAllowed"])
        self.assertFalse(unchanged["positionRiskReconciliationRequired"])
        self.assertFalse(unchanged["positionRiskReconciliationVerified"])

        excessive = copy.deepcopy(base)
        excessive["orderEvidence"]["orders"][0].update(
            filledQuantity=999.0,
            canceledQuantity=0.0,
        )
        excessive_result = model.reconcile_risk_action(
            authorization,
            excessive,
            now=now,
        )
        self.assertEqual(
            excessive_result["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        self.assertIn(
            "order_evidence_filled_quantity_exceeds_quantity:"
            "order:latency-fill-order",
            excessive_result["reasons"],
        )
        self.assertFalse(excessive_result["newRiskAllowed"])

        latency_fill = copy.deepcopy(base)
        latency_fill["orderEvidence"]["orders"][0].update(
            filledQuantity=0.5,
            canceledQuantity=0.5,
        )
        latency_blocked = model.reconcile_risk_action(
            authorization,
            latency_fill,
            now=now,
        )
        self.assertEqual(
            latency_blocked["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        self.assertTrue(latency_blocked["positionRiskReconciliationRequired"])
        self.assertFalse(latency_blocked["positionRiskReconciliationVerified"])
        self.assertFalse(latency_blocked["newRiskAllowed"])
        self.assertIn(
            "cancel_latency_fill_requires_position_risk_reconciliation:"
            "latency-fill-order",
            latency_blocked["reasons"],
        )

        with_proof = copy.deepcopy(latency_fill)
        with_proof["positionRiskReconciliation"] = (
            _position_risk_reconciliation_proof(
                authorization,
                ("latency-fill-order",),
                observed_at=base["orderEvidence"]["observedAt"],
            )
        )
        verified = model.reconcile_risk_action(
            authorization,
            with_proof,
            now=now,
        )
        self.assertEqual(verified["status"], "VERIFIED_APPLIED")
        self.assertTrue(verified["newRiskAllowed"])
        self.assertTrue(verified["positionRiskReconciliationRequired"])
        self.assertTrue(verified["positionRiskReconciliationVerified"])
        self.assertEqual(
            verified["latencyFillOrderIds"],
            ["latency-fill-order"],
        )

        omitted_filled = copy.deepcopy(base)
        omitted_filled["orderEvidence"]["orders"][0].pop("filledQuantity")
        omitted_filled_result = model.reconcile_risk_action(
            authorization,
            omitted_filled,
            now=now,
        )
        self.assertIn(
            "order_evidence_filled_quantity_missing:"
            "order:latency-fill-order",
            omitted_filled_result["reasons"],
        )
        self.assertFalse(omitted_filled_result["newRiskAllowed"])

        preview_mismatch = copy.deepcopy(base)
        preview_mismatch["orderEvidence"]["orders"][0][
            "previewFilledQuantity"
        ] = 0.2
        preview_mismatch_result = model.reconcile_risk_action(
            authorization,
            preview_mismatch,
            now=now,
        )
        self.assertIn(
            "order_evidence_preview_filled_quantity_mismatch:"
            "order:latency-fill-order",
            preview_mismatch_result["reasons"],
        )
        self.assertFalse(preview_mismatch_result["newRiskAllowed"])

        for field, expected_reason in (
            (
                "previewFilledQuantity",
                "order_evidence_preview_filled_quantity_missing",
            ),
            (
                "canceledQuantity",
                "order_evidence_canceled_quantity_missing",
            ),
        ):
            missing_field = copy.deepcopy(base)
            missing_field["orderEvidence"]["orders"][0].pop(field)
            missing_result = model.reconcile_risk_action(
                authorization,
                missing_field,
                now=now,
            )
            self.assertTrue(
                any(
                    reason.startswith(
                        f"{expected_reason}:order:latency-fill-order"
                    )
                    for reason in missing_result["reasons"]
                ),
                field,
            )
            self.assertFalse(missing_result["newRiskAllowed"])

        below_preview = copy.deepcopy(base)
        below_preview["orderEvidence"]["orders"][0].update(
            filledQuantity=0.05,
            canceledQuantity=0.95,
        )
        below_result = model.reconcile_risk_action(
            authorization,
            below_preview,
            now=now,
        )
        self.assertIn(
            "order_evidence_filled_quantity_below_preview:"
            "order:latency-fill-order",
            below_result["reasons"],
        )

        wrong_conservation = copy.deepcopy(base)
        wrong_conservation["orderEvidence"]["orders"][0].update(
            canceledQuantity=0.5,
        )
        conservation_result = model.reconcile_risk_action(
            authorization,
            wrong_conservation,
            now=now,
        )
        self.assertIn(
            "order_evidence_canceled_quantity_mismatch:"
            "order:latency-fill-order",
            conservation_result["reasons"],
        )

        wrong_proof_ids = copy.deepcopy(with_proof)
        wrong_proof_ids["positionRiskReconciliation"][
            "reconciledOrderIds"
        ] = ["other-order"]
        wrong_proof_result = model.reconcile_risk_action(
            authorization,
            wrong_proof_ids,
            now=now,
        )
        self.assertIn(
            "position_risk_reconciliation_order_ids_mismatch",
            wrong_proof_result["reasons"],
        )
        self.assertFalse(wrong_proof_result["newRiskAllowed"])

        stale_proof = copy.deepcopy(with_proof)
        stale_proof["positionRiskReconciliation"]["observedAt"] = (
            "2026-12-16T23:57:00Z"
        )
        stale_proof_result = model.reconcile_risk_action(
            authorization,
            stale_proof,
            now=now,
        )
        self.assertIn(
            "position_risk_reconciliation_stale",
            stale_proof_result["reasons"],
        )
        self.assertFalse(stale_proof_result["newRiskAllowed"])

        reused_proof_id = copy.deepcopy(with_proof)
        reused_proof_id["positionRiskReconciliation"][
            "reconciliationId"
        ] = authorization.reconciliation_id
        reused_proof_result = model.reconcile_risk_action(
            authorization,
            reused_proof_id,
            now=now,
        )
        self.assertIn(
            "position_risk_reconciliation_id_reused_from_confirmation",
            reused_proof_result["reasons"],
        )
        self.assertFalse(reused_proof_result["newRiskAllowed"])

        pre_confirmation = copy.deepcopy(with_proof)
        earlier_observed = "2026-12-17T00:00:02Z"
        pre_confirmation["observedAt"] = earlier_observed
        pre_confirmation["equityEvidence"]["observedAt"] = earlier_observed
        pre_confirmation["orderEvidence"]["observedAt"] = earlier_observed
        pre_confirmation["positionRiskReconciliation"][
            "observedAt"
        ] = earlier_observed
        for item in pre_confirmation["targetEvidence"]:
            item["observedAt"] = earlier_observed
        for item in pre_confirmation["orderEvidence"]["orders"]:
            item["observedAt"] = earlier_observed
        pre_confirmation_result = model.reconcile_risk_action(
            authorization,
            pre_confirmation,
            now=now,
        )
        self.assertIn(
            "position_risk_reconciliation_precedes_confirmation",
            pre_confirmation_result["reasons"],
        )
        self.assertFalse(pre_confirmation_result["newRiskAllowed"])

        failed_latency = copy.deepcopy(with_proof)
        failed_latency["status"] = "failed"
        failed_latency["targetEvidence"][0]["status"] = "failed"
        failed_latency["orderEvidence"]["orders"][0]["status"] = "REJECTED"
        failed_latency["remainingTargets"] = 1
        failed_latency_result = model.reconcile_risk_action(
            authorization,
            failed_latency,
            now=now,
        )
        self.assertEqual(
            failed_latency_result["status"],
            "FAILED_MANUAL_REVIEW",
        )
        self.assertTrue(
            failed_latency_result["positionRiskReconciliationRequired"]
        )
        self.assertTrue(
            failed_latency_result["positionRiskReconciliationVerified"]
        )
        self.assertFalse(failed_latency_result["newRiskAllowed"])

    def test_reconciliation_binds_all_evidence_to_authorization_context(self):
        positions, orders = self._state()
        preview = self._preview(
            "close_long_only",
            "demo",
            positions,
            orders,
        )
        authorization = self._confirm(preview, positions, orders)
        now = "2026-12-17T00:00:10Z"
        base = _final_evidence(authorization, "applied", now=now)
        self.assertEqual(
            model.reconcile_risk_action(authorization, base, now=now)["status"],
            "VERIFIED_APPLIED",
        )

        def assert_blocked(mutator, expected_reason):
            candidate = copy.deepcopy(base)
            mutator(candidate)
            result = model.reconcile_risk_action(
                authorization,
                candidate,
                now=now,
            )
            self.assertEqual(
                result["status"],
                "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
                expected_reason,
            )
            self.assertTrue(result["blocked"], expected_reason)
            self.assertFalse(result["newRiskAllowed"], expected_reason)
            self.assertIn(expected_reason, result["reasons"])

        assert_blocked(
            lambda item: item.pop("accountId"),
            "final_state_account_id_missing",
        )
        assert_blocked(
            lambda item: item.pop("environment"),
            "final_state_environment_missing",
        )
        assert_blocked(
            lambda item: item.update(accountId="other-account"),
            "final_state_account_mismatch",
        )
        assert_blocked(
            lambda item: item.update(environment="real"),
            "final_state_environment_mismatch",
        )

        def target_path(candidate):
            return candidate["targetEvidence"][0]

        first_target_id = base["targetEvidence"][0]["targetId"]
        assert_blocked(
            lambda item: target_path(item).pop("accountId"),
            f"target_evidence_account_id_missing:{first_target_id}",
        )
        assert_blocked(
            lambda item: target_path(item).update(environment="real"),
            f"target_evidence_environment_mismatch:{first_target_id}",
        )
        assert_blocked(
            lambda item: item["orderEvidence"].pop("accountId"),
            "order_evidence_account_id_missing",
        )
        assert_blocked(
            lambda item: item["orderEvidence"].update(environment="real"),
            "order_evidence_environment_mismatch",
        )

        def first_order(candidate):
            return candidate["orderEvidence"]["orders"][0]

        first_order_id = base["orderEvidence"]["orders"][0]["orderId"]
        assert_blocked(
            lambda item: first_order(item).pop("environment"),
            f"order_evidence_item_environment_missing:{first_order_id}",
        )
        assert_blocked(
            lambda item: first_order(item).update(accountId="other-account"),
            f"order_evidence_item_account_mismatch:{first_order_id}",
        )
        assert_blocked(
            lambda item: item["equityEvidence"].pop("accountId"),
            "equity_evidence_account_id_missing",
        )
        assert_blocked(
            lambda item: item["equityEvidence"].update(environment="real"),
            "equity_evidence_environment_mismatch",
        )

        missing_authorization_context = replace(
            authorization,
            account_id="",
        )
        result = model.reconcile_risk_action(
            missing_authorization_context,
            base,
            now=now,
        )
        self.assertEqual(
            result["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        self.assertIn("authorization_account_id_missing", result["reasons"])
        self.assertFalse(result["newRiskAllowed"])

    def test_reconciliation_rejects_forged_authorization_action_metadata(self):
        positions, orders = self._state()
        preview = self._preview(
            "close_all_strategies",
            "demo",
            positions,
            orders,
        )
        authorization = self._confirm(preview, positions, orders)
        now = "2026-12-17T00:00:10Z"
        evidence = _final_evidence(authorization, "applied", now=now)
        verified = model.reconcile_risk_action(
            authorization,
            evidence,
            now=now,
        )
        self.assertEqual(verified["status"], "VERIFIED_APPLIED")
        self.assertFalse(verified["newRiskAllowed"])

        forged_action = replace(
            authorization,
            action=model.RiskAction.PAUSE_RESEARCH,
            new_risk_allowed_after=True,
            pause_new_entries=False,
            stops_strategies=False,
        )
        action_result = model.reconcile_risk_action(
            forged_action,
            evidence,
            now=now,
        )
        self.assertEqual(
            action_result["status"],
            "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        )
        self.assertFalse(action_result["newRiskAllowed"])
        self.assertTrue(
            any(
                reason.startswith("authorization_command_action_mismatch:")
                for reason in action_result["reasons"]
            )
        )

        forged_new_risk = replace(
            authorization,
            new_risk_allowed_after=True,
        )
        new_risk_result = model.reconcile_risk_action(
            forged_new_risk,
            evidence,
            now=now,
        )
        self.assertIn(
            "authorization_new_risk_inconsistent_with_action",
            new_risk_result["reasons"],
        )
        self.assertFalse(new_risk_result["newRiskAllowed"])

        forged_pause = replace(
            authorization,
            pause_new_entries=True,
        )
        pause_result = model.reconcile_risk_action(
            forged_pause,
            evidence,
            now=now,
        )
        self.assertIn(
            "authorization_pause_new_entries_inconsistent_with_action",
            pause_result["reasons"],
        )
        self.assertFalse(pause_result["newRiskAllowed"])

        forged_reduce_only = replace(
            authorization,
            reduce_only_close_orders=False,
        )
        reduce_only_result = model.reconcile_risk_action(
            forged_reduce_only,
            evidence,
            now=now,
        )
        self.assertIn(
            "authorization_reduce_only_close_inconsistent_with_action",
            reduce_only_result["reasons"],
        )
        self.assertFalse(reduce_only_result["newRiskAllowed"])

        forged_target_ids = replace(
            authorization,
            target_ids=authorization.target_ids[:-1],
        )
        target_ids_result = model.reconcile_risk_action(
            forged_target_ids,
            evidence,
            now=now,
        )
        self.assertIn(
            "authorization_target_ids_inconsistent_with_commands",
            target_ids_result["reasons"],
        )
        self.assertFalse(target_ids_result["newRiskAllowed"])

        pause_preview = self._preview(
            "pause_open",
            "demo",
            positions,
            orders,
        )
        pause_authorization = self._confirm(
            pause_preview,
            positions,
            orders,
        )
        missing_pause_command = replace(
            pause_authorization,
            planned_commands=(),
            target_ids=(),
        )
        missing_pause_result = model.reconcile_risk_action(
            missing_pause_command,
            _final_evidence(
                pause_authorization,
                "applied",
                now=now,
            ),
            now=now,
        )
        self.assertIn(
            "authorization_required_pause_new_entries_command_missing",
            missing_pause_result["reasons"],
        )
        self.assertFalse(missing_pause_result["newRiskAllowed"])


class HealthVisualAndWorkbenchTests(unittest.TestCase):
    def _raw_health(self, at="2026-12-17T08:00:00+08:00"):
        return {
            spec.key: {
                "observedAt": at,
                "value": 0 if spec.key in {"running_strategies", "restarts_and_exceptions"} else "ok",
                "source": "fixture",
                "status": "ok",
            }
            for spec in model.HEALTH_CHECK_SPECS
        }

    def test_health_fresh_stale_missing_down_and_unknown_are_distinct(self):
        fresh = model.build_health_snapshot(
            self._raw_health(),
            "2026-12-17T08:00:00+08:00",
        )
        self.assertEqual(fresh["overallStatus"], "HEALTHY")
        self.assertEqual(fresh["counts"]["healthy"], 14)
        stale_raw = self._raw_health()
        stale_raw["latest_candle"]["observedAt"] = "2026-12-17T07:50:00+08:00"
        stale = model.build_health_snapshot(
            stale_raw,
            "2026-12-17T08:00:00+08:00",
        )
        self.assertEqual(stale["overallStatus"], "STALE")
        self.assertEqual(stale["staleFields"], ["latest_candle"])
        missing_raw = self._raw_health()
        missing_raw.pop("disk")
        missing = model.build_health_snapshot(
            missing_raw,
            "2026-12-17T08:00:00+08:00",
        )
        self.assertEqual(missing["overallStatus"], "UNKNOWN")
        disk = next(item for item in missing["checks"] if item["key"] == "disk")
        self.assertIsNone(disk["value"])
        self.assertEqual(disk["status"], "UNKNOWN")
        down_raw = self._raw_health()
        down_raw["websocket"]["status"] = "down"
        down_raw["websocket"]["reason"] = "socket_closed"
        down = model.build_health_snapshot(
            down_raw,
            "2026-12-17T08:00:00+08:00",
        )
        self.assertEqual(down["overallStatus"], "DOWN")
        future_raw = self._raw_health()
        future_raw["cpu"]["observedAt"] = "2026-12-17T09:00:00+08:00"
        future = model.build_health_snapshot(
            future_raw,
            "2026-12-17T08:00:00+08:00",
        )
        cpu = next(item for item in future["checks"] if item["key"] == "cpu")
        self.assertEqual(cpu["status"], "UNKNOWN")
        self.assertEqual(cpu["reason"], "future_observation_timestamp")

    def test_recovery_requires_reconciliation_authorization_and_never_fabricates(self):
        default = model.recovery_plan(environment="demo")
        self.assertFalse(default["demo"]["resumeAllowed"])
        self.assertIn("demo_reconciliation_not_verified", default["demo"]["blockers"])
        demo = model.recovery_plan(
            environment="demo",
            demo_reconciliation_verified=True,
            demo_recovery_authorized=True,
        )
        self.assertTrue(demo["demo"]["resumeAllowed"])
        live_blocked = model.recovery_plan(
            environment="real",
            live_reconciliation_verified=True,
            live_recovery_authorized=False,
        )
        self.assertFalse(live_blocked["live"]["resumeAllowed"])
        self.assertIn(
            "live_independent_authorization_missing",
            live_blocked["live"]["blockers"],
        )
        live = model.recovery_plan(
            environment="real",
            live_reconciliation_verified=True,
            live_recovery_authorized=True,
        )
        self.assertTrue(live["live"]["resumeAllowed"])
        self.assertFalse(live["fabricateMissedTrades"])
        self.assertFalse(live["duplicateOrdersAllowed"])
        self.assertFalse(live["windowsAutoStartEnabled"])
        self.assertFalse(live["executed"])
        self.assertFalse(live["networkCalled"])

    def test_health_rejects_missing_status_and_null_or_empty_values(self):
        raw = self._raw_health()
        raw["cpu"]["status"] = None
        raw["memory"]["value"] = ""
        raw["disk"]["value"] = {}
        raw["version"]["status"] = "mystery"
        snapshot = model.build_health_snapshot(
            raw,
            "2026-12-17T08:00:00+08:00",
        )
        checks = {item["key"]: item for item in snapshot["checks"]}
        self.assertEqual(checks["cpu"]["status"], "UNKNOWN")
        self.assertEqual(checks["cpu"]["reason"], "missing_reported_status")
        self.assertEqual(checks["memory"]["status"], "UNKNOWN")
        self.assertEqual(checks["memory"]["reason"], "missing_or_empty_value")
        self.assertEqual(checks["disk"]["status"], "UNKNOWN")
        self.assertEqual(checks["disk"]["reason"], "missing_or_empty_value")
        self.assertEqual(checks["version"]["status"], "UNKNOWN")
        self.assertEqual(checks["version"]["reason"], "invalid_reported_status")
        self.assertEqual(snapshot["overallStatus"], "UNKNOWN")
        no_timestamp = self._raw_health()
        no_timestamp["websocket"]["status"] = "down"
        no_timestamp["websocket"].pop("observedAt")
        unknown = model.build_health_snapshot(
            no_timestamp,
            "2026-12-17T08:00:00+08:00",
        )
        websocket = next(item for item in unknown["checks"] if item["key"] == "websocket")
        self.assertEqual(websocket["status"], "UNKNOWN")
        self.assertEqual(websocket["reason"], "missing_observation_timestamp")

    def test_workbench_and_visual_matrices_are_complete_and_truthful(self):
        workbench = model.workbench_panel_matrix(
            {
                "environment": True,
                "serviceStatus": False,
                "account": False,
                "markets": True,
                "strategyEvidence": True,
                "waitReason": False,
                "positions": False,
                "orders": False,
                "fills": False,
                "decisions": True,
                "riskEvents": False,
                "researchStatus": False,
            },
            reasons={"account": "unverified"},
        )
        self.assertEqual(workbench["panelCount"], 12)
        self.assertEqual(workbench["availableCount"], 4)
        self.assertFalse(workbench["allRequiredAvailable"])
        account = next(item for item in workbench["panels"] if item["key"] == "account")
        self.assertEqual(account["reason"], "unverified")
        with self.assertRaises(ValueError):
            model.workbench_panel_matrix({"unknown": True})
        visual = model.visual_system_matrix()
        self.assertEqual(visual["checkCount"], 11)
        self.assertEqual(
            {item["key"] for item in visual["viewports"]},
            {
                "desktopWide",
                "desktop",
                "tabletLandscape",
                "tabletPortrait",
                "mobile",
                "mobileCompact",
            },
        )
        self.assertEqual(min(item["width"] for item in visual["viewports"]), 320)
        statuses = {item["key"]: item["status"] for item in visual["checks"]}
        self.assertEqual(statuses["brand"], "existing")
        self.assertEqual(statuses["collapsibleMenu"], "missing")
        self.assertEqual(statuses["themes"], "partial")
        self.assertEqual(statuses["charts"], "partial")
        self.assertEqual(statuses["tables"], "partial")
        self.assertFalse(visual["browserAcceptanceVerified"])
        for gap in visual["gaps"]:
            self.assertTrue(gap["acceptanceTest"])


if __name__ == "__main__":
    unittest.main()
