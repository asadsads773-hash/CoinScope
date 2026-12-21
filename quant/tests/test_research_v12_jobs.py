"""V12 item 20B MySQL job, lease, recovery and API tests."""
from __future__ import annotations

import concurrent.futures
import copy
from dataclasses import replace
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import pymysql
from pymysql.cursors import DictCursor

ROOT = Path(__file__).resolve().parents[2]
QUANT = ROOT / "quant"
RUNTIME = ROOT / "integrations" / "vnpy-cta" / "runtime"
for candidate in (RUNTIME, QUANT):
    if str(candidate) not in sys.path:
        sys.path.insert(0, str(candidate))

from fastapi.testclient import TestClient

from research_v12.api import app
from research_v12.canonical import digest_json
from research_v12.config import ApiSettings, DatabaseSettings, WorkerSettings
from research_v12.db import Database
from research_v12.jobs import JobRequestError, ResearchJobService
from research_v12.migrate import MigrationError, migrate
from research_v12.repository import IdempotencyConflict, ResearchRepository
from research_v12.schemas import SubmitJobRequest
from research_v12.worker import ResearchWorker, compute_market_state_job, health


FIXTURE = QUANT / "tests" / "fixtures" / "btc-usdt-swap-4h-300.json"
MIGRATIONS = QUANT / "research_v12" / "migrations"
MAX_ATTEMPTS = 5
TOKEN = "isolated-test-token"


def fixture_payload() -> dict:
    document = json.loads(FIXTURE.read_text(encoding="utf-8"))
    return copy.deepcopy(document["payload"])


def job_body(
    *,
    subject: str = "operator:test",
    key: str = "job-1",
    input_payload: dict | None = None,
    max_attempts: int = 3,
    schedule: dict | None = None,
) -> dict:
    body = {
        "taskType": "BTC_4H_MARKET_STATE",
        "subject": subject,
        "idempotencyKey": key,
        "algorithmVersion": "research-v12.20A.1",
        "parameters": {"market": "BTC-USDT-SWAP", "timeframe": "4H", "candleCount": 300},
        "input": input_payload if input_payload is not None else fixture_payload(),
        "maxAttempts": max_attempts,
    }
    if schedule is not None:
        body["schedule"] = schedule
    return body


def request(**kwargs) -> SubmitJobRequest:
    return SubmitJobRequest.model_validate(job_body(**kwargs))


def changed_input() -> dict:
    payload = fixture_payload()
    payload["dataChecks"][0]["detail"] += " changed"
    return payload


def isolated_enabled() -> bool:
    return os.environ.get("RESEARCH_TEST_MYSQL_ISOLATED") == "1"


def admin_connection() -> pymysql.connections.Connection:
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


def db_settings(schema: str, user: str, password: str, maximum: int = 12) -> DatabaseSettings:
    return DatabaseSettings(
        host=os.environ["RESEARCH_TEST_MYSQL_HOST"],
        port=int(os.environ.get("RESEARCH_TEST_MYSQL_PORT", "3306")),
        database=schema,
        user=user,
        password=password,
        max_connections=maximum,
        connect_timeout=5,
        read_timeout=15,
        write_timeout=15,
    )


def create_schema_and_migration_user(tag: str) -> tuple[str, str, str, DatabaseSettings]:
    schema = f"r20b_{tag}"
    user = f"m20b_{tag}"
    password = secrets.token_urlsafe(24)
    execute_admin(f"CREATE DATABASE `{schema}` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin")
    execute_admin(
        f"CREATE USER %s@'127.0.0.1' IDENTIFIED BY %s",
        (user, password),
    )
    execute_admin(
        f"GRANT ALL PRIVILEGES ON `{schema}`.* TO %s@'127.0.0.1'",
        (user,),
    )
    execute_admin("FLUSH PRIVILEGES")
    return schema, user, password, db_settings(schema, user, password)


def drop_schema_and_users(schema: str, users: list[str]) -> None:
    execute_admin(f"DROP DATABASE IF EXISTS `{schema}`")
    for user in users:
        execute_admin("DROP USER IF EXISTS %s@'127.0.0.1'", (user,))


def grant_runtime_users(schema: str, api_user: str, worker_user: str) -> None:
    statements = [
        (f"GRANT SELECT, INSERT ON `{schema}`.research_inputs TO %s@'127.0.0.1'", (api_user,)),
        (f"GRANT SELECT, INSERT, UPDATE ON `{schema}`.research_jobs TO %s@'127.0.0.1'", (api_user,)),
        (f"GRANT SELECT, INSERT ON `{schema}`.research_events TO %s@'127.0.0.1'", (api_user,)),
        (f"GRANT SELECT, INSERT ON `{schema}`.research_results TO %s@'127.0.0.1'", (api_user,)),
        (f"GRANT SELECT, UPDATE ON `{schema}`.research_worker_lanes TO %s@'127.0.0.1'", (api_user,)),
        (f"GRANT SELECT ON `{schema}`.research_workers TO %s@'127.0.0.1'", (api_user,)),
        (f"GRANT SELECT ON `{schema}`.schema_migrations TO %s@'127.0.0.1'", (api_user,)),
        (f"GRANT SELECT ON `{schema}`.research_inputs TO %s@'127.0.0.1'", (worker_user,)),
        (f"GRANT SELECT, UPDATE ON `{schema}`.research_jobs TO %s@'127.0.0.1'", (worker_user,)),
        (f"GRANT SELECT, INSERT ON `{schema}`.research_events TO %s@'127.0.0.1'", (worker_user,)),
        (f"GRANT SELECT, INSERT ON `{schema}`.research_results TO %s@'127.0.0.1'", (worker_user,)),
        (f"GRANT SELECT, INSERT ON `{schema}`.research_checkpoints TO %s@'127.0.0.1'", (worker_user,)),
        (f"GRANT SELECT, UPDATE ON `{schema}`.research_worker_lanes TO %s@'127.0.0.1'", (worker_user,)),
        (
            f"GRANT SELECT, INSERT, UPDATE ON `{schema}`.research_workers "
            "TO %s@'127.0.0.1'",
            (worker_user,),
        ),
        (f"GRANT SELECT ON `{schema}`.schema_migrations TO %s@'127.0.0.1'", (worker_user,)),
    ]
    for sql, parameters in statements:
        execute_admin(sql, parameters)
    execute_admin("FLUSH PRIVILEGES")


def worker_config(worker_id: str, heartbeat_file: str, *, claim_enabled: bool = True) -> WorkerSettings:
    return WorkerSettings(
        claim_enabled=claim_enabled,
        worker_id=worker_id,
        lease_seconds=30,
        heartbeat_seconds=10,
        poll_seconds=0.1,
        retry_backoff_seconds=0,
        max_attempts_limit=MAX_ATTEMPTS,
        task_timeout_seconds=60,
        heartbeat_file=heartbeat_file,
    )


def assert_events_ordered(test: unittest.TestCase, events: list[dict]) -> None:
    test.assertTrue(events)
    test.assertEqual([event["seq"] for event in events], list(range(1, len(events) + 1)))
    progress = [event["progress"] for event in events]
    test.assertEqual(progress, sorted(progress))


