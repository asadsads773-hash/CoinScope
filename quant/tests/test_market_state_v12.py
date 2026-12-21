"""V12 item 21 four-market state tests over local frozen fixtures.

These tests never reach the network. BTC uses the frozen 20A public snapshot;
XAU, QQQ and SPY reuse its closed timestamp grid with deterministic price shapes
so each market exercises a different state while the legacy run_research path
remains the numerical authority.
"""
from __future__ import annotations

import copy
from datetime import datetime, timedelta, timezone
import json
import math
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
QUANT = ROOT / "quant"
RUNTIME = ROOT / "integrations" / "vnpy-cta" / "runtime"
for candidate in (RUNTIME, QUANT):
    if str(candidate) not in sys.path:
        sys.path.insert(0, str(candidate))

from research import run_research
from research_v12 import ALGORITHM_VERSION, MARKET_STATE_VERSION, TASK_TYPE
from research_v12.compute import LEGACY_RESPONSE_KEYS, compute_market_state, digest
from research_v12.jobs import ResearchJobService
from research_v12.market_state import QUALITY_KEYS, derive_market_state
from research_v12.repository import IdempotencyConflict, SubmitResult
from research_v12.schemas import MarketStateRequest, SubmitJobRequest
from research_v12.worker import compute_market_state_job

FIXTURE = QUANT / "tests" / "fixtures" / "btc-usdt-swap-4h-300.json"
MARKETS = ("BTC-USDT-SWAP", "XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP")


def base_document() -> dict:
    return json.loads(FIXTURE.read_text(encoding="utf-8"))


def price_shape(symbol: str, index: int) -> float:
    if symbol == "XAU-USDT-SWAP":
        return 100 * math.exp(0.004 * index + 0.01 * math.sin(index / 5))
    if symbol == "QQQ-USDT-SWAP":
        return 100 + 2 * math.sin(index * 1.3)
    if symbol == "SPY-USDT-SWAP":
        return 200 * math.exp(-0.001 * index + 0.08 * math.sin(index / 9))
    raise AssertionError(symbol)


def market_payload(symbol: str) -> dict:
    payload = copy.deepcopy(base_document()["payload"])
    if symbol == "BTC-USDT-SWAP":
        return payload
    payload["instId"] = symbol
    payload["pairedInstId"] = None
    payload["pairedCandles"] = []
    previous = None
    for index, candle in enumerate(payload["candles"]):
        close = round(price_shape(symbol, index), 4)
        opening = round(previous if previous is not None else close, 4)
        candle.update(
            open=opening,
            high=round(max(opening, close) * 1.003, 4),
            low=round(min(opening, close) * 0.997, 4),
            close=close,
            volume=100.0,
            confirmed=True,
        )
        previous = close
    coin = symbol.split("-")[0]
    if payload.get("orderFlow") is not None:
        payload["orderFlow"]["instId"] = symbol
        payload["orderFlow"]["unit"] = coin
    if payload.get("funding") is not None:
        payload["funding"]["instId"] = symbol
    payload["dataChecks"] = [
        {"key": "candles", "status": "ready", "detail": "300 根连续已收盘 4H K 线。"},
        {"key": "pairedCandles", "status": "unsupported", "detail": "配对模型仅适用于 BTC / ETH。"},
        {"key": "orderFlow", "status": "ready", "detail": "当前合约订单流。"},
        {"key": "funding", "status": "ready", "detail": "当前合约资金费率。"},
    ]
    return payload


def schedule_close_at(payload: dict) -> str:
    latest = datetime.fromisoformat(payload["candles"][-1]["datetime"]).astimezone(timezone.utc)
    return (latest + timedelta(hours=4)).isoformat()


def check(key: str, status: str, detail: str = "") -> dict:
    return {"key": key, "status": status, "detail": detail}


def result_research_item(result: dict, identifier: str) -> dict:
    for item in result.get("research") or []:
        if isinstance(item, dict) and item.get("id") == identifier:
            return item
    return {}


