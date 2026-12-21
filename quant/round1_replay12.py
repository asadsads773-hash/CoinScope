"""V12 Q1–Q10. Offline, non-overlapping 4H experiments. No account writer."""
import math
import random
from statistics import mean, pstdev

from round1_stats12 import rank_key, summarize
from unified12 import ASSETS, DAY, FEE, INITIAL, STEP

LABELS = {
    'trend': '趋势延续', 'reverse': '趋势反转', 'breakout': '区间突破',
    'volume': '放量趋势', 'crowd': '费率拥挤反转',
    'pair': '费率相对价值',
}
CAPITALS = (100, 200, 500, 1000, 5000, 10000, 50000)
BUDGETS = (.05, .10, .15, .20, .30)
TARGETS = (.10, .20, .30, .50, 1.)
# Decompose the original 14 bp per side as a scenario, never infer historical L2.
COMMISSION = .0005
FRICTION = FEE - COMMISSION
WARMUP = 42
HOLD = 3 * STEP


def factors(asset, i):
    """Inputs are closed through bar i. Exclude a funding print at its close."""
    bars = asset['bars']
    t, _, _, _, c, vol = bars[i][:6]
    fast = bars[i-6][4]
    slow = bars[i-30][4]
    trend = 1 if c > fast > slow else -1 if c < fast < slow else 0
    past = bars[i-20:i]
    jump = 1 if c > max(b[2] for b in past) else -1 if c < min(b[3] for b in past) else 0
    carry = math.fsum(r for at, r in asset['funding'] if t+STEP-7*DAY <= at < t+STEP)
    crowd = -1 if carry > 0 and c > fast else 1 if carry < 0 and c < fast else 0
    signals = dict(trend=trend, reverse=-trend, breakout=jump,
                   volume=trend if vol > mean(b[5] for b in past) else 0, crowd=crowd)
    distance = 1.5 * mean(max(bars[j][2], bars[j-1][4]) - min(bars[j][3], bars[j-1][4])
                          for j in range(i-13, i+1)) / c
    return dict(signals=signals, distance=max(.005, distance), trend=trend, carry=carry,
                liquidity=min(vol, mean(b[5] for b in bars[i-5:i+1])))


def observation(data, i):
    """Approved signal at close i, skip one complete bar, enter i+2, exit i+5."""
    markets = {}
    for sym in ASSETS:
        a = data['assets'][sym]
        bars = a['bars']
        start, entry = bars[i+2][:2]
        finish, exit_price = bars[i+5][:2]
        charges = [(t, r) for t, r in a['funding'] if start < t <= finish]
        markets[sym] = dict(**factors(a, i), entry=entry, exit=exit_price, bars=bars[i+2:i+5],
                            charges=charges, unit=a['unit'], lot=a['lot'], minimum=a['minimum'])
    # Estimate risk on the 42 prior 4H returns, never on the holding interval.
    past = {}
    for sym in ASSETS:
        history = data['assets'][sym]['bars']
        past[sym] = [history[j][4]/history[j-1][4]-1 for j in range(i-WARMUP+1,i+1)]
    basket = [mean(v) for v in zip(*past.values())]
    return dict(at=start, signalAt=start-STEP, end=finish, markets=markets,
                trailing=past, basketVol=pstdev(basket))


