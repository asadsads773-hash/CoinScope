"""Retired V12 ledger helpers for historical replays and offline tests only."""
import hashlib
import json
import math
import os
import shutil
import sqlite3
import statistics
import time
import urllib.parse
import urllib.request
from pathlib import Path

from research_forward10 import analyze, STEP, STOP
from evidence12 import review, screen
from functools import lru_cache

ASSETS = ('BTC', 'XAU', 'QQQ', 'SPY')
DAY = 86400000
HOUR = 3600000
FEE = .0014
INITIAL = 200.
VERSION = 'V12-shadow-1'
PREVIOUS = 'fc64d9f15096b7d886bef2479495f6b673437daea4169cc771d125609d7cc78c'
CODE = hashlib.sha256(b''.join(Path(__file__).with_name(f).read_bytes()
    for f in ('unified12.py','research_forward10.py','evidence12.py','reconcile12.py'))).hexdigest()
ROOT = Path('/ledger')


def encode(x):
    return json.dumps(x, sort_keys=True, allow_nan=False, separators=(',', ':'))


def check(condition, reason):
    if not condition:
        raise ValueError(reason)


def now():
    return int(time.time()*1000)


def public(endpoint, symbol, **params):
    inst = symbol+'-USDT-SWAP'
    url = 'https://www.okx.com/api/v5/'+endpoint+'?'+urllib.parse.urlencode(dict(instId=inst, **params))
    request=urllib.request.Request(url,headers={'User-Agent':'CoinScope/12'})
    with urllib.request.urlopen(request, timeout=7) as r:
        payload = json.load(r)
    check(payload['code']=='0' and payload['data'], 'public data')
    return payload['data']


def number(x):
    v = float(x)
    check(math.isfinite(v) and v>0, 'invalid price/size')
    return v


def closed(rows, end, step, minimum):
    bars = sorted([r for r in rows if r[8]=='1' and int(r[0])+step<=end],key=lambda r:int(r[0]))
    check(len(bars)>=minimum, 'short history')
    for i,b in enumerate(bars):
        o,h,l,c = map(number,b[1:5])
        check(l<=min(o,c)<=max(o,c)<=h and int(b[0])==end-(len(bars)-i)*step,'gap')
    return bars


def trend(bars, n):
    diff = float(bars[-1][4])-float(bars[-1-n][4])
    return 1 if diff>0 else -1 if diff<0 else 0


def study(raw, end):
    bars = closed(raw['4H'],end,STEP,120)
    def signal(i):
        price = float(bars[i][4])
        fast = float(bars[i-6][4])
        slow = float(bars[i-30][4])
        return 1 if price>fast>slow else -1 if price<fast<slow else 0
    # Non-overlapping 12h price proxy, delayed one full bar, no optimization.
    samples = []
    for i in range(30,len(bars)-5,4):
        side = signal(i)
        if side:
            samples.append(side*(float(bars[i+5][1])/float(bars[i+2][1])-1))
    mu = statistics.mean(samples) if samples else 0
    se = statistics.stdev(samples)/math.sqrt(len(samples)) if len(samples)>1 else None
    a = analyze(bars,end)
    side = signal(-1)
    c = float(bars[-1][4])
    contexts = {}
    for key,step,offset,n in [('15m',900000,0,4),('1H',HOUR,0,4),('1D',DAY,-8*HOUR,5),('1W',7*DAY,4*DAY-8*HOUR,3)]:
        cut = (end-offset)//step*step+offset
        contexts[key] = trend(closed(raw[key],cut,step,n+1),n)
    return dict(end=end,side=side,zone=a['zoneSide'],atr=a['atr']/c,close=c,
                context=contexts,n=len(samples),mean=mu,se=se,stress=mu-4*FEE)


def fetch_study(sym,end):
    raw={bar:public('market/candles',sym,bar=bar,limit=300 if bar=='4H' else 20)
         for bar in ['4H','15m','1H','1D','1W']}
    meta=public('public/instruments',sym,instType='SWAP')[0]
    check(meta['state']=='live' and meta['ctType']=='linear' and meta['ctValCcy']==sym and
          meta['instId']==sym+'-USDT-SWAP' and meta['settleCcy']=='USDT','contract')
    row=study(raw,end)
    row.update(unit=number(meta['ctVal']),lot=number(meta['lotSz']),minimum=number(meta['minSz']))
    return row,dict(raw=raw,meta=meta)


