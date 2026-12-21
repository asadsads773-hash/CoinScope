"""CS-06 offline. No access to exchange clients, order services or 2026 prices."""
import numpy as np
import pandas as pd
from alpha6_data import ROOT,COINS,json,hashlib,Path
from alpha5_allocation import allocation
from alpha3_crowd import bootstrap
from alpha_panel import holm

T=pd.date_range("2021","2026",freq="4h",inclusive="left")
def data():
    prices,flow,rate,spot={},{},{},{}
    def read(k):
        return json.loads((ROOT/(s+"-"+k+".json")).read_bytes())
    for s in COINS:
        for typ in ["klines"]+(["spot"] if s in COINS[:2] else []):
            a=read(typ+"-extra")+(read(typ) if typ=="klines" else [])
            assert pd.to_datetime([r[0] for r in a],unit="ms").equals(T)
            assert all(float(r[1])>0 and float(r[5])>0 for r in a)
            (prices if typ=="klines" else spot)[s]=[float(r[1]) for r in a]
        mark=read("mark")
        flow[s]=np.zeros(len(T))
        rate[s]=np.zeros(len(T))
        last=0
        for r in read("fundingRate-extra")+read("fundingRate"):
            t=r["fundingTime"]//1000
            assert (not last or 0<t-last<=28800) and r["symbol"]==s+"USDT"
            last=t
            j=(t-1609459200+14399)//14400
            rate[s][j]+=float(r["fundingRate"])
            if j>=2190:
                flow[s][j]+=float(r["fundingRate"])*float(r["markPrice"] or mark[str(t)])
        assert last==1767196800
    return [pd.DataFrame(x,index=T) for x in (prices,flow,rate,spot)]

def signals(p,r,s):
    daily=p.index.hour==4
    weekly=daily & (p.index.dayofweek==0)
    month=daily & (p.index.day==2)
    vol=np.log(p).diff().rolling(28*6).std()*np.sqrt(2190)
    scale=(.20/vol).clip(upper=1)/len(COINS)
    mom=lambda d:p.pct_change(d*6)
    trend=sum(np.sign(mom(i)) for i in (7,28,84))*scale/3
    def rank(x):
        a=x.rank(axis=1,method="first")
        return ((a>7).astype(float)-(a<=3).astype(float))/6
    w={"ts7_28_84":trend.shift()[weekly],"daily":trend.shift()[daily],
       "year":(np.sign(mom(365))*scale).shift()[month],
       "rank":rank(mom(28)).shift()[weekly],
       "carry":rank(-r.rolling(168).sum()).shift()[weekly],
       "short":(rank(mom(28)).clip(upper=0)).shift()[weekly],
       "revert":rank(-mom(1)).shift()[daily]}
    a={}
    for k in ["volBTC","volOnly","risk3","sma"]:
        orders={}
        for t in T[month & (T.year>=2022)]:
            d=s.loc[:t-pd.Timedelta(hours=28)].iloc[::6].copy()
            d.columns=["BTCUSDT","ETHUSDT"]
            m=d[d.index.day==1]
            if k=="sma":
                orders[t]=[.98*float(d.iloc[-1,0]>d.iloc[-90:,0].mean()),0]
            else:
                target=allocation(k,m.to_dict("list"),d.to_dict("list"))
                orders[t]=[target.get(c,0) for c in d]
        a[k]=pd.DataFrame.from_dict(orders,orient="index",columns=s.columns)
    return w,a

def simulate(p,flow,w,fee=.0014,lev=1):
    # Per-unit cash flows settled on the position entering each boundary.
    x=p.values
    delta=np.diff(x,axis=0)-flow.values[1:]
    ix=p.index.get_indexer(w.index.intersection(p.index[:-1]))
    pos=np.zeros(x.shape[1])
    nav=1.
    path=np.zeros((len(delta),6))
    for i,j in zip(ix,np.r_[ix[1:],len(delta)]):
        desired=w.loc[p.index[i]].values*lev*nav/x[i]
        cost=np.abs(desired-pos)@x[i]*fee
        pos=desired
        g=delta[i:j]@pos
        cf=-flow.values[i+1:j+1]@pos
        expense=np.full(len(g),max(0,lev-1)*.08/2190*nav)
        expense[0]+=cost
        if j==len(delta):
            expense[-1]+=x[j]@abs(pos)*fee
        start=nav+np.r_[0,np.cumsum(g-expense)[:-1]]
        path[i:j]=np.column_stack((g-expense,x[i:j]@abs(pos),x[i:j]@pos,cf,expense,g-cf))/start[:,None]
        nav+=sum(g-expense)
        assert nav>0 and min(start)>0
    return pd.DataFrame(path,index=p.index[:-1],columns="ret gross net funding cost price".split())

