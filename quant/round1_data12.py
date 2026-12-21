"""Offline by default. Only --refresh downloads public OKX snapshots, never account data."""
import argparse
import datetime as dt
import hashlib
import json
import math
import time
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.parse import urlencode
from urllib.request import Request, urlopen

from research_markets10 import START, STEP

SYMBOLS = ('BTC', 'XAU', 'QQQ', 'SPY')
DEFAULT = Path(__file__).resolve().parents[1] / 'output' / 'v12-local'
PUBLIC = 'https://www.okx.com/api/v5/'
PATHS = ('market/history-candles', 'public/funding-rate-history', 'market/books',
         'public/instruments', 'public/time')
INTERVAL = 2 * STEP  # Explicit 00:00 / 08:00 / 16:00 UTC coverage test for this sample.


def _check(test, message):
    if not test:
        raise ValueError(message)


def _bytes(obj):
    return (json.dumps(obj, sort_keys=True, ensure_ascii=False, allow_nan=False,
                       separators=(',', ':')) + '\n').encode()


def _public(path, **params):
    _check(path in PATHS, 'unexpected endpoint')
    url = PUBLIC + path + ('?' + urlencode(params) if params else '')
    for attempt in range(3):
        time.sleep(.32 if not attempt else attempt)
        try:
            with urlopen(Request(url, headers={'User-Agent': 'CoinScope/12'}), timeout=10) as r:
                _check(r.url == url, 'OKX redirect')
                payload = json.loads(r.read())
            _check(payload['code'] == '0' and isinstance(payload['data'], list), 'OKX response')
            return payload['data']
        except (ValueError, OSError, KeyError):
            if attempt == 2:
                raise


def _pages(fetch, name, end, rates):
    path = 'public/funding-rate-history' if rates else 'market/history-candles'
    cursor = end + int(rates)  # include a funding settlement on the final close
    args = {} if rates else {'bar': '4H'}
    rows = []
    for _ in range(32):
        page = fetch(path, instId=name, before=START - 1, after=cursor, limit=100, **args)
        for row in page:
            t = int(row['fundingTime'] if rates else row[0])
            _check(START <= t < cursor, f'{name} non-decreasing or out-of-range timestamp {t}')
            if rates:
                _check(row['instId'] == name and row['instType'] == 'SWAP', 'funding instrument')
            rows.append(row)
            cursor = t
        if not page or cursor == START or len(page) < 100:
            break
    else:
        raise ValueError('pagination budget exhausted')
    return rows[::-1]


