import copy
from concurrent.futures import ThreadPoolExecutor
import inspect
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parent))

import round3_ops12 as ops


AT = "2026-12-16T00:10:00Z"
MODEL = "offline-research-model"


def proposal(proposal_id="proposal-btc-momentum"):
    return {
        "schemaVersion": ops.PROPOSAL_SCHEMA_VERSION,
        "proposalId": proposal_id,
        "createdAt": "2026-12-16T00:00:00Z",
        "source": {"type": "ai", "model": MODEL, "provider": "local-fixture"},
        "title": "BTC short-window momentum continuation",
        "hypothesis": "A sustained move after a quiet window persists after trading costs.",
        "mechanism": "Trend followers and liquidity withdrawal can extend the move.",
        "symbols": ["BTC"],
        "timeframe": "4H",
        "direction": "both",
        "factor": {
            "name": "close_momentum",
            "inputs": ["close"],
            "formula": "close / lag(close, 20) - 1",
            "lookbackBars": 21,
        },
        "rules": {
            "entry": {"factor": "close_momentum", "op": "gt", "value": 0.05},
            "exit": {"factor": "close_momentum", "op": "lte", "value": 0.0},
            "risk": {
                "stopAtr": 2.0,
                "targetAtr": 3.0,
                "maxHoldBars": 12,
                "maxRiskUsdt": 1.0,
                "cooldownBars": 4,
            },
            "parameters": {"entry_threshold": 0.05},
        },
        "invalidation": ["Close below the pre-entry ATR stop or after 12 bars."],
        "expectedEffect": "Positive cost-adjusted return in an independent out-of-sample window.",
    }


def passed_downstream():
    return {
        stage: {"status": "passed", "evidence": {"stage": stage}}
        for stage in ops.PIPELINE_STAGES[1:]
    }


def completed_handlers(cadences=None):
    return {
        cadence: (lambda task: {"status": "completed", "evidence": {"taskId": task["taskId"]}})
        for cadence in (cadences or ops.CADENCES)
    }


class ProposalPipelineTests(unittest.TestCase):
    def test_six_stage_success_is_demo_candidate_only(self):
        normalized = ops.validate_proposal(proposal())
        self.assertEqual(normalized["createdAt"], "2026-12-16T00:00:00Z")
        result = ops.run_proposal_pipeline(normalized, passed_downstream(), at=AT)
        self.assertEqual(result["status"], "candidate")
        self.assertTrue(result["candidate"])
        self.assertEqual([stage["stage"] for stage in result["stages"]], list(ops.PIPELINE_STAGES))
        self.assertTrue(all(stage["status"] == "passed" for stage in result["stages"]))
        self.assertEqual(
            result["promotion"],
            {"demoCandidate": True, "realTrades": False, "approvedLive": False},
        )
        self.assertEqual(result["permissions"], ops.PERMISSIONS)
        self.assertFalse(result["permissions"]["orders"])
        self.assertFalse(result["permissions"]["live"])
        self.assertFalse(result["permissions"]["realTradePromotion"])
        self.assertIsNone(result["failure"])
        with_counts = passed_downstream()
        with_counts["isolated_replay"] = {
            "status": "passed",
            "evidence": {"orders": 120, "live": False, "trades": 42},
        }
        counted = ops.run_proposal_pipeline(normalized, with_counts, at=AT)
        self.assertEqual(counted["status"], "candidate")

    def test_proposal_schema_rejects_executable_formula_and_unsafe_changes(self):
        unsafe = proposal()
        unsafe["code"] = "import os"
        unsafe["factor"]["formula"] = "__import__('os').system('whoami')"
        unsafe["rules"]["risk"]["maxRiskUsdt"] = 5
        unsafe["rules"]["entry"] = {"factor": "close_momentum", "op": "exec", "value": 1}
        issues = ops.proposal_issues(unsafe)
        self.assertTrue(any("unknown keys: code" in issue for issue in issues))
        self.assertTrue(any("factor.formula" in issue for issue in issues))
        self.assertTrue(any("maxRiskUsdt" in issue for issue in issues))
        self.assertTrue(any("rules.entry.op" in issue for issue in issues))
        with self.assertRaises(ops.ProposalSchemaError):
            ops.validate_proposal(unsafe)

    def test_missing_or_skipped_stage_is_rejected_and_logged(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "pipeline-failures.jsonl"
            stages = passed_downstream()
            del stages["isolated_replay"]
            result = ops.run_proposal_pipeline(proposal(), stages, at=AT, failure_log=log)
            self.assertEqual(result["status"], "rejected")
            self.assertFalse(result["candidate"])
            self.assertEqual(result["failedStage"], "isolated_replay")
            self.assertEqual(result["failure"]["code"], "stage_skipped")
            statuses = {stage["stage"]: stage["status"] for stage in result["stages"]}
            self.assertEqual(statuses["ai_proposal"], "passed")
            self.assertEqual(statuses["rule_check"], "passed")
            self.assertEqual(statuses["isolated_replay"], "missing")
            self.assertEqual(statuses["independent_oos"], "blocked")
            self.assertTrue(result["failureRecorded"])
            self.assertEqual(result["failureLog"], str(log))
            lines = log.read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(lines), 1)
            recorded = json.loads(lines[0])
            self.assertEqual(recorded["failedStage"], "isolated_replay")
            self.assertEqual(recorded["failure"]["code"], "stage_skipped")
            self.assertFalse(recorded["permissions"]["orders"])

            explicit_skip = passed_downstream()
            explicit_skip["independent_oos"] = {"status": "skipped", "reason": "test skip"}
            skipped = ops.run_proposal_pipeline(proposal(), explicit_skip)
            self.assertEqual(skipped["failedStage"], "independent_oos")
            self.assertEqual(skipped["failure"]["code"], "stage_skipped")
            self.assertEqual(skipped["stages"][3]["status"], "skipped")

    def test_failed_stage_halts_later_handlers_and_records_failure(self):
        calls = []

        def passed(stage):
            def handler(normalized, context):
                calls.append((stage, len(context["priorStages"])))
                return {"status": "passed", "evidence": {"checked": True}}

            return handler

        def rejected(normalized, context):
            calls.append(("isolated_replay", len(context["priorStages"])))
            return {"status": "failed", "error": {"code": "replay_net_loss"}}

        pipeline = ops.ProposalPipeline(
            {
                "rule_check": passed("rule_check"),
                "isolated_replay": rejected,
                "independent_oos": passed("independent_oos"),
                "adversarial_audit": passed("adversarial_audit"),
                "demo_candidate": passed("demo_candidate"),
            }
        )
        result = pipeline.run(proposal(), at=AT)
        self.assertEqual(
            calls,
            [("rule_check", 1), ("isolated_replay", 2)],
        )
        self.assertEqual(result["status"], "rejected")
        self.assertEqual(result["failedStage"], "isolated_replay")
        self.assertEqual(result["failure"]["code"], "stage_failed")
        self.assertEqual(result["failure"]["detail"], {"code": "replay_net_loss"})
        statuses = {stage["stage"]: stage["status"] for stage in result["stages"]}
        self.assertEqual(statuses["isolated_replay"], "failed")
        self.assertEqual(statuses["independent_oos"], "blocked")
        self.assertEqual(statuses["demo_candidate"], "blocked")

    def test_stage_list_order_and_real_trade_attempt_are_rejected(self):
        stages = passed_downstream()
        ordered = [
            {"stage": stage, **stages[stage]}
            for stage in ops.PIPELINE_STAGES[1:]
        ]
        all_six = [{"stage": "ai_proposal", "status": "passed"}, *ordered]
        swapped = [all_six[1], all_six[0], *all_six[2:]]
        result = ops.run_proposal_pipeline(proposal(), swapped)
        self.assertEqual(result["failure"]["code"], "stage_order_invalid")

        live_attempt = passed_downstream()
        live_attempt["adversarial_audit"] = {
            "status": "passed",
            "permissions": {"orders": True, "live": True},
        }
        blocked = ops.run_proposal_pipeline(proposal(), live_attempt)
        self.assertEqual(blocked["status"], "rejected")
        self.assertEqual(blocked["failure"]["code"], "real_trade_promotion_forbidden")
        self.assertFalse(blocked["permissions"]["orders"])
        self.assertFalse(blocked["promotion"]["realTrades"])

    def test_deterministic_rule_stage_passes_valid_proposal(self):
        checked = ops.deterministic_rule_check(proposal())
        self.assertEqual(checked["status"], "passed")
        self.assertTrue(checked["checks"]["formulaAllowlist"])
        self.assertEqual(checked["proposalHash"], ops.proposal_digest(proposal()))
        stages = passed_downstream()
        stages["rule_check"] = checked
        result = ops.run_proposal_pipeline(proposal(), stages)
        self.assertEqual(result["status"], "candidate")

    def test_handler_pipeline_runs_all_six_stages_on_success(self):
        downstream = passed_downstream()
        observed = []

        def handler(stage):
            def run(normalized, context):
                observed.append((stage, context["proposalHash"]))
                self.assertEqual(context["proposal"]["proposalId"], normalized["proposalId"])
                return downstream[stage]

            return run

        handlers = {
            stage: handler(stage)
            for stage in ops.PIPELINE_STAGES[1:]
        }
        result = ops.ProposalPipeline(handlers).run(proposal(), at=AT)
        self.assertEqual(result["status"], "candidate")
        self.assertEqual(
            [stage for stage, _ in observed],
            list(ops.PIPELINE_STAGES[1:]),
        )
        self.assertTrue(all(proposal_hash == result["proposalHash"] for _, proposal_hash in observed))


