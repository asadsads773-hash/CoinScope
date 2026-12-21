"""Tests for the V12 item 20A isolated research service.

The suite drives the FastAPI app through its public ASGI surface, compares it
with the legacy read-only /research endpoint on the same frozen BTC 4H input,
and pins the rejection and degradation rules. It never reaches a network
service, an exchange, a credential or a trading route.
"""
from __future__ import annotations

import asyncio
import copy
from datetime import datetime, timedelta, timezone
import importlib
import json
import math
import os
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener

ROOT = Path(__file__).resolve().parents[2]
QUANT = ROOT / "quant"
RUNTIME = ROOT / "integrations" / "vnpy-cta" / "runtime"
for candidate in (RUNTIME, QUANT):
    if str(candidate) not in sys.path:
        sys.path.insert(0, str(candidate))

from fastapi.testclient import TestClient

from research_v12 import compute
from research_v12.api import (
    DIAGNOSTICS_ENV,
    DIAGNOSTICS_MAX_BODY_BYTES,
    DIAGNOSTICS_PATH,
    DIAGNOSTICS_TOKEN_HEADER,
    app,
    diagnostics_enabled,
)
from research_v12.config import ApiSettings
from research_v12.schemas import MarketStateRequest

FIXTURE = QUANT / "tests" / "fixtures" / "btc-usdt-swap-4h-300.json"
# Fixed before running any comparison: both sides execute the same pure Python
# and numpy/talib path, so anything above rounding noise fails the delivery.
NUMERIC_TOLERANCE = 1e-12
LEGACY_KEYS = compute.LEGACY_RESPONSE_KEYS
DIAGNOSTICS_TOKEN = "local-isolated-diagnostics-token"
DIAGNOSTICS_HEADERS = {DIAGNOSTICS_TOKEN_HEADER: DIAGNOSTICS_TOKEN}
INTERNAL_TOKEN = "local-isolated-service-token"
INTERNAL_HEADERS = {"X-Research-Service-Token": INTERNAL_TOKEN}


def load_fixture() -> tuple[dict, dict]:
    document = json.loads(FIXTURE.read_text(encoding="utf-8"))
    return document, copy.deepcopy(document["payload"])


def diagnostics(enabled: bool, token: str | None = None, **extra: str):
    if token is None:
        token = DIAGNOSTICS_TOKEN if enabled else ""
    values = {DIAGNOSTICS_ENV: "true" if enabled else "false",
              "RESEARCH_V12_DIAGNOSTICS_TOKEN": token}
    values.update(extra)
    return patch.dict(os.environ, values)


def job_submission(payload: dict, note: str = "local-20a") -> dict:
    return {
        "taskType": "MARKET_STATE_4H",
        "subject": note,
        "idempotencyKey": f"20a-{note}",
        "algorithmVersion": "research-v12.20A.1",
        "parameters": {"market": payload["instId"], "timeframe": payload["bar"], "candleCount": 300},
        "input": payload,
    }


async def asgi_post(path: str, chunks: list[bytes], headers: dict[str, str],
                    declared_length: int | None = None) -> tuple[int, bytes]:
    """Drive the public ASGI app, optionally without a Content-Length header."""
    raw_headers = [(b"host", b"testserver"), (b"content-type", b"application/json")]
    for name, value in headers.items():
        raw_headers.append((name.lower().encode("latin-1"), value.encode("latin-1")))
    if declared_length is None and any(name == b"content-length" for name, _ in raw_headers):
        raise AssertionError("regression request must omit Content-Length")
    if declared_length is not None:
        raw_headers.append((b"content-length", str(declared_length).encode("latin-1")))
    pending = list(chunks) or [b""]
    messages: list[dict] = []

    async def receive() -> dict:
        if pending:
            chunk = pending.pop(0)
            return {"type": "http.request", "body": chunk, "more_body": bool(pending)}
        return {"type": "http.disconnect"}

    async def send(message: dict) -> None:
        messages.append(message)

    scope = {
        "type": "http", "asgi": {"version": "3.0"}, "http_version": "1.1",
        "method": "POST", "scheme": "http", "path": path, "raw_path": path.encode("ascii"),
        "query_string": b"", "root_path": "", "headers": raw_headers,
        "client": ("127.0.0.1", 50000), "server": ("testserver", 80),
    }
    await app(scope, receive, send)
    start = next(message for message in messages if message["type"] == "http.response.start")
    body = b"".join(message.get("body", b"") for message in messages
                    if message["type"] == "http.response.body")
    return start["status"], body


