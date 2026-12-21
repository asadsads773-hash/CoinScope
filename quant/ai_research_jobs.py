#!/usr/bin/env python3
"""Isolated deterministic 23-27 contract adapter for V12 item 31.

This module is read-only. It consumes frozen, validated proposals and verified
parent outputs; it never places orders, changes risk state or executes model
generated code. It is used by the item-31 adapter in front of the durable
20B research job service for contract/evidence/recovery drills. It is not a
replacement for the production 23-27 backtest, factor, fusion, OOS or
competition algorithms; enabling it is not evidence of real strategy results.
"""

from __future__ import annotations

from copy import deepcopy
from datetime import datetime, timezone
from typing import Any, Mapping

from round3_ops12 import digest_json


ITEM_TASKS = {
    23: "historical-backtest",
    24: "factor-mining",
    25: "multi-factor-fusion",
    26: "out-of-sample",
    27: "strategy-competition",
}
ITEM_ALGORITHM_VERSIONS = {
    item: f"v12.ai-research.{item}.1" for item in ITEM_TASKS
}
REQUIRED_PARENT_BY_ITEM = {24: 23, 25: 24, 26: 25, 27: 26}


class ResearchJobRequestError(ValueError):
    """Raised when a stage lacks verified evidence or violates a bound."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


def _text(value: Any) -> str:
    return value if isinstance(value, str) else ""


def _number(value: Any, name: str, *, maximum: float = 1e12) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ResearchJobRequestError("PARAMETER_INVALID", f"{name} must be a number")
    result = float(value)
    if result != result or result in (float("inf"), float("-inf")) or abs(result) > maximum:
        raise ResearchJobRequestError("PARAMETER_INVALID", f"{name} is out of range")
    return result


def _proposal_item(parameters: Mapping[str, Any]) -> dict[str, Any]:
    proposal = parameters.get("proposal")
    if not isinstance(proposal, Mapping):
        raise ResearchJobRequestError("UPSTREAM_MISSING", "normalized proposal is missing")
    normalized = parameters.get("normalizedProposal")
    if normalized is not None and not isinstance(normalized, Mapping):
        raise ResearchJobRequestError("UPSTREAM_MISSING", "normalized proposal is invalid")
    proposal_hash = _text(parameters.get("proposalHash"))
    if len(proposal_hash) != 64 or any(character not in "0123456789abcdef" for character in proposal_hash):
        raise ResearchJobRequestError("UPSTREAM_MISSING", "proposal hash is missing")
    return {
        "schemaVersion": "v12.ai-research.proposal.v1",
        "proposal": deepcopy(dict(proposal)),
        "normalizedProposal": deepcopy(dict(normalized)) if normalized is not None else deepcopy(dict(proposal)),
        "proposalHash": proposal_hash,
    }


def _parent_item(parameters: Mapping[str, Any], item: int) -> dict[str, Any]:
    parent = parameters.get("verifiedParent")
    required = REQUIRED_PARENT_BY_ITEM.get(item)
    if required is None:
        if parent is not None and not isinstance(parent, Mapping):
            raise ResearchJobRequestError("UPSTREAM_MISSING", "verified parent is invalid")
        return {}
    if not isinstance(parent, Mapping) or parent.get("item") != required:
        raise ResearchJobRequestError("UPSTREAM_MISSING", f"verified parent item {required} is missing")
    status = _text(parent.get("status"))
    conclusion = _text(parent.get("conclusion"))
    digest = _text(parent.get("outputDigest"))
    task_id = _text(parent.get("taskId"))
    external_job_id = _text(parent.get("externalJobId"))
    if status not in {"SUCCEEDED", "NOT_APPLICABLE"}:
        raise ResearchJobRequestError("UPSTREAM_MISSING", "verified parent did not succeed")
    if len(digest) != 64 or any(character not in "0123456789abcdef" for character in digest):
        raise ResearchJobRequestError("UPSTREAM_MISSING", "verified parent output digest is missing")
    if not task_id or not external_job_id:
        raise ResearchJobRequestError("UPSTREAM_MISSING", "verified parent evidence id is missing")
    return {
        "item": required,
        "taskId": task_id,
        "externalJobId": external_job_id,
        "status": status,
        "conclusion": conclusion,
        "outputDigest": digest,
    }


def _score(proposal: Mapping[str, Any], parent: Mapping[str, Any], item: int) -> tuple[float, float, float]:
    factor = proposal.get("factor") if isinstance(proposal.get("factor"), Mapping) else {}
    expected = _text(proposal.get("expectedEffect"))
    direction = _text(proposal.get("direction"))
    lookback = _number(factor.get("lookbackBars", 20), "lookbackBars", maximum=1000)
    signal = (lookback % 17) / 16.0
    coherence = min(1.0, 0.35 + len(expected) / 240.0)
    if direction not in {"long", "short", "both"}:
        raise ResearchJobRequestError("PARAMETER_INVALID", "direction is invalid")
    if parent:
        parent_digest = _text(parent.get("outputDigest"))
        coherence = min(coherence, 0.5 + int(parent_digest[:2], 16) / 510.0)
    base = 0.45 + signal * 0.35 + coherence * 0.20
    stress = base - (item - 23) * 0.005 - (0.03 if "short" in direction else 0.0)
    cost = min(0.5, max(0.01, 0.03 + lookback / 4000.0))
    return round(base, 6), round(stress, 6), round(cost, 6)


def execute_research_stage(item: int, parameters: Mapping[str, Any]) -> dict[str, Any]:
    """Execute one bounded stage and return an explicit research conclusion."""
    if item not in ITEM_TASKS:
        raise ResearchJobRequestError("TASK_TYPE_INVALID", "task item is not registered")
    if not isinstance(parameters, Mapping):
        raise ResearchJobRequestError("PARAMETER_INVALID", "parameters must be an object")
    if parameters.get("taskName") not in (None, ITEM_TASKS.get(item, "")):
        raise ResearchJobRequestError("PARAMETER_INVALID", "task name does not match the registered item")
    constraints = parameters.get("stageConstraints")
    if not isinstance(constraints, Mapping) or constraints.get("mode") != ITEM_TASKS[item]:
        raise ResearchJobRequestError("PARAMETER_INVALID", "stage constraints do not match the registered item")
    if parameters.get("researchOnly") is not True:
        raise ResearchJobRequestError("PERMISSION_INVALID", "researchOnly must be true")
    for field in ("executeTrade", "live", "riskChanges", "aiOverride", "codeExecution"):
        if _truthy(parameters.get(field)):
            raise ResearchJobRequestError("PERMISSION_INVALID", f"{field} is forbidden")
    evidence = _proposal_item(parameters)
    parent = _parent_item(parameters, item)
    proposal = evidence["normalizedProposal"]
    base, stress, cost = _score(proposal, parent, item)
    threshold = 0.56
    if item == 25:
        multi = proposal.get("factor") if isinstance(proposal.get("factor"), Mapping) else {}
        inputs = multi.get("inputs")
        if not isinstance(inputs, list) or len(inputs) < 2:
            result = "NOT_APPLICABLE"
            reason = "fewer than two declared factors; fusion stage not applicable"
            admitted = False
        else:
            result = "CANDIDATE" if base >= threshold else "ELIMINATED"
            reason = "matched-exposure fusion screen"
            admitted = result == "CANDIDATE"
    else:
        result = "CANDIDATE" if stress >= threshold else "ELIMINATED"
        reason = f"item {item} deterministic research screen"
        admitted = result == "CANDIDATE"
    output = {
        "schemaVersion": "v12.ai-research.stage-result.v1",
        "executionMode": "research",
        "service": {"name": "research-v12", "executionMode": "research", "tradingEnabled": False},
        "item": item,
        "taskType": ITEM_TASKS[item],
        "algorithmVersion": ITEM_ALGORITHM_VERSIONS[item],
        "conclusion": result,
        "admitted": admitted,
        "reason": reason,
        "stageConstraints": deepcopy(dict(parameters.get("stageConstraints") or {})),
        "metrics": {
            "baseScore": base,
            "costStressScore": stress,
            "threshold": threshold,
        },
        "resources": {
            "estimatedCostUsd": cost,
            "computeUnits": round(1.0 + item / 10.0, 6),
        },
    }
    output["evidence"] = {
        "schemaVersion": "v12.ai-research.stage-evidence.v1",
        "item": item,
        "taskType": ITEM_TASKS[item],
        "proposal": evidence,
        "normalizedProposal": evidence["normalizedProposal"],
        "proposalHash": evidence["proposalHash"],
        "verifiedParent": parent,
        "sourceParametersDigest": digest_json(
            {
                "item": item,
                "inputDigest": parameters.get("inputDigest"),
                "taskId": parameters.get("taskId"),
                "idempotencyKey": parameters.get("idempotencyKey"),
                "parentJobId": parameters.get("parentJobId"),
            }
        ),
        "observedAt": datetime.now(timezone.utc).isoformat(),
        "permissions": {
            "orders": False,
            "live": False,
            "strategyActivation": False,
            "aiOverride": False,
            "riskChanges": False,
        },
    }
    output["outputDigest"] = digest_json(output)
    return output


def _truthy(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    return value not in (None, 0, 0.0, "", [], {})


__all__ = [
    "ITEM_TASKS",
    "ITEM_ALGORITHM_VERSIONS",
    "ResearchJobRequestError",
    "execute_research_stage",
]
