"""CoinScope V12 isolated research API and worker.

The package exposes read-only market-state research over a frozen, bounded
input plus a dedicated research-job database. It holds no exchange credential,
no trading database access and no order path. The legacy quant service on 8091
and the Java trading routes are not imported, patched or replaced.
"""
from __future__ import annotations

SERVICE_NAME = "research-v12"
SERVICE_VERSION = "v12-20b-1"
ALGORITHM_VERSION = "research-v12.20A.1"
MARKET_STATE_VERSION = "market-state-4h-v1"
TASK_TYPE = "MARKET_STATE_4H"
LEGACY_TASK_TYPE = "BTC_4H_MARKET_STATE"
AI_RESEARCH_STAGE_TYPE = "AI_RESEARCH_STAGE"
AI_RESEARCH_STAGE_VERSIONS = {
    23: "v12.ai-research.23.1",
    24: "v12.ai-research.24.1",
    25: "v12.ai-research.25.1",
    26: "v12.ai-research.26.1",
    27: "v12.ai-research.27.1",
}
SUPPORTED_TASK_TYPES = (TASK_TYPE, LEGACY_TASK_TYPE, AI_RESEARCH_STAGE_TYPE)
SUPPORTED_ALGORITHM_VERSIONS = (
    ALGORITHM_VERSION,
    MARKET_STATE_VERSION,
    *AI_RESEARCH_STAGE_VERSIONS.values(),
)
REQUEST_DIGEST_VERSION = 2

from .migration_contract import LATEST_SCHEMA_VERSION, MIGRATION_VERSIONS  # noqa: E402

__all__ = [
    "SERVICE_NAME",
    "SERVICE_VERSION",
    "ALGORITHM_VERSION",
    "MARKET_STATE_VERSION",
    "TASK_TYPE",
    "LEGACY_TASK_TYPE",
    "AI_RESEARCH_STAGE_TYPE",
    "AI_RESEARCH_STAGE_VERSIONS",
    "SUPPORTED_TASK_TYPES",
    "SUPPORTED_ALGORITHM_VERSIONS",
    "REQUEST_DIGEST_VERSION",
    "LATEST_SCHEMA_VERSION",
    "MIGRATION_VERSIONS",
]
