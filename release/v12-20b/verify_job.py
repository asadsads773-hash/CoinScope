#!/usr/bin/env python3
from __future__ import annotations

import argparse
from hashlib import sha256
import json
from pathlib import Path
import sys
import time
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener


def request_json(opener, request):
    try:
        with opener.open(request, timeout=15) as response:
            return response.status, json.load(response)
    except HTTPError as error:
        body = error.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"HTTP {error.code}: {body[:500]}") from None


def canonical_digest(value) -> str:
    text = json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False)
    return sha256(text.encode("utf-8")).hexdigest()


def hex_digest(value) -> str:
    return value.removeprefix("sha256:") if isinstance(value, str) else ""


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--token-file", required=True)
    parser.add_argument("--fixture", required=True)
    parser.add_argument("--key", required=True)
    parser.add_argument("--timeout", type=int, default=120)
    arguments = parser.parse_args()

    token = Path(arguments.token_file).read_text(encoding="utf-8").strip()
    fixture = json.loads(Path(arguments.fixture).read_text(encoding="utf-8"))
    payload = fixture["payload"]
    body = {
        "taskType": "BTC_4H_MARKET_STATE",
        "subject": "release-verification",
        "idempotencyKey": arguments.key,
        "algorithmVersion": "research-v12.20A.1",
        "parameters": {"market": "BTC-USDT-SWAP", "timeframe": "4H", "candleCount": 300},
        "input": payload,
        "maxAttempts": 2,
    }
    headers = {
        "Content-Type": "application/json",
        "X-Research-Service-Token": token,
    }
    opener = build_opener(ProxyHandler({}))
    base = arguments.base_url.rstrip("/")
    request = Request(
        f"{base}/internal/v1/jobs",
        data=json.dumps(body, allow_nan=False).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    status, submitted = request_json(opener, request)
    if status != 202:
        raise RuntimeError(f"submission returned {status}, expected 202")
    job_id = submitted["jobId"]
    deadline = time.monotonic() + arguments.timeout
    job = None
    while time.monotonic() < deadline:
        _, job = request_json(
            opener,
            Request(f"{base}/internal/v1/jobs/{job_id}", headers=headers),
        )
        if job["status"] in {"SUCCEEDED", "FAILED", "CANCELLED"}:
            break
        time.sleep(1)
    if job is None or job["status"] != "SUCCEEDED":
        raise RuntimeError(f"job {job_id} did not succeed: {job and job.get('status')}")

    _, result = request_json(
        opener,
        Request(f"{base}/internal/v1/jobs/{job_id}/result", headers=headers),
    )
    output = result.get("output")
    if result.get("terminalStatus") != "SUCCEEDED" or not isinstance(output, dict):
        raise RuntimeError("result is not a successful research output")
    if output.get("executionMode") != "research" or "commands" in output:
        raise RuntimeError("result is not read-only research output")
    if hex_digest(result.get("outputDigest")) != canonical_digest(output):
        raise RuntimeError("result output digest mismatch")
    expected_input = fixture["digest"].removeprefix("sha256:")
    if hex_digest(result.get("inputDigest")) != expected_input:
        raise RuntimeError("job input digest does not match the frozen fixture")

    _, events = request_json(
        opener,
        Request(f"{base}/internal/v1/jobs/{job_id}/events?after=0&limit=500", headers=headers),
    )
    sequence = [event["seq"] for event in events["events"]]
    progress = [event["progress"] for event in events["events"]]
    if sequence != list(range(1, len(sequence) + 1)):
        raise RuntimeError("event sequence is not strictly increasing from 1")
    if progress != sorted(progress) or not events.get("terminal"):
        raise RuntimeError("event progress is not monotonic or terminal event is missing")

    print(json.dumps({
        "jobId": job_id,
        "status": job["status"],
        "attemptNo": job["attemptNo"],
        "resultTerminalStatus": result["terminalStatus"],
        "outputDigest": result["outputDigest"],
        "events": len(sequence),
        "deduplicated": bool(submitted.get("deduplicated")),
    }, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as error:
        print(f"verification failed: {error}", file=sys.stderr)
        raise SystemExit(1)
