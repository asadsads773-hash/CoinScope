"""Frozen, flat-start paper accounts for the four BTC research variants."""
from candidate_baseline import BASE_COST_BPS, STEP, STRESS_COST_BPS, TARGET_NOTIONAL, time_string, validate_snapshot
from fusion_plan import CASES, MAX_DECISION_DELAY_MS, PLAN, REVIEW_DAYS, REVIEW_TRADES
from trade_ledger import TradeLedger, ZERO, decimal


def validate_history(history):
    if history['plan'] != PLAN:
        raise ValueError('Plan changed. Use a separate forward directory.')
    spec = history['spec']
    unit = decimal(history['contracts'])
    if unit < decimal(spec['minSz']) or unit % decimal(spec['lotSz']):
        raise ValueError('Invalid forward contract quantity')
    start = history['start']
    if start % STEP or start + len(history['bars']) * STEP != history['end']:
        raise ValueError('Forward history length does not match the recorded period')
    for index, item in enumerate(history['bars']):
        stamp = start + index * STEP
        if item['start'] != stamp or type(item['missed']) is not bool:
            raise ValueError('Forward history contains a gap or duplicate')
        if not 0 < decimal(item['low']) <= decimal(item['close']) <= decimal(item['high']) or decimal(item['volume']) < 0:
            raise ValueError('Invalid frozen price or volume')
        if ('rate' in item) != ('mark' in item):
            raise ValueError('Incomplete frozen settlement')
        if 'rate' in item and (abs(decimal(item['rate'])) >= 1 or decimal(item['mark']) <= 0):
            raise ValueError('Invalid frozen settlement')
        decision = item.get('decision')
        if decision is not None:
            if (item['missed'] or decision['barOpen'] != stamp or decision['direction'] not in (-1, 1)
                    or decimal(decision['reference']) != decimal(item['close'])
                    or any(type(decision['allow'][key]) is not bool for key in CASES)):
                raise ValueError('Inconsistent frozen decision')


def advance(previous, data, report, *, observed_at=None):
    rates, marks = validate_snapshot(data)
    spec = {k: data['instrument'][k] for k in ('ctVal', 'lotSz', 'minSz', 'tickSz')}
    end = data['end']
    if previous is None:
        lot = decimal(spec['lotSz'])
        unit = (TARGET_NOTIONAL / (decimal(data['candles'][-1][4]) * decimal(spec['ctVal'])) // lot) * lot
        if unit < decimal(spec['minSz']):
            raise ValueError('Forward size below contract minimum')
        previous = {'plan': PLAN, 'spec': spec, 'contracts': str(unit), 'start': end, 'end': end, 'bars': []}
    validate_history(previous)
    if any(decimal(previous['spec'][key]) != decimal(value) for key, value in spec.items()):
        raise ValueError('Contract changed. Use a separate forward directory.')
    if not data['start'] <= previous['end'] <= end:
        raise ValueError('Backward or incomplete forward history')
    history = {**previous, 'bars': list(previous['bars']), 'end': end}
    latest = next((e for e in report['signals'] if e['barOpen'] == end - STEP), None)
    decision_time = max(data['asOf'], observed_at or 0)
    for row in data['candles']:
        stamp = int(row[0])
        if stamp < previous['end']:
            continue
        item = dict(start=stamp, high=row[2], low=row[3], close=row[4], volume=row[5])
        if stamp in rates:
            item.update(rate=str(rates[stamp]), mark=str(marks[stamp]))
        # A restart can settle an outstanding order, but cannot retroactively
        # submit one after seeing most or all of the next candle.
        item['missed'] = stamp != end - STEP or decision_time - end > MAX_DECISION_DELAY_MS
        if not item['missed'] and latest:
            item['decision'] = {**latest, 'reference': row[4], 'observedAt': decision_time}
        history['bars'].append(item)
    return history


def forward_ledger(history, case):
    """Use one fill path for both cost settings and include a hypothetical exit at each close."""
    spec = history['spec']
    ledger = TradeLedger(spec['ctVal'])
    tick, lot = decimal(spec['tickSz']), decimal(spec['lotSz'])
    unit = decimal(history['contracts'])
    pending = None
    turnover = net = stress = peak = drawdown = exit_fee = ZERO
    mark = None
    for item in history['bars']:
        stamp = item['start']
        if 'rate' in item and ledger.position:
            cashflow = -ledger.position * ledger.contract_value * decimal(item['rate']) * decimal(item['mark'])
            ledger.settle_funding(str(stamp), stamp, cashflow)
        if pending and decimal(item['volume']) > 0:
            side = pending['direction']
            reference = decimal(pending['reference'])
            price = reference - side * tick
            through = decimal(item['low']) <= price - tick if side > 0 else decimal(item['high']) >= price + tick
            if through and ledger.position * side <= 0:
                quantity = abs(ledger.position) + (unit if pending['allow'][case] else 0)
                if quantity >= decimal(spec['minSz']) and quantity % lot == 0:
                    notional = price * ledger.contract_value * quantity
                    turnover += notional
                    ledger.fill(str(stamp), stamp, 'buy' if side > 0 else 'sell', quantity, price,
                                -notional * BASE_COST_BPS / 10000, reference, 'next_bar_maker')
        pending = item.get('decision')
        mark = decimal(item['close'])
        exit_notional = abs(ledger.position) * mark * ledger.contract_value
        exit_fee = exit_notional * BASE_COST_BPS / 10000
        gross = ledger.realized + ledger.unrealized(mark) + ledger.funding
        net = gross + ledger.fees - exit_fee
        stress = gross - (turnover + exit_notional) * STRESS_COST_BPS / 10000
        peak = max(peak, net)
        drawdown = max(drawdown, peak - net)
    observed = sum(not item['missed'] for item in history['bars'])
    ready = observed * STEP >= REVIEW_DAYS * 86_400_000 and ledger.closed_trades >= REVIEW_TRADES
    return {**ledger.report(mark, funding_complete=True),
            'netMarkedPnlUsdt': net, 'stressMarkedPnlUsdt': stress,
            'maxMarkedDrawdownUsdt': drawdown, 'estimatedExitFeeUsdt': exit_fee,
            'turnoverUsdt': turnover, 'reviewReady': ready,
            'status': 'READY_FOR_REVIEW' if ready else 'ACCUMULATING_EVIDENCE'}


def forward_report(history):
    return {'from': time_string(history['start']), 'bars': len(history['bars']),
            'missed': sum(row['missed'] for row in history['bars']),
            'reviewDays': REVIEW_DAYS, 'reviewClosedTrades': REVIEW_TRADES,
            'accounts': {key: forward_ledger(history, key) for key in CASES}}