class AIAdvisoryTests(unittest.TestCase):
    def test_default_advisor_is_disabled_zero_call_zero_budget(self):
        advisor = ops.AIAdvisor()
        policy = advisor.policy(as_of=AT)
        self.assertFalse(policy["providerConfigured"])
        self.assertEqual(policy["calls"], 0)
        self.assertEqual(policy["payBudgetUsd"], 0.0)
        self.assertIsNone(policy["serverCostUsd"])
        self.assertFalse(policy["aiOverride"])
        self.assertFalse(policy["orders"])
        self.assertFalse(policy["live"])

        decision = {"symbol": "BTC", "side": 1, "quantity": 0.01, "rule": "4H momentum"}
        before = copy.deepcopy(decision)
        envelope = advisor.advise(
            decision,
            idempotency_key="advisory-default",
            prompt="Explain the deterministic decision.",
            at=AT,
        )
        self.assertEqual(envelope["status"], "unavailable")
        self.assertEqual(envelope["error"]["code"], "provider_not_configured")
        self.assertEqual(envelope["deterministicDecision"], before)
        self.assertEqual(envelope["decisionHash"], ops.decision_digest(before))
        self.assertEqual(envelope["decisionHashAfter"], envelope["decisionHash"])
        self.assertTrue(envelope["unchanged"])
        self.assertEqual(decision, before)
        summary = advisor.ledger.summary(as_of=AT)
        self.assertEqual(summary["calls"], 0)
        self.assertEqual(summary["estimatedCostUsd"], 0.0)
        self.assertIsNone(summary["serverCostUsd"])
        self.assertIsNone(summary["totalCostUsd"])

    def test_advisory_cannot_mutate_decision_or_spoof_hash(self):
        decision = {"symbol": "BTC", "side": 1, "size": 0.02}
        before = copy.deepcopy(decision)
        advisory = {
            "symbol": "BTC",
            "side": -1,
            "size": 99,
            "decisionHash": "0" * 64,
            "orders": [{"submit": True}],
        }
        envelope = ops.attach_ai_advisory(decision, advisory)
        self.assertEqual(decision, before)
        self.assertEqual(envelope["deterministicDecision"], before)
        self.assertEqual(envelope["decisionHash"], ops.decision_digest(before))
        self.assertEqual(envelope["decisionHashAfter"], envelope["decisionHash"])
        self.assertEqual(envelope["advisory"], advisory)
        self.assertFalse(envelope["unchanged"] is False)
        self.assertFalse(envelope["separation"]["decisionChanged"])
        self.assertFalse(envelope["separation"]["aiOverride"])
        self.assertFalse(envelope["separation"]["orders"])
        self.assertEqual(envelope["permissions"], ops.PERMISSIONS)

    def test_mock_provider_uses_ledger_idempotency_and_cache(self):
        requests = []

        def provider(request):
            requests.append(copy.deepcopy(request))
            return {
                "advisory": {"summary": "Trend continuation explained.", "actionable": False},
                "usage": {"inputTokens": 1000, "outputTokens": 500, "totalTokens": 1500},
            }

        ledger = ops.AIUsageLedger(
            daily_budget_usd=0.01,
            prices={"inputPerMillion": 1.0, "outputPerMillion": 2.0},
            server_cost_usd=None,
        )
        advisor = ops.AIAdvisor(provider=provider, ledger=ledger, model="mock-model")
        decision = {"symbol": "BTC", "side": 1, "size": 0.01}
        first = advisor.advise(
            decision,
            idempotency_key="same-request",
            prompt="Explain this rule decision.",
            max_cost_usd=0.005,
            at=AT,
        )
        self.assertEqual(first["status"], "ok")
        self.assertFalse(first["cacheHit"])
        self.assertEqual(len(requests), 1)
        self.assertEqual(first["deterministicDecision"], decision)
        self.assertEqual(first["decisionHash"], ops.decision_digest(decision))
        self.assertEqual(first["usageEntry"]["model"], "mock-model")
        self.assertEqual(
            first["usageEntry"]["tokens"],
            {
                "inputTokens": 1000,
                "outputTokens": 500,
                "totalTokens": 1500,
                "cachedInputTokens": None,
            },
        )
        self.assertAlmostEqual(first["usageEntry"]["estimatedCostUsd"], 0.002)
        self.assertEqual(advisor.calls, 1)

        cached = advisor.advise(
            decision,
            idempotency_key="same-request",
            prompt="Explain this rule decision.",
            max_cost_usd=0.005,
            at="2026-12-16T00:11:00Z",
        )
        self.assertEqual(cached["status"], "cached")
        self.assertTrue(cached["cacheHit"])
        self.assertEqual(cached["advisory"], {"summary": "Trend continuation explained.", "actionable": False})
        self.assertEqual(len(requests), 1)
        self.assertEqual(advisor.calls, 1)
        summary = ledger.summary(as_of=AT)
        self.assertEqual(summary["calls"], 1)
        self.assertEqual(summary["cacheHits"], 1)
        self.assertAlmostEqual(summary["estimatedCostUsd"], 0.002)
        self.assertAlmostEqual(summary["remainingUsd"], 0.008)
        self.assertIsNone(summary["serverCostUsd"])

        conflict = advisor.advise(
            {"symbol": "BTC", "side": -1, "size": 0.01},
            idempotency_key="same-request",
            prompt="Explain a different decision.",
            max_cost_usd=0.005,
            at=AT,
        )
        self.assertEqual(conflict["status"], "error")
        self.assertEqual(conflict["error"]["code"], "idempotency_conflict")
        self.assertEqual(len(requests), 1)

    def test_budget_cap_blocks_provider_before_call_and_failure_preserves_rules(self):
        calls = []

        def provider(request):
            calls.append(request)
            return {"advisory": "ok", "usage": {"totalTokens": 1}}

        advisor = ops.AIAdvisor(
            provider=provider,
            model="mock-model",
            daily_budget_usd=0.001,
            prices={"inputPerMillion": 1.0, "outputPerMillion": 2.0},
        )
        decision = {"symbol": "BTC", "side": 1}
        blocked = advisor.advise(
            decision,
            idempotency_key="over-cap",
            prompt="Explain.",
            max_cost_usd=0.002,
            at=AT,
        )
        self.assertEqual(blocked["status"], "budget_blocked")
        self.assertEqual(blocked["error"]["code"], "BudgetExceeded")
        self.assertEqual(calls, [])
        self.assertEqual(advisor.calls, 0)
        self.assertEqual(blocked["decisionHash"], ops.decision_digest(decision))
        self.assertTrue(blocked["unchanged"])

        unbounded = advisor.advise(
            decision,
            idempotency_key="no-bound",
            prompt="Explain.",
            at=AT,
        )
        self.assertEqual(unbounded["status"], "unavailable")
        self.assertEqual(unbounded["error"]["code"], "reservation_required")
        self.assertEqual(calls, [])

        failing = ops.AIAdvisor(
            provider=lambda request: (_ for _ in ()).throw(RuntimeError("model outage")),
            model="mock-model",
            daily_budget_usd=0.01,
            prices={"perMillion": 1.0},
        )
        failed = failing.advise(
            decision,
            idempotency_key="failure",
            prompt="Explain.",
            max_cost_usd=0.001,
            at=AT,
        )
        self.assertEqual(failed["status"], "error")
        self.assertEqual(failed["error"]["code"], "provider_error")
        self.assertEqual(failed["deterministicDecision"], decision)
        self.assertEqual(failed["decisionHash"], ops.decision_digest(decision))
        self.assertEqual(failing.calls, 1)
        failed_summary = failing.ledger.summary(as_of=AT)
        self.assertEqual(failed_summary["calls"], 0)
        self.assertEqual(failed_summary["activeReservations"], 0)
        self.assertTrue(
            any(event["type"] == "reservation_released" for event in failing.ledger.events)
        )

    def test_zero_budget_and_unknown_pricing_never_call_provider(self):
        requests = []

        def provider(request):
            requests.append(request)
            return {"advisory": "ok", "usage": {"totalTokens": 1}}

        zero_budget = ops.AIAdvisor(
            provider=provider,
            model="mock-model",
            prices={"perMillion": 1.0},
        )
        blocked = zero_budget.advise(
            {"symbol": "BTC"},
            idempotency_key="zero-budget",
            prompt="Explain.",
            max_cost_usd=0.01,
            at=AT,
        )
        self.assertEqual(blocked["status"], "budget_blocked")
        self.assertEqual(blocked["error"]["code"], "BudgetExceeded")
        self.assertEqual(zero_budget.calls, 0)
        self.assertEqual(requests, [])
        self.assertEqual(zero_budget.ledger.summary(as_of=AT)["calls"], 0)

        unknown_pricing = ops.AIAdvisor(
            provider=provider,
            model="mock-model",
            daily_budget_usd=0.01,
            prices=None,
        )
        blocked = unknown_pricing.advise(
            {"symbol": "BTC"},
            idempotency_key="unknown-pricing",
            prompt="Explain.",
            max_cost_usd=0.01,
            at=AT,
        )
        self.assertEqual(blocked["status"], "budget_blocked")
        self.assertEqual(blocked["error"]["code"], "BudgetUnknown")
        self.assertEqual(unknown_pricing.calls, 0)
        self.assertEqual(requests, [])
        self.assertEqual(unknown_pricing.ledger.summary(as_of=AT)["calls"], 0)

    def test_reservation_overrun_is_always_recorded_and_exposed(self):
        requests = []

        def provider(request):
            requests.append(copy.deepcopy(request))
            return {
                "advisory": {"summary": "recorded despite overrun"},
                "usage": {"inputTokens": 5, "outputTokens": 5},
            }

        ledger = ops.AIUsageLedger(
            daily_budget_usd=0.001,
            prices={"inputPerMillion": 1000.0, "outputPerMillion": 1000.0},
        )
        advisor = ops.AIAdvisor(provider=provider, ledger=ledger, model="mock-model")
        result = advisor.advise(
            {"symbol": "BTC", "side": 1},
            idempotency_key="overrun",
            prompt="Explain.",
            max_cost_usd=0.0005,
            at=AT,
        )
        self.assertEqual(result["status"], "budget_violation")
        self.assertEqual(result["advisory"], {"summary": "recorded despite overrun"})
        self.assertEqual(len(requests), 1)
        self.assertEqual(advisor.calls, 1)
        self.assertIn("reservationId", requests[0])
        self.assertEqual(requests[0]["maxCostUsd"], 0.0005)
        entry = result["usageEntry"]
        self.assertEqual(entry["reservedCostUsd"], 0.0005)
        self.assertAlmostEqual(entry["estimatedCostUsd"], 0.01)
        self.assertAlmostEqual(entry["reservationExcessUsd"], 0.0095)
        self.assertAlmostEqual(entry["overspendDelta"], 0.009)
        self.assertTrue(entry["budgetViolation"])
        self.assertEqual(entry["budgetState"], "violation")
        self.assertEqual(entry["remainingBudgetUsd"], 0.0)
        summary = result["usageSummary"]
        self.assertEqual(summary["calls"], 1)
        self.assertEqual(summary["budgetViolations"], 1)
        self.assertTrue(summary["budgetViolation"])
        self.assertAlmostEqual(summary["spentUsd"], 0.01)
        self.assertAlmostEqual(summary["overspendDelta"], 0.009)
        self.assertEqual(summary["remainingUsd"], 0.0)
        self.assertEqual(summary["availableToReserveUsd"], 0.0)
        self.assertEqual(summary["activeReservations"], 0)
        self.assertEqual(ledger.reservations[entry["reservationId"]]["status"], "settled")
        self.assertEqual(result["budgetViolation"], True)
        self.assertAlmostEqual(result["overspendDelta"], 0.009)
        self.assertAlmostEqual(result["reservationExcessUsd"], 0.0095)

        second = advisor.advise(
            {"symbol": "BTC", "side": -1},
            idempotency_key="no-hidden-call",
            prompt="Explain.",
            max_cost_usd=0.0005,
            at=AT,
        )
        self.assertEqual(second["status"], "budget_blocked")
        self.assertEqual(second["error"]["code"], "BudgetExceeded")
        self.assertEqual(len(requests), 1)
        self.assertEqual(advisor.calls, 1)
        self.assertEqual(ledger.summary(as_of=AT)["calls"], 1)

    def test_full_request_digest_cache_key_rejects_any_input_mismatch(self):
        requests = []

        def provider(request):
            requests.append(copy.deepcopy(request))
            return {"advisory": "cached", "usage": {"totalTokens": 1}}

        ledger = ops.AIUsageLedger(daily_budget_usd=1.0, prices={"perMillion": 1.0})
        advisor = ops.AIAdvisor(provider=provider, ledger=ledger, model="mock-model")
        decision = {"symbol": "BTC", "side": 1}
        request_args = {
            "idempotency_key": "full-request",
            "prompt": "Explain rule.",
            "context": {"market": "calm"},
            "code": "rule-code-v1",
            "params": {"threshold": 0.05},
        }
        first = advisor.advise(decision, max_cost_usd=0.1, at=AT, **request_args)
        self.assertEqual(first["status"], "ok")
        expected_digest = ops.ai_request_digest(
            decision,
            prompt=request_args["prompt"],
            model="mock-model",
            context=request_args["context"],
            code=request_args["code"],
            params=request_args["params"],
        )
        expected_cache_key = ops.digest_json(
            {"idempotencyKey": "full-request", "requestDigest": expected_digest}
        )
        self.assertEqual(first["requestDigest"], expected_digest)
        self.assertEqual(first["usageEntry"]["requestDigest"], expected_digest)
        self.assertEqual(first["usageEntry"]["cacheKey"], expected_cache_key)
        self.assertEqual(first["cacheKey"], expected_cache_key)

        variants = [
            {"prompt": "Explain another rule."},
            {"context": {"market": "volatile"}},
            {"model": "other-model"},
            {"code": "rule-code-v2"},
            {"params": {"threshold": 0.06}},
        ]
        for override in variants:
            with self.subTest(override=override):
                changed = dict(request_args)
                changed.update(override)
                result = advisor.advise(
                    decision,
                    max_cost_usd=0.1,
                    at=AT,
                    **changed,
                )
                self.assertEqual(result["status"], "error")
                self.assertEqual(result["error"]["code"], "idempotency_conflict")
                self.assertEqual(len(requests), 1)
                self.assertEqual(advisor.calls, 1)

        cached = advisor.advise(decision, max_cost_usd=0.1, at=AT, **request_args)
        self.assertEqual(cached["status"], "cached")
        self.assertTrue(cached["cacheHit"])
        self.assertEqual(cached["cacheKey"], expected_cache_key)
        self.assertEqual(advisor.calls, 1)


