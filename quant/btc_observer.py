"""Continuously archive public BTC data and atomically publish its paper report."""

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
from tempfile import NamedTemporaryFile
import time

from btc_forward import PLAN_FILE, STEP, capture, iso, read, replay


BAR_SECONDS = STEP // 1000
CLOSE_DELAY = 180
RETRY_DELAY = 300


def next_delay(now):
    return BAR_SECONDS - (int(now) - CLOSE_DELAY) % BAR_SECONDS


def atomic_write(path, value):
    stream = NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False)
    temporary = Path(stream.name)
    try:
        with stream:
            json.dump(value, stream, default=str, allow_nan=False)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def collect_once(directory, plan, proxy):
    path = directory / "observation.json"
    previous = read(path)["snapshot"] if path.exists() else None
    snapshot = capture(plan, proxy, previous)
    report = replay(plan, snapshot)
    atomic_write(path, {"snapshot": snapshot, "report": report})
    return report


def refresh(directory, plan, proxy, failures=0):
    try:
        report = collect_once(directory, plan, proxy)
    except Exception as error:
        failures += 1
        delay = min(3600, RETRY_DELAY * 2 ** min(failures - 1, 4))
        status = {"phase": "RETRYING", "errorType": type(error).__name__, "consecutiveFailures": failures}
    else:
        failures = 0
        delay = RETRY_DELAY if report["status"] == "INCOMPLETE_FUNDING" else next_delay(time.time())
        status = {"phase": report["status"], "asOf": report["asOf"], "eligibleBars": report["eligibleBars"],
                  "missingFundingEvents": len(report.get("fundingMissingTimes", []))}
    status["nextAttemptAt"] = iso(int((time.time() + delay) * 1000))
    atomic_write(directory / "collector-status.json", status)
    print(json.dumps(status), flush=True)
    return failures, delay


def healthy(directory, now):
    try:
        as_of = datetime.fromisoformat(read(directory / "observation.json")["report"]["asOf"])
        age = (now - as_of).total_seconds()
        return -60 <= age <= BAR_SECONDS + 3 * RETRY_DELAY
    except (OSError, ValueError, KeyError, TypeError):
        return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data-dir", type=Path, required=True)
    parser.add_argument("--proxy")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--once", action="store_true")
    modes.add_argument("--health-check", action="store_true")
    args = parser.parse_args()
    if args.health_check:
        return 0 if healthy(args.data_dir, datetime.now(timezone.utc)) else 1

    # Both the service and manual one-off runs use this lock in the Linux image.
    import fcntl

    args.data_dir.mkdir(parents=True, exist_ok=True)
    with (args.data_dir / "collector.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        plan = read(PLAN_FILE)
        failures = 0
        while True:
            failures, delay = refresh(args.data_dir, plan, args.proxy, failures)
            if args.once:
                return int(bool(failures))
            time.sleep(delay)


if __name__ == "__main__":
    raise SystemExit(main())
