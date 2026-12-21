"""FastAPI entry point for the isolated research service (V12 items 20A/20B).

The service is internal only. It listens on the container network, holds no
exchange or trading-database credential. It exposes health probes, the 20A
diagnostic route (closed by default) and the 20B durable job control plane.
"""
from __future__ import annotations

from hmac import compare_digest
import os
import threading
from datetime import datetime, timezone
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request, Response, status
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from ai_research_context import ContextRequestError, context_from_env
from runner import InputError

from . import ALGORITHM_VERSION, SERVICE_NAME, SERVICE_VERSION
from .compute import compute_market_state, dependency_status
from .config import (
    ApiSettings,
    ConfigurationError,
    DatabaseSettings,
    DiagnosticsSettings,
    DIAGNOSTICS_ENABLED_ENV,
)
from .db import Database
from .jobs import IdempotencyConflict, JobRequestError, ResearchJobService
from .repository import ResearchRepository
from .schemas import CancelRequest, MarketStateRequest, SubmitJobRequest

DIAGNOSTICS_ENV = DIAGNOSTICS_ENABLED_ENV
DIAGNOSTICS_PATH = "/internal/v1/diagnostics/market-state"
DIAGNOSTICS_TOKEN_HEADER = "X-Research-Diagnostics-Token"
INTERNAL_TOKEN_HEADER = "X-Research-Service-Token"
COMPAT_TOKEN_HEADER = "X-Research-Token"
SERVICE_IDENTITY = os.environ.get("RESEARCH_SERVICE_IDENTITY", "coinscope-research-api").strip() or "coinscope-research-api"
DIAGNOSTICS_MAX_BODY_BYTES = 2 * 1024 * 1024
MAX_BODY_BYTES = DIAGNOSTICS_MAX_BODY_BYTES
BODY_METHODS = frozenset({"POST", "PUT", "PATCH"})
DIAGNOSTICS_PATHS = frozenset({DIAGNOSTICS_PATH, DIAGNOSTICS_PATH + "/"})
UNPROCESSABLE = 422

app = FastAPI(title="CoinScope research v12", version=ALGORITHM_VERSION,
              docs_url=None, redoc_url=None, openapi_url=None)

_DIAGNOSTICS_SLOT_LOCK = threading.Lock()
_DIAGNOSTICS_ACTIVE = 0


def diagnostics_enabled() -> bool:
    """The diagnostic endpoint is opt-in and only used for isolated comparison."""
    override = getattr(app.state, "diagnostics_settings", None)
    if override is not None:
        return override.enabled
    return os.environ.get(DIAGNOSTICS_ENV, "false").strip().lower() in {"1", "true", "yes", "on"}


def _diagnostics_settings() -> DiagnosticsSettings:
    override = getattr(app.state, "diagnostics_settings", None)
    if override is not None:
        return override
    try:
        return DiagnosticsSettings.from_env()
    except ConfigurationError as error:
        raise HTTPException(status_code=503, detail="诊断配置不可用。") from error


def _job_settings() -> ApiSettings:
    override = getattr(app.state, "api_settings", None)
    if override is not None:
        return override
    try:
        return ApiSettings.from_env()
    except ConfigurationError as error:
        raise HTTPException(status_code=503, detail="研究任务配置不可用。") from error


def _job_repository() -> ResearchRepository:
    override = getattr(app.state, "research_repository", None)
    if override is not None:
        return override
    try:
        repository = ResearchRepository(Database(DatabaseSettings.from_env()))
    except ConfigurationError as error:
        raise HTTPException(status_code=503, detail="研究任务数据库配置不可用。") from error
    app.state.research_repository = repository
    return repository


def _job_service() -> ResearchJobService:
    settings = _job_settings()
    return ResearchJobService(_job_repository(), settings.max_attempts_limit)


def _filter_time(value: str | None) -> str | None:
    if value is None or not value.strip():
        return None
    try:
        parsed = datetime.fromisoformat(value.strip().replace("Z", "+00:00"))
    except ValueError as error:
        raise HTTPException(status_code=400, detail="时间过滤条件必须为 ISO-8601。") from error
    if parsed.tzinfo is None:
        raise HTTPException(status_code=400, detail="时间过滤条件必须带时区。")
    return parsed.astimezone(timezone.utc).replace(tzinfo=None).strftime("%Y-%m-%d %H:%M:%S.%f")