class ResearchV12WorkerUnitTests(unittest.TestCase):
    def test_worker_health_uses_fresh_heartbeat_file(self):
        with tempfile.TemporaryDirectory() as directory:
            heartbeat = Path(directory) / "heartbeat"
            heartbeat.write_text(datetime.now(timezone.utc).isoformat(), encoding="utf-8")
            settings = worker_config("unit-worker", str(heartbeat))
            self.assertTrue(health(settings))
            os.utime(heartbeat, (time.time() - 100, time.time() - 100))
            self.assertFalse(health(settings))

    def test_worker_settings_reject_heartbeat_that_cannot_fence_lease(self):
        with self.assertRaises(ValueError):
            WorkerSettings.from_env({
                "RESEARCH_LEASE_SECONDS": "10",
                "RESEARCH_HEARTBEAT_SECONDS": "5",
                "RESEARCH_WORKER_ID": "unit-worker",
                "RESEARCH_WORKER_HEARTBEAT_FILE": "/tmp/unused",
            })

    def test_worker_settings_parse_claim_gate_and_max_attempts_limit(self):
        settings = WorkerSettings.from_env({
            "RESEARCH_CLAIM_ENABLED": "true",
            "RESEARCH_LEASE_SECONDS": "30",
            "RESEARCH_HEARTBEAT_SECONDS": "10",
            "RESEARCH_WORKER_ID": "unit-worker",
            "RESEARCH_WORKER_HEARTBEAT_FILE": "/tmp/unused",
            "RESEARCH_MAX_ATTEMPTS_LIMIT": "2",
        })
        self.assertTrue(settings.claim_enabled)
        self.assertEqual(settings.max_attempts_limit, 2)
        paused = WorkerSettings.from_env({
            "RESEARCH_CLAIM_ENABLED": "false",
            "RESEARCH_LEASE_SECONDS": "30",
            "RESEARCH_HEARTBEAT_SECONDS": "10",
            "RESEARCH_WORKER_ID": "unit-worker",
            "RESEARCH_WORKER_HEARTBEAT_FILE": "/tmp/unused",
            "RESEARCH_MAX_ATTEMPTS_LIMIT": "4",
        })
        self.assertFalse(paused.claim_enabled)
        self.assertEqual(paused.max_attempts_limit, 4)

    def test_wait_idle_rejects_inactive_lane_with_running_or_expired_lease(self):
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        payload: dict = {}

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                data = json.dumps(payload).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *_args):
                return None

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with tempfile.TemporaryDirectory() as directory:
                token = Path(directory) / "token"
                token.write_text("test-token", encoding="utf-8")
                script = ROOT / "release" / "v12-20b" / "wait_idle.py"
                base = f"http://127.0.0.1:{server.server_address[1]}"
                common = [
                    sys.executable,
                    str(script),
                    "--base-url",
                    base,
                    "--token-file",
                    str(token),
                ]
                payload.update({
                    "intakeEnabled": False,
                    "claimEnabled": False,
                    "queueLength": 0,
                    "executableQueueLength": 0,
                    "queueState": "EMPTY",
                    "counts": {"RUNNING": 1},
                    "heavyLane": {"active": False},
                    "drain": {
                        "state": "PENDING_RECOVERY",
                        "laneActive": False,
                        "runningCount": 1,
                        "pendingRecoveryCount": 1,
                    },
                    "inFlight": {
                        "count": 1,
                        "expiredLeaseCount": 1,
                        "pendingRecoveryCount": 1,
                        "recoveryState": "PENDING_RECOVERY",
                        "jobs": [{
                            "jobId": "stuck-job",
                            "attemptNo": 1,
                            "leaseOwner": "dead-worker",
                            "leaseExpiresAt": "2026-01-01T00:00:00+00:00",
                            "leaseExpired": True,
                        }],
                    },
                    "workerHeartbeatState": "STALE",
                    "workers": [],
                })
                pending = subprocess.run(
                    common + ["--timeout", "2", "--require-intake-closed"],
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                self.assertEqual(pending.returncode, 2, pending.stderr)
                pending_output = json.loads(pending.stdout)
                self.assertEqual(pending_output["state"], "PENDING_RECOVERY")
                self.assertFalse(pending_output["heavyLaneActive"])
                self.assertEqual(pending_output["inFlight"]["pendingRecoveryCount"], 1)

                payload.update({
                    "counts": {},
                    "drain": {
                        "state": "DRAINED",
                        "laneActive": False,
                        "runningCount": 0,
                        "pendingRecoveryCount": 0,
                    },
                    "inFlight": {
                        "count": 0,
                        "expiredLeaseCount": 0,
                        "pendingRecoveryCount": 0,
                        "recoveryState": "NONE",
                        "jobs": [],
                    },
                })
                drained = subprocess.run(
                    common + ["--timeout", "3", "--require-intake-closed"],
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                self.assertEqual(drained.returncode, 0, drained.stderr)
                drained_output = json.loads(drained.stdout)
                self.assertEqual(drained_output["state"], "DRAINED")
                self.assertFalse(drained_output["heavyLaneActive"])

                payload["intakeEnabled"] = True
                still_open = subprocess.run(
                    common + ["--timeout", "1", "--require-intake-closed"],
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                self.assertEqual(still_open.returncode, 1, still_open.stderr)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)


@unittest.skipUnless(isolated_enabled(), "requires the isolated MySQL 8 test instance")
class ResearchV12MigrationTests(unittest.TestCase):
    def test_empty_database_migrations_are_idempotent_and_tamper_fails_closed(self):
        tag = secrets.token_hex(4)
        schema, user, password, settings = create_schema_and_migration_user(tag)
        try:
            applied = migrate(Database(settings), MIGRATIONS)
            self.assertEqual(len(applied), 8)
            self.assertEqual(migrate(Database(settings), MIGRATIONS), [])
            tables = {
                row["TABLE_NAME"]
                for row in execute_admin(
                    "SELECT TABLE_NAME FROM information_schema.tables WHERE table_schema = %s",
                    (schema,),
                )
            }
            self.assertTrue({
                "schema_migrations",
                "research_inputs",
                "research_jobs",
                "research_events",
                "research_results",
                "research_checkpoints",
                "research_worker_lanes",
                "research_workers",
            }.issubset(tables))
            execute_admin(
                f"UPDATE `{schema}`.schema_migrations SET checksum = %s WHERE version = %s",
                ("0" * 64, "001_research_inputs"),
            )
            with self.assertRaises(MigrationError):
                migrate(Database(settings), MIGRATIONS)
            available, detail = ResearchRepository(Database(settings)).ready(role="api")
            self.assertFalse(available)
            self.assertEqual(detail["schemaState"], "CHECKSUM_MISMATCH")
            self.assertIn("001_research_inputs", detail["checksumMismatches"])
        finally:
            drop_schema_and_users(schema, [user])

    def test_legacy_001_to_004_database_upgrades_without_losing_rows(self):
        tag = secrets.token_hex(4)
        schema, user, password, settings = create_schema_and_migration_user(tag)
        job_id = "11111111-1111-4111-8111-111111111111"
        digest = "a" * 64
        try:
            applied = migrate(Database(settings), MIGRATIONS, up_to="004_research_results")
            self.assertEqual(len(applied), 4)
            connection = pymysql.connect(
                host=settings.host,
                port=settings.port,
                user=settings.user,
                password=settings.password,
                database=settings.database,
                charset="utf8mb4",
                autocommit=True,
                cursorclass=DictCursor,
            )
            try:
                with connection.cursor() as cursor:
                    cursor.execute(
                        """
                        INSERT INTO research_inputs (
                          input_id, input_digest, schema_version, task_type, payload, canonical_payload
                        ) VALUES (%s, %s, '1', 'BTC_4H_MARKET_STATE', %s, %s)
                        """,
                        (digest, digest, '{"legacy":true}', '{"legacy":true}'),
                    )
                    cursor.execute(
                        """
                        INSERT INTO research_jobs (
                          job_id, task_type, subject_id, idempotency_key, request_digest,
                          input_id, input_digest, algorithm_version, parameters, parameters_digest,
                          trigger_kind, status, max_attempts
                        ) VALUES (%s, 'BTC_4H_MARKET_STATE', 'legacy', 'legacy-key', %s,
                                  %s, %s, 'research-v12.20A.1', '{}', %s, 'API', 'QUEUED', 3)
                        """,
                        (job_id, "b" * 64, digest, digest, "c" * 64),
                    )
                    cursor.execute(
                        """
                        INSERT INTO research_events (
                          job_id, seq, event_type, attempt_no, progress, payload
                        ) VALUES (%s, 1, 'job_queued', 0, 0, %s)
                        """,
                        (job_id, '{"legacy":true}'),
                    )
                    cursor.execute(
                        """
                        INSERT INTO research_results (
                          job_id, terminal_status, attempt_no, input_digest, algorithm_version,
                          data_quality, output, error_code, error_message, output_digest
                        ) VALUES (%s, 'CANCELLED', 0, %s, 'research-v12.20A.1',
                                  '{}', NULL, 'CANCELLED', 'legacy row', NULL)
                        """,
                        (job_id, digest),
                    )
            finally:
                connection.close()
            applied = migrate(Database(settings), MIGRATIONS)
            self.assertEqual(
                applied,
                [
                    "005_research_checkpoints",
                    "006_research_worker_lanes",
                    "007_research_workers",
                    "008_job_digest_version_and_worker_claim",
                ],
            )
            counts = execute_admin(
                f"""
                SELECT
                  (SELECT COUNT(*) FROM `{schema}`.research_inputs) AS inputs,
                  (SELECT COUNT(*) FROM `{schema}`.research_jobs) AS jobs,
                  (SELECT COUNT(*) FROM `{schema}`.research_events) AS events,
                  (SELECT COUNT(*) FROM `{schema}`.research_results) AS results,
                  (SELECT COUNT(*) FROM `{schema}`.research_worker_lanes WHERE lane='heavy') AS lanes
                """
            )[0]
            self.assertEqual(counts, {"inputs": 1, "jobs": 1, "events": 1, "results": 1, "lanes": 1})
            self.assertEqual(
                execute_admin(f"SELECT status FROM `{schema}`.research_jobs WHERE job_id = %s", (job_id,))[0]["status"],
                "QUEUED",
            )
            self.assertEqual(migrate(Database(settings), MIGRATIONS), [])
            available, detail = ResearchRepository(Database(settings)).ready(role="api")
            self.assertTrue(available, detail)
            self.assertEqual(detail["schemaState"], "READY")
            legacy = execute_admin(
                f"SELECT request_digest_version FROM `{schema}`.research_jobs WHERE job_id = %s",
                (job_id,),
            )[0]
            self.assertEqual(legacy["request_digest_version"], 1)
        finally:
            drop_schema_and_users(schema, [user])

    def test_empty_and_partial_migration_readiness_is_unavailable(self):
        tag = secrets.token_hex(4)
        schema, user, password, settings = create_schema_and_migration_user(tag)
        try:
            repository = ResearchRepository(Database(settings))
            available, detail = repository.ready(role="api")
            self.assertFalse(available)
            self.assertEqual(detail["schemaState"], "EMPTY")
            self.assertEqual(detail["schemaVersions"], [])
            self.assertEqual(len(detail["missingVersions"]), 8)
            self.assertEqual(len(detail["requiredTablesMissing"]), 8)

            applied = migrate(Database(settings), MIGRATIONS, up_to="003_research_events")
            self.assertEqual(len(applied), 3)
            available, detail = repository.ready(role="api")
            self.assertFalse(available)
            self.assertEqual(detail["schemaState"], "INCOMPLETE")
            self.assertEqual(
                detail["missingVersions"],
                [
                    "004_research_results",
                    "005_research_checkpoints",
                    "006_research_worker_lanes",
                    "007_research_workers",
                    "008_job_digest_version_and_worker_claim",
                ],
            )
            self.assertIn("research_results", detail["requiredTablesMissing"])
            self.assertIn("research_workers", detail["requiredTablesMissing"])

            migrate(Database(settings), MIGRATIONS)
            available, detail = repository.ready(role="api")
            self.assertTrue(available, detail)
            self.assertEqual(detail["expectedSchemaVersion"], "008_job_digest_version_and_worker_claim")
            self.assertEqual(detail["expectedSchemaVersionCount"], 8)
            self.assertTrue(detail["permissionsOk"])
        finally:
            drop_schema_and_users(schema, [user])


@unittest.skipUnless(isolated_enabled(), "requires the isolated MySQL 8 test instance")
class ResearchV12MySQLJobTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tag = secrets.token_hex(4)
        cls.schema, cls.migration_user, migration_password, cls.migration_settings = \
            create_schema_and_migration_user(tag)
        cls.api_user = f"a20b_{tag}"
        cls.worker_user = f"w20b_{tag}"
        cls.api_password = secrets.token_urlsafe(24)
        cls.worker_password = secrets.token_urlsafe(24)
        for user, password in ((cls.api_user, cls.api_password), (cls.worker_user, cls.worker_password)):
            execute_admin("CREATE USER %s@'127.0.0.1' IDENTIFIED BY %s", (user, password))
        migrate(Database(cls.migration_settings), MIGRATIONS)
        grant_runtime_users(cls.schema, cls.api_user, cls.worker_user)
        cls.trade_schema = f"t20b_{tag}"
        execute_admin(f"CREATE DATABASE `{cls.trade_schema}`")
        execute_admin(f"CREATE TABLE `{cls.trade_schema}`.trade_sentinel (id INT PRIMARY KEY)")
        execute_admin(f"INSERT INTO `{cls.trade_schema}`.trade_sentinel VALUES (1)")
        cls.base_api_settings = ApiSettings(
            internal_token=TOKEN,
            intake_enabled=True,
            request_max_bytes=2 * 1024 * 1024,
            max_attempts_limit=MAX_ATTEMPTS,
            jobs_database_required=True,
        )
        cls.api_db = db_settings(cls.schema, cls.api_user, cls.api_password, 16)
        cls.worker_db = db_settings(cls.schema, cls.worker_user, cls.worker_password, 16)
        cls.migration_db = db_settings(cls.schema, cls.migration_user, migration_password, 4)
        cls.api_repo = ResearchRepository(Database(cls.api_db))
        cls.worker_repo = ResearchRepository(Database(cls.worker_db))
        cls.admin_repo = ResearchRepository(Database(cls.migration_db))
        cls.service = ResearchJobService(cls.api_repo, MAX_ATTEMPTS)

    @classmethod
    def tearDownClass(cls):
        execute_admin(f"DROP DATABASE IF EXISTS `{cls.trade_schema}`")
        drop_schema_and_users(cls.schema, [cls.migration_user, cls.api_user, cls.worker_user])

    def setUp(self):
        for table in (
            "research_results",
            "research_checkpoints",
            "research_events",
            "research_jobs",
            "research_inputs",
            "research_workers",
            "research_worker_lanes",
        ):
            execute_admin(f"DELETE FROM `{self.schema}`.{table}")
        execute_admin(
            f"INSERT INTO `{self.schema}`.research_worker_lanes (lane) VALUES ('heavy')"
        )
        app.state.api_settings = None
        app.state.research_repository = None

    def tearDown(self):
        app.state.api_settings = None
        app.state.research_repository = None

    def api_settings(self, **changes) -> ApiSettings:
        return replace(self.base_api_settings, **changes)

    def test_duplicate_submission_is_atomic_and_idempotency_conflicts_fail(self):
        barrier = threading.Barrier(8)

        def submit_once():
            barrier.wait()
            return self.service.submit(request(key="same-key", subject="operator:a"))

        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as executor:
            outcomes = list(executor.map(lambda _: submit_once(), range(8)))
        job_ids = {outcome.job["jobId"] for outcome in outcomes}
        self.assertEqual(len(job_ids), 1)
        self.assertEqual(sum(1 for outcome in outcomes if outcome.created), 1)
        replay = self.service.submit(request(key="same-key", subject="operator:a"))
        self.assertFalse(replay.created)
        self.assertEqual(replay.job["jobId"], next(iter(job_ids)))
        with self.assertRaises(IdempotencyConflict):
            self.service.submit(request(key="same-key", subject="operator:a", input_payload=changed_input()))
        other_subject = self.service.submit(request(key="same-key", subject="operator:b"))
        self.assertTrue(other_subject.created)
        self.assertNotEqual(other_subject.job["jobId"], replay.job["jobId"])

    def test_same_key_different_max_attempts_conflicts_and_legacy_digest_is_compatible(self):
        first = self.service.submit(request(key="max-key", max_attempts=2))
        self.assertTrue(first.created)
        self.assertEqual(first.job["requestDigestVersion"], 2)
        replay = self.service.submit(request(key="max-key", max_attempts=2))
        self.assertFalse(replay.created)
        self.assertEqual(replay.job["jobId"], first.job["jobId"])
        with self.assertRaises(IdempotencyConflict):
            self.service.submit(request(key="max-key", max_attempts=4))
        stored = self.api_repo.get_job(first.job["jobId"])
        self.assertEqual(stored["maxAttempts"], 2)

        legacy_payload = {
            "taskType": "MARKET_STATE_4H",
            "algorithmVersion": "research-v12.20A.1",
            "parameters": {"market": "BTC-USDT-SWAP", "timeframe": "4H", "candleCount": 300},
            "inputDigest": stored["inputDigest"].removeprefix("sha256:"),
            "triggerKind": "API",
            "schedule": None,
        }
        legacy_digest = digest_json(legacy_payload)
        execute_admin(
            f"""
            UPDATE `{self.schema}`.research_jobs
            SET request_digest = %s, request_digest_version = 1
            WHERE job_id = %s
            """,
            (legacy_digest, first.job["jobId"]),
        )
        compatible = self.service.submit(request(key="max-key", max_attempts=2))
        self.assertFalse(compatible.created)
        self.assertEqual(compatible.job["jobId"], first.job["jobId"])
        self.assertEqual(compatible.job["requestDigestVersion"], 1)
        with self.assertRaises(IdempotencyConflict):
            self.service.submit(request(key="max-key", max_attempts=4))
        with self.assertRaises(IdempotencyConflict):
            self.service.submit(
                request(key="max-key", max_attempts=2, input_payload=changed_input())
            )

    def test_max_attempts_policy_at_admission_and_execution(self):
        with self.assertRaises(JobRequestError) as rejected:
            ResearchJobService(self.api_repo, 2).submit(
                request(key="admission-limit", max_attempts=3)
            )
        self.assertEqual(rejected.exception.code, "MAX_ATTEMPTS_TOO_HIGH")

        outcome = self.service.submit(request(key="worker-cap", max_attempts=4))
        job_id = outcome.job["jobId"]
        first = self.worker_repo.claim_next("cap-worker", 30, 0, max_attempts_limit=2)
        self.assertEqual(first["jobId"], job_id)
        self.assertEqual(first["maxAttempts"], 4)
        self.assertEqual(first["effectiveMaxAttempts"], 2)
        self.assertEqual(
            self.worker_repo.fail_attempt(
                job_id,
                "cap-worker",
                first["leaseToken"],
                first["attemptNo"],
                "TRANSIENT",
                "first capped failure",
                True,
                0,
                max_attempts_limit=2,
            ),
            "RETRY_WAIT",
        )
        second = self.worker_repo.claim_next("cap-worker", 30, 0, max_attempts_limit=2)
        self.assertEqual(second["attemptNo"], 2)
        self.assertEqual(
            self.worker_repo.fail_attempt(
                job_id,
                "cap-worker",
                second["leaseToken"],
                second["attemptNo"],
                "TRANSIENT",
                "second capped failure",
                True,
                0,
                max_attempts_limit=2,
            ),
            "FAILED",
        )
        job = self.api_repo.get_job(job_id)
        self.assertEqual(job["status"], "FAILED")
        self.assertEqual(job["attemptNo"], 2)
        self.assertEqual(job["maxAttempts"], 4)

    def test_ready_reports_missing_runtime_permission_and_recovers(self):
        tag = secrets.token_hex(4)
        limited_user = f"l20b_{tag}"
        password = secrets.token_urlsafe(24)
        execute_admin("CREATE USER %s@'%%' IDENTIFIED BY %s", (limited_user, password))
        try:
            execute_admin(
                f"GRANT SELECT ON `{self.schema}`.* TO %s@'%%'", (limited_user,)
            )
            execute_admin("FLUSH PRIVILEGES")
            repository = ResearchRepository(
                Database(db_settings(self.schema, limited_user, password, 4))
            )
            available, detail = repository.ready(role="api")
            self.assertFalse(available)
            self.assertEqual(detail["schemaState"], "PERMISSION_DENIED")
            self.assertFalse(detail["permissionsOk"])
            gaps = {gap["table"]: gap["missingPrivileges"] for gap in detail["permissionGaps"]}
            self.assertIn("INSERT", gaps["research_inputs"])
            self.assertIn("UPDATE", gaps["research_jobs"])
            available, detail = repository.ready(role="worker")
            self.assertFalse(available)
            gaps = {gap["table"]: gap["missingPrivileges"] for gap in detail["permissionGaps"]}
            self.assertIn("INSERT", gaps["research_checkpoints"])
            execute_admin(
                f"GRANT INSERT, UPDATE ON `{self.schema}`.* TO %s@'%%'",
                (limited_user,),
            )
            execute_admin("FLUSH PRIVILEGES")
            available, detail = repository.ready(role="api")
            self.assertTrue(available, detail)
            self.assertEqual(detail["schemaState"], "READY")
            available, detail = repository.ready(role="worker")
            self.assertTrue(available, detail)
        finally:
            execute_admin("DROP USER IF EXISTS %s@'%%'", (limited_user,))

    def test_scheduled_dedupe_uses_market_timeframe_close_and_version(self):
        close_at = (
            datetime.fromisoformat(fixture_payload()["candles"][-1]["datetime"])
            + timedelta(hours=4)
        ).isoformat()
        schedule = {"market": "BTC-USDT-SWAP", "timeframe": "4H", "closeAt": close_at}
        first = self.service.submit(request(key="s1", subject="scheduler:a", schedule=schedule))
        second = self.service.submit(request(key="s2", subject="scheduler:b", schedule=schedule))
        self.assertTrue(first.created)
        self.assertFalse(second.created)
        self.assertEqual(first.job["jobId"], second.job["jobId"])
        with self.assertRaises(IdempotencyConflict):
            self.service.submit(
                request(
                    key="s3",
                    subject="scheduler:c",
                    schedule=schedule,
                    input_payload=changed_input(),
                )
            )

    def test_concurrent_claim_allows_only_one_heavy_job(self):
        self.service.submit(request(key="claim-a"))
        self.service.submit(request(key="claim-b"))
        barrier = threading.Barrier(6)

        def claim(index: int):
            barrier.wait()
            return self.worker_repo.claim_next(f"claim-worker-{index}", 30, 0)

        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as executor:
            claims = list(executor.map(claim, range(6)))
        active = [claim for claim in claims if claim is not None]
        self.assertEqual(len(active), 1)
        self.assertEqual(active[0]["attemptNo"], 1)
        status = self.worker_repo.status_summary()
        self.assertTrue(status["heavyLane"]["active"])
        self.assertEqual(status["counts"].get("RUNNING"), 1)
        self.assertEqual(status["counts"].get("QUEUED", 0), 1)
        self.assertEqual(
            self.worker_repo.fail_attempt(
                active[0]["jobId"],
                active[0]["ownerId"],
                active[0]["leaseToken"],
                active[0]["attemptNo"],
                "TEST_STOP",
                "test cleanup",
                False,
                0,
            ),
            "FAILED",
        )

    def test_lease_expiry_resumes_checkpoint_and_rejects_old_attempt_writes(self):
        self.service.submit(request(key="restart", max_attempts=3))
        first = self.worker_repo.claim_next("owner-old", 1, 0)
        self.assertIsNotNone(first)
        saved = []

        def checkpoint(payload, progress):
            saved.append((payload["stage"], progress))
            return self.worker_repo.save_checkpoint(
                first["jobId"],
                "owner-old",
                first["leaseToken"],
                first["attemptNo"],
                payload,
                progress,
            )

        output, quality = compute_market_state_job(
            first["inputPayload"], first["algorithmVersion"], checkpoint
        )
        self.assertEqual(saved, [("input_validated", 20), ("computed", 90)])
        time.sleep(1.3)
        second = self.worker_repo.claim_next("owner-new", 30, 0)
        self.assertEqual(second["jobId"], first["jobId"])
        self.assertEqual(second["attemptNo"], 2)
        self.assertNotEqual(second["leaseToken"], first["leaseToken"])
        self.assertFalse(
            self.worker_repo.heartbeat(
                first["jobId"], "owner-old", first["leaseToken"], first["attemptNo"], 30
            )
        )
        self.assertEqual(
            self.worker_repo.complete_success(
                first["jobId"], "owner-old", first["leaseToken"], first["attemptNo"], output, quality
            ),
            "LEASE_LOST",
        )
        self.assertEqual(
            self.worker_repo.save_checkpoint(
                first["jobId"], "owner-old", first["leaseToken"], first["attemptNo"],
                {"stage": "computed", "progress": 99, "payload": {}}, 99
            ),
            "LEASE_LOST",
        )
        self.assertEqual(
            self.worker_repo.fail_attempt(
                first["jobId"], "owner-old", first["leaseToken"], first["attemptNo"],
                "LATE", "late failure", True, 0
            ),
            "LEASE_LOST",
        )
        called = []

        def must_not_recompute(*_args):
            called.append(True)
            raise AssertionError("a valid computed checkpoint should be reused")

        worker = ResearchWorker(
            self.worker_repo,
            worker_config("owner-new", str(Path(tempfile.gettempdir()) / f"hb-{secrets.token_hex(4)}")),
            compute=must_not_recompute,
        )
        self.assertEqual(worker.process_claim(second), "COMMITTED")
        self.assertEqual(called, [])
        job = self.api_repo.get_job(first["jobId"])
        self.assertEqual(job["status"], "SUCCEEDED")
        self.assertEqual(job["attemptNo"], 2)
        result = self.api_repo.get_result(first["jobId"])
        self.assertEqual(result["attemptNo"], 2)
        self.assertEqual(result["terminalStatus"], "SUCCEEDED")
        self.assertEqual(
            execute_admin(
                f"SELECT COUNT(*) AS count FROM `{self.schema}`.research_results WHERE job_id = %s",
                (first["jobId"],),
            )[0]["count"],
            1,
        )
        events = self.api_repo.list_events(first["jobId"])
        assert_events_ordered(self, events)
        self.assertIn("lease_expired", [event["eventType"] for event in events])
        self.assertEqual(
            self.worker_repo.complete_success(
                first["jobId"], "owner-old", first["leaseToken"], first["attemptNo"], output, quality
            ),
            "LEASE_LOST",
        )

    def test_bad_frozen_input_head_fails_terminally_and_releases_heavy_lane(self):
        bad = self.service.submit(
            request(key="poison-head", input_payload=changed_input())
        )
        good = self.service.submit(request(key="healthy-tail"))
        third = self.service.submit(request(key="after-recovery"))
        bad_job_id = bad.job["jobId"]
        bad_input_id = bad.job["inputId"]
        execute_admin(
            f"""
            UPDATE `{self.schema}`.research_jobs
            SET created_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 10 SECOND)
            WHERE job_id = %s
            """,
            (bad_job_id,),
        )
        execute_admin(
            f"""
            UPDATE `{self.schema}`.research_inputs
            SET canonical_payload = %s
            WHERE input_id = %s
            """,
            ('{"corrupted":true}', bad_input_id),
        )

        claim = self.worker_repo.claim_next("recovery-worker", 30, 0, MAX_ATTEMPTS)
        self.assertIsNotNone(claim)
        self.assertIn(claim["jobId"], {good.job["jobId"], third.job["jobId"]})
        self.assertNotEqual(claim["jobId"], bad_job_id)
        self.assertEqual(claim["attemptNo"], 1)

        bad_job = self.api_repo.get_job(bad_job_id)
        self.assertEqual(bad_job["status"], "FAILED")
        self.assertEqual(bad_job["attemptNo"], 1)
        self.assertEqual(bad_job["lastErrorCode"], "FROZEN_INPUT_DIGEST_MISMATCH")
        self.assertIsNone(bad_job["leaseOwner"])
        self.assertIsNone(bad_job["leaseExpiresAt"])
        bad_result = self.api_repo.get_result(bad_job_id)
        self.assertEqual(bad_result["terminalStatus"], "FAILED")
        self.assertEqual(bad_result["attemptNo"], 1)
        self.assertEqual(bad_result["errorCode"], "FROZEN_INPUT_DIGEST_MISMATCH")
        self.assertIsNone(bad_result["output"])
        bad_events = self.api_repo.list_events(bad_job_id)
        assert_events_ordered(self, bad_events)
        self.assertEqual(
            [event["eventType"] for event in bad_events],
            ["job_queued", "attempt_started", "frozen_input_failed"],
        )
        self.assertEqual(bad_events[-1]["payload"]["terminalStatus"], "FAILED")
        self.assertEqual(
            bad_events[-1]["payload"]["frozenInputFailure"],
            "FROZEN_INPUT_DIGEST_MISMATCH",
        )

        output, quality = compute_market_state_job(
            claim["inputPayload"], claim["algorithmVersion"], lambda *_args: "SAVED"
        )
        self.assertEqual(
            self.worker_repo.complete_success(
                bad_job_id,
                "recovery-worker",
                "stale-token",
                1,
                output,
                quality,
            ),
            "LEASE_LOST",
        )
        self.assertEqual(
            self.worker_repo.complete_success(
                claim["jobId"],
                "recovery-worker",
                claim["leaseToken"],
                claim["attemptNo"],
                output,
                quality,
            ),
            "COMMITTED",
        )
        status = self.worker_repo.status_summary()
        self.assertFalse(status["heavyLane"]["active"])
        self.assertEqual(status["counts"].get("RUNNING", 0), 0)
        self.assertEqual(status["counts"].get("FAILED"), 1)
        self.assertEqual(status["counts"].get("SUCCEEDED"), 1)

        following = self.worker_repo.claim_next(
            "recovery-worker-2", 30, 0, MAX_ATTEMPTS
        )
        self.assertIsNotNone(following)
        self.assertEqual(following["jobId"], third.job["jobId"])
        self.assertEqual(
            self.worker_repo.fail_attempt(
                following["jobId"],
                following["ownerId"],
                following["leaseToken"],
                following["attemptNo"],
                "TEST_STOP",
                "test cleanup",
                False,
                0,
                max_attempts_limit=MAX_ATTEMPTS,
            ),
            "FAILED",
        )

    def test_missing_frozen_input_row_fails_terminally_without_blocking_queue(self):
        outcome = self.service.submit(
            request(key="missing-frozen-row", input_payload=changed_input())
        )
        input_id = outcome.job["inputId"]
        connection = admin_connection()
        try:
            with connection.cursor() as cursor:
                cursor.execute("SET FOREIGN_KEY_CHECKS=0")
                cursor.execute(
                    f"DELETE FROM `{self.schema}`.research_inputs WHERE input_id = %s",
                    (input_id,),
                )
                cursor.execute("SET FOREIGN_KEY_CHECKS=1")
        finally:
            connection.close()
        self.assertIsNone(
            self.worker_repo.claim_next("missing-worker", 30, 0, MAX_ATTEMPTS)
        )
        job = self.api_repo.get_job(outcome.job["jobId"])
        self.assertEqual(job["status"], "FAILED")
        self.assertEqual(job["attemptNo"], 1)
        self.assertEqual(job["lastErrorCode"], "FROZEN_INPUT_MISSING")
        result = self.api_repo.get_result(outcome.job["jobId"])
        self.assertEqual(result["terminalStatus"], "FAILED")
        self.assertEqual(result["errorCode"], "FROZEN_INPUT_MISSING")
        status = self.worker_repo.status_summary()
        self.assertFalse(status["heavyLane"]["active"])
        self.assertEqual(status["inFlight"]["count"], 0)

    def test_temporary_database_error_rolls_back_claim_and_stays_retryable(self):
        outcome = self.service.submit(request(key="temporary-db-error"))
        job_id = outcome.job["jobId"]
        with patch(
            "research_v12.repository._decode_frozen_input",
            side_effect=pymysql.err.OperationalError(2013, "lost connection"),
        ):
            with self.assertRaises(pymysql.MySQLError):
                self.worker_repo.claim_next("retryable-worker", 30, 0, MAX_ATTEMPTS)
        job = self.api_repo.get_job(job_id)
        self.assertEqual(job["status"], "QUEUED")
        self.assertEqual(job["attemptNo"], 0)
        self.assertIsNone(job["leaseOwner"])
        self.assertEqual(job["nextEventSeq"], 1)
        self.assertEqual(
            [event["eventType"] for event in self.api_repo.list_events(job_id)],
            ["job_queued"],
        )
        self.assertIsNone(self.api_repo.get_result(job_id))
        status = self.worker_repo.status_summary()
        self.assertFalse(status["heavyLane"]["active"])
        self.assertEqual(status["inFlight"]["count"], 0)

        claim = self.worker_repo.claim_next("retryable-worker", 30, 0, MAX_ATTEMPTS)
        self.assertIsNotNone(claim)
        self.assertEqual(claim["jobId"], job_id)
        self.assertEqual(claim["attemptNo"], 1)
        self.assertEqual(
            self.worker_repo.fail_attempt(
                job_id,
                claim["ownerId"],
                claim["leaseToken"],
                claim["attemptNo"],
                "TEST_STOP",
                "test cleanup",
                False,
                0,
                max_attempts_limit=MAX_ATTEMPTS,
            ),
            "FAILED",
        )

    def test_status_distinguishes_heartbeat_claim_and_consumable_state(self):
        self.service.submit(request(key="paused-queue"))
        self.worker_repo.touch_worker("idle-worker", 10, None, claim_enabled=False)
        status = self.worker_repo.status_summary()
        self.assertEqual(status["workerHeartbeatState"], "FRESH")
        self.assertTrue(status["heartbeat"]["at"])
        self.assertEqual(status["claimState"], "PAUSED")
        self.assertFalse(status["claimEnabled"])
        self.assertEqual(status["queueLength"], 1)
        self.assertEqual(status["executableQueueLength"], 0)
        self.assertEqual(status["queueState"], "PAUSED_CLAIMS")
        self.assertEqual(status["consumable"]["executableJobCount"], 0)
        self.assertEqual(status["drain"]["state"], "DRAINED")
        self.assertEqual(status["workers"][0]["heartbeatState"], "FRESH")
        self.assertFalse(status["workers"][0]["claimEnabled"])

        self.worker_repo.touch_worker("idle-worker", 10, None, claim_enabled=True)
        status = self.worker_repo.status_summary()
        self.assertEqual(status["claimState"], "OPEN")
        self.assertTrue(status["claimEnabled"])
        self.assertEqual(status["executableQueueLength"], 1)
        self.assertEqual(status["queueState"], "READY")
        self.assertEqual(status["consumable"]["executableJobCount"], 1)

        execute_admin(
            f"""
            UPDATE `{self.schema}`.research_workers
            SET heartbeat_at = TIMESTAMPADD(HOUR, 1, UTC_TIMESTAMP(6)),
                expires_at = TIMESTAMPADD(HOUR, 2, UTC_TIMESTAMP(6))
            WHERE worker_id = 'idle-worker'
            """
        )
        status = self.worker_repo.status_summary()
        self.assertEqual(status["workerHeartbeatState"], "FUTURE")
        self.assertEqual(status["heartbeat"]["state"], "FUTURE")
        self.assertEqual(status["workers"][0]["heartbeatState"], "FUTURE")
        self.worker_repo.touch_worker("idle-worker", 10, None, claim_enabled=True)

        claim = self.worker_repo.claim_next("idle-worker", 30, 0, MAX_ATTEMPTS)
        self.assertIsNotNone(claim)
        status = self.worker_repo.status_summary()
        self.assertEqual(status["inFlight"]["count"], 1)
        self.assertEqual(status["inFlight"]["expiredLeaseCount"], 0)
        self.assertEqual(status["drain"]["state"], "ACTIVE")
        self.assertTrue(status["heavyLane"]["active"])
        self.assertEqual(status["queueLength"], 0)
        self.assertEqual(status["executableQueueLength"], 0)
        self.assertEqual(status["queueState"], "EMPTY")
        self.assertEqual(
            self.worker_repo.fail_attempt(
                claim["jobId"],
                claim["ownerId"],
                claim["leaseToken"],
                claim["attemptNo"],
                "TEST_STOP",
                "test cleanup",
                False,
                0,
                max_attempts_limit=MAX_ATTEMPTS,
            ),
            "FAILED",
        )
        status = self.worker_repo.status_summary()
        self.assertEqual(status["inFlight"]["count"], 0)
        self.assertEqual(status["drain"]["state"], "DRAINED")
        self.assertFalse(status["heavyLane"]["active"])

    def test_rollback_pause_then_restart_reclaims_checkpoint_and_keeps_history(self):
        outcome = self.service.submit(request(key="rollback-restart"))
        job_id = outcome.job["jobId"]
        output, quality = compute_market_state_job(
            fixture_payload(), outcome.job["algorithmVersion"], lambda *_args: "SAVED"
        )
        first = self.worker_repo.claim_next("worker-before-rollback", 1, 0, MAX_ATTEMPTS)
        self.assertEqual(first["jobId"], job_id)

        self.assertEqual(
            self.worker_repo.save_checkpoint(
                job_id,
                first["ownerId"],
                first["leaseToken"],
                first["attemptNo"],
                {
                    "stage": "computed",
                    "progress": 90,
                    "payload": {"output": output, "dataQuality": quality},
                },
                90,
            ),
            "SAVED",
        )
        self.worker_repo.touch_worker("paused-worker", 10, None, claim_enabled=False)
        time.sleep(1.3)
        paused = self.worker_repo.status_summary()
        self.assertEqual(paused["counts"].get("RUNNING"), 1)
        self.assertEqual(paused["inFlight"]["expiredLeaseCount"], 1)
        self.assertEqual(paused["inFlight"]["pendingRecoveryCount"], 1)
        self.assertEqual(paused["drain"]["state"], "PENDING_RECOVERY")
        self.assertEqual(paused["claimState"], "PAUSED")
        self.assertEqual(paused["queueState"], "EMPTY")
        self.assertEqual(paused["executableQueueLength"], 0)
        self.assertTrue(paused["inFlight"]["jobs"][0]["leaseExpired"])
        self.assertEqual(paused["inFlight"]["jobs"][0]["jobId"], job_id)
        self.assertEqual(paused["inFlight"]["jobs"][0]["attemptNo"], 1)
        self.assertFalse(paused["heavyLane"]["active"])

        second = self.worker_repo.claim_next("worker-after-rollback", 30, 0, MAX_ATTEMPTS)
        self.assertEqual(second["jobId"], job_id)
        self.assertEqual(second["attemptNo"], 2)
        self.assertNotEqual(second["leaseToken"], first["leaseToken"])
        called = []

        def must_not_recompute(*_args):
            called.append(True)
            raise AssertionError("rollback resume should reuse the valid computed checkpoint")

        worker = ResearchWorker(
            self.worker_repo,
            worker_config(
                "worker-after-rollback",
                str(Path(tempfile.gettempdir()) / f"hb-{secrets.token_hex(4)}"),
            ),
            compute=must_not_recompute,
        )
        self.assertEqual(worker.process_claim(second), "COMMITTED")
        self.assertEqual(called, [])
        job = self.api_repo.get_job(job_id)
        self.assertEqual(job["status"], "SUCCEEDED")
        self.assertEqual(job["attemptNo"], 2)
        result = self.api_repo.get_result(job_id)
        self.assertEqual(result["attemptNo"], 2)
        self.assertEqual(result["terminalStatus"], "SUCCEEDED")
        events = self.api_repo.list_events(job_id)
        assert_events_ordered(self, events)
        event_types = [event["eventType"] for event in events]
        self.assertEqual(event_types.count("attempt_started"), 2)
        self.assertIn("lease_expired", event_types)
        self.assertIn("checkpoint_saved", event_types)
        self.assertIn("succeeded", event_types)
        counts = execute_admin(
            f"""
            SELECT
              (SELECT COUNT(*) FROM `{self.schema}`.research_inputs) AS inputs,
              (SELECT COUNT(*) FROM `{self.schema}`.research_jobs) AS jobs,
              (SELECT COUNT(*) FROM `{self.schema}`.research_events) AS events,
              (SELECT COUNT(*) FROM `{self.schema}`.research_checkpoints) AS checkpoints,
              (SELECT COUNT(*) FROM `{self.schema}`.research_results) AS results
            """
        )[0]
        self.assertEqual(counts["inputs"], 1)
        self.assertEqual(counts["jobs"], 1)
        self.assertEqual(counts["results"], 1)
        self.assertEqual(counts["checkpoints"], 1)
        self.assertGreaterEqual(counts["events"], 6)

    def test_retry_budget_is_enforced_without_creating_new_jobs(self):
        outcome = self.service.submit(request(key="retry-limit", max_attempts=2))
        job_id = outcome.job["jobId"]
        first = self.worker_repo.claim_next("retry-worker", 30, 0)
        self.assertEqual(
            self.worker_repo.fail_attempt(
                job_id, "retry-worker", first["leaseToken"], first["attemptNo"],
                "TRANSIENT", "first failure", True, 0
            ),
            "RETRY_WAIT",
        )
        second = self.worker_repo.claim_next("retry-worker", 30, 0)
        self.assertEqual(second["attemptNo"], 2)
        self.assertEqual(
            self.worker_repo.fail_attempt(
                job_id, "retry-worker", second["leaseToken"], second["attemptNo"],
                "TRANSIENT", "second failure", True, 0
            ),
            "FAILED",
        )
        self.assertIsNone(self.worker_repo.claim_next("retry-worker", 30, 0))
        job = self.api_repo.get_job(job_id)
        result = self.api_repo.get_result(job_id)
        self.assertEqual(job["status"], "FAILED")
        self.assertEqual(job["attemptNo"], 2)
        self.assertEqual(result["terminalStatus"], "FAILED")
        self.assertEqual(result["errorCode"], "TRANSIENT")
        self.assertEqual(
            execute_admin(
                f"SELECT COUNT(*) AS count FROM `{self.schema}`.research_jobs"
            )[0]["count"],
            1,
        )
        assert_events_ordered(self, self.api_repo.list_events(job_id))

    def test_api_queue_cancel_query_and_disabled_gates(self):
        with TestClient(app) as client:
            app.state.api_settings = self.api_settings()
            app.state.research_repository = self.api_repo
            headers = {"X-Research-Service-Token": TOKEN}
            ready = client.get("/health/ready")
            self.assertEqual(ready.status_code, 200, ready.text)
            self.assertTrue(ready.json()["checks"]["jobsDatabase"]["available"])
            jobs_database = ready.json()["checks"]["jobsDatabase"]
            self.assertEqual(len(jobs_database["schemaVersions"]), 8)
            self.assertEqual(jobs_database["schemaState"], "READY")
            self.assertEqual(
                jobs_database["expectedSchemaVersion"],
                "008_job_digest_version_and_worker_claim",
            )
            self.assertTrue(jobs_database["permissionsOk"])
            worker_ready, worker_detail = self.worker_repo.ready(role="worker")
            self.assertTrue(worker_ready, worker_detail)
            self.assertEqual(worker_detail["schemaState"], "READY")
            self.assertTrue(worker_detail["permissionsOk"])
            self.assertEqual(
                client.post("/internal/v1/jobs", json=job_body(key="no-token")).status_code,
                401,
            )
            submitted = client.post(
                "/internal/v1/jobs",
                json=job_body(key="api-cancel"),
                headers=headers,
            )
            self.assertEqual(submitted.status_code, 202, submitted.text)
            job_id = submitted.json()["jobId"]
            cancelled = client.post(
                f"/internal/v1/jobs/{job_id}/cancel",
                json={"subject": "operator:test", "requestedBy": "operator:test"},
                headers=headers,
            )
            self.assertEqual(cancelled.status_code, 202, cancelled.text)
            self.assertEqual(cancelled.json()["status"], "CANCELLED")
            self.assertTrue(cancelled.json()["cancelRequested"])
            wrong_subject = client.post(
                f"/internal/v1/jobs/{job_id}/cancel",
                json={"subject": "operator:other", "requestedBy": "operator:other"},
                headers=headers,
            )
            self.assertEqual(wrong_subject.status_code, 404)
            result = client.get(f"/internal/v1/jobs/{job_id}/result", headers=headers)
            self.assertEqual(result.status_code, 200, result.text)
            self.assertEqual(result.json()["terminalStatus"], "CANCELLED")
            events = client.get(f"/internal/v1/jobs/{job_id}/events", headers=headers)
            self.assertTrue(events.json()["terminal"])
            assert_events_ordered(self, events.json()["events"])
            app.state.api_settings = self.api_settings(intake_enabled=False)
            disabled = client.post(
                "/internal/v1/jobs",
                json=job_body(key="closed-intake"),
                headers=headers,
            )
            self.assertEqual(disabled.status_code, 503)
            self.assertEqual(
                client.get(f"/internal/v1/jobs/{job_id}", headers=headers).status_code,
                200,
            )
            app.state.api_settings = self.api_settings(internal_token="")
            self.assertEqual(
                client.post(
                    "/internal/v1/jobs",
                    json=job_body(key="token-not-configured"),
                    headers=headers,
                ).status_code,
                503,
            )

    def test_running_cancel_is_cooperative_and_success_cannot_overwrite_it(self):
        outcome = self.service.submit(request(key="running-cancel"))
        job_id = outcome.job["jobId"]
        claim = self.worker_repo.claim_next("cancel-worker", 30, 0)
        with TestClient(app) as client:
            app.state.api_settings = self.api_settings()
            app.state.research_repository = self.api_repo
            headers = {"X-Research-Service-Token": TOKEN}
            response = client.post(
                f"/internal/v1/jobs/{job_id}/cancel",
                json={"subject": "operator:test", "requestedBy": "operator:test"},
                headers=headers,
            )
        self.assertEqual(response.status_code, 202, response.text)
        self.assertEqual(response.json()["status"], "RUNNING")
        self.assertTrue(response.json()["cancelRequested"])
        self.assertEqual(
            self.worker_repo.save_checkpoint(
                job_id,
                "cancel-worker",
                claim["leaseToken"],
                claim["attemptNo"],
                {"stage": "input_validated", "progress": 20, "payload": {}},
                20,
            ),
            "CANCEL_REQUESTED",
        )
        output, quality = compute_market_state_job(
            claim["inputPayload"], claim["algorithmVersion"], lambda *_args: "SAVED"
        )
        self.assertEqual(
            self.worker_repo.complete_success(
                job_id, "cancel-worker", claim["leaseToken"], claim["attemptNo"], output, quality
            ),
            "CANCEL_REQUESTED",
        )
        self.assertEqual(
            self.worker_repo.complete_cancelled(
                job_id, "cancel-worker", claim["leaseToken"], claim["attemptNo"]
            ),
            "COMMITTED",
        )
        self.assertEqual(self.api_repo.get_job(job_id)["status"], "CANCELLED")
        self.assertEqual(self.api_repo.get_result(job_id)["terminalStatus"], "CANCELLED")
        self.assertEqual(
            self.worker_repo.complete_success(
                job_id, "cancel-worker", claim["leaseToken"], claim["attemptNo"], output, quality
            ),
            "LEASE_LOST",
        )

    def test_success_and_terminal_result_commit_atomically(self):
        outcome = self.service.submit(request(key="atomic"))
        job_id = outcome.job["jobId"]
        claim = self.worker_repo.claim_next("atomic-worker", 30, 0)
        output, quality = compute_market_state_job(
            claim["inputPayload"], claim["algorithmVersion"], lambda *_args: "SAVED"
        )
        before = self.api_repo.get_job(job_id)
        trigger = f"fail_result_{secrets.token_hex(4)}"
        execute_admin(
            f"""
            CREATE TRIGGER `{self.schema}`.`{trigger}`
            BEFORE INSERT ON `{self.schema}`.research_results
            FOR EACH ROW SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'injected result failure'
            """
        )
        try:
            with self.assertRaises(pymysql.MySQLError):
                self.worker_repo.complete_success(
                    job_id,
                    "atomic-worker",
                    claim["leaseToken"],
                    claim["attemptNo"],
                    output,
                    quality,
                )
            after_failure = self.api_repo.get_job(job_id)
            self.assertEqual(after_failure["status"], "RUNNING")
            self.assertEqual(after_failure["nextEventSeq"], before["nextEventSeq"])
            self.assertIsNone(self.api_repo.get_result(job_id))
        finally:
            execute_admin(f"DROP TRIGGER `{self.schema}`.`{trigger}`")
        self.assertEqual(
            self.worker_repo.complete_success(
                job_id,
                "atomic-worker",
                claim["leaseToken"],
                claim["attemptNo"],
                output,
                quality,
            ),
            "COMMITTED",
        )
        self.assertEqual(self.api_repo.get_job(job_id)["status"], "SUCCEEDED")
        self.assertEqual(self.api_repo.get_result(job_id)["terminalStatus"], "SUCCEEDED")

    def test_worker_loop_executes_job_and_writes_health_heartbeat(self):
        outcome = self.service.submit(request(key="worker-loop"))
        heartbeat = Path(tempfile.gettempdir()) / f"hb-loop-{secrets.token_hex(4)}"
        stop = threading.Event()
        settings = worker_config("loop-worker", str(heartbeat))
        worker = ResearchWorker(self.worker_repo, settings, stop_event=stop)
        thread = threading.Thread(target=worker.run, daemon=True)
        thread.start()
        deadline = time.monotonic() + 30
        job = None
        while time.monotonic() < deadline:
            job = self.api_repo.get_job(outcome.job["jobId"])
            if job["status"] in {"SUCCEEDED", "FAILED", "CANCELLED"}:
                break
            time.sleep(0.2)
        stop.set()
        thread.join(timeout=10)
        self.assertFalse(thread.is_alive())
        self.assertEqual(job["status"], "SUCCEEDED")
        self.assertEqual(self.api_repo.get_result(outcome.job["jobId"])["terminalStatus"], "SUCCEEDED")
        self.assertTrue(heartbeat.is_file())
        self.assertTrue(health(settings))
        workers = self.api_repo.status_summary()["workers"]
        worker_row = next(row for row in workers if row["workerId"] == "loop-worker")
        self.assertFalse(worker_row["active"])
        self.assertFalse(worker_row["claimEnabled"])
        self.assertIsNone(worker_row["currentJobId"])

    def test_backlog_and_held_lane_do_not_block_api_reads(self):
        jobs = []
        for index in range(20):
            jobs.append(self.service.submit(request(key=f"backlog-{index}")).job["jobId"])
        held = self.worker_repo.claim_next("held-worker", 30, 0)
        with TestClient(app) as client:
            app.state.api_settings = self.api_settings()
            app.state.research_repository = self.api_repo
            headers = {"X-Research-Service-Token": TOKEN}
            started = time.monotonic()
            status = client.get("/internal/v1/status", headers=headers)
            listed = client.get("/internal/v1/jobs?limit=50", headers=headers)
            events = client.get(f"/internal/v1/jobs/{held['jobId']}/events", headers=headers)
            elapsed = time.monotonic() - started
        self.assertEqual(status.status_code, 200, status.text)
        self.assertEqual(status.json()["counts"].get("RUNNING"), 1)
        self.assertEqual(status.json()["counts"].get("QUEUED"), 19)
        self.assertEqual(listed.status_code, 200)
        self.assertEqual(listed.json()["count"], 20)
        self.assertEqual(events.status_code, 200)
        self.assertLess(elapsed, 3.0)
        self.assertEqual(
            self.worker_repo.fail_attempt(
                held["jobId"], "held-worker", held["leaseToken"], held["attemptNo"],
                "TEST_STOP", "test cleanup", False, 0
            ),
            "FAILED",
        )

    def test_rollback_flags_stop_intake_and_claim_but_keep_progress_and_tables(self):
        outcome = self.service.submit(request(key="rollback"))
        job_id = outcome.job["jobId"]
        claim = self.worker_repo.claim_next("rollback-worker", 30, 0)
        self.assertEqual(
            self.worker_repo.save_checkpoint(
                job_id,
                "rollback-worker",
                claim["leaseToken"],
                claim["attemptNo"],
                {"stage": "input_validated", "progress": 20, "payload": {}},
                20,
            ),
            "SAVED",
        )
        before = self.api_repo.get_job(job_id)
        with TestClient(app) as client:
            app.state.api_settings = self.api_settings(intake_enabled=False)
            app.state.research_repository = self.api_repo
            headers = {"X-Research-Service-Token": TOKEN}
            self.assertEqual(
                client.post(
                    "/internal/v1/jobs",
                    json=job_body(key="while-rolled-back"),
                    headers=headers,
                ).status_code,
                503,
            )
            preserved = client.get(f"/internal/v1/jobs/{job_id}", headers=headers)
            self.assertEqual(preserved.status_code, 200)
            self.assertEqual(preserved.json()["checkpointNo"], before["checkpointNo"])
            self.assertEqual(preserved.json()["progress"], 20)
        stop = threading.Event()
        worker = ResearchWorker(
            self.worker_repo,
            worker_config(
                "disabled-worker",
                str(Path(tempfile.gettempdir()) / f"hb-{secrets.token_hex(4)}"),
                claim_enabled=False,
            ),
            stop_event=stop,
        )
        thread = threading.Thread(target=worker.run, daemon=True)
        thread.start()
        time.sleep(0.35)
        stop.set()
        thread.join(timeout=5)
        after = self.api_repo.get_job(job_id)
        self.assertEqual(after["attemptNo"], before["attemptNo"])
        self.assertEqual(after["nextEventSeq"], before["nextEventSeq"])
        self.assertEqual(after["status"], "RUNNING")
        self.assertEqual(
            self.worker_repo.cancel_job(job_id, "operator:test", "operator:test")["status"],
            "RUNNING",
        )
        self.assertEqual(
            self.worker_repo.complete_cancelled(
                job_id,
                "rollback-worker",
                claim["leaseToken"],
                claim["attemptNo"],
            ),
            "COMMITTED",
        )

    def test_runtime_users_cannot_read_trade_table_or_run_ddl_and_delete(self):
        for settings in (self.api_db, self.worker_db):
            connection = pymysql.connect(
                host=settings.host,
                port=settings.port,
                user=settings.user,
                password=settings.password,
                database=settings.database,
                charset="utf8mb4",
                autocommit=True,
                cursorclass=DictCursor,
            )
            try:
                with connection.cursor() as cursor:
                    cursor.execute(f"SELECT COUNT(*) AS count FROM `{self.schema}`.research_jobs")
                    self.assertEqual(cursor.fetchone()["count"], 0)
                    forbidden = [
                        f"SELECT COUNT(*) FROM `{self.trade_schema}`.trade_sentinel",
                        f"DELETE FROM `{self.schema}`.research_events",
                        f"CREATE TABLE `{self.schema}`.forbidden_{secrets.token_hex(3)} (id INT)",
                    ]
                    for sql in forbidden:
                        with self.assertRaises(pymysql.err.OperationalError) as denied:
                            cursor.execute(sql)
                        self.assertEqual(denied.exception.args[0], 1142)
            finally:
                connection.close()


if __name__ == "__main__":
    unittest.main()
