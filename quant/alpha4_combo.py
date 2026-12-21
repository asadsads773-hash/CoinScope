"""Official group IDs only. Trade direction is taker. Counterfactual hold to expiry."""
from collections import defaultdict
import json,math
import pandas as pd
from alpha4_options import ROOT,HIST,parse,payoff,save
from alpha_panel import market

N=lambda x: .5*math.erfc(-x/math.sqrt(2))
MODES=("off","1h","6h","24h","band","adaptive","cost")


def bs(s,k,cp,iv,years):
    x=iv*math.sqrt(years)
    a=math.log(s/k)/x+x/2
    sign=1 if cp=="C" else -1
    return sign*(s*N(sign*a)-k*N(sign*(a-x))),sign*N(sign*a)


def groups():
    buckets=defaultdict(list)
    for file in sorted(HIST.glob("*.prints")):
        for r in json.loads(file.read_bytes())["result"]["trades"]:
            if r.get("combo_trade_id"):
                buckets[r["combo_trade_id"]].append(r)
    for key,rows in buckets.items():
        expected=3 if rows[0]["combo_id"].split("-")[1] in ("CBUT","PLAD") else 2
        if len(rows)!=expected or len({r["instrument_name"] for r in rows})!=expected:
            raise ValueError(key)
        if len({r["combo_id"] for r in rows})!=1 or max(r["timestamp"] for r in rows)-min(r["timestamp"] for r in rows)>1:
            raise ValueError(key)
        yield key,rows


def replay(key,rows,m,delivery,mode):
    scale=.1/min(r["amount"] for r in rows)
    legs=[]
    cash=fees=0.
    for r in rows:
        expiry,k,cp=parse(r["instrument_name"])
        q=r["amount"]*scale*(1 if r["direction"]=="buy" else -1)
        legs.append((pd.Timestamp(expiry).tz_localize(None),k,cp,q,r["iv"]/100))
        entry=min(.0003,.125*r["price"])*abs(q)
        cash-=q*r["price"]+entry
        fees+=entry
    start=pd.Timestamp(max(r["timestamp"] for r in rows),unit="ms").ceil("h")
    end=max(x[0] for x in legs)
    grid=pd.date_range(start,end,freq="h")
    hedge=realized=turnover=carry=comm=0.
    path=[]
    for i,t in enumerate(grid):
        price=m.at[t,"open"]
        if i:
            realized+=hedge*(price-prev)
            carry-=hedge*(m.at[t,"paid"]-m.at[t-pd.Timedelta(hours=1),"paid"])
        # Prior 15m open is observable before current hedge.
        ref=m.at[t-pd.Timedelta(minutes=15),"open"]
        delta=value=0.
        known_cash=cash
        for expiry,k,cp,q,iv in legs:
            if expiry==t:
                intrinsic=payoff(k,cp,delivery[str(t.date())])
                charge=min(.00015,.125*intrinsic)*abs(q)
                cash+=q*intrinsic-charge
                fees+=charge
            elif expiry>t:
                v,d=bs(ref,k,cp,iv,(expiry-t).total_seconds()/31536000)
                value+=q*v
                delta+=q*d
        change=-(known_cash+delta)-hedge
        if t==end:
            change=-hedge
        elif mode=="off":
            change=0
        elif mode.endswith("h"):
            if i%int(mode[:-1]):
                change=0
        else:
            vol=max(.1,m.at[t,"vol"])
            limit={"band":.02,"adaptive":.02*.6/vol,"cost":.0014*.1*math.sqrt(8760)/vol}[mode]
            if abs(change)<limit:
                change=0
        turnover+=abs(change)*price
        comm+=abs(change)*price*.0014
        hedge+=change
        prev=price
        pnl=realized+carry-comm
        path.append(dict(id=key,mode=mode,time=t,spotProxy=price,cashBTC=cash,markModelUSD=value,
                         residual=delta+cash+hedge,hedgeBTC=hedge,hedgePnl=pnl,fees=comm,carry=carry,
                         equityProxy=cash*price+value+pnl))
    amount=delivery[str(end.date())]*cash
    return dict(id=key,combo=rows[0]["combo_id"],mode=mode,nHours=len(grid)-1,
                sourceIds=" ".join(r["trade_id"] for r in rows),optionBTC=cash,optionUSD=amount,
                optionFeesBTC=fees,hedgeGross=realized,hedgeCost=comm,funding=carry,
                netUSD=amount+pnl,turnover=turnover,peakExposure=max(abs(r["hedgeBTC"])*r["spotProxy"] for r in path)),path


if __name__=="__main__":
    m=market("BTCUSDT")[0]
    m["vol"]=m.open.pct_change().rolling(96).std().shift(1)*math.sqrt(365*96)
    delivery=json.loads((HIST/"delivery.json").read_text())
    result,history=[],[]
    for key,rows in groups():
        for mode in MODES:
            row,path=replay(key,rows,m,delivery,mode)
            result.append(row)
            history.extend(path)
    save("combos.csv",result)
    pd.DataFrame(history).to_csv(ROOT/"hedge.csv.gz",index=False,compression={"method":"gzip","mtime":0})
    print(pd.DataFrame(result).groupby("mode")[["netUSD","hedgeCost","hedgeGross","funding"]].mean())

