"""Monthly cash portfolios. No derivatives, leverage, or private endpoints."""
import json,hashlib
import pandas as pd
import numpy as np
from alpha5_signals import PRIMARY,NEIGHBORS,BENCH,target
from alpha5_data import OUT,ETF,CRYPTO
from alpha3_crowd import bootstrap
from alpha_panel import holm


def data(pool):
    opens,closes={},{}
    for symbol in pool:
        d=json.loads((OUT/"daily"/(symbol+".json")).read_bytes())
        if symbol in ETF:
            r=d["chart"]["result"][0]
            dates=pd.to_datetime(r["timestamp"],unit="s").normalize()
            q=r["indicators"]["quote"][0]
            close=np.array(r["indicators"]["adjclose"][0]["adjclose"])
            op=np.array(q["open"])*close/np.array(q["close"])
        else:
            dates=pd.to_datetime([x[0] for x in d],unit="ms")
            op=np.array([float(x[1]) for x in d])
            close=np.array([float(x[4]) for x in d])
            if not dates.equals(pd.date_range(dates[0],"2025-12-31")):
                raise ValueError("gap")
        if not dates.is_unique or not dates.is_monotonic_increasing or dates[-1]!=pd.Timestamp("2025-12-31"):
            raise ValueError(symbol)
        opens[symbol]=pd.Series(op,index=dates)
        closes[symbol]=pd.Series(close,index=dates)
    o,c=map(pd.DataFrame,(opens,closes))
    for frame in (o,c):
        if not np.isfinite(frame.values).all() or frame.min().min()<=0:
            raise ValueError("bad price or missing session")
    return o,c


def signals(c,market,name):
    months=c.resample("ME").last()
    orders={}
    for t,part in c.groupby(c.index.to_period("M")):
        if t.year<(2008 if market=="etf" else 2019):
            continue
        j=part.index[0]
        hist=months[months.index<j]
        w=target(name,hist.to_dict("list"),c.loc[:j].iloc[:-1].tail(61).to_dict("list"))
        orders[part.index[int(market=="spot")]]=np.array([w.get(s,0) for s in c])
    return orders


def replay(o,c,orders,bps,band=0):
    cash=10000.
    qty=np.zeros(c.shape[1])
    turnover=exposure=0.
    trades=0
    path=[]
    for day,op,cl in zip(c.index,o.values,c.values):
        if day in orders:
            nav=cash+qty@op
            new=orders[day]*nav/op
            if np.max(abs(new-qty)*op)<band*nav:
                new=qty
            changes=(new-qty)*op
            volume=abs(changes).sum()
            turnover+=volume
            cash-=changes.sum()+volume*bps/10000
            trades+=int((abs(changes)>.00001).sum())
            qty=new
            if cash<-.0001 or qty.min()<0:
                raise ValueError("leverage")
        path.append(cash+qty@cl)
        exposure+=qty@cl/path[-1]
    exit_value=qty@c.values[-1]
    turnover+=exit_value
    path[-1]-=exit_value*bps/10000
    equity=pd.Series(path,index=c.index)
    daily=equity.pct_change().fillna(equity.iloc[0]/10000-1)
    monthly=equity.resample("ME").last()
    ret=monthly.pct_change().fillna(monthly.iloc[0]/10000-1)
    years=len(ret)/12
    annual=(path[-1]/10000)**(1/years)-1
    summary=dict(annual=annual,net=path[-1]/10000-1,profit=path[-1]-10000,
                 fees=turnover*bps/10000,exposure=exposure/len(c),turnover=turnover/10000/years,
                 orders=trades+int((qty>0).sum()),dd=max(1-equity/equity.cummax().clip(lower=10000)),
                 worstDay=daily.min(),lostBest=(1+ret).prod()/(1+ret.max())-1,
                 **{f"excess{x}":annual-x/100 for x in [0,3,5,8]})
    return summary,ret


def run():
    rows,returns,weights=[],[],[]
    for market,pool in [("etf",ETF),("spot",CRYPTO)]:
        o,c=data(pool)
        print(market,len(o),o.index.min(),o.index.max())
        plans={k:signals(c,market,k) for k in BENCH[market]+PRIMARY[market]+NEIGHBORS[market]}
        for name,orders in plans.items():
            for day,w in orders.items():
                weights.append(dict(market=market,name=name,date=day,**dict(zip(c,w))))
        for period,first,last in ([("dev",2008,2016),("review",2017,2025)] if market=="etf" else
                                  [("dev",2019,2022),("review",2023,2025)]):
            sel=(c.index.year>=first)&(c.index.year<=last)
            for bps in ([0,5,14] if market=="etf" else [0,14,28]):
                for name,orders in plans.items():
                    row,r=replay(o[sel],c[sel],orders,bps)
                    if name=="equal":
                        baseline=r
                    low,high,p=bootstrap(r-baseline)
                    rows.append(dict(market=market,name=name,period=period,bps=bps,**row,
                                     alphaLow=low,alphaHigh=high,p=p))
                    returns.extend(dict(market=market,name=name,period=period,bps=bps,month=t,ret=v)
                                   for t,v in r.items())
    table=pd.DataFrame(rows)
    table["stress"]=table.bps.eq(table.market.map({"etf":14,"spot":28}))
    mask=table.stress & table.period.eq("review")
    table.loc[mask,"adjusted"]=holm(table[mask].p)
    selected={}
    for market in PRIMARY:
        r=table[mask & table.market.eq(market)].set_index("name")
        a=table[table.stress & table.market.eq(market) & table.period.eq("dev")].set_index("name")
        eligible=[]
        for name in PRIMARY[market]:
            x=r.loc[name]
            if (a.loc[name,"annual"]>0 and x.annual>.03 and x.dd<=.35 and x.lostBest>0 and
                    (x.dd<r.loc["equal","dd"] or x.annual>r.loc["equal","annual"])):
                eligible.append(name)
        selected[market]=sorted(eligible,key=lambda n:r.loc[n,"dd"])
    print(selected)
    (OUT/"selected.json").write_text(json.dumps(selected))
    table.to_csv(OUT/"results.csv",index=False)
    pd.DataFrame(returns).to_csv(OUT/"monthly.csv",index=False)
    pd.DataFrame(weights).to_csv(OUT/"targets.csv",index=False)
    print(table[mask][["market","name","annual","dd","lostBest","adjusted"]].round(4).to_string(index=False))


if __name__=="__main__":
    run()

