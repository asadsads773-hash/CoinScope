"""Compute adapter between the frozen request model and the legacy research core.

The numerical work is not reimplemented here. The adapter validates the
bounded input, delegates to the shared read-only research function and
attaches provenance that the legacy endpoint does not return.
"""
from __future__ import annotations

from hashlib import sha256
from importlib import metadata
import json
from pathlib import Path
from typing import Any

from research import run_research

from . import ALGORITHM_VERSION, SERVICE_NAME
from .market_state import derive_market_state
from .schemas import MarketStateRequest

# Keys the legacy /research endpoint returns. The comparison in the delivery
# plan only covers these fields; the new service adds provenance next to them.
LEGACY_RESPONSE_KEYS = ("instId", "bar", "updatedAt", "observedAt", "executionMode", "defaults",
                         "regime", "signals", "risk", "research", "dataChecks")

REQUIREMENTS_FILE = Path(__file__).with_name("requirements.txt")


def canonical(payload: dict[str, Any]) -> str:
    """Stable text form of a payload so digests do not depend on key order."""
    return json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False)


def digest(payload: dict[str, Any]) -> str:
    return "sha256:" + sha256(canonical(payload).encode("utf-8")).hexdigest()


def compute_market_state(request: MarketStateRequest) -> dict[str, Any]:
    """Run the shared research core over a validated frozen input."""
    payload = request.to_payload()
    research_payload = {**payload, "dataChecks": []}
    result = run_research(research_payload)
    result["dataChecks"] = payload["dataChecks"]
    result["algorithmVersion"] = ALGORITHM_VERSION
    result["inputDigest"] = digest(payload)
    result["service"] = {"name": SERVICE_NAME, "executionMode": "research", "tradingEnabled": False}
    result["marketState"] = derive_market_state(request, result)
    return result


def locked_requirements() -> dict[str, str]:
    """Pinned distribution versions taken from the service lock file."""
    locked: dict[str, str] = {}
    try:
        text = REQUIREMENTS_FILE.read_text(encoding="utf-8")
    except OSError:
        return locked
    for line in text.splitlines():
        entry = line.split("#", 1)[0].strip()
        if not entry or "==" not in entry:
            continue
        name, version = entry.split("==", 1)
        locked[name.strip()] = version.strip()
    return locked


def _installed_version(name: str) -> str | None:
    try:
        return metadata.version(name)
    except metadata.PackageNotFoundError:
        return None


def dependency_status() -> dict[str, Any]:
    """Compare the running interpreter against the pinned dependency lock."""
    locked = locked_requirements()
    installed = {name: _installed_version(name) for name in locked}
    mismatches = [f"{name}={installed[name]} != {version}" for name, version in locked.items()
                  if installed[name] != version]
    return {"ok": bool(locked) and not mismatches, "locked": locked, "installed": installed,
            "mismatches": mismatches}
