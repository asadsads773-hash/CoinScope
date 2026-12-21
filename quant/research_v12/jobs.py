from datetime import timezone
from typing import Any

from . import LEGACY_TASK_TYPE, REQUEST_DIGEST_VERSION, TASK_TYPE
from .canonical import digest_json
from .repository import IdempotencyConflict, ResearchRepository, Submission, SubmitResult
from .schemas import SubmitJobRequest


class JobRequestError(ValueError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def _mysql_utc(value):
    return value.astimezone(timezone.utc).replace(tzinfo=None).strftime("%Y-%m-%d %H:%M:%S.%f")


class ResearchJobService:
    def __init__(self, repository: ResearchRepository, max_attempts_limit: int):
        self.repository = repository
        self.max_attempts_limit = max_attempts_limit

    def submit(self, request: SubmitJobRequest) -> SubmitResult:
        if request.max_attempts > self.max_attempts_limit:
            raise JobRequestError(
                "MAX_ATTEMPTS_TOO_HIGH",
                f"maxAttempts must be at most {self.max_attempts_limit}",
            )
        normalized_input = request.input.to_payload()
        input_digest = digest_json(normalized_input)
        task_type = TASK_TYPE if request.task_type == LEGACY_TASK_TYPE else request.task_type
        schedule = request.schedule
        schedule_iso = schedule.closeAt.isoformat() if schedule is not None else None
        digest_payload = {
            "taskType": task_type,
            "algorithmVersion": request.algorithm_version,
            "parameters": request.parameters,
            "inputDigest": input_digest,
            "triggerKind": "SCHEDULE" if schedule is not None else "API",
            "schedule": (
                {
                    "market": schedule.market,
                    "timeframe": schedule.timeframe,
                    "closeAt": schedule_iso,
                }
                if schedule is not None
                else None
            ),
        }
        legacy_request_digest = digest_json(digest_payload)
        request_digest = digest_json({
            **digest_payload,
            "maxAttempts": request.max_attempts,
        })
        submission = Submission(
            task_type=task_type,
            subject=request.subject,
            idempotency_key=request.idempotency_key,
            algorithm_version=request.algorithm_version,
            parameters=request.parameters,
            input_payload=normalized_input,
            input_digest=input_digest,
            request_digest=request_digest,
            legacy_request_digest=legacy_request_digest,
            request_digest_version=REQUEST_DIGEST_VERSION,
            max_attempts=request.max_attempts,
            trigger_kind="SCHEDULE" if schedule is not None else "API",
            schedule_market=schedule.market if schedule is not None else None,
            schedule_timeframe=schedule.timeframe if schedule is not None else None,
            schedule_close_at=_mysql_utc(schedule.closeAt) if schedule is not None else None,
        )
        return self.repository.submit(submission)

    def get(self, job_id: str) -> dict[str, Any] | None:
        return self.repository.get_job(job_id)

    def list(
        self,
        subject: str | None,
        status: str | None,
        limit: int,
        *,
        idempotency_key: str | None = None,
        market: str | None = None,
        timeframe: str | None = None,
        from_at: str | None = None,
        to_at: str | None = None,
    ) -> list[dict[str, Any]]:
        return self.repository.list_jobs(
            subject=subject,
            status=status,
            limit=limit,
            idempotency_key=idempotency_key,
            market=market,
            timeframe=timeframe,
            from_at=from_at,
            to_at=to_at,
        )

    def events(self, job_id: str, after: int, limit: int) -> dict[str, Any] | None:
        job = self.repository.get_job(job_id)
        if job is None:
            return None
        events = self.repository.list_events(job_id, after, limit)
        return {
            "jobId": job_id,
            "events": events,
            "nextAfter": events[-1]["seq"] if events else max(0, after),
            "terminal": job["status"] in {"SUCCEEDED", "FAILED", "CANCELLED"},
        }

    def result(self, job_id: str) -> tuple[dict[str, Any] | None, dict[str, Any] | None]:
        job = self.repository.get_job(job_id)
        if job is None:
            return None, None
        return job, self.repository.get_result(job_id)

    def cancel(self, job_id: str, subject: str, requested_by: str) -> dict[str, Any] | None:
        return self.repository.cancel_job(job_id, subject, requested_by)

    def status(self) -> dict[str, Any]:
        return self.repository.status_summary()


__all__ = ["IdempotencyConflict", "JobRequestError", "ResearchJobService"]
