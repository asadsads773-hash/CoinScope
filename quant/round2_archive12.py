"""Read-only V12 Q17/Q19. Historical falsifiers are never eligible P0 orders."""
import csv
import hashlib
import io
import json
import math
import statistics
from datetime import datetime, timezone
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
FOUR_HOURS = 14_400
START = 1_609_459_200  # 2021 warm-up
END = 1_767_225_600    # 2026-01-01 exclusive
# CS06 illustrative limits, in alpha6_data.COINS order. Never import its client.
MINIMUM = (50, 20, 5, 5, 5, 5, 20, 20, 5, 20)


def _check(ok):
    if not ok:
        raise ValueError("归档数据与原账本、覆盖区间或清单不符")


def _same(a, b):
    _check(math.isfinite(a) and math.isclose(a, b, abs_tol=1e-8))


class _Sources:
    """Use only named, hash-locked local artifacts. No fallback to live data."""

    def __init__(self, root):
        self.root, self.manifests, self.used = root, {}, {}

    def read(self, relative):
        folder = relative.split('/')[0]
        if folder not in self.manifests:
            path = self.root / 'output' / folder
            if folder in ('alpha03', 'alpha04'):
                table = json.loads((path / 'evidence.lock').read_bytes())['hashes']
            else:
                lines = (path / 'manifest.sha256').read_text(encoding='utf-8').splitlines()
                table = {f: h for h, f in (line.split(maxsplit=1) for line in lines)}
            self.manifests[folder] = table
        key = 'output/' + relative
        content = (self.root / key).read_bytes()
        digest = hashlib.sha256(content).hexdigest()
        _check(self.manifests[folder][key] == digest)
        self.used[key] = digest
        return content

    def rows(self, relative):
        return list(csv.DictReader(io.StringIO(self.read(relative).decode('utf-8-sig'))))


def _one(rows, **keys):
    result, = [r for r in rows if all(r[k] == str(v) for k, v in keys.items())]
    return {k: float(v) for k, v in result.items()
            if k not in ('coin', 'name', 'venue', 'mode', 'pool', 'timing', 'halt') and v}


def _item(path, name, sample, finding, limit):
    return dict(name=name, sample=sample, finding=finding, limit=limit, source='output/'+path)


