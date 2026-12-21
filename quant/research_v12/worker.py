import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import logging
import os
from pathlib import Path
import signal
import sys
import threading
import time
from typing import Any, Callable

from pydantic import ValidationError
from runner import InputError

from . import AI_RESEARCH_STAGE_TYPE, AI_RESEARCH_STAGE_VERSIONS, SUPPORTED_ALGORITHM_VERSIONS
from .canonical import canonical_json, digest_json
from .compute import compute_market_state as execute_market_state
from .config import ConfigurationError, DatabaseSettings, WorkerSettings
from .db import Database
from .repository import ResearchRepository
from .schemas import AiResearchStageInput, MarketStateRequest


LOGGER = logging.getLogger("coinscope.research.worker")
CONTROL_STATUSES = {"CANCEL_REQUESTED", "LEASE_LOST"}


class PermanentComputeError(RuntimeError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


class TaskTimeout(TimeoutError):
    pass


@contextmanager
def _task_deadline(seconds: int):
    if not hasattr(signal, "SIGALRM") or threading.current_thread() is not threading.main_thread():
        started = time.monotonic()
        yield
        if time.monotonic() - started > seconds:
            raise TaskTimeout(f"research task exceeded {seconds} seconds")
        return

    def expire(_signum, _frame):
        raise TaskTimeout(f"research task exceeded {seconds} seconds")

    previous = signal.getsignal(signal.SIGALRM)
    signal.signal(signal.SIGALRM, expire)
    signal.setitimer(signal.ITIMER_REAL, seconds)
    try:
        yield
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        signal.signal(signal.SIGALRM, previous)


def compute_market_state_job(
    input_payload: dict[str, Any],
    algorithm_version: str,
    checkpoint: Callable[[dict[str, Any], int], str],
) -> tuple[dict[str, Any], dict[str, Any]]:
    if algorithm_version not in SUPPORTED_ALGORITHM_VERSIONS:
        raise PermanentComputeError("ALGORITHM_VERSION_UNSUPPORTED", "unsupported algorithm version")
    status = checkpoint(
        {
            "stage": "input_validated",
            "progress": 20,
            "payload": {
                "candleCount": len(input_payload.get("candles") or []),
                "observedAt": input_payload.get("observedAt"),
            },
        },
        20,
    )
    if status != "SAVED":
        raise PermanentComputeError(status, f"checkpoint stopped compute: {status}")
    try:
        request = MarketStateRequest.model_validate(input_payload)
        output = execute_market_state(request)
    except ValidationError as error:
        raise PermanentComputeError("INPUT_REJECTED", "frozen input failed revalidation") from error
    except InputError as error:
        raise PermanentComputeError("INPUT_REJECTED", str(error)) from error
    except ValueError as error:
        raise PermanentComputeError("INPUT_REJECTED", str(error)) from error
    if output.get("executionMode") != "research":
        raise PermanentComputeError("EXECUTION_MODE_INVALID", "research output is not read-only")
    if "commands" in output:
        raise PermanentComputeError("EXECUTION_COMMAND_FORBIDDEN", "research output contains execution commands")
    if output.get("service", {}).get("tradingEnabled") is not False:
        raise PermanentComputeError("TRADING_FLAG_INVALID", "research output did not disable trading")
    try:
        canonical_json(output)
    except (TypeError, ValueError) as error:
        raise PermanentComputeError("OUTPUT_INVALID", "research output is not finite JSON") from error
    state_summary = output.get("marketState") if isinstance(output.get("marketState"), dict) else {}
    derived_quality = state_summary.get("dataQuality") if isinstance(state_summary.get("dataQuality"), dict) else {}
    quality = {
        "market": request.instId,
        "timeframe": request.bar,
        "closeAt": state_summary.get("cutoff"),
        "state": state_summary.get("state", "unknown"),
        "candleCount": len(request.candles),
        "pairedCandleCount": len(request.pairedCandles),
        "effectiveSamples": state_summary.get("effectiveSamples"),
        "candles": derived_quality.get("candles", "unknown"),
        "pairedCandles": derived_quality.get("pairedCandles", "unknown"),
        "orderFlow": derived_quality.get("orderFlow", "unknown"),
        "funding": derived_quality.get("funding", "unknown"),
        "qualitySource": derived_quality.get("source", "unknown"),
        "qualityProvenance": derived_quality.get("provenance"),
        "checks": [check.model_dump() for check in request.dataChecks],
        "inputDigest": "sha256:" + digest_json(request.to_payload()),
        "algorithmVersion": algorithm_version,
        "serviceAlgorithmVersion": output.get("algorithmVersion"),
        "outputDigest": digest_json(output),
    }
    status = checkpoint(
        {
            "stage": "computed",
            "progress": 90,
            "payload": {"output": output, "dataQuality": quality},
        },
        90,
    )
    if status != "SAVED":
        raise PermanentComputeError(status, f"checkpoint stopped compute: {status}")
    return output, quality


def compute_ai_research_stage_job(
    input_payload: dict[str, Any],
    algorithm_version: str,
    checkpoint: Callable[[dict[str, Any], int], str],
) -> tuple[dict[str, Any], dict[str, Any]]:
    """Run one deterministic 23-27 stage from frozen, verified parent evidence."""
    try:
        request = AiResearchStageInput.model_validate(input_payload)
    except ValidationError as error:
        raise PermanentComputeError("INPUT_REJECTED", "frozen AI research input failed validation") from error
    expected = AI_RESEARCH_STAGE_VERSIONS.get(request.item)
    if not expected or expected != algorithm_version:
        raise PermanentComputeError(
            "ALGORITHM_VERSION_UNSUPPORTED", "AI research algorithm version does not match the item"
        )
    status = checkpoint(
        {
            "stage": "input_validated",
            "progress": 20,
            "payload": {
                "item": request.item,
                "proposalHash": request.proposal_hash,
                "parentJobId": request.parent_job_id,
            },
        },
        20,
    )
    if status != "SAVED":
        raise PermanentComputeError(status, f"checkpoint stopped compute: {status}")
    from ai_research_jobs import ITEM_TASKS, ResearchJobRequestError, execute_research_stage
    from round3_ops12 import digest_json

    parameters = request.to_payload()
    parameters["taskName"] = ITEM_TASKS[request.item]
    parameters["inputDigest"] = digest_json(input_payload)
    try:
        output = execute_research_stage(request.item, parameters)
    except ResearchJobRequestError as error:
        raise PermanentComputeError(error.code, error.message) from error
    if output.get("executionMode") != "research":
        raise PermanentComputeError("EXECUTION_MODE_INVALID", "research output is not read-only")
    if "commands" in output:
        raise PermanentComputeError("EXECUTION_COMMAND_FORBIDDEN", "research output contains execution commands")
    if output.get("service", {}).get("tradingEnabled") is not False:
        raise PermanentComputeError("TRADING_FLAG_INVALID", "research output did not disable trading")
    quality = {
        "taskType": AI_RESEARCH_STAGE_TYPE,
        "item": request.item,
        "inputDigest": digest_json(input_payload),
        "algorithmVersion": algorithm_version,
        "proposalHash": request.proposal_hash,
        "verifiedParent": request.verified_parent is not None,
        "parentJobId": request.parent_job_id,
        "resultProvenance": output.get("outputDigest"),
    }
    status = checkpoint(
        {"stage": "computed", "progress": 90, "payload": {"output": output, "dataQuality": quality}},
        90,
    )
    if status != "SAVED":
        raise PermanentComputeError(status, f"checkpoint stopped compute: {status}")
    return output, quality


def compute_research_job(
    input_payload: dict[str, Any],
    algorithm_version: str,
    checkpoint: Callable[[dict[str, Any], int], str],
) -> tuple[dict[str, Any], dict[str, Any]]:
    if input_payload.get("schemaVersion") == "v12.ai-research.stage-input.v1":
        return compute_ai_research_stage_job(input_payload, algorithm_version, checkpoint)
    return compute_market_state_job(input_payload, algorithm_version, checkpoint)


class ResearchWorker:
    def __init__(
        self,
        repository: ResearchRepository,
        settings: WorkerSettings,
        compute: Callable[
            [dict[str, Any], str, Callable[[dict[str, Any], int], str]],
            tuple[dict[str, Any], dict[str, Any]],
        ] = compute_research_job,
        stop_event: threading.Event | None = None,
    ):
        self.repository = repository
        self.settings = settings
        self.compute = compute
        self.stop_event = stop_event or threading.Event()
        self._current: tuple[str, str, int] | None = None
        self._current_lock = threading.Lock()
        self._heartbeat_stop = threading.Event()
        self._heartbeat_thread: threading.Thread | None = None

    def _write_heartbeat(self) -> None:
        target = Path(self.settings.heartbeat_file)
        target.parent.mkdir(parents=True, exist_ok=True)
        temporary = target.with_name(f".{target.name}.{os.getpid()}.{threading.get_ident()}")
        temporary.write_text(datetime.now(timezone.utc).isoformat(), encoding="utf-8")
        os.replace(temporary, target)

    def _heartbeat_once(self) -> bool:
        with self._current_lock:
            current = self._current
        if current is None:
            self.repository.touch_worker(
                self.settings.worker_id,
                self.settings.heartbeat_seconds,
                None,
                self.settings.claim_enabled,
            )
        else:
            job_id, token, attempt_no = current
            renewed = self.repository.heartbeat(
                job_id,
                self.settings.worker_id,
                token,
                attempt_no,
                self.settings.lease_seconds,
            )
            if not renewed:
                return False
            self.repository.touch_worker(
                self.settings.worker_id,
                self.settings.heartbeat_seconds,
                job_id,
                self.settings.claim_enabled,
            )
        self._write_heartbeat()
        return True

    def _heartbeat_loop(self) -> None:
        while not self._heartbeat_stop.is_set():
            try:
                self._heartbeat_once()
            except Exception:
                LOGGER.exception("worker heartbeat failed")
            self._heartbeat_stop.wait(self.settings.heartbeat_seconds)

    def start_heartbeat(self) -> None:
        if self._heartbeat_thread is not None and self._heartbeat_thread.is_alive():
            return
        self._heartbeat_stop.clear()
        self._heartbeat_thread = threading.Thread(
            target=self._heartbeat_loop,
            name="research-heartbeat",
            daemon=True,
        )
        self._heartbeat_thread.start()

    def stop_heartbeat(self) -> None:
        self._heartbeat_stop.set()
        if self._heartbeat_thread is not None:
            self._heartbeat_thread.join(timeout=self.settings.heartbeat_seconds + 5)
            self._heartbeat_thread = None

    def _set_current(self, job_id: str | None, token: str | None = None, attempt_no: int | None = None) -> None:
        with self._current_lock:
            self._current = None if job_id is None else (job_id, token, attempt_no)

    def _valid_computed_checkpoint(self, checkpoint: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any]] | None:
        if checkpoint["payload"].get("stage") != "computed":
            return None
        data = checkpoint["payload"].get("payload")
        if not isinstance(data, dict):
            return None
        output = data.get("output")
        quality = data.get("dataQuality")
        if not isinstance(output, dict) or not isinstance(quality, dict):
            return None
        if output.get("executionMode") != "research" or "commands" in output:
            return None
        if quality.get("outputDigest") != digest_json(output):
            return None
        return output, quality

    def _complete(self, claim: dict[str, Any], output: dict[str, Any], quality: dict[str, Any]) -> str:
        status = self.repository.complete_success(
            claim["jobId"],
            self.settings.worker_id,
            claim["leaseToken"],
            claim["attemptNo"],
            output,
            quality,
        )
        if status == "CANCEL_REQUESTED":
            return self.repository.complete_cancelled(
                claim["jobId"],
                self.settings.worker_id,
                claim["leaseToken"],
                claim["attemptNo"],
            )
        return status

    def _fail(self, claim: dict[str, Any], code: str, message: str, retryable: bool) -> str:
        status = self.repository.fail_attempt(
            claim["jobId"],
            self.settings.worker_id,
            claim["leaseToken"],
            claim["attemptNo"],
            code,
            message,
            retryable,
            self.settings.retry_backoff_seconds,
            self.settings.max_attempts_limit,
        )
        if status == "CANCEL_REQUESTED":
            return self.repository.complete_cancelled(
                claim["jobId"],
                self.settings.worker_id,
                claim["leaseToken"],
                claim["attemptNo"],
            )
        return status

    def process_claim(self, claim: dict[str, Any]) -> str:
        job_id = claim["jobId"]
        self._set_current(job_id, claim["leaseToken"], claim["attemptNo"])
        try:
            checkpoint = self.repository.load_checkpoint(job_id)
            if checkpoint is not None:
                resumed = self._valid_computed_checkpoint(checkpoint)
                if resumed is not None:
                    return self._complete(claim, resumed[0], resumed[1])

            def save_checkpoint(payload: dict[str, Any], progress: int) -> str:
                return self.repository.save_checkpoint(
                    job_id,
                    self.settings.worker_id,
                    claim["leaseToken"],
                    claim["attemptNo"],
                    payload,
                    progress,
                )

            with _task_deadline(self.settings.task_timeout_seconds):
                output, quality = self.compute(
                    claim["inputPayload"],
                    claim["algorithmVersion"],
                    save_checkpoint,
                )
            return self._complete(claim, output, quality)
        except PermanentComputeError as error:
            if error.code == "CANCEL_REQUESTED":
                return self.repository.complete_cancelled(
                    job_id,
                    self.settings.worker_id,
                    claim["leaseToken"],
                    claim["attemptNo"],
                )
            if error.code in CONTROL_STATUSES:
                return "LEASE_LOST"
            return self._fail(claim, error.code, str(error), False)
        except TaskTimeout as error:
            return self._fail(claim, "TASK_TIMEOUT", str(error), False)
        except Exception as error:
            LOGGER.exception("research attempt failed unexpectedly for %s", job_id)
            return self._fail(
                claim,
                "INTERNAL_ERROR",
                f"{type(error).__name__}: {error}",
                True,
            )
        finally:
            self._set_current(None)

    def run(self) -> int:
        self.start_heartbeat()
        previous_handlers: dict[int, Any] = {}
        if threading.current_thread() is threading.main_thread():
            for signum in (signal.SIGINT, signal.SIGTERM):
                previous_handlers[signum] = signal.getsignal(signum)
                signal.signal(signum, lambda _signum, _frame: self.stop_event.set())
        try:
            while not self.stop_event.is_set():
                if not self.settings.claim_enabled:
                    self.stop_event.wait(self.settings.poll_seconds)
                    continue
                try:
                    claim = self.repository.claim_next(
                        self.settings.worker_id,
                        self.settings.lease_seconds,
                        self.settings.retry_backoff_seconds,
                        self.settings.max_attempts_limit,
                    )
                except Exception:
                    LOGGER.exception("worker claim failed")
                    self.stop_event.wait(self.settings.poll_seconds)
                    continue
                if claim is None:
                    self.stop_event.wait(self.settings.poll_seconds)
                    continue
                try:
                    self.process_claim(claim)
                except Exception:
                    LOGGER.exception("worker could not finalize job %s", claim["jobId"])
        finally:
            self.stop_heartbeat()
            try:
                self.repository.touch_worker(
                    self.settings.worker_id,
                    0,
                    None,
                    False,
                )
            except Exception:
                LOGGER.exception("worker could not record its stopped state")
            for signum, handler in previous_handlers.items():
                signal.signal(signum, handler)
        return 0


def health(settings: WorkerSettings) -> bool:
    try:
        modified = Path(settings.heartbeat_file).stat().st_mtime
    except OSError:
        return False
    maximum_age = max(15, settings.heartbeat_seconds * 3)
    return time.time() - modified <= maximum_age


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="CoinScope V12 research worker")
    parser.add_argument("command", choices=["run", "health"])
    arguments = parser.parse_args(argv)
    logging.basicConfig(
        level=os.environ.get("RESEARCH_LOG_LEVEL", "INFO").upper(),
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
    )
    try:
        settings = WorkerSettings.from_env()
        if arguments.command == "health":
            return 0 if health(settings) else 1
        repository = ResearchRepository(Database(DatabaseSettings.from_env()))
        ready, detail = repository.ready(role="worker")
        if not ready:
            print(f"research database is not ready: {detail}", file=sys.stderr)
            return 1
        return ResearchWorker(repository, settings).run()
    except (ConfigurationError, KeyboardInterrupt) as error:
        print(f"worker failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
