"""Offline V10 monitor. Only immutable public snapshots are mounted as inputs."""
import json
import math
import os
import shutil
import time
from pathlib import Path
from statistics import mean
from research_factors10 import events, run, STEP, DAY, SYMBOLS
from research_forward10 import STOP, analyze, digest
from plan_shadow import track

def write(path, value, frozen=False):
    raw=json.dumps(value,allow_nan=False,sort_keys=True).encode()
    path.parent.mkdir(parents=True,exist_ok=True)
    tmp=path.with_suffix('.tmp')
    tmp.write_bytes(raw)
    if frozen:
        os.link(tmp,path)
        tmp.unlink()
    else:
        tmp.replace(path)

def attribute(rows, expected, bp):
    nav=1.
    price=carry=cost=0.
    for p,f,v in rows:
        price+=nav*p
        carry+=nav*f
        cost+=nav*v*bp/10000
        nav*=1+p+f-v*bp/10000
    if not math.isclose(price+carry-cost,expected['net'],abs_tol=1e-10):
        raise ValueError('ledger')
    return dict(**expected,price=price,carry=carry,cost=cost)

def competition(folder):
    result=run(folder)
    saved=list(folder.glob('factors-*.json'))
    if len(saved)!=1:
        raise ValueError('snapshot count')
    raw=saved[0].read_bytes()
    ref=json.loads(raw)
    replay=json.loads(json.dumps(result,allow_nan=False))
    if saved[0].stem!='factors-'+digest(raw)[:16] or any(ref[k]!=v for k,v in replay.items() if k!='code'):
        raise ValueError('replay mismatch')
    assets={}
    coverage={}
    for sym in SYMBOLS:
        data=json.loads((folder/(sym+'.json')).read_bytes())
        times=[int(r['fundingTime']) for r in data['funding']]
        if not times or times[0]%(2*STEP) or times!=list(range(times[0],data['cutoff'],2*STEP)):
            raise ValueError('invalid funding calendar')
        assets[sym]=events(data,attribution=True)
        coverage[sym]=dict(count=len(data['bars']),first=int(data['bars'][0][0]),end=data['cutoff'],
            rates=len(times),state=data['metadata']['state'],minimum=data['metadata']['minSz'])
    def leg(t,k):
        if k is None:
            return (0.,0.,0.)
        return tuple(mean(x[t][k][i] for x in assets.values()) for i in range(3))
    winners=[f['winner'] for f in result['folds'] for _ in range(f['days'])]
    ranking=[]
    for k,item in enumerate([*result['controls'],result]):
        rows=[leg(result['first']+i*DAY,k if 'rule' in item else w) for i,w in enumerate(winners)]
        ranking.append(dict(rule=item.get('rule'),normal=attribute(rows,item['normal'],14),
                            stress=attribute(rows,item['stress'],28)))
    return dict(digest=digest(raw),coverage=coverage,first=result['first'],last=result['last'],
                days=result['days'],ranking=ranking,folds=result['folds'])

def signal(path,end,now):
    d=json.loads(path.read_bytes())
    if d['end']!=end or digest(d['raw'].encode())!=d['digest'] or not end<=d['received']*1000<=now:
        raise ValueError('invalid observation')
    bars=list(reversed(json.loads(d['raw'])['data']))
    a=analyze(bars,end)
    if a!=d['analysis']:
        raise ValueError('observation version mismatch')
    last=next(b for b in bars if int(b[0])==end-STEP)
    return dict(**a,close=float(last[4]),received=d['received'],source=d['digest'],
                late=d['late'] or now-end>900000,version=d['version'],end=end)