def _funding(src):
    p = 'alpha07/results.csv'
    rows = src.rows(p)
    tests = src.rows('alpha07/tests.csv')
    aligned = src.rows('alpha07/aligned.csv')
    null = src.rows('alpha08/null.csv')
    risk = src.rows('alpha08/results.csv')
    cross = []
    for v in ('binance', 'bybit'):
        where = dict(venue=v, year=2025, bp=14)
        f = _one(rows, name='f7', **where)
        base = _one(rows, name='core', **where)
        stress = _one(rows, venue=v, year=2025, bp=28, name='f7')
        _same(f['total'], _one(risk, name='base', **where)['total'])
        signs = _one(null, venue=v, year=2025)
        _same(f['total'], signs['actual'])
        for days, outcome in [(7,f), (28,base)]:
            _same(outcome['total'], _one(aligned, days=days, timing='weekly', **where)['total'])
        for r in (base, f, stress):
            _same(r['price']+r['funding']-r['cost'], r['total'])
            _same(r['long_pnl']+r['short_pnl']-r['closed_cost'], 10000*r['total'])
        path = src.rows('alpha07/'+v+'2025.csv')
        weeks, nav, peak, dd = {}, 1., 1., 0.
        _check(len(path)==365*6-1)
        for i, row in enumerate(path):
            day = datetime.fromisoformat(row[''])
            _check((day - datetime(2025,1,1)).total_seconds() == i*FOUR_HOURS)
            key = day.isocalendar()[:2]
            factor = 1+float(row['f7'])
            weeks[key] = weeks.get(key, 1.) * factor
            nav *= factor
            peak = max(peak, nav)
            dd = max(dd, 1-nav/peak)
        _same(nav-1, f['total'])
        _same(dd, f['dd'])
        _same(math.prod(sorted(weeks.values())[:-3])-1, f['trimmed'])
        _same(math.prod(1+float(r['core']) for r in path)-1, base['total'])
        holm = _one(tests, venue=v, name='f7')['holm']
        cross.append(_item(p, '7 日与 28 日费率排名', f'{v.capitalize()} · 2025 重用 · 1 万 USDT',
            f"7 日 {f['total']:.2%}，回撤 {dd:.2%}，双倍成本 {stress['total']:.2%}。28 日 {base['total']:.2%}。",
            f"去最佳三周 {f['trimmed']:.2%}。四周分块方向随机化 p={signs['p']:.3f}，7 日对 28 日 Holm p={holm:.3f}。两所同期重用。"))
        if v == 'binance':
            cross.append(_item(p, '7 日收益拆分', 'Binance · 2025 · 单边 14 bp',
                f"相对价格 {f['price']:.2%}，资金费 {f['funding']:.2%}，扣成本 {f['cost']:.2%}。",
                f"按新仓归类，多头 {f['long_pnl']/10000:.2%}、空头 {f['short_pnl']/10000:.2%}，另扣退仓 {f['closed_cost']/10000:.2%}。"))
    t = 'alpha08/tail.csv'
    tail = src.rows(t)
    def jump(n, shock):
        return _one(tail, venue='binance', year=2025, name='base', n=n, jump=shock)['maxloss']
    c = 'alpha08/controls.csv'
    b = _one(src.rows(c), name='neutral', year=2025)
    _same(b['total']-b['same_gross'], b['excess'])
    def strategy(name):
        return _one(risk, venue='binance', year=2025, bp=14, name=name)['total']
    _same(b['total'], strategy('neutral'))
    u = 'alpha08/pool.csv'
    pool = src.rows(u)
    def result(kind):
        return _one(pool, pool=kind, year=2025)['total']
    lots = 'alpha07/lots.csv'
    rounded = _one(src.rows(lots), year=2025, bp=14)
    leg = 200*.5/6
    eligible = sum(value <= leg for value in MINIMUM)
    return cross + [
        _item(lots, '十币六腿起仓门槛', 'Binance · CS06 示例网格',
              f"2025 年 1 万 USDT 按步长回放净 {rounded['total']:.2%}。200 USDT 每腿 {leg:.2f}，仅 {eligible}/10 币种达到最低额。",
              '50% 总名义等分六腿，从空仓无法凑齐。历史网格仅供反证，未核验当前规则与账户权限。'),
        _item(u, '十币选择偏差', 'Binance · 2025 · 同一日频协议',
              f"固定 {result('fixed'):.2%}，匹配池 {result('matched'):.2%}，低跳跃 {result('jump'):.2%}。",
              '按成交额、波动及 BTC Beta 匹配。周一 00 UTC，滞后一天，不能直接对照原 04 UTC。'),
        _item(c, '方向与动量消融', 'Binance · 2025 · 7 日',
              f"去 BTC、ETH Beta 后 {b['total']:.2%}，同敞口对照 {b['same_gross']:.2%}。动量配对内费率 {strategy('within'):.2%}。",
              f"再剔除动量和波动后的排名 {strategy('residual'):.2%}。重排改变持仓，差额不能直接归因。"),
        _item(t, '空头挤压压力', 'Binance · 2025 · 四小时仓位',
              f"单空涨 100% 最坏损失 {jump(1,1.):.2%}，三空同涨 100% / 200% 损失 {jump(3,1.):.2%} / {jump(3,2.):.2%}。",
              '含冲击后 2% 全仓退出成本。非损失上限，未还原历史保证金档位或强平路径。')]