class AIUsageLedgerTests(unittest.TestCase):
    def test_missing_usage_and_server_cost_remain_null(self):
        ledger = ops.AIUsageLedger(daily_budget_usd=1.0, prices=None, server_cost_usd=None)
        entry = ledger.record(
            "missing-price",
            model="local/mock-1",
            at=AT,
            usage={"input_tokens": 1000},
        )
        self.assertEqual(entry["model"], "local/mock-1")
        self.assertEqual(
            entry["tokens"],
            {
                "inputTokens": 1000,
                "outputTokens": None,
                "totalTokens": None,
                "cachedInputTokens": None,
            },
        )
        self.assertIsNone(entry["prices"])
        self.assertIsNone(entry["estimatedCostUsd"])
        self.assertFalse(entry["costKnown"])
        summary = ledger.summary(as_of=AT)
        self.assertEqual(summary["tokens"]["inputTokens"], 1000)
        self.assertIsNone(summary["tokens"]["outputTokens"])
        self.assertIsNone(summary["tokens"]["totalTokens"])
        self.assertIsNone(summary["estimatedCostUsd"])
        self.assertIsNone(summary["spentUsd"])
        self.assertIsNone(summary["remainingUsd"])
        self.assertFalse(summary["budgetKnown"])
        self.assertIsNone(summary["serverCostUsd"])
        self.assertIsNone(summary["totalCostUsd"])
        with self.assertRaises(ops.BudgetUnknown):
            ledger.authorize(
                "after-unpriced",
                model="local/mock-1",
                estimated_cost_usd=0.01,
                at=AT,
            )

    def test_cost_estimate_only_when_required_prices_and_tokens_exist(self):
        prices = {"inputPerMillion": 2.0, "outputPerMillion": 4.0}
        full = ops.normalize_usage({"inputTokens": 1000, "outputTokens": 500})
        self.assertAlmostEqual(ops.estimate_usage_cost(full, prices), 0.004)
        partial = ops.normalize_usage({"inputTokens": 1000})
        self.assertIsNone(ops.estimate_usage_cost(partial, prices))
        total_only = ops.normalize_usage({"totalTokens": 1000})
        self.assertIsNone(ops.estimate_usage_cost(total_only, prices))
        self.assertAlmostEqual(
            ops.estimate_usage_cost(total_only, {"perMillion": 3.0}),
            0.003,
        )
        cached = ops.normalize_usage(
            {"inputTokens": 1000, "cachedInputTokens": 200, "outputTokens": 500}
        )
        self.assertAlmostEqual(
            ops.estimate_usage_cost(
                cached,
                {
                    "inputPerMillion": 2.0,
                    "cacheReadPerMillion": 0.5,
                    "outputPerMillion": 4.0,
                },
            ),
            0.0037,
        )
        mismatch = ops.normalize_usage(
            {"inputTokens": 1000, "outputTokens": 500, "totalTokens": 1800}
        )
        self.assertIsNone(ops.estimate_usage_cost(mismatch, prices))

    def test_hard_daily_budget_cap_idempotency_and_next_day(self):
        ledger = ops.AIUsageLedger(
            daily_budget_usd=0.01,
            prices={"perMillion": 1.0},
        )
        usage = {"totalTokens": 6000}
        authorization = ledger.authorize(
            "day-one",
            model="local/mock",
            estimated_cost_usd=0.006,
            at=AT,
        )
        self.assertTrue(authorization["allowed"])
        self.assertAlmostEqual(authorization["remainingUsd"], 0.004)
        entry = ledger.record("day-one", model="local/mock", at=AT, usage=usage, result={"ok": True})
        self.assertAlmostEqual(entry["estimatedCostUsd"], 0.006)
        replay = ledger.record(
            "day-one",
            model="local/mock",
            at="2026-12-16T01:00:00Z",
            usage={"totalTokens": 999999},
        )
        self.assertTrue(replay["idempotencyReplay"])
        self.assertEqual(replay["tokens"]["totalTokens"], 6000)
        self.assertEqual(len(ledger.entries), 1)
        with self.assertRaises(ops.BudgetExceeded):
            ledger.authorize(
                "over-cap",
                model="local/mock",
                estimated_cost_usd=0.005,
                at=AT,
            )
        overflow = ledger.record(
            "record-over-cap",
            model="local/mock",
            at=AT,
            usage={"totalTokens": 6001},
        )
        self.assertTrue(overflow["budgetViolation"])
        self.assertAlmostEqual(overflow["estimatedCostUsd"], 0.006001)
        self.assertAlmostEqual(overflow["overspendDelta"], 0.002001)
        self.assertEqual(overflow["remainingBudgetUsd"], 0.0)
        self.assertEqual(len(ledger.entries), 2)
        summary = ledger.summary(as_of=AT)
        self.assertAlmostEqual(summary["spentUsd"], 0.012001)
        self.assertAlmostEqual(summary["overspendDelta"], 0.002001)
        self.assertEqual(summary["remainingUsd"], 0.0)
        self.assertTrue(summary["budgetViolation"])
        self.assertEqual(summary["budgetViolations"], 1)
        self.assertEqual(summary["idempotencyHits"], 1)
        next_day = ledger.record(
            "day-two",
            model="local/mock",
            at="2026-12-17T00:00:00Z",
            usage=usage,
        )
        self.assertAlmostEqual(next_day["estimatedCostUsd"], 0.006)
        self.assertEqual(ledger.summary(as_of=AT)["calls"], 2)
        self.assertEqual(ledger.summary(as_of="2026-12-17T00:00:00Z")["calls"], 1)

    def test_cache_hits_are_recorded_without_fabricated_tokens_and_snapshot_restores(self):
        ledger = ops.AIUsageLedger(
            daily_budget_usd=0.01,
            prices={"perMillion": 1.0},
        )
        ledger.record(
            "cached-answer",
            model="local/mock",
            at=AT,
            usage={"totalTokens": 1000},
            result={"answer": 42},
            metadata={"decisionHash": "decision-a"},
        )
        hit = ledger.cache_lookup(
            "cached-answer",
            at=AT,
            expected_metadata={"decisionHash": "decision-a"},
        )
        self.assertIsNotNone(hit)
        self.assertTrue(hit["cacheHit"])
        self.assertEqual(hit["result"], {"answer": 42})
        self.assertEqual(
            hit["cacheHitEvent"]["tokens"],
            {
                "inputTokens": None,
                "outputTokens": None,
                "totalTokens": None,
                "cachedInputTokens": None,
            },
        )
        self.assertEqual(hit["cacheHitEvent"]["estimatedCostUsd"], 0.0)
        summary = ledger.summary(as_of=AT)
        self.assertEqual(summary["calls"], 1)
        self.assertEqual(summary["cacheHits"], 1)
        self.assertAlmostEqual(summary["estimatedCostUsd"], 0.001)
        with self.assertRaises(ops.IdempotencyConflict):
            ledger.cache_lookup(
                "cached-answer",
                at=AT,
                expected_metadata={"decisionHash": "different"},
            )
        self.assertEqual(ledger.summary(as_of=AT)["cacheHits"], 1)
        restored = ops.AIUsageLedger(
            daily_budget_usd=0.01,
            prices={"perMillion": 1.0},
            state=ledger.snapshot(),
        )
        restored_hit = restored.cache_lookup(
            "cached-answer",
            at=AT,
            expected_metadata={"decisionHash": "decision-a"},
        )
        self.assertEqual(restored_hit["result"], {"answer": 42})
        self.assertEqual(restored.summary(as_of=AT)["calls"], 1)

    def test_concurrent_authorizations_obey_hard_cap_under_lock(self):
        ledger = ops.AIUsageLedger(
            daily_budget_usd=0.001,
            prices={"perMillion": 1.0},
        )
        barrier = threading.Barrier(8)

        def reserve(index):
            barrier.wait(timeout=5)
            try:
                result = ledger.authorize(
                    f"reserve-{index}",
                    model="local/mock",
                    estimated_cost_usd=0.0006,
                    at=AT,
                )
                return ("allowed", result["reservationId"])
            except ops.BudgetExceeded:
                return ("blocked", None)

        with ThreadPoolExecutor(max_workers=8) as pool:
            outcomes = list(pool.map(reserve, range(8)))
        allowed = [item for item in outcomes if item[0] == "allowed"]
        blocked = [item for item in outcomes if item[0] == "blocked"]
        self.assertEqual(len(allowed), 1)
        self.assertEqual(len(blocked), 7)
        summary = ledger.summary(as_of=AT)
        self.assertEqual(summary["activeReservations"], 1)
        self.assertEqual(summary["reservedUsd"], 0.0006)
        self.assertAlmostEqual(summary["availableToReserveUsd"], 0.0004)
        released = ledger.release(allowed[0][1], at=AT, reason="test")
        self.assertEqual(released["status"], "released")
        self.assertEqual(ledger.summary(as_of=AT)["reservedUsd"], 0.0)

    def test_direct_reservation_settles_actual_overrun_without_raising(self):
        ledger = ops.AIUsageLedger(
            daily_budget_usd=0.001,
            prices={"perMillion": 1000.0},
        )
        reservation = ledger.authorize(
            "direct-overrun",
            model="local/mock",
            estimated_cost_usd=0.0005,
            at=AT,
        )
        self.assertEqual(reservation["reservedUsd"], 0.0005)
        self.assertEqual(ledger.summary(as_of=AT)["reservedUsd"], 0.0005)
        entry = ledger.record(
            "direct-overrun",
            model="local/mock",
            at=AT,
            usage={"totalTokens": 10},
            reservation_id=reservation["reservationId"],
        )
        self.assertAlmostEqual(entry["estimatedCostUsd"], 0.01)
        self.assertAlmostEqual(entry["reservationExcessUsd"], 0.0095)
        self.assertAlmostEqual(entry["overspendDelta"], 0.009)
        self.assertTrue(entry["budgetViolation"])
        self.assertEqual(entry["remainingBudgetUsd"], 0.0)
        summary = ledger.summary(as_of=AT)
        self.assertAlmostEqual(summary["spentUsd"], 0.01)
        self.assertAlmostEqual(summary["overspendDelta"], 0.009)
        self.assertEqual(summary["remainingUsd"], 0.0)
        self.assertTrue(summary["budgetViolation"])
        self.assertEqual(summary["activeReservations"], 0)
        self.assertEqual(
            ledger.reservations[reservation["reservationId"]]["status"],
            "settled",
        )

    def test_snapshot_restores_config_reservations_and_full_cache_identity(self):
        request_digest = ops.ai_request_digest(
            {"symbol": "BTC"},
            prompt="Explain.",
            model="local/mock",
            context={"version": 1},
            code="code-a",
            params={"threshold": 1},
        )
        ledger = ops.AIUsageLedger(
            daily_budget_usd=0.25,
            prices={"inputPerMillion": 2.0, "outputPerMillion": 4.0},
            server_cost_usd=12.5,
            server_allocation_usd=1.25,
        )
        ledger.record(
            "cached-request",
            model="local/mock",
            at=AT,
            usage={"inputTokens": 100, "outputTokens": 50},
            request_digest=request_digest,
            result={"answer": 42},
        )
        reservation = ledger.authorize(
            "pending-request",
            model="local/mock",
            estimated_cost_usd=0.05,
            at=AT,
            request_digest=ops.ai_request_digest(
                {"symbol": "BTC"},
                prompt="Pending.",
                model="local/mock",
            ),
        )
        snapshot = ledger.snapshot()
        restored = ops.AIUsageLedger(state=snapshot)
        self.assertEqual(restored.daily_budget_usd, 0.25)
        self.assertEqual(
            restored.default_prices,
            {
                "inputPerMillion": 2.0,
                "outputPerMillion": 4.0,
                "currency": "USD",
            },
        )
        self.assertEqual(restored.server_cost_usd, 12.5)
        self.assertEqual(restored.server_allocation_usd, 1.25)
        self.assertEqual(restored.reservations[reservation["reservationId"]]["status"], "active")
        summary = restored.summary(as_of=AT)
        self.assertEqual(summary["serverCostUsd"], 12.5)
        self.assertEqual(summary["serverAllocationUsd"], 1.25)
        self.assertEqual(summary["activeReservations"], 1)
        hit = restored.cache_lookup(
            "cached-request",
            at=AT,
            request_digest=request_digest,
        )
        self.assertEqual(hit["result"], {"answer": 42})
        with self.assertRaises(ops.IdempotencyConflict):
            restored.cache_lookup(
                "cached-request",
                at=AT,
                request_digest="0" * 64,
            )

    def test_three_tier_economics_keeps_unknown_server_allocation_null(self):
        summary = {
            "estimatedCostUsd": 0.5,
            "serverCostUsd": 50.0,
            "serverAllocationUsd": 1.25,
        }
        computed = ops.project_economics(
            10.0,
            capital_usdt=200.0,
            elapsed_days=90,
            capital_opportunity_annual=0.05,
            usage_summary=summary,
        )
        opportunity = 200.0 * 0.05 * 90 / 365.0
        self.assertAlmostEqual(computed["capitalOpportunityCostUsdt"], opportunity)
        self.assertAlmostEqual(computed["afterCapitalCostUsdt"], 10.0 - opportunity)
        self.assertAlmostEqual(computed["aiEstimatedCostUsd"], 0.5)
        self.assertAlmostEqual(computed["serverAllocationUsd"], 1.25)
        self.assertAlmostEqual(
            computed["afterOperatingCostsUsdt"],
            10.0 - opportunity - 0.5 - 1.25,
        )
        self.assertEqual(computed["unknowns"], [])

        unknown = ops.project_economics(
            10.0,
            capital_usdt=200.0,
            elapsed_days=90,
            capital_opportunity_annual=0.05,
            usage_summary={
                "estimatedCostUsd": 0.5,
                "serverCostUsd": 50.0,
                "serverAllocationUsd": None,
            },
        )
        self.assertEqual(unknown["serverCostUsd"], 50.0)
        self.assertIsNone(unknown["serverAllocationUsd"])
        self.assertIsNone(unknown["afterOperatingCostsUsdt"])
        self.assertIsNone(unknown["projectEconomicReturnUsdt"])
        self.assertIn("serverAllocationUsd", unknown["unknowns"])

    def test_server_cost_is_null_until_explicitly_configured(self):
        prices = {"perMillion": 1.0}
        unknown = ops.AIUsageLedger(daily_budget_usd=1.0, prices=prices)
        unknown.record("cost-unknown", model="local/mock", at=AT, usage={"totalTokens": 2000})
        unknown_summary = unknown.summary(as_of=AT)
        self.assertAlmostEqual(unknown_summary["estimatedCostUsd"], 0.002)
        self.assertIsNone(unknown_summary["serverCostUsd"])
        self.assertIsNone(unknown_summary["totalCostUsd"])
        configured = ops.AIUsageLedger(
            daily_budget_usd=1.0,
            prices=prices,
            server_cost_usd=12.5,
        )
        configured.record("cost-known", model="local/mock", at=AT, usage={"totalTokens": 2000})
        configured_summary = configured.summary(as_of=AT)
        self.assertEqual(configured_summary["serverCostUsd"], 12.5)
        self.assertTrue(configured_summary["serverCostKnown"])
        self.assertAlmostEqual(configured_summary["totalCostUsd"], 12.502)


