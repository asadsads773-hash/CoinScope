"""Tests for the deterministic item-31 research executors and context adapter."""

from __future__ import annotations

import unittest

from ai_research_context import ContextRequestError, build_research_context
from ai_research_jobs import (
    ITEM_TASKS,
    ResearchJobRequestError,
    execute_research_stage,
)


def proposal(factor_inputs=None, expected_effect="成本后存在温和正期望。"):
    return {
        "schemaVersion": "v12.round3.proposal.v1",
        "proposalId": "prop-31-test",
        "createdAt": "2026-12-18T07:00:00Z",
        "source": {"type": "ai", "model": "local-test", "provider": "local"},
        "title": "融资费率差回归",
        "hypothesis": "当融资费率差扩大且波动收敛时，价差可能回归。",
        "mechanism": "资金费率和波动状态反映持仓拥挤度。",
        "symbols": ["BTC"],
        "timeframe": "4H",
        "direction": "both",
        "factor": {
            "name": "funding_spread",
            "inputs": factor_inputs or ["funding_rate"],
            "formula": "zscore(funding_rate, 12)",
            "lookbackBars": 48,
        },
        "rules": {
            "entry": {"all": [{"factor": "funding_spread", "op": "gt", "value": 1.0}]},
            "exit": {"factor": "funding_spread", "op": "lt", "value": 0.2},
            "risk": {
                "stopAtr": 2.0,
                "targetAtr": 3.0,
                "maxHoldBars": 24,
                "maxRiskUsdt": 0.5,
                "cooldownBars": 2,
            },
            "parameters": {"window": 12},
        },
        "invalidation": ["样本外结果未达到准入条件时淘汰。"],
        "expectedEffect": expected_effect,
    }


def parameters(item=23, parent=None):
    normalized = proposal(["funding_rate", "volatility"] if item == 25 else None)
    return {
        "schemaVersion": "v12.ai-research.job-request.v1",
        "taskId": f"task-{item}",
        "runId": "run-31",
        "idempotencyKey": f"v12-ai-test-{item}",
        "taskType": item,
        "taskName": ITEM_TASKS[item],
        "inputDigest": "a" * 64,
        "parentJobId": None if parent is None else parent["externalJobId"],
        "researchOnly": True,
        "stageConstraints": {"mode": ITEM_TASKS[item]},
        "proposal": normalized,
        "normalizedProposal": normalized,
        "proposalHash": "b" * 64,
        "verifiedParent": parent,
    }


def parent_for(item):
    required = {24: 23, 25: 24, 26: 25, 27: 26}.get(item, 23)
    return parent(required)


def parent(item=23, status="SUCCEEDED", conclusion="CANDIDATE", digest="c" * 64):
    return {
        "item": item,
        "taskId": f"task-{item}",
        "externalJobId": f"job-{item}",
        "status": status,
        "conclusion": conclusion,
        "outputDigest": digest,
    }


class AiResearchJobsTests(unittest.TestCase):
    def test_each_registered_stage_returns_bounded_read_only_evidence(self):
        for item in sorted(ITEM_TASKS):
            with self.subTest(item=item):
                payload = parameters(item, None if item == 23 else parent_for(item))
                result = execute_research_stage(item, payload)
                self.assertIn(result["conclusion"], {"CANDIDATE", "ELIMINATED", "NOT_APPLICABLE"})
                self.assertEqual(result["admitted"], result["conclusion"] == "CANDIDATE")
                self.assertEqual(64, len(result["outputDigest"]))
                self.assertEqual("v12.ai-research.stage-evidence.v1", result["evidence"]["schemaVersion"])
                self.assertEqual(payload["proposal"], result["evidence"]["normalizedProposal"])
                self.assertEqual("b" * 64, result["evidence"]["proposalHash"])
                self.assertFalse(any(result["evidence"]["permissions"].values()))
                self.assertLessEqual(result["resources"]["estimatedCostUsd"], 0.5)

    def test_fusion_can_be_not_applicable_with_one_factor(self):
        payload = parameters(25, parent_for(25))
        payload["normalizedProposal"]["factor"]["inputs"] = ["funding_rate"]
        payload["proposal"] = payload["normalizedProposal"]
        result = execute_research_stage(25, payload)
        self.assertEqual("NOT_APPLICABLE", result["conclusion"])
        self.assertFalse(result["admitted"])

    def test_missing_or_unverified_parent_is_blocked(self):
        with self.assertRaises(ResearchJobRequestError) as missing:
            execute_research_stage(27, parameters(27, None))
        self.assertEqual("UPSTREAM_MISSING", missing.exception.code)

        with self.assertRaises(ResearchJobRequestError) as wrong:
            execute_research_stage(27, parameters(27, parent(26, "FAILED", "FAILED", "c" * 64)))
        self.assertEqual("UPSTREAM_MISSING", wrong.exception.code)

    def test_forbidden_permissions_and_wrong_stage_bounds_are_rejected(self):
        payload = parameters(23)
        payload["executeTrade"] = True
        with self.assertRaises(ResearchJobRequestError) as forbidden:
            execute_research_stage(23, payload)
        self.assertEqual("PERMISSION_INVALID", forbidden.exception.code)

        payload = parameters(23)
        payload["stageConstraints"]["mode"] = "live-trading"
        with self.assertRaises(ResearchJobRequestError) as bound:
            execute_research_stage(23, payload)
        self.assertEqual("PARAMETER_INVALID", bound.exception.code)

    def test_context_is_bounded_and_requires_evidence_ids(self):
        findings = [
            {"taskType": 23, "conclusion": "CANDIDATE", "outputDigest": "c" * 64,
             "taskId": "task-23", "externalJobId": "job-23"},
            {"taskType": 24, "conclusion": "CANDIDATE", "outputDigest": "d" * 64,
             "taskId": "task-24", "externalJobId": "job-24"},
        ]
        context = build_research_context(findings, 1)
        self.assertEqual("v12.ai-research.context.v1", context["schemaVersion"])
        self.assertEqual(1, len(context["items"]))
        self.assertEqual(23, context["items"][0]["taskType"])
        self.assertEqual("c" * 64, context["items"][0]["inputDigest"])
        with self.assertRaises(ContextRequestError):
            build_research_context([{"taskType": 23, "conclusion": "CANDIDATE", "outputDigest": "c" * 64}], 8)


if __name__ == "__main__":
    unittest.main()
