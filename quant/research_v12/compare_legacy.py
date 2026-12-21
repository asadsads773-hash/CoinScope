"""Compare the isolated legacy /research endpoint with the new FastAPI service.

The script starts the legacy stdlib handler on an ephemeral loopback port and
the new ASGI service as a real uvicorn subprocess, posts the same frozen input
to both and writes a machine readable comparison report. It touches no ledger,
credential, database or trading route and never leaves loopback.
"""
from __future__ import annotations

import argparse
import copy
from datetime import datetime, timezone
import importlib
import json
import math
import os
from pathlib import Path
import platform
import secrets
import socket
import subprocess
import sys
import threading
import time
from typing import Any
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener

ROOT = Path(__file__).resolve().parents[2]
QUANT = ROOT / "quant"
RUNTIME = ROOT / "integrations" / "vnpy-cta" / "runtime"
for candidate in (RUNTIME, QUANT):
    if str(candidate) not in sys.path:
        sys.path.insert(0, str(candidate))

from research_v12 import ALGORITHM_VERSION, SERVICE_NAME
from research_v12.compute import LEGACY_RESPONSE_KEYS

FIXTURE = QUANT / "tests" / "fixtures" / "btc-usdt-swap-4h-300.json"
TOLERANCE = 1e-12
OPENER = build_opener(ProxyHandler({}))


def request_json(url: str, payload: dict | None = None, timeout: float = 120,
                 headers: dict[str, str] | None = None) -> tuple[int, dict]:
    data = None if payload is None else json.dumps(payload, allow_nan=False).encode("utf-8")
    request_headers = {"Content-Type": "application/json"} if data is not None else {}
    if headers:
        request_headers.update(headers)
    request = Request(url, data=data, method="POST" if data is not None else "GET",
                      headers=request_headers)
    try:
        with OPENER.open(request, timeout=timeout) as response:
            return response.status, json.load(response)
    except HTTPError as error:
        return error.code, json.loads(error.read().decode("utf-8"))


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


class LegacyEndpoint:
    def __enter__(self) -> "LegacyEndpoint":
        server_module = importlib.import_module("server")
        self.httpd = server_module.QuantHttpServer(("127.0.0.1", 0), server_module.Handler)
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        self.url = f"http://127.0.0.1:{self.httpd.server_address[1]}/research"
        return self

    def __exit__(self, *args) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=10)


class NewEndpoint:
    def __init__(self) -> None:
        self.port = free_port()
        self.url = f"http://127.0.0.1:{self.port}/internal/v1/diagnostics/market-state"
        self.health = f"http://127.0.0.1:{self.port}/health/live"
        self.diagnostics_headers = {
            "X-Research-Diagnostics-Token": secrets.token_urlsafe(32),
        }
        environment = dict(os.environ)
        environment["PYTHONPATH"] = os.pathsep.join(str(path) for path in (RUNTIME, QUANT))
        environment["RESEARCH_V12_DIAGNOSTICS_ENABLED"] = "true"
        environment["RESEARCH_V12_DIAGNOSTICS_TOKEN"] = self.diagnostics_headers["X-Research-Diagnostics-Token"]
        environment["PYTHONDONTWRITEBYTECODE"] = "1"
        self.process = subprocess.Popen(
            [sys.executable, "-m", "uvicorn", "research_v12.api:app", "--host", "127.0.0.1",
             "--port", str(self.port), "--log-level", "warning"],
            cwd=str(ROOT), env=environment, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)

    def __enter__(self) -> "NewEndpoint":
        deadline = time.monotonic() + 40
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                out, err = self.process.communicate(timeout=5)
                raise RuntimeError(f"new service exited early: {out}\n{err}")
            try:
                status_code, body = request_json(self.health, timeout=2)
                if status_code == 200 and body.get("status") == "UP":
                    return self
            except OSError:
                pass
            time.sleep(0.25)
        raise RuntimeError("new service did not become live")

    def __exit__(self, *args) -> None:
        self.process.terminate()
        try:
            self.process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait(timeout=5)


