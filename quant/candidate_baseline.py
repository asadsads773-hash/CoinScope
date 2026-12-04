"""Offline BTC 4H comparison of the fixed built-in strategies on public snapshots."""

import argparse
from collections import defaultdict
from datetime import datetime, timezone
from decimal import Decimal, ROUND_DOWN
import hashlib
import json
from pathlib import Path

from instruments import valid_swap
from maker_stress import HighFirstMaker, LowFirstMaker
from runner import SPECS, _run_validated, engine_info, validate, warmup_count


SYMBOL = 'BTC-USDT-SWAP'
BAR = '4H'
STEP = 14_400_000
WINDOW = 168
WARM_RESERVE = 300
BASE_COST_BPS = 7
STRESS_COST_BPS = BASE_COST_BPS * 2
TARGET_NOTIONAL = Decimal('100')
STRATEGIES = ('double-ma', 'ema-cross', 'boll-channel', 'atr-rsi', 'dual-thrust', 'turtle-signal',
              'adx-regime', 'tsmom', 'zscore-reversion', 'supertrend', 'squeeze')
OVERRIDES = {'double-ma': {'fast_window': 20, 'slow_window': 99}}


def time_string(stamp):
    return datetime.fromtimestamp(stamp / 1000, timezone.utc).isoformat()


def timestamp(value):
    return int(datetime.fromisoformat(value).timestamp() * 1000)


def candle(row):
    return {'datetime': time_string(int(row[0])), 'open': float(row[1]), 'high': float(row[2]),
            'low': float(row[3]), 'close': float(row[4]), 'volume': float(row[5]), 'confirmed': row[8] == '1'}


def validate_snapshot(data):
    spec = data['instrument']
    assert spec['instId'] == SYMBOL and spec['ctType'] == 'linear' and spec['settleCcy'] == 'USDT'
    assert spec['ctValCcy'] == 'BTC' and spec['state'] == 'live'
    start, end = data['start'], data['end']
    assert end - start == WINDOW * 3 * STEP and end <= data['asOf']
    assert [int(row[0]) for row in data['candles']] == list(range(start-WARM_RESERVE*STEP, end, STEP))
    assert all(row[8] == '1' for row in data['candles'])
    marks = {int(row[0]): Decimal(row[1]) for row in data['markCandles'] if row[5] == '1'}
    assert len(marks) == len(data['markCandles']) and sorted(marks) == list(range(start, end, STEP))
    assert all(mark.is_finite() and mark > 0 for mark in marks.values())
    funding = {int(row['fundingTime']): Decimal(row['realizedRate']) for row in data['funding']}
    assert len(funding) == len(data['funding']) and all(row['instId'] == SYMBOL for row in data['funding'])
    assert all(start <= key < end and key % STEP == 0 and key in marks for key in funding)
    assert all(rate.is_finite() and abs(rate) < 1 for rate in funding.values())
    # BTC in this snapshot settles every eight hours. Require coverage of each observed phase.
    first = min(funding)
    assert first - start < 2 * STEP
    assert list(sorted(funding)) == list(range(first, end, 2*STEP)), 'Funding history has a gap or a changed schedule'
    return funding, marks


def ledger(trades, bars, multiplier, funding, marks, cost_bps):
    fills = defaultdict(list)
    for trade in trades:
        fills[timestamp(trade['datetime'])].append(trade)
    cash = position = fees = carry = peak = drawdown = 0.0
    closes = 0
    rate = cost_bps / 10000
    for current in bars:
        stamp = timestamp(current.datetime.isoformat())
        if stamp in funding:
            carry -= position * float(marks[stamp] * funding[stamp])
        for trade in fills.pop(stamp, ()):
            amount = float(trade['volume']) * multiplier
            price = float(trade['price'])
            delta = amount if trade['direction'] == 'LONG' else -amount
            cash -= delta * price
            fees += amount * price * rate
            before, position = position, position + delta
            if abs(position) < 1e-10:
                position = 0.0
            if before and (position == 0 or before * position < 0):
                closes += 1
        equity = cash + position * current.close_price + carry - fees
        peak = max(peak, equity)
        drawdown = max(drawdown, peak-equity)
    assert not fills, 'Fill time lies outside the study window'
    exit_cost = abs(position) * bars[-1].close_price * rate
    net = equity - exit_cost
    return {'netUsdt': round(net, 6), 'fundingUsdt': round(carry, 6), 'costUsdt': round(fees + exit_cost, 6),
            'drawdownUsdt': round(max(drawdown, peak-net), 6), 'closedTrades': closes, 'fills': len(trades)}


