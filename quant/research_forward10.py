"""Isolated observation of public OKX 4H closes. No account access or orders."""
import argparse
import hashlib
import json
import math
import os
import shutil
import subprocess
import time
from pathlib import Path

STEP = 14_400_000
STOP = 1812844800
SYMBOLS = ('BTC', 'XAU', 'QQQ')

def digest(raw):
    return hashlib.sha256(raw).hexdigest()

def ordered_sum(values):
    # Match the chart's left-to-right IEEE 754 additions, including tie breaks.
    result=0.0
    for value in values:
        result+=value
    return result

def analyze(bars, cutoff):
    rows = [r for r in bars if r[8]=='1' and int(r[0])+STEP<=cutoff][-61:]
    if len(rows)!=61:
        raise ValueError('warmup')
    for i,row in enumerate(rows):
        if int(row[0])!=cutoff-(61-i)*STEP:
            raise ValueError('gap or stale bar')
        o,h,l,c,v=map(float,row[1:6])
        if not all(math.isfinite(x) and x>0 for x in (o,h,l,c,v)) or not l<=min(o,c)<=max(o,c)<=h:
            raise ValueError('invalid OHLCV')
    prior=[tuple(map(float,r[1:6])) for r in rows[:-1]]
    atr=0
    for i in range(1,len(prior)):
        close=prior[i-1][3]
        tr=max(prior[i][1],close)-min(prior[i][2],close)
        atr=atr+tr if i<=14 else (13*atr+tr)/14
        if i==14:
            atr/=14
    if atr<=0:
        raise ValueError('flat bars')
    volume=ordered_sum(b[4] for b in prior)/60
    anchor=prior[-1][3]
    zones={}
    for side,k,name in [(1,2,'support'),(-1,1,'resistance')]:
        pivots=[i for i in range(2,58) if (anchor-prior[i][k])*side>=0
                and all((prior[i+j][k]-prior[i][k])*side>0 for j in (-2,-1,1,2))]
        best=0
        for i in pivots:
            group=[j for j in pivots if abs(prior[i][k]-prior[j][k])<=.35*atr]
            if len(group)<2:
                continue
            center=ordered_sum(prior[j][k] for j in group)/len(group)
            score=ordered_sum(min(2,prior[j][4]/volume)*(1+j/60) for j in group)/(1+abs(center-anchor)/atr)
            if score>best:
                best=score
                zones[name]=center
    base={'support':min(b[2] for b in prior[-20:]),'resistance':max(b[1] for b in prior[-20:])}
    def direction(pair):
        s=pair.get('support',-math.inf)+.175*atr
        r=pair.get('resistance',math.inf)-.175*atr
        if s>=r:
            return 0
        if l<=s<c and c>o:
            return 1
        if c<r<=h and c<o:
            return -1
        return 0
    return dict(base=base,zones=zones,atr=atr,baseSide=direction(base),zoneSide=direction(zones))

def observe(root, proxy, now):
    end=int(now*1000)//STEP*STEP
    version=digest(Path(__file__).read_bytes())
    folder=root/str(end)
    folder.mkdir(parents=True,exist_ok=True)
    for sym in SYMBOLS:
        dest=folder/(sym+'.json')
        if dest.exists():
            record=json.loads(dest.read_bytes())
            if digest(record['raw'].encode())!=record['digest'] or record['end']!=end:
                raise ValueError('snapshot mismatch')
            continue
        if time.time()>=STOP or shutil.disk_usage(root).free<5*1024**3:
            raise RuntimeError('budget')
        url='https://www.okx.com/api/v5/market/candles?instId='+sym+'-USDT-SWAP&bar=4H&limit=65'
        raw=subprocess.check_output(['curl','-fsS','--max-time','10','--retry','2','--proxy',proxy,url])
        received=time.time()
        payload=json.loads(raw)
        if payload['code']!='0' or int(received*1000)//STEP*STEP!=end:
            raise ValueError('source or time boundary')
        analysis=analyze(list(reversed(payload['data'])),end)
        data=dict(url=url,received=received,end=end,version=version,digest=digest(raw),
                  raw=raw.decode(),analysis=analysis,late=received-end/1000>900)
        tmp=dest.with_suffix('.tmp')
        tmp.write_text(json.dumps(data,allow_nan=False))
        os.link(tmp,dest)
        tmp.unlink()
        print(sym,end,analysis['zoneSide'],flush=True)

if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('--proxy',required=True)
    p.add_argument('--out',type=Path,required=True)
    args=p.parse_args()
    if time.time()<STOP:
        os.umask(0o077)
        observe(args.out,args.proxy,time.time())