def shadow(root,sym,data):
    # No retrospective signals. Price at next open, exit three bars later, settle in arrears.
    bars={int(b[0]):float(b[1]) for b in data['bars']}
    rates={int(r['fundingTime']):float(r['realizedRate']) for r in data['funding']}
    nav=1.
    until=0
    n=pending=skipped=0
    for file in sorted((root/'signals'/sym).glob('*.json')):
        a=json.loads(file.read_bytes())
        side=a['zoneSide']
        entry=a['end']+STEP
        exit_at=entry+3*STEP
        if not side or entry<until or a['late']:
            continue
        until=exit_at
        record=root/'settled'/sym/file.name
        if not record.exists():
            if exit_at>=data['cutoff']:
                pending+=1
                continue
            dates=[t for t in range(entry+STEP,exit_at+STEP,STEP) if t%(2*STEP)==0]
            if entry not in bars or exit_at not in bars or any(t not in rates for t in dates):
                skipped+=1
                continue
            ratio=bars[exit_at]/bars[entry]
            carry=-side*.5*sum(bars[t]*rates[t] for t in dates)/bars[entry]
            write(record,dict(entry=entry,exit=exit_at,open=bars[entry],close=bars[exit_at],side=side,
                  price=side*.5*(ratio-1),carry=carry,cost=.0007*(1+ratio),source=a['source']),True)
        r=json.loads(record.read_bytes())
        if r['source']!=a['source']:
            raise ValueError('ledger mismatch')
        nav*=1+r['price']+r['carry']-r['cost']
        n+=1
    return dict(trades=n,pending=pending,gaps=skipped,net=nav-1 if n else None)

def tick(src,dest,now):
    end=now//STEP*STEP
    folder=max(p.parent for p in (src/'daily').glob('*/done') if p.parent.name.isdigit())
    cache=dest/'reports'/(folder.name+'.json')
    if not cache.exists():
        write(cache,competition(folder),True)
    report=json.loads(cache.read_bytes())
    alerts=[]
    if now-report['coverage']['BTC']['end']>DAY+3600000:
        alerts.append('DAILY')
    live={}
    paper={}
    plans={}
    archive=dest/'archive-v12.json'
    archived=json.loads(archive.read_bytes()) if archive.exists() else None
    if os.getenv("V12_ARCHIVE")=="1" and (not archived or not archived.get('plans') or not archived.get('paper')):
        raise ValueError('frozen V12 archive required')
    for sym in SYMBOLS:
        path=src/'observations'/str(end)/(sym+'.json')
        frozen=dest/'signals'/sym/(str(end)+'.json')
        if not frozen.exists() and path.is_file():
            try:
                write(frozen,signal(path,end,now),True)
            except (KeyError,ValueError,StopIteration,IndexError):
                alerts.append(sym+' INVALID')
        if frozen.exists():
            live[sym]=json.loads(frozen.read_bytes())
            if live[sym]['late']:
                alerts.append(sym+' LATE')
        elif now-end>900000:
            alerts.append(sym+' MISSING')
        if archived:
            paper[sym]=archived['paper'][sym]
            plans[sym]=archived['plans'][sym]
            continue
        data=json.loads((folder/(sym+'.json')).read_bytes())
        paper[sym]=shadow(dest,sym,data)
        try:
            plans[sym]=track(dest,sym,live.get(sym),data,now,write)
        except Exception as error:
            alerts.append(sym+' PLAN_ERROR')
            print(sym,'plan ledger paused',type(error).__name__,flush=True)
        if paper[sym]['gaps']:
            alerts.append(sym+' GAP')
    result=dict(version='10.6',archivedAt=archived['at'] if archived else None,at=now,end=end,live=live,paper=paper,plans=plans,alerts=alerts,report=report)
    write(dest/'public'/'monitor.json',result)
    return result

def main():
    import fcntl
    root=Path('/state')
    with (root/'worker.lock').open('a') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        while time.time()<STOP:
            now=int(time.time()*1000)
            try:
                if shutil.disk_usage(root).free<5*1024**3:
                    raise OSError('storage')
                r=tick(Path('/input'),root,now)
                print(r['at'],r['alerts'],flush=True)
            except Exception as exc:
                print('monitor failed',type(exc).__name__,flush=True)
                write(root/'public'/'monitor.json',dict(version='10.6',at=now,alerts=['ERROR']))
            time.sleep(60)
        # A clean exit would retrigger the container restart policy.
        while True:
            time.sleep(86400)

if __name__=='__main__':
    main()
