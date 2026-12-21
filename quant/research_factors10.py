"""Small, deterministic cross-market factor competition. Public data only."""
from pathlib import Path
import argparse
import hashlib
import json
import math
from statistics import mean
from research_markets10 import STEP, SYMBOLS

DAY=6*STEP
# Lookback in 4H bars, signed momentum or reversal, optional volume confirmation.
FORMULAS=[(window,direction,confirm) for window in (6,30)
          for direction in (1,-1) for confirm in (False,True)]

def score(bars,i,rule):
    window,direction,confirm=rule
    c=float(bars[i][4])
    delta=math.log(c/float(bars[i-window][4]))
    if confirm and float(bars[i][5])<=mean(float(r[5]) for r in bars[i-20:i]):
        return 0
    return direction*((delta>0)-(delta<0))

def events(data, *, attribution=False):
    bars=data['bars']
    rates={int(r['fundingTime']):float(r['realizedRate']) for r in data['funding']}
    if not rates or len(rates)!=len(data['funding']):
        raise ValueError('funding incomplete')
    first=max(min(rates),data['cutoff']-90*DAY)
    for i,row in enumerate(bars):
        if int(row[0])!=data['cutoff']-(len(bars)-i)*STEP or row[8]!='1' or not all(
                float(row[k])>0 and math.isfinite(float(row[k])) for k in (1,4,5)):
            raise ValueError('bad bar')
    out={}
    for i in range(30,len(bars)-7):
        t=int(bars[i][0])+STEP
        if t%DAY or t<first:
            continue
        # Decide at 00 UTC, enter at 04, liquidate by next 00 before any reselection.
        entry=float(bars[i+2][1])
        exit_ratio=float(bars[i+7][1])/entry
        paid=sum(float(bars[j][1])/entry*rates[int(bars[j][0])]
                 for j in range(i+3,i+8) if int(bars[j][0])%(2*STEP)==0)
        if not math.isfinite(paid):
            raise ValueError('bad settlement')
        sides=[score(bars,i,rule) for rule in FORMULAS]
        if attribution:
            out[t]=[(side*.5*(exit_ratio-1),-side*.5*paid,abs(side)*.5*(1+exit_ratio)) for side in sides]
        else:
            out[t]=[(side*.5*(exit_ratio-1-paid),abs(side)*.5*(1+exit_ratio)) for side in sides]
    return out

def summary(events,bp):
    nav,peak,dd=1.,1.,0.
    for pnl,turnover in events:
        nav*=1+pnl-turnover*bp/10000
        peak=max(peak,nav)
        dd=max(dd,1-nav/peak)
    return dict(net=nav-1,drawdownAtExit=dd,activeDays=sum(x[1]>0 for x in events))

def run(folder):
    markets={}
    hashes={}
    for name in SYMBOLS:
        raw=(folder/(name+'.json')).read_bytes()
        data=json.loads(raw)
        if data['instId']!=name+'-USDT-SWAP':
            raise ValueError('wrong instrument')
        hashes[name]=hashlib.sha256(raw).hexdigest()
        markets[name]=events(data)
    dates=sorted(set.intersection(*(set(m) for m in markets.values())))
    if len(dates)<70 or any(b-a!=DAY for a,b in zip(dates,dates[1:])):
        raise ValueError('need 70 consecutive common days')
    series=[[(mean(m[t][k][0] for m in markets.values()),mean(m[t][k][1] for m in markets.values()))
             for t in dates] for k in range(len(FORMULAS))]
    # 42-day training window, one-day gap, weekly refit with a cash alternative.
    folds=[]
    selected=[]
    for i in range(43,len(dates),7):
        training=[summary(s[i-43:i-1],28)['net'] for s in series]
        winner=max(range(len(training)),key=training.__getitem__)
        if training[winner]<=0:
            winner=None
        part=series[winner][i:i+7] if winner is not None else [(0,0)]*min(7,len(dates)-i)
        selected.extend(part)
        folds.append(dict(start=dates[i],winner=winner,training=training,days=len(part),result=summary(part,14)))
    controls=[dict(rule=rule,normal=summary(s[43:],14),stress=summary(s[43:],28))
              for rule,s in zip(FORMULAS,series)]
    return dict(inputs=hashes,code=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                days=len(selected),first=dates[43],last=dates[-1],folds=folds,controls=controls,
                normal=summary(selected,14),stress=summary(selected,28),approved=False)

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('folder',type=Path)
    args=parser.parse_args()
    result=run(args.folder)
    artifact=json.dumps(result,sort_keys=True,indent=2,allow_nan=False).encode()
    path=args.folder/('factors-'+hashlib.sha256(artifact).hexdigest()[:16]+'.json')
    if not path.exists():
        with path.open('xb') as f:
            f.write(artifact)
    if path.read_bytes()!=artifact:
        raise ValueError('existing result mismatch')
    print(path,result['days'],result['normal'],result['stress'],[x['winner'] for x in result['folds']])
