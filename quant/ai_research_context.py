#!/usr/bin/env python3
"""Read-only, bounded research context endpoint for V12 item 31."""

from __future__ import annotations

import os
from datetime import datetime, timezone
from typing import Any, Mapping

from ai_research_jobs import ITEM_TASKS


CONTEXT_SCHEMA_VERSION = "v12.ai-research.context.v1"
ALLOWED_CONCLUSIONS = {"CANDIDATE", "ELIMINATED", "NOT_APPLICABLE", "INCONCLUSIVE"}


class ContextRequestError(ValueError):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


def _text(value: Any) -> str:
    return value if isinstance(value, str) else ""


def _task_type_text(value: Any) -> str:
    if isinstance(value, bool):
        return ""
    if isinstance(value, int):
        return str(value)
    return value if isinstance(value, str) else ""


def build_research_context(
    findings: list[Mapping[str, Any]],
    limit: int = 8,
    *,
    max_items: int = 32,
) -> dict[str, Any]:
    """Return only bounded, whitelisted research findings."""
    if isinstance(limit, bool) or not isinstance(limit, int) or not 1 <= limit <= max_items:
        raise ContextRequestError("LIMIT_INVALID", "limit is out of range")
    if not isinstance(findings, list):
        raise ContextRequestError("FINDINGS_INVALID", "findings must be a list")
    items: list[dict[str, Any]] = []
    for raw in findings:
        if len(items) >= limit:
            break
        if not isinstance(raw, Mapping):
            raise ContextRequestError("FINDING_INVALID", "finding must be an object")
        item = _task_type_text(raw.get("taskType"))
        if not item.isdigit():
            raise ContextRequestError("TASK_TYPE_INVALID", "finding taskType is invalid")
        try:
            task_type = int(item)
        except (TypeError, ValueError) as error:
            raise ContextRequestError("TASK_TYPE_INVALID", "finding taskType is invalid") from error
        if task_type not in ITEM_TASKS:
            raise ContextRequestError("TASK_TYPE_INVALID", "finding taskType is invalid")
        conclusion = _text(raw.get("conclusion"))
        if conclusion not in ALLOWED_CONCLUSIONS:
            raise ContextRequestError("CONCLUSION_INVALID", "finding conclusion is invalid")
        digest = _text(raw.get("outputDigest"))
        if len(digest) != 64 or any(character not in "0123456789abcdef" for character in digest):
            raise ContextRequestError("OUTPUT_DIGEST_INVALID", "finding outputDigest is invalid")
        task_id = _text(raw.get("taskId"))
        external_job_id = _text(raw.get("externalJobId"))
        if not task_id or not external_job_id:
            raise ContextRequestError("EVIDENCE_ID_INVALID", "finding evidence id is missing")
        reason = _text(raw.get("reason"))[:240]
        items.append(
            {
                "taskType": task_type,
                "jobId": external_job_id[:128],
                "completedAt": datetime.now(timezone.utc).isoformat(),
                "inputDigest": digest,
                "conclusion": conclusion,
                "summary": reason,
                "taskId": task_id[:80],
                "externalJobId": external_job_id[:128],
                "outputDigest": digest,
                "symbols": ["BTC", "ETH", "XAU", "QQQ", "SPY"][:4],
                "timeframe": "4H",
            }
        )
    return {"schemaVersion": CONTEXT_SCHEMA_VERSION, "items": items}


def context_from_env(limit: int = 8) -> dict[str, Any]:
    """Load optional frozen findings from a protected environment JSON file."""
    path = os.environ.get("AI_RESEARCH_CONTEXT_FILE", "").strip()
    if not path:
        return {"schemaVersion": CONTEXT_SCHEMA_VERSION, "items": []}
    import json

    with open(path, "r", encoding="utf-8") as source:
        payload = json.load(source)
    if isinstance(payload, Mapping):
        findings = payload.get("items", [])
    elif isinstance(payload, list):
        findings = payload
    else:
        raise ContextRequestError("FINDINGS_INVALID", "context file must contain findings")
    return build_research_context(findings, limit)


__all__ = ["CONTEXT_SCHEMA_VERSION", "ContextRequestError", "build_research_context", "context_from_env"]