def stats(h):
    v=(1+h.ret).cumprod()
    days=(1+h.ret).resample("D").prod()-1
    ann=v.iloc[-1]**(2190/len(v))-1
    dd=(1-v/v.cummax().clip(lower=1)).max()
    result=dict(total=v.iloc[-1]-1,profit=10000*(v.iloc[-1]-1),ann=ann,dd=dd,
                vol=days.std()*np.sqrt(365),es=days.nsmallest(int(np.ceil(len(days)*.05))).mean(),
                worst=days.min(),use=h.gross.mean(),peak=h.gross.max(),direction=h.net.mean(),
                calmar=ann/max(dd,.0001),ex3=ann-.03,ex5=ann-.05,ex8=ann-.08)
    for k in ["funding","cost","price"]:
        result[k]=(h[k]*v.shift(fill_value=1)).sum()
    assert abs(result["total"]-result["price"]-result["funding"]+result["cost"])<1e-8
    return result


def mix(a,b,rule,fee,reg):
    # Monthly transfer between two funded sleeves, charging both sides.
    ra,rb=a.ret,b.ret
    va,vb=[x.rolling(540).std().shift(2) for x in (ra,rb)]
    weight={"equal":ra*0+.5,"risk":va/(va+vb),
            "filter":.5*(ra.rolling(540).corr(rb).shift(2)<=.6),
            "positive":.5*(rb.rolling(540).sum().shift(2)>0),
            "switch":1.*(reg<0)}[rule].fillna(.5)
    out=a.copy()
    x,y=1.,0.
    for _,part in a.groupby(a.index.to_period("M")):
        idx=part.index
        w=weight.loc[idx[0]]
        charge=0 if idx[0]==a.index[0] else 2*fee*abs(w*(x+y)-y)
        initial=x+y
        x,y=(initial-charge)*np.array([1-w,w])
        left=x*(1+part.ret).cumprod()
        right=y*(1+b.ret.loc[idx]).cumprod()
        z=part.mul(left.shift(fill_value=x),axis=0)+b.loc[idx].mul(right.shift(fill_value=y),axis=0)
        z.iloc[0,0]-=charge
        z.iloc[0,4]+=charge
        out.loc[idx]=z.div((left+right).shift(fill_value=initial),axis=0)
        x,y=left.iloc[-1],right.iloc[-1]
    return out

def reserve(h,w):
    # Static cash reserve. No daily costless resets.
    v=(1+h.ret).cumprod().shift(fill_value=1)*w
    return h.mul(v/(1-w+v),axis=0)