def authorize_jobs(
    service_token: str | None = Header(default=None, alias=INTERNAL_TOKEN_HEADER),
    legacy_token: str | None = Header(default=None, alias=COMPAT_TOKEN_HEADER),
    authorization: str | None = Header(default=None),
) -> None:
    token = service_token or legacy_token
    if not token and authorization:
        parts = authorization.strip().split(None, 1)
        if len(parts) == 2 and parts[0].lower() == "bearer":
            token = parts[1].strip()
    expected = _job_settings().internal_token
    if not expected:
        raise HTTPException(status_code=503, detail="内部服务令牌未配置。")
    if token is None or not compare_digest(token, expected):
        raise HTTPException(status_code=401, detail="内部服务令牌无效。")


def _diagnostics_identity_error(settings: DiagnosticsSettings,
                                diagnostics_token: str | None) -> tuple[int, str] | None:
    if not settings.enabled:
        return status.HTTP_403_FORBIDDEN, "诊断接口未启用，仅可在隔离对照环境显式开启。"
    if not settings.token:
        return 503, "诊断身份未配置，接口保持关闭。"
    supplied = b"" if diagnostics_token is None else diagnostics_token.encode("utf-8")
    if diagnostics_token is None or not compare_digest(supplied, settings.token.encode("utf-8")):
        return 401, "诊断身份校验失败。"
    return None


def require_diagnostics_identity(
    diagnostics_token: str | None = Header(default=None, alias=DIAGNOSTICS_TOKEN_HEADER),
) -> DiagnosticsSettings:
    settings = _diagnostics_settings()
    error = _diagnostics_identity_error(settings, diagnostics_token)
    if error is not None:
        raise HTTPException(status_code=error[0], detail=error[1])
    return settings


def _diagnostics_slot_acquire(limit: int) -> bool:
    global _DIAGNOSTICS_ACTIVE
    with _DIAGNOSTICS_SLOT_LOCK:
        if _DIAGNOSTICS_ACTIVE >= limit:
            return False
        _DIAGNOSTICS_ACTIVE += 1
        return True


def _diagnostics_slot_release() -> None:
    global _DIAGNOSTICS_ACTIVE
    with _DIAGNOSTICS_SLOT_LOCK:
        _DIAGNOSTICS_ACTIVE = max(0, _DIAGNOSTICS_ACTIVE - 1)


def _json_error(status_code: int, detail: str, headers: dict[str, str] | None = None) -> JSONResponse:
    response_headers = {"X-Research-Service": SERVICE_IDENTITY}
    if headers:
        response_headers.update(headers)
    return JSONResponse(status_code=status_code, content={"detail": detail}, headers=response_headers)


def _body_limit(path: str) -> int:
    if path in DIAGNOSTICS_PATHS:
        return DIAGNOSTICS_MAX_BODY_BYTES
    return _job_settings().request_max_bytes


def _too_large_detail(path: str) -> str:
    if path in DIAGNOSTICS_PATHS:
        return "请求正文超过诊断输入上限。"
    return "请求正文超过研究任务输入上限。"


@app.middleware("http")
async def limit_request_body(request: Request, call_next):
    """Bound the bytes actually read before FastAPI performs model parsing."""
    if request.method in BODY_METHODS:
        try:
            limit = _body_limit(request.url.path)
        except HTTPException as error:
            return _json_error(error.status_code, str(error.detail))
        declared = request.headers.get("content-length")
        if declared is not None:
            try:
                declared_bytes = int(declared)
            except (TypeError, ValueError):
                return _json_error(400, "请求正文长度无效。")
            if declared_bytes < 0:
                return _json_error(400, "请求正文长度无效。")
            if declared_bytes > limit:
                return _json_error(413, _too_large_detail(request.url.path))
        chunks: list[bytes] = []
        received = 0
        async for chunk in request.stream():
            received += len(chunk)
            if received > limit:
                return _json_error(413, _too_large_detail(request.url.path))
            chunks.append(chunk)
        request._body = b"".join(chunks)
        if request.url.path in DIAGNOSTICS_PATHS:
            try:
                settings = _diagnostics_settings()
            except HTTPException as error:
                return _json_error(error.status_code, str(error.detail))
            error = _diagnostics_identity_error(
                settings, request.headers.get(DIAGNOSTICS_TOKEN_HEADER))
            if error is not None:
                return _json_error(error[0], error[1])
    response = await call_next(request)
    response.headers.setdefault("X-Research-Service", SERVICE_IDENTITY)
    return response


