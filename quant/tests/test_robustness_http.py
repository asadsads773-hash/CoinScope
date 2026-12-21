"""Exercise the real internal HTTP route without an exchange or live runtime."""
from http.client import RemoteDisconnected
from socket import SHUT_WR, create_connection
from threading import Event, Thread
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
        cls.http = server.QuantHttpServer(("127.0.0.1", 0), QuietHandler)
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

    def test_incomplete_body_is_rejected_without_invoking_strategy(self):
        with patch.object(server, "LIVE") as live, create_connection(self.http.server_address, timeout=3) as client:
            client.sendall(b"POST /live/start HTTP/1.0\r\nContent-Length: 3\r\n\r\n{}")
            client.shutdown(SHUT_WR)
            with client.makefile("rb") as response:
                self.assertIn(b" 400 ", response.readline())
            live.start.assert_not_called()

    def test_internal_routes_require_service_token_when_configured(self):
        with patch.object(server, "SERVICE_TOKEN", "test-token"):
            with self.assertRaises(HTTPError) as failure:
                urlopen(f"http://127.0.0.1:{self.http.server_port}/templates", timeout=3)
            self.assertEqual(failure.exception.code, 401)
            request = Request(
                f"http://127.0.0.1:{self.http.server_port}/templates",
                headers={"X-Quant-Service-Token": "test-token"},
            )
            with urlopen(request, timeout=3) as response:
                self.assertEqual(response.status, 200)

    def test_connection_cap_releases_slot_after_request_finishes(self):
        entered, resume, finished = Event(), Event(), Event()

        class HeldHandler(QuietHandler):
            def do_GET(self):
                entered.set()
                resume.wait(5)
                self.reply(200, {"ok": True})

        class SignalServer(server.QuantHttpServer):
            def process_request_thread(self, request, address):
                super().process_request_thread(request, address)
                finished.set()

        with SignalServer(("127.0.0.1", 0), HeldHandler, max_connections=1) as http:
            serving = Thread(target=http.serve_forever, daemon=True)
            serving.start()
            try:
                with create_connection(http.server_address, timeout=3) as first:
                    first.sendall(b"GET /health HTTP/1.0\r\n\r\n")
                    self.assertTrue(entered.wait(3))
                    url = f"http://127.0.0.1:{http.server_port}/health"
                    # Windows may report WSAECONNABORTED when the full server closes this socket.
                    with self.assertRaises((RemoteDisconnected, ConnectionResetError, ConnectionAbortedError)):
                        urlopen(url, timeout=3)
                    resume.set()
                    with first.makefile("rb") as response:
                        self.assertIn(b" 200 ", response.readline())
                self.assertTrue(finished.wait(3))
                with urlopen(url, timeout=3) as response:
                    self.assertEqual(json.load(response), {"ok": True})
            finally:
                resume.set()
                http.shutdown()
                serving.join(timeout=3)


if __name__ == "__main__":
    unittest.main()