def evaluate(template, rows, first, spec, funding, marks, engine_type, *, strategy_class=None):
    warm = warmup_count(SPECS[template], BAR)
    history = max(warm, SPECS[template]['minimumBars'][BAR]-WINDOW)
    request = {'templateId': template, 'instId': SYMBOL, 'bar': BAR, 'parameters': OVERRIDES.get(template, {}),
               'priceTick': float(spec['tickSz']), 'capital': 10_000, 'size': 1, 'rate': 0, 'slippage': 0,
               'candles': rows[first-history:first+WINDOW], 'bars': history+WINDOW}
    strategy, validated, settings = validate(request, valid_swap)
    if strategy_class is not None:
        strategy = {**strategy, 'class': strategy_class}
    bars = validated[-(warm+WINDOW):]
    lot, minimum, contract = Decimal(spec['lotSz']), Decimal(spec['minSz']), Decimal(spec['ctVal'])
    raw_units = TARGET_NOTIONAL / (contract * Decimal(str(bars[warm].open_price)))
    contracts = (raw_units / lot).to_integral_value(rounding=ROUND_DOWN) * lot
    assert minimum <= contracts <= 25, 'Reference size outside the shared safe contract bounds'
    settings['size'] = float(contracts * contract)
    settings['capital'] = 10_000
    result = _run_validated(request, strategy, bars, settings, warm,
                            lambda earlier: engine_type(earlier, contracts, lot, minimum))
    args = result['trades'], bars[warm:], settings['size'], funding, marks
    return {'contracts': float(contracts), 'base': ledger(*args, BASE_COST_BPS), 'stress': ledger(*args, STRESS_COST_BPS)}


def compare(data, input_sha, cases):
    rates, marks = validate_snapshot(data)
    rows = [candle(row) for row in data['candles']]
    outcomes = []
    for case_id, template, name, strategy_class in cases:
        windows = []
        for index in range(3):
            first = WARM_RESERVE + index * WINDOW
            starts = data['start'] + index * WINDOW * STEP
            paths = {label: evaluate(template, rows, first, data['instrument'], rates, marks, engine,
                                     strategy_class=strategy_class)
                     for label, engine in (('highFirst', HighFirstMaker), ('lowFirst', LowFirstMaker))}
            stress = [path['stress'] for path in paths.values()]
            windows.append({'from': time_string(starts), 'to': time_string(starts+WINDOW*STEP), 'paths': paths,
                            'stressNetUsdt': min(path['netUsdt'] for path in stress),
                            'closedTrades': min(path['closedTrades'] for path in stress),
                            'drawdownUsdt': max(path['drawdownUsdt'] for path in stress)})
        closes = sum(row['closedTrades'] for row in windows)
        positives = sum(row['stressNetUsdt'] > 0 for row in windows)
        eligible = positives == 3 and closes >= 20 and windows[-1]['closedTrades'] >= 5
        outcomes.append({'templateId': case_id, 'name': name, 'parameters': OVERRIDES.get(template, {}),
                         'windows': windows, 'positiveWindows': positives, 'closedTrades': closes,
                         'stressNetUsdt': round(sum(row['stressNetUsdt'] for row in windows), 6),
                         'drawdownUsdt': max(row['drawdownUsdt'] for row in windows), 'paperEligible': eligible})
    return {'instId': SYMBOL, 'bar': BAR, 'from': time_string(data['start']), 'to': time_string(data['end']),
            'asOf': time_string(data['asOf']), 'windowBars': WINDOW, 'targetNotionalUsdt': 100,
            'baseCostBps': BASE_COST_BPS, 'stressCostBps': STRESS_COST_BPS, 'fundingEvents': len(rates),
            'engine': engine_info(), 'inputSha256': input_sha, 'scenarios': outcomes}


def run(data, input_sha):
    cases = [(template, template, SPECS[template]['name'], None) for template in STRATEGIES]
    return compare(data, input_sha, cases)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('input', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    source = args.input.read_bytes()
    report = run(json.loads(source), hashlib.sha256(source).hexdigest())
    args.output.write_text(json.dumps(report, ensure_ascii=False, allow_nan=False, indent=2) + '\n', encoding='utf-8')