@app.exception_handler(RequestValidationError)
def validation_error(_request: Request, error: RequestValidationError) -> JSONResponse:
    """Return a bounded 422 that never echoes raw input or non-finite numbers."""
    details = [{"loc": [str(part) for part in item.get("loc", ())],
                "msg": str(item.get("msg", "")), "type": str(item.get("type", ""))}
               for item in error.errors()]
    return JSONResponse(status_code=UNPROCESSABLE,
                        content={"detail": "研究输入校验失败。", "errors": details})


@app.get("/health/live")
def health_live() -> dict[str, Any]:
    return {"status": "UP", "service": SERVICE_NAME, "serviceVersion": SERVICE_VERSION,
            "algorithmVersion": ALGORITHM_VERSION,
            "time": datetime.now(timezone.utc).isoformat()}


@app.get("/health/ready")
def health_ready(response: Response) -> dict[str, Any]:
    dependencies = dependency_status()
    checks: dict[str, Any] = {"compute": "available", "dependencies": dependencies}
    ready = dependencies["ok"]
    try:
        diagnostics = _diagnostics_settings()
        checks["diagnosticsEnabled"] = diagnostics.enabled
        checks["diagnostics"] = {
            "enabled": diagnostics.enabled,
            "identityConfigured": bool(diagnostics.token),
            "maxConcurrency": diagnostics.max_concurrency,
            "state": "ready" if not diagnostics.enabled or bool(diagnostics.token) else "missing-identity",
        }
        if diagnostics.enabled and not diagnostics.token:
            ready = False
    except HTTPException:
        checks["diagnosticsEnabled"] = diagnostics_enabled()
        checks["diagnostics"] = {"enabled": checks["diagnosticsEnabled"], "state": "configuration-error"}
        if checks["diagnosticsEnabled"]:
            ready = False
    database_required = False
    try:
        settings = _job_settings()
        database_required = settings.jobs_database_required
        if database_required:
            database_ready, database_detail = _job_repository().ready(role="api")
            checks["jobsDatabase"] = {"available": database_ready, **database_detail}
            ready = ready and database_ready
    except HTTPException:
        checks["jobsDatabase"] = {"available": False, "error": "configuration"}
        if database_required or os.environ.get("RESEARCH_JOBS_DATABASE_REQUIRED", "false").strip().lower() in {
            "1", "true", "yes", "on"
        }:
            ready = False
    if not dependencies["ok"]:
        checks["compute"] = "degraded"
    if not ready:
        response.status_code = status.HTTP_503_SERVICE_UNAVAILABLE
        return {"status": "DOWN", "service": SERVICE_NAME, "algorithmVersion": ALGORITHM_VERSION,
                "checks": checks}
    return {"status": "UP", "service": SERVICE_NAME, "serviceVersion": SERVICE_VERSION,
            "algorithmVersion": ALGORITHM_VERSION, "checks": checks}


@app.post(DIAGNOSTICS_PATH)
def market_state(request: MarketStateRequest,
                 diagnostics: DiagnosticsSettings = Depends(require_diagnostics_identity)) -> dict[str, Any]:
    if not _diagnostics_slot_acquire(diagnostics.max_concurrency):
        raise HTTPException(status_code=429, detail="诊断计算并发已满，请稍后重试。",
                            headers={"Retry-After": "1"})
    try:
        try:
            return compute_market_state(request)
        except InputError as error:
            raise HTTPException(status_code=error.status, detail=str(error)) from None
        except ValueError as error:
            raise HTTPException(status_code=UNPROCESSABLE, detail=str(error)) from None
    finally:
        _diagnostics_slot_release()


@app.post("/internal/v1/jobs", status_code=status.HTTP_202_ACCEPTED,
          dependencies=[Depends(authorize_jobs)])
