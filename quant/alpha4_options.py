"""Coin-settled options. Trades are references, never reconstructed quotes."""
from datetime import datetime,timezone
import csv,json,math
from alpha4_fetch import ROOT,HIST

SIZE = .1
MONTHS="JAN FEB MAR APR MAY JUN JUL AUG SEP OCT NOV DEC".split()


def parse(name):
    _,d,k,side=name.split("-")
    expiry=datetime(2000+int(d[-2:]),MONTHS.index(d[-5:-2])+1,int(d[:-5]),8,tzinfo=timezone.utc)
    return expiry,float(k),side


def payoff(k,side,s):
    return max(0,(s-k)*(1 if side=="C" else -1))/s


def premium(px,buy):
    moved=px+(1 if buy else -1)*max(px*.05,.0005)
    if moved<=0:
        raise ValueError("nonpositive sale")
    return (-1 if buy else 1)*moved-min(.0003,.125*moved)


def settled(legs,s):
    net=0
    for k,side,qty,p in legs:
        value=payoff(k,side,s)
        net+=abs(qty)*(premium(p,qty>0)+math.copysign(value,qty)-min(.00015,.125*value))
    return net


def save(name,rows):
    if not rows:
        return
    with (ROOT/name).open("w",newline="") as f:
        w=csv.DictWriter(f,fieldnames=list(dict.fromkeys(k for row in rows for k in row)))
        w.writeheader()
        w.writerows(rows)


def study():
    prices=json.loads((HIST/"delivery.json").read_text())
    results=[]
    for p in sorted(HIST.glob("*.prints")):
        month=p.stem
        t=datetime.fromisoformat(month+"-01T00:00:00+00:00")
        start=t.timestamp()*1000
        raw=json.loads(p.read_bytes())["result"]
        row=dict(month=month,n=len(raw["trades"]),truncated=raw["has_more"],reason="no data")
        results.append(row)
        prints=[]
        for r in raw["trades"]:
            if r.get("block_trade_id") or r.get("combo_id") or r.get("combo_trade_id") or r["amount"]<SIZE:
                continue
            exp,k,side=parse(r["instrument_name"])
            minute=(r["timestamp"]-start)/60000
            if exp.month==t.month and 14<=(exp-t).days<=31:
                prints.append((exp,k,side,minute,r))
        first=[x for x in prints if x[3]<5]
        if not first:
            row["reason"]="no early expiry" if row["n"] else "empty response"
            continue
        exp=min((x[0] for x in first),key=lambda d:abs((d-t).total_seconds()/86400-30))
        early=[x for x in first if x[0]==exp]
        s=early[-1][-1]["index_price"]
        k=min([x[1] for x in early],key=lambda v:abs(v-s))
        delivery=prices[exp.date().isoformat()]
        row.update(expiry=str(exp.date()),index=s,strike=k,delivery=delivery)
        pairs=[(a,b) for a in early for b in early if a[2]=="P" and b[2]=="C"
               and .85<=a[1]/s<=.97 and 1.03<=b[1]/s<=1.15 and abs(a[1]+b[1]-2*s)<=.03*s]
        if pairs:
            a,b=min(pairs,key=lambda z:abs(z[0][1]+z[1][1]-2*s))
            row["skew"]=a[-1]["iv"]-b[-1]["iv"]
        hits={}
        for e,strike,side,minute,r in prints:
            if e==exp and strike==k and 5<=minute<30:
                hits.setdefault(side,r)
        for side,r in hits.items():
            row[side+"price"]=r["price"]
            row[side+"at"]=r["timestamp"]
            row[side+"trade"]=r["trade_id"]
        if len(hits)!=2:
            row["reason"]="incomplete pair"
            continue
        if abs(row["Cat"]-row["Pat"])>900000:
            row["reason"]="leg delay"
            continue
        row["reason"]="reference"
        for label,q in [("long",SIZE),("short",-SIZE)]:
            legs=[(k,side,q,r["price"]) for side,r in hits.items()]
            row[label+"BTC"]=settled(legs,delivery)
            row[label+"USD"]=row[label+"BTC"]*delivery
    save("prints.csv",results)


if __name__=="__main__":
    study()
