from datetime import datetime
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Event, Thread
from time import sleep
import unittest
from unittest.mock import ANY, patch
from urllib.request import Request, urlopen

from btc_monthly_review import CHINA, ReviewWorker, calendar_month, connections, publish, run_month
from llm_gateway import CONTRACT_VERSION, digest_config


CONTRACT_FIELDS = {
    "contractVersion", "serviceIdentity", "id", "action", "profileRevision", "model",
    "providerFormat", "configDigest", "instructions", "text", "maxTokens", "maxInputBytes",
    "timeoutSeconds", "requestId", "idempotencyKey",
}


def frozen_request(profile, action, *, instructions="fixture instructions", text="fixture text",
                   max_tokens=256, max_input_bytes=48000, timeout_seconds=15,
                   request_id="request-fixture", idempotency_key="idempotency-fixture"):
    config = "\n".join([
        CONTRACT_VERSION, action, profile["id"], profile["revision"], profile["model"],
        profile["format"], str(max_tokens), str(max_input_bytes), str(timeout_seconds),
    ])
    return {
        "contractVersion": CONTRACT_VERSION,
        "serviceIdentity": "coinscope-java-gateway",
        "id": profile["id"],
        "action": action,
        "profileRevision": profile["revision"],
        "model": profile["model"],
        "providerFormat": profile["format"],
        "configDigest": digest_config(config),
        "instructions": instructions,
        "text": text,
        "maxTokens": max_tokens,
        "maxInputBytes": max_input_bytes,
        "timeoutSeconds": timeout_seconds,
        "requestId": request_id,
        "idempotencyKey": idempotency_key,
    }


def save_profile(worker, directory, *, model="test-model"):
    saved = worker.save_connections({"action": "save", "profile": {
        "name": "Fixture", "format": "chat", "baseUrl": "https://provider.example.com/v1",
        "model": model, "apiKey": "fixture-key", "maxTokensField": "max_tokens",
    }})
    return saved["savedId"], connections(directory)["profiles"][saved["savedId"]]


