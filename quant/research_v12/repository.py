from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
import os
from typing import Any
from uuid import uuid4

import pymysql

from . import LEGACY_TASK_TYPE, SERVICE_VERSION, TASK_TYPE
from .canonical import canonical_json, digest_json, digest_text
from .db import Database, mysql_error_code, parse_json, utc_iso
from .migration_contract import (
    EXPECTED_SCHEMA_VERSION_COUNT,
    LATEST_SCHEMA_VERSION,
    MIGRATION_CHECKSUMS,
    MIGRATION_VERSIONS,
)


STATUSES = {"QUEUED", "RUNNING", "RETRY_WAIT", "SUCCEEDED", "FAILED", "CANCELLED"}
TERMINAL_STATUSES = {"SUCCEEDED", "FAILED", "CANCELLED"}
CHECKPOINT_SCHEMA_VERSION = "1"

REQUIRED_TABLES = (
    "schema_migrations",
    "research_inputs",
    "research_jobs",
    "research_events",
    "research_results",
    "research_checkpoints",
    "research_worker_lanes",
    "research_workers",
)

ROLE_REQUIRED_PRIVILEGES: dict[str, dict[str, frozenset[str]]] = {
    "api": {
        "schema_migrations": frozenset({"SELECT"}),
        "research_inputs": frozenset({"SELECT", "INSERT"}),
        "research_jobs": frozenset({"SELECT", "INSERT", "UPDATE"}),
        "research_events": frozenset({"SELECT", "INSERT"}),
        "research_results": frozenset({"SELECT", "INSERT"}),
        "research_worker_lanes": frozenset({"SELECT", "UPDATE"}),
        "research_workers": frozenset({"SELECT"}),
    },
    "worker": {
        "schema_migrations": frozenset({"SELECT"}),
        "research_inputs": frozenset({"SELECT"}),
        "research_jobs": frozenset({"SELECT", "UPDATE"}),
        "research_events": frozenset({"SELECT", "INSERT"}),
        "research_results": frozenset({"SELECT", "INSERT"}),
        "research_checkpoints": frozenset({"SELECT", "INSERT"}),
        "research_worker_lanes": frozenset({"SELECT", "UPDATE"}),
        "research_workers": frozenset({"SELECT", "INSERT", "UPDATE"}),
    },
}


class IdempotencyConflict(RuntimeError):
    pass


class RepositoryError(RuntimeError):
    pass