def quote(sym):
    b=public('market/books',sym,sz=1)[0]
    bid,bids=map(number,b['bids'][0][:2])
    ask,asks=map(number,b['asks'][0][:2])
    check(ask>=bid, 'crossed book')
    return dict(ts=int(b['ts']),bid=bid,ask=ask,bids=bids,asks=asks)


def opportunity(d,q):
    side=d['side']
    spread=q['ask']/q['bid']-1
    if not side or d['zone']==-side:
        return '趋势分歧或反向触区'
    if any(s!=side for s in d['context'].values()):
        return '多周期未确认'
    if spread>.001:
        return '价差超过 10 bp'
    if d['n']<20 or d['se'] is None or d['stress']-d['se']<=spread+.001:
        return '历史价格优势不足或样本不足'
    return ''


def size(d,q,capital,remaining):
    side=d['side']
    price=q['ask' if side>0 else 'bid']
    distance=max(.005,1.5*d['atr'])
    budget=min(1.,capital*.005)
    cap=min(remaining,capital*.25,budget/(distance+2*FEE+.002))
    lots=math.floor(cap/(price*d['unit']*d['lot']))
    contracts=lots*d['lot']
    if contracts<d['minimum'] or contracts>q['asks' if side>0 else 'bids']*.1:
        return None
    qty=contracts*d['unit']
    return dict(side=side,contracts=contracts,qty=qty,price=price,stop=price*(1-side*distance),
                risk=price*qty*(distance+2*FEE+.002))


def book(events):
    positions={}
    realized=fees=carry=0.
    for e in events:
        sym=e['sym']
        if e['type']=='OPEN':
            check(sym not in positions,'duplicate position')
            positions[sym]=e
        elif e['type']=='EXIT':
            p=positions.pop(sym)
            check(p['qty']==e['qty'] and p['side']==e['side'],'close mismatch')
            realized+=p['side']*p['qty']*(e['price']-p['price'])
        elif e['type']=='FUND':
            check(sym in positions,'fund mismatch')
            carry+=e['cash']
            continue
        else:
            raise ValueError('event')
        fees+=e['price']*e['qty']*FEE
    check(abs(sum(e['cash'] for e in events)-(realized+carry-fees))<1e-7,'cash mismatch')
    return positions,realized,fees,carry


def metrics(events,quotes):
    positions,realized,fees,carry=book(events)
    unreal=gross=risk=0.
    for s,p in positions.items():
        mark=quotes[s]['bid' if p['side']>0 else 'ask']
        unreal+=p['side']*p['qty']*(mark-p['price'])
        gross+=p['qty']*mark
        risk+=p['risk']
    nav=INITIAL+realized-fees+carry+unreal-gross*FEE
    return dict(nav=nav,net=nav-INITIAL,realized=realized,fees=fees,funding=carry,
                floating=unreal,exitReserve=gross*FEE,gross=gross,risk=risk,positions=positions)


def limits(nav,peak,day,week):
    dd=(peak-nav)/peak
    return (dd>=.08 or day-nav>=3 or week-nav>=6),(.5 if dd>=.05 else 1.)


def advance(events,data,quotes,t,peak,day,week,allow,history):
    positions=book(events)[0]
    partial=[]
    for s,p in positions.items():
        settle(events,s,p,quotes[s],t,history[s],partial)
    return allocate(events,positions,data,quotes,t,peak,day,week,allow and not partial)


def settle(events,s,p,q,t,history,partial):
    check(0<=t-q['ts']<=30000,'stale position')
    for r in history:
        ts=int(r['fundingTime'])
        if not p['at']<ts<=t or any(e['type']=='FUND' and e['sym']==s and e['at']==ts for e in events):
            continue
        # Approximation: realized exchange rate applied to entry notional.
        rate=float(r['realizedRate'])
        events.append(dict(type='FUND',sym=s,at=ts,cash=-rate*p['side']*p['qty']*p['price'],rate=rate))
    price=q['bid' if p['side']>0 else 'ask']
    if p['side']*(price-p['stop'])<=0 or t>=p['at']+3*STEP:
        if q['bids' if p['side']>0 else 'asks']<p['contracts']:
            partial.append(s+' 退出深度不足')
            return
        cash=(price-p['price'])*p['qty']*p['side']-price*p['qty']*FEE
        events.append(dict(type='EXIT',sym=s,at=t,side=p['side'],price=price,qty=p['qty'],cash=cash))


