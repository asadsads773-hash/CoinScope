"""Optional isolated-MySQL integration checks for the four-market state task.

Enabled only when RESEARCH_TEST_MYSQL_ISOLATED=1 points at a disposable MySQL
test instance. It creates and drops its own schema and never touches trading
tables or external services.
"""
from __future__ import annotations

import copy
from datetime import datetime, timedelta, timezone
import os
from pathlib import Path
import secrets
import sys
import tempfile
import unittest

import pymysql
from pymysql.cursors import DictCursor

ROOT = Path(__file__).resolve().parents[2]
QUANT = ROOT / "quant"
RUNTIME = ROOT / "integrations" / "vnpy-cta" / "runtime"
TESTS = Path(__file__).resolve().parent
for candidate in (RUNTIME, QUANT, TESTS):
    if str(candidate) not in sys.path:
        sys.path.insert(0, str(candidate))

from fastapi.testclient import TestClient

from research import run_research
from research_v12 import LEGACY_TASK_TYPE, MARKET_STATE_VERSION, TASK_TYPE
from research_v12.api import app
from research_v12.compute import LEGACY_RESPONSE_KEYS
from research_v12.config import ApiSettings, DatabaseSettings, WorkerSettings
from research_v12.db import Database
from research_v12.migrate import migrate
from research_v12.repository import ResearchRepository
from research_v12.worker import ResearchWorker
from test_market_state_v12 import MARKETS, market_payload, schedule_close_at

TOKEN = "isolated-21-token"
MIGRATIONS = QUANT / "research_v12" / "migrations"
MAX_ATTEMPTS = 5


def isolated_enabled() -> bool:
    return os.environ.get("RESEARCH_TEST_MYSQL_ISOLATED") == "1"


def admin_connection():
    return pymysql.connect(
        host=os.environ["RESEARCH_TEST_MYSQL_HOST"],
        port=int(os.environ.get("RESEARCH_TEST_MYSQL_PORT", "3306")),
        user=os.environ["RESEARCH_TEST_MYSQL_USER"],
        password=os.environ["RESEARCH_TEST_MYSQL_PASSWORD"],
        charset="utf8mb4",
        autocommit=True,
        cursorclass=DictCursor,
    )


def execute_admin(sql: str, parameters: tuple | None = None):
    connection = admin_connection()
    try:
        with connection.cursor() as cursor:
            cursor.execute(sql, parameters)
            return cursor.fetchall() if cursor.description else None
    finally:
        connection.close()


