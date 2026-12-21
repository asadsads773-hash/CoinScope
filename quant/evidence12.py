"""Diagnostics only. No selection, allocation or order interface."""
import json
from statistics import mean

DAY = 86400000
STEP = DAY // 6


def screen(bars, fee):
    """All four 16h offsets, no winning-offset selection. Last third for internal comparison."""
    data = [[float(x) for x in b[:6]] for b in bars]
    split = len(data)*2//3
    candidates = {k: [] for k in ('trend', 'reverse', 'breakout', 'volume')}
    for i in range(30,len(data)-5):
        t,_,_,_,c,v = data[i]
        early = data[i-30][4]
        fast = data[i-6][4]
        side = 1 if c>fast>early else -1 if c<fast<early else 0
        prior = data[i-20:i]
        jump = 1 if c>max(b[2] for b in prior) else -1 if c<min(b[3] for b in prior) else 0
        boosted = side if v>mean(b[5] for b in prior) else 0
        # Signals strictly before the split must exit before the split too.
        if i<split<=i+5:
            continue
        multiple = data[i+5][1]/data[i+2][1]
        for k,sign in [('trend',side), ('reverse',-side), ('breakout',jump), ('volume',boosted)]:
            if sign:
                candidates[k].append((i>=split, int(t//STEP)%4, sign*(multiple-1), fee*(1+multiple)))
    def stats(rows):
        train=[r-2*f for later,_,r,f in rows if not later]
        test=[(phase,r-f,r-2*f) for later,phase,r,f in rows if later]
        phases=[[s for p,_,s in test if p==k] for k in range(4)]
        return dict(train=mean(train) if train else None,n=len(test),
                    normal=mean(v for _,v,_ in test) if test else None,
                    stress=mean(s for _,_,s in test) if test else None,
                    positive=sum(bool(g) and mean(g)>0 for g in phases),
                    counts=[len(g) for g in phases])
    return {k:stats(rows) for k,rows in candidates.items()}


def review(db, events, first, at, peak, fee):
    """Evaluate completeness, stress and realized trade concentration, never auto-promote."""
    open_trades={}
    closed=[]
    for e in events:
        key=e['sym']
        if e['type']=='OPEN':
            open_trades[key]=[0.,0.]
        leg=open_trades[key]
        leg[0]+=e['cash']
        if e['type']!='FUND':
            leg[1]+=e['price']*e['qty']*fee
        if e['type']=='EXIT':
            closed.append((e['at'],*open_trades.pop(key)))
    # Three contiguous elapsed-time windows, repeated assessment is descriptive only.
    window=max(1,(at-first)/3)
    folds=[[] for _ in range(3)]
    for t,p,c in closed:
        folds[min(2,int((t-first)/window))].append(p-c)
    stress=[p-c for _,p,c in closed]
    rows=db.execute('SELECT end,data FROM decisions ORDER BY end DESC LIMIT 12')
    recent=[dict(end=t,why={s:d['reason'] for s,d in json.loads(body).items()}) for t,body in rows]
    gap=db.execute('SELECT at,message FROM errors ORDER BY at DESC LIMIT 1').fetchone()
    points=db.execute('SELECT at,nav FROM ticks WHERE nav IS NOT NULL ORDER BY at DESC LIMIT 240').fetchall()[::-1]
    return dict(closed=sum(p for _,p,_ in closed), stress=sum(stress),
                exBest=sum(stress)-max(stress) if len(stress)>1 else None,
                windows=[dict(n=len(g),net=sum(g)) for g in folds],
                elapsed=(at-first)/DAY,peak=peak,recent=recent,
                lastError=gap,curve=points,automaticPromotion=False)

