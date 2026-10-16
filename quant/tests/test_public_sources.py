from datetime import datetime, timezone
import unittest
from unittest.mock import patch, Mock
from types import SimpleNamespace
from concurrent.futures import TimeoutError as FutureTimeout

import requests

from public_sources import collect_public_source, MAX_BODY_BYTES, PublicSourceError, SOURCE_URLS


class Response:
    def __init__(self, status=200, headers=None, chunks=None):
        self.status_code = status
        self.headers = {"Content-Type": "text/html; charset=utf-8"} if headers is None else headers
        self.chunks = ["<h1>真实来源</h1>".encode("utf-8")] if chunks is None else chunks
        self.closed = False

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.closed = True

    def iter_content(self, chunk_size):
        yield from self.chunks


class PublicSourcesTests(unittest.TestCase):
    def test_only_fixed_urls_are_read_with_standard_request_and_fresh_observation(self):
        for source, url in SOURCE_URLS.items():
            with self.subTest(source=source):
                response = Response()
                before = datetime.now(timezone.utc)
                with patch("public_sources.requests.get", return_value=response) as get:
                    result = collect_public_source(source)
                get.assert_called_once_with(url, timeout=(5, 12), stream=True, allow_redirects=False)
                self.assertEqual(result["source"], source)
                self.assertEqual(result["sourceUrl"], url)
                self.assertEqual(result["html"], "<h1>真实来源</h1>")
                self.assertGreaterEqual(datetime.fromisoformat(result["observedAt"]), before)
                self.assertLessEqual(datetime.fromisoformat(result["observedAt"]), datetime.now(timezone.utc))
                self.assertTrue(response.closed)

    def test_arbitrary_urls_encoded_paths_queries_and_unknown_sources_do_not_make_requests(self):
        with patch("public_sources.requests.get") as get:
            for source in ("https://example.com", "../coinalyze-liquidations", "coinalyze-liquidations?url=https://example.com",
                           "%63oinalyze-liquidations", "unknown", ""):
                with self.assertRaises(KeyError):
                    collect_public_source(source)
            get.assert_not_called()

    def test_source_restrictions_redirects_and_network_failures_never_become_numbers(self):
        for status in (301, 302, 403, 429, 500):
            response = Response(status=status)
            with patch("public_sources.requests.get", return_value=response):
                with self.assertRaises(PublicSourceError):
                    collect_public_source("coinalyze-liquidations")
            self.assertTrue(response.closed)
        with patch("public_sources.requests.get", side_effect=requests.ReadTimeout("upstream secret body")):
            with self.assertRaises(PublicSourceError) as error:
                collect_public_source("askthetape-elr")
            self.assertEqual(str(error.exception), "")

    def test_wrong_mime_oversized_declared_or_streamed_empty_and_invalid_utf8_bodies_are_rejected(self):
        responses = (Response(headers={"Content-Type": "application/json"}),
                     Response(headers={"Content-Type": "text/html", "Content-Length": str(MAX_BODY_BYTES + 1)}),
                     Response(headers={"Content-Type": "text/html", "Content-Length": "invalid"}),
                     Response(chunks=[b"a" * MAX_BODY_BYTES, b"b"]), Response(chunks=[]), Response(chunks=[b"\xff"]))
        for response in responses:
            with self.subTest(response=response), patch("public_sources.requests.get", return_value=response):
                with self.assertRaises(PublicSourceError):
                    collect_public_source("coinalyze-liquidations")
            self.assertTrue(response.closed)

    def test_deadline_applies_to_headers_and_slow_stream_and_never_accepts_partial_html(self):
        for ticks, chunks in (([100, 112], [b"headers arrived late"]), ([100, 101, 102, 112], [b"first", b"last"])):
            response = Response(chunks=chunks)
            with patch("public_sources.requests.get", return_value=response), patch("public_sources.time.monotonic", side_effect=ticks):
                with self.assertRaises(PublicSourceError):
                    collect_public_source("askthetape-elr")
            self.assertTrue(response.closed)

    def test_no_cache_a_second_request_reads_the_source_again(self):
        with patch("public_sources.requests.get", side_effect=[Response(chunks=[b"first"]), Response(chunks=[b"second"])]) as get:
            self.assertEqual(collect_public_source("coinalyze-liquidations")["html"], "first")
            self.assertEqual(collect_public_source("coinalyze-liquidations")["html"], "second")
            self.assertEqual(get.call_count, 2)

    def test_collection_is_bounded_and_slots_are_released_after_upstream_failure(self):
        with patch("public_sources.COLLECTION_SLOTS") as slots, patch("public_sources.requests.get") as get:
            slots.acquire.return_value = False
            with self.assertRaises(PublicSourceError):
                collect_public_source("coinalyze-liquidations")
            get.assert_not_called()
            slots.release.assert_not_called()
            slots.acquire.return_value = True
            get.side_effect = requests.ReadTimeout()
            with self.assertRaises(PublicSourceError):
                collect_public_source("coinalyze-liquidations")
            slots.release.assert_called_once()

    def test_hard_deadline_discards_a_late_result_and_keeps_running_work_bounded(self):
        with patch("public_sources.COLLECTION_EXECUTOR") as executor, patch("public_sources.COLLECTION_SLOTS") as slots:
            slots.acquire.return_value = True
            pending = executor.submit.return_value
            pending.result.side_effect = FutureTimeout()
            pending.cancel.return_value = False
            with self.assertRaises(PublicSourceError):
                collect_public_source("coinalyze-liquidations")
            pending.result.assert_called_once_with(timeout=12)
            pending.cancel.assert_called_once()
            slots.release.assert_not_called()

    def test_server_route_is_read_only_and_source_errors_are_sanitized(self):
        from server import Handler
        handler = SimpleNamespace(path="/public-market-source/coinalyze-liquidations", reply=Mock())
        with patch("server.collect_public_source", return_value={"source": "coinalyze-liquidations"}) as collect, patch("server.LIVE") as live:
            Handler.do_GET(handler)
            collect.assert_called_once_with("coinalyze-liquidations")
            handler.reply.assert_called_once_with(200, {"source": "coinalyze-liquidations"})
            self.assertEqual(live.mock_calls, [])
        handler.reply.reset_mock()
        with patch("server.collect_public_source", side_effect=PublicSourceError("private upstream HTML")):
            Handler.do_GET(handler)
            status, body = handler.reply.call_args.args
            self.assertEqual(status, 502)
            self.assertNotIn("private", str(body))
        handler.reply.reset_mock()
        with patch("server.collect_public_source", side_effect=KeyError()):
            Handler.do_GET(handler)
            self.assertEqual(handler.reply.call_args.args[0], 404)
        handler.reply.reset_mock()
        with patch("server.LIVE") as live:
            Handler.do_POST(handler)
            self.assertEqual(handler.reply.call_args.args[0], 404)
            self.assertEqual(live.mock_calls, [])
