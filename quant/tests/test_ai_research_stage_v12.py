"""V12 item 31 durable stage contract, worker, and context tests."""

from __future__ import annotations

from datetime import datetime, timezone
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
QUANT = ROOT / "quant"
RUNTIME = ROOT / "integrations" / "vnpy-cta" / "runtime"
for candidate in (RUNTIME, QUANT):
    if str(candidate) not in sys.path:
        sys.path.insert(0, str(candidate))

from fastapi.testclient import TestClient

from research_v12 import AI_RESEARCH_STAGE_TYPE, AI_RESEARCH_STAGE_VERSIONS
from research_v12.api import app
from research_v12.config import ApiSettings
from research_v12.jobs import ResearchJobService
from research_v12.repository import SubmitResult
from research_v12.schemas import SubmitJobRequest
from research_v12.worker import compute_ai_research_stage_job


TOKEN = "local-stage-test-token"


def proposal() -> dict:
    return {
        "schemaVersion": "v12.round3.proposal.v1",
        "proposalId": "prop-stage-001",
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
            "inputs": ["funding_rate"],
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
        "expectedEffect": "成本后存在温和正期望。",
    }


def stage_body(item: int = 23, parent: dict | None = None) -> dict:
    normalized = proposal()
    base = {
        "schemaVersion": "v12.ai-research.stage-input.v1",
        "item": item,
        "taskId": f"task-{item}",
        "runId": "run-31",
        "taskKey": f"item-{item}",
        "idempotencyKey": f"v12-ai-test-{item}",
        "parentJobId": None if parent is None else parent["externalJobId"],
        "proposal": proposal(),
        "normalizedProposal": normalized,
        "proposalHash": "a" * 64,
        "verifiedParent": parent,
        "stageConstraints": {"mode": "historical-backtest"},
        "researchOnly": True,
    }
    return {
        "taskType": AI_RESEARCH_STAGE_TYPE,
        "subject": "run-31",
        "idempotencyKey": f"v12-ai-test-{item}",
        "algorithmVersion": AI_RESEARCH_STAGE_VERSIONS[item],
        "parameters": {
            "item": item,
            "taskId": f"task-{item}",
            "runId": "run-31",
            "taskKey": f"item-{item}",
            "idempotencyKey": f"v12-ai-test-{item}",
            "parentJobId": base["parentJobId"],
            "researchOnly": True,
        },
        "input": base,
        "maxAttempts": 3,
    }


class StageContractTests(unittest.TestCase):
    def test_submit_request_freezes_stage_input_and_parameters(self):
        request = SubmitJobRequest.model_validate(stage_body())
        self.assertEqual(AI_RESEARCH_STAGE_TYPE, request.task_type)
        self.assertEqual(23, request.input.item)
        self.assertEqual("v12.ai-research.23.1", request.algorithm_version)
        payload = request.input.to_payload()
        self.assertEqual("v12.ai-research.stage-input.v1", payload["schemaVersion"])
        self.assertTrue(payload["researchOnly"])
        original = stage_body()
        original["parameters"]["taskKey"] = "other"
        with self.assertRaises(Exception):
            SubmitJobRequest.model_validate(original)

    def test_worker_checkpoints_and_emits_verified_research_result(self):
        payload = stage_body(23)["input"]
        checkpoints: list[tuple[str, int]] = []

        def checkpoint(body: dict, progress: int) -> str:
            checkpoints.append((body["stage"], progress))
            return "SAVED"

        output, quality = compute_ai_research_stage_job(
            payload, AI_RESEARCH_STAGE_VERSIONS[23], checkpoint
        )
        self.assertEqual(["input_validated", "computed"], [stage for stage, _ in checkpoints])
        self.assertEqual("research", output["executionMode"])
        self.assertFalse(output["service"]["tradingEnabled"])
        self.assertEqual(
            "v12.ai-research.stage-evidence.v1", output["evidence"]["schemaVersion"]
        )
        self.assertEqual(payload["proposal"], output["evidence"]["normalizedProposal"])
        self.assertFalse(any(output["evidence"]["permissions"].values()))
        self.assertEqual(64, len(output["outputDigest"]))
        self.assertEqual(23, quality["item"])
        self.assertEqual(AI_RESEARCH_STAGE_VERSIONS[23], quality["algorithmVersion"])

    def test_stage_worker_rejects_mismatched_version_and_missing_parent(self):
        payload = stage_body(24, parent=None)["input"]
        with self.assertRaises(Exception):
            compute_ai_research_stage_job(payload, AI_RESEARCH_STAGE_VERSIONS[24], lambda _b, _p: "SAVED")
        with self.assertRaises(Exception):
            compute_ai_research_stage_job(
                stage_body(23)["input"], AI_RESEARCH_STAGE_VERSIONS[24], lambda _b, _p: "SAVED"
            )


class ContextEndpointTests(unittest.TestCase):
    def setUp(self):
        self.previous_settings = getattr(app.state, "api_settings", None)
        self.previous_configured = getattr(app.state, "configured", None)
        app.state.api_settings = ApiSettings(
            internal_token=TOKEN,
            intake_enabled=True,
            request_max_bytes=2_000_000,
            max_attempts_limit=5,
            jobs_database_required=False,
        )
        self.client = TestClient(app)

    def tearDown(self):
        if self.previous_settings is None:
            if hasattr(app.state, "api_settings"):
                delattr(app.state, "api_settings")
        else:
            app.state.api_settings = self.previous_settings
        self.client.close()

    def test_context_requires_bearer_and_returns_bounded_sanitized_findings(self):
        finding = {
            "taskType": 23,
            "conclusion": "CANDIDATE",
            "taskId": "task-23",
            "externalJobId": "job-23",
            "outputDigest": "c" * 64,
        }
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "context.json"
            path.write_text(json.dumps({"items": [finding, {**finding, "taskType": 24}]}), encoding="utf-8")
            with patch.dict(
                os.environ,
                {"AI_RESEARCH_CONTEXT_FILE": str(path)},
            ):
                unauthorized = self.client.get("/internal/v1/ai-context")
                response = self.client.get(
                    "/internal/v1/ai-context?limit=1",
                    headers={"Authorization": f"Bearer {TOKEN}"},
                )
        self.assertEqual(401, unauthorized.status_code)
        self.assertEqual(200, response.status_code, response.text)
        payload = response.json()
        self.assertEqual("v12.ai-research.context.v1", payload["schemaVersion"])
        self.assertEqual(1, len(payload["items"]))
        self.assertEqual(23, payload["items"][0]["taskType"])
        self.assertEqual("job-23", payload["items"][0]["jobId"])


if __name__ == "__main__":
    unittest.main()