def run():
    p,f,r,s=data()
    active,spot=signals(p,r,s)
    rows,tests,grid=[],[],[]
    winners={}
    for bp in (14,28):
        for label,years in [("dev",slice("2022","2024")),("review",slice("2025","2025"))]:
            fee=bp/10000
            q,u,z=p.loc[years],f.loc[years],s.loc[years]
            reg=s.BTC.pct_change(168).shift(2).loc[q.index[:-1]]
            regime=pd.Series(np.select([reg>.08,reg<-.08],["up","down"],default="flat"),index=reg.index)
            regime[np.log(s.BTC).diff().rolling(42).std().shift(2).loc[reg.index]*np.sqrt(2190)>1]="shock"
            def fixed(weight):
                return simulate(z,z*0,pd.DataFrame([[weight,0]],index=z.index[:1]),fee)
            h={k:simulate(q,u,w,fee) for k,w in active.items()}
            h.update({k:simulate(z,z*0,w,fee) for k,w in spot.items()})
            h.update(cash=fixed(0),btc=fixed(.998),half=fixed(.5))
            if label=="dev" and bp==14:
                eligible=[k for k in active if stats(h[k])["ann"]>0]
                best=max(sorted(eligible),key=lambda k:stats(h[k])["calmar"]) if eligible else "cash"
                print("selected",best,flush=True)
            for k in eligible:
                h[k+"L"]=simulate(q,u,active[k],fee,1.25)
            for rule in ["equal","risk","filter","switch","positive"]:
                h["mix_"+rule]=mix(h["volBTC"],h[best],rule,fee,reg)
            candidates=list(active)+list(spot)+[k for k in h if k.startswith("mix_")]
            if label=="dev" and bp==14:
                controls={k:(min(.98,h[k].gross.mean()),min(.98,stats(h[k])["vol"]/stats(h["btc"])["vol"]),
                             h[k].ret.cov(h["btc"].ret)/h["btc"].ret.var()) for k in candidates}
            for k,(ex,vol,beta) in controls.items():
                h[k+"_exp"]=fixed(ex)
                h[k+"_vol"]=fixed(vol)
                if label=="review":
                    for base in ["cash",k+"_exp",k+"_vol","sma","volBTC"]:
                        def monthly(x):return (1+x.ret).resample("ME").prod()-1
                        d=monthly(h[k])-monthly(h[base])
                        lo,hi,prob=bootstrap(d)
                        tests.append(dict(bp=bp,name=k,base=base,mean=d.mean(),lo=lo,hi=hi,p=prob))
            for k,a in h.items():
                result=stats(a)
                if k in controls:
                    ex,vol,beta=controls[k]
                    result.update(exp_weight=ex,vol_weight=vol,beta=beta,
                        residual=(a.ret-beta*h["btc"].ret).sum(),
                        vs_exp=result["total"]-stats(h[k+"_exp"])["total"],
                        vs_vol=result["total"]-stats(h[k+"_vol"])["total"])
                for state,g in a.ret.groupby(regime):
                    result[state]=(1+g).prod()-1
                    result[state+"_bars"]=len(g)
                rows.append(dict(bp=bp,phase=label,name=k,**result))
            if bp==14:
                for k in list(candidates)+["cash","half","btc"]+[k+"L" for k in eligible]:
                    for n in ([10] if k=="cash" or k.endswith("L") else range(1,11)):
                        v=(1+h[k].ret).cumprod()*n/10+1-n/10
                        grid.append(dict(phase=label,name=k,capital=n*1000,
                            dd=(1-v/v.cummax().clip(lower=1)).max(),total=v.iloc[-1]-1))
                if label=="review":
                    pd.DataFrame({k:g.ret for k,g in h.items()}).to_csv(ROOT/"paths.csv")
    table=pd.DataFrame(rows)
    table.to_csv(ROOT/"results.csv",index=False)
    tests=pd.DataFrame(tests)
    tests["holm"]=holm(tests.p)
    tests.to_csv(ROOT/"tests.csv",index=False)
    g=pd.DataFrame(grid)
    d=g[g.phase=="dev"].merge(g[g.phase=="review"],on=["name","capital"],suffixes=("_train","_review"))
    d=d.sort_values(["dd_train","total_train"],ascending=[True,False])
    front=[]
    for leveraged in [False,True]:
        group=d if leveraged else d[~d.name.str.endswith("L")]
        frontier=group[group.total_train>group.total_train.cummax().shift(fill_value=-1)]
        frontier.to_csv(ROOT/f"pareto{int(leveraged)}.csv",index=False)
        for budget in [.05,.1,.15,.2,.3]:
            row=frontier[frontier.dd_train<=budget].iloc[-1]
            front.append(dict(allow125=leveraged,budget=budget,**row.to_dict()))
    pd.DataFrame(front).to_csv(ROOT/"budget.csv",index=False)
    files=[*ROOT.glob("*.json"),*Path("quant").glob("alpha6*.py"),ROOT/"protocol.txt"]
    (ROOT/"hashes.txt").write_text("".join(hashlib.sha256(x.read_bytes()).hexdigest()+" "+str(x)+"\n" for x in sorted(files)))
if __name__=="__main__":run()

