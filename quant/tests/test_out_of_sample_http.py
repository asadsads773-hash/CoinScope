"""Exercise the real local quant HTTP route without account or execution access."""
import copy
from threading import Thread
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import json
import unittest
from unittest.mock import patch

import server
from out_of_sample import run_out_of_sample
from test_out_of_sample import INSTRUMENT, development_payload, fixture, holdout_payload


class QuietHandler(server.Handler):
    def log_message(self, *_):
        pass


class OutOfSampleHttpTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.http = server.QuantHttpServer(("127.0.0.1", 0), QuietHandler)
        cls.thread = Thread(target=cls.http.serve_forever, daemon=True)
        cls.thread.start()
        cls.url = f"http://127.0.0.1:{cls.http.server_port}/robustness/oos"

    @classmethod
    def tearDownClass(cls):
        cls.http.shutdown()
        cls.http.server_close()
        cls.thread.join(timeout=3)

    def post(self, value):
        request = Request(self.url, json.dumps(value).encode(),
                          {"Content-Type": "application/json"})
        try:
            response = urlopen(request, timeout=20)
        except HTTPError as error:
            response = error
        with response:
            return response.status, json.load(response)

    def test_real_route_runs_locked_development_and_keeps_holdout_sealed(self):
        raw, plan = fixture()
        value = development_payload(raw, plan)
        with patch.object(server, "LIVE") as live:
            status, report = self.post(value)
            self.assertEqual(status, 200)
            self.assertEqual(report["status"], "READY_FOR_HOLDOUT")
            self.assertEqual(report["planDigest"], plan["planDigest"])
            self.assertEqual(report["holdout"]["state"], "SEALED")
            self.assertIsNone(report["holdout"]["result"])
            self.assertEqual(len(report["folds"]), 2)
            self.assertEqual(len(report["inputDigest"]), 64)
            live.start.assert_not_called()
            live.perform.assert_not_called()

    def test_invalid_plan_is_400_and_busy_route_is_bounded(self):
        raw, plan = fixture()
        value = development_payload(raw, plan)
        value["planDigest"] = "0" * 64
        status, report = self.post(value)
        self.assertEqual(status, 400)
        self.assertIn("摘要", report["detail"])
        server.BUSY.acquire()
        try:
            status, report = self.post(development_payload(raw, plan))
            self.assertEqual(status, 429)
            self.assertIn("正在运行", report["detail"])
        finally:
            server.BUSY.release()

    def test_spec_change_on_holdout_returns_needs_plan_rebuild(self):
        raw, plan = fixture()
        development = run_out_of_sample(development_payload(raw, plan))
        changed = copy.deepcopy(INSTRUMENT)
        changed["ctVal"] = .02
        status, report = self.post(holdout_payload(raw, plan, development, instrument=changed))
        self.assertEqual(status, 422)
        self.assertEqual(report["errorCode"], "NEEDS_PLAN_REBUILD")
        self.assertIn("需要重建方案", report["detail"])


if __name__ == "__main__":
    unittest.main()
