"""Prospective only. Separate 4H plan ledger, no broker or network."""
import json
import math
from research_factors10 import STEP

VERSION = 'zones4h-v1'


def decision(signal, now):
    end = signal['end']
    row = dict(version=VERSION, end=end, source=signal['source'], observed=now,
               side=0, state='WAIT')
    if signal['late'] or not end <= now <= end + 900000:
        return dict(row, state='MISSED')
    side = signal['zoneSide']
    if side not in (-1, 1):
        return row
    s, r = (signal['zones'].get(k) for k in ('support', 'resistance'))
    width = signal['atr'] * .175
    if not all(isinstance(x, (float,int)) and math.isfinite(x) and x > 0
               for x in (s, r, width, signal['close'])):
        return row
    if s <= width or not s + width < signal['close'] < r - width:
        return row
    return dict(row, state='QUEUED', side=side, entry=end+STEP,
                stop=s-width if side == 1 else r+width,
                target=r-width if side == 1 else s+width)


def settle(plan, bars, rates):
    entry, side = plan['entry'], plan['side']
    stop, target = plan['stop'], plan['target']
    price = bars[entry][0]
    if not side*(price-stop) > 0 or not side*(target-price) > 0:
        return dict(state='SKIPPED', source=plan['source'], entry=entry)
    reason = 'TIME'
    exit_at = entry + 3*STEP
    for t in range(entry, exit_at, STEP):
        op, high, low = bars[t]
        if side*(op-stop) <= 0 or (low <= stop if side == 1 else high >= stop):
            # Adverse gap executes at the open. Stop has priority if both levels trade.
            close = op if side*(op-stop) <= 0 else stop
            reason, exit_at = 'STOP', t
            break
        if low <= target <= high or side*(op-target) >= 0:
            close, reason, exit_at = target, 'TARGET', t
            break
    else:
        close = bars[exit_at][0]
    funding = 0.
    for t in range(entry+STEP, exit_at+1, STEP):
        if t % (2*STEP) == 0 and t not in rates:
            raise KeyError('missing funding')
        if t in rates:
            funding -= side*.5*bars[t][0]*rates[t]/price
    gross = side*.5*(close/price-1)
    cost = .5*.0014*(1+close/price)
    return dict(state=reason, source=plan['source'], entry=entry, exitBar=exit_at,
                open=price, close=close, gross=gross, cost=cost, funding=funding,
                net=gross+funding-cost)


def track(root, sym, signal, data, now, write):
    base = root/VERSION/sym
    end = now//STEP*STEP
    path = base/'signals'/f'{end}.json'
    if signal and signal['end'] == end and not path.exists():
        write(path, decision(signal, now), True)
    bars = {}
    for b in data['bars']:
        if b[8] != '1' or int(b[0])+STEP > min(now, data['cutoff']):
            continue
        o,h,l,c = map(float,b[1:5])
        if all(math.isfinite(x) for x in (o,h,l,c)) and 0 < l <= min(o,c) <= max(o,c) <= h:
            bars[int(b[0])] = (o,h,l)
    rates = {int(r['fundingTime']):float(r['realizedRate']) for r in data['funding']}
    if any(t % STEP or not math.isfinite(v) for t,v in rates.items()):
        raise ValueError('unmatched settlement')
    nav, until = 1., 0
    count = gaps = pending = skipped = 0
    current = last = previous = None
    for f in sorted((base/'signals').glob('*.json')):
        row = json.loads(f.read_bytes())
        if previous:
            gaps += (row['end']-previous)//STEP-1
        previous = row['end']
        if row['end'] == end:
            current = row
        if row['state'] == 'MISSED':
            gaps += 1
        if not row['side']:
            continue
        if row['entry'] < until:
            skipped += 1
            row['state'] = 'OVERLAP'
            continue
        # Reserve the full window even on early exit, independent of settlement delays.
        until = row['entry']+3*STEP
        receipt = base/'settled'/f.name
        if not receipt.exists():
            if until+STEP > min(now,data['cutoff']):
                pending += 1
                continue
            try:
                result = settle(row,bars,rates)
            except KeyError:
                gaps += 1
                continue
            write(receipt,result,True)
        last = json.loads(receipt.read_bytes())
        if last['source'] != row['source']:
            raise ValueError('plan source changed')
        if last['state'] == 'SKIPPED':
            skipped += 1
            continue
        nav *= 1+last['net']
        count += 1
        if nav <= 0:
            raise ValueError('risk halt')
    return dict(version=VERSION, current=current, last=last, trades=count, gaps=gaps,
                pending=pending, skipped=skipped, net=nav-1 if count else None)
