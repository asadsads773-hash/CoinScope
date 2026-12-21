"""Offline strategy competition. One shared, unlevered counterfactual wallet per replay."""
from collections import Counter
from math import ceil, fsum, isclose
from statistics import mean, pstdev

from round1_replay12 import (COMMISSION, FRICTION, match_risk, pair_size, risk_attribution,
                             size, update_anchors)
from round1_stats12 import summarize
from round2_signals12 import STEPS, choose, corr, feedback, learn, snapshot, independent
from unified12 import DAY, FEE, INITIAL

CAPS = dict(gross=.70, long=.45, short=.45, net=.35)
Q = STEPS['15m']


def observations(data, quarters, frame, split, phase=0):
    """One signal every hold+1 native bars. 4H comparisons all require 28d carry history."""
    train, test = [], []
    step = STEPS[frame]
    bars = data['assets']['BTC']['bars']
    hold = 1 if frame=='1W' else 3
    window = 3 if frame=='1W' else 42
    for i in range(window, len(bars)-hold-2):
        t = bars[i][0]
        if (i%2!=1 if frame=='1W' else t//step%4!=phase):
            continue
        signal = t+step
        at, end = signal+step, signal+(hold+1)*step
        if signal < split <= end:
            continue
        if frame=='4H' and signal < data['start']+28*DAY:
            continue
        markets, trailing = snapshot(data,i,frame)
        for symbol, m in markets.items():
            a = data['assets'][symbol]
            k = (at-quarters['start'])//Q
            candles = quarters['assets'][symbol]['bars']
            path = candles[k:k+hold*step//Q+1]
            if not path or path[0][0]!=at or path[-1][0]!=end:
                raise ValueError('missing execution path')
            m.update(entry=path[0][1], exit=path[-1][1], bars=path[:-1], exitAvailable=path[-1][5]>0,
                     charges=[(ts,r) for ts,r in a['funding'] if at<ts<=end])
            # Limit participation on the latest fully known 15m bar at signal time.
            j = (signal-quarters['start'])//Q
            m['liquidity'] = min(m['liquidity'], candles[j-1][5], mean(b[5] for b in candles[j-6:j]))
        row = dict(signalAt=signal, at=at, end=end, markets=markets, trailing=trailing,
                   basketVol=pstdev(mean(r) for r in zip(*trailing.values())))
        (train if end<split else test).append(row)
    return train,test


def calibrated(train, test, multiplier):
    """One full extra embargo between marking a sample and using its label."""
    past, output = [], []
    for rows in (train,test):
        part = []
        for row in rows:
            if past and past[-1][0]>row['signalAt']:
                raise ValueError('unsettled prior label')
            weights, conflicts = learn([v for ts,v in past[-19:] if ts < row['signalAt']])
            part.append(dict(row, weights=weights, conflicts=conflicts,
                             accepted=independent(weights,conflicts)))
            past.append((row['end'],feedback(row['markets'],multiplier)))
        output.append(part)
    return output


def size_block(m, base, capacity, multiplier):
    """Diagnose a failed size at its binding constraint, without rounding the order up."""
    if capacity <= 0:
        return '敞口已满'
    if m['liquidity'] <= 0:
        return '无可用成交量'
    unit = m['entry'] * m['unit']
    limits = {'单品种额度': .25 * base, '剩余敞口': capacity,
              '计划风险': .005 * base / (m['distance'] + 2 * FEE * multiplier + .002),
              '成交量': .0005 * m['liquidity'] * unit}
    binding = min(limits, key=limits.get)
    if limits[binding] < ceil(m['minimum']/m['lot']) * m['lot'] * unit:
        return '未达最小下单量 · ' + binding
    return '步长取整'


def allocate(row, chosen, pair, base, multiplier, marginal):
    """Size at the delayed opening print. Neither future path nor exit affects sizing."""
    markets, rejected, orders = row['markets'], [], {}
    if pair:
        if not chosen:
            return orders, rejected
        if len(chosen)!=2 or sum(chosen.values())!=0 or set(chosen)=={'QQQ','SPY'}:
            raise ValueError('invalid relative legs')
        legs = pair_size([markets[s] for s in chosen],base,CAPS['gross']*base,multiplier)
        if not legs:
            cap = CAPS['gross']*base/2
            for _ in range(2):
                attempts = [size(markets[s], base, cap, multiplier) for s in chosen]
                if not all(attempts):
                    return {}, [size_block(markets[s], base, cap, multiplier)
                                for s,o in zip(chosen,attempts) if not o]
                cap = min(o[1] for o in attempts)
            return {}, ['双腿名义偏差超过 5%']
        return dict(zip(chosen,legs)), []
    exposure = {1:0.,-1:0.}
    for s, side in chosen.items():
        if s in ('QQQ','SPY') and set(orders).intersection(('QQQ','SPY')):
            rejected.append('美股共同风险')
            continue
        capacity = min(base*CAPS['gross']-sum(exposure.values()),
                       base*CAPS['long' if side==1 else 'short']-exposure[side],
                       base*CAPS['net']-exposure[side]+exposure[-side])
        if marginal and any(side*chosen[j]*corr(row['trailing'][j],row['trailing'][s])>.65 for j in orders):
            capacity = min(capacity,.125*base)
        order = size(markets[s],base,max(0.,capacity),multiplier)
        if order is None:
            rejected.append(size_block(markets[s],base,capacity,multiplier))
            continue
        orders[s] = order
        exposure[side] += order[1]
    return orders, rejected


def available(orders, markets, pair, reasons):
    """A zero-print bar can invalidate a paper fill but cannot release sizing budget retroactively."""
    blocked = {s for s in orders if markets[s]['bars'][0][5]<=0}
    if blocked:
        reasons.append('双腿开仓缺成交' if pair else '开仓时段无成交')
        if pair:
            return {}
    return {s:o for s,o in orders.items() if s not in blocked}


def settle(row,symbol,side,order,multiplier):
    m = row['markets'][symbol]
    contracts,gross,risk = order
    if not m['exitAvailable']:
        # Do not drop a losing leg or replace a missing exit with a fabricated fill.
        raise ValueError(f"unpriced exit {symbol} @ {row['end']}")
    path, funding = [-gross*FEE*multiplier], 0.
    charges = dict(m['charges'])
    for bar in m['bars']:
        for t, mark in ((bar[0], bar[3 if side>0 else 2]),(bar[0]+Q,bar[4])):
            if t!=bar[0]:
                funding -= gross*side*charges.get(t,0.)
            r = mark/m['entry']-1
            path.append(gross*(side*r-(2+r)*FEE*multiplier)+funding)
    price = gross*side*(m['exit']/m['entry']-1)
    turnover = gross*(1+m['exit']/m['entry'])*multiplier
    fees, slippage = turnover*COMMISSION, turnover*FRICTION
    net = price+funding-fees-slippage
    path.append(net)
    return dict(symbol=symbol,side=side,gross=gross,risk=risk,contracts=contracts,
                signalAt=row['signalAt'],entryAt=row['at'],at=row['end'],entry=m['entry'],exit=m['exit'],
                fees=fees,slippage=slippage,price=price,funding=funding,net=net,charges=m['charges'],
                pattern=m['pattern'],trend=m['trend'],crowd=m['crowd'],riskOff=m['extreme']), path


def replay(rows,key,start,end,multiplier=1,reference=0.):
    periods, fills, signals = [], [], []
    rejected, anchors = Counter(), {}
    equity = peak = INITIAL
    halted = False
    for row in rows:
        d,w = update_anchors(anchors,row['at'],equity)
        paused = halted or d-equity>=3 or w-equity>=6
        base = min(INITIAL,equity) * (.5 if 1-equity/peak>=.05 else 1.)
        chosen, pair = choose(row,key)
        marginal = key not in ('noMarginal','vote')
        orders, reasons = ({}, ['暂停新增风险'] if chosen else []) if paused else allocate(
            row,chosen,pair,base,multiplier,marginal)
        orders = available(orders,row['markets'],pair,reasons)
        rejected.update(reasons)
        signals.append(dict(at=row['signalAt'],choices=chosen,paired=pair,accepted=list(orders),reasons=reasons))
        opened, paths = [], []
        for symbol,order in orders.items():
            fill,path = settle(row,symbol,chosen[symbol],order,multiplier)
            opened.append(fill)
            paths.append(path)
        fills.extend(opened)
        sums = {k:fsum(f[k] for f in opened) for k in ('gross','risk','price','funding','fees','slippage')}
        gross = sums['gross']
        signed = fsum(f['gross']*f['side'] for f in opened)
        exposure = dict(long=(gross+signed)/2,short=(gross-signed)/2,gross=gross,net=abs(signed))
        if any(v>CAPS[k]*base+1e-8 for k,v in exposure.items()) or sums['risk']>.02*base+1e-8:
            raise ValueError('budget breach')
        path = [fsum(v) for v in zip(*paths)] or [0.]
        for i,mark in enumerate(path):
            peak = max(peak,equity+mark)
            if 1-(equity+mark)/peak >= .08:
                halted = True
            if i>0 and i%2==0:
                update_anchors(anchors,row['at']+Q*(i//2),equity+mark)
        market = mean(m['exit']/m['entry']-1 for m in row['markets'].values())
        carry = mean(fsum(v for _,v in m['charges']) for m in row['markets'].values())
        benchmark = gross*(market-carry-(2+market)*FEE*multiplier)
        # Hold the same gross longs and shorts on a fractional equal basket.
        # Both sides pay friction, even when their net direction cancels.
        direction = signed*(market-carry)-gross*(2+market)*FEE*multiplier
        matched = (match_risk(row,opened,min(INITIAL,equity),path[-1],benchmark)
                   if len(next(iter(row['trailing'].values())))==42 else None)
        periods.append(dict(at=row['at'],end=row['end'],marketReturn=market,matched=matched,
                            signed=signed,benchmark=benchmark,direction=direction,trades=len(opened),path=path,
                            heldMs=(row['end']-row['at']) if opened else 0,**sums))
        equity += path[-1]
    stats = summarize(periods,INITIAL,start,end,reference)
    stats.update(risk_attribution(periods))
    stats['sameSide'] = fsum(p['direction'] for p in periods)
    stats['directionExcess'] = stats['net']-stats['sameSide']
    if not isclose(equity-INITIAL,stats['net'],abs_tol=1e-7):
        raise ValueError('wallet reconciliation')
    stats.update(active=sum(p['trades']>0 for p in periods),windows=len(periods),
                 longNet=fsum(f['net'] for f in fills if f['side']==1),
                 shortNet=fsum(f['net'] for f in fills if f['side']==-1),
                 rejected=dict(rejected),halted=halted,
                 minimumBlocked=sum(n for reason,n in rejected.items() if reason.startswith('未达最小下单量')),
                 longTrades=sum(f['side']==1 for f in fills),shortTrades=sum(f['side']==-1 for f in fills),
                 withoutBest=stats['net']-max([0.]+[p['path'][-1] for p in periods]))
    for p in periods:
        p['net'] = p.pop('path')[-1]
    return dict(stats=stats,fills=fills,periods=periods,signals=signals,
                reference=mean(p['signed'] for p in periods))