def assert_matches(test: unittest.TestCase, left, right, path: str = "root",
                   tolerance: float = NUMERIC_TOLERANCE) -> None:
    """Strict structural equality with a fixed tolerance for floating point."""
    if isinstance(right, dict):
        test.assertIsInstance(left, dict, path)
        test.assertEqual(set(left), set(right), f"{path} keys")
        for key in right:
            assert_matches(test, left[key], right[key], f"{path}.{key}", tolerance)
        return
    if isinstance(right, list):
        test.assertIsInstance(left, list, path)
        test.assertEqual(len(left), len(right), f"{path} length")
        for index, (item, expected) in enumerate(zip(left, right)):
            assert_matches(test, item, expected, f"{path}[{index}]", tolerance)
        return
    if isinstance(right, bool) or right is None or isinstance(right, str):
        test.assertEqual(left, right, path)
        return
    if isinstance(right, (int, float)):
        test.assertIsInstance(left, (int, float), path)
        test.assertNotIsInstance(left, bool, path)
        test.assertTrue(math.isclose(left, right, rel_tol=tolerance, abs_tol=tolerance),
                        f"{path}: {left!r} != {right!r}")
        return
    test.assertEqual(left, right, path)


def post_json(port: int, path: str, payload: dict, timeout: float = 90) -> tuple[int, dict]:
    data = json.dumps(payload, allow_nan=False).encode("utf-8")
    request = Request(f"http://127.0.0.1:{port}{path}", data=data, method="POST",
                      headers={"Content-Type": "application/json"})
    opener = build_opener(ProxyHandler({}))
    try:
        with opener.open(request, timeout=timeout) as response:
            return response.status, json.load(response)
    except HTTPError as error:
        return error.code, json.loads(error.read().decode("utf-8"))


class LegacyResearchServer:
    """Run the legacy stdlib /research handler on an ephemeral loopback port."""

    def __enter__(self) -> "LegacyResearchServer":
        server_module = importlib.import_module("server")
        self.server = server_module.QuantHttpServer(("127.0.0.1", 0), server_module.Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.port = self.server.server_address[1]
        return self

    def __exit__(self, *args) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=10)

    def research(self, payload: dict) -> tuple[int, dict]:
        return post_json(self.port, "/research", payload)


