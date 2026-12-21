"""Q11–18. Causal, fixed hypotheses. No data acquisition or account access."""
from math import fsum
from statistics import mean, median, pstdev

from research_forward10 import analyze
from unified12 import ASSETS, DAY, FEE, HOUR, STEP

STEPS = {'15m': HOUR//4, '1H': HOUR, '4H': STEP, '1D': DAY, '1W': 7*DAY}
FEATURES = ('trend', 'breakout', 'action', 'carry')


def sign(v):
    return int(v > 0) - int(v < 0)


def corr(a, b):
    if len(a) != len(b) or not a:
        raise ValueError('unaligned returns')
    left, right = mean(a), mean(b)
    den = pstdev(a) * pstdev(b)
    if den < 1e-16:
        return 0.
    return max(-1., min(1., mean((x-left)*(y-right) for x,y in zip(a,b)) / den))


def channel(bars):
    return min(b[3] for b in bars), max(b[2] for b in bars)


def price_plan(bars, atr):
    """Use prior closed ranges only. Targets describe the setup, not guaranteed fills."""
    _, o,h,l,c = bars[-1][:5]
    lo, hi = channel(bars[-21:-1])
    old_lo, old_hi = channel(bars[-22:-2])
    prev = bars[-2][4]
    band = .175 * atr
    # A break rejected on both sides of the channel is ambiguous.
    if h >= hi and l <= lo:
        return 0, '双侧穿越', None, None, None
    if c > hi:
        return 1, '上破延续', hi, hi-atr, c+2*atr
    if c < lo:
        return -1, '下破延续', lo, lo+atr, c-2*atr
    if prev > old_hi and l <= old_hi+band and c > old_hi and c > o:
        return 1, '突破回踩', old_hi, old_hi-atr, c+2*atr
    if prev < old_lo and h >= old_lo-band and c < old_lo and c < o:
        return -1, '跌破反抽', old_lo, old_lo+atr, c-2*atr
    if l <= lo+band < c and c > o:
        return 1, '假跌破收回' if l < lo-band else '支撑收回', lo+band, min(l,lo-band), hi
    if c < hi-band <= h and c < o:
        return -1, '假突破回落' if h > hi+band else '阻力回落', hi-band, max(h,hi+band), lo
    return 0, '区间内等待', None, None, None


def carry_at(funding, at, days):
    """Settlement at decision instant is unknown. Never rank a partial window."""
    rates = [(t,r) for t,r in funding if at-days*DAY <= t < at]
    due = 8*HOUR
    first = (at-days*DAY+due-1)//due*due
    if [t for t,_ in rates] != list(range(first, at, due)):
        return None
    return fsum(r for _,r in rates)


def state(asset, i, frame, returns):
    step = STEPS[frame]
    history = asset['bars'][max(0,i-60):i+1]
    t, o, h, l, close, volume = history[-1][:6]
    at = t + step
    n = min(20, len(returns))
    past = history[-n-1:-1]
    lo, hi = channel(past)
    tr = [max(y[2],x[4])-min(y[3],x[4]) for x,y in zip(history,history[1:])]
    atr = mean(tr[-14:])
    trend = sign(close/past[0][4]-1) if abs(close-past[0][4]) > 1.5*atr else 0
    avg = median(b[5] for b in past)
    liquid = volume > 0 and volume >= avg*.2
    short_vol = pstdev(returns[-6:])
    long_vol = pstdev(returns)
    ratio = short_vol/max(1e-12,long_vol)
    extreme = not liquid or ratio > 2 or (long_vol > 0 and abs(returns[-1]) > 4*long_vol)
    rate = carry_at(asset['funding'], at, 7)
    crowd = sign(rate) if rate is not None and abs(rate) >= .0021 else 0
    if len(history) >= 22:
        side, pattern, trigger, invalid, target = price_plan(history, atr)
    else:
        side, pattern, trigger, invalid, target = 0, '预热不足', None, None, None
    momentum = close/past[0][4]-1
    # A volume-weighted price migration proxy, not historical order-book levels.
    def center(rows):
        return fsum(b[4]*b[5] for b in rows) / max(1e-12, fsum(b[5] for b in rows))
    shift = sign(center(past[-10:]) - center(past[:-10])) if len(past)==20 else 0
    action = side if .5 <= ratio <= 2 else 0
    legacy = None
    if frame == '4H' and len(history) == 61 and all(b[5]>0 for b in history):
        legacy = analyze(history, at)['zoneSide']
    signals = dict(trend=trend, breakout=int(close>hi)-int(close<lo), action=action,
                   actionShort=min(0,action), actionLong=max(0,action),
                   carry=-crowd, legacy=legacy, tsmom=sign(momentum),
                   activity=action if volume > avg else 0,
                   migration=action if shift == action else 0,
                   derivative=action if rate is not None and action*rate < 0 else 0)
    return dict(at=at, signals=signals, pattern=pattern, trigger=trigger,
                invalid=invalid, target=target, side=side, trend=trend,
                volatility='扩张' if ratio>1.4 else '收缩' if ratio<.7 else '常态',
                liquid=liquid, crowd=crowd, extreme=extreme, momentum=momentum,
                rate7=rate, rate28=carry_at(asset['funding'],at,28) if frame=='4H' else None,
                distance=max(.005,1.5*atr/close), liquidity=min(volume,mean(b[5] for b in history[-6:])),
                unit=asset['unit'], lot=asset['lot'], minimum=asset['minimum'])


def snapshot(data, i, frame):
    n = 3 if frame=='1W' else 42
    if i < n:
        raise ValueError('risk warmup')
    markets, trailing = {}, {}
    for symbol in ASSETS:
        asset = data['assets'][symbol]
        history = asset['bars'][i-n:i+1]
        trailing[symbol] = [y[4]/x[4]-1 for x,y in zip(history, history[1:])]
        markets[symbol] = state(asset, i, frame, trailing[symbol])
    for symbol, m in markets.items():
        m['correlation'] = max((corr(trailing[symbol], trailing[j]) for j in ASSETS if j!=symbol), key=abs)
    return markets, trailing


def plans(data):
    markets, _ = snapshot(data, len(data['assets']['BTC']['bars'])-1, '4H')
    return [dict(symbol=s, **{k:m[k] for k in ('at','pattern','trigger','invalid','target','correlation','side')},
                 trend={1:'上涨',0:'震荡',-1:'下跌'}[m['trend']], volatility=m['volatility'],
                 liquidity='正常' if m['liquid'] else '不足',
                 crowding={1:'多头拥挤',-1:'空头拥挤',0:'中性'}[m['crowd']] if m['rate7'] is not None else '缺费率',
                 risk='暂停' if m['extreme'] else '常规') for s,m in markets.items()]


def relative(markets, key):
    field = {'carry7':'rate7', 'carry28':'rate28', 'strength':'momentum'}[key]
    if any(m[field] is None for m in markets.values()):
        return {}
    order = sorted(markets, key=lambda s: markets[s][field], reverse=key=='strength')
    low, high = order[0], order[-1]
    if markets[low][field]==markets[high][field] or {low,high}=={'QQQ','SPY'}:
        return {}
    return {low:1,high:-1}


def learn(past):
    """One score per mechanism, from realized, already exited windows only."""
    weights, vectors = {}, {}
    for k in FEATURES:
        outcomes, history = [], []
        for values in past[-18:]:
            history.extend(values[k]['directions'])
            if values[k]['net'] is not None:
                outcomes.append(values[k]['net'])
        score = 0.
        if len(outcomes)>=6 and mean(outcomes[-6:])>0:
            score = max(0.,mean(outcomes)) / max(.001,pstdev(outcomes))
        weights[k], vectors[k] = score, history
    ordered = sorted((k for k in FEATURES if weights[k]>0),key=lambda k:-weights[k])
    conflicts = {k:[j for j in ordered if j!=k and abs(corr(vectors[k],vectors[j]))>=.8]
                 for k in ordered}
    return weights, conflicts


def independent(weights, conflicts, excluded=None):
    # Rebuild the selection after removing a factor: a removed signal gets no veto.
    accepted = []
    for k in sorted(conflicts,key=lambda j:-weights[j]):
        if k!=excluded and not set(conflicts[k]).intersection(accepted):
            accepted.append(k)
    return accepted


def feedback(markets, multiplier):
    """Unit-notional forecasts for learning only. No allocation to proxy portfolios."""
    samples = {}
    for key in FEATURES:
        sides, returns = [], []
        for m in markets.values():
            side = m['signals'][key]
            sides.append(side)
            if side and m['bars'][0][5] > 0 and m['exitAvailable']:
                r = m['exit']/m['entry']-1
                returns.append(side*(r-fsum(v for _,v in m['charges']))-(2+r)*FEE*multiplier)
        samples[key] = dict(directions=sides, net=mean(returns) if returns else None)
    return samples


def choose(row, key):
    markets = row['markets']
    if key=='cash':
        return {}, False
    if key in ('carry7','carry28','strength'):
        return relative(markets,key), True
    layers = ('adaptive','long','short','plain','correlated','noCarry','noAction','noTrend','noBreakout','noPair','noMarginal')
    if key not in layers and key!='vote':
        return {s:m['signals'][key] for s,m in markets.items() if m['signals'][key]}, False
    excluded = {'noCarry':'carry','noAction':'action','noTrend':'trend','noBreakout':'breakout'}.get(key)
    enabled = FEATURES if key in ('vote','correlated') else independent(row['weights'],row['conflicts'],excluded)
    scores = {}
    for s,m in markets.items():
        if key not in ('vote','plain') and m['extreme']:
            continue
        total = 0
        for factor in enabled:
            side = m['signals'][factor]
            if not side or factor==excluded:
                continue
            if key not in ('vote','plain'):
                if (key!='noCarry' and m['crowd']==side) or (factor in ('trend','breakout') and side!=m['trend']):
                    continue
                if factor=='action' and m['trend'] and m['trend']!=side:
                    continue
            total += side*(1 if key=='vote' else row['weights'][factor])
        if total and not (key=='long' and total<0 or key=='short' and total>0):
            scores[s] = total
    if not scores and key in ('adaptive','plain','correlated','noAction','noTrend','noBreakout','noMarginal'):
        pair = relative(markets,'carry7')
        if pair and (key=='plain' or all(not markets[s]['trend'] and not markets[s]['extreme'] for s in pair)):
            return pair, True
    return {s:sign(scores[s]) for s in sorted(scores,key=lambda j:-abs(scores[j]))}, False
