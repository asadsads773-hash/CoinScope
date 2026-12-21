"""CS-20261213-02-Z. Offline, Binance USD-M public archives, 2022-25 only."""
import csv
from decimal import Decimal
from datetime import datetime, timezone
from pathlib import Path
import io
import json
import zipfile
from concurrent.futures import ProcessPoolExecutor

import numpy as np
import candidate_baseline as cb
from maker_stress import HighFirstMaker
from runner import validate, _run_validated, warmup_count

SOURCE = Path('output/alpha02/dev')
OUT = Path('output/alpha02/zscore')
START = 1640995200000
END = 1767225600000
STEP = cb.STEP


def monthly(symbol, kind):
    for y in range(2022, 2026):
        for m in range(1, 13):
            with zipfile.ZipFile(SOURCE/symbol/kind/f'{y}-{m:02d}.zip') as z:
                name, = z.namelist()
                with z.open(name) as stream:
                    for r in csv.reader(io.TextIOWrapper(stream)):
                        if r[0].isdigit():
                            yield r


def settlement(t):
    event = round(t/(STEP*2))*STEP*2
    if not 0 <= t-event <= 1000:
        raise ValueError('unexpected settlement drift')
    return event


def load(symbol):
    rows, flow, chunk = {}, {}, []
    for i, r in enumerate(monthly(symbol, 'klines')):
        t = int(r[0])
        if t != START + i*900000 or int(r[6]) != t+899999:
            raise ValueError('invalid timeline')
        o, h, l, c, v = map(float, r[1:6])
        b = float(r[9])
        if not (0 < l <= o <= h and l <= c <= h and 0 <= b <= v):
            raise ValueError('invalid OHLCV')
        chunk.append((o, h, l, c, v, b))
        if len(chunk) == 16:
            t -= 15*900000
            volume = sum(p[4] for p in chunk)
            rows[t] = dict(datetime=cb.time_string(t), open=chunk[0][0], close=c,
                           high=max(p[1] for p in chunk), low=min(p[2] for p in chunk),
                           volume=volume, confirmed=True)
            flow[t] = 2*sum(p[5] for p in chunk)/volume - 1 if volume else 0
            chunk.clear()
    if chunk or list(rows) != list(range(START, END, STEP)):
        raise ValueError('missing trade bars')
    rates, marks = {}, {}
    for r in monthly(symbol, 'fundingRate'):
        t = settlement(int(r[0]))
        if t in rates or int(r[1]) != 8:
            raise ValueError('invalid funding schedule')
        rates[t] = cb.decimal(r[2])
    if list(rates) != list(range(START, END, 2*STEP)):
        raise ValueError('missing funding')
    for r in monthly(symbol, 'markPriceKlines'):
        t = int(r[0])
        if t in rates:
            if t in marks or cb.decimal(r[1]) <= 0:
                raise ValueError('invalid mark')
            marks[t] = cb.decimal(r[1])
    for path in (SOURCE.parent/'daily'/symbol/'markPriceKlines').glob('*.zip'):
        with zipfile.ZipFile(path) as z:
            for r in csv.reader(z.read(z.namelist()[0]).decode().splitlines()):
                if r[0].isdigit() and int(r[0]) in rates and int(r[0]) not in marks:
                    marks[int(r[0])] = cb.decimal(r[1])
    missing = sorted(rates.keys()-marks.keys())
    if missing or min(marks.values()) <= 0:
        raise ValueError('incomplete marks')
    return rows, flow, rates, marks, missing