class SchedulerTests(unittest.TestCase):
    def test_utc_slots_and_deterministic_ids_cover_all_cadences(self):
        as_of = "2026-12-16T13:37:45Z"
        expected = {
            "realtime": "2026-12-16T13:37:00Z",
            "15m": "2026-12-16T13:30:00Z",
            "1H": "2026-12-16T13:00:00Z",
            "4H": "2026-12-16T12:00:00Z",
            "daily": "2026-12-16T00:00:00Z",
            "weekly": "2026-12-14T00:00:00Z",
            "monthly": "2026-12-01T00:00:00Z",
        }
        for cadence, expected_slot in expected.items():
            self.assertEqual(
                ops.iso_utc(ops.latest_schedule_slot(as_of, cadence)),
                expected_slot,
            )

        trigger = "2027-02-01T00:15:00Z"
        first = ops.Scheduler().run(trigger)
        second = ops.Scheduler().run(trigger)
        self.assertEqual(first["dueTaskIds"], second["dueTaskIds"])
        self.assertEqual(len(first["dueTaskIds"]), 7)
        self.assertEqual(
            first["dueTaskIds"],
            [
                "v12-r3-realtime-20270201T001500Z-watch-realtime-market-position-anomaly",
                "v12-r3-1h-20270201T000000Z-entry-risk-review",
                "v12-r3-15m-20270201T001500Z-closure-conditions-liquidity",
                "v12-r3-4h-20270201T000000Z-core-signal",
                "v12-r3-daily-20270201T000000Z-return-attribution-strategy-health",
                "v12-r3-weekly-20270201T000000Z-candidate-competition-rolling-validation",
                "v12-r3-monthly-20270201T000000Z-profitability-review-invalidation-audit",
            ],
        )
        self.assertTrue(all(task["status"] == "planned" for task in first["tasks"]))
        self.assertEqual(first["completedTaskIds"], [])
        self.assertEqual(len(first["plannedTaskIds"]), 7)
        self.assertEqual(first["deferredTaskIds"], [])
        self.assertFalse(first["daemonRunning"])
        self.assertEqual(first["status"], "planned")

    def test_state_persistence_and_same_slot_deduplication(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "nested" / "scheduler-state.json"
            handlers = completed_handlers()
            first = ops.run_scheduler_once(
                AT,
                state_path=state_path,
                handlers=handlers,
                dry_run=False,
            )
            self.assertTrue(state_path.exists())
            self.assertTrue(first["statePersisted"])
            self.assertEqual(first["jobsAttempted"], 5)
            self.assertEqual(first["computeUsed"], 7.0)
            self.assertEqual(first["status"], "completed")
            self.assertEqual(len(first["completedTaskIds"]), 5)
            self.assertFalse(any("-weekly-" in task for task in first["dueTaskIds"]))
            self.assertFalse(any("-monthly-" in task for task in first["dueTaskIds"]))
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["schemaVersion"], ops.SCHEDULER_STATE_SCHEMA_VERSION)
            self.assertFalse(saved["daemonRunning"])
            self.assertEqual(saved["runCount"], 1)
            self.assertEqual(len(saved["completedTaskIds"]), 5)
            self.assertEqual(saved["deferredTasks"], {})
            self.assertEqual(saved["stopAt"], ops.STOP_AT)

            second = ops.run_scheduler_once(
                AT,
                state_path=state_path,
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(second["status"], "completed")
            self.assertEqual(second["jobsAttempted"], 0)
            self.assertEqual(len(second["deduplicatedTaskIds"]), 5)
            self.assertEqual(second["computeUsed"], 0.0)
            self.assertTrue(all(task["status"] == "deduplicated" for task in second["tasks"]))
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["runCount"], 2)
            self.assertEqual(len(saved["completedTaskIds"]), 5)

            third = ops.run_scheduler_once(
                "2026-12-16T00:25:00Z",
                state_path=state_path,
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(len(third["completedTaskIds"]), 2)
            self.assertTrue(any("15m-20261216T001500Z" in task for task in third["completedTaskIds"]))
            self.assertTrue(any("-realtime-" in task for task in third["completedTaskIds"]))
            self.assertEqual(len(third["deduplicatedTaskIds"]), 3)
            self.assertEqual(third["computeUsed"], 2.0)

    def test_dry_run_local_plan_is_planned_and_never_consumes_dedupe(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "planned-state.json"
            first = ops.run_scheduler_once(AT, state_path=state_path, dry_run=True)
            self.assertEqual(first["status"], "planned")
            self.assertEqual(first["executionMode"], "local-plan")
            self.assertTrue(first["dryRun"])
            self.assertEqual(first["completedTaskIds"], [])
            self.assertEqual(first["deduplicatedTaskIds"], [])
            self.assertEqual(len(first["plannedTaskIds"]), 5)
            self.assertEqual(first["deferredTaskIds"], [])
            self.assertTrue(all(task["status"] == "planned" for task in first["tasks"]))
            self.assertTrue(
                all(task["result"]["evidence"]["externalWork"] is False for task in first["tasks"])
            )
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["completedTaskIds"], [])
            self.assertEqual(saved["deferredTasks"], {})
            self.assertEqual(len(saved["lastRun"]["plannedTaskIds"]), 5)

            second = ops.run_scheduler_once(AT, state_path=state_path, dry_run=True)
            self.assertEqual(second["status"], "planned")
            self.assertEqual(second["completedTaskIds"], [])
            self.assertEqual(second["deduplicatedTaskIds"], [])
            self.assertEqual(len(second["plannedTaskIds"]), 5)
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["completedTaskIds"], [])
            self.assertEqual(saved["runCount"], 2)

    def test_external_handler_missing_or_invalid_status_fails(self):
        missing = ops.Scheduler(dry_run=False).run(AT)
        self.assertEqual(missing["status"], "failed")
        self.assertEqual(missing["completedTaskIds"], [])
        self.assertEqual(missing["plannedTaskIds"], [])
        self.assertEqual(len(missing["failedTaskIds"]), 5)
        self.assertTrue(
            all(task["result"]["error"]["code"] == "handler_missing" for task in missing["tasks"])
        )
        self.assertEqual(len(missing["pendingDeferredTaskIds"]), 5)

        cases = [
            ({}, "handler_status_missing"),
            ({"status": "ok"}, "handler_status_invalid"),
            ({"status": "watch"}, "handler_status_invalid"),
            ("not-an-object", "handler_result_invalid"),
        ]
        for output, error_code in cases:
            with self.subTest(output=output):
                handlers = {
                    cadence: (lambda task, value=output: value)
                    for cadence in ops.CADENCES
                }
                result = ops.Scheduler(handlers=handlers, dry_run=False).run(AT)
                self.assertEqual(result["status"], "failed")
                self.assertEqual(result["completedTaskIds"], [])
                self.assertEqual(len(result["failedTaskIds"]), 5)
                self.assertTrue(
                    all(
                        task["result"]["error"]["code"] == error_code
                        for task in result["tasks"]
                    )
                )

    def test_missing_data_pauses_only_related_job_and_recovery_resumes(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "state.json"
            handlers = completed_handlers()
            paused = ops.run_scheduler_once(
                AT,
                state_path=state_path,
                missing_data="market-15m",
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(paused["status"], "partial")
            self.assertEqual(paused["jobsAttempted"], 4)
            self.assertEqual(paused["computeUsed"], 6.0)
            self.assertEqual(len(paused["completedTaskIds"]), 4)
            self.assertEqual(len(paused["pausedTaskIds"]), 1)
            paused_task = next(task for task in paused["tasks"] if task["status"] == "paused")
            self.assertEqual(paused_task["cadence"], "15m")
            self.assertEqual(paused_task["missingData"], ["market-15m"])
            self.assertEqual(paused_task["computeUnits"], 0.0)
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertIn("15m:closure-conditions-liquidity", saved["pausedJobs"])
            self.assertEqual(len(saved["completedTaskIds"]), 4)

            recovered = ops.run_scheduler_once(
                "2026-12-16T00:10:30Z",
                state_path=state_path,
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(recovered["status"], "completed")
            self.assertEqual(len(recovered["recoveredTaskIds"]), 1)
            self.assertEqual(len(recovered["completedTaskIds"]), 1)
            self.assertEqual(len(recovered["deduplicatedTaskIds"]), 4)
            resumed_task = next(task for task in recovered["tasks"] if task["status"] == "completed")
            self.assertTrue(resumed_task["recoveredFromPause"])
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["pausedJobs"], {})
            self.assertEqual(len(saved["recoveryEvents"]), 1)
            self.assertEqual(len(saved["completedTaskIds"]), 5)

    def test_paused_weekly_failure_on_resume_stays_recoverable(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "state.json"
            monday = "2027-01-04T00:00:00Z"
            handlers = completed_handlers()
            first = ops.run_scheduler_once(
                monday,
                state_path=state_path,
                missing_data="replay-evidence",
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(first["status"], "partial")
            self.assertEqual(len(first["pausedTaskIds"]), 1)
            self.assertIn("weekly", first["pausedTaskIds"][0])
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertIn("weekly:candidate-competition-rolling-validation", saved["pausedJobs"])
            self.assertEqual(saved["recoveryEvents"], [])

            tuesday = "2027-01-05T00:00:00Z"
            failing_handlers = dict(handlers)
            failing_handlers["weekly"] = lambda task: {
                "status": "failed",
                "error": {"code": "weekly_resume_failed"},
            }
            failed = ops.run_scheduler_once(
                tuesday,
                state_path=state_path,
                handlers=failing_handlers,
                dry_run=False,
            )
            self.assertEqual(failed["recoveredTaskIds"], [])
            self.assertEqual(len(failed["failedTaskIds"]), 1)
            self.assertIn("weekly", failed["failedTaskIds"][0])
            failed_task = next(task for task in failed["tasks"] if task["status"] == "failed")
            self.assertTrue(failed_task["pauseResumeAttempted"])
            self.assertFalse(failed_task["recoveredFromPause"])
            self.assertFalse(failed_task["recoveryCommitted"])
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertIn("weekly:candidate-competition-rolling-validation", saved["pausedJobs"])
            self.assertEqual(saved["recoveryEvents"], [])
            self.assertEqual(
                saved["pausedJobs"]["weekly:candidate-competition-rolling-validation"]["lastError"]["code"],
                "weekly_resume_failed",
            )

            resumed = ops.run_scheduler_once(
                tuesday,
                state_path=state_path,
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(len(resumed["recoveredTaskIds"]), 1)
            self.assertIn("weekly", resumed["recoveredTaskIds"][0])
            resumed_task = next(task for task in resumed["tasks"] if task["status"] == "completed")
            self.assertTrue(resumed_task["recoveredFromPause"])
            self.assertTrue(resumed_task["recoveryCommitted"])
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["pausedJobs"], {})
            self.assertEqual(len(saved["recoveryEvents"]), 1)

    def test_max_jobs_and_compute_budget_defer_then_retry(self):
        handlers = completed_handlers()
        scheduler = ops.Scheduler(handlers=handlers, dry_run=False)
        limited = scheduler.run(AT, max_jobs=2, compute_budget=10)
        self.assertEqual(limited["jobsAttempted"], 2)
        self.assertEqual(limited["status"], "partial")
        self.assertEqual(len(limited["completedTaskIds"]), 2)
        self.assertEqual(len(limited["deferredTaskIds"]), 3)
        self.assertEqual(len(limited["pendingDeferredTaskIds"]), 3)
        self.assertEqual(len(scheduler.state["deferredTasks"]), 3)
        self.assertTrue(
            all(task["reason"] == "max_jobs" for task in limited["tasks"] if task["status"] == "deferred")
        )
        retried = scheduler.run(AT, max_jobs=7, compute_budget=15)
        self.assertEqual(len(retried["completedTaskIds"]), 3)
        self.assertEqual(len(retried["deduplicatedTaskIds"]), 2)
        self.assertEqual(retried["deferredTaskIds"], [])
        self.assertEqual(retried["pendingDeferredTaskIds"], [])
        self.assertEqual(retried["status"], "completed")

        budgeted = ops.Scheduler(handlers=handlers, dry_run=False).run(
            AT,
            max_jobs=7,
            compute_budget=3,
        )
        self.assertEqual(budgeted["status"], "partial")
        self.assertEqual(budgeted["computeUsed"], 3.0)
        self.assertEqual(len(budgeted["deferredTaskIds"]), 2)
        self.assertTrue(
            all(
                task["reason"] == "compute_budget"
                for task in budgeted["tasks"]
                if task["status"] == "deferred"
            )
        )

    def test_default_limits_include_realtime_and_special_cadences(self):
        self.assertEqual(ops.DEFAULT_MAX_JOBS, 7)
        self.assertEqual(ops.DEFAULT_COMPUTE_BUDGET, 15.0)
        scheduler = ops.Scheduler(
            handlers=completed_handlers(),
            dry_run=False,
        )
        result = scheduler.run("2027-02-01T00:00:00Z")
        self.assertEqual(result["status"], "completed")
        self.assertEqual(len(result["completedTaskIds"]), 7)
        self.assertEqual(result["deferredTaskIds"], [])
        markers = (
            "-realtime-",
            "-15m-",
            "-1h-",
            "-4h-",
            "-daily-",
            "-weekly-",
            "-monthly-",
        )
        for marker in markers:
            self.assertTrue(any(marker in task for task in result["completedTaskIds"]))
        self.assertEqual(len(set(result["completedTaskIds"])), 7)

    def test_deferred_slots_persist_and_catch_up_across_days(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "catchup-state.json"
            handlers = completed_handlers()
            first = ops.run_scheduler_once(
                "2027-02-01T00:00:00Z",
                state_path=state_path,
                max_jobs=2,
                compute_budget=2,
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(first["status"], "partial")
            self.assertEqual(len(first["completedTaskIds"]), 2)
            self.assertEqual(len(first["deferredTaskIds"]), 5)
            self.assertEqual(len(first["pendingDeferredTaskIds"]), 5)
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(len(saved["deferredTasks"]), 5)
            self.assertTrue(any("-weekly-" in task for task in saved["deferredTasks"]))
            self.assertTrue(any("-monthly-" in task for task in saved["deferredTasks"]))

            second = ops.run_scheduler_once(
                "2027-02-02T00:15:00Z",
                state_path=state_path,
                max_jobs=20,
                compute_budget=100,
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(second["status"], "completed")
            self.assertEqual(second["pendingDeferredTaskIds"], [])
            self.assertTrue(any("-weekly-20270201T000000Z-" in task for task in second["completedTaskIds"]))
            self.assertTrue(any("-monthly-20270201T000000Z-" in task for task in second["completedTaskIds"]))
            self.assertTrue(any("-4h-20270201T000000Z-" in task for task in second["completedTaskIds"]))
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["deferredTasks"], {})

    def test_missing_data_never_drops_pending_deferred_slots(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "deferred-pause-state.json"
            handlers = completed_handlers()
            ops.run_scheduler_once(
                "2026-12-16T00:00:00Z",
                state_path=state_path,
                max_jobs=7,
                compute_budget=0,
                handlers=handlers,
                dry_run=False,
            )
            ops.run_scheduler_once(
                "2026-12-16T00:01:00Z",
                state_path=state_path,
                max_jobs=7,
                compute_budget=0,
                handlers=handlers,
                dry_run=False,
            )
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            realtime_pending = [
                task for task in saved["deferredTasks"] if "-realtime-" in task
            ]
            self.assertEqual(len(realtime_pending), 2)

            paused = ops.run_scheduler_once(
                "2026-12-16T00:02:00Z",
                state_path=state_path,
                max_jobs=20,
                compute_budget=100,
                missing_data="market-realtime",
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(paused["status"], "partial")
            self.assertEqual(len(paused["pausedTaskIds"]), 3)
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            retained_realtime = [
                task
                for task_id, task in saved["deferredTasks"].items()
                if "-realtime-" in task_id
            ]
            self.assertEqual(len(retained_realtime), 2)
            self.assertTrue(
                all(task["lastStatus"] == "paused" for task in retained_realtime)
            )
            self.assertIn(
                "realtime:watch-realtime-market-position-anomaly",
                saved["pausedJobs"],
            )

            recovered = ops.run_scheduler_once(
                "2026-12-16T00:02:30Z",
                state_path=state_path,
                max_jobs=20,
                compute_budget=100,
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(recovered["status"], "completed")
            self.assertEqual(recovered["pendingDeferredTaskIds"], [])
            recovered_realtime = [
                task for task in recovered["completedTaskIds"] if "-realtime-" in task
            ]
            self.assertEqual(len(recovered_realtime), 3)
            self.assertTrue(any("20261216T000000Z" in task for task in recovered_realtime))
            self.assertTrue(any("20261216T000100Z" in task for task in recovered_realtime))
            self.assertTrue(any("20261216T000200Z" in task for task in recovered_realtime))

    def test_handler_failure_is_recorded_and_retried(self):
        attempts = 0

        def flaky(task):
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                raise RuntimeError("temporary data read failure")
            return {"status": "completed", "evidence": {"retry": True}}

        scheduler = ops.Scheduler(handlers={"1H": flaky})
        first = scheduler.run(AT)
        self.assertEqual(len(first["failedTaskIds"]), 1)
        self.assertIn("1h-", first["failedTaskIds"][0])
        self.assertEqual(len(scheduler.state["failedTaskIds"]), 1)
        self.assertIn(first["failedTaskIds"][0], scheduler.state["deferredTasks"])
        self.assertIn(first["failedTaskIds"][0], first["pendingDeferredTaskIds"])
        self.assertEqual(first["status"], "partial")
        second = scheduler.run(AT)
        self.assertEqual(len(second["failedTaskIds"]), 0)
        self.assertEqual(len(second["completedTaskIds"]), 1)
        self.assertIn("1h-", second["completedTaskIds"][0])
        completed_one = next(task for task in second["tasks"] if task["status"] == "completed")
        self.assertTrue(completed_one["fromDeferredQueue"])
        self.assertEqual(scheduler.state["failedTaskIds"], [])
        self.assertEqual(scheduler.state["deferredTasks"], {})
        self.assertEqual(second["pendingDeferredTaskIds"], [])
        self.assertEqual(attempts, 2)

    def test_stop_date_halts_all_jobs(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "state.json"
            handlers = completed_handlers()
            before = ops.run_scheduler_once(
                "2027-06-12T23:45:00Z",
                state_path=state_path,
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(before["status"], "completed")
            stopped = ops.run_scheduler_once(
                "2027-06-13T00:00:00Z",
                state_path=state_path,
                handlers=handlers,
                dry_run=False,
            )
            self.assertEqual(stopped["status"], "stopped")
            self.assertEqual(stopped["tasks"], [])
            self.assertEqual(stopped["stopDate"], "2027-06-13")
            self.assertEqual(stopped["stopAt"], "2027-06-13T00:00:00Z")
            self.assertTrue(stopped["statePersisted"])
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["lastRun"]["status"], "stopped")
            self.assertEqual(saved["runCount"], 2)
            self.assertEqual(saved["completedTaskIds"], before["completedTaskIds"])

    def test_cli_once_writes_only_relative_state_in_current_directory(self):
        module_path = Path(__file__).resolve().parent / "round3_ops12.py"
        repo_state = Path(__file__).resolve().parents[1] / "output/v12-local/round3/scheduler-state.json"
        repo_before = repo_state.read_bytes() if repo_state.exists() else None
        with tempfile.TemporaryDirectory() as directory:
            environment = dict(os.environ)
            environment["PYTHONUTF8"] = "1"
            completed = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(module_path),
                    "--once",
                    "--as-of",
                    AT,
                    "--max-jobs",
                    "2",
                    "--compute-budget",
                    "2",
                    "--missing-data",
                    "funding",
                ],
                cwd=directory,
                env=environment,
                capture_output=True,
                text=True,
                encoding="utf-8",
                timeout=30,
                check=False,
            )
            self.assertEqual(completed.returncode, 0, completed.stderr)
            result = json.loads(completed.stdout)
            self.assertFalse(result["daemonRunning"])
            self.assertFalse(result["serverTouched"])
            self.assertEqual(result["statePath"], ops.DEFAULT_STATE_PATH.as_posix())
            self.assertTrue(result["statePersisted"])
            self.assertEqual(ops.STOP_AT, result["stopAt"])
            self.assertEqual(result["computeUsed"], 2.0)
            self.assertTrue(result["dryRun"])
            self.assertEqual(result["executionMode"], "local-plan")
            self.assertEqual(result["completedTaskIds"], [])
            self.assertEqual(len(result["plannedTaskIds"]), 2)
            self.assertEqual(len(result["pausedTaskIds"]), 1)
            self.assertEqual(len(result["deferredTaskIds"]), 2)
            self.assertEqual(len(result["pendingDeferredTaskIds"]), 2)
            state_path = Path(directory) / ops.DEFAULT_STATE_PATH
            self.assertTrue(state_path.exists())
            state = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertFalse(state["daemonRunning"])
            self.assertEqual(state["runCount"], 1)
            self.assertEqual(state["lastRun"]["status"], "partial")
            self.assertEqual(state["completedTaskIds"], [])
            self.assertEqual(len(state["deferredTasks"]), 2)
            self.assertEqual(len(state["pausedJobs"]), 1)

            rejected = subprocess.run(
                [sys.executable, "-B", str(module_path)],
                cwd=directory,
                env=environment,
                capture_output=True,
                text=True,
                encoding="utf-8",
                timeout=30,
                check=False,
            )
            self.assertNotEqual(rejected.returncode, 0)
            self.assertIn("--once", rejected.stderr)
        repo_after = repo_state.read_bytes() if repo_state.exists() else None
        self.assertEqual(repo_before, repo_after)

    def test_report_fragment_contract_and_publish(self):
        report = ops.build_ops_report(as_of=AT)
        self.assertEqual(report["schemaVersion"], ops.OPS_REPORT_SCHEMA_VERSION)
        self.assertEqual(report["items"], ["Q31", "Q32", "Q33", "Q34"])
        self.assertEqual(report["proposalPipeline"]["stages"], list(ops.PIPELINE_STAGES))
        self.assertEqual(report["proposalPipeline"]["promotionTarget"], "demo_candidate_only")
        self.assertFalse(report["proposalPipeline"]["realTradePromotion"])
        self.assertEqual(
            report["proposalPipeline"]["implementationStatus"],
            "scaffold_contract_only",
        )
        self.assertFalse(report["proposalPipeline"]["bundledRunners"]["isolatedBacktest"])
        self.assertFalse(report["proposalPipeline"]["bundledRunners"]["demoExecution"])
        self.assertEqual(report["aiSeparation"]["defaultCalls"], 0)
        self.assertEqual(report["aiSeparation"]["payBudgetUsd"], 0.0)
        self.assertIsNone(report["aiSeparation"]["policy"]["serverCostUsd"])
        self.assertEqual(report["usageLedger"]["defaultDailyBudgetUsd"], 0.0)
        self.assertIsNone(report["usageLedger"]["serverCostDefaultUsd"])
        self.assertTrue(report["usageLedger"]["reservationModel"])
        self.assertTrue(report["usageLedger"]["alwaysRecordsActualCallOnProviderReturn"])
        self.assertTrue(report["usageLedger"]["unknownPricingBlocksCall"])
        self.assertEqual(
            report["usageLedger"]["cacheKeyFields"],
            ["idempotencyKey", "requestDigest"],
        )
        self.assertEqual(
            report["economics"]["tiers"],
            ["tradingNetUsdt", "afterCapitalCostUsdt", "afterOperatingCostsUsdt"],
        )
        self.assertIsNone(report["economics"]["emptyExample"]["serverAllocationUsd"])
        self.assertTrue(
            all(value is None for value in report["usageLedger"]["emptySummary"]["tokens"].values())
        )
        self.assertEqual(report["scheduler"]["cadences"], list(ops.CADENCES))
        self.assertIn("realtime", report["scheduler"]["cadences"])
        self.assertEqual(report["scheduler"]["defaultMaxJobs"], 7)
        self.assertEqual(report["scheduler"]["defaultComputeBudget"], 15.0)
        self.assertTrue(report["scheduler"]["deferredSlotsPersisted"])
        self.assertTrue(report["scheduler"]["deferredCatchUpAcrossDays"])
        self.assertTrue(report["scheduler"]["defaultDryRun"])
        self.assertEqual(report["scheduler"]["localPlanStatus"], "planned")
        self.assertFalse(report["scheduler"]["localPlanConsumesDedupe"])
        self.assertEqual(report["itemSummary"]["Q31"]["status"], "scaffold_contract_only")
        self.assertEqual(report["scheduler"]["stopAt"], ops.STOP_AT)
        self.assertEqual(report["scheduler"]["statePath"], ops.DEFAULT_STATE_PATH.as_posix())
        self.assertEqual(report["scheduler"]["exampleStatePath"], ops.EXAMPLE_STATE_PATH.as_posix())
        self.assertTrue(all("trigger" in job for job in report["scheduler"]["jobs"]))
        self.assertFalse(report["scheduler"]["daemonRunning"])
        self.assertFalse(report["daemonRunning"])
        self.assertFalse(report["permissions"]["orders"])
        self.assertEqual(
            inspect.signature(ops.run_scheduler_once).parameters["state_path"].default,
            ops.DEFAULT_STATE_PATH,
        )

        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / "ops.json"
            published = ops.publish_ops_report(target, report=report)
            self.assertEqual(published, report)
            self.assertEqual(json.loads(target.read_text(encoding="utf-8")), report)


if __name__ == "__main__":
    unittest.main()
