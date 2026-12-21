"""Offline development audit. Run from repository root with the fusion runtime."""
from collections import defaultdict
from hashlib import sha256
import json
from pathlib import Path
from subprocess import check_output
from unittest.mock import patch

import numpy as np

import candidate_baseline as cb
from maker_stress import HighFirstMaker, LowFirstMaker

SEED = 20261213
OUT = Path('output/audit1213')
FOUR = Path('output/fusion-verified/snapshot.json')
SHORT = Path('output/btc-direct-15m-20261130/market.json')


def crosscheck(data, short):
    step = cb.STEP // 16
    bars = short['candles']
    starts = [int(r[0]) for r in bars]
    if starts != list(range(starts[0], short['end'], step)) or starts[0] % step:
        raise ValueError('15m timeline')
    points = {}
    for r in bars:
        o, h, l, c, v = map(cb.decimal, r[1:6])
        if r[8] != '1' or not (0 < l <= o <= h and l <= c <= h and v >= 0):
            raise ValueError('15m candle')
        points[int(r[0])] = o, h, l, c, v
    mismatch = []
    count = 0
    for r in data['candles']:
        t = int(r[0])
        if t < starts[0] or t + cb.STEP > short['end']:
            continue
        group = [points[i] for i in range(t, t + cb.STEP, step)]
        combined = [group[0][0], max(p[1] for p in group), min(p[2] for p in group),
                    group[-1][3], sum(p[4] for p in group)]
        if combined != list(map(cb.decimal, r[1:6])):
            mismatch.append(t)
        count += 1
    if not count:
        raise ValueError('No overlap')
    return dict(shortBars=len(bars), overlap=count, mismatches=mismatch)


def diagnostics(trades, bars, multiplier, funding, marks, cost_bps):
    # Independently accumulate price changes, including within-bar fills.
    fills = defaultdict(list)
    for trade in trades:
        fills[cb.timestamp(trade['datetime'])].append(trade)
    position = prior = episode = exposure = 0.
    closed, pnl = [], []
    rate = cost_bps / 10000
    for bar in bars:
        t = cb.timestamp(bar.datetime.isoformat())
        carry = -position * float(funding[t] * marks[t]) if t in funding else 0.
        change = carry
        episode += carry
        for f in fills.pop(t, []):
            price = f['price']
            delta = f['volume'] * multiplier * (1 if f['direction'] == 'LONG' else -1)
            gain = position * (price - prior)
            change += gain - abs(delta) * price * rate
            episode += gain
            if position * delta < 0 and abs(delta) >= abs(position) - 1e-10:
                closed.append(episode - abs(position) * price * rate)
                episode = -abs(position + delta) * price * rate
            else:
                episode -= abs(delta) * price * rate
            position += delta
            if abs(position) < 1e-10:
                position = 0.
            prior = price
        gain = position * (bar.close_price - prior)
        episode += gain
        pnl.append(change + gain)
        prior = bar.close_price
        exposure += abs(position * prior)
    exit_fee = abs(position * prior) * rate
    pnl[-1] -= exit_fee
    if fills or abs(sum(closed) + episode - exit_fee - sum(pnl)) > 1e-6:
        raise ValueError('Episode reconciliation failed')
    equity = 10000 + np.r_[0., np.cumsum(pnl)]
    daily = equity[6::6] / equity[:-1:6] - 1
    dd = max(1 - equity / np.maximum.accumulate(equity))
    annual = (equity[-1] / equity[0]) ** (365 / len(daily)) - 1
    wins = [x for x in closed if x > 0]
    losses = [x for x in closed if x < 0]
    streak = worst = 0
    for x in closed:
        streak = streak + 1 if x < 0 else 0
        worst = max(worst, streak)
    def ratio(a, b):
        return a / b if b else None
    # Circular blocks preserve local dependence. Same draws for paired paths.
    days = np.array(pnl).reshape(-1, 6).sum(axis=1)
    starts = np.random.default_rng(SEED).integers(len(days), size=(10000, len(days)//7, 1))
    sums = days[(starts + np.arange(7)) % len(days)].sum(axis=(1, 2))
    return dict(net=sum(pnl), netReturn=sum(pnl)/10000, annualized=annual, maxDrawdown=dd,
                sharpe=ratio(daily.mean()*np.sqrt(365), daily.std(ddof=1)),
                sortino=ratio(daily.mean()*np.sqrt(365), np.minimum(daily, 0).dot(np.minimum(daily, 0))**.5/len(daily)**.5),
                calmar=ratio(annual, dd), dailyES5=np.sort(daily)[:int(np.ceil(len(days)*.05))].mean(),
                meanNotionalFraction=exposure/len(bars)/10000, closed=len(closed),
                expectancy=ratio(sum(closed), len(closed)), winRate=ratio(len(wins), len(closed)),
                payoff=-np.mean(wins)/np.mean(losses) if wins and losses else None,
                profitFactor=ratio(sum(wins), -sum(losses)), longestLossRun=worst,
                markedNet=episode-exit_fee, withoutBest=sum(pnl)-max([0., episode-exit_fee]+closed),
                bootstrap95=np.quantile(sums, [.025, .975]).tolist(), dailyPnl=days.tolist())


def continuous(data):
    rates, marks = cb.validate_snapshot(data)
    rows = [cb.candle(r) for r in data['candles']]
    original = cb.ledger
    def audit(*args):
        result = original(*args)
        extra = diagnostics(*args)
        if abs(extra['net'] - result['netUsdt']) > 1e-6 or extra['closed'] != result['closedTrades']:
            raise ValueError('Independent ledger disagrees')
        return {**result, **extra}
    with patch.object(cb, 'WINDOW', 504), patch.object(cb, 'ledger', audit):
        def run(key):
            return {engine.__name__: cb.evaluate(key, rows, cb.WARM_RESERVE, data['instrument'],
                                                 rates, marks, engine)
                    for engine in (HighFirstMaker, LowFirstMaker)}
        results = {key: run(key) for key in cb.STRATEGIES}
        key = 'zscore-reversion'
        for window in (16, 24):
            with patch.dict(cb.OVERRIDES, {key: {'zscore_window': window}}):
                results[f'{key}-{window}'] = run(key)
        return results


if __name__ == '__main__':
    data = json.loads(FOUR.read_bytes())
    cb.validate_snapshot(data)
    files = [FOUR, SHORT, *Path('quant').glob('*.py'), *Path('integrations/vnpy-cta/runtime').rglob('*.py')]
    result = dict(seed=SEED, head=check_output(['git', 'rev-parse', 'HEAD'], text=True).strip(),
                  hashes={str(p): sha256(p.read_bytes()).hexdigest() for p in sorted(files)},
                  quality=crosscheck(data, json.loads(SHORT.read_bytes())), continuous=continuous(data))
    OUT.mkdir(exist_ok=True, parents=True)
    (OUT/'continuous.json').write_text(json.dumps(result, allow_nan=False, indent=2))