class ResearchV12HealthTests(unittest.TestCase):
    client = TestClient(app)
    document: dict
    payload: dict

    @classmethod
    def setUpClass(cls):
        cls.document, cls.payload = load_fixture()

    def setUp(self):
        app.state.api_settings = None
        app.state.diagnostics_settings = None

    def test_live_probe_is_independent_of_diagnostics(self):
        with diagnostics(False):
            response = self.client.get("/health/live")
        self.assertEqual(response.status_code, 200)
        body = response.json()
        self.assertEqual(body["status"], "UP")
        self.assertEqual(body["service"], "research-v12")
        self.assertTrue(body["algorithmVersion"].startswith("research-v12.20A"))

    def test_ready_probe_reports_locked_dependencies_and_closed_diagnostics(self):
        with diagnostics(False):
            response = self.client.get("/health/ready")
        self.assertEqual(response.status_code, 200, response.text)
        body = response.json()
        self.assertEqual(body["status"], "UP")
        self.assertEqual(body["checks"]["compute"], "available")
        self.assertTrue(body["checks"]["dependencies"]["ok"])
        self.assertEqual(body["checks"]["dependencies"]["mismatches"], [])
        self.assertFalse(body["checks"]["diagnosticsEnabled"])

    def test_ready_probe_fails_closed_when_lock_is_not_satisfied(self):
        with patch.object(compute, "REQUIREMENTS_FILE", Path(__file__)), diagnostics(False):
            response = self.client.get("/health/ready")
        self.assertEqual(response.status_code, 503)
        self.assertEqual(response.json()["status"], "DOWN")
        self.assertEqual(response.json()["checks"]["compute"], "degraded")

    def test_ready_probe_fails_closed_when_installed_version_differs(self):
        original = compute._installed_version

        def mismatched(name: str) -> str | None:
            return "0.0.0" if name == "fastapi" else original(name)

        with patch.object(compute, "_installed_version", side_effect=mismatched), diagnostics(False):
            response = self.client.get("/health/ready")
        self.assertEqual(response.status_code, 503, response.text)
        body = response.json()
        self.assertEqual(body["status"], "DOWN")
        self.assertEqual(body["checks"]["compute"], "degraded")
        self.assertTrue(any(item.startswith("fastapi=")
                            for item in body["checks"]["dependencies"]["mismatches"]))

    def test_ready_probe_fails_closed_when_enabled_diagnostics_lack_identity(self):
        with diagnostics(True, token=""):
            response = self.client.get("/health/ready")
        self.assertEqual(response.status_code, 503, response.text)
        body = response.json()
        self.assertEqual(body["status"], "DOWN")
        self.assertTrue(body["checks"]["diagnosticsEnabled"])
        self.assertEqual(body["checks"]["diagnostics"]["state"], "missing-identity")

    def test_diagnostics_endpoint_is_closed_by_default(self):
        with diagnostics(False):
            self.assertFalse(diagnostics_enabled())
            response = self.client.post(DIAGNOSTICS_PATH, json=self.payload)
        self.assertEqual(response.status_code, 403)
        self.assertIn("未启用", response.json()["detail"])

    def test_disabled_diagnostics_rejects_before_body_parsing(self):
        with diagnostics(False):
            response = self.client.post(DIAGNOSTICS_PATH, content=b"not-json",
                                        headers={"Content-Type": "application/json"})
        self.assertEqual(response.status_code, 403)
        self.assertNotIn("not-json", response.text)

    def test_diagnostics_requires_explicit_identity_when_enabled(self):
        with diagnostics(True):
            missing = self.client.post(DIAGNOSTICS_PATH, json=self.payload)
            wrong = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                     headers={DIAGNOSTICS_TOKEN_HEADER: "wrong-token"})
            allowed = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                       headers=DIAGNOSTICS_HEADERS)
        self.assertEqual(missing.status_code, 401)
        self.assertEqual(wrong.status_code, 401)
        self.assertEqual(allowed.status_code, 200, allowed.text)
        self.assertNotIn(DIAGNOSTICS_TOKEN, missing.text + wrong.text)
        self.assertEqual(allowed.json()["inputDigest"], self.document["digest"])

    def test_diagnostics_fails_closed_without_configured_token(self):
        with diagnostics(True, token=""), patch(
            "research_v12.api.compute_market_state", side_effect=AssertionError("must not compute")
        ):
            response = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                        headers={DIAGNOSTICS_TOKEN_HEADER: "any-token"})
        self.assertEqual(response.status_code, 503)
        self.assertIn("身份未配置", response.json()["detail"])

    def test_diagnostics_concurrency_is_bounded_and_slot_is_released(self):
        entered = threading.Event()
        release = threading.Event()
        calls: list[int] = []

        def blocking_compute(_request: MarketStateRequest) -> dict:
            calls.append(1)
            entered.set()
            release.wait(10)
            return {"ok": True}

        first: dict[str, object] = {}

        def run_first() -> None:
            first["response"] = TestClient(app).post(
                DIAGNOSTICS_PATH, json=self.payload, headers=DIAGNOSTICS_HEADERS)

        with diagnostics(True, RESEARCH_V12_DIAGNOSTICS_MAX_CONCURRENCY="1"), \
                patch("research_v12.api.compute_market_state", side_effect=blocking_compute):
            thread = threading.Thread(target=run_first)
            thread.start()
            try:
                self.assertTrue(entered.wait(5), "first diagnostic did not start")
                busy = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                        headers=DIAGNOSTICS_HEADERS)
                self.assertEqual(busy.status_code, 429)
                self.assertEqual(busy.headers.get("retry-after"), "1")
                self.assertEqual(len(calls), 1)
            finally:
                release.set()
                thread.join(10)
            self.assertFalse(thread.is_alive())
            self.assertEqual(first["response"].status_code, 200)
            after = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                     headers=DIAGNOSTICS_HEADERS)
            self.assertEqual(after.status_code, 200)
            self.assertEqual(len(calls), 2)

    def test_oversized_body_is_rejected_before_validation(self):
        sentinel = b"DO-NOT-ECHO-THIS-BODY"
        with diagnostics(True):
            response = self.client.post(
                DIAGNOSTICS_PATH,
                content=b'{"sentinel":"' + sentinel + b'","padding":"'
                + b" " * (DIAGNOSTICS_MAX_BODY_BYTES + 64) + b'"}',
                headers={"Content-Type": "application/json"},
            )
        self.assertEqual(response.status_code, 413)
        self.assertIn("上限", response.json()["detail"])
        self.assertNotIn(sentinel.decode("ascii"), response.text)

    def test_missing_content_length_is_counted_and_oversize_is_rejected(self):
        sentinel = b"CHUNKED-BODY-MUST-NOT-ECHO"
        chunks = [b'{"sentinel":"' + sentinel + b'"}'] + [
            b"x" * 131072 for _ in range(17)
        ]
        with diagnostics(True):
            status, body = asyncio.run(asgi_post(DIAGNOSTICS_PATH, chunks, DIAGNOSTICS_HEADERS))
        self.assertEqual(status, 413)
        self.assertIn("上限".encode("utf-8"), body)
        self.assertNotIn(sentinel, body)

    def test_missing_content_length_within_limit_reaches_model_validation(self):
        encoded = json.dumps(self.payload, allow_nan=False).encode("utf-8")
        chunks = [encoded[index:index + 4096] for index in range(0, len(encoded), 4096)]
        with diagnostics(True):
            status, body = asyncio.run(asgi_post(DIAGNOSTICS_PATH, chunks, DIAGNOSTICS_HEADERS))
        self.assertEqual(status, 200, body.decode("utf-8", errors="replace"))
        result = json.loads(body)
        self.assertEqual(result["inputDigest"], self.document["digest"])
        self.assertEqual(result["executionMode"], "research")

    def test_release_default_accepts_frozen_job_and_low_limit_rejects_it(self):
        compact = json.dumps(job_submission(self.payload), separators=(",", ":"), allow_nan=False).encode("utf-8")
        self.assertGreater(len(compact), 4096)
        self.assertLessEqual(len(compact), ApiSettings.from_env({}).request_max_bytes)
        self.assertEqual(ApiSettings.from_env({}).request_max_bytes, 524288)
        base_env = {
            "RESEARCH_INTERNAL_TOKEN": INTERNAL_TOKEN,
            "RESEARCH_INTAKE_ENABLED": "false",
            "RESEARCH_REQUEST_MAX_BYTES": "524288",
        }
        with patch.dict(os.environ, base_env):
            accepted = self.client.post("/internal/v1/jobs", content=compact,
                                        headers={"Content-Type": "application/json", **INTERNAL_HEADERS})
        self.assertEqual(accepted.status_code, 503, accepted.text)
        self.assertIn("入队当前关闭", accepted.json()["detail"])
        with patch.dict(os.environ, {**base_env, "RESEARCH_REQUEST_MAX_BYTES": "4096"}):
            rejected = self.client.post(
                "/internal/v1/jobs",
                content=json.dumps(job_submission(self.payload, note="DO-NOT-ECHO-NOTE"),
                                   separators=(",", ":"), allow_nan=False).encode("utf-8"),
                headers={"Content-Type": "application/json"},
            )
        self.assertEqual(rejected.status_code, 413)
        self.assertIn("上限", rejected.json()["detail"])
        self.assertNotIn("DO-NOT-ECHO-NOTE", rejected.text)

    def test_missing_content_length_job_uses_configured_byte_limit(self):
        compact = json.dumps(job_submission(self.payload), separators=(",", ":"), allow_nan=False).encode("utf-8")
        chunks = [compact[index:index + 8192] for index in range(0, len(compact), 8192)]
        with patch.dict(os.environ, {
            "RESEARCH_INTERNAL_TOKEN": INTERNAL_TOKEN,
            "RESEARCH_INTAKE_ENABLED": "false",
            "RESEARCH_REQUEST_MAX_BYTES": "4096",
        }):
            status, body = asyncio.run(asgi_post("/internal/v1/jobs", chunks, INTERNAL_HEADERS))
        self.assertEqual(status, 413)
        self.assertIn("上限".encode("utf-8"), body)

    def test_declared_length_below_actual_bytes_cannot_bypass_limit(self):
        compact = json.dumps(job_submission(self.payload), separators=(",", ":"), allow_nan=False).encode("utf-8")
        chunks = [compact[index:index + 8192] for index in range(0, len(compact), 8192)]
        with patch.dict(os.environ, {
            "RESEARCH_INTERNAL_TOKEN": INTERNAL_TOKEN,
            "RESEARCH_INTAKE_ENABLED": "false",
            "RESEARCH_REQUEST_MAX_BYTES": "4096",
        }):
            status, body = asyncio.run(
                asgi_post("/internal/v1/jobs", chunks, INTERNAL_HEADERS, declared_length=100))
            negative, negative_body = asyncio.run(
                asgi_post("/internal/v1/jobs", [b"{}"], INTERNAL_HEADERS, declared_length=-1))
        self.assertEqual(status, 413)
        self.assertIn("上限".encode("utf-8"), body)
        self.assertEqual(negative, 400)
        self.assertIn("长度无效".encode("utf-8"), negative_body)

    def test_diagnostics_enabled_accepts_legacy_truthy_flag_value(self):
        with patch.dict(os.environ, {
            DIAGNOSTICS_ENV: "1",
            "RESEARCH_V12_DIAGNOSTICS_TOKEN": DIAGNOSTICS_TOKEN,
        }):
            response = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                        headers=DIAGNOSTICS_HEADERS)
        self.assertEqual(response.status_code, 200, response.text)

    def test_diagnostics_keeps_its_explicit_limit_when_job_limit_is_low(self):
        with diagnostics(True), patch.dict(os.environ, {"RESEARCH_REQUEST_MAX_BYTES": "4096"}):
            response = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                        headers=DIAGNOSTICS_HEADERS)
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(response.json()["inputDigest"], self.document["digest"])