def allocate(events,positions,data,quotes,t,peak,day,week,allow):
    m=metrics(events,quotes)
    for s in sorted(data,key=lambda s:-data[s]['stress']):
        d=data[s]
        q=quotes[s]
        blocked,factor=limits(m['nav'],peak,day,week)
        reason=opportunity(d,q)
        if s in positions:
            reason='已有持仓或本轮已退出'
        elif not allow or blocked:
            reason='禁止新增风险'
        elif s in ('SPY','QQQ') and {'SPY','QQQ'} & m['positions'].keys():
            reason='美股相关敞口已占用'
        elif not 0<=t-q['ts']<=30000:
            reason='盘口过期'
        if not reason:
            capital=min(INITIAL,m['nav'])*factor
            p=size(d,q,capital,.7*capital-m['gross'])
            if not p or m['risk']+p['risk']>4*factor:
                reason='资金、深度或合约步长限制'
            else:
                events.append(dict(type='OPEN',at=t,sym=s,**p,cash=-p['qty']*p['price']*FEE))
                m=metrics(events,quotes)
        d['reason']=reason or '已影子开仓'
    return m



def connect(path, *, upgrade=False):
    existing=str(path)!=':memory:' and Path(path).exists()
    db=sqlite3.connect(path)
    if existing:
        try:
            original=db.execute('SELECT code FROM freeze WHERE id=1').fetchone()
            check(original in [(PREVIOUS,),(CODE,)],'unknown ledger')
            if original==(PREVIOUS,):
                if not db.execute("SELECT 1 FROM sqlite_master WHERE name='upgrades'").fetchone():
                    check(upgrade,'explicit upgrade required')
                    audit(db)
                    check(not book(replay(db))[0],'upgrade requires flat account')
                    last=db.execute('SELECT at,digest FROM ticks ORDER BY at DESC LIMIT 1').fetchone()
                    check(last is not None,'missing lineage')
                    with db:
                        db.execute('BEGIN IMMEDIATE')
                        db.execute('CREATE TABLE upgrades(code TEXT PRIMARY KEY, boundary INTEGER, digest TEXT)')
                        db.execute('INSERT INTO upgrades VALUES(?,?,?)',(CODE,*last))
                row=db.execute('SELECT boundary,digest FROM upgrades WHERE code=?',(CODE,)).fetchone()
                check(row and db.execute('SELECT 1 FROM ticks WHERE at=? AND digest=?',row).fetchone(),'lineage mismatch')
            return db
        except Exception:
            db.close()
            raise
    db.executescript("""
        CREATE TABLE IF NOT EXISTS evidence(end INTEGER, sym TEXT, study TEXT, raw TEXT, received INTEGER, PRIMARY KEY(end,sym));
        CREATE TABLE IF NOT EXISTS ticks(at INTEGER PRIMARY KEY, nav REAL, payload TEXT, prev TEXT, digest TEXT);
        CREATE TABLE IF NOT EXISTS decisions(end INTEGER PRIMARY KEY, data TEXT);
        CREATE TABLE IF NOT EXISTS events(seq INTEGER PRIMARY KEY, data TEXT);
        CREATE TABLE IF NOT EXISTS daily(day INTEGER PRIMARY KEY, nav REAL, pnl REAL);
        CREATE TABLE IF NOT EXISTS errors(at INTEGER PRIMARY KEY, message TEXT);
        CREATE TABLE IF NOT EXISTS freeze(id INTEGER PRIMARY KEY, code TEXT);
    """)
    db.execute('INSERT OR IGNORE INTO freeze VALUES(1,?)',(CODE,))
    db.commit()
    check(db.execute('SELECT code FROM freeze WHERE id=1').fetchone()==(CODE,),'version mismatch')
    return db


def replay(db):
    return [json.loads(r[0]) for r in db.execute('SELECT data FROM events ORDER BY seq')]


def audit(db):
    check(db.execute('PRAGMA integrity_check').fetchone()==('ok',),'integrity')
    prev=''
    events=[]
    for t,nav,payload,parent,digest in db.execute('SELECT * FROM ticks ORDER BY at'):
        check(prev==parent and digest==hashlib.sha256((parent+payload).encode()).hexdigest(),'hash chain')
        row=json.loads(payload)
        events.extend(row['entries'])
        check(row['at']==t,'timestamp')
        if row.get('partial'):
            check(nav is None and not any(e['type']=='OPEN' for e in row['entries']),'partial tick')
        else:
            check(nav is not None and abs(metrics(events,row['quotes'])['nav']-nav)<1e-7,'equity')
        prev=digest
    check(events==replay(db),'event mismatch')
    return len(events)


