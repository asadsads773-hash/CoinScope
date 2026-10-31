"""Exercise the real internal HTTP route without an exchange or live runtime."""
from http.server import ThreadingHTTPServer
from threading import Thread
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import json
import unittest
from unittest.mock import patch

import server
from test_robustness import payload


class QuietHandler(server.Handler):
    def log_message(self, *_):
        pass


class RobustnessHttpTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.http = ThreadingHTTPServer(("127.0.0.1", 0), QuietHandler)
        cls.thread = Thread(target=cls.http.serve_forever, daemon=True)
        cls.thread.start()
        cls.url = f"http://127.0.0.1:{cls.http.server_port}/robustness"

    @classmethod
    def tearDownClass(cls):
        cls.http.shutdown()
        cls.http.server_close()
        cls.thread.join(timeout=3)

    def post(self, value):
        request = Request(self.url, json.dumps(value).encode(), {"Content-Type": "application/json"})
        try:
            response = urlopen(request, timeout=10)
        except HTTPError as error:
            response = error
        with response:
            return response.status, json.load(response)

    def test_real_route_returns_report_and_never_invokes_live(self):
        with patch.object(server, "LIVE") as live:
            status, report = self.post(payload(600))
            self.assertEqual(status, 200)
            self.assertEqual(report["instId"], "BTC-USDT-SWAP")
            self.assertEqual(len(report["segments"]), 3)
            self.assertEqual(len(report["inputDigest"]), 64)
            live.start.assert_not_called()
            live.perform.assert_not_called()

    def test_invalid_request_is_400_and_busy_is_bounded(self):
        status, report = self.post(dict(payload(600), rate=0))
        self.assertEqual(status, 400)
        self.assertIn("手续费", report["detail"])
        server.BUSY.acquire()
        try:
            self.assertEqual(self.post(payload(600))[0], 429)
        finally:
            server.BUSY.release()


if __name__ == "__main__":
    unittest.main()
