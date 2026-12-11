from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit

from btc_monthly_review import CHINA, ReviewWorker, calendar_month, publish, run_month
from llm_gateway import ProviderError, complete, fetch_models, public_state, update_state


class LlmGatewayTests(unittest.TestCase):
    def test_profile_keeps_private_key_and_requires_rotation_when_endpoint_changes(self):
        state = {}
        profile = {"name": "DeepSeek 研究", "format": "chat", "model": "provider/model", "apiKey": "test-secret",
                   "baseUrl": "https://api.example.com/v1/chat/completions"}
        profile_id = update_state(state, {"action": "save", "profile": profile})
        first = public_state(state)["profiles"][0]
        self.assertEqual(first["baseUrl"], "https://api.example.com/v1")
        self.assertTrue(first["hasKey"])
        self.assertNotIn("test-secret", json.dumps(public_state(state)))

        replacement = dict(first, model="new-model", baseUrl="https://other.example.com/v1")
        replacement.pop("hasKey")
        with self.assertRaisesRegex(ValueError, "重新填写"):
            update_state(state, {"action": "save", "profile": replacement})
        update_state(state, {"action": "default", "id": profile_id})
        with self.assertRaisesRegex(ValueError, "切换默认"):
            update_state(state, {"action": "delete", "id": profile_id})
        update_state(state, {"action": "default", "id": None})
        update_state(state, {"action": "delete", "id": profile_id})
        self.assertEqual(public_state(state)["profiles"], [])

    @patch.dict("os.environ", {}, clear=True)
    @patch("llm_gateway.socket.getaddrinfo", return_value=[(2, 1, 6, "", ("127.0.0.1", 443))])
    def test_private_dns_result_is_blocked_without_allowlist(self, dns):
        profile = {"format": "responses", "model": "test", "baseUrl": "https://proxy.example.com/v1", "key": "fake"}
        with self.assertRaisesRegex(ProviderError, "私有或保留地址"):
            complete(profile, "system", "user")
        dns.assert_called_once()

    def test_three_protocols_over_http_fixture_and_redirects_not_followed(self):
        requests = []
        model_requests = []

        class Endpoint(BaseHTTPRequestHandler):
            def do_GET(self):
                url = urlsplit(self.path)
                model_requests.append((url.path, parse_qs(url.query), self.headers))
                if url.path != "/v1/models":
                    self.send_error(404)
                    return
                if self.headers.get("x-api-key") and not url.query.endswith("after_id=claude-first"):
                    self.answer({"data": [{"id": "claude-first"}], "last_id": "claude-first", "has_more": True})
                    return
                self.answer({"data": [{"id": "claude-last"}]} if url.query else
                            {"data": [{"id": "vendor/model"}, {"id": "vendor/model"}, {"id": "test-key"}, {"id": None}]})

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                requests.append((self.path, body, self.headers))
                specification = {
                    "/v1/responses": {"output": [{"type": "message", "content": [{"type": "output_text", "text": "ready test-key"}]}]},
                    "/v1/chat/completions": {"choices": [{"message": {"content": "ready test-key"}}]},
                    "/v1/messages": {"content": [{"type": "text", "text": "ready test-key"}]},
                }
                if self.path.startswith("/redirect/"):
                    self.send_response(307)
                    self.send_header("Location", "/v1/responses")
                    self.end_headers()
                    return
                self.answer(specification[self.path])

            def answer(self, value):
                answer = json.dumps(value).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(answer)))
                self.end_headers()
                self.wfile.write(answer)

            def log_message(self, *_):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), Endpoint) as server:
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            origin = f"http://127.0.0.1:{server.server_port}"
            try:
                with patch.dict("os.environ", {"COINSCOPE_LLM_PRIVATE_ORIGINS": origin}, clear=True):
                    profile = {"baseUrl": origin + "/v1", "model": "test", "key": "test-key",
                               "maxTokensField": "max_completion_tokens"}
                    for format_id in ("responses", "chat", "anthropic"):
                        answer = complete(dict(profile, format=format_id), "system", "question", max_tokens=256)
                        self.assertEqual(answer, "ready [密钥已隐藏]")
                    with self.assertRaisesRegex(ProviderError, "307"):
                        complete(dict(profile, format="responses", baseUrl=origin + "/redirect"), "system", "question")
                    self.assertEqual(len(requests), 4)
                    self.assertEqual(requests[0][1]["max_output_tokens"], 256)
                    self.assertEqual(requests[1][1]["max_completion_tokens"], 256)
                    self.assertEqual(requests[2][1]["max_tokens"], 256)
                    self.assertEqual(requests[2][2]["x-api-key"], "test-key")
                    self.assertIsNone(requests[2][2]["Authorization"])

                    self.assertEqual(fetch_models(dict(profile, format="chat")),
                                     {"models": ["vendor/model"], "truncated": False})
                    self.assertEqual(fetch_models(dict(profile, format="anthropic")),
                                     {"models": ["claude-first", "claude-last"], "truncated": False})
                    self.assertEqual(model_requests[0][2]["Authorization"], "Bearer test-key")
                    self.assertEqual(model_requests[2][1]["after_id"], ["claude-first"])
                    with self.assertRaisesRegex(ProviderError, "不提供模型列表"):
                        fetch_models(dict(profile, format="responses", baseUrl=origin + "/missing"))
            finally:
                server.shutdown()
                thread.join(timeout=2)

    @patch("btc_monthly_review.fetch_models", return_value={"models": ["provider/model"], "truncated": False})
    def test_lookup_uses_draft_or_saved_key_and_does_not_persist_changes(self, discover):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            draft = {"format": "chat", "baseUrl": "https://api.example.com/v1", "apiKey": "fixture-key"}
            self.assertEqual(worker.list_models(draft)["models"], ["provider/model"])
            self.assertFalse((directory / "llm-connections.json").exists())
            self.assertEqual(discover.call_args.args[0]["key"], "fixture-key")
            saved_id = worker.save_connections({"action": "save", "profile":
                dict(draft, name="Fixture", model="provider/model")})["savedId"]
            stored = (directory / "llm-connections.json").read_bytes()
            worker.list_models({"id": saved_id, "format": "chat", "baseUrl": draft["baseUrl"]})
            self.assertEqual(discover.call_args.args[0]["key"], "fixture-key")
            with self.assertRaisesRegex(ValueError, "重新填写"):
                worker.list_models({"id": saved_id, "format": "chat", "baseUrl": "https://other.example.com"})
            self.assertEqual(discover.call_count, 2)
            self.assertEqual((directory / "llm-connections.json").read_bytes(), stored)

    @patch("llm_gateway.send")
    def test_model_studio_uses_same_workspace_native_catalog_with_pagination(self, send):
        host = "ws-fixture.cn-beijing.maas.aliyuncs.com"
        profile = {"format": "chat", "baseUrl": f"https://{host}/compatible-mode/v1", "key": "fixture-key"}
        send.side_effect = [
            (200, json.dumps({"success": True, "output": {
                "total": 2, "page_no": number, "page_size": 1, "models": [{"model": model}],
            }}).encode()) for number, model in enumerate(("qwen-z", "qwen-a"), start=1)
        ]
        self.assertEqual(fetch_models(profile), {"models": ["qwen-a", "qwen-z"], "truncated": False})
        for number, call in enumerate(send.call_args_list, start=1):
            url, payload, headers, _ = call.args
            self.assertEqual(url.hostname, host)
            self.assertEqual(url.path, "/api/v1/models")
            self.assertEqual(parse_qs(url.query)["page_no"], [str(number)])
            self.assertEqual(headers["Authorization"], "Bearer fixture-key")
            self.assertIsNone(payload)

    @patch("llm_gateway.send", return_value=(200, b'{"data":[{"id":"some-model"}]}'))
    def test_model_studio_path_is_not_rewritten_on_other_hosts(self, send):
        profile = {"format": "chat", "baseUrl": "https://ws-other.cn-beijing.maas.aliyuncs.com.example.org/compatible-mode/v1",
                   "key": "fixture-key"}
        self.assertEqual(fetch_models(profile)["models"], ["some-model"])
        self.assertEqual(send.call_args.args[0].path, "/compatible-mode/v1/models")

    @patch.dict("os.environ", {}, clear=True)
    @patch("btc_monthly_review.complete", return_value="test analysis")
    def test_monthly_review_uses_default_connection_and_switches_back(self, call_model):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            month = calendar_month(datetime.now(CHINA))
            publish(directory / f"{month}.json", {"month": month, "fourHour": []})
            settings = worker.save_connections({"action": "save", "profile": {
                "name": "Fixture", "format": "chat", "baseUrl": "https://provider.example.com/v1",
                "model": "test-model", "apiKey": "only-fixture",
            }})
            worker.save_connections({"action": "default", "id": settings["savedId"]})
            self.assertTrue(worker.wake.is_set())
            run_month(directory, directory, None)
            self.assertTrue(worker.report()["usesSharedAi"])
            self.assertEqual(worker.report()["ai"]["text"], "test analysis")
            self.assertEqual(call_model.call_args.args[0]["model"], "test-model")
            worker.save_connections({"action": "default", "id": None})
            self.assertFalse(worker.report()["usesSharedAi"])
            self.assertEqual(worker.report()["ai"]["phase"], "NOT_CONFIGURED")

    @patch("btc_monthly_review.complete", return_value="analysis")
    def test_module_snapshot_uses_selected_profile(self, complete_mock):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            profile = worker.save_connections({"action": "save", "profile": {
                "name":"Context", "format":"chat", "model":"test-model", "apiKey":"only-fixture",
                "baseUrl":"https://provider.example.com/v1"}})
            request = {"id":profile["savedId"], "question":"分析", "context":{"modules":{"ticker":{"last":123}}}}
            self.assertEqual(worker.analyze(request)["text"], "analysis")
            self.assertEqual(json.loads(complete_mock.call_args.args[2])["snapshot"],request["context"])
            with self.assertRaises(ValueError):
                worker.analyze(dict(request,question=""))
            complete_mock.assert_called_once()
