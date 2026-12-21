"""V12 local Q11–22. Offline only. No write path to the frozen shadow account."""
import json
import math
import random
from collections import Counter
from pathlib import Path

from round1_12 import FILES, PERMISSIONS, digest, encode, save
from round1_data12 import DEFAULT
from round1_replay12 import filter_reason
from round2_archive12 import archive
from round2_data12 import load_frames
from round2_replay12 import CAPS, calibrated, observations, replay
from round2_signals12 import STEPS, plans
from unified12 import ASSETS, DAY, INITIAL

GROUPS = {
    '统一决策': dict(cash='空仓基准', adaptive='自适应组合', vote='等权投票', long='仅多头', short='仅空头',
                 plain='去状态过滤', correlated='不剔除相关信号', noMarginal='去边际风险折减',
                 noCarry='去费率证据', noPair='去配对分配', noAction='去价格行为',
                 noTrend='去趋势信号', noBreakout='去突破信号'),
    '多周期': {k:('短窗时间序列动量' if k=='4H' else '方向延续 · '+k) for k in STEPS},
    '价格行为': dict(legacy='原 4H 区域信号', action='纯价格与波动', activity='加入成交量',
                 derivative='加入反向费率', migration='加入成交重心迁移',
                 actionShort='事后核查 · 纯空', actionLong='事后核查 · 纯多'),
    '资金费与中性': dict(carry7='7 日低多高空', carry28='28 日低多高空', strength='横截面强弱'),
    '外部复现': dict(breakout='唐奇安通道突破'),
}
SOURCES = [
    dict(name='时间序列动量 · Moskowitz、Ooi、Pedersen',
         url='https://www.aqr.com/insights/research/journal-article/time-series-momentum',
         note='原文研究 12 个月超额收益。仅借鉴方向假设，自写 20 根收盘涨跌版本。未引入论文代码或数据，短窗结果不能验证原论文。'),
    dict(name='QuantConnect LEAN · DonchianChannel',
         url='https://raw.githubusercontent.com/QuantConnect/Lean/master/Indicators/DonchianChannel.cs',
         note='Apache-2.0。独立计算前 20 根极值，当根收盘突破后延迟交易。原指标不包含本项目的交易规则。'),
    dict(name='OKX · 公开行情定义', url='https://www.okx.com/docs-v5/en/',
         note='仅使用已确认 K 线和实际结算率，盘口快照不回填。'),
]
VERSION = 'V12.2'
CODE = (*FILES, 'round2_12.py','round2_archive12.py','round2_data12.py',
        'round2_signals12.py','round2_replay12.py')


def bootstrap(periods, frame):
    """Circular block, paired risk-matched excess. One-sided centered null, descriptive only."""
    if (len(periods)<20 or sum(bool(p['trades']) for p in periods)<10
            or any(p['matched'] is None for p in periods)):
        return None,None
    x = [p['matched'][0]-p['matched'][1] for p in periods]
    n, total = len(x), math.fsum(x)
    block = max(1,math.ceil(DAY/STEPS[frame]))
    if n<2*block:
        return None,None
    rng = random.Random(1202)
    full, rest = divmod(n,block)
    circular = x+x
    sums = [math.fsum(circular[i:i+block]) for i in range(n)]
    tails = [math.fsum(circular[i:i+rest]) for i in range(n)]
    sims = sorted(math.fsum(sums[rng.randrange(n)] for _ in range(full))+tails[rng.randrange(n)]
                  for _ in range(2000))
    return [sims[99],sims[1899]], (1+sum(s-total>=total for s in sims))/2001


def correct(rows):
    family = [r for r in rows if r['key']!='cash']
    prev = 0.
    for i,r in enumerate(sorted(family,key=lambda r:r['p'] if r['p'] is not None else 1)):
        if r['p'] is not None:
            prev = min(1.,max(prev,r['p']*(len(family)-i)))
            r['holm'] = prev


def grade(row):
    train,test,stress = row['train'],row['test'],row['stress']
    if row['key']=='cash':
        return '基准','第一轮无人通过训练门槛，维持离线空仓比较。仍计全额资本机会成本。'
    if not train or not test or min(train['windows'],test['windows'])<2:
        return 'X','可用时段太少，仅展示诊断，不能参与替换。'
    if any(s['halted'] for s in (train,row['trainStress'],test,stress)):
        return 'D','基准或压力情景触发 8% 回撤停开保护，暂停当前形式。'
    if min(train['active'],test['active'])>=10 and max(train['net'],test['net'])<0:
        return 'D','训练与验证均亏损且各有至少 10 个活跃时段，暂停当前形式。'
    reason = filter_reason(train,row['trainStress'],.1)
    if reason:
        return 'C',reason
    if test['active']<10 or test['trades']<5:
        return 'C','内部验证活跃时段不足。'
    if min(test['capitalCosts']['5'],stress['net'],test['excess'],test['withoutBest'],
           test['directionExcess'],test['fixedStress'])<=0:
        return 'C','内部验证的机会成本、压力净利、同敞口超额或去最佳时段检查未通过。'
    if test['riskExcess'] is None or test['riskExcess']<=0:
        return 'C','未证明同风险超额。'
    if row['key'] in ('actionShort','actionLong'):
        return 'C','事后增加的方向对照，不参与本次候选筛选。'
    if row.get('phases') and any(not p.get('passes') for p in row['phases']):
        return 'C','四小时错峰复测未全部通过，保留原方案，禁止挑选最优时点。'
    return 'B','通过经济初筛。仍需独立观察、执行验证和正式复核，禁止自动替换。'