@unittest.skipUnless(isolated_enabled(), "requires the isolated MySQL 8 test instance")
class FourMarketMySqlIntegrationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tag = secrets.token_hex(4)
        cls.schema = f"r21_{cls.tag}"
        execute_admin(f"CREATE DATABASE `{cls.schema}` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin")
        cls.settings = DatabaseSettings(
            host=os.environ["RESEARCH_TEST_MYSQL_HOST"],
            port=int(os.environ.get("RESEARCH_TEST_MYSQL_PORT", "3306")),
            database=cls.schema,
            user=os.environ["RESEARCH_TEST_MYSQL_USER"],
            password=os.environ["RESEARCH_TEST_MYSQL_PASSWORD"],
            max_connections=12,
            connect_timeout=5,
            read_timeout=15,
            write_timeout=15,
        )
        migrate(Database(cls.settings), MIGRATIONS)
        cls.repository = ResearchRepository(Database(cls.settings))
        cls.api_settings = ApiSettings(
            internal_token=TOKEN,
            intake_enabled=True,
            request_max_bytes=2 * 1024 * 1024,
            max_attempts_limit=MAX_ATTEMPTS,
            jobs_database_required=True,
        )
        cls.worker_settings = WorkerSettings(
            claim_enabled=True,
            worker_id="market-state-worker-a",
            lease_seconds=30,
            heartbeat_seconds=10,
            poll_seconds=0.1,
            retry_backoff_seconds=0,
            max_attempts_limit=MAX_ATTEMPTS,
            task_timeout_seconds=60,
            heartbeat_file=str(Path(tempfile.gettempdir()) / f"research-hb-21-{cls.tag}"),
        )

    @classmethod
    def tearDownClass(cls):
        execute_admin(f"DROP DATABASE IF EXISTS `{cls.schema}`")

    def setUp(self):
        for table in ("research_results", "research_checkpoints", "research_events",
                      "research_jobs", "research_inputs", "research_workers", "research_worker_lanes"):
            execute_admin(f"DELETE FROM `{self.schema}`.{table}")
        execute_admin(f"INSERT INTO `{self.schema}`.research_worker_lanes (lane) VALUES ('heavy')")
        app.state.api_settings = self.api_settings
        app.state.research_repository = self.repository

    def tearDown(self):
        app.state.api_settings = None
        app.state.research_repository = None

    def body(self, market: str, key: str, payload: dict, *, subject="system-scheduler", schedule=True):
        body = {
            "taskType": TASK_TYPE,
            "subject": subject,
            "idempotencyKey": key,
            "algorithmVersion": MARKET_STATE_VERSION,
            "parameters": {"market": market, "timeframe": "4H", "candleCount": 300},
            "input": payload,
            "maxAttempts": 3,
        }
        if schedule:
            body["schedule"] = {
                "market": market,
                "timeframe": "4H",
                "closeAt": schedule_close_at(payload),
            }
        return body

    def test_four_market_dedupe_query_persistence_restart_and_legacy_parity(self):
        headers = {"X-Research-Token": TOKEN}
        payloads = {market: market_payload(market) for market in MARKETS}
        submitted = {}
        with TestClient(app) as client:
            for market in MARKETS:
                response = client.post("/internal/v1/jobs", headers=headers,
                                       json=self.body(market, f"scheduled-21-{market}-a", payloads[market]))
                self.assertEqual(response.status_code, 202, response.text)
                self.assertEqual(response.headers.get("X-Research-Service"), "coinscope-research-api")
                body = response.json()
                self.assertFalse(body["deduplicated"])
                submitted[market] = body["jobId"]
            self.assertEqual(len(set(submitted.values())), 4)

            # Same natural key and input from another principal still dedupes to one record.
            duplicate = client.post(
                "/internal/v1/jobs", headers=headers,
                json=self.body("XAU-USDT-SWAP", "scheduled-21-other-subject", payloads["XAU-USDT-SWAP"],
                               subject="operator:other"))
            self.assertEqual(duplicate.status_code, 202, duplicate.text)
            self.assertTrue(duplicate.json()["deduplicated"])
            self.assertEqual(duplicate.json()["jobId"], submitted["XAU-USDT-SWAP"])

            changed = copy.deepcopy(payloads["XAU-USDT-SWAP"])
            changed["dataChecks"][0]["detail"] += " 已修改"
            conflict = client.post(
                "/internal/v1/jobs", headers=headers,
                json=self.body("XAU-USDT-SWAP", "scheduled-21-conflict", changed))
            self.assertEqual(conflict.status_code, 409, conflict.text)

            # A single bad market is rejected without blocking valid submissions.
            broken = copy.deepcopy(payloads["QQQ-USDT-SWAP"])
            broken["candles"].pop(123)
            rejected = client.post(
                "/internal/v1/jobs", headers=headers,
                json=self.body("QQQ-USDT-SWAP", "scheduled-21-broken", broken,
                               subject="operator:other"))
            self.assertEqual(rejected.status_code, 422, rejected.text)

            close_at = schedule_close_at(payloads["XAU-USDT-SWAP"])
            close_dt = datetime.fromisoformat(close_at)
            listing = client.get(
                "/internal/v1/jobs", headers=headers,
                params={"subject": "system-scheduler", "market": "XAU-USDT-SWAP",
                        "timeframe": "4H",
                        "from": (close_dt - timedelta(minutes=1)).isoformat(),
                        "to": (close_dt + timedelta(minutes=1)).isoformat()})
            self.assertEqual(listing.status_code, 200, listing.text)
            listed = listing.json()["jobs"]
            self.assertEqual([job["jobId"] for job in listed], [submitted["XAU-USDT-SWAP"]])
            self.assertEqual(listed[0]["inputDigest"][:7], "sha256:")
            by_key = client.get(
                "/internal/v1/jobs", headers=headers,
                params={"subject": "system-scheduler", "idempotencyKey": f"scheduled-21-{MARKETS[0]}-a"})
            self.assertEqual([job["jobId"] for job in by_key.json()["jobs"]], [submitted[MARKETS[0]]])

            legacy = client.post("/internal/v1/jobs", headers=headers,
                                 json=self.body("XAU-USDT-SWAP", "scheduled-21-legacy-btc", payloads["BTC-USDT-SWAP"],
                                                schedule=False))
            self.assertEqual(legacy.status_code, 422, legacy.text)
            legacy_ok = client.post("/internal/v1/jobs", headers=headers, json={
                **self.body("BTC-USDT-SWAP", "scheduled-21-legacy-btc", payloads["BTC-USDT-SWAP"], schedule=False),
                "taskType": LEGACY_TASK_TYPE,
                "algorithmVersion": "research-v12.20A.1",
            })
            self.assertEqual(legacy_ok.status_code, 202, legacy_ok.text)

            # Submit a sixth record with missing auxiliary evidence; compute still succeeds.
            auxiliary_missing = copy.deepcopy(payloads["SPY-USDT-SWAP"])
            auxiliary_missing["orderFlow"] = None
            auxiliary_missing["funding"] = None
            auxiliary_missing["dataChecks"] = [
                {"key": "candles", "status": "ready", "detail": "主行情完整。"},
                {"key": "pairedCandles", "status": "unsupported", "detail": "非 BTC。"},
                {"key": "orderFlow", "status": "unavailable", "detail": "订单流缺失。"},
                {"key": "funding", "status": "stale", "detail": "资金费过期。"},
            ]
            degraded = client.post(
                "/internal/v1/jobs", headers=headers,
                json=self.body("SPY-USDT-SWAP", "scheduled-21-spy-degraded", auxiliary_missing, schedule=False))
            self.assertEqual(degraded.status_code, 202, degraded.text)
            degraded_id = degraded.json()["jobId"]

        # Worker A processes two records, then stops; a new worker B finishes the rest.
        worker_a = ResearchWorker(self.repository, self.worker_settings)
        for _ in range(2):
            claim = self.repository.claim_next("market-state-worker-a", 30, 0)
            self.assertIsNotNone(claim)
            self.assertEqual(worker_a.process_claim(claim), "COMMITTED")
        worker_b = ResearchWorker(self.repository, WorkerSettings(
            claim_enabled=True,
            worker_id="market-state-worker-b",
            lease_seconds=30,
            heartbeat_seconds=10,
            poll_seconds=0.1,
            retry_backoff_seconds=0,
            max_attempts_limit=MAX_ATTEMPTS,
            task_timeout_seconds=60,
            heartbeat_file=str(Path(tempfile.gettempdir()) / f"research-hb-21b-{self.tag}"),
        ))
        processed = 0
        while True:
            claim = self.repository.claim_next("market-state-worker-b", 30, 0)
            if claim is None:
                break
            self.assertEqual(worker_b.process_claim(claim), "COMMITTED")
            processed += 1
        self.assertEqual(processed, 4)

        reopened = ResearchRepository(Database(self.settings))
        for market, job_id in submitted.items():
            job = reopened.get_job(job_id)
            result = reopened.get_result(job_id)
            self.assertEqual(job["status"], "SUCCEEDED")
            self.assertEqual(result["terminalStatus"], "SUCCEEDED")
            self.assertEqual(result["inputDigest"], job["inputDigest"])
            self.assertEqual(result["algorithmVersion"], MARKET_STATE_VERSION)
            output = result["output"]
            state = output["marketState"]
            self.assertEqual(state["market"], market)
            self.assertEqual(state["timeframe"], "4H")
            self.assertEqual(state["cutoff"], schedule_close_at(payloads[market]))
            self.assertEqual(state["effectiveSamples"]["closedCandles"], 300)
            self.assertIn(state["state"], {"trend", "range", "unknown"})
            self.assertEqual(state["state"] == "unknown", state["unknown"])
            self.assertEqual(result["dataQuality"]["market"], market)
            self.assertEqual(result["dataQuality"]["state"], state["state"])
            self.assertEqual(result["dataQuality"]["closeAt"], state["cutoff"])
            self.assertEqual(result["dataQuality"]["algorithmVersion"], MARKET_STATE_VERSION)
            self.assertEqual(result["dataQuality"]["inputDigest"], result["inputDigest"])
            direct = run_research(payloads[market])
            for key in LEGACY_RESPONSE_KEYS:
                self.assertEqual(output[key], direct[key], f"{market}:{key}")

        degraded_result = reopened.get_result(degraded_id)
        self.assertEqual(degraded_result["terminalStatus"], "SUCCEEDED")
        degraded_output = degraded_result["output"]
        self.assertEqual(degraded_output["marketState"]["dataQuality"]["orderFlow"], "unavailable")
        self.assertEqual(degraded_output["marketState"]["dataQuality"]["funding"], "stale")
        self.assertTrue(all(item["dataReady"] for item in degraded_output["signals"]))
        self.assertEqual([item["signal"] for item in degraded_output["research"]],
                         ["unavailable", "unavailable", "unsupported"])
        self.assertIn(degraded_output["marketState"]["state"], {"trend", "range", "unknown"})
        self.assertEqual(degraded_output["executionMode"], "research")
        self.assertIsNone(reopened.claim_next("market-state-worker-b", 30, 0))


if __name__ == "__main__":
    unittest.main()