def windows(data):
    bars = data['assets']['BTC']['bars']
    if len(bars) < 120 or not all(a['fundingComplete'] for a in data['assets'].values()):
        raise ValueError('insufficient history or missing funding')
    split = bars[len(bars)*2//3][0]
    train, test = [], []
    for i in range(WARMUP, len(bars)-5):
        # One fixed UTC phase. Neither split labels nor positions cross the boundary.
        if bars[i][0] // STEP % 4:
            continue
        row = observation(data, i)
        if row['end'] < split:
            train.append(row)
        elif row['signalAt'] >= split:
            test.append(row)
    if not train or not test:
        raise ValueError('empty split')
    return train, test, split


def choose(markets, rules):
    """One allocation per product. A higher ranked rule has first refusal."""
    chosen = {}
    for rule in rules:
        if rule == 'pair':
            ranked = sorted(markets, key=lambda s:markets[s]['carry'])
            low, high = ranked[0], ranked[-1]
            if (markets[low]['carry'] < markets[high]['carry'] and
                    {low,high} != {'QQQ','SPY'} and not {low,high}.intersection(chosen)):
                chosen[low], chosen[high] = (rule, 1), (rule, -1)
            continue
        for s, m in markets.items():
            side = m['signals'][rule]
            if side and s not in chosen:
                chosen[s] = (rule, side)
    return chosen


def size(m, equity, remaining, multiplier):
    # Order capped at 0.05% of prior candle volume and the six-bar average.
    # This is a conservative participation assumption, not historical book depth.
    unit_value = m['entry'] * m['unit']
    per_risk = m['distance'] + 2 * FEE * multiplier + .002
    cap = min(.25 * equity, remaining, .005 * equity / per_risk)
    lots = math.floor(min(cap / unit_value, .0005*m['liquidity']) / m['lot'])
    contracts = lots * m['lot']
    if contracts < m['minimum'] or contracts <= 0:
        return None
    value = contracts * unit_value
    return contracts, value, value * per_risk


def pair_size(legs, base, remaining, multiplier):
    """Atomic paper constraint. Only two executable legs with <=5% notional mismatch."""
    orders = [size(m, base, remaining/2, multiplier) for m in legs]
    if not all(orders):
        return None
    cap = min(o[1] for o in orders)
    orders = [size(m, base, cap, multiplier) for m in legs]
    if not all(orders) or min(o[1] for o in orders) < .95 * max(o[1] for o in orders):
        return None
    return orders


def settle(row, symbol, rule, sign, order, multiplier):
    m = row['markets'][symbol]
    contracts, gross, risk = order
    def cash(at, mark):
        price = sign * gross * (mark/m['entry'] - 1)
        turnover = gross * (1 + mark/m['entry']) * multiplier
        fees, slippage = turnover*COMMISSION, turnover*FRICTION
        funding = -sign * gross * math.fsum(r for ts, r in m['charges'] if ts <= at)
        return dict(price=price, fees=fees, slippage=slippage, funding=funding,
                    net=price+funding-fees-slippage)
    path = [-gross * FEE * multiplier]
    for b in m['bars']:
        # Adverse intrabar bound, then close. No assumed stop fill.
        path.append(cash(b[0], b[3 if sign > 0 else 2])['net'])
        path.append(cash(b[0]+STEP, b[4])['net'])
    result = cash(row['end'], m['exit'])
    path.append(result['net'])
    source = {'trend':'快慢趋势同向', 'reverse':'逆向测试', 'breakout':'突破前 20 根区间',
              'volume':'放量且趋势同向', 'crowd':'7 日费率与价格同向',
              'pair':'7 日累计费率低多高空'}[rule]
    outcome = ('价格走向有利' if result['price'] > 0 else '价格走向不利' if
               result['price'] < 0 else '价格持平')
    if result['price'] > 0 >= result['net']:
        outcome = '价格收益未覆盖成本'
    return dict(symbol=symbol, rule=rule, strategy=LABELS[rule], side=sign, entryAt=row['at'],
                signalAt=row['signalAt'], at=row['end'], entry=m['entry'], exit=m['exit'],
                contracts=contracts, gross=gross, risk=risk, path=path,
                reason=f'{source}，持有 12 小时退出，{outcome}', **result)


def match_risk(row, opened, capital, pnl, benchmark):
    """Compare on equal *forecast* volatility by scaling down only. Attribution, not new fills."""
    if not opened:
        return (0., 0.)
    gross = math.fsum(f['gross'] for f in opened)
    pnl_history = [math.fsum(f['side'] * f['gross'] * row['trailing'][f['symbol']][i]
                             for f in opened) for i in range(WARMUP)]
    target = pstdev(pnl_history)
    if row['basketVol'] <= 1e-12 or target <= 1e-12 or capital <= 0:
        return None
    notional = target / row['basketVol']
    scale = min(1., capital / notional, capital / gross)
    return (scale*pnl, scale*benchmark*notional/gross)


def risk_attribution(periods):
    pairs = [p['matched'] for p in periods]
    if None in pairs:
        return dict(riskNet=None, riskBenchmark=None, riskExcess=None, riskInterval=None)
    net = math.fsum(v[0] for v in pairs)
    benchmark = math.fsum(v[1] for v in pairs)
    return dict(riskNet=net, riskBenchmark=benchmark, riskExcess=net-benchmark, riskInterval=None)


def interval(periods):
    """Descriptive 90% circular block bootstrap. Keep flat windows and local dependence."""
    if (any(p['matched'] is None for p in periods) or
            sum(bool(p['trades']) for p in periods) < 10 or len(periods) < 20):
        return None
    x = [p['matched'][0]-p['matched'][1] for p in periods]
    rng = random.Random(1201)
    n, block = len(x), 6  # four days
    values = []
    for _ in range(2000):
        starts = [rng.randrange(n) for _ in range((n+block-1)//block)]
        values.append(math.fsum(x[(starts[j//block]+j%block)%n] for j in range(n)))
    values.sort()
    return [values[99], values[1899]]


def update_anchors(anchors, at, value):
    day = (at+8*3600000)//DAY
    return (anchors.setdefault(('day', day), value),
            anchors.setdefault(('week', (day-4)//7), value))


def replay(rows, rules, capital, start, end, *, budget=.10, multiplier=1, reference=0):
    """Each window is one shared wallet. An empty rule list is a valid cash policy."""
    equity = peak = float(capital)
    periods, fills, rejected = [], [], []
    anchors = {}
    halted = False
    for row in rows:
        markets, opened = row['markets'], []
        day_open, week_open = update_anchors(anchors, row['at'], equity)
        draw = 1 - equity/peak
        paused = (halted or day_open-equity >= capital*.015 or week_open-equity >= capital*.03)
        base = min(capital, equity) * (.5 if draw >= .05 else 1)
        gross = risk = 0.
        chosen = choose(markets, rules)
        pair = [s for s in chosen if chosen[s][0] == 'pair']
        for s, (rule, side) in chosen.items():
            reason = None
            if paused:
                reason = '暂停新增风险'
            elif s in ('QQQ','SPY') and any(f['symbol'] in ('QQQ','SPY') for f in opened):
                reason = '美股相关风险已占用'
            elif rule == 'pair':
                if s != pair[0]:
                    continue
                legs = pair_size([markets[k] for k in pair], base, .70*base-gross, multiplier)
                conflicting = (set(pair) & {'QQQ','SPY'} and
                               any(f['symbol'] in ('QQQ','SPY') for f in opened))
                if not legs or conflicting or risk + sum(o[2] for o in legs) > .02*base:
                    reason = '双腿无法同时满足名义、风险或步长约束'
                else:
                    for k, order in zip(pair, legs):
                        gross += order[1]
                        risk += order[2]
                        opened.append(settle(row, k, rule, chosen[k][1], order, multiplier))
                    continue
            else:
                order = size(markets[s], base, .70*base-gross, multiplier)
                if not order:
                    reason = '最小数量、可用资金或成交量限制'
                elif risk + order[2] > .02*base + 1e-10:
                    reason = '组合风险不足'
            if reason:
                rejected.append(dict(symbol=s, rule=rule, at=row['at'], reason=reason))
                continue
            gross += order[1]
            risk += order[2]
            opened.append(settle(row, s, rule, side, order, multiplier))
        fills.extend(opened)
        path = [math.fsum(points) for points in zip(*(f['path'] for f in opened))] or [0.]
        for point in path:
            peak = max(peak, equity+point)
            if 1 - (equity+point)/peak >= min(.08, budget):
                halted = True
        if opened:
            for step in (1, 2, 3):
                update_anchors(anchors, row['at'] + step*STEP, equity+path[step*2])
        # Same deployment dates, holding length and gross as the strategy. No fitted test exposure.
        market = mean(m['exit']/m['entry']-1 for m in markets.values())
        carry = mean(math.fsum(r for _,r in m['charges']) for m in markets.values())
        bench = gross * (market - carry - (2+market)*FEE*multiplier)
        matched = match_risk(row, opened, min(capital, equity), path[-1], bench)
        equity += path[-1]
        periods.append(dict(at=row['at'], gross=gross, risk=risk, marketReturn=market, matched=matched,
                            signed=math.fsum(f['gross']*f['side'] for f in opened),
                            benchmark=bench, trades=len(opened), path=path, heldMs=HOLD if opened else 0,
                            **{k:math.fsum(f[k] for f in opened) for k in ('price','fees','slippage','funding')}))
    stats = summarize(periods, capital, start, end, reference)
    stats.update(risk_attribution(periods))
    if not math.isclose(equity-capital, stats['net'], abs_tol=1e-7):
        raise ValueError('cash flow mismatch')
    return dict(stats=stats, periods=periods, fills=fills, rejected=rejected, halted=halted,
                reference=mean(p['signed'] for p in periods))


def filter_reason(base, stress, budget):
    if base['trades'] < 20:
        return '训练期完整交易不足 20 笔'
    if max(base['dd'],stress['dd']) > budget:
        return '训练回撤超出预算'
    if base['capitalCosts']['5'] <= 0:
        return '训练期未覆盖 5% 年化机会成本'
    if stress['net'] <= 0:
        return '训练期双倍成本后不盈利'
    if base['excess'] <= 0:
        return '训练期未超过同名义基准'
    if base['riskExcess'] is None or base['riskExcess'] <= 0:
        return '训练期未证明同风险基准超额'
    return ''


def fit(rows, start, end, budget=.10):
    results = {}
    for rule in LABELS:
        base = replay(rows, [rule], INITIAL, start, end, budget=budget)
        stress = replay(rows, [rule], INITIAL, start, end, budget=budget, multiplier=2)
        reject = filter_reason(base['stats'], stress['stats'], budget)
        if base['halted'] or stress['halted']:
            reject = '训练期或双倍成本回放触发回撤保护'
        results[rule] = dict(base=base, stress=stress, reject=reject)
    order = sorted(results, key=lambda k: rank_key(results[k]['base']['stats']))
    return results, order, [k for k in order if not results[k]['reject']]


def challenge(budget, train, test, rules):
    annual = test['annual']
    def outcome(target):
        if max(train['dd'], test['dd']) > budget:
            return 'breach'
        if annual is None or not test['trades']:
            return 'insufficient'
        return 'met' if annual >= target else 'missed'
    return dict(budget=budget, policy='、'.join(LABELS[s] for s in rules) or '空仓',
                trainDd=train['dd'], testDd=test['dd'], annual=annual,
                goals=[dict(target=t,status=outcome(t)) for t in TARGETS])
