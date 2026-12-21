"""Build a local V12 round-one research snapshot. Default execution is offline."""
import argparse
import datetime as dt
import hashlib
import json
import math
import os
from pathlib import Path
from tempfile import NamedTemporaryFile
import time

import round1_data12 as source
from unified12 import metrics
from round1_replay12 import (ASSETS, BUDGETS, CAPITALS, COMMISSION, DAY, FRICTION,
                             INITIAL, LABELS, STEP, choose, challenge, factors, filter_reason,
                             fit, interval, replay, windows)

VERSION = 'V12-round-one-1'
PERMISSIONS = dict(live=False, orders=False, aiOverride=False)
FILES = ('round1_12.py', 'round1_data12.py', 'round1_replay12.py', 'round1_stats12.py',
         'unified12.py', 'research_markets10.py', 'research_forward10.py', 'evidence12.py')


def encode(data):
    return json.dumps(data, sort_keys=True, ensure_ascii=False, allow_nan=False,
                      separators=(',', ':')).encode('utf-8')


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def identity(data):
    code = {name: digest(Path(__file__).with_name(name).read_bytes()) for name in FILES}
    inputs = {s:{k:v for k,v in a.items() if k != 'quote'} for s,a in data['assets'].items()}
    return dict(code=code, market=digest(encode(inputs)), version=VERSION)


def activity(test):
    return [{k:v for k,v in f.items() if k != 'path'} for f in test['fills'][-20:]]