def _carry(src):
    c, s, q = 'alpha03/capital.csv', 'alpha03/spread.csv', 'alpha04/futures/results.csv'
    cash = src.rows(c)
    spread = src.rows(s)
    basis = src.rows(q)
    carry, hurdle, quarter = [], [], []
    for coin in ('BTCUSDT', 'ETHUSDT'):
        x = _one(cash, coin=coin, year=2025, venue='binance', mode='hold')
        _same(x['net'], x['funding']+x['basis']-x['fees'])
        _same(x['stressBp'], x['net']*1e4/x['capital'])
        _same(x['capital'], x['gross']+.5*x['margin'])
        _same(x['stressBp']-500*336/365, x['hurdle5'])
        carry.append(x['stressBp'])
        hurdle.append(x['hurdle5'])
        periods = [r for r in basis if r['coin']==coin and r['reason']=='ok']
        _check(len(periods)==15)
        for r in periods:
            _same(float(r['grossBp'])-float(r['costBp']), float(r['netBp']))
        quarter.append(statistics.mean(float(r['netBp']) for r in periods))
    _check(len(spread)==4)
    for r in spread:
        _same(float(r['fundingBp'])+float(r['basisBp'])-float(r['costBp']), float(r['netBp']))
    bp = [float(r['netBp']) for r in spread]
    return [
        _item(c, '现货与永续', 'Binance · 2025 · 336 天',
              f"BTC / ETH 净 {carry[0]:.1f} / {carry[1]:.1f} bp，再扣 5% 年化资金成本后 {hurdle[0]:.1f} / {hurdle[1]:.1f} bp。",
              '单边 14 bp，现货全款加空腿 150% 预留。未验证小额成交与托管风险。'),
        _item(q, '季度交割基差', 'Binance · 2022–25 · 每币 15 期',
              f"BTC / ETH 每 28 天算术均值 {quarter[0]:.2f} / {quarter[1]:.2f} bp。",
              '现货全款加空腿 150% 预留，单边 14 bp。两期价格异常剔除，均值不可直接复利。'),
        _item(s, '跨所双永续', 'Binance 与 Bybit · 2025 · 336 天',
              f"BTC、ETH 正反方向四组净值变化 {min(bp):.2f} 至 {max(bp):.2f} bp。",
              '双腿各预留 150% 名义，单边 14 bp。未覆盖资金转移、单腿中断与违约。')]


