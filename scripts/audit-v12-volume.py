"""Falsification only. Keep the actual V12 shadow untouched."""
import hashlib
import json
import math
import sys
from pathlib import Path
from statistics import mean

sys.path.insert(0, 'quant')
from unified12 import closed, STEP, FEE, ASSETS, check
from evidence12 import screen

# Freeze the first four-market screen assessed at 2026-12-15 08 UTC.
END = 1797321600000
source = Path("output/v12/4h.json")
raw = json.loads(source.read_bytes())
hashes = {}
def fingerprint(path):
    hashes[path.as_posix()] = hashlib.sha256(path.read_bytes()).hexdigest()

fingerprint(source)
for name in ('scripts/audit-v12-volume.py', 'quant/evidence12.py', 'quant/unified12.py'):
    fingerprint(Path(name))


def records(bars, start, end, rates=None):
    result=[]
    for i in range(max(30,start),end-5):
        t=int(bars[i][0])
        c,fast,slow=(float(bars[j][4]) for j in (i,i-6,i-30))
        side=1 if c>fast>slow else -1 if c<fast<slow else 0
        if not side:
            continue
        volume=float(bars[i][5])>mean(float(r[5]) for r in bars[i-20:i])
        entry=float(bars[i+2][1])
        exit_price=float(bars[i+5][1])
        carry=0.
        for j in range(i+3,i+6):
            at=int(bars[j][0])
            if rates is not None and at%(2*STEP)==0:
                carry-=side*float(bars[j][1])*rates[at]/entry
        # Entry exactly on a settlement boundary occurs after payment.
        gross=side*(exit_price/entry-1)
        fees=FEE*(1+exit_price/entry)
        result.append(dict(at=t,phase=t//STEP%4,side=side,volume=volume,gross=gross,
                           carry=carry,fees=fees,normal=gross+carry-fees,stress=gross+carry-2*fees))
    return result


def describe(rows):
    def avg(rs):
        return mean(r['stress'] for r in rs) if rs else None
    ranked=sorted(rows,key=lambda r:-r['stress'])
    if not rows:
        return dict(n=0)
    # Remove the best event and all entries sharing any of its three return bars.
    best=ranked[0]['at']
    return dict(n=len(rows),gross=mean(r['gross'] for r in rows),normal=mean(r['normal'] for r in rows),
                stress=avg(rows),phase=[avg([r for r in rows if r['phase']==j]) for j in range(4)],
                withoutBest=avg(ranked[1:]),withoutBest3=avg(ranked[3:]),bestStart=best,
                withoutBestInterval=avg([r for r in rows if abs(r['at']-best)>=3*STEP]),
                longs=avg([r for r in rows if r['side']==1]),shorts=avg([r for r in rows if r['side']==-1]))


def split(events):
    return {k:describe([r for r in events if k=='trend' or r['volume']==(k=='volume')])
            for k in ('trend','volume','ordinary')}


results={}
for sym in ASSETS:
    bars=closed(raw[sym],END,STEP,120)
    late=records(bars,len(bars)*2//3,len(bars))
    recent=split(late)
    ref=screen(bars,FEE)['volume']
    check(abs(recent['volume']['stress']-ref['stress'])<1e-10,'screen mismatch')
    report=dict(recent=recent,earlier=None)
    results[sym]=report
    path=Path('output/v10/okx')/(sym+'.json')
    if not path.exists():
        continue
    fingerprint(path)
    archive=json.loads(path.read_bytes())
    all_bars=closed(archive['bars'],archive['cutoff'],STEP,300)
    prior=[b for b in all_bars if int(b[0])<int(bars[0][0])]
    overlap={int(b[0]):b for b in bars}
    check(all(b[1:6]==overlap[int(b[0])][1:6] for b in all_bars if int(b[0]) in overlap),'revised bars')
    rates={int(x['fundingTime']):float(x['realizedRate']) for x in archive['funding']}
    check(len(rates)==len(archive['funding']) and all(math.isfinite(x) for x in rates.values()),'bad funding')
    start=next(i for i,r in enumerate(prior) if int(r[0])>=min(rates))
    report.update(earlier=split(records(prior,start,len(prior),rates)),
                  earlierWithoutFunding=split(records(prior,start,len(prior))),
                  first=int(prior[start][0]),last=int(prior[-1][0]))
doc=dict(hashes=hashes,end=END,results=results,approved=False,overlapping=True,
         note='Earlier includes settled funding rates with 4H opens as price proxy. Recent excludes funding. Neither has order books.')
out=json.dumps(doc,sort_keys=True,allow_nan=False,indent=2).encode()
file=source.parent/('volume-'+hashlib.sha256(out).hexdigest()[:16]+'.json')
if not file.exists():
    with file.open('xb') as f:
        f.write(out)
check(file.read_bytes()==out,'result collision')
print(file)
for k,d in results.items():
    print(k,'volume',d['recent']['volume'],'earlier',d['earlier'] and d['earlier']['volume'])
