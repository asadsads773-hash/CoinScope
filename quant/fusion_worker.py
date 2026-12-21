"""One writer publishes complete reports after each BTC 4H close."""
import argparse
from datetime import datetime, timedelta, timezone
from hashlib import sha256
import json
import logging
import os
from pathlib import Path
from tempfile import NamedTemporaryFile
import time

from filelock import FileLock

from candidate_baseline import STEP, time_string, validate_snapshot
from fetch_research_snapshot import capture, public_fetch
from fusion_plan import PLAN
from fusion_forward import advance, forward_report, validate_history

RETRY_SECONDS = 120


def encode(data):
    return json.dumps(data, ensure_ascii=False, allow_nan=False, default=str, separators=(',', ':')).encode()


def publish(path, data):
    """Replace individual files atomically even if serialization or a write fails."""
    payload = data if isinstance(data, bytes) else encode(data)
    with NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        temporary = Path(stream.name)
        try:
            stream.write(payload)
            stream.flush()
            os.fsync(stream.fileno())
        except BaseException:
            stream.close()
            temporary.unlink(missing_ok=True)
            raise
    try:
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def finish_pending(directory):
    """A pre-written batch can be installed again after interruption. Publish the API file last."""
    pending = directory / 'pending.json'
    if not pending.exists():
        return
    batch = json.loads(pending.read_bytes())
    if 'forward' in batch:
        publish(directory / 'forward.json', batch['forward'])
    if 'snapshot' in batch:
        publish(directory / 'snapshot.json', batch['snapshot'].encode())
    publish(directory / 'report.json', batch['report'])
    pending.unlink()


def prior_report(directory, live):
    finish_pending(directory)
    path = directory / 'report.json'
    if not path.exists():
        if (directory / 'forward.json').exists() and not live:
            raise ValueError('Cannot replay over an existing forward account')
        return None
    report = json.loads(path.read_bytes())
    if report['mode'] != ('watch' if live else 'replay'):
        raise ValueError('Use separate directories for replay and watch')
    if live:
        if report['plan'] != PLAN:
            raise ValueError('Plan changed. Use a separate forward directory.')
        history = json.loads((directory / 'forward.json').read_bytes())
        validate_history(history)
        if (time_string(history['end']) != report['to'] or time_string(history['start']) != report['forward']['from']
                or len(history['bars']) != report['forward']['bars']):
            raise ValueError('Forward history does not match the published report')
        if 'forwardSha256' in report and sha256(encode(history)).hexdigest() != report['forwardSha256']:
            raise ValueError('Forward history checksum mismatch')
    return report


def cached_snapshot(directory, prior, end):
    # Refresh the full history daily, including revisions outside the overlap.
    if not prior or end % 86_400_000 == 0:
        return None
    path = directory / 'snapshot.json'
    if not path.exists():
        return None
    content = path.read_bytes()
    if sha256(content).hexdigest() != prior['inputSha256']:
        logging.warning('Snapshot checksum mismatch. Requesting full history.')
        return None
    previous = json.loads(content)
    if time_string(previous['end']) != prior['to']:
        return None
    validate_snapshot(previous)
    return previous


def run_experiment(data, source_digest, depth):
    # A same-close check only needs the clock and the integrity of the previous batch.
    from fusion_experiment import run_experiment as run
    return run(data, source_digest, depth)


def compute(directory, data, *, live, source_digest=None, depth=None, observed_at=None, raw=None, isolate=False):
    if isolate:
        # Free native model and backtest allocations between closes. Only the
        # parent owns the writer lock, the observation clock and publication.
        from concurrent.futures import ProcessPoolExecutor
        from multiprocessing import get_context
        with ProcessPoolExecutor(max_workers=1, mp_context=get_context('spawn')) as worker:
            report = worker.submit(run_experiment, data, source_digest, depth).result()
    else:
        report = run_experiment(data, source_digest, depth)
    report['mode'] = 'watch' if live else 'replay'
    report['updatedAt'] = datetime.now(timezone.utc).isoformat()
    batch = {'report': report}
    if live:
        state = directory / 'forward.json'
        previous = json.loads(state.read_bytes()) if state.exists() else None
        history = advance(previous, data, report, observed_at=observed_at() if observed_at else None)
        report['forward'] = forward_report(history)
        report['forwardSha256'] = sha256(encode(history)).hexdigest()
        batch['forward'] = history
    if raw is None and source_digest is None:
        raw = encode(data)
    if raw is not None:
        if sha256(raw).hexdigest() != report['inputSha256']:
            raise ValueError('Report digest does not match the input snapshot')
        batch['snapshot'] = raw.decode('utf-8')
    publish(directory / 'pending.json', batch)
    finish_pending(directory)
    return report