def saved_balance(path):
    """Check a supplied local shadow snapshot. It is not current NAV or a full ledger audit."""
    raw = path.read_bytes()
    d = json.loads(raw)
    if (d.get('version') != 'V12-shadow-1' or d.get('active') is not True or d.get('error')
            or not 0 < d['first'] <= d['at'] <= time.time_ns()//1_000_000):
        raise ValueError('not a valid active shadow snapshot')
    expected = INITIAL + d['realized'] + d['floating'] + d['funding'] - d['fees'] - d['exitReserve']
    if (not math.isfinite(expected) or not math.isclose(expected, d['nav'], abs_tol=1e-8)
            or not math.isclose(d['net'], expected-INITIAL, abs_tol=1e-8)):
        raise ValueError('shadow equity mismatch')
    # The existing snapshot may truncate to 20 entries. Never claim complete replay then.
    if len(d['events']) < 20:
        check = metrics(d['events'], d['quotes'])
        if (sum(e['type']=='EXIT' for e in d['events']) != d['trades']
                or any(not math.isclose(d[k],check[k],abs_tol=1e-8)
                       for k in ('nav','fees','realized','floating','funding','gross','exitReserve'))):
            raise ValueError('shadow cash flow mismatch')
    return dict(at=d['at'], nav=d['nav'], net=d['net'], trades=d['trades'], digest=digest(raw))


def assess(rule, label, train, test, stress, rejection):
    a, b = test['stats'], stress['stats']
    a['riskInterval'] = interval(test['periods'])
    if rejection:
        status, reason = '不入池', rejection
    elif test['halted'] or stress['halted']:
        status, reason = '暂停', '验证段触发回撤保护'
    elif not a['trades']:
        status, reason = '等待', '验证段没有满足规则的成交'
    elif (a['capitalCosts']['5'] <= 0 or b['net'] <= 0 or a['excess'] <= 0 or
          a['riskExcess'] is None or a['riskExcess'] <= 0):
        status, reason = '失效复核', '验证段未同时通过机会成本、双倍成本和同敞口超额检查'
    else:
        status, reason = '仅供观察', '内部验证通过初筛，仍缺独立样本、统计校正及前向执行证据'
    return dict(id=rule, label=label, train=train['stats'], test=a, stress=b,
                activity=activity(test), status=status, reason=reason)


def study(data):
    train, test, split = windows(data)
    start, end = train[0]['signalAt'], data['end']
    budgets, candidates = [], []
    ledger = dict(candidates={}, budgets={}, capacity={})
    for budget in BUDGETS:
        models, ranking, rules = fit(train, start, split, budget)
        # Model selection uses training only. Training pool figures are fitted, never OOS.
        fitted = replay(train, rules, INITIAL, start, split, budget=budget)
        pool_stress = replay(train, rules, INITIAL, start, split, budget=budget, multiplier=2)
        pool_reject = ''
        if rules:
            pool_reject = '组合训练回撤保护' if fitted['halted'] or pool_stress['halted'] else (
                filter_reason(fitted['stats'], pool_stress['stats'], budget))
        else:
            pool_reject = '训练期没有规则通过成本、风险与基准筛选'
        if pool_reject:
            rules = []
        result = replay(test, rules, INITIAL, split, end, reference=fitted['reference'], budget=budget)
        budgets.append(challenge(budget, fitted['stats'], result['stats'], rules))
        ledger['budgets'][str(budget)] = dict(rules=rules, train=fitted['stats'], test=result['stats'])
        if budget != .10:
            continue
        approved = rules
        for key in ranking:
            model = models[key]
            def evaluate(multiplier):
                return replay(test, [key], INITIAL, split, end, multiplier=multiplier,
                              reference=model['base']['reference'])
            normal, doubled = evaluate(1), evaluate(2)
            candidates.append(assess(key, LABELS[key], model['base'], normal, doubled, model['reject']))
            ledger['candidates'][key] = dict(**model, test=normal, testStress=doubled)
        doubled = replay(test, rules, INITIAL, split, end, multiplier=2, reference=fitted['reference'])
        pool = assess('pool', '统一资金池', fitted, result, doubled, pool_reject)
        ledger['pool'] = dict(train=fitted, trainStress=pool_stress, test=result, stress=doubled)
    capacity = []
    for capital in CAPITALS:
        def scenario(keys, training):
            return replay(test, keys, capital, split, end, reference=training['reference']*capital/INITIAL)
        common = scenario(approved, ledger['pool']['train'])
        probe = scenario(['trend'], ledger['candidates']['trend']['base'])
        # The fixed trend probe remains observable even if every candidate was rejected.
        capacity.append(dict(capital=capital, **common['stats'], skipped=len(common['rejected']),
                             probe=probe['stats'], probeSkipped=len(probe['rejected'])))
        ledger['capacity'][str(capital)] = dict(pool=common, probe=probe)
    observation = {sym:factors(data['assets'][sym], len(data['assets'][sym]['bars'])-1)
                   for sym in ASSETS}
    available = [r['id'] for r in candidates if r['status'] == '仅供观察']
    # A holdout failure only halts future monitoring signals. Never reselect past trades.
    if pool['status'] != '仅供观察' or set(available) != set(approved):
        available = []
    aligned = (end//STEP-1) % 4 == 0
    picks = choose(observation, available) if aligned else {}
    signals = []
    for s, d in observation.items():
        key, side = picks.get(s,(None,0))
        state = {1:'上行', -1:'下行', 0:'趋势不一致'}[d['trend']]
        why = LABELS[key] if side else '无合格候选' if not available else '无触发' if aligned else '等待决策时点'
        signals.append(dict(symbol=s,side=side,reason=f'{state} · {why} · 仅历史观察'))
    decision = dict(selected='、'.join(LABELS[k] for k in available) if picks else None,
                    signals=signals, reason=pool['reason'], promotion=False)
    limitations = list(data['limitations']) + [
        '训练前段选规则，末段仅作内部核验。预热及跨段标签剔除。训练池为样本内拟合，不能充当独立验证。',
        '使用已收盘 4H 信号，延迟一根后按开盘价估算，持有 12 小时。每 16 小时一组，非冻结影子策略的成交记录。',
        '单边手续费假设 5 bp，价差与滑点合计 9 bp。双倍成本重新定仓，实际结算费率不翻倍。未还原盘口排队、冲击或部分成交。',
        '订单数量向下取整，参与量上限为上根和近六根均量较低值的 0.05%。容量不代表实际成交保证。',
        '费率相对价值是首轮五项之外的补充对照，按 7 日费率低多高空。双腿同时满足下单门槛、名义差不超过 5%，未验证真实同步成交或风险中性。',
        '回撤按持有期各 4H 同时不利价格及收盘估值。预算是比较上限，保留 8% 停开保护，初始总名义占用最高 70%。',
        '相同名义和时长的等权做多基准按比例模拟，未校验其最小下单量。选品残差不代表统计显著 Alpha。',
        '风险对照用事前 42 根收益估计组合与等权篮子波动，按相同比例缩小双方使名义不超过本金。仅作收益归因。区块重采样取 6 个时段为一组，少于 10 个活跃时段不估计范围。'
    ]
    report = dict(version=VERSION, mode='offline', capital=INITIAL, permissions=PERMISSIONS,
                  source=data['source'], marketHash=data['sha256'], split=split, to=end,
                  bars=len(data['assets']['BTC']['bars']), ranking=candidates, capacity=capacity,
                  pool=pool, budgets=budgets, decision=decision, limitations=limitations,
                  commission=COMMISSION, friction=FRICTION, capturedAt=data['asOf'],
                  activity=pool['activity'])
    report['from'] = data['start']
    report['evaluationFrom'] = start
    ledger['latestFactors'] = observation
    return report, ledger


def save(path, body):
    path.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(body)
    try:
        os.replace(tmp.name, path)
    finally:
        Path(tmp.name).unlink(missing_ok=True)


def publish(folder, shadow_file=None):
    data = source.load_dataset(folder/'market.json')
    proof = identity(data)
    run = digest(encode(proof))
    archive = folder/'runs'/run
    seal = archive/'manifest.json'
    if seal.exists():
        record = json.loads(seal.read_bytes())
        if record['identity'] != proof:
            raise ValueError('run identity mismatch')
        for name in ('market.json','report.json','ledger.json'):
            if digest((archive/name).read_bytes()) != record['hashes'][name]:
                raise ValueError('archived evidence mismatch')
        report = json.loads((archive/'report.json').read_bytes())
    else:
        report, ledger = study(data)
        report.update(runId=run, generatedAt=time.time_ns()//1_000_000)
        files = {'market.json':encode(data), 'report.json':encode(report), 'ledger.json':encode(ledger)}
        for name, body in files.items():
            save(archive/name, body)
        save(seal, encode(dict(identity=proof, hashes={k:digest(v) for k,v in files.items()})))
    if (report['permissions'] != PERMISSIONS or report['decision']['promotion'] is not False or
            report['mode'] != 'offline' or report['runId'] != run):
        raise ValueError('not a read-only experiment')
    if shadow_file:
        report['savedBalance'] = saved_balance(shadow_file)
    save(folder/'round-one.json', encode(report))
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--refresh', action='store_true', help='use only public OKX market data')
    parser.add_argument('--shadow-file', type=Path, help='separate arithmetic check of a local V12 snapshot')
    parser.add_argument('--days', type=int, choices=range(1, 91), default=1, metavar='1..90',
                        help='bounded daily foreground checks, no system startup changes')
    args = parser.parse_args()
    folder = source.DEFAULT
    folder.mkdir(parents=True, exist_ok=True)
    for day in range(args.days):
        if day:
            time.sleep(DAY/1000)
        try:
            if args.refresh:
                raw = source.capture()
                path = folder/'raw'/f"{raw['asOf']}.json"
                path.parent.mkdir(parents=True, exist_ok=True)
                with path.open('xb') as f:
                    f.write(encode(raw)+b'\n')
                source.write_dataset(raw, folder/'market.json', extend=True)
            report = publish(folder, args.shadow_file)
            print(report['runId'], report['pool']['status'], report['pool']['test']['net'],
                  folder/'round-one.json', flush=True)
        except (ValueError, OSError, KeyError, TypeError, IndexError) as exc:
            failure = dict(at=dt.datetime.now(dt.timezone.utc).isoformat(), status='paused',
                           error=type(exc).__name__, orders=False)
            with (folder/'errors.jsonl').open('ab') as f:
                f.write(encode(failure)+b'\n')
            if day+1 == args.days:
                raise
            print(failure, flush=True)


if __name__ == '__main__':
    main()