class ResearchV12ComputationTests(unittest.TestCase):
    client = TestClient(app)

    @classmethod
    def setUpClass(cls):
        cls.document, cls.payload = load_fixture()

    def setUp(self):
        app.state.api_settings = None
        app.state.diagnostics_settings = None

    def test_frozen_input_digest_matches_the_exported_record(self):
        request = MarketStateRequest.model_validate(self.payload)
        self.assertEqual(compute.digest(request.to_payload()), self.document["digest"])
        self.assertEqual(request.to_payload(), self.payload)

    def test_frozen_market_state_is_read_only_research(self):
        with diagnostics(True):
            response = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                        headers=DIAGNOSTICS_HEADERS)
        self.assertEqual(response.status_code, 200, response.text)
        body = response.json()
        self.assertEqual(body["instId"], "BTC-USDT-SWAP")
        self.assertEqual(body["bar"], "4H")
        self.assertEqual(body["observedAt"], self.payload["observedAt"])
        self.assertEqual(body["updatedAt"], self.payload["candles"][-1]["datetime"])
        self.assertEqual(body["executionMode"], "research")
        self.assertEqual(body["inputDigest"], self.document["digest"])
        self.assertEqual(body["algorithmVersion"], "research-v12.20A.1")
        self.assertEqual(body["service"], {"name": "research-v12", "executionMode": "research",
                                           "tradingEnabled": False})
        self.assertEqual({item["id"] for item in body["signals"]},
                         {"adx-regime", "tsmom", "zscore-reversion", "supertrend", "squeeze"})
        self.assertEqual({item["id"] for item in body["research"]}, {"order-flow", "funding", "stat-arb"})
        self.assertTrue(all(item["dataReady"] for item in body["signals"]))
        self.assertTrue(all(item["dataReady"] for item in body["research"]))
        self.assertIn(body["regime"]["state"], {"trend", "range", "transition", "unavailable"})
        self.assertGreaterEqual(body["risk"]["positionFactor"], 0)
        self.assertLessEqual(body["risk"]["positionFactor"], 1)
        for item in body["research"]:
            self.assertEqual(item["executionMode"], "research")
            if "inputs" in item:
                self.assertIs(item["inputs"]["executionReady"], False)
        self.assertNotIn("commands", json.dumps(body, allow_nan=False))

    def test_repeated_runs_are_byte_identical(self):
        with diagnostics(True):
            first = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                     headers=DIAGNOSTICS_HEADERS)
            second = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                      headers=DIAGNOSTICS_HEADERS)
        self.assertEqual(first.status_code, 200)
        self.assertEqual(first.json(), second.json())

    def test_matches_legacy_research_endpoint_on_the_same_frozen_input(self):
        with LegacyResearchServer() as legacy, diagnostics(True):
            legacy_status, legacy_body = legacy.research(self.payload)
            # The FastAPI app is exercised through TestClient below; both sides
            # receive the exact same payload object.
            response = self.client.post(DIAGNOSTICS_PATH, json=self.payload,
                                        headers=DIAGNOSTICS_HEADERS)
        self.assertEqual(legacy_status, 200, legacy_body)
        self.assertEqual(response.status_code, 200, response.text)
        new_body = response.json()
        self.assertEqual(set(LEGACY_KEYS) - set(legacy_body), set())
        self.assertEqual(set(LEGACY_KEYS) - set(new_body), set())
        for key in LEGACY_KEYS:
            assert_matches(self, new_body[key], legacy_body[key], key)
        # The new service only adds provenance; it never drops or renames a field.
        self.assertEqual(set(new_body) - set(legacy_body),
                         {"algorithmVersion", "inputDigest", "service", "marketState"})

    def test_missing_order_flow_funding_and_pair_degrades_without_failing_candles(self):
        degraded = copy.deepcopy(self.payload)
        degraded["orderFlow"] = None
        degraded["funding"] = None
        degraded["pairedCandles"] = []
        degraded["pairedInstId"] = None
        degraded["dataChecks"] = [
            {"key": "pairedCandles", "status": "unavailable", "detail": "配对行情缺失"},
            {"key": "orderFlow", "status": "unavailable", "detail": "订单流缺失"},
            {"key": "funding", "status": "unavailable", "detail": "资金费缺失"},
        ]
        with diagnostics(True):
            response = self.client.post(DIAGNOSTICS_PATH, json=degraded,
                                        headers=DIAGNOSTICS_HEADERS)
        self.assertEqual(response.status_code, 200, response.text)
        body = response.json()
        self.assertTrue(all(item["dataReady"] for item in body["signals"]))
        self.assertTrue(all(item["signal"] == "unavailable" for item in body["research"]))
        self.assertTrue(all(item["dataReady"] is False for item in body["research"]))
        self.assertEqual(body["executionMode"], "research")
        self.assertEqual(body["dataChecks"], degraded["dataChecks"])
        with LegacyResearchServer() as legacy:
            legacy_status, legacy_body = legacy.research(degraded)
        self.assertEqual(legacy_status, 200)
        for key in LEGACY_KEYS:
            assert_matches(self, body[key], legacy_body[key], key)

    def test_stale_funding_rate_cannot_produce_a_directional_signal(self):
        stale = copy.deepcopy(self.payload)
        stale["funding"]["stale"] = True
        with diagnostics(True):
            response = self.client.post(DIAGNOSTICS_PATH, json=stale,
                                        headers=DIAGNOSTICS_HEADERS)
        self.assertEqual(response.status_code, 200, response.text)
        funding = next(item for item in response.json()["research"] if item["id"] == "funding")
        self.assertEqual(funding["signal"], "unavailable")
        self.assertFalse(funding["dataReady"])