def experiment(key,name,group,frame,samples,start,split,end):
    rule = 'tsmom' if group=='多周期' else key
    row = dict(key=key,name=name,group=group,frame=frame,train=None,trainStress=None,test=None,
               stress=None,delta=None,p=None,holm=None)
    ledger = {}
    if not all(samples[1]):
        return row, ledger
    for mult, left, right in ((1,'train','test'),(2,'trainStress','stress')):
        train,test = samples[mult]
        fitted = replay(train,rule,start,split,mult)
        result = replay(test,rule,split,end,mult,fitted['reference'])
        row[left], row[right] = fitted['stats'],result['stats']
        ledger[left], ledger[right] = fitted,result
        if mult==1:
            row['markets'] = market_attribution(result['fills'])
            row['test']['riskInterval'], row['p'] = bootstrap(result['periods'],frame)
            row['delta'] = row['test']['net']
            for phase in ('train','test'):
                b = row[phase]
                b['fixedStress'] = b['net']-b['fees']-b['slippage']
    row['evaluationFrom'],row['to'] = start,end
    return row,ledger


def market_attribution(fills):
    """Attribute only executed legs. Each cell ties back to the shared wallet."""
    rows = []
    for symbol in ASSETS:
        trades = [f for f in fills if f['symbol']==symbol]
        row = {k:math.fsum(f[k] for f in trades) for k in ('price','fees','slippage','funding','net')}
        row.update(symbol=symbol,trades=len(trades),
                   longNet=math.fsum(f['net'] for f in trades if f['side']==1),
                   shortNet=math.fsum(f['net'] for f in trades if f['side']==-1))
        rows.append(row)
    if not math.isclose(math.fsum(r['net'] for r in rows), math.fsum(f['net'] for f in fills),abs_tol=1e-8):
        raise ValueError('market attribution mismatch')
    return rows


def competition(rows):
    correct(rows)
    for row in rows:
        row['grade'],row['reason'] = grade(row)
    baseline = next(r for r in rows if r['key']=='adaptive')
    for row in rows:
        if row['frame']=='4H' and row['test'] and baseline['test']:
            row['difference'] = {k:row['test'][k]-baseline['test'][k] for k in ('net','dd','tail','fees','slippage')}
    watch = [r['name'] for r in rows if r['grade']=='B']
    return ('维持空仓。仅建议继续观察'+'、'.join(watch) if watch else
            '维持空仓。没有挑战者通过经济初筛，暂不替换。')


def phase_audit(frames, split, rows, ledger):
    """Keep the original schedule. Compare all four offsets on the same development data."""
    data = frames['4H']
    for offset in range(4):
        if offset:
            train,test = observations(data,frames['15m'],'4H',split,offset)
            samples = {j:calibrated(train,test,j) for j in (1,2)}
        for row in rows:
            if row['frame'] != '4H' or row['key']=='cash':
                continue
            key = row['key']
            result = row
            if offset:
                result,book = experiment(key,row['name'],row['group'],'4H',samples,
                    train[0]['signalAt'] if train else data['start'],split,data['end'])
                ledger[key].setdefault('offsets',{})[str(offset)] = book
            entry = dict(offset=offset,passes=False)
            if result['test']:
                normal,stress = result['test'],result['stress']
                entry.update(net=normal['net'],stress=stress['net'],excess=normal['directionExcess'],
                             trades=normal['trades'],dd=normal['dd'],
                             passes=min(normal['net'],stress['net'],normal['directionExcess'])>0
                             and not (normal['halted'] or stress['halted']))
            row.setdefault('phases',[]).append(entry)


