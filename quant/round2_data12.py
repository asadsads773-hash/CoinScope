"""Local P0 panel for Q12/Q14. Only --refresh reads public OKX history."""
import argparse
import hashlib
import json
import math
import statistics
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tempfile import NamedTemporaryFile

from round1_data12 import (DEFAULT, INTERVAL, STEP, SYMBOLS, _bytes, _check,
                           _positive, _public, _validate, load_dataset)

PATH = DEFAULT / 'round2' / 'frames.json'
DAY = STEP * 6
QUARTER = STEP // 16
STEPS = {'15m': QUARTER, '1H': 4 * QUARTER, '4H': STEP, '1D': DAY, '1W': 7 * DAY}


def sha(value):
    return hashlib.sha256(_bytes(value)).hexdigest()


def _capture(cache, data, sym, fetch):
    name = sym + '-USDT-SWAP'
    floor = data['start']
    cursor = data['end']
    pages = []
    while cursor > floor:
        _check(len(pages) < 256, '15m page budget exhausted')
        params = dict(instId=name, before=floor - 1, after=cursor, limit=100, bar='15m')
        path = cache / f'{sym}-{floor}-{cursor}.json'
        fresh = not path.exists()
        if fresh:
            rows = fetch('market/history-candles', **params)
            page = dict(params=params, rows=rows, received=time.time_ns() // 1_000_000)
            page['sha256'] = sha(page)
        else:
            page = json.loads(path.read_bytes())
            digest = page.pop('sha256')
            _check(page['params'] == params and digest == sha(page), 'page checksum')
            page['sha256'] = digest
            rows = page['rows']
        _check(0 < len(rows) <= 100, f'{name} missing 15m page')
        for row in rows:
            cursor -= QUARTER
            _check(len(row) == 9 and int(row[0]) == cursor >= floor and row[-1] == '1',
                   f'{name} duplicate, missing or unconfirmed 15m @ {cursor}')
        if fresh:
            _check_quarters([[int(b[0]), *map(float, b[1:8]), b[8]] for b in reversed(rows)],
                            cursor, params['after'], sym)
            with path.open('xb') as out:
                out.write(_bytes(page))
        pages.append(page)
        if fresh and len(pages) % 20 == 0:
            print(name, len(pages), 'pages', flush=True)
    bars = [[int(row[0]), *map(float, row[1:8]), row[8]]
            for page in reversed(pages) for row in reversed(page['rows'])]
    return bars, sha(pages), max(p['received'] for p in pages)


def capture(cache, data, fetch=_public):
    cache.mkdir(parents=True, exist_ok=True)
    with ThreadPoolExecutor(max_workers=2) as pool:
        jobs = {sym: pool.submit(_capture, cache, data, sym, fetch) for sym in SYMBOLS}
        return {sym: job.result() for sym, job in jobs.items()}


def _check_quarters(rows, start, end, sym):
    _check(len(rows) * QUARTER == end - start, f'{sym} 15m count')
    for i, row in enumerate(rows):
        _check(len(row) == 9 and type(row[0]) is int and row[0] == start + i * QUARTER
               and row[-1] == '1', f'{sym} 15m gap, duplicate or unconfirmed')
        _, o, h, l, c, *rest = row
        _check(all(_positive(v) for v in (o, h, l, c)) and l <= min(o, c) <= max(o, c) <= h,
               f'{sym} 15m OHLC')
        _check(all(type(v) in (float, int) and math.isfinite(v) and v >= 0 for v in rest[:3]),
               f'{sym} 15m volume')


def aggregate(rows, period):
    """Full bars only. Match marketFrame.js, midnight Beijing, Monday for weeks."""
    step = STEPS[period]
    offset = {'1D': -INTERVAL, '1W': 4 * DAY - INTERVAL}.get(period, 0)
    first = ((offset - rows[0][0]) % step) // QUARTER
    size = step // QUARTER
    result = []
    for i in range(first, len(rows) - size + 1, size):
        group = rows[i:i + size]
        result.append([group[0][0], group[0][1], max(b[2] for b in group),
                       min(b[3] for b in group), group[-1][4],
                       *(math.fsum(b[j] for b in group) for j in (5, 6, 7)), '1'])
    return result


def _audit(sym, asset, meta, rows):
    _check(meta['instId'] == sym + '-USDT-SWAP' and meta['state'] == 'live' and
           meta['instType'] == 'SWAP' and meta['settleCcy'] == 'USDT' and
           meta['ctType'] == 'linear' and meta['ctValCcy'] == sym and float(meta['ctMult']) == 1
           and int(meta['listTime']) <= rows[0][0] and _positive(float(meta['tickSz'])),
           f'{sym} contract metadata')
    for key, name in [('unit', 'ctVal'), ('lot', 'lotSz'), ('minimum', 'minSz')]:
        _check(asset[key] == float(meta[name]), f'{sym} contract sizing')
    combined = aggregate(rows, '4H')
    _check(len(combined) == len(asset['bars']), f'{sym} 4H length')
    for a, b in zip(combined, asset['bars']):
        _check(a[:5] == b[:5] and all(math.isclose(x, y, rel_tol=1e-9, abs_tol=1e-8)
               for x, y in zip(a[5:8], b[5:8])), f'{sym} 15m and 4H disagree at {a[0]}')
    q = asset['quote']
    weekend = [r[7] for r in rows if (r[0] // DAY + 3) % 7 >= 5]
    return dict(instrument=meta['instId'], listed=int(meta['listTime']), state=meta['state'],
                unit=asset['unit'], lot=asset['lot'], minimum=asset['minimum'],
                tick=float(meta['tickSz']), minNotional=asset['unit'] * asset['minimum'] *
                q['ask'] if q else None, quoteAt=q['ts'] if q else None,
                spreadBps=2e4 * (q['ask']-q['bid']) / (q['ask']+q['bid']) if q else None,
                zeroVolume15m=sum(r[7] == 0 for r in rows),
                medianQuote15m=statistics.median(r[7] for r in rows),
                weekendMedian15m=statistics.median(weekend) if weekend else None,
                activeHoursUTC=sorted({r[0] // 3600000 % 24 for r in rows if r[7] > 0}),
                funding=len(asset['funding']), crossChecked4H=len(combined),
                permission='未核实账户权限', eligible=False)


def _verify(data):
    value = dict(data)
    digest = value.pop('sha256')
    _check(sha(value) == digest, 'snapshot checksum')


def load_frames(path=PATH):
    """Offline. Re-check 15m against the independently downloaded 4H series."""
    snapshot = json.loads(Path(path).read_bytes())
    _verify(snapshot)
    base = snapshot['base']
    _verify(base)
    _validate(base)
    quarters = snapshot['quarters']
    _check(set(quarters) == set(snapshot['contracts']) == set(SYMBOLS), 'P0 instrument set')
    audit = dict(sha256=snapshot['sha256'], baseSha256=base['sha256'], assets={}, periods={},
                 limitations=base['limitations'] + [
                     '15 分钟线单独取自公开历史接口，逐根汇总对照 4 小时线。仅聚合完整时段，日线按北京时间零点，周线按周一零点。',
                     '按 UTC 小时及周末统计样本中有成交的时段，不能证明连续可成交或对应现货开市。未查询任何账户权限。'])
    bars_by_symbol = {}
    for sym, (rows, _, received) in quarters.items():
        _check(base['end'] <= received <= time.time_ns() // 1_000_000, '15m receipt time')
        _check_quarters(rows, base['start'], base['end'], sym)
        audit['assets'][sym] = _audit(sym, base['assets'][sym], snapshot['contracts'][sym], rows)
        bars_by_symbol[sym] = rows
    frames = {}
    for period, duration in STEPS.items():
        if period == '4H':
            frame = base
        else:
            assets = {s: dict(a, bars=bars_by_symbol[s] if period == '15m' else
                             aggregate(bars_by_symbol[s], period)) for s, a in base['assets'].items()}
            bars = assets['BTC']['bars']
            if not bars:
                continue
            # Keep paid funding for lag features, excluding prints after the final bar.
            cutoff = bars[-1][0] + duration
            for a in assets.values():
                a['funding'] = [r for r in a['funding'] if r[0] <= cutoff]
            frame = dict(source=f'OKX public v5 · USDT SWAP · 15m → {period}',
                         asOf=max(base['asOf'], *(p[2] for p in quarters.values())),
                         start=bars[0][0], end=cutoff, assets=assets,
                         rawSha256=snapshot['sha256'], limitations=audit['limitations'])
            frame['sha256'] = sha(frame)
        frames[period] = frame
        audit['periods'][period] = dict(start=frame['start'], end=frame['end'],
                                        count=len(frame['assets']['BTC']['bars']),
                                        sha256=frame['sha256'])
    return frames, audit


def build(path=PATH, source=DEFAULT/'market.json', refresh=False):
    """Atomic publication only after cross-timeframe verification."""
    source, path = Path(source), Path(path)
    _check(path.resolve() != source.resolve(), 'refuse overwriting market file')
    data = load_dataset(source)
    raw = json.loads((source.parent/'raw'/f"{data['asOf']}.json").read_bytes())
    _check(sha(raw) == data['rawSha256'], 'raw instrument snapshot checksum')
    contracts = {s: raw['assets'][s]['meta'] for s in SYMBOLS}

    def offline(*args, **kwargs):
        raise FileNotFoundError('missing 15m cache, use --refresh')

    quarters = capture(path.parent/'raw', data, _public if refresh else offline)
    snapshot = dict(base=data, contracts=contracts, quarters=quarters)
    snapshot['sha256'] = sha(snapshot)
    with NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(_bytes(snapshot))
    try:
        result = load_frames(tmp.name)
        Path(tmp.name).replace(path)
        return result
    finally:
        Path(tmp.name).unlink(missing_ok=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    mode = p.add_mutually_exclusive_group()
    mode.add_argument('--refresh', action='store_true', help='download missing public OKX pages')
    mode.add_argument('--from-cache', action='store_true', help='rebuild local snapshot offline')
    args = p.parse_args()
    _, audit = build(refresh=args.refresh) if args.refresh or args.from_cache else load_frames()
    print(PATH, audit['sha256'])
    for k, v in audit['periods'].items():
        print(k, v['count'], v['start'], v['end'])