class ResearchV12RejectionTests(unittest.TestCase):
    client = TestClient(app)

    @classmethod
    def setUpClass(cls):
        _, cls.payload = load_fixture()

    def setUp(self):
        app.state.api_settings = None
        app.state.diagnostics_settings = None

    def post(self, payload: dict):
        with diagnostics(True):
            return self.client.post(DIAGNOSTICS_PATH, json=payload, headers=DIAGNOSTICS_HEADERS)

    def test_missing_bar_is_rejected(self):
        short = copy.deepcopy(self.payload)
        short["candles"].pop(150)
        self.assertEqual(self.post(short).status_code, 422)

    def test_gap_in_candles_is_rejected(self):
        gapped = copy.deepcopy(self.payload)
        gapped["candles"][150]["datetime"] = gapped["candles"][149]["datetime"]
        self.assertEqual(self.post(gapped).status_code, 422)
        shifted = copy.deepcopy(self.payload)
        for index in range(150, len(shifted["candles"])):
            shifted["candles"][index]["datetime"] = (
                datetime.fromisoformat(shifted["candles"][index]["datetime"]) - timedelta(seconds=1)
            ).isoformat()
        self.assertEqual(self.post(shifted).status_code, 422)

    def test_subsecond_offsets_at_window_edges_and_middle_are_rejected(self):
        for index in (0, 150, -1):
            offset = copy.deepcopy(self.payload)
            for key in ("candles", "pairedCandles"):
                original = datetime.fromisoformat(offset[key][index]["datetime"])
                offset[key][index]["datetime"] = (original + timedelta(milliseconds=500)).isoformat()
            self.assertEqual(self.post(offset).status_code, 422, f"index {index}")
        main_only = copy.deepcopy(self.payload)
        original = datetime.fromisoformat(main_only["candles"][0]["datetime"])
        main_only["candles"][0]["datetime"] = (original + timedelta(milliseconds=500)).isoformat()
        self.assertEqual(self.post(main_only).status_code, 422)

    def test_pair_window_desync_is_rejected(self):
        half_second = copy.deepcopy(self.payload)
        paired = datetime.fromisoformat(half_second["pairedCandles"][150]["datetime"])
        half_second["pairedCandles"][150]["datetime"] = (
            paired + timedelta(milliseconds=500)
        ).isoformat()
        self.assertEqual(self.post(half_second).status_code, 422)
        one_bar = copy.deepcopy(self.payload)
        one_bar["pairedCandles"][150]["datetime"] = one_bar["pairedCandles"][151]["datetime"]
        self.assertEqual(self.post(one_bar).status_code, 422)

    def test_utc_offset_equivalent_timestamps_are_accepted(self):
        offset = timezone(timedelta(hours=5, minutes=30))
        equivalent = copy.deepcopy(self.payload)

        def convert(value: str) -> str:
            return datetime.fromisoformat(value).astimezone(offset).isoformat()

        equivalent["observedAt"] = convert(equivalent["observedAt"])
        for key in ("candles", "pairedCandles"):
            for candle in equivalent[key]:
                candle["datetime"] = convert(candle["datetime"])
        equivalent["orderFlow"]["windowEnd"] = convert(equivalent["orderFlow"]["windowEnd"])
        if equivalent["orderFlow"].get("updatedAt"):
            equivalent["orderFlow"]["updatedAt"] = convert(equivalent["orderFlow"]["updatedAt"])
        for point in equivalent["orderFlow"]["points"]:
            point["timestamp"] = convert(point["timestamp"])
        for key in ("datetime", "fundingTime", "nextFundingTime"):
            equivalent["funding"][key] = convert(equivalent["funding"][key])

        request = MarketStateRequest.model_validate(equivalent)
        self.assertEqual(request.to_payload(), self.payload)
        response = self.post(equivalent)
        self.assertEqual(response.status_code, 200, response.text)

    def test_observed_at_bar_boundaries_preserve_closed_bar_rule(self):
        close = datetime.fromisoformat(self.payload["candles"][-1]["datetime"]) + timedelta(hours=4)
        at_close = copy.deepcopy(self.payload)
        at_close["observedAt"] = close.isoformat()
        self.assertEqual(self.post(at_close).status_code, 200)
        before_close = copy.deepcopy(at_close)
        before_close["observedAt"] = (close - timedelta(microseconds=1)).isoformat()
        self.assertEqual(self.post(before_close).status_code, 422)
        next_close = copy.deepcopy(at_close)
        next_close["observedAt"] = (close + timedelta(hours=4)).isoformat()
        self.assertEqual(self.post(next_close).status_code, 422)

    def test_unclosed_candle_is_rejected(self):
        unclosed = copy.deepcopy(self.payload)
        unclosed["candles"][-1]["confirmed"] = False
        response = self.post(unclosed)
        self.assertEqual(response.status_code, 422)

    def test_stale_market_window_is_rejected(self):
        stale = copy.deepcopy(self.payload)
        observed = MarketStateRequest.model_validate(stale).observedAt
        stale["observedAt"] = (observed + timedelta(hours=4)).isoformat()
        self.assertEqual(self.post(stale).status_code, 422)

    def test_oversized_or_unknown_input_is_rejected(self):
        extra_candle = copy.deepcopy(self.payload)
        extra_candle["candles"].insert(0, copy.deepcopy(extra_candle["candles"][0]))
        self.assertEqual(self.post(extra_candle).status_code, 422)
        unknown_field = copy.deepcopy(self.payload)
        unknown_field["orderSide"] = "long"
        self.assertEqual(self.post(unknown_field).status_code, 422)
        wrong_instrument = copy.deepcopy(self.payload)
        wrong_instrument["instId"] = "ETH-USDT-SWAP"
        self.assertEqual(self.post(wrong_instrument).status_code, 422)
        wrong_bar = copy.deepcopy(self.payload)
        wrong_bar["bar"] = "15m"
        self.assertEqual(self.post(wrong_bar).status_code, 422)
        mismatched_flow = copy.deepcopy(self.payload)
        mismatched_flow["orderFlow"]["instId"] = "ETH-USDT-SWAP"
        self.assertEqual(self.post(mismatched_flow).status_code, 422)
        non_finite = copy.deepcopy(self.payload)
        non_finite["candles"][-1]["close"] = float("nan")
        with diagnostics(True):
            nan_response = self.client.post(DIAGNOSTICS_PATH,
                                            content=json.dumps(non_finite, allow_nan=True),
                                            headers={"Content-Type": "application/json",
                                                     **DIAGNOSTICS_HEADERS})
        self.assertEqual(nan_response.status_code, 422)
        negative_volume = copy.deepcopy(self.payload)
        negative_volume["orderFlow"]["points"][0]["buyVolume"] = -1
        self.assertEqual(self.post(negative_volume).status_code, 422)

    def test_validation_error_does_not_echo_request_body(self):
        sentinel = "DO-NOT-ECHO-422-INPUT"
        invalid = copy.deepcopy(self.payload)
        invalid["orderSide"] = sentinel
        response = self.post(invalid)
        self.assertEqual(response.status_code, 422)
        self.assertNotIn(sentinel, response.text)

    def test_legacy_endpoint_accepts_what_the_new_service_strengthens(self):
        """Document the deliberate hardening: 299 bars and unclosed tails."""
        short = copy.deepcopy(self.payload)
        short["candles"].pop(0)
        unclosed = copy.deepcopy(self.payload)
        unclosed["candles"][-1]["confirmed"] = False
        with LegacyResearchServer() as legacy:
            short_status, _ = legacy.research(short)
            unclosed_status, unclosed_body = legacy.research(unclosed)
        self.assertEqual(short_status, 200)
        self.assertEqual(unclosed_status, 200)
        # The legacy path silently drops the forming bar and computes on 299.
        self.assertEqual(len(unclosed_body["signals"]), 5)
        self.assertEqual(self.post(short).status_code, 422)
        self.assertEqual(self.post(unclosed).status_code, 422)