def capture(fetch=_public):
    start_time = int(fetch('public/time')[0]['ts'])
    end = start_time // STEP * STEP
    _check(START < end <= time.time_ns() // 1_000_000, 'invalid cutoff')
    assets = {}
    for symbol in SYMBOLS:
        name = symbol + '-USDT-SWAP'
        meta, = fetch('public/instruments', instType='SWAP', instId=name)
        bars = _pages(fetch, name, end, False)
        rates = _pages(fetch, name, end, True)
        assets[symbol] = dict(meta=meta, bars=bars, funding=rates)
        print(symbol, len(bars), 'candles,', len(rates), 'settlements', flush=True)
    for symbol in SYMBOLS:
        book, = fetch('market/books', instId=symbol + '-USDT-SWAP', sz=1)
        assets[symbol]['book'] = book
    return dict(started=start_time, end=end, asOf=int(fetch('public/time')[0]['ts']), assets=assets)


def _positive(x):
    return type(x) in (int, float) and math.isfinite(x) and x > 0


def _validate(data):
    _check(set(data['assets']) == set(SYMBOLS), 'expected BTC/XAU/QQQ/SPY only')
    end, at = data['end'], data['asOf']
    start = data['start']
    _check(all(type(t) is int for t in (start, end, at)) and
           START <= start < end <= at <= time.time_ns() // 1_000_000 and
           start % INTERVAL == 0 and end % STEP == 0, 'research window')
    for sym, asset in data['assets'].items():
        _check(all(_positive(asset[k]) for k in ('minimum', 'lot', 'unit')), 'contract sizing')
        _check(len(asset['bars']) == (end - start) // STEP, f'{sym} bar count')
        for i, bar in enumerate(asset['bars']):
            _check(len(bar) == 9 and type(bar[0]) is int and bar[0] == start + i * STEP and
                   bar[8] == '1', f'{sym} missing, duplicate or unconfirmed candle')
            _, o, h, l, c, contracts, base, quote, _ = bar
            _check(all(_positive(x) for x in (o, h, l, c)) and
                   l <= min(o, c) <= max(o, c) <= h, f'{sym} OHLC')
            _check(all(type(x) in (int, float) and math.isfinite(x) and x >= 0
                       for x in (contracts, base, quote)), f'{sym} volume')
        expected = range(start, end + 1, INTERVAL)
        _check(asset['fundingComplete'] is True and len(asset['funding']) == len(expected),
               f'{sym} funding coverage')
        for (t, rate), due in zip(asset['funding'], expected):
            _check(type(t) is int and t == due and type(rate) in (int, float) and
                   math.isfinite(rate), f'{sym} funding timestamp or rate')
        q = asset['quote']
        if q is not None:
            _check(type(q['ts']) is int and 0 <= at - q['ts'] <= 30000 and
                   all(_positive(q[k]) for k in ('bid', 'ask', 'bids', 'asks')) and
                   q['bid'] <= q['ask'], f'{sym} stale or invalid reference quote')
    return data


def normalize(raw):
    """Trim the early candle prefix once. Never fill a missing candle or settlement."""
    end = raw['end']
    _check(raw['started'] // STEP * STEP == end and raw['asOf'] >= raw['started'],
           'capture timing')
    _check(set(raw['assets']) == set(SYMBOLS), 'unexpected markets')
    assets = {}
    for sym in SYMBOLS:
        item = raw['assets'][sym]
        m = item['meta']
        name = sym + '-USDT-SWAP'
        _check(m['instId'] == name and m['state'] == 'live' and m['ctType'] == 'linear'
               and m['settleCcy'] == 'USDT' and m['ctValCcy'] == sym and
               float(m['ctMult']) == 1, f'{sym} contract')
        book = item['book']
        bid, bids = map(float, book['bids'][0][:2])
        ask, asks = map(float, book['asks'][0][:2])
        bars = [[int(b[0]), *map(float, b[1:8]), b[8]] for b in item['bars']]
        _check(bars and int(m['listTime']) <= bars[0][0] and
               bars[0][0] >= START and bars[-1][0] + STEP == end and
               all(b[0] == bars[0][0] + i * STEP and b[8] == '1' for i, b in enumerate(bars)),
               f'{sym} incomplete raw candles')
        rates = []
        for x in item['funding']:
            _check(x['instId'] == name and x['instType'] == 'SWAP', 'settlement instrument')
            t, rate = int(x['fundingTime']), float(x['realizedRate'])
            _check(START <= t <= end and t % INTERVAL == 0 and math.isfinite(rate) and
                   (not rates or t == rates[-1][0] + INTERVAL), f'{sym} funding cadence')
            rates.append([t, rate])
        _check(rates, f'{sym} no realized funding rates')
        assets[sym] = dict(unit=float(m['ctVal']), lot=float(m['lotSz']),
                           minimum=float(m['minSz']), bars=bars, funding=rates,
                           fundingComplete=True, quote=dict(ts=int(book['ts']), bid=bid, ask=ask,
                                                           bids=bids, asks=asks))
    first = max(max(a['bars'][0][0], a['funding'][0][0]) for a in assets.values())
    start = (first + INTERVAL - 1) // INTERVAL * INTERVAL
    for asset in assets.values():
        for key in ('bars', 'funding'):
            asset[key] = [x for x in asset[key] if x[0] >= start]
    data = dict(source='OKX public v5 · USDT SWAP · 4H', asOf=raw['asOf'], start=start, end=end,
                rawSha256=hashlib.sha256(_bytes(raw)).hexdigest(), assets=assets,
                limitations=[
                    '取四产品已收盘 K 线和实际资金费率的共同覆盖期，按 UTC 每 8 小时核验结算。早期仅有 K 线的区间已剔除。',
                    '合约规格取采集时快照，未重建历史交易规则变化。一档盘口仅供采集时参考，不能用作历史买卖报价。',
                    '资金费率为已结算值，按入场名义核算仍属估计。样本为开发数据，不能证明未来盈利。'])
    _validate(data)
    data['sha256'] = hashlib.sha256(_bytes(data)).hexdigest()
    return data


def load_dataset(path):
    """Read a local, normalized file and verify it without network or account access."""
    data = json.loads(Path(path).read_bytes())
    digest = data.pop('sha256')
    _validate(data)
    _check(hashlib.sha256(_bytes(data)).hexdigest() == digest, 'market file checksum')
    data['sha256'] = digest
    return data


def extend_history(previous, fresh):
    """Keep earlier validated settlements as the venue's rolling history moves."""
    if fresh['end'] < previous['end'] or fresh['start'] > previous['end']:
        raise ValueError('snapshot moves backwards or leaves a market gap')
    merged = dict(fresh, assets={})
    for symbol in SYMBOLS:
        old, new = previous['assets'][symbol], fresh['assets'][symbol]
        if any(old[k] != new[k] for k in ('unit', 'minimum', 'lot')):
            raise ValueError(f'{symbol} contract rules changed, review history')
        asset = dict(new)
        for key in ('bars', 'funding'):
            by_time = {row[0]:row for row in old[key]}
            for row in new[key]:
                if row[0] in by_time and by_time[row[0]] != row:
                    raise ValueError(f'{symbol} revised {key}, retain previous evidence')
            asset[key] = [row for row in old[key] if row[0] < fresh['start']] + new[key]
        merged['assets'][symbol] = asset
    if previous['start'] < fresh['start']:
        merged['start'] = previous['start']
        merged['priorSha256'] = previous['sha256']
    merged.pop('sha256')
    _validate(merged)
    merged['sha256'] = hashlib.sha256(_bytes(merged)).hexdigest()
    return merged


def write_dataset(raw, path, *, extend=False):
    path = Path(path)
    data = normalize(raw)
    if extend and path.exists():
        data = extend_history(load_dataset(path), data)
    path.parent.mkdir(exist_ok=True, parents=True)
    with NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(_bytes(data))
    try:
        verified = load_dataset(tmp.name)
        Path(tmp.name).replace(path)
        return verified
    finally:
        Path(tmp.name).unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=DEFAULT / 'market.json')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--refresh', action='store_true', help='capture public OKX data')
    mode.add_argument('--from-cache', type=Path, help='replay a fixed local raw capture')
    args = parser.parse_args()
    if args.refresh:
        raw = capture()
        file = args.output.parent / 'raw' / (str(raw['asOf']) + '.json')
        file.parent.mkdir(exist_ok=True, parents=True)
        with file.open('xb') as f:
            f.write(_bytes(raw))
        print('raw:', file)
        data = write_dataset(raw, args.output, extend=True)
    elif args.from_cache:
        _check(args.output.resolve() != args.from_cache.resolve(), 'cannot replace raw archive')
        data = write_dataset(json.loads(args.from_cache.read_bytes()), args.output)
    else:
        data = load_dataset(args.output)
    print(args.output, data['sha256'])
    for key in ('start', 'end', 'asOf'):
        print(key, dt.datetime.fromtimestamp(data[key] / 1000, dt.timezone.utc).isoformat())
    for sym, asset in data['assets'].items():
        print(sym, len(asset['bars']), 'closed candles,', len(asset['funding']), 'settlements')


if __name__ == '__main__':
    main()