class FourMarketComputeTests(unittest.TestCase):
    def test_each_market_computes_the_same_legacy_fields_plus_state_evidence(self):
        for symbol in MARKETS:
            with self.subTest(symbol=symbol):
                payload = market_payload(symbol)
                request = MarketStateRequest.model_validate(payload)
                legacy = run_research(request.to_payload())
                result = compute_market_state(request)
                for key in LEGACY_RESPONSE_KEYS:
                    self.assertEqual(result[key], legacy[key], f"{symbol}:{key}")
                self.assertEqual(result["instId"], symbol)
                self.assertEqual(result["bar"], "4H")
                self.assertEqual(result["executionMode"], "research")
                self.assertEqual(result["inputDigest"], digest(request.to_payload()))
                state = result["marketState"]
                self.assertEqual(state["market"], symbol)
                self.assertEqual(state["version"], MARKET_STATE_VERSION)
                self.assertEqual(state["cutoff"], schedule_close_at(payload))
                self.assertEqual(state["effectiveSamples"]["closedCandles"], 300)
                self.assertEqual(state["effectiveSamples"]["requiredCandles"], 300)
                self.assertEqual(state["dataQuality"]["candles"], "ready")
                self.assertIn(state["state"], {"trend", "range", "unknown"})
                self.assertEqual(state["state"] == "unknown", state["unknown"])
                self.assertIsNotNone(state["evidence"]["adx"])
                json.dumps(result, allow_nan=False)

    def test_markets_keep_their_own_states_and_never_apply_btc_eth_pairing(self):
        btc = compute_market_state(MarketStateRequest.model_validate(market_payload("BTC-USDT-SWAP")))
        self.assertEqual(btc["marketState"]["effectiveSamples"]["pairing"], "btc-eth")
        self.assertEqual(btc["research"][2]["signal"] != "unsupported", True)
        for symbol in ("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP"):
            result = compute_market_state(MarketStateRequest.model_validate(market_payload(symbol)))
            self.assertEqual(result["marketState"]["effectiveSamples"]["pairing"], "unsupported")
            self.assertEqual(result["research"][2]["signal"], "unsupported")
            self.assertFalse(result["research"][2]["dataReady"])
        self.assertEqual(compute_market_state(MarketStateRequest.model_validate(market_payload("QQQ-USDT-SWAP")))["regime"]["state"], "range")
        self.assertEqual(compute_market_state(MarketStateRequest.model_validate(market_payload("XAU-USDT-SWAP")))["regime"]["state"], "trend")

        missing_pair = market_payload("BTC-USDT-SWAP")
        missing_pair["pairedCandles"] = []
        missing_pair["dataChecks"][1] = check("pairedCandles", "ready", "上游错误声明配对就绪。")
        result = compute_market_state(MarketStateRequest.model_validate(missing_pair))
        self.assertEqual(result_research_item(result, "stat-arb")["signal"], "unavailable")
        self.assertEqual(result["marketState"]["dataQuality"]["pairedCandles"], "unavailable")

    def test_unknown_regime_is_not_reported_as_trend(self):
        payload = market_payload("XAU-USDT-SWAP")
        request = MarketStateRequest.model_validate(payload)
        ordinary = compute_market_state(request)
        for raw in ("transition", "unavailable", None, "something-new"):
            with self.subTest(raw=raw):
                stub = copy.deepcopy(ordinary)
                stub["regime"]["state"] = raw
                state = derive_market_state(request, stub)
                self.assertEqual(state["state"], "unknown")
                self.assertTrue(state["unknown"])
        stub = copy.deepcopy(ordinary)
        stub.pop("regime")
        self.assertEqual(derive_market_state(request, stub)["state"], "unknown")

    def test_missing_auxiliary_data_degrades_signals_but_keeps_the_market_state(self):
        payload = market_payload("SPY-USDT-SWAP")
        payload.update(orderFlow=None, funding=None)
        payload["dataChecks"] = [
            {"key": "candles", "status": "ready", "detail": "主行情完整。"},
            {"key": "pairedCandles", "status": "unsupported", "detail": "非 BTC。"},
            {"key": "orderFlow", "status": "unavailable", "detail": "订单流缺失。"},
            {"key": "funding", "status": "stale", "detail": "资金费过期。"},
        ]
        result = compute_market_state(MarketStateRequest.model_validate(payload))
        self.assertEqual(result["marketState"]["state"], "trend")
        self.assertEqual(result["marketState"]["dataQuality"]["orderFlow"], "unavailable")
        self.assertEqual(result["marketState"]["dataQuality"]["funding"], "unavailable")
        self.assertTrue(all(item["dataReady"] for item in result["signals"]))
        self.assertEqual([item["signal"] for item in result["research"]], ["unavailable", "unavailable", "unsupported"])
        self.assertEqual(result["executionMode"], "research")

    def test_final_quality_ignores_ready_checks_without_actual_evidence(self):
        payload = market_payload("BTC-USDT-SWAP")
        payload["funding"] = None
        payload["dataChecks"] = [
            check("candles", "ready"), check("pairedCandles", "ready"),
            check("orderFlow", "ready"), check("funding", "ready"),
        ]
        request = MarketStateRequest.model_validate(payload)
        result = compute_market_state(request)
        quality = result["marketState"]["dataQuality"]
        self.assertEqual(quality["funding"], "unavailable")
        self.assertEqual(quality["provenance"]["sourceChecks"]["funding"], "ready")
        self.assertEqual(quality["provenance"]["inputPresence"]["funding"], "unavailable")
        self.assertEqual(quality["provenance"]["actualSignals"]["funding"], "unavailable")
        self.assertEqual(result_research_item(result, "funding")["signal"], "unavailable")
        self.assertEqual(quality["checks"][-1]["status"], "ready")

        payload["orderFlow"] = None
        payload["dataChecks"] = [check(key, "ready") for key in ("candles", "pairedCandles", "orderFlow", "funding")]
        result = compute_market_state(MarketStateRequest.model_validate(payload))
        self.assertEqual(result["marketState"]["dataQuality"]["orderFlow"], "unavailable")

        actual_unavailable = compute_market_state(
            MarketStateRequest.model_validate(market_payload("BTC-USDT-SWAP"))
        )
        actual_unavailable["research"][1]["dataReady"] = False
        request = MarketStateRequest.model_validate(market_payload("BTC-USDT-SWAP"))
        quality = derive_market_state(request, actual_unavailable)["dataQuality"]
        self.assertEqual(quality["funding"], "unavailable")
        self.assertEqual(quality["provenance"]["actualOutcomes"]["funding"], "unavailable")

    def test_source_checks_cannot_override_actual_availability_or_computation(self):
        payload = market_payload("BTC-USDT-SWAP")
        payload["dataChecks"] = [
            check("candles", "ready"), check("pairedCandles", "ready"),
            check("orderFlow", "unsupported"), check("funding", "unsupported"),
        ]
        result = compute_market_state(MarketStateRequest.model_validate(payload))
        quality = result["marketState"]["dataQuality"]
        self.assertEqual(result_research_item(result, "order-flow")["dataReady"], True)
        self.assertEqual(result_research_item(result, "funding")["dataReady"], True)
        self.assertEqual(quality["orderFlow"], "ready")
        self.assertEqual(quality["funding"], "ready")
        self.assertEqual(quality["provenance"]["sourceChecks"]["orderFlow"], "unsupported")

        gapped = copy.deepcopy(payload)
        gapped["dataChecks"] = [check(key, "ready") for key in QUALITY_KEYS]
        gapped["orderFlow"]["points"][-1]["timestamp"] = gapped["orderFlow"]["points"][-2]["timestamp"]
        result = compute_market_state(MarketStateRequest.model_validate(gapped))
        quality = result["marketState"]["dataQuality"]
        self.assertEqual(result_research_item(result, "order-flow")["dataReady"], False)
        self.assertEqual(quality["orderFlow"], "unavailable")

    def test_freshness_contradictions_and_duplicate_checks_fail_closed(self):
        payload = market_payload("BTC-USDT-SWAP")
        request = MarketStateRequest.model_validate(payload)
        stale = copy.deepcopy(payload)
        stale["orderFlow"]["windowEnd"] = (
            datetime.fromisoformat(stale["observedAt"]) - timedelta(hours=1)
        ).isoformat()
        stale["orderFlow"]["points"][-1]["timestamp"] = stale["orderFlow"]["windowEnd"]
        stale["dataChecks"] = [
            check("candles", "ready"), check("pairedCandles", "ready"),
            check("orderFlow", "ready"), check("orderFlow", "ready"),
            check("funding", "ready"), check("funding", "ready"),
        ]
        result = compute_market_state(MarketStateRequest.model_validate(stale))
        quality = result["marketState"]["dataQuality"]
        self.assertEqual(result_research_item(result, "order-flow")["signal"], "unavailable")
        self.assertEqual(quality["orderFlow"], "stale")
        self.assertEqual(quality["funding"], "ready")
        self.assertEqual(quality["provenance"]["freshness"]["orderFlow"], "stale")

        duplicate = copy.deepcopy(payload)
        duplicate["funding"]["stale"] = True
        duplicate["dataChecks"] = [
            check("candles", "ready"), check("pairedCandles", "ready"),
            check("orderFlow", "ready"), check("funding", "ready"), check("funding", "ready"),
        ]
        result = compute_market_state(MarketStateRequest.model_validate(duplicate))
        self.assertEqual(result["marketState"]["dataQuality"]["funding"], "stale")

        contradictory = copy.deepcopy(payload)
        contradictory["dataChecks"] = [
            check("candles", "ready"), check("pairedCandles", "ready"),
            check("orderFlow", "ready"), check("orderFlow", "unavailable"),
            check("funding", "ready"), check("funding", "stale"),
        ]
        result = compute_market_state(MarketStateRequest.model_validate(contradictory))
        quality = result["marketState"]["dataQuality"]
        self.assertEqual(quality["provenance"]["sourceChecks"]["orderFlow"], "conflict")
        self.assertEqual(quality["provenance"]["sourceChecks"]["funding"], "conflict")
        self.assertEqual(result_research_item(result, "order-flow")["dataReady"], True)
        self.assertEqual(result_research_item(result, "funding")["dataReady"], True)
        self.assertEqual(quality["orderFlow"], "ready")
        self.assertEqual(quality["funding"], "ready")

    def test_three_non_pair_markets_report_pairing_as_unsupported(self):
        for symbol in ("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP"):
            with self.subTest(symbol=symbol):
                payload = market_payload(symbol)
                payload["dataChecks"][1] = check("pairedCandles", "ready", "错误声明支持配对。")
                result = compute_market_state(MarketStateRequest.model_validate(payload))
                quality = result["marketState"]["dataQuality"]
                self.assertEqual(quality["pairedCandles"], "unsupported")
                self.assertEqual(quality["provenance"]["sourceChecks"]["pairedCandles"], "ready")
                self.assertFalse(result_research_item(result, "stat-arb")["dataReady"])

    def test_closed_bar_gap_unclosed_and_stale_window_are_rejected(self):
        base = market_payload("QQQ-USDT-SWAP")
        cases = []
        short = copy.deepcopy(base)
        short["candles"].pop(0)
        cases.append(short)
        gapped = copy.deepcopy(base)
        gapped["candles"].pop(150)
        cases.append(gapped)
        unclosed = copy.deepcopy(base)
        unclosed["candles"][-1]["confirmed"] = False
        cases.append(unclosed)
        stale = copy.deepcopy(base)
        stale["observedAt"] = (
            datetime.fromisoformat(stale["observedAt"]) + timedelta(hours=4)
        ).isoformat()
        cases.append(stale)
        for payload in cases:
            with self.assertRaises(Exception):
                MarketStateRequest.model_validate(payload)

    def test_pair_conditions_cannot_be_applied_to_other_markets(self):
        for symbol in ("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP"):
            payload = market_payload(symbol)
            payload["pairedInstId"] = "ETH-USDT-SWAP"
            with self.assertRaises(Exception):
                MarketStateRequest.model_validate(payload)
        payload = market_payload("XAU-USDT-SWAP")
        payload["pairedInstId"] = "ETH-USDT-SWAP"
        payload["pairedCandles"] = copy.deepcopy(payload["candles"])
        with self.assertRaises(Exception):
            MarketStateRequest.model_validate(payload)

    def test_only_the_four_approved_markets_and_4h_are_accepted(self):
        for symbol in ("ETH-USDT-SWAP", "SOL-USDT-SWAP", "XRP-USDT-SWAP", "DOGE-USDT-SWAP"):
            payload = market_payload("BTC-USDT-SWAP")
            payload["instId"] = symbol
            payload["pairedInstId"] = None
            payload["pairedCandles"] = []
            payload["orderFlow"] = None
            payload["funding"] = None
            with self.assertRaises(Exception):
                MarketStateRequest.model_validate(payload)
        wrong_bar = market_payload("BTC-USDT-SWAP")
        wrong_bar["bar"] = "15m"
        with self.assertRaises(Exception):
            MarketStateRequest.model_validate(wrong_bar)