def attributes(t, side, rows, flow, rates):
    # Order filled in t came from the preceding closed bar. Ignore settlement at t.
    prior = t-STEP
    delta = rows[prior]['close']/rows[t-120*STEP]['open']-1
    return dict(trend='up' if delta > .05 else 'down' if delta < -.05 else 'range',
                side='long' if side > 0 else 'short',
                flow='aligned' if side*flow[prior] > 0 else 'other',
                carry='receive' if int(side)*rates[prior//(2*STEP)*(2*STEP)] < 0 else 'other')


def account(trades, bars, unit, rows, flow, rates, marks):
    pnl, position, entry = 0., 0., None
    episodes, by_time, increments = [], {}, []
    fee = .0014
    for tr in trades:
        by_time.setdefault(cb.timestamp(tr['datetime']), []).append(tr)
    last = bars[0].open_price
    for bar in bars:
        t = cb.timestamp(bar.datetime.isoformat())
        before = pnl
        if t in rates:
            pnl -= position * float(rates[t]*marks[t])
        for tr in by_time.pop(t, []):
            price = tr['price']
            q = unit * tr['volume'] * (1 if tr['direction'] == 'LONG' else -1)
            if not position:
                entry = dict(t=t, start=pnl, **attributes(t, np.sign(q), rows, flow, rates))
            pnl += position * (price-last) - abs(q)*price*fee
            last = price
            if position*(q+position) < -1e-10:
                raise ValueError('unexpected reversal')
            position += q
            if abs(position) < 1e-10:
                position = 0.
                episodes.append(dict(**entry, net=pnl-entry['start'], exit=t))
        pnl += position*(bar.close_price-last)
        last = bar.close_price
        increments.append(pnl-before)
    increments[-1] -= abs(position)*last*fee
    pnl -= abs(position)*last*fee
    ref = cb.ledger(trades, bars, unit, rates, marks, 14)
    if by_time or len(episodes) != ref['closedTrades'] or abs(pnl-ref['netUsdt']) > .000001:
        raise ValueError('ledger mismatch')
    ref['marked'] = pnl-sum(x['net'] for x in episodes)
    ref['base'] = cb.ledger(trades, bars, unit, rates, marks, 7)
    ref['episodes'] = episodes
    ref['daily'] = np.array(increments).reshape(-1, 6).sum(axis=1).tolist()
    return ref


def run(symbol):
    rows, flow, rates, marks, missing = load(symbol)
    results = {}
    for year in range(2022, 2026):
        ts = [t for t in rows if datetime.fromtimestamp(t/1000, timezone.utc).year == year]
        first = max(ts[0], START+120*STEP)
        candles = [rows[t] for t in range(first-120*STEP, ts[-1]+STEP, STEP)]
        tick = .1 if symbol == 'BTCUSDT' else .01
        request = dict(templateId='zscore-reversion', instId=symbol, bar='4H', priceTick=tick,
                       candles=candles, bars=len(candles), capital=10000, size=1, rate=0, slippage=0)
        spec, bars, settings = validate(request, {symbol})
        warm = warmup_count(spec, '4H')
        if warm != 120:
            raise ValueError('unexpected warmup')
        lot = Decimal('.001')
        unit = Decimal(1000)//(Decimal(str(bars[warm].open_price))*lot)*lot
        settings['size'] = float(unit)
        raw = _run_validated(request, spec, bars, settings, warm,
                             lambda earlier: HighFirstMaker(earlier, unit, lot, lot))
        data = account(raw['trades'], bars[warm:], float(unit), rows, flow, rates, marks)
        proxies = [t for t in missing if first <= t <= ts[-1]]
        alternate = {**marks, **{t: Decimal(0) for t in proxies}}
        impact = data['netUsdt'] - cb.ledger(raw['trades'], bars[warm:], float(unit), rates, alternate, 14)['netUsdt']
        data.update(unit=float(unit), first=first, parameters=settings['parameters'],
                    markProxies=proxies, proxyFunding=impact)
        results[str(year)] = data
    return symbol, results


if __name__ == '__main__':
    OUT.mkdir(parents=True, exist_ok=True)
    with ProcessPoolExecutor(2) as pool:
        for symbol, report in pool.map(run, ['BTCUSDT', 'ETHUSDT']):
            (OUT/f'{symbol}.json').write_text(json.dumps(report, allow_nan=False, indent=2))

