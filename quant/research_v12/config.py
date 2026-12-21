from dataclasses import dataclass
import os
from pathlib import Path
from typing import Mapping


class ConfigurationError(ValueError):
    pass


DIAGNOSTICS_ENABLED_ENV = "RESEARCH_V12_DIAGNOSTICS_ENABLED"
DIAGNOSTICS_TOKEN_ENV = "RESEARCH_V12_DIAGNOSTICS_TOKEN"
DIAGNOSTICS_MAX_CONCURRENCY_ENV = "RESEARCH_V12_DIAGNOSTICS_MAX_CONCURRENCY"


def _text(values: Mapping[str, str], name: str, default: str = "") -> str:
    value = values.get(name)
    return default if value is None else value.strip()


def _integer(values: Mapping[str, str], name: str, default: int, minimum: int, maximum: int) -> int:
    raw = _text(values, name, str(default))
    try:
        value = int(raw)
    except ValueError as error:
        raise ConfigurationError(f"{name} must be an integer") from error
    if not minimum <= value <= maximum:
        raise ConfigurationError(f"{name} must be between {minimum} and {maximum}")
    return value


def _boolean(values: Mapping[str, str], name: str, default: bool) -> bool:
    raw = _text(values, name, "true" if default else "false").lower()
    if raw not in {"true", "false"}:
        raise ConfigurationError(f"{name} must be true or false")
    return raw == "true"


def _diagnostics_boolean(values: Mapping[str, str], name: str, default: bool) -> bool:
    raw = _text(values, name, "true" if default else "false").lower() or ("true" if default else "false")
    if raw in {"1", "true", "yes", "on"}:
        return True
    if raw in {"0", "false", "no", "off"}:
        return False
    raise ConfigurationError(f"{name} must be true or false")


def _secret(values: Mapping[str, str], name: str) -> str:
    path_value = _text(values, f"{name}_FILE")
    if path_value:
        try:
            return Path(path_value).read_text(encoding="utf-8").strip()
        except OSError as error:
            raise ConfigurationError(f"{name}_FILE cannot be read") from error
    return _text(values, name)


@dataclass(frozen=True)
class DatabaseSettings:
    host: str
    port: int
    database: str
    user: str
    password: str
    max_connections: int
    connect_timeout: int
    read_timeout: int
    write_timeout: int

    @classmethod
    def from_env(cls, values: Mapping[str, str] | None = None) -> "DatabaseSettings":
        source = os.environ if values is None else values
        host = _text(source, "RESEARCH_DB_HOST", "mysql")
        database = _text(source, "RESEARCH_DB_NAME", "coinscope_research")
        user = _text(source, "RESEARCH_DB_USER")
        password = _secret(source, "RESEARCH_DB_PASSWORD")
        if not host or not database or not user or not password:
            raise ConfigurationError(
                "RESEARCH_DB_HOST, RESEARCH_DB_NAME, RESEARCH_DB_USER and RESEARCH_DB_PASSWORD are required"
            )
        return cls(
            host=host,
            port=_integer(source, "RESEARCH_DB_PORT", 3306, 1, 65535),
            database=database,
            user=user,
            password=password,
            max_connections=_integer(source, "RESEARCH_DB_MAX_CONNECTIONS", 4, 1, 32),
            connect_timeout=_integer(source, "RESEARCH_DB_CONNECT_TIMEOUT_SECONDS", 5, 1, 60),
            read_timeout=_integer(source, "RESEARCH_DB_READ_TIMEOUT_SECONDS", 15, 1, 120),
            write_timeout=_integer(source, "RESEARCH_DB_WRITE_TIMEOUT_SECONDS", 15, 1, 120),
        )


@dataclass(frozen=True)
class ApiSettings:
    internal_token: str
    intake_enabled: bool
    request_max_bytes: int
    max_attempts_limit: int
    jobs_database_required: bool

    @classmethod
    def from_env(cls, values: Mapping[str, str] | None = None) -> "ApiSettings":
        source = os.environ if values is None else values
        return cls(
            internal_token=_secret(source, "RESEARCH_INTERNAL_TOKEN"),
            intake_enabled=_boolean(source, "RESEARCH_INTAKE_ENABLED", False),
            request_max_bytes=_integer(source, "RESEARCH_REQUEST_MAX_BYTES", 524288, 4096, 4194304),
            max_attempts_limit=_integer(source, "RESEARCH_MAX_ATTEMPTS_LIMIT", 5, 1, 10),
            jobs_database_required=_boolean(source, "RESEARCH_JOBS_DATABASE_REQUIRED", False),
        )


@dataclass(frozen=True)
class DiagnosticsSettings:
    enabled: bool
    token: str
    max_concurrency: int

    @classmethod
    def from_env(cls, values: Mapping[str, str] | None = None) -> "DiagnosticsSettings":
        source = os.environ if values is None else values
        return cls(
            enabled=_diagnostics_boolean(source, DIAGNOSTICS_ENABLED_ENV, False),
            token=_secret(source, DIAGNOSTICS_TOKEN_ENV),
            max_concurrency=_integer(source, DIAGNOSTICS_MAX_CONCURRENCY_ENV, 1, 1, 4),
        )


@dataclass(frozen=True)
class WorkerSettings:
    claim_enabled: bool
    worker_id: str
    lease_seconds: int
    heartbeat_seconds: int
    poll_seconds: float
    retry_backoff_seconds: int
    max_attempts_limit: int
    task_timeout_seconds: int
    heartbeat_file: str

    @classmethod
    def from_env(cls, values: Mapping[str, str] | None = None) -> "WorkerSettings":
        source = os.environ if values is None else values
        lease = _integer(source, "RESEARCH_LEASE_SECONDS", 30, 6, 600)
        heartbeat = _integer(source, "RESEARCH_HEARTBEAT_SECONDS", 10, 1, 300)
        if heartbeat * 2 >= lease:
            raise ConfigurationError("RESEARCH_HEARTBEAT_SECONDS must be less than half of RESEARCH_LEASE_SECONDS")
        poll_raw = _text(source, "RESEARCH_POLL_SECONDS", "1.0")
        try:
            poll = float(poll_raw)
        except ValueError as error:
            raise ConfigurationError("RESEARCH_POLL_SECONDS must be numeric") from error
        if not 0.1 <= poll <= 60:
            raise ConfigurationError("RESEARCH_POLL_SECONDS must be between 0.1 and 60")
        node = os.uname().nodename if hasattr(os, "uname") else "worker"
        worker_id = _text(source, "RESEARCH_WORKER_ID") or f"{node}-{os.getpid()}"
        if len(worker_id) > 128:
            raise ConfigurationError("RESEARCH_WORKER_ID must be at most 128 characters")
        return cls(
            claim_enabled=_boolean(source, "RESEARCH_CLAIM_ENABLED", False),
            worker_id=worker_id,
            lease_seconds=lease,
            heartbeat_seconds=heartbeat,
            poll_seconds=poll,
            retry_backoff_seconds=_integer(source, "RESEARCH_RETRY_BACKOFF_SECONDS", 5, 0, 3600),
            max_attempts_limit=_integer(source, "RESEARCH_MAX_ATTEMPTS_LIMIT", 5, 1, 10),
            task_timeout_seconds=_integer(source, "RESEARCH_TASK_TIMEOUT_SECONDS", 300, 1, 3600),
            heartbeat_file=_text(source, "RESEARCH_WORKER_HEARTBEAT_FILE", "/tmp/research-worker-heartbeat"),
        )