class FrozenInputError(RepositoryError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


@dataclass(frozen=True)
class Submission:
    task_type: str
    subject: str
    idempotency_key: str
    algorithm_version: str
    parameters: dict[str, Any]
    input_payload: dict[str, Any]
    input_digest: str
    request_digest: str
    legacy_request_digest: str
    request_digest_version: int
    max_attempts: int
    trigger_kind: str
    schedule_market: str | None
    schedule_timeframe: str | None
    schedule_close_at: str | None


@dataclass(frozen=True)
class SubmitResult:
    job: dict[str, Any]
    created: bool


def _json_text(value: Any) -> str:
    return canonical_json(value)


def _job_dict(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "jobId": row["job_id"],
        "taskType": row["task_type"],
        "subject": row["subject_id"],
        "idempotencyKey": row["idempotency_key"],
        "requestDigest": row["request_digest"],
        "requestDigestVersion": int(row.get("request_digest_version") or 1),
        "inputId": row["input_id"],
        "inputDigest": "sha256:" + row["input_digest"],
        "algorithmVersion": row["algorithm_version"],
        "parameters": parse_json(row["parameters"], {}),
        "parametersDigest": row["parameters_digest"],
        "triggerKind": row["trigger_kind"],
        "schedule": (
            {
                "market": row["schedule_market"],
                "timeframe": row["schedule_timeframe"],
                "closeAt": utc_iso(row["schedule_close_at"]),
            }
            if row["schedule_close_at"] is not None
            else None
        ),
        "status": row["status"],
        "priority": row["priority"],
        "availableAt": utc_iso(row["available_at"]),
        "maxAttempts": row["max_attempts"],
        "attemptNo": row["attempt_no"],
        "leaseOwner": row["lease_owner"],
        "leaseExpiresAt": utc_iso(row["lease_expires_at"]),
        "heartbeatAt": utc_iso(row["heartbeat_at"]),
        "cancelRequestedAt": utc_iso(row["cancel_requested_at"]),
        "cancelRequestedBy": row["cancel_requested_by"],
        "progress": row["progress"],
        "nextEventSeq": row["next_event_seq"],
        "checkpointNo": row["checkpoint_no"],
        "checkpointDigest": row["checkpoint_digest"],
        "lastErrorCode": row["last_error_code"],
        "lastErrorMessage": row["last_error_message"],
        "createdAt": utc_iso(row["created_at"]),
        "updatedAt": utc_iso(row["updated_at"]),
        "finishedAt": utc_iso(row["finished_at"]),
    }


def _event_dict(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "jobId": row["job_id"],
        "seq": row["seq"],
        "eventType": row["event_type"],
        "attemptNo": row["attempt_no"],
        "progress": row["progress"],
        "payload": parse_json(row["payload"], {}),
        "createdAt": utc_iso(row["created_at"]),
    }


def _result_dict(row: dict[str, Any]) -> dict[str, Any]:
    canonical_output = row.get("canonical_output")
    if canonical_output is not None and digest_text(canonical_output) != row["output_digest"]:
        raise RepositoryError("result output digest does not match canonical output")
    return {
        "jobId": row["job_id"],
        "terminalStatus": row["terminal_status"],
        "attemptNo": row["attempt_no"],
        "inputDigest": "sha256:" + row["input_digest"],
        "algorithmVersion": row["algorithm_version"],
        "dataQuality": parse_json(row["data_quality"], {}),
        "output": parse_json(
            canonical_output if canonical_output is not None else row["output"],
            None,
        ),
        "errorCode": row["error_code"],
        "errorMessage": row["error_message"],
        "outputDigest": "sha256:" + row["output_digest"] if row["output_digest"] else None,
        "createdAt": utc_iso(row["created_at"]),
    }


def _decode_frozen_input(frozen: dict[str, Any] | None, expected_digest: str) -> dict[str, Any]:
    if frozen is None:
        raise FrozenInputError(
            "FROZEN_INPUT_MISSING",
            "frozen input row is missing for the job",
        )
    if frozen.get("input_digest") != expected_digest:
        raise FrozenInputError(
            "FROZEN_INPUT_DIGEST_MISMATCH",
            "frozen input row digest differs from the job input digest",
        )
    canonical_payload = frozen.get("canonical_payload")
    try:
        payload = parse_json(canonical_payload)
    except (TypeError, ValueError) as error:
        raise FrozenInputError(
            "FROZEN_INPUT_INVALID",
            "frozen input is not valid JSON",
        ) from error
    if not isinstance(payload, dict):
        raise FrozenInputError(
            "FROZEN_INPUT_INVALID",
            "frozen input must be a JSON object",
        )
    try:
        canonical_expected = _json_text(payload)
    except (TypeError, ValueError) as error:
        raise FrozenInputError(
            "FROZEN_INPUT_INVALID",
            "frozen input is not finite JSON",
        ) from error
    if canonical_payload != canonical_expected:
        raise FrozenInputError(
            "FROZEN_INPUT_NONCANONICAL",
            "frozen input is not in canonical JSON form",
        )
    if digest_text(canonical_payload) != expected_digest:
        raise FrozenInputError(
            "FROZEN_INPUT_DIGEST_MISMATCH",
            "frozen input content digest does not match the job input digest",
        )
    return payload


def _grantee_matches_user(grantee: str, current_user: str) -> bool:
    user_name, _, host = current_user.rpartition("@")
    if not grantee.startswith("'") or "'@'" not in grantee:
        return False
    grant_user, grant_host = grantee[1:].split("'@'", 1)
    grant_host = grant_host.rstrip("'")
    return grant_user == user_name and grant_host.lower() in {host.lower(), "%"}


class ResearchRepository:
    def __init__(self, database: Database):
        self.database = database

    def _permission_gaps(self, cursor, role: str) -> list[dict[str, Any]]:
        cursor.execute("SELECT CURRENT_USER() AS current_user_name")
        current_user = cursor.fetchone()["current_user_name"]

        cursor.execute(
            "SELECT GRANTEE, PRIVILEGE_TYPE FROM information_schema.USER_PRIVILEGES"
        )
        global_privileges = {
            row["PRIVILEGE_TYPE"].upper()
            for row in cursor.fetchall()
            if _grantee_matches_user(row["GRANTEE"], current_user)
        }
        cursor.execute(
            """
            SELECT GRANTEE, PRIVILEGE_TYPE FROM information_schema.SCHEMA_PRIVILEGES
            WHERE TABLE_SCHEMA = DATABASE()
            """
        )
        schema_privileges = {
            row["PRIVILEGE_TYPE"].upper()
            for row in cursor.fetchall()
            if _grantee_matches_user(row["GRANTEE"], current_user)
        }
        cursor.execute(
            """
            SELECT GRANTEE, TABLE_NAME, PRIVILEGE_TYPE
            FROM information_schema.TABLE_PRIVILEGES
            WHERE TABLE_SCHEMA = DATABASE()
            """
        )
        table_privileges: dict[str, set[str]] = {}
        for row in cursor.fetchall():
            if not _grantee_matches_user(row["GRANTEE"], current_user):
                continue
            table_privileges.setdefault(row["TABLE_NAME"], set()).add(
                row["PRIVILEGE_TYPE"].upper()
            )

        if "ALL PRIVILEGES" in global_privileges:
            global_privileges = {"ALL PRIVILEGES"}
        default_privileges = set(global_privileges)
        if "ALL PRIVILEGES" in schema_privileges:
            default_privileges = {"ALL PRIVILEGES"}
        default_privileges |= schema_privileges

        gaps: list[dict[str, Any]] = []
        for table, required in ROLE_REQUIRED_PRIVILEGES[role].items():
            available = set(default_privileges)
            if "ALL PRIVILEGES" not in available:
                available |= table_privileges.get(table, set())
            missing = sorted(required - available)
            if missing:
                gaps.append({"table": table, "missingPrivileges": missing})
        return gaps

    def ready(self, role: str | None = None) -> tuple[bool, dict[str, Any]]:
        runtime_role = (
            role or os.environ.get("RESEARCH_RUNTIME_ROLE", "api")
        ).strip().lower()
        detail: dict[str, Any] = {
            "expectedSchemaVersion": LATEST_SCHEMA_VERSION,
            "expectedSchemaVersionCount": EXPECTED_SCHEMA_VERSION_COUNT,
            "runtimeRole": runtime_role,
        }
        if runtime_role not in ROLE_REQUIRED_PRIVILEGES:
            return False, {
                **detail,
                "schemaState": "UNSUPPORTED_ROLE",
                "schemaVersions": [],
                "error": "unsupported runtime role",
            }
        try:
            with self.database.connection(autocommit=True) as connection:
                with connection.cursor() as cursor:
                    cursor.execute("SELECT 1 AS ok")
                    try:
                        cursor.execute(
                            "SELECT version, checksum FROM schema_migrations ORDER BY version"
                        )
                        rows = cursor.fetchall()
                    except pymysql.MySQLError as error:
                        if mysql_error_code(error) == 1146:
                            return False, {
                                **detail,
                                "schemaState": "EMPTY",
                                "schemaVersions": [],
                                "missingVersions": list(MIGRATION_VERSIONS),
                                "unexpectedVersions": [],
                                "checksumMismatches": [],
                                "requiredTablesMissing": list(REQUIRED_TABLES),
                                "requiredTablesDenied": [],
                                "permissionsOk": False,
                                "permissionGaps": [],
                            }
                        raise
                    ledger = {row["version"]: row["checksum"] for row in rows}
                    tables_missing: list[str] = []
                    tables_denied: list[str] = []
                    for table in REQUIRED_TABLES:
                        try:
                            cursor.execute(f"SELECT 1 FROM `{table}` LIMIT 0")
                        except pymysql.MySQLError as error:
                            if mysql_error_code(error) == 1146:
                                tables_missing.append(table)
                            elif mysql_error_code(error) in {1044, 1142}:
                                tables_denied.append(table)
                            else:
                                raise
                    permission_error = None
                    permission_gaps: list[dict[str, Any]] = []
                    try:
                        permission_gaps = self._permission_gaps(cursor, runtime_role)
                    except pymysql.MySQLError as error:
                        permission_error = type(error).__name__
            missing = [version for version in MIGRATION_VERSIONS if version not in ledger]
            unexpected = sorted(version for version in ledger if version not in MIGRATION_VERSIONS)
            mismatches = [
                version
                for version in MIGRATION_VERSIONS
                if version in ledger and ledger[version] != MIGRATION_CHECKSUMS[version]
            ]
            permissions_ok = permission_error is None and not permission_gaps
            available = (
                not missing
                and not unexpected
                and not mismatches
                and not tables_missing
                and permissions_ok
                and len(ledger) == EXPECTED_SCHEMA_VERSION_COUNT
            )
            if available:
                schema_state = "READY"
            elif not ledger:
                schema_state = "EMPTY"
            elif missing or tables_missing:
                schema_state = "INCOMPLETE"
            elif mismatches or unexpected:
                schema_state = "CHECKSUM_MISMATCH"
            elif not permissions_ok:
                schema_state = "PERMISSION_DENIED"
            else:
                schema_state = "UNAVAILABLE"
            detail.update({
                "schemaState": schema_state,
                "schemaVersions": sorted(ledger),
                "missingVersions": missing,
                "unexpectedVersions": unexpected,
                "checksumMismatches": mismatches,
                "requiredTablesMissing": tables_missing,
                "requiredTablesDenied": tables_denied,
                "permissionsOk": permissions_ok,
                "permissionGaps": permission_gaps,
            })
            if permission_error is not None:
                detail["permissionError"] = permission_error
            return available, detail
        except pymysql.MySQLError as error:
            return False, {
                **detail,
                "schemaState": "UNAVAILABLE",
                "schemaVersions": [],
                "error": type(error).__name__,
            }

    def _event_locked(
        self,
        cursor,
        job: dict[str, Any],
        event_type: str,
        payload: dict[str, Any],
        progress: int | None = None,
        attempt_no: int | None = None,
    ) -> int:
        next_progress = job["progress"] if progress is None else max(job["progress"], int(progress))
        sequence = job["next_event_seq"] + 1
        event_attempt = job["attempt_no"] if attempt_no is None else attempt_no
        cursor.execute(
            """
            INSERT INTO research_events (job_id, seq, event_type, attempt_no, progress, payload)
            VALUES (%s, %s, %s, %s, %s, %s)
            """,
            (job["job_id"], sequence, event_type, event_attempt, next_progress, _json_text(payload)),
        )
        cursor.execute(
            """
            UPDATE research_jobs
            SET next_event_seq = %s, progress = %s, updated_at = UTC_TIMESTAMP(6)
            WHERE job_id = %s
            """,
            (sequence, next_progress, job["job_id"]),
        )
        job["next_event_seq"] = sequence
        job["progress"] = next_progress
        return sequence

    def _insert_result_locked(
        self,
        cursor,
        job: dict[str, Any],
        terminal_status: str,
        attempt_no: int,
        data_quality: dict[str, Any],
        output: dict[str, Any] | None,
        error_code: str | None,
        error_message: str | None,
    ) -> str | None:
        output_digest = digest_json(output) if output is not None else None
        canonical_output = _json_text(output) if output is not None else None
        cursor.execute(
            """
            INSERT INTO research_results (
              job_id, terminal_status, attempt_no, input_digest, algorithm_version,
              data_quality, output, canonical_output, error_code, error_message, output_digest
            ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
            """,
            (
                job["job_id"],
                terminal_status,
                attempt_no,
                job["input_digest"],
                job["algorithm_version"],
                _json_text(data_quality),
                canonical_output,
                canonical_output,
                error_code,
                error_message,
                output_digest,
            ),
        )
        return output_digest

    def _release_lane_locked(self, cursor, token: str) -> None:
        cursor.execute(
            """
            UPDATE research_worker_lanes
            SET owner_id = NULL, lease_token = NULL, heartbeat_at = NULL,
                lease_expires_at = NULL, updated_at = UTC_TIMESTAMP(6)
            WHERE lane = 'heavy' AND lease_token = %s
            """,
            (token,),
        )

    def _terminal_locked(
        self,
        cursor,
        job: dict[str, Any],
        terminal_status: str,
        event_type: str,
        data_quality: dict[str, Any],
        output: dict[str, Any] | None,
        error_code: str | None,
        error_message: str | None,
        release_lane_token: str | None,
        diagnostics: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        output_digest = self._insert_result_locked(
            cursor,
            job,
            terminal_status,
            job["attempt_no"],
            data_quality,
            output,
            error_code,
            error_message,
        )
        cursor.execute(
            """
            UPDATE research_jobs
            SET status = %s, progress = 100, lease_owner = NULL, lease_token = NULL,
                lease_expires_at = NULL, heartbeat_at = NULL,
                last_error_code = %s, last_error_message = %s,
                finished_at = UTC_TIMESTAMP(6), updated_at = UTC_TIMESTAMP(6)
            WHERE job_id = %s
            """,
            (terminal_status, error_code, error_message, job["job_id"]),
        )
        job["status"] = terminal_status
        job["progress"] = 100
        job["lease_owner"] = None
        job["lease_token"] = None
        job["lease_expires_at"] = None
        job["heartbeat_at"] = None
        job["last_error_code"] = error_code
        job["last_error_message"] = error_message
        event_payload = {
            "terminalStatus": terminal_status,
            "outputDigest": output_digest,
            "errorCode": error_code,
        }
        if diagnostics:
            event_payload.update(diagnostics)
        self._event_locked(
            cursor,
            job,
            event_type,
            event_payload,
            100,
        )
        if release_lane_token is not None:
            self._release_lane_locked(cursor, release_lane_token)
        return job

    def _existing_job(self, submission: Submission) -> dict[str, Any] | None:
        with self.database.connection(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute(
                    "SELECT * FROM research_jobs WHERE subject_id = %s AND idempotency_key = %s",
                    (submission.subject, submission.idempotency_key),
                )
                row = cursor.fetchone()
                if row is not None:
                    return row
                if submission.schedule_close_at is not None:
                    cursor.execute(
                        """
                        SELECT * FROM research_jobs
                        WHERE schedule_market = %s AND schedule_timeframe = %s
                          AND schedule_close_at = %s AND algorithm_version = %s
                        """,
                        (
                            submission.schedule_market,
                            submission.schedule_timeframe,
                            submission.schedule_close_at,
                            submission.algorithm_version,
                        ),
                    )
                    return cursor.fetchone()
        return None

    def submit(self, submission: Submission) -> SubmitResult:
        input_id = submission.input_digest
        parameters_digest = digest_json(submission.parameters)
        job_id = str(uuid4())
        canonical_input = _json_text(submission.input_payload)
        try:
            with self.database.transaction() as connection:
                with connection.cursor() as cursor:
                    cursor.execute(
                        """
                        INSERT IGNORE INTO research_inputs (
                          input_id, input_digest, schema_version, task_type, payload, canonical_payload
                        ) VALUES (%s, %s, %s, %s, %s, %s)
                        """,
                        (
                            input_id,
                            submission.input_digest,
                            "1",
                            submission.task_type,
                            canonical_input,
                            canonical_input,
                        ),
                    )
                    cursor.execute(
                        "SELECT * FROM research_inputs WHERE input_id = %s",
                        (input_id,),
                    )
                    stored_input = cursor.fetchone()
                    if stored_input is None:
                        raise RepositoryError("frozen input was not stored")
                    compatible_task_type = (
                        stored_input["task_type"] == submission.task_type
                        or {stored_input["task_type"], submission.task_type} == {TASK_TYPE, LEGACY_TASK_TYPE}
                    )
                    if (
                        stored_input["canonical_payload"] != canonical_input
                        or digest_text(stored_input["canonical_payload"]) != submission.input_digest
                        or not compatible_task_type
                        or stored_input["schema_version"] != "1"
                    ):
                        raise RepositoryError("frozen input digest conflict")
                    cursor.execute(
                        """
                        INSERT INTO research_jobs (
                          job_id, task_type, subject_id, idempotency_key, request_digest,
                          request_digest_version,
                          input_id, input_digest, algorithm_version, parameters, parameters_digest,
                          trigger_kind, schedule_market, schedule_timeframe, schedule_close_at,
                          status, max_attempts
                        ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, 'QUEUED', %s)
                        """,
                        (
                            job_id,
                            submission.task_type,
                            submission.subject,
                            submission.idempotency_key,
                            submission.request_digest,
                            submission.request_digest_version,
                            input_id,
                            submission.input_digest,
                            submission.algorithm_version,
                            _json_text(submission.parameters),
                            parameters_digest,
                            submission.trigger_kind,
                            submission.schedule_market,
                            submission.schedule_timeframe,
                            submission.schedule_close_at,
                            submission.max_attempts,
                        ),
                    )
                    cursor.execute("SELECT * FROM research_jobs WHERE job_id = %s", (job_id,))
                    job = cursor.fetchone()
                    self._event_locked(
                        cursor,
                        job,
                        "job_queued",
                        {
                            "taskType": submission.task_type,
                            "algorithmVersion": submission.algorithm_version,
                            "inputDigest": submission.input_digest,
                            "triggerKind": submission.trigger_kind,
                        },
                        0,
                    )
            with self.database.connection(autocommit=True) as connection:
                with connection.cursor() as cursor:
                    cursor.execute("SELECT * FROM research_jobs WHERE job_id = %s", (job_id,))
                    return SubmitResult(_job_dict(cursor.fetchone()), True)
        except pymysql.err.IntegrityError as error:
            if mysql_error_code(error) != 1062:
                raise
        existing = self._existing_job(submission)
        if existing is None:
            raise RepositoryError("idempotency conflict could not be resolved")
        self._assert_existing_matches(existing, submission)
        return SubmitResult(_job_dict(existing), False)

    def _assert_existing_matches(self, existing: dict[str, Any], submission: Submission) -> None:
        digest_version = int(existing.get("request_digest_version") or 1)
        expected_digest = (
            submission.request_digest
            if digest_version >= submission.request_digest_version
            else submission.legacy_request_digest
        )
        if existing["request_digest"] != expected_digest:
            raise IdempotencyConflict(
                "idempotency key or schedule was reused with different input"
            )
        if int(existing["max_attempts"]) != int(submission.max_attempts):
            raise IdempotencyConflict(
                "idempotency key or schedule was reused with different maxAttempts; "
                "the original job keeps its recorded retry budget"
            )

    def get_job(self, job_id: str) -> dict[str, Any] | None:
        with self.database.connection(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute("SELECT * FROM research_jobs WHERE job_id = %s", (job_id,))
                row = cursor.fetchone()
                return _job_dict(row) if row is not None else None

    def get_claim_input(self, job_id: str) -> dict[str, Any]:
        with self.database.connection(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute(
                    """
                    SELECT j.input_digest AS job_input_digest, i.input_digest,
                           i.payload, i.canonical_payload
                    FROM research_jobs j JOIN research_inputs i ON i.input_id = j.input_id
                    WHERE j.job_id = %s
                    """,
                    (job_id,),
                )
                row = cursor.fetchone()
        if row is None:
            raise FrozenInputError("FROZEN_INPUT_MISSING", "frozen input row is missing")
        return _decode_frozen_input(row, row["job_input_digest"])

    def list_jobs(
        self,
        *,
        subject: str | None = None,
        status: str | None = None,
        limit: int = 50,
        idempotency_key: str | None = None,
        market: str | None = None,
        timeframe: str | None = None,
        from_at: str | None = None,
        to_at: str | None = None,
    ) -> list[dict[str, Any]]:
        limit = max(1, min(int(limit), 200))
        clauses = []
        parameters: list[Any] = []
        if subject is not None:
            clauses.append("subject_id = %s")
            parameters.append(subject)
        if status is not None:
            if status not in STATUSES:
                raise ValueError("invalid job status")
            clauses.append("status = %s")
            parameters.append(status)
        if idempotency_key is not None:
            clauses.append("idempotency_key = %s")
            parameters.append(idempotency_key)
        if market is not None:
            clauses.append(
                "COALESCE(CONVERT(schedule_market USING utf8mb4) COLLATE utf8mb4_bin, "
                "JSON_UNQUOTE(JSON_EXTRACT(parameters, '$.market')) COLLATE utf8mb4_bin) = %s"
            )
            parameters.append(market)
        if timeframe is not None:
            clauses.append(
                "COALESCE(CONVERT(schedule_timeframe USING utf8mb4) COLLATE utf8mb4_bin, "
                "JSON_UNQUOTE(JSON_EXTRACT(parameters, '$.timeframe')) COLLATE utf8mb4_bin) = %s"
            )
            parameters.append(timeframe)
        if from_at is not None:
            clauses.append("COALESCE(schedule_close_at, created_at) >= %s")
            parameters.append(from_at)
        if to_at is not None:
            clauses.append("COALESCE(schedule_close_at, created_at) <= %s")
            parameters.append(to_at)
        where = " WHERE " + " AND ".join(clauses) if clauses else ""
        parameters.append(limit)
        with self.database.connection(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute(
                    f"SELECT * FROM research_jobs{where} ORDER BY created_at DESC, job_id DESC LIMIT %s",
                    parameters,
                )
                return [_job_dict(row) for row in cursor.fetchall()]

    def list_events(self, job_id: str, after: int = 0, limit: int = 200) -> list[dict[str, Any]]:
        after = max(0, int(after))
        limit = max(1, min(int(limit), 500))
        with self.database.connection(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute(
                    """
                    SELECT * FROM research_events
                    WHERE job_id = %s AND seq > %s
                    ORDER BY seq LIMIT %s
                    """,
                    (job_id, after, limit),
                )
                return [_event_dict(row) for row in cursor.fetchall()]

    def get_result(self, job_id: str) -> dict[str, Any] | None:
        with self.database.connection(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute("SELECT * FROM research_results WHERE job_id = %s", (job_id,))
                row = cursor.fetchone()
                return _result_dict(row) if row is not None else None

    def cancel_job(self, job_id: str, subject: str, requested_by: str) -> dict[str, Any] | None:
        with self.database.transaction() as connection:
            with connection.cursor() as cursor:
                cursor.execute("SELECT * FROM research_worker_lanes WHERE lane = 'heavy' FOR UPDATE")
                cursor.execute("SELECT * FROM research_jobs WHERE job_id = %s FOR UPDATE", (job_id,))
                job = cursor.fetchone()
                if job is None or job["subject_id"] != subject:
                    return None
                if job["status"] in TERMINAL_STATUSES:
                    return _job_dict(job)
                cursor.execute("SELECT UTC_TIMESTAMP(6) AS now")
                now = cursor.fetchone()["now"]
                lease_expired = (
                    job["status"] == "RUNNING"
                    and (job["lease_expires_at"] is None or job["lease_expires_at"] <= now)
                )
                if job["status"] in {"QUEUED", "RETRY_WAIT"} or lease_expired:
                    if job["cancel_requested_at"] is None:
                        cursor.execute(
                            """
                            UPDATE research_jobs
                            SET cancel_requested_at = UTC_TIMESTAMP(6), cancel_requested_by = %s,
                                updated_at = UTC_TIMESTAMP(6)
                            WHERE job_id = %s
                            """,
                            (requested_by, job_id),
                        )
                        job["cancel_requested_at"] = now
                        job["cancel_requested_by"] = requested_by
                    self._terminal_locked(
                        cursor,
                        job,
                        "CANCELLED",
                        "cancelled",
                        {"reason": "cancelled_before_execution"},
                        None,
                        "CANCELLED",
                        "cancelled before execution or after lease expiry",
                        job["lease_token"],
                    )
                    cursor.execute("SELECT * FROM research_jobs WHERE job_id = %s", (job_id,))
                    return _job_dict(cursor.fetchone())
                if job["cancel_requested_at"] is None:
                    cursor.execute(
                        """
                        UPDATE research_jobs
                        SET cancel_requested_at = UTC_TIMESTAMP(6), cancel_requested_by = %s,
                            updated_at = UTC_TIMESTAMP(6)
                        WHERE job_id = %s
                        """,
                        (requested_by, job_id),
                    )
                    job["cancel_requested_at"] = now
                    job["cancel_requested_by"] = requested_by
                    self._event_locked(
                        cursor,
                        job,
                        "cancel_requested",
                        {"requestedBy": requested_by},
                        job["progress"],
                    )
                cursor.execute("SELECT * FROM research_jobs WHERE job_id = %s", (job_id,))
                return _job_dict(cursor.fetchone())

    def _acquire_lane_locked(self, cursor, owner_id: str, token: str, lease_seconds: int) -> bool:
        cursor.execute(
            """
            UPDATE research_worker_lanes
            SET owner_id = %s, lease_token = %s, heartbeat_at = UTC_TIMESTAMP(6),
                lease_expires_at = TIMESTAMPADD(SECOND, %s, UTC_TIMESTAMP(6)),
                updated_at = UTC_TIMESTAMP(6)
            WHERE lane = 'heavy'
              AND (lease_token IS NULL OR lease_expires_at IS NULL OR lease_expires_at <= UTC_TIMESTAMP(6))
            """,
            (owner_id, token, lease_seconds),
        )
        return cursor.rowcount == 1

    def _verify_lane_locked(self, cursor, owner_id: str, token: str) -> bool:
        cursor.execute("SELECT * FROM research_worker_lanes WHERE lane = 'heavy' FOR UPDATE")
        lane = cursor.fetchone()
        if lane is None or lane["owner_id"] != owner_id or lane["lease_token"] != token:
            return False
        cursor.execute("SELECT UTC_TIMESTAMP(6) AS now")
        now = cursor.fetchone()["now"]
        return lane["lease_expires_at"] is not None and lane["lease_expires_at"] > now

    def _lock_job_fenced(
        self,
        cursor,
        job_id: str,
        owner_id: str,
        token: str,
        attempt_no: int,
    ) -> dict[str, Any] | None:
        cursor.execute("SELECT * FROM research_jobs WHERE job_id = %s FOR UPDATE", (job_id,))
        job = cursor.fetchone()
        if (
            job is None
            or job["status"] != "RUNNING"
            or job["lease_owner"] != owner_id
            or job["lease_token"] != token
            or job["attempt_no"] != attempt_no
        ):
            return None
        cursor.execute("SELECT UTC_TIMESTAMP(6) AS now")
        now = cursor.fetchone()["now"]
        if job["lease_expires_at"] is None or job["lease_expires_at"] <= now:
            return None
        return job

    @staticmethod
    def _effective_max_attempts(job: dict[str, Any], max_attempts_limit: int | None) -> int:
        if max_attempts_limit is None:
            return int(job["max_attempts"])
        return min(int(job["max_attempts"]), int(max_attempts_limit))

    def _recover_expired_running_locked(
        self,
        cursor,
        retry_backoff_seconds: int,
        max_attempts_limit: int | None,
    ) -> None:
        cursor.execute(
            """
            SELECT * FROM research_jobs
            WHERE status = 'RUNNING' AND lease_expires_at <= UTC_TIMESTAMP(6)
            ORDER BY lease_expires_at LIMIT 10 FOR UPDATE SKIP LOCKED
            """
        )
        for job in cursor.fetchall():
            if job["cancel_requested_at"] is not None:
                self._terminal_locked(
                    cursor,
                    job,
                    "CANCELLED",
                    "cancelled",
                    {"reason": "cancelled_after_lease_expiry"},
                    None,
                    "CANCELLED",
                    "cancelled after worker lease expiry",
                    None,
                )
            elif job["attempt_no"] >= self._effective_max_attempts(job, max_attempts_limit):
                self._terminal_locked(
                    cursor,
                    job,
                    "FAILED",
                    "failed",
                    {"reason": "lease_exhausted"},
                    None,
                    "LEASE_EXHAUSTED",
                    "worker lease expired at the attempt limit",
                    None,
                )
            else:
                cursor.execute(
                    """
                    UPDATE research_jobs
                    SET status = 'RETRY_WAIT',
                        available_at = TIMESTAMPADD(SECOND, %s, UTC_TIMESTAMP(6)),
                        lease_owner = NULL, lease_token = NULL,
                        lease_expires_at = NULL, heartbeat_at = NULL,
                        last_error_code = 'LEASE_EXPIRED',
                        last_error_message = 'worker lease expired',
                        updated_at = UTC_TIMESTAMP(6)
                    WHERE job_id = %s
                    """,
                    (retry_backoff_seconds, job["job_id"]),
                )
                job["status"] = "RETRY_WAIT"
                job["lease_owner"] = None
                job["lease_token"] = None
                job["lease_expires_at"] = None
                job["heartbeat_at"] = None
                job["last_error_code"] = "LEASE_EXPIRED"
                job["last_error_message"] = "worker lease expired"
                self._event_locked(
                    cursor,
                    job,
                    "lease_expired",
                    {
                        "attemptNo": job["attempt_no"],
                        "retryBackoffSeconds": retry_backoff_seconds,
                    },
                    job["progress"],
                )

    def claim_next(
        self,
        owner_id: str,
        lease_seconds: int,
        retry_backoff_seconds: int,
        max_attempts_limit: int | None = None,
    ) -> dict[str, Any] | None:
        token = str(uuid4())
        with self.database.transaction() as connection:
            with connection.cursor() as cursor:
                if not self._acquire_lane_locked(cursor, owner_id, token, lease_seconds):
                    return None
                if not self._verify_lane_locked(cursor, owner_id, token):
                    raise RepositoryError("lane acquisition could not be verified")
                self._recover_expired_running_locked(
                    cursor, retry_backoff_seconds, max_attempts_limit
                )
                while True:
                    cursor.execute(
                        """
                        SELECT * FROM research_jobs
                        WHERE status IN ('QUEUED', 'RETRY_WAIT') AND available_at <= UTC_TIMESTAMP(6)
                        ORDER BY priority DESC, created_at, job_id
                        LIMIT 1 FOR UPDATE SKIP LOCKED
                        """
                    )
                    job = cursor.fetchone()
                    if job is None:
                        self._release_lane_locked(cursor, token)
                        return None
                    next_attempt = job["attempt_no"] + 1
                    cursor.execute(
                        """
                        UPDATE research_jobs
                        SET status = 'RUNNING', attempt_no = %s, lease_owner = %s,
                            lease_token = %s,
                            lease_expires_at = TIMESTAMPADD(SECOND, %s, UTC_TIMESTAMP(6)),
                            heartbeat_at = UTC_TIMESTAMP(6), updated_at = UTC_TIMESTAMP(6)
                        WHERE job_id = %s
                        """,
                        (next_attempt, owner_id, token, lease_seconds, job["job_id"]),
                    )
                    job["status"] = "RUNNING"
                    job["attempt_no"] = next_attempt
                    job["lease_owner"] = owner_id
                    job["lease_token"] = token
                    self._event_locked(
                        cursor,
                        job,
                        "attempt_started",
                        {"attemptNo": next_attempt, "leaseSeconds": lease_seconds},
                        job["progress"],
                    )
                    cursor.execute(
                        """
                        SELECT input_digest, canonical_payload
                        FROM research_inputs WHERE input_id = %s
                        """,
                        (job["input_id"],),
                    )
                    frozen = cursor.fetchone()
                    try:
                        input_payload = _decode_frozen_input(frozen, job["input_digest"])
                    except FrozenInputError as error:
                        self._terminal_locked(
                            cursor,
                            job,
                            "FAILED",
                            "frozen_input_failed",
                            {
                                "reason": "frozen_input_unavailable",
                                "inputFailure": error.code,
                                "inputDigest": "sha256:" + job["input_digest"],
                            },
                            None,
                            error.code,
                            str(error)[:1024],
                            None,
                            diagnostics={
                                "attemptNo": next_attempt,
                                "frozenInputFailure": error.code,
                            },
                        )
                        continue
                    cursor.execute(
                        """
                        UPDATE research_workers SET last_claim_at = UTC_TIMESTAMP(6)
                        WHERE worker_id = %s
                        """,
                        (owner_id,),
                    )
                    return {
                        "jobId": job["job_id"],
                        "attemptNo": next_attempt,
                        "leaseToken": token,
                        "ownerId": owner_id,
                        "inputPayload": input_payload,
                        "inputDigest": job["input_digest"],
                        "algorithmVersion": job["algorithm_version"],
                        "progress": job["progress"],
                        "maxAttempts": job["max_attempts"],
                        "effectiveMaxAttempts": self._effective_max_attempts(
                            job, max_attempts_limit
                        ),
                        "checkpointNo": job["checkpoint_no"],
                    }

    def heartbeat(
        self,
        job_id: str,
        owner_id: str,
        token: str,
        attempt_no: int,
        lease_seconds: int,
    ) -> bool:
        try:
            with self.database.transaction() as connection:
                with connection.cursor() as cursor:
                    if not self._verify_lane_locked(cursor, owner_id, token):
                        return False
                    job = self._lock_job_fenced(cursor, job_id, owner_id, token, attempt_no)
                    if job is None:
                        return False
                    cursor.execute(
                        """
                        UPDATE research_worker_lanes
                        SET heartbeat_at = UTC_TIMESTAMP(6),
                            lease_expires_at = TIMESTAMPADD(SECOND, %s, UTC_TIMESTAMP(6)),
                            updated_at = UTC_TIMESTAMP(6)
                        WHERE lane = 'heavy' AND lease_token = %s
                        """,
                        (lease_seconds, token),
                    )
                    cursor.execute(
                        """
                        UPDATE research_jobs
                        SET heartbeat_at = UTC_TIMESTAMP(6),
                            lease_expires_at = TIMESTAMPADD(SECOND, %s, UTC_TIMESTAMP(6)),
                            updated_at = UTC_TIMESTAMP(6)
                        WHERE job_id = %s
                        """,
                        (lease_seconds, job_id),
                    )
                    return True
        except pymysql.MySQLError:
            return False

    def save_checkpoint(
        self,
        job_id: str,
        owner_id: str,
        token: str,
        attempt_no: int,
        payload: dict[str, Any],
        progress: int,
    ) -> str:
        progress = max(0, min(int(progress), 100))
        with self.database.transaction() as connection:
            with connection.cursor() as cursor:
                if not self._verify_lane_locked(cursor, owner_id, token):
                    return "LEASE_LOST"
                job = self._lock_job_fenced(cursor, job_id, owner_id, token, attempt_no)
                if job is None:
                    return "LEASE_LOST"
                if job["cancel_requested_at"] is not None:
                    return "CANCEL_REQUESTED"
                checkpoint_no = job["checkpoint_no"] + 1
                effective_progress = max(job["progress"], progress)
                canonical_payload = _json_text(payload)
                checkpoint_digest = digest_json(payload)
                cursor.execute(
                    """
                    INSERT INTO research_checkpoints (
                      job_id, checkpoint_no, attempt_no, checkpoint_schema_version,
                      input_digest, algorithm_version, payload, canonical_payload, digest, progress
                    ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
                    """,
                    (
                        job_id,
                        checkpoint_no,
                        attempt_no,
                        CHECKPOINT_SCHEMA_VERSION,
                        job["input_digest"],
                        job["algorithm_version"],
                        canonical_payload,
                        canonical_payload,
                        checkpoint_digest,
                        effective_progress,
                    ),
                )
                cursor.execute(
                    """
                    UPDATE research_jobs
                    SET checkpoint_no = %s, checkpoint_digest = %s,
                        updated_at = UTC_TIMESTAMP(6)
                    WHERE job_id = %s
                    """,
                    (checkpoint_no, checkpoint_digest, job_id),
                )
                job["checkpoint_no"] = checkpoint_no
                job["checkpoint_digest"] = checkpoint_digest
                self._event_locked(
                    cursor,
                    job,
                    "checkpoint_saved",
                    {
                        "attemptNo": attempt_no,
                        "checkpointNo": checkpoint_no,
                        "checkpointDigest": checkpoint_digest,
                        "stage": payload.get("stage"),
                    },
                    effective_progress,
                )
                return "SAVED"

    def load_checkpoint(self, job_id: str) -> dict[str, Any] | None:
        with self.database.connection(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute(
                    """
                    SELECT c.*, j.input_digest AS job_input_digest,
                           j.algorithm_version AS job_algorithm_version
                    FROM research_checkpoints c
                    JOIN research_jobs j ON j.job_id = c.job_id
                    WHERE c.job_id = %s
                    ORDER BY c.checkpoint_no DESC LIMIT 20
                    """,
                    (job_id,),
                )
                rows = cursor.fetchall()
        for row in rows:
            payload = parse_json(row["canonical_payload"])
            if (
                row["checkpoint_schema_version"] == CHECKPOINT_SCHEMA_VERSION
                and row["input_digest"] == row["job_input_digest"]
                and row["algorithm_version"] == row["job_algorithm_version"]
                and row["canonical_payload"] == _json_text(payload)
                and digest_text(row["canonical_payload"]) == row["digest"]
                and isinstance(payload, dict)
                and payload.get("stage") in {"input_validated", "computed"}
            ):
                return {
                    "checkpointNo": row["checkpoint_no"],
                    "attemptNo": row["attempt_no"],
                    "progress": row["progress"],
                    "payload": payload,
                }
        return None

    def complete_success(
        self,
        job_id: str,
        owner_id: str,
        token: str,
        attempt_no: int,
        output: dict[str, Any],
        data_quality: dict[str, Any],
    ) -> str:
        with self.database.transaction() as connection:
            with connection.cursor() as cursor:
                if not self._verify_lane_locked(cursor, owner_id, token):
                    return "LEASE_LOST"
                job = self._lock_job_fenced(cursor, job_id, owner_id, token, attempt_no)
                if job is None:
                    return "LEASE_LOST"
                if job["cancel_requested_at"] is not None:
                    return "CANCEL_REQUESTED"
                quality = dict(data_quality)
                quality["outputDigest"] = digest_json(output)
                self._terminal_locked(
                    cursor,
                    job,
                    "SUCCEEDED",
                    "succeeded",
                    quality,
                    output,
                    None,
                    None,
                    token,
                )
                return "COMMITTED"

    def complete_cancelled(
        self,
        job_id: str,
        owner_id: str,
        token: str,
        attempt_no: int,
    ) -> str:
        with self.database.transaction() as connection:
            with connection.cursor() as cursor:
                if not self._verify_lane_locked(cursor, owner_id, token):
                    return "LEASE_LOST"
                job = self._lock_job_fenced(cursor, job_id, owner_id, token, attempt_no)
                if job is None:
                    return "LEASE_LOST"
                if job["cancel_requested_at"] is None:
                    return "CANCEL_NOT_REQUESTED"
                self._terminal_locked(
                    cursor,
                    job,
                    "CANCELLED",
                    "cancelled",
                    {"reason": "cancelled_during_execution"},
                    None,
                    "CANCELLED",
                    "cancelled during execution",
                    token,
                )
                return "COMMITTED"

    def fail_attempt(
        self,
        job_id: str,
        owner_id: str,
        token: str,
        attempt_no: int,
        error_code: str,
        error_message: str,
        retryable: bool,
        retry_backoff_seconds: int,
        max_attempts_limit: int | None = None,
    ) -> str:
        error_code = error_code[:64]
        error_message = error_message[:1024]
        with self.database.transaction() as connection:
            with connection.cursor() as cursor:
                if not self._verify_lane_locked(cursor, owner_id, token):
                    return "LEASE_LOST"
                job = self._lock_job_fenced(cursor, job_id, owner_id, token, attempt_no)
                if job is None:
                    return "LEASE_LOST"
                if job["cancel_requested_at"] is not None:
                    return "CANCEL_REQUESTED"
                if not retryable or attempt_no >= self._effective_max_attempts(
                    job, max_attempts_limit
                ):
                    self._terminal_locked(
                        cursor,
                        job,
                        "FAILED",
                        "failed",
                        {"reason": "attempt_failed", "retryable": retryable},
                        None,
                        error_code,
                        error_message,
                        token,
                    )
                    return "FAILED"
                cursor.execute(
                    """
                    UPDATE research_jobs
                    SET status = 'RETRY_WAIT',
                        available_at = TIMESTAMPADD(SECOND, %s, UTC_TIMESTAMP(6)),
                        lease_owner = NULL, lease_token = NULL,
                        lease_expires_at = NULL, heartbeat_at = NULL,
                        last_error_code = %s, last_error_message = %s,
                        updated_at = UTC_TIMESTAMP(6)
                    WHERE job_id = %s
                    """,
                    (retry_backoff_seconds, error_code, error_message, job_id),
                )
                job["status"] = "RETRY_WAIT"
                job["lease_owner"] = None
                job["lease_token"] = None
                job["lease_expires_at"] = None
                job["heartbeat_at"] = None
                job["last_error_code"] = error_code
                job["last_error_message"] = error_message
                self._event_locked(
                    cursor,
                    job,
                    "retry_scheduled",
                    {
                        "attemptNo": attempt_no,
                        "errorCode": error_code,
                        "retryBackoffSeconds": retry_backoff_seconds,
                    },
                    job["progress"],
                )
                self._release_lane_locked(cursor, token)
                return "RETRY_WAIT"

    def touch_worker(
        self,
        worker_id: str,
        heartbeat_seconds: int,
        current_job_id: str | None = None,
        claim_enabled: bool = False,
    ) -> None:
        with self.database.transaction() as connection:
            with connection.cursor() as cursor:
                cursor.execute(
                    """
                    INSERT INTO research_workers (
                      worker_id, service_version, heartbeat_at, expires_at,
                      current_job_id, claim_enabled
                    ) VALUES (
                      %s, %s, UTC_TIMESTAMP(6),
                      TIMESTAMPADD(SECOND, %s, UTC_TIMESTAMP(6)), %s, %s
                    )
                    ON DUPLICATE KEY UPDATE
                      service_version = VALUES(service_version),
                      heartbeat_at = VALUES(heartbeat_at),
                      expires_at = VALUES(expires_at),
                      current_job_id = VALUES(current_job_id),
                      claim_enabled = VALUES(claim_enabled),
                      updated_at = UTC_TIMESTAMP(6)
                    """,
                    (
                        worker_id,
                        SERVICE_VERSION,
                        heartbeat_seconds * 3,
                        current_job_id,
                        1 if claim_enabled else 0,
                    ),
                )

    def status_summary(self) -> dict[str, Any]:
        with self.database.connection(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute("SELECT UTC_TIMESTAMP(6) AS now")
                now = cursor.fetchone()["now"]
                cursor.execute("SELECT status, COUNT(*) AS count FROM research_jobs GROUP BY status")
                counts = {row["status"]: int(row["count"]) for row in cursor.fetchall()}
                cursor.execute(
                    """
                    SELECT MIN(created_at) AS oldest_queued_at
                    FROM research_jobs WHERE status IN ('QUEUED', 'RETRY_WAIT')
                    """
                )
                oldest = cursor.fetchone()["oldest_queued_at"]
                cursor.execute(
                    """
                    SELECT worker_id, service_version, heartbeat_at, expires_at,
                           current_job_id, claim_enabled, last_claim_at,
                           expires_at > UTC_TIMESTAMP(6) AS active
                    FROM research_workers ORDER BY worker_id
                    """
                )
                workers = []
                heartbeat_dates: list[datetime] = []
                for row in cursor.fetchall():
                    heartbeat_at = row["heartbeat_at"]
                    if heartbeat_at is None:
                        heartbeat_state = "UNKNOWN"
                        heartbeat_age = None
                    else:
                        heartbeat_dates.append(heartbeat_at)
                        heartbeat_age = int((now - heartbeat_at).total_seconds())
                        if heartbeat_at > now + timedelta(seconds=5):
                            heartbeat_state = "FUTURE"
                        elif row["active"]:
                            heartbeat_state = "FRESH"
                        else:
                            heartbeat_state = "STALE"
                    workers.append({
                        "workerId": row["worker_id"],
                        "serviceVersion": row["service_version"],
                        "heartbeatAt": utc_iso(heartbeat_at),
                        "expiresAt": utc_iso(row["expires_at"]),
                        "heartbeatState": heartbeat_state,
                        "heartbeatAgeSeconds": heartbeat_age,
                        "currentJobId": row["current_job_id"],
                        "claimEnabled": bool(row["claim_enabled"]),
                        "lastClaimAt": utc_iso(row["last_claim_at"]),
                        "active": bool(row["active"]),
                    })
                cursor.execute(
                    """
                    SELECT lane, owner_id, lease_token, heartbeat_at, lease_expires_at,
                           lease_expires_at > UTC_TIMESTAMP(6) AS active
                    FROM research_worker_lanes WHERE lane = 'heavy'
                    """
                )
                lane = cursor.fetchone()
                cursor.execute(
                    """
                    SELECT job_id, attempt_no, lease_owner, lease_expires_at,
                           (lease_expires_at IS NULL OR lease_expires_at <= UTC_TIMESTAMP(6))
                             AS lease_expired
                    FROM research_jobs
                    WHERE status = 'RUNNING'
                    ORDER BY lease_expires_at, job_id
                    LIMIT 100
                    """
                )
                running_rows = cursor.fetchall()
                cursor.execute(
                    """
                    SELECT COUNT(*) AS count FROM research_jobs
                    WHERE status = 'RUNNING'
                      AND (lease_expires_at IS NULL OR lease_expires_at <= UTC_TIMESTAMP(6))
                    """
                )
                pending_recovery_count = int(cursor.fetchone()["count"])
                cursor.execute(
                    "SELECT MAX(finished_at) AS last_success_at FROM research_jobs WHERE status = 'SUCCEEDED'"
                )
                last_success = cursor.fetchone()["last_success_at"]
        active_workers = [worker for worker in workers if worker["active"]]
        if any(worker["heartbeatState"] == "FUTURE" for worker in workers):
            heartbeat_state = "FUTURE"
        elif active_workers:
            heartbeat_state = "FRESH"
        elif workers:
            heartbeat_state = "STALE"
        else:
            heartbeat_state = "NONE"
        claim_enabled = any(worker["claimEnabled"] for worker in active_workers)
        if claim_enabled:
            claim_state = "OPEN"
        elif active_workers:
            claim_state = "PAUSED"
        else:
            claim_state = "NO_WORKER"
        if oldest is not None and oldest.tzinfo is None:
            oldest = oldest.replace(tzinfo=timezone.utc)
        oldest_waiting = (
            max(0, int((datetime.now(timezone.utc) - oldest).total_seconds())) if oldest is not None else 0
        )
        queue_length = int(counts.get("QUEUED", 0)) + int(counts.get("RETRY_WAIT", 0))
        executable_queue_length = queue_length if claim_enabled else 0
        if queue_length == 0:
            queue_state = "EMPTY"
        elif claim_enabled:
            queue_state = "READY"
        elif active_workers:
            queue_state = "PAUSED_CLAIMS"
        else:
            queue_state = "NO_WORKER"
        running_count = int(counts.get("RUNNING", 0))
        running_jobs = [
            {
                "jobId": row["job_id"],
                "attemptNo": row["attempt_no"],
                "leaseOwner": row["lease_owner"],
                "leaseExpiresAt": utc_iso(row["lease_expires_at"]),
                "leaseExpired": bool(row["lease_expired"]),
            }
            for row in running_rows
        ]
        pending_recovery = pending_recovery_count
        lane_active = bool(lane["active"]) if lane is not None else False
        if pending_recovery > 0:
            drain_state = "PENDING_RECOVERY"
        elif running_count > 0 or lane_active:
            drain_state = "ACTIVE"
        else:
            drain_state = "DRAINED"
        return {
            "counts": counts,
            "queueLength": queue_length,
            "executableQueueLength": executable_queue_length,
            "queueState": queue_state,
            "claimEnabled": claim_enabled,
            "claimState": claim_state,
            "oldestWaitingSeconds": oldest_waiting,
            "oldestQueuedAt": utc_iso(oldest),
            "workers": workers,
            "workerHeartbeatAt": utc_iso(max(heartbeat_dates)) if heartbeat_dates else None,
            "workerHeartbeatState": heartbeat_state,
            "heartbeat": {
                "state": heartbeat_state,
                "at": utc_iso(max(heartbeat_dates)) if heartbeat_dates else None,
                "ageSeconds": (
                    int((now - max(heartbeat_dates)).total_seconds())
                    if heartbeat_dates
                    else None
                ),
            },
            "workerState": "ACTIVE" if active_workers else "IDLE" if workers else "NONE",
            "inFlight": {
                "count": running_count,
                "expiredLeaseCount": pending_recovery,
                "pendingRecoveryCount": pending_recovery,
                "recoveryState": (
                    "PENDING_RECOVERY"
                    if pending_recovery > 0
                    else "ACTIVE"
                    if running_count > 0
                    else "NONE"
                ),
                "jobs": running_jobs,
                "truncated": running_count > len(running_jobs),
            },
            "consumable": {
                "state": queue_state,
                "queueLength": queue_length,
                "executableJobCount": executable_queue_length,
                "claimAvailable": claim_enabled,
            },
            "drain": {
                "state": drain_state,
                "laneActive": lane_active,
                "runningCount": running_count,
                "pendingRecoveryCount": pending_recovery,
            },
            "lastSuccessAt": utc_iso(last_success),
            "heavyLane": (
                {
                    "ownerId": lane["owner_id"],
                    "active": bool(lane["active"]),
                    "leaseExpired": (
                        lane["lease_expires_at"] is not None
                        and lane["lease_expires_at"] <= now
                    ),
                    "heartbeatAt": utc_iso(lane["heartbeat_at"]),
                    "leaseExpiresAt": utc_iso(lane["lease_expires_at"]),
                }
                if lane is not None
                else None
            ),
        }
