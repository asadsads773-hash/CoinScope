"""Exercise the real local HTTP route without any exchange or live runtime."""
import json
from socket import create_connection
from threading import Thread
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import unittest

import server
from test_robustness import payload


class QuietHandler(server.Handler):
    def log_message(self, *_):
        pass


class CompetitionHttpTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.http = server.QuantHttpServer(("127.0.0.1", 0), QuietHandler)
        cls.thread = Thread(target=cls.http.serve_forever, daemon=True)
        cls.thread.start()
        cls.base = f"http://127.0.0.1:{cls.http.server_port}"

    @classmethod
    def tearDownClass(cls):
        cls.http.shutdown()
        cls.http.server_close()
        cls.thread.join(timeout=3)

    def post(self, path, value):
        request = Request(self.base + path, json.dumps(value).encode(), {"Content-Type": "application/json"})
        try:
            response = urlopen(request, timeout=120)
        except HTTPError as error:
            response = error
        with response:
            return response.status, json.load(response)

    def test_real_competition_route_is_research_only_and_never_invokes_live(self):
        source = payload(510, bar="15m")
        source.update(
            baselineId="double-ma",
            risk={"minClosedTrades": 0, "minTradingDays": 0, "maxDrawdownPercent": 100},
            cases=[
                {"templateId": "double-ma", "parameters": {"fast_window": 12, "slow_window": 34}},
                {"templateId": "ema-cross", "parameters": {"fast_window": 8, "slow_window": 23}},
            ],
        )
        with patch.object(server, "LIVE") as live:
            status, report = self.post("/competition", source)
            self.assertEqual(status, 200)
            self.assertEqual(report["taskType"], "STRATEGY_COMPETITION")
            self.assertEqual(report["executionMode"], "research")
            self.assertFalse(report["capital"]["merged"])
            self.assertFalse(report["paperFillsConfirmedByExchange"])
            self.assertEqual(report["selection"]["window"], "ORDINARY_REPLAY_COMPARISON")
            self.assertFalse(report["selection"]["holdoutUsedForComparison"])
            self.assertTrue(report["ordinaryReplayOnly"])
            self.assertIsNone(report["champion"])
            self.assertIsNone(report["candidateRecord"])
            self.assertTrue(report["noQualifiedStrategy"])
            self.assertTrue(report["budget"]["limited"])
            self.assertEqual(report["baselineId"], "double-ma")
            live.start.assert_not_called()
            live.perform.assert_not_called()

    def test_missing_baseline_is_bounded_422_with_error_code(self):
        source = payload(510, bar="15m")
        source.update(
            baselineId="absent",
            cases=[
                {"templateId": "double-ma", "parameters": {}},
                {"templateId": "ema-cross", "parameters": {}},
            ],
        )
        status, body = self.post("/competition", source)
        self.assertEqual(status, 422)
        self.assertEqual(body["errorCode"], "BASELINE_MISSING")

    def test_oversized_declared_body_is_rejected_before_json_parse(self):
        with create_connection(self.http.server_address, timeout=3) as client:
            client.sendall(b"POST /competition HTTP/1.0\r\nContent-Length: 99999999\r\n\r\n")
            with client.makefile("rb") as response:
                self.assertIn(b" 400 ", response.readline())

    def test_health_route_remains_up(self):
        with create_connection(self.http.server_address, timeout=3) as client:
            client.sendall(b"GET /health HTTP/1.0\r\n\r\n")
            with client.makefile("rb") as response:
                self.assertIn(b" 200 ", response.readline())


if __name__ == "__main__":
    unittest.main()