class ResearchV12ReleaseTemplateTests(unittest.TestCase):
    def test_container_and_release_healthchecks_use_readiness(self):
        dockerfile = (ROOT / "quant" / "Dockerfile.research-v12").read_text(encoding="utf-8")
        compose = (ROOT / "release" / "v12-20a" / "compose.release.yaml").read_text(encoding="utf-8")
        self.assertIn("/health/ready", dockerfile)
        self.assertNotIn("/health/live", dockerfile)
        self.assertIn("/health/ready", compose)
        self.assertNotIn("/health/live", compose)

    def test_release_template_matches_caps_and_keeps_diagnostics_closed(self):
        compose = (ROOT / "release" / "v12-20a" / "compose.release.yaml").read_text(encoding="utf-8")
        isolated = (ROOT / "release" / "v12-20a" / "compose.isolated.yaml").read_text(encoding="utf-8")
        self.assertIn('RESEARCH_REQUEST_MAX_BYTES: "${RESEARCH_REQUEST_MAX_BYTES:-524288}"', compose)
        self.assertIn('RESEARCH_V12_DIAGNOSTICS_ENABLED: "${RESEARCH_V12_DIAGNOSTICS_ENABLED:-false}"',
                      compose)
        self.assertNotIn("RESEARCH_V12_DIAGNOSTICS_TOKEN", compose)
        self.assertIn('RESEARCH_V12_DIAGNOSTICS_MAX_CONCURRENCY: '
                      '"${RESEARCH_V12_DIAGNOSTICS_MAX_CONCURRENCY:-1}"', compose)
        self.assertIn("internal: true", compose)
        self.assertNotIn("\n    ports:", compose)
        self.assertIn('127.0.0.1:${RESEARCH_V12_TEST_PORT', isolated)
        self.assertIn("RESEARCH_V12_DIAGNOSTICS_TOKEN:?Set RESEARCH_V12_DIAGNOSTICS_TOKEN", isolated)


if __name__ == "__main__":
    unittest.main()