def run_once(directory, data, *, live=False, source_digest=None, depth=None, raw=None):
    directory.mkdir(parents=True, exist_ok=True)
    with FileLock(str(directory / 'writer.lock'), timeout=0):
        prior = prior_report(directory, live)
        if live and prior and prior['to'] == time_string(data['end']):
            return prior
        return compute(directory, data, live=live, source_digest=source_digest, depth=depth, raw=raw)


def refresh(directory, fetch, *, continuous=True):
    """Run one scheduler iteration. Keep the lock across capture and publication."""
    directory.mkdir(parents=True, exist_ok=True)
    with FileLock(str(directory / 'writer.lock'), timeout=0):
        status = directory / 'worker-status.json'
        attempt = datetime.now(timezone.utc)
        info = {'plan': PLAN, 'lastAttemptAt': attempt.isoformat()}
        try:
            prior = prior_report(directory, live=True)
            started = time.monotonic()
            now = int(fetch('public/time')[0]['ts'])
            end = now // STEP * STEP
            if not prior or prior['to'] != time_string(end):
                publish(status, {**info, 'phase': 'REFRESHING'})
                cached = cached_snapshot(directory, prior, end)
                data = capture(fetch, end, previous=cached, now=now)
                report = compute(directory, data, live=True, isolate=continuous,
                                 observed_at=lambda: now + int(1000 * (time.monotonic() - started)))
                logging.info('Published %s, %s matched signals', report['to'], report['matched'])
            publish(status, {**info, 'phase': 'READY'})
            until_close = (end + STEP - now) / 1000 - (time.monotonic() - started)
            return max(1, min(900, until_close + 30))
        except Exception:
            if continuous:
                retry = datetime.now(timezone.utc) + timedelta(seconds=RETRY_SECONDS)
                info['nextRetryAt'] = retry.isoformat()
            publish(status, {**info, 'phase': 'RETRY'})
            raise


def watch(directory, fetch):
    while True:
        try:
            delay = refresh(directory, fetch)
        except Exception:
            logging.exception('Refresh failed. Retaining the last complete report and retrying in %s seconds', RETRY_SECONDS)
            delay = RETRY_SECONDS
        time.sleep(delay)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--depth', type=Path, help='Directory of timestamped OKX order book and trade samples')
    source = parser.add_mutually_exclusive_group()
    source.add_argument('--input', type=Path, help='Replay a saved snapshot without network access')
    source.add_argument('--refresh', action='store_true', help='Update a watch directory once, then exit')
    source.add_argument('--watch', action='store_true', help='Follow OKX 4H closes and start fresh forward accounts')
    args = parser.parse_args()
    if args.depth and not args.input:
        parser.error('--depth requires a frozen --input snapshot')
    logging.basicConfig(level=logging.INFO)
    fetch = public_fetch(os.getenv('OKX_HTTP_PROXY') or None)
    if args.watch:
        watch(args.directory, fetch)
        return
    if args.refresh:
        delay = refresh(args.directory, fetch, continuous=False)
        logging.info('Watch directory is up to date. Suggested next check in %.0f seconds.', delay)
        return
    if args.input:
        raw = args.input.read_bytes()
        report = run_once(args.directory, json.loads(raw), source_digest=sha256(raw).hexdigest(), depth=args.depth, raw=raw)
    else:
        report = run_once(args.directory, capture(fetch))
    print(report['to'], {key: row['vnStress'] for key, row in report['runs'].items()})


if __name__ == '__main__':
    main()