class BtcMonthlyReviewTests(unittest.TestCase):
    @patch.dict("os.environ", {}, clear=True)
    @patch("btc_monthly_review.generate_notes")
    def test_settings_survive_restart_and_rotation_refreshes_cached_notes(self, generate_notes):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            month = calendar_month(datetime.now(CHINA))
            report = {"month": month, "fourHour": []}
            publish(directory / f"{month}.json", report)
            worker = ReviewWorker(directory, directory, None)
            generate_notes.side_effect = ["first notes", "new notes"]

            self.assertEqual(worker.save({"enabled": True, "model": "test-model", "apiKey": "first-key"}),
                             {"enabled": True, "model": "test-model", "hasKey": True})
            run_month(directory, directory, None)
            self.assertEqual(worker.report()["ai"]["text"], "first notes")
            run_month(directory, directory, None)
            generate_notes.assert_called_once_with(report, "first-key", "test-model", ANY)

            restarted = ReviewWorker(directory, directory, None)
            self.assertEqual(restarted.settings(), worker.settings())
            restarted.save({"enabled": True, "model": "test-model", "apiKey": "second-key"})
            self.assertEqual(restarted.report()["ai"]["phase"], "WAITING")
            run_month(directory, directory, None)
            generate_notes.assert_called_with(report, "second-key", "test-model", ANY)
            self.assertEqual(restarted.report()["ai"]["text"], "new notes")
            restarted.save({"enabled": False, "model": "test-model"})
            self.assertEqual(restarted.report()["ai"], {"phase": "DISABLED"})
            self.assertTrue(restarted.settings()["hasKey"])

    @patch.dict("os.environ", {"OPENAI_API_KEY": "deployment-key", "OPENAI_MODEL": "deployment-model"}, clear=True)
    def test_blank_key_preserves_existing_credentials_and_invalid_settings_are_rejected(self):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            self.assertEqual(worker.settings(), {"enabled": True, "model": "deployment-model", "hasKey": True})
            with self.assertRaises(ValueError):
                worker.save({"enabled": True, "model": "bad-model\nvalue", "apiKey": "test"})
            with self.assertRaises(ValueError):
                worker.save({"enabled": True, "model": "test-model", "apiKey": "bad\r\nkey"})
            self.assertEqual(worker.save({"enabled": True, "model": "another-model"}),
                             {"enabled": True, "model": "another-model", "hasKey": True})
            self.assertNotIn("deployment-key", (directory / "ai-settings.json").read_text())

    def test_manual_run_is_queued_once_and_report_matches_queue_state(self):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            self.assertTrue(worker.refresh())
            self.assertFalse(worker.refresh())
            self.assertEqual(worker.report()["state"]["phase"], "RUNNING")

    @patch("btc_monthly_review.complete_with_usage")
    def test_unified_frozen_contract_runs_test_analyze_and_monthly_review(self, provider):
        provider.side_effect = lambda profile, instructions, text, **kwargs: {
            "model": profile["model"], "text": f"{instructions}:{text}", "usage": None,
            "usageStatus": "MISSING", "providerRequestId": None,
        }
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            _, profile = save_profile(worker, directory)
            for action, max_tokens in (("TEST", 256), ("ANALYZE", 1200), ("MONTHLY_REVIEW", 1500)):
                with self.subTest(action=action):
                    request = frozen_request(
                        profile, action, instructions=f"{action}-instructions", text=f"{action}-text",
                        max_tokens=max_tokens, request_id=f"request-{action.lower()}",
                        idempotency_key=f"idempotency-{action.lower()}",
                    )
                    self.assertEqual(set(request), CONTRACT_FIELDS)
                    result = worker.complete(request)
                    self.assertEqual(result["text"], f"{action}-instructions:{action}-text")
                    call = provider.call_args
                    self.assertEqual(call.args[0], profile)
                    self.assertEqual(call.args[1], f"{action}-instructions")
                    self.assertEqual(call.args[2], f"{action}-text")
                    self.assertEqual(call.kwargs,
                                     {"max_tokens": max_tokens, "timeout": 15,
                                      "request_id": f"idempotency-{action.lower()}"})
            self.assertEqual(provider.call_count, 3)

    @patch("btc_monthly_review.complete_with_usage")
    def test_frozen_revision_model_digest_and_old_revision_reject_before_provider(self, provider):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            saved_id, profile = save_profile(worker, directory)
            valid = frozen_request(profile, "ANALYZE")
            for field, value, message in (
                ("profileRevision", "stale-revision", "profileRevision"),
                ("model", "different-model", "model"),
                ("configDigest", "0" * 64, "摘要"),
            ):
                with self.subTest(field=field):
                    with self.assertRaisesRegex(ValueError, message):
                        worker.complete(valid | {field: value})
            provider.assert_not_called()

            updated = worker.save_connections({"action": "save", "profile": {
                "id": saved_id, "name": "Fixture", "format": "chat", "model": "new-model",
                "baseUrl": "https://provider.example.com/v1", "maxTokensField": "max_tokens",
            }})
            current = connections(directory)["profiles"][updated["savedId"]]
            self.assertNotEqual(current["revision"], profile["revision"])
            with self.assertRaisesRegex(ValueError, "profileRevision"):
                worker.complete(valid)
            provider.assert_not_called()

    def test_inflight_call_keeps_frozen_profile_during_concurrent_config_change(self):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            saved_id, profile = save_profile(worker, directory)
            request = frozen_request(profile, "TEST")
            entered, release = Event(), Event()
            captured = {}
            outcome = {}

            def complete(selected, instructions, text, **kwargs):
                captured["profile"] = dict(selected)
                entered.set()
                if not release.wait(3):
                    raise TimeoutError("test did not release provider")
                return {
                    "model": selected["model"], "text": "old-config-answer", "usage": None,
                    "usageStatus": "MISSING", "providerRequestId": None,
                }

            def invoke():
                try:
                    outcome["response"] = worker.complete(request)
                except BaseException as error:
                    outcome["error"] = error

            with patch("btc_monthly_review.complete_with_usage", side_effect=complete):
                thread = Thread(target=invoke)
                thread.start()
                try:
                    self.assertTrue(entered.wait(3))
                    worker.save_connections({"action": "save", "profile": {
                        "id": saved_id, "name": "Fixture", "format": "chat", "model": "new-model",
                        "baseUrl": "https://provider.example.com/v1", "maxTokensField": "max_tokens",
                    }})
                    current = connections(directory)["profiles"][saved_id]
                    self.assertEqual(current["model"], "new-model")
                    self.assertNotEqual(current["revision"], profile["revision"])
                finally:
                    release.set()
                    thread.join(timeout=3)
            self.assertFalse(thread.is_alive())
            self.assertNotIn("error", outcome)
            self.assertEqual(outcome["response"]["text"], "old-config-answer")
            self.assertEqual(captured["profile"]["model"], profile["model"])
            self.assertEqual(captured["profile"]["revision"], profile["revision"])

    def test_contract_and_reconcile_http_endpoints_require_and_preserve_contract_identity(self):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        script = (
            "from pathlib import Path\n"
            "import sys\n"
            "import btc_monthly_review as service\n"
            "service.run_month = lambda *args, **kwargs: {}\n"
            "service.serve(Path(sys.argv[1]), Path(sys.argv[1]), None, int(sys.argv[2]))\n"
        )
        token = "fixture-service-token"
        environment = os.environ.copy()
        environment["COINSCOPE_AI_GATEWAY_TOKEN"] = token
        environment["PYTHONPATH"] = str(Path(__file__).resolve().parents[1])
        with TemporaryDirectory() as temporary:
            process = subprocess.Popen(
                [sys.executable, "-B", "-c", script, temporary, str(port)],
                cwd=Path(__file__).resolve().parents[2], env=environment,
                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            origin = f"http://127.0.0.1:{port}"
            try:
                ready = False
                for _ in range(80):
                    if process.poll() is not None:
                        break
                    try:
                        with urlopen(origin + "/health", timeout=0.25) as response:
                            ready = response.status == 200
                        if ready:
                            break
                    except OSError:
                        sleep(0.05)
                self.assertTrue(ready, "monthly review test server did not become ready")

                def post(path, payload):
                    request = Request(
                        origin + path, data=json.dumps(payload).encode("utf-8"), method="POST",
                        headers={
                            "Content-Type": "application/json", "Accept": "application/json",
                            "X-CoinScope-Internal-Token": token,
                        },
                    )
                    with urlopen(request, timeout=3) as response:
                        self.assertEqual(response.status, 200)
                        self.assertEqual(response.headers.get("Cache-Control"), "no-store")
                        return json.loads(response.read())

                self.assertEqual(post("/llm/contract", {}), {
                    "contractVersion": CONTRACT_VERSION,
                    "serviceIdentity": "coinscope-java-gateway",
                    "actions": ["TEST", "ANALYZE", "MONTHLY_REVIEW"],
                    "usageFields": ["inputTokens", "outputTokens", "totalTokens"],
                    "maxInputBytes": 48000,
                    "maxTokens": 2000,
                    "minTimeoutSeconds": 1,
                    "maxTimeoutSeconds": 59,
                })
                reconciled = post("/llm/reconcile", {
                    "contractVersion": CONTRACT_VERSION,
                    "requestId": "request-fixture",
                    "idempotencyKey": "idempotency-fixture",
                })
                self.assertEqual(reconciled["requestId"], "request-fixture")
                self.assertEqual(reconciled["providerOutcome"], "UNKNOWN")
                self.assertIn("requestId", reconciled["reason"])
            finally:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=5)
                if process.stderr is not None:
                    process.stderr.close()
