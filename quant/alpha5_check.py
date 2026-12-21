from alpha5_compare import data,replay,OUT,ETF,CRYPTO,bootstrap,holm
from alpha5_allocation import allocation
import pandas as pd
import numpy as np
from alpha_checks import spot
from alpha5_signals import PRIMARY


def main():
    history=[]
    metrics=[]
    source=pd.read_csv(OUT/"results.csv")
    for market,pool in [("spot",CRYPTO),("etf",ETF)]:
        o,c=data(pool)
        if market=="spot":
            for sym in pool:
                reference=spot(sym).reindex(o.index).dropna()
                print(sym,len(reference),"open disagreements",int(((o.loc[reference.index,sym]-reference).abs()>.01).sum()))
        extra=(["volOnly","volBTC","risk3band","btc","equal"] if market=="spot" else
               ["inverse60","inverse40","inverse80","thirds","top2band","spy","equal","6040"])
        controls=(["risk3"] if market=="spot" else ["top2","sma10"])
        dev=source.query("market==@market and period=='dev' and stress").set_index("name")
        names=extra+PRIMARY[market]+[s+"matched" for s in controls]
        mo=c.resample("ME").last()
        books={name:{} for name in names}
        for _,frame in c.groupby(c.index.to_period("M")):
            if frame.index[0].year<(2019 if market=="spot" else 2008):
                continue
            first=frame.index[0]
            months=mo[mo.index<first].to_dict("list")
            daily=c[c.index<first].tail(81).to_dict("list")
            for name in names:
                if name.endswith("matched"):
                    w=allocation("equal",months,daily)
                    w={s:v*dev.at[name[:-7],"exposure"]/.98 for s,v in w.items()}
                else:
                    w=allocation(name,months,daily)
                books[name][frame.index[int(market=="spot")]]=np.array([w.get(s,0) for s in pool])
        year=2023 if market=="spot" else 2017
        for group in ("dev","review"):
            use=(c.index.year>=(2019 if market=="spot" else 2008))&((c.index.year>=year)==(group=="review"))
            for delay in (0,1):
                monthly={}
                for name,book in books.items():
                    entries={c.index[c.index.get_loc(t)+delay]:v for t,v in book.items()}
                    for bps in ([14,28] if market=="spot" else [5,14]):
                        r,series=replay(o[use],c[use],entries,bps,.05 if name.endswith("band") else 0)
                        metrics.append(dict(market=market,name=name,group=group,delay=delay,bps=bps,**r))
                    monthly[name]=series
                if group=="review" and not delay:
                    for k in names:
                        ref={"risk3":"risk3matched","top2":"top2matched","sma10":"sma10matched",
                             "volBTC":"btc","top2band":"top2","risk3band":"risk3"}.get(k,
                             "thirds" if k.startswith("inverse") else "equal")
                        if ref not in monthly:
                            ref="equal"
                        lo,hi,p=bootstrap(monthly[k]-monthly[ref])
                        history.append(dict(name=k,ref=ref,market=market,low=lo,high=hi,p=p))
    results=pd.DataFrame(metrics)
    results.to_csv(OUT/"stress.csv",index=False)
    b=pd.DataFrame(history)
    b["holm"]=holm(b.p)
    b.to_csv(OUT/"increments.csv",index=False)
    print(results[(results.delay==0)&(results.bps==results.market.map({"spot":28,"etf":14}))].pivot(
        index=["market","name"],columns="group",values=["annual","dd","exposure","turnover"]).round(4).to_string())


if __name__=="__main__":
    main()

