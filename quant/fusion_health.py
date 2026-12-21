"""Docker health check for a report published by the continuous 4H worker."""
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import sys


def check(path, now):
    report = json.loads(path.read_bytes())
    if not isinstance(report, dict) or report.get('mode') != 'watch':
        raise ValueError('Expected a watch report')
    stamp = datetime.fromisoformat(report['to'])
    if stamp.tzinfo is None:
        raise ValueError('Missing timezone on report cutoff')
    last_close = now.replace(hour=now.hour // 4 * 4, minute=0, second=0, microsecond=0)
    # Allow time after the UTC close for the public feed to settle and for replay.
    if stamp == last_close:
        return
    if now - last_close < timedelta(minutes=20) and stamp == last_close - timedelta(hours=4):
        return
    raise ValueError(f'Unexpected 4H report cutoff {stamp.isoformat()}')


if __name__ == '__main__':
    try:
        check(Path('/reports/fusion/report.json'), datetime.now(timezone.utc))
    except (OSError, ValueError, KeyError, TypeError) as error:
        sys.exit(str(error))