@lru_cache(maxsize=8)
def compare(raw,end):
    return screen(closed(json.loads(raw)['raw']['4H'],end,STEP,120),FEE)


def rates(sym,p):
    raw=public('public/funding-rate-history',sym,limit=48)
    times=sorted(int(r['fundingTime']) for r in raw)
    check(times and len(set(times))==len(times) and 0<=now()-times[-1]<=8*HOUR+60000
          and times[0]<=p['at'] and all(b-a<=8*HOUR for a,b in zip(times,times[1:]) if b>p['at']), 'funding gap')
    result=[]
    for r in raw:
        if int(r['fundingTime'])>p['at']:
            check(math.isfinite(float(r['realizedRate'])),'invalid settlement')
            result.append(r)
    return sorted(result,key=lambda r:int(r['fundingTime']))


def safe_error(exc):
    if isinstance(exc,urllib.error.HTTPError):
        return 'HTTP '+str(exc.code)
    return str(exc)[:100] if type(exc) is ValueError else type(exc).__name__


def run(db,active):
    end=now()//STEP*STEP
    events=replay(db)
    count=len(events)
    positions=book(events)[0]
    rows,history,quotes,screens={},{},{},{}
    partial=[]
    # A broken market cannot prevent an independently priced exit on another leg.
    for s in ASSETS:
        old=db.execute('SELECT study,raw FROM evidence WHERE end=? AND sym=?',(end,s)).fetchone()
        if old:
            stored,encoded=old
            d=json.loads(stored)
            check(d['hash']==hashlib.sha256(encoded.encode()).hexdigest(),'evidence hash')
        else:
            try:
                d,raw=fetch_study(s,end)
            except (ValueError,OSError,KeyError,TypeError,IndexError) as exc:
                partial.append(s+' K线 '+safe_error(exc))
                break
            d=d.copy()
            encoded=encode(raw)
            d['hash']=hashlib.sha256(encoded.encode()).hexdigest()
            with db:
                db.execute('INSERT INTO evidence VALUES(?,?,?,?,?)',(end,s,encode(d),encoded,now()))
        rows[s]=d
        if 'end' in d:
            screens[s]=compare(encoded,end)
    for s,p in positions.items():
        try:
            history[s]=rates(s,p)
        except (ValueError,OSError,KeyError,TypeError,IndexError) as exc:
            partial.append(s+' 资金费 '+safe_error(exc))
    for s in sorted(ASSETS,key=lambda s:s in positions):
        if partial and s not in positions:
            continue
        try:
            quotes[s]=quote(s)
        except (ValueError,OSError,KeyError,TypeError,IndexError) as exc:
            partial.append(s+' 盘口 '+safe_error(exc))
    t=now()
    check(t<STOP*1000 and t//STEP*STEP==end,'clock boundary')
    for s,q in list(quotes.items()):
        if not 0<=t-q['ts']<=30000:
            partial.append(s+' 盘口过期')
            del quotes[s]
    day=(t+8*HOUR)//DAY
    monday=day-(day-4)%7
    def prior(d):
        r=db.execute('SELECT nav FROM ticks WHERE at<? AND nav IS NOT NULL ORDER BY at DESC LIMIT 1',(d*DAY-8*HOUR,)).fetchone()
        return r[0] if r else INITIAL
    start,week=prior(day),prior(monday)
    last=db.execute('SELECT at,digest FROM ticks ORDER BY at DESC LIMIT 1').fetchone()
    good=db.execute('SELECT at FROM ticks WHERE nav IS NOT NULL ORDER BY at DESC LIMIT 1').fetchone()
    check(not last or t>last[0],'clock')
    peak=max(INITIAL,db.execute('SELECT max(nav) FROM ticks').fetchone()[0] or 0)
    old=db.execute('SELECT data FROM decisions WHERE end=?',(end,)).fetchone()
    late=t-end>900000
    allowed=active and not old and not late and not (ROOT/'PAUSE').exists() and t<STOP*1000-4*STEP
    if last and (not good or t-good[0]>300000):
        allowed=False
    for s,p in positions.items():
        if s in quotes and s in history:
            settle(events,s,p,quotes[s],t,history[s],partial)
        else:
            history.pop(s,None)
    decision=None
    nav=None
    if not partial:
        m=allocate(events,positions,rows,quotes,t,peak,start,week,allowed)
        if old:
            rows=json.loads(old[0])
        elif late or not active:
            for row in rows.values():
                row['reason']='错过收盘窗口，未补单' if late else '只读演练'
        decision=None if old else rows
        nav=m['nav']
        dd=max(0,(peak-nav)/peak)
        if active and dd>=.08:
            (ROOT/'PAUSE').touch()
    prev=last[1] if last else ''
    payload=encode(dict(at=t,quotes=quotes,entries=events[count:],history=history,decision=decision,partial=partial,code=CODE))
    digest=hashlib.sha256((prev+payload).encode()).hexdigest()
    with db:
        if decision:
            db.execute('INSERT INTO decisions VALUES(?,?)',(end,encode(rows)))
        for e in events[count:]:
            db.execute('INSERT INTO events(data) VALUES(?)',(encode(e),))
        db.execute('INSERT INTO ticks VALUES(?,?,?,?,?)',(t,nav,payload,prev,digest))
        if partial:
            db.execute('INSERT INTO errors VALUES(?,?)',(t,' / '.join(partial)))
        else:
            if good and good[0]<day*DAY-8*HOUR and good[0]>=(day-1)*DAY-8*HOUR:
                db.execute('INSERT OR IGNORE INTO daily VALUES(?,?,?)',(day-1,start,start-prior(day-1)))
            check(abs(metrics(replay(db),quotes)['nav']-nav)<1e-7,'reconcile')
    if partial:
        return dict(version=VERSION,revision=2,code=CODE,at=t,active=active,error=' / '.join(partial),paused=True)
    first=db.execute('SELECT min(at) FROM ticks').fetchone()[0]
    elapsed=(t-first)/DAY
    high=max(nav,peak)
    maxdd=db.execute('SELECT max((hi-nav)/hi) FROM (SELECT nav,max(?,max(nav) OVER (ORDER BY at)) AS hi FROM ticks WHERE nav IS NOT NULL)',(INITIAL,)).fetchone()[0]
    return dict(first=first,capitalCosts={str(r):m['net']-INITIAL*r/100*elapsed/365 for r in (0,3,5,8)},
                version=VERSION,revision=2,code=CODE,active=active,at=t,end=end,rows=rows,quotes=quotes,**m,
                review=review(db,events,first,t,high,FEE),screens=screens,maxDrawdown=maxdd,alerts=[],
                today=nav-start,drawdown=dd,paused=(ROOT/'PAUSE').exists() or limits(nav,peak,start,week)[0] or t>=STOP*1000-4*STEP,
                trades=sum(e['type']=='EXIT' for e in events),events=events[-20:],digest=digest,
                gaps=db.execute('SELECT count(*) FROM errors').fetchone()[0],
                days=db.execute('SELECT day,nav,pnl FROM daily ORDER BY day DESC LIMIT 30').fetchall())

def publish(d):
    path=ROOT/'public'/'unified.json'
    tmp=path.with_suffix('.tmp')
    tmp.write_text(encode(d),encoding='utf8')
    tmp.replace(path)


def snapshot(db,path,day):
    """Keep two alternating verified daily copies plus an immutable monthly copy."""
    from reconcile12 import reconcile
    folder=path.parent/'backup'
    folder.mkdir(exist_ok=True)
    marker=folder/(path.stem+'.day')
    target=folder/f'{path.stem}-daily-{day%2}.sqlite'
    if marker.exists() and marker.read_text().strip()==str(day) and target.exists():
        return
    month=folder/(path.stem+time.strftime('-month-%Y%m.sqlite',time.gmtime(day*86400)))
    tmp=target.with_suffix('.tmp')
    check(sum(p.stat().st_size for p in folder.glob('*.sqlite'))+path.stat().st_size<8*1024**3,'backup budget')
    copy=sqlite3.connect(tmp)
    try:
        db.backup(copy)
        check(copy.execute('PRAGMA integrity_check').fetchone()==('ok',),'backup integrity')
        reconcile(copy)
    finally:
        copy.close()
    tmp.replace(target)
    if not month.exists():
        os.link(target,month)
    marker.write_text(str(day))


if __name__=='__main__':
    raise SystemExit('This account was retired. Only historical replay helpers remain available.')