def compare(left: Any, right: Any, path: str = "root") -> tuple[list[str], float]:
    """Return structural mismatches and the largest numeric delta seen."""
    if isinstance(right, dict):
        if not isinstance(left, dict):
            return [f"{path}: expected object"], 0.0
        if set(left) != set(right):
            return [f"{path}: keys {sorted(set(left) ^ set(right))}"], 0.0
        mismatches, delta = [], 0.0
        for key in right:
            item_mismatch, item_delta = compare(left[key], right[key], f"{path}.{key}")
            mismatches += item_mismatch
            delta = max(delta, item_delta)
        return mismatches, delta
    if isinstance(right, list):
        if not isinstance(left, list) or len(left) != len(right):
            return [f"{path}: list shape differs"], 0.0
        mismatches, delta = [], 0.0
        for index, (item, expected) in enumerate(zip(left, right)):
            item_mismatch, item_delta = compare(item, expected, f"{path}[{index}]")
            mismatches += item_mismatch
            delta = max(delta, item_delta)
        return mismatches, delta
    if isinstance(right, bool) or right is None or isinstance(right, str):
        return ([] if left == right else [f"{path}: {left!r} != {right!r}"]), 0.0
    if isinstance(right, (int, float)):
        if isinstance(left, bool) or not isinstance(left, (int, float)):
            return [f"{path}: {left!r} is not numeric"], 0.0
        delta = abs(float(left) - float(right))
        within = math.isclose(float(left), float(right), rel_tol=TOLERANCE, abs_tol=TOLERANCE)
        return ([] if within else [f"{path}: {left!r} != {right!r}"]), delta
    return ([] if left == right else [f"{path}: {left!r} != {right!r}"]), 0.0


def degraded(payload: dict) -> dict:
    variant = copy.deepcopy(payload)
    variant["orderFlow"] = None
    variant["funding"] = None
    variant["pairedCandles"] = []
    variant["pairedInstId"] = None
    variant["dataChecks"] = [{"key": "candles", "status": "ready", "detail": "主行情保留，辅助数据缺失。"}]
    return variant


def scenario(name: str, payload: dict, legacy: LegacyEndpoint, new: NewEndpoint) -> dict[str, Any]:
    legacy_status, legacy_body = request_json(legacy.url, payload)
    new_status, new_body = request_json(new.url, payload, headers=new.diagnostics_headers)
    mismatches: list[str] = []
    max_delta = 0.0
    if legacy_status != 200 or new_status != 200:
        mismatches.append(f"status legacy={legacy_status} new={new_status}")
    else:
        for key in LEGACY_RESPONSE_KEYS:
            if key not in legacy_body or key not in new_body:
                mismatches.append(f"{key}: missing on one side")
                continue
            item_mismatch, item_delta = compare(new_body[key], legacy_body[key], key)
            mismatches += item_mismatch
            max_delta = max(max_delta, item_delta)
    return {"scenario": name, "legacyStatus": legacy_status, "newStatus": new_status,
            "tolerance": TOLERANCE, "maxNumericDelta": max_delta, "mismatches": mismatches,
            "newAddedFields": sorted(set(new_body) - set(legacy_body)) if new_status == 200 else [],
            "executionMode": new_body.get("executionMode") if new_status == 200 else None,
            "newDigest": new_body.get("inputDigest") if new_status == 200 else None,
            "regimeState": new_body.get("regime", {}).get("state") if new_status == 200 else None,
            "signalSummary": [
                {"id": item.get("id"), "signal": item.get("signal"), "dataReady": item.get("dataReady")}
                for item in new_body.get("signals", []) + new_body.get("research", [])
            ] if new_status == 200 else []}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fixture", type=Path, default=FIXTURE)
    parser.add_argument("--output", type=Path, default=ROOT / "output" / "v12-20a" / "legacy-parity.json")
    args = parser.parse_args()
    document = json.loads(args.fixture.read_text(encoding="utf-8"))
    payload = document["payload"]
    with LegacyEndpoint() as legacy, NewEndpoint() as new:
        full = scenario("frozen-300-closed", payload, legacy, new)
        missing = scenario("auxiliary-missing", degraded(payload), legacy, new)
        _, readiness = request_json(f"http://127.0.0.1:{new.port}/health/ready")
    report = {
        "schema": "research-v12.parity/20A-1",
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "service": SERVICE_NAME, "algorithmVersion": ALGORITHM_VERSION,
        "fixture": {"path": str(args.fixture.relative_to(ROOT)).replace("\\", "/"),
                    "digest": document["digest"], "collectedAt": document["cutoff"]["collectedAt"],
                    "lastClosedBar": document["cutoff"]["lastClosedBar"],
                    "source": document["source"]},
        "environment": {"python": platform.python_version(), "platform": platform.platform(),
                        "image": None,
                        "note": "Ran in the isolated host venv; container image evidence is pending."},
        "readiness": readiness,
        "scenarios": [full, missing],
        "passed": all(not row["mismatches"] for row in (full, missing)),
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n",
                           encoding="utf-8")
    print(json.dumps({"passed": report["passed"], "output": str(args.output),
                      "scenarios": [{key: row[key] for key in ("scenario", "legacyStatus", "newStatus",
                                                               "maxNumericDelta", "mismatches")}
                                    for row in report["scenarios"]]}, ensure_ascii=False))
    if not report["passed"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