def submit_job(request: SubmitJobRequest) -> JSONResponse:
    if not _job_settings().intake_enabled:
        raise HTTPException(status_code=503, detail="研究任务入队当前关闭。")
    try:
        outcome = _job_service().submit(request)
    except IdempotencyConflict as error:
        raise HTTPException(status_code=409, detail=str(error)) from None
    except JobRequestError as error:
        raise HTTPException(status_code=422, detail=str(error)) from None
    return JSONResponse(
        status_code=status.HTTP_202_ACCEPTED,
        content={
            "jobId": outcome.job["jobId"],
            "status": outcome.job["status"],
            "deduplicated": not outcome.created,
            "job": outcome.job,
        },
    )


@app.get("/internal/v1/jobs", dependencies=[Depends(authorize_jobs)])
def list_jobs(
    subject: str | None = None,
    status_filter: str | None = Query(default=None, alias="status"),
    idempotency_key: str | None = Query(default=None, alias="idempotencyKey"),
    market: str | None = None,
    timeframe: str | None = None,
    from_at: str | None = Query(default=None, alias="from"),
    to_at: str | None = Query(default=None, alias="to"),
    limit: int = Query(default=50, ge=1, le=200),
) -> dict[str, Any]:
    try:
        jobs = _job_service().list(
            subject,
            status_filter,
            limit,
            idempotency_key=idempotency_key,
            market=market.strip().upper() if market else None,
            timeframe=timeframe.strip() if timeframe else None,
            from_at=_filter_time(from_at),
            to_at=_filter_time(to_at),
        )
    except (ValueError, TypeError) as error:
        raise HTTPException(status_code=400, detail=str(error)) from None
    return {"jobs": jobs, "count": len(jobs)}


@app.get("/internal/v1/jobs/{job_id}", dependencies=[Depends(authorize_jobs)])
def get_job(job_id: str) -> dict[str, Any]:
    job = _job_service().get(job_id)
    if job is None:
        raise HTTPException(status_code=404, detail="研究任务不存在。")
    return job


@app.get("/internal/v1/jobs/{job_id}/events", dependencies=[Depends(authorize_jobs)])
def job_events(
    job_id: str,
    after: int = Query(default=0, ge=0),
    limit: int = Query(default=200, ge=1, le=500),
) -> dict[str, Any]:
    result = _job_service().events(job_id, after, limit)
    if result is None:
        raise HTTPException(status_code=404, detail="研究任务不存在。")
    return result


@app.get("/internal/v1/jobs/{job_id}/result", dependencies=[Depends(authorize_jobs)])
def job_result(job_id: str) -> dict[str, Any]:
    job, result = _job_service().result(job_id)
    if job is None:
        raise HTTPException(status_code=404, detail="研究任务不存在。")
    if result is None:
        code = "RESULT_NOT_READY" if job["status"] not in {"SUCCEEDED", "FAILED", "CANCELLED"} else "RESULT_MISSING"
        raise HTTPException(status_code=404, detail=code)
    return result


@app.post("/internal/v1/jobs/{job_id}/cancel", status_code=status.HTTP_202_ACCEPTED,
          dependencies=[Depends(authorize_jobs)])
def cancel_job(job_id: str, request: CancelRequest) -> dict[str, Any]:
    job = _job_service().cancel(job_id, request.subject, request.requested_by)
    if job is None:
        raise HTTPException(status_code=404, detail="研究任务不存在或不属于该主体。")
    return {
        "jobId": job["jobId"],
        "status": job["status"],
        "cancelRequested": job["cancelRequestedAt"] is not None,
        "job": job,
    }


@app.get("/internal/v1/status", dependencies=[Depends(authorize_jobs)])
def internal_status() -> dict[str, Any]:
    settings = _job_settings()
    return {
        "serviceVersion": SERVICE_VERSION,
        "intakeEnabled": settings.intake_enabled,
        "acceptingJobs": settings.intake_enabled,
        "intakeState": "OPEN" if settings.intake_enabled else "CLOSED",
        **_job_service().status(),
    }


@app.get("/internal/v1/ai-context", dependencies=[Depends(authorize_jobs)])
def ai_research_context(limit: int = Query(default=8, ge=1, le=32)) -> dict[str, Any]:
    try:
        return context_from_env(limit)
    except ContextRequestError as error:
        raise HTTPException(status_code=422, detail=error.message) from None
    except (OSError, ValueError):
        raise HTTPException(status_code=503, detail="research context is unavailable") from None