class FourMarketJobTests(unittest.TestCase):
    def body(self, symbol: str, *, key: str, schedule: bool = True, **changes) -> dict:
        payload = market_payload(symbol)
        body = {
            "taskType": TASK_TYPE,
            "subject": "operator:test",
            "idempotencyKey": key,
            "algorithmVersion": MARKET_STATE_VERSION,
            "parameters": {"market": symbol, "timeframe": "4H", "candleCount": 300},
            "input": payload,
            "maxAttempts": 3,
        }
        if schedule:
            body["schedule"] = {"market": symbol, "timeframe": "4H", "closeAt": schedule_close_at(payload)}
        body.update(changes)
        return body

    def test_scheduled_key_uses_market_timeframe_version_and_close(self):
        for symbol in MARKETS:
            request = SubmitJobRequest.model_validate(self.body(symbol, key=f"key-{symbol}"))
            self.assertEqual(request.schedule.closeAt, datetime.fromisoformat(schedule_close_at(market_payload(symbol))))
        wrong = self.body("XAU-USDT-SWAP", key="key-wrong")
        wrong["schedule"]["closeAt"] = wrong["input"]["observedAt"]
        with self.assertRaises(Exception):
            SubmitJobRequest.model_validate(wrong)
        legacy_non_btc = self.body("XAU-USDT-SWAP", key="key-legacy", taskType="BTC_4H_MARKET_STATE")
        with self.assertRaises(Exception):
            SubmitJobRequest.model_validate(legacy_non_btc)
        wrong_market = self.body("QQQ-USDT-SWAP", key="key-mismatch")
        wrong_market["schedule"]["market"] = "SPY-USDT-SWAP"
        with self.assertRaises(Exception):
            SubmitJobRequest.model_validate(wrong_market)

    def test_legacy_btc_contract_remains_accepted_during_rollout(self):
        payload = market_payload("BTC-USDT-SWAP")
        body = {
            "taskType": "BTC_4H_MARKET_STATE",
            "subject": "operator:test",
            "idempotencyKey": "legacy-key",
            "algorithmVersion": ALGORITHM_VERSION,
            "parameters": {"market": "BTC-USDT-SWAP", "timeframe": "4H", "candleCount": 300},
            "input": payload,
        }
        self.assertEqual(SubmitJobRequest.model_validate(body).task_type, "BTC_4H_MARKET_STATE")

    def test_dedupe_is_scoped_by_market_timeframe_version_and_close(self):
        class FakeRepository:
            def __init__(self):
                self.entries = []

            def submit(self, submission):
                for item, job_id in self.entries:
                    if item.subject == submission.subject and item.idempotency_key == submission.idempotency_key:
                        if item.request_digest != submission.request_digest:
                            raise IdempotencyConflict("idempotency conflict")
                        return SubmitResult({"jobId": job_id}, False)
                    if item.schedule_close_at is not None and (
                        item.schedule_market,
                        item.schedule_timeframe,
                        item.schedule_close_at,
                        item.algorithm_version,
                    ) == (
                        submission.schedule_market,
                        submission.schedule_timeframe,
                        submission.schedule_close_at,
                        submission.algorithm_version,
                    ):
                        if item.request_digest != submission.request_digest:
                            raise IdempotencyConflict("schedule conflict")
                        return SubmitResult({"jobId": job_id}, False)
                job_id = f"job-{len(self.entries) + 1}"
                self.entries.append((submission, job_id))
                return SubmitResult({"jobId": job_id}, True)

        repository = FakeRepository()
        service = ResearchJobService(repository, 5)
        first = service.submit(SubmitJobRequest.model_validate(self.body("XAU-USDT-SWAP", key="dedupe-a")))
        replay = service.submit(SubmitJobRequest.model_validate(self.body("XAU-USDT-SWAP", key="dedupe-b")))
        self.assertTrue(first.created)
        self.assertFalse(replay.created)
        self.assertEqual(first.job["jobId"], replay.job["jobId"])
        btc = service.submit(SubmitJobRequest.model_validate(self.body("BTC-USDT-SWAP", key="dedupe-c")))
        self.assertTrue(btc.created)
        self.assertNotEqual(btc.job["jobId"], first.job["jobId"])
        changed = self.body("XAU-USDT-SWAP", key="dedupe-d")
        changed["input"]["dataChecks"][0]["detail"] += " changed"
        with self.assertRaises(IdempotencyConflict):
            service.submit(SubmitJobRequest.model_validate(changed))

    def test_worker_quality_records_state_samples_digest_and_version_for_each_market(self):
        for symbol in MARKETS:
            with self.subTest(symbol=symbol):
                request = SubmitJobRequest.model_validate(self.body(symbol, key=f"worker-{symbol}"))
                output, quality = compute_market_state_job(
                    request.input.to_payload(), request.algorithm_version, lambda *_args: "SAVED"
                )
                self.assertEqual(quality["market"], symbol)
                self.assertEqual(quality["timeframe"], "4H")
                self.assertEqual(quality["state"], output["marketState"]["state"])
                self.assertEqual(quality["effectiveSamples"]["closedCandles"], 300)
                self.assertEqual(quality["closeAt"], schedule_close_at(market_payload(symbol)))
                self.assertEqual(quality["inputDigest"], output["inputDigest"])
                self.assertEqual(quality["algorithmVersion"], MARKET_STATE_VERSION)
                self.assertEqual(quality["qualitySource"], "derived")
                self.assertEqual(quality["funding"], output["marketState"]["dataQuality"]["funding"])
                self.assertEqual(quality["orderFlow"], output["marketState"]["dataQuality"]["orderFlow"])
                self.assertEqual(quality["pairedCandles"], output["marketState"]["dataQuality"]["pairedCandles"])
                self.assertFalse(output["service"]["tradingEnabled"])
                self.assertEqual(output["executionMode"], "research")

    def test_worker_rejects_unregistered_algorithm_versions(self):
        with self.assertRaises(Exception):
            compute_market_state_job(market_payload("BTC-USDT-SWAP"), "unknown-version", lambda *_args: "SAVED")

    def test_unknown_state_cannot_be_rewritten_as_trend_by_the_adapter(self):
        payload = market_payload("XAU-USDT-SWAP")
        request = MarketStateRequest.model_validate(payload)
        fake = {
            "instId": "XAU-USDT-SWAP",
            "bar": "4H",
            "updatedAt": payload["candles"][-1]["datetime"],
            "observedAt": payload["observedAt"],
            "executionMode": "research",
            "regime": {"state": "transition", "adx": 22.5},
            "signals": [],
            "research": [],
            "dataChecks": payload["dataChecks"],
            "risk": {},
            "algorithmVersion": ALGORITHM_VERSION,
            "inputDigest": digest(request.to_payload()),
            "service": {"name": "research-v12", "executionMode": "research", "tradingEnabled": False},
        }
        with patch("research_v12.compute.run_research", return_value=copy.deepcopy(fake)):
            result = compute_market_state(request)
        self.assertEqual(result["marketState"]["state"], "unknown")
        self.assertTrue(result["marketState"]["unknown"])


if __name__ == "__main__":
    unittest.main()
