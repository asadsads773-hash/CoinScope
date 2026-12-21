"""Capture a complete public BTC 4H research input from OKX."""
import argparse
from datetime import datetime
import json
from pathlib import Path
import time
from urllib.parse import urlencode
from urllib.request import ProxyHandler, Request, build_opener

from candidate_baseline import BAR, STEP, SYMBOL, WARM_RESERVE, WINDOW, validate_snapshot


HOSTS = ('https://openapi.okx.com', 'https://www.okx.com')


def public_fetch(proxy=None):
    opener = build_opener(ProxyHandler({'https': proxy}) if proxy else ProxyHandler())

    def fetch(path, **params):
        for attempt in range(3):
            for host in HOSTS:
                url = f'{host}/api/v5/{path}?{urlencode(params)}'
                try:
                    request = Request(url, headers={'User-Agent': 'CoinScope public research'})
                    with opener.open(request, timeout=8) as response:
                        payload = json.load(response)
                    rows = payload.get('data')
                    if payload.get('code') == '0' and isinstance(rows, list) and rows:
                        return rows
                except (OSError, ValueError):
                    continue
            if attempt < 2:
                time.sleep(1)
        raise RuntimeError(f'OKX public data unavailable: {path}')

    return fetch


def collect_history(fetch, path, first, end, stamp_of, accept, *, cached=(), **params):
    # Reuse a prefix only after a fresh page confirms the overlap. A revised
    # observation forces normal pagination all the way to the window start.
    prefix = {stamp_of(row): row for row in cached if first <= stamp_of(row) < end}
    anchor = max(prefix, default=None)
    rows = {}
    cursor = end
    for _ in range(12):
        page = fetch(path, instId=SYMBOL, after=cursor, limit=100, **params)
        oldest = min(stamp_of(row) for row in page)
        if oldest >= cursor:
            raise ValueError(f'OKX pagination did not advance: {path}')
        for row in page:
            stamp = stamp_of(row)
            if first <= stamp < end and accept(row):
                if stamp in rows and rows[stamp] != row:
                    raise ValueError(f'Conflicting observations at {stamp}: {path}')
                rows[stamp] = row
        if anchor is not None and oldest <= anchor:
            overlap = {stamp: row for stamp, row in prefix.items() if stamp >= oldest}
            if overlap == {stamp: row for stamp, row in rows.items() if stamp <= anchor}:
                rows.update(prefix)
                break
            anchor = None
        if oldest <= first:
            break
        cursor = oldest
    return [rows[key] for key in sorted(rows)]


def capture(fetch, end=None, *, previous=None, now=None):
    if now is None:
        now = int(fetch('public/time')[0]['ts'])
    latest = now // STEP * STEP
    end = latest if end is None else end
    if end > latest or end % STEP:
        raise ValueError('The snapshot end must be a closed 4H boundary')
    start = end - 3 * WINDOW * STEP
    (instrument,) = fetch('public/instruments', instType='SWAP', instId=SYMBOL)
    cached = previous or {}
    candles = collect_history(fetch, 'market/history-candles', start - WARM_RESERVE * STEP, end,
                              lambda row: int(row[0]), lambda row: row[8] == '1',
                              cached=cached.get('candles', ()), bar=BAR)
    marks = collect_history(fetch, 'market/history-mark-price-candles', start, end,
                            lambda row: int(row[0]), lambda row: row[5] == '1',
                            cached=cached.get('markCandles', ()), bar=BAR)
    funding = collect_history(fetch, 'public/funding-rate-history', start, end,
                              lambda row: int(row['fundingTime']), lambda row: row['instId'] == SYMBOL,
                              cached=cached.get('funding', ()))
    snapshot = {'start': start, 'end': end, 'asOf': now, 'instrument': instrument,
                'candles': candles, 'markCandles': marks, 'funding': funding}
    validate_snapshot(snapshot)
    return snapshot


def end_argument(value):
    stamp = datetime.fromisoformat(value)
    if stamp.utcoffset() is None or stamp.microsecond:
        raise argparse.ArgumentTypeError('Use an ISO-8601 timestamp with a time zone')
    return int(stamp.timestamp()) * 1000


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    parser.add_argument('--end', type=end_argument)
    parser.add_argument('--proxy', help='Optional HTTPS proxy URL')
    args = parser.parse_args()
    snapshot = capture(public_fetch(args.proxy), args.end)
    with args.output.open('x', encoding='utf-8') as output:
        json.dump(snapshot, output, ensure_ascii=False, allow_nan=False)
        output.write('\n')


if __name__ == '__main__':
    main()