def study(frames,audit,old):
    base = frames['4H']
    bars = base['assets']['BTC']['bars']
    split = bars[len(bars)*2//3][0]
    rows, ledger = [], {}
    for frame in ('4H','15m','1H','1D','1W'):
        data = frames.get(frame)
        train,test = observations(data,frames['15m'],frame,split) if data else ([],[])
        print(frame,'windows',len(train),len(test),flush=True)
        samples = {j:calibrated(train,test,j) if frame=='4H' else (train,test) for j in (1,2)}
        # Do not duplicate the 4H momentum run under a different label.
        for group,rules in GROUPS.items():
            for key,name in rules.items():
                if (key if group=='多周期' else '4H') != frame:
                    continue
                result,evidence = experiment(key,name,group,frame,samples,
                      train[0]['signalAt'] if train else base['start'],split, data['end'] if data else base['end'])
                rows.append(result)
                ledger[key] = evidence
        if frame=='4H':
            ledger['signals4H'] = [dict(at=r['signalAt'],weights=r['weights'],accepted=r['accepted'],
                markets={s:{k:v for k,v in m.items() if k not in ('bars','charges','entry','exit','exitAvailable')}
                         for s,m in r['markets'].items()}) for r in samples[1][0]+samples[1][1]]
    ordering = [k for group in GROUPS.values() for k in group]
    rows.sort(key=lambda r:ordering.index(r['key']))
    phase_audit(frames,split,rows,ledger)
    decision = competition(rows)
    markets = []
    for s in ASSETS:
        quarters = frames['15m']['assets'][s]['bars']
        markets.append(dict(audit['assets'][s],symbol=s,bars=len(quarters),
                       weekendBars=sum((b[0]//DAY+3)%7>=5 for b in quarters),
                       quoteMedian=audit['assets'][s]['medianQuote15m']))
    report = dict(version=VERSION,mode='offline',permissions=PERMISSIONS,promotion=False,
                  start=base['start'],end=base['end'],split=split,primary='空仓',capital=INITIAL,
                  rows=rows,plans=plans(base),caps=CAPS,markets=markets,decision=decision,
                  grades=dict(Counter(r['grade'] for r in rows)),sources=SOURCES,archive=old,audit=audit,
                  notes=audit['limitations']+[
                  '全额 200 USDT 离线试算。单边手续费 5 bp、价差与滑点合计 9 bp，双倍成本重新定仓。按 15 分钟不利价格估计回撤，无历史排队和部分成交证明。',
                  '四小时对照共同预热 28 天。已收盘信号延迟一整根，持有三根，周线持有一根。价格边界用于描述形态，盈亏按定时退出核算。',
                  '各周期独立验证方向延续。四小时方向延续同时是外部时间序列动量的短窗改写，只计算一次。日线、周线有效样本很少。',
                  '同方向基准把每次实际模拟的多头和空头金额分别均分至四市场，计双边成本与结算费。仅用于归因，未按最小张数取整。事后追加纯多、纯空作反证，不得晋级。',
                  '双倍成本回放重算历史权重、仓位及停开。当成交减少时亏损可能缩小。固定交易加压仅复算原成交的费用和滑点。',
                  '同风险超额为事前波动匹配归因。90% 区间按约四天为一块，循环重采样 2,000 次。少于十个活跃时段不估区间。',
                  '本轮 Holm 校正未覆盖历次策略筛选，内部验证段已重复使用。B 级只允许建议观察，历史结果不能取得 S 或 A 级，也不能自动替换影子账户。'])
    return report, ledger


def publish(folder=DEFAULT):
    path = folder/'round2'/'frames.json'
    frames,audit = load_frames(path)
    old = archive()
    # Exclude capture time, reference quote and display aliases from the input fingerprint.
    assets = {s:{k:v for k,v in a.items() if k!='quote'} for s,a in frames['15m']['assets'].items()}
    proof = dict(code={name:digest(Path(__file__).with_name(name).read_bytes()) for name in CODE},
                 market=digest(encode(assets)),archive=old['sources'],missing=old['missing'],
                 version=VERSION,capital=INITIAL,caps=CAPS,seed=1202)
    uid = digest(encode(proof))
    run = folder/'round2'/'runs'/uid
    seal = run/'manifest.json'
    if seal.exists():
        record = json.loads(seal.read_bytes())
        if record['identity']!=proof:
            raise ValueError('experiment identity mismatch')
        for file in ('frames.json','report.json','ledger.json'):
            if record['hashes'][file]!=digest((run/file).read_bytes()):
                raise ValueError('archive mismatch')
        report = json.loads((run/'report.json').read_bytes())
        print('verified cached run')
    else:
        report,ledger = study(frames,audit,old)
        report['id'] = uid
        payloads = {'frames.json':path.read_bytes(),'report.json':encode(report),'ledger.json':encode(ledger)}
        for file,raw in payloads.items():
            save(run/file,raw)
        save(seal,encode(dict(identity=proof,hashes={f:digest(r) for f,r in payloads.items()})))
    save(folder/'round-two.json',encode(report))
    return report


if __name__=='__main__':
    result = publish()
    print(result['id'],result['decision'],result['grades'])
    for row in result['rows']:
        if row['test']:
            print(row['key'],row['grade'],*(round(row[k]['net'],4) for k in ('train','test','stress')),
                  row['test']['trades'],row['reason'])
