#!/usr/bin/env python3
"""Verify that research rollback drained in-flight work without hiding RUNNING jobs."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
import time
from urllib.request import ProxyHandler, Request, build_opener


def _summary(status: dict) -> dict:
    lane = status.get("heavyLane") or {}
    in_flight = status.get("inFlight") or {}
    return {
        "state": (status.get("drain") or {}).get("state", "UNKNOWN"),
        "intakeEnabled": status.get("intakeEnabled"),
        "claimEnabled": status.get("claimEnabled"),
        "queueState": status.get("queueState"),
        "queueLength": status.get("queueLength"),
        "executableQueueLength": status.get("executableQueueLength"),
        "heavyLaneActive": bool(lane.get("active")),
        "counts": status.get("counts", {}),
        "inFlight": {
            "count": in_flight.get("count", 0),
            "expiredLeaseCount": in_flight.get("expiredLeaseCount", 0),
            "pendingRecoveryCount": in_flight.get("pendingRecoveryCount", 0),
            "recoveryState": in_flight.get("recoveryState", "UNKNOWN"),
            "jobs": in_flight.get("jobs", []),
        },
        "workerHeartbeatState": status.get("workerHeartbeatState"),
        "workers": status.get("workers", []),
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--token-file", required=True)
    parser.add_argument("--timeout", type=int, default=120)
    parser.add_argument("--require-intake-closed", action="store_true")
    arguments = parser.parse_args()
    token = Path(arguments.token_file).read_text(encoding="utf-8").strip()
    opener = build_opener(ProxyHandler({}))
    url = arguments.base_url.rstrip("/") + "/internal/v1/status"
    deadline = time.monotonic() + arguments.timeout
    last: dict | None = None
    last_error: str | None = None
    while time.monotonic() < deadline:
        try:
            with opener.open(
                Request(url, headers={"X-Research-Service-Token": token}),
                timeout=15,
            ) as response:
                last = json.load(response)
        except Exception as error:
            last_error = f"{type(error).__name__}: {error}"
            time.sleep(1)
            continue
        summary = _summary(last)
        pending_recovery = int(summary["inFlight"]["pendingRecoveryCount"])
        running = int(summary["counts"].get("RUNNING", 0))
        if pending_recovery > 0:
            print(json.dumps({
                **summary,
                "state": "PENDING_RECOVERY",
                "message": (
                    "RUNNING jobs have expired leases; claims are closed so no worker "
                    "can take them over. Restart a claim-enabled worker with the same "
                    "schema to resume from the last valid checkpoint."
                ),
            }, ensure_ascii=False))
            return 2
        if arguments.require_intake_closed and summary["intakeEnabled"] is not False:
            time.sleep(1)
            continue
        if (
            summary["state"] == "DRAINED"
            and not summary["heavyLaneActive"]
            and running == 0
            and int(summary["inFlight"]["count"]) == 0
        ):
            print(json.dumps(summary, ensure_ascii=False))
            return 0
        time.sleep(1)
    if last is not None:
        print(json.dumps({
            **_summary(last),
            "state": "DRAIN_TIMEOUT",
        }, ensure_ascii=False), file=sys.stderr)
    else:
        print(f"drain check failed: {last_error or 'no status response'}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as error:
        print(f"drain check failed: {error}", file=sys.stderr)
        raise SystemExit(1)