def _history(src, coin):
    def data(tag):
        return json.loads(src.read('alpha06/'+coin+'-'+tag+'.json'))
    rows = data('klines-extra') + data('klines')
    _check([r[0] for r in rows] == list(range(START*1000, END*1000, FOUR_HOURS*1000)))
    prices = [float(r[1]) for r in rows]
    _check(all(math.isfinite(p) and p>0 for p in prices))
    _check(all(r[6] == r[0]+FOUR_HOURS*1000-1 and 0<float(r[5])<math.inf for r in rows))
    marks = data('mark')
    rates = data('fundingRate')
    since = 1640995200
    _check([r['fundingTime']//1000 for r in rates] == list(range(since, END, 2*FOUR_HOURS)))
    flow = [0.] * len(rows)
    for r in rates:
        t = r['fundingTime']//1000
        mark = float(r['markPrice'] or marks[str(t)])
        rate = float(r['fundingRate'])
        _check(r['symbol']==coin+'USDT' and math.isfinite(mark+rate) and mark>0)
        flow[(t-START)//FOUR_HOURS] = mark*rate
    return prices, flow


def _pair_signal(prices, i):
    """Monday 00 UTC information, Monday 04 UTC execution. Both arms share a risk cap."""
    _check(len(prices)==2 and all(169 <= i <= len(p) for p in prices))
    changes = [[math.log(p[j]/p[j-1]) for j in range(i-168,i)] for p in prices]
    btc, eth = changes
    variance = statistics.variance(btc)
    if variance <= 1e-12:
        return None
    beta = statistics.covariance(btc, eth)/variance
    delta = math.fsum(eth)-math.fsum(btc)
    if beta <= 0 or abs(delta) < 1e-12:
        return None
    # Common gross bounds both legs at 25%, and forecast risk at 0.5% per leg.
    # 2 weekly sigmas + round-trip stressed cost + 20 bp buffer. Not a stop.
    cap = min(.25, .005/(2*max(map(statistics.pstdev,changes))*math.sqrt(42)+.0076))
    gross = cap*(1+beta)/max(1,beta)
    return math.copysign(gross,delta), beta


def _pair(src):
    """Fractional diagnostic and distinct lot feasibility screen, never real orders."""
    prices, flows = zip(*[_history(src,c) for c in ('BTC','ETH')])
    runs = []
    for year, end_year in ((2022,2025),(2025,2026)):
        def index(y):
            return (int(datetime(y,1,1,tzinfo=timezone.utc).timestamp())-START)//FOUR_HOURS
        start, end = index(year), index(end_year)
        events = []
        for i in range(start, end-42):
            date = datetime.fromtimestamp(START+i*FOUR_HOURS, tz=timezone.utc)
            if date.weekday()==0 and date.hour==4:
                signal = _pair_signal(prices,i)
                if signal:
                    events.append((i,*signal))
        for hedge in ('nominal','beta'):
            for bp in (14,28):
                capital = nav = peak = 200.
                dd = cash = funding = cost = 0.
                feasible = 0
                for i,gross,beta in events:
                    b = beta if hedge=='beta' else 1.
                    unit = min(capital,nav) * gross/(1+b)
                    qty = [-unit*b/prices[0][i], unit/prices[1][i]]
                    # CS06 frozen illustrative Binance step and minima. Both legs required.
                    feasible += all(math.floor(abs(q)*1000)/1000*p[i] >= minimum
                                    for q,p,minimum in zip(qty,prices,MINIMUM[:2]))
                    c = bp/10000
                    for j in range(i+1,i+43):
                        for p,f,q in zip(prices,flows,qty):
                            if j==i+1:
                                cost += abs(q)*p[i]*c
                            cash += q*(p[j]-p[j-1])
                            funding -= q*f[j]
                            if j==i+42:
                                cost += abs(q)*p[j]*c
                        nav = capital+cash+funding-cost
                        _check(nav>0)
                        peak = max(peak,nav)
                        dd = max(dd,1-nav/peak)
                net = nav-capital
                _same(net, cash+funding-cost)
                years = (end-start)/2190
                runs.append(dict(start=year, end=end_year-1, hedge=hedge, bp=bp,
                    capital=capital, net=net, price=cash, funding=funding, cost=cost,
                    rate=net/capital, dd=dd, weeks=len(events), gridPass=feasible,
                    economic={str(k):net-capital*years*k/100 for k in (0,3,5,8)}))
    def pnl(k):
        return ' / '.join(f"{r['net']:+.2f}" for r in runs if r['start']==k and r['bp']==14)
    validation = [r for r in runs if r['start']==2025 and r['bp']==14]
    grid = ' / '.join(str(r['gridPass']) for r in validation)
    economic = ' / '.join(f"{r['economic']['5']:+.2f}" for r in validation)
    n = validation[0]['weeks']
    items = [_item('alpha06/BTC-klines.json', 'BTC / ETH 配对反证', 'Binance · 200 USDT · 理想可分割',
        f"28 日相对动量，等名义 / 事前 Beta 对冲净额，2022–24 {pnl(2022)}，2025 {pnl(2025)} USDT。",
        f"双腿单边 14 bp。2025 年扣 5% 机会成本后 {economic} USDT。{n} 周按旧步长及最小额仅 {grid} 周通过，未实际成交。")]
    return items, runs


def archive(root=ROOT):
    """Optional ignored caches must never block the P0 replay or silently supply zeros."""
    src = _Sources(Path(root))
    items, pair, missing = [], [], []
    for fn, label in ((_funding,'费率排名'),(_carry,'基差与跨所'),(_pair,'BTC / ETH 配对')):
        try:
            result = fn(src)
            if fn is _pair:
                result, pair = result
            items.extend(result)
        except (OSError, ValueError, KeyError, TypeError, IndexError, csv.Error) as exc:
            missing.append(label)
            items.append(_item('alpha'+('07' if fn is _funding else '03' if fn is _carry else '06')+'/',
                label,'X · 证据不可用', '归档缺失或核验失败，未计为零收益。', type(exc).__name__))
    return dict(items=items, sources=src.used, missing=missing, pair=pair)
