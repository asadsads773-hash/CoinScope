"""Controlled changes to CS06. No private data or real trading."""
from alpha6 import data,COINS,ROOT,T,pd,np,json,stats,simulate,holm,bootstrap
from alpha7_data import D

def bybit():
    def frame(k):
        z={s:{int(t):x for t,x in json.loads((ROOT/"bybit"/(s+k+".json")).read_bytes()).items()} for s in COINS}
        v=pd.DataFrame(z).sort_index()
        v.index=pd.to_datetime(v.index,unit="ms")
        return v
    p,m,r=map(frame,["kline","mark-price-kline","funding-history"])
    r=r.reindex(p.index).fillna(0)
    return p,r*m,r

def sides(score,k=3):
    rank=score.rank(axis=1,method="first")
    return ((rank>10-k).astype(float)-(rank<=k).astype(float))*(.25/k)

def specs(p,r,binance):
    x=np.log(p).diff()
    vol=x.rolling(168).std()
    mom=p.pct_change(168)
    main=-r.rolling(168).sum()
    sub={"f7":-r.rolling(42).sum(),"f14":-r.rolling(84).sum(),
         "accel":-r.rolling(42).sum()-main/4,"persistence":-np.sign(r).rolling(168).sum(),
         "momentum":mom,"risk_mom":mom/vol,"reversal":-p.pct_change(42),"lowvol":-vol}
    if binance:
        def series(c):
            a=json.loads((ROOT/(c+"-klines-extra.json")).read_bytes())+json.loads((ROOT/(c+"-klines.json")).read_bytes())
            return np.array([[float(y[7]),float(y[10])] for y in a])
        a=np.array([series(c) for c in COINS])
        v,b=[pd.DataFrame(m.T,index=T,columns=COINS).shift() for m in [a[:,:,0],a[:,:,1]]]
        liq=v.rolling(168).sum()
        sub.update(f60=-r.rolling(360).sum(),liquidity=liq,shock=v.rolling(42).sum()/liq,
                   flow=b.rolling(42).sum()/v.rolling(42).sum())
    day=main.shift().loc[lambda h:h.index.hour==4]
    week=day.loc[day.index.day_of_week==0]
    h=sides(week)
    out=dict(core=h,daily=sides(day),every3=sides(day.loc["2022":].iloc[::3]),every14=h.loc["2022":].iloc[::2],
             monthly=h[h.index.day<=7],two=sides(week,2),four=sides(week,4),
             stagger=(h+h.shift())/2,long=h.clip(lower=0),short=h.clip(upper=0))
    rank=week.rank(axis=1,method="first")
    for k,u in sub.items():
        v=u.shift().loc[h.index]
        out[k]=sides(v)
        out["blend_"+k]=sides(rank+v.rank(axis=1,method="first"))
    from math import fsum
    exact=r.rolling(42).apply(fsum,raw=True).shift().loc[h.index].rank(axis=1,method="first")
    out["f7"]=((exact<=3).astype(float)-(exact>7).astype(float))/12
    if binance:
        residual=week.copy()
        for t in week.loc["2022":].index:
            j=p.index.get_loc(t)-1
            z=np.column_stack([np.ones(10)]+[sub[k].iloc[j].rank().values for k in ("momentum","lowvol","flow","liquidity")])
            y=rank.loc[t].values
            residual.loc[t]=y-z@np.linalg.lstsq(z,y,rcond=None)[0]
        out["resid"]=sides(residual)
    for key,u in {"invvol":1/vol.shift(),"strength":abs(rank-5.5),**({"liq_weight":np.sqrt(liq.shift())} if binance else {})}.items():
        a=h*u.loc[h.index]
        l=a.clip(lower=0)
        s=-a.clip(upper=0)
        out[key]=.25*(l.div(l.sum(axis=1),axis=0)-s.div(s.sum(axis=1),axis=0))
    for key,y in {"btc":x.BTC,"market":x.mean(axis=1)}.items():
        beta=x.rolling(168).cov(y).div(y.rolling(168).var(),axis=0).shift().loc[h.index]
        hedge=(h*beta).sum(axis=1)
        a=h.copy()
        if key=="btc":a.BTC-=hedge
        else:a=a.sub(hedge/10,axis=0)
        out[key+"_neutral"]=a.div(a.abs().sum(axis=1),axis=0)*.5
    old=np.zeros(10)
    keep=[]
    for row in rank.values:
        a=np.zeros(10)
        for sign in (1,-1):
            order=np.argsort(-sign*row)
            chosen=[j for j in order[:4] if old[j]*sign>0]
            chosen+=[j for j in order if j not in chosen][:3-len(chosen)]
            a[chosen]=sign/12
        keep.append(a)
        old=a
    out["buffer"]=pd.DataFrame(keep,index=h.index,columns=h.columns)
    out["band"]=h
    return out

def ledger(p,f,w,bp,band=False):
    # Dollar accounting. Prior holdings pay settlement before new orders.
    x=p.values
    cf=f.values
    events=w.index.intersection(p.index[:-1])
    ix=p.index.get_indexer(events)
    qty=np.zeros(x.shape[1])
    nav=10000.
    legs=np.zeros((len(p)-1,x.shape[1],4))
    for i,j,target in zip(ix,np.r_[ix[1:],len(x)-1],w.loc[events].values):
        assert np.isfinite(target).all()
        order=target*nav/x[i]-qty
        if band:order[abs(order)*x[i]<.01*nav]=0
        qty+=order
        z=legs[i:j]
        z[:,:,0]=np.diff(x[i:j+1],axis=0)*qty
        z[:,:,1]=-cf[i+1:j+1]*qty
        z[0,:,2]=abs(order)*x[i]*bp/10000
        z[:,:,3]=x[i:j]*qty
        if j==len(x)-1:z[-1,:,2]+=abs(qty)*x[j]*bp/10000
        nav+=z[:,:,:2].sum()-z[:,:,2].sum()
    price,fund,cost,pos=legs.transpose(2,0,1)
    net=price+fund-cost
    r=net.sum(axis=1)
    start=10000+np.r_[0,r.cumsum()[:-1]]
    assert start.min()>0 and abs(nav-10000-r.sum())<1e-6
    a=pd.DataFrame(np.column_stack([r,abs(pos).sum(1),pos.sum(1),fund.sum(1),cost.sum(1),price.sum(1)])/start[:,None],
                   index=p.index[:-1],columns="ret gross net funding cost price".split())
    return a,net,pos

def report(a):
    d=stats(a)
    week=(1+a.ret).resample("W-SUN").prod()-1
    day=(1+a.ret).resample("D").prod()-1
    d.update(sharpe=day.mean()/max(day.std(),1e-10)*np.sqrt(365),week=week.min(),
             trimmed=(1+week.sort_values().iloc[:-3]).prod()-1,median=week.median(),
             ordinary=week.sort_values().iloc[:-3].mean(),turnover=None)
    return d

def run():
    p,f,r,_=data()
    rows=[]
    weeks=[]
    paths={}
    for venue,(prices,flow,rates) in [("binance",(p,f,r)),("bybit",bybit())]:
        strategies=specs(prices,rates,venue=="binance")
        for y in (["2022","2023","2024","2025"] if venue=="binance" else ["2025"]):
            z,u=prices.loc[y],flow.loc[y]
            for k,w in strategies.items():
                for bp in (14,28):
                    a,n,pos=ledger(z,u,w,bp,k=="band")
                    if k=="core":
                        np.testing.assert_allclose(a.ret,simulate(z,u,w,bp/10000).ret,atol=1e-11)
                    d=report(a)
                    d.update(turnover=d["cost"]*10000/bp,largest_short=abs(pos.clip(max=0)).max()/10000,
                             long_pnl=n[pos>0].sum(),short_pnl=n[pos<0].sum(),closed_cost=-n[pos==0].sum())
                    rows.append(dict(venue=venue,year=y,name=k,bp=bp,**d))
                    if bp==14:
                        paths.setdefault((venue,y),{})[k]=a.ret
                        if k in ("core","f7","buffer","invvol","resid","four","stagger"):
                            by=pd.DataFrame(n,index=a.index,columns=COINS).resample("W-SUN").sum()
                            by["pnl"]=by.sum(axis=1)
                            weeks.append(by.assign(name=k,venue=venue,year=y))
    d=pd.DataFrame(rows)
    d.to_csv(D/"results.csv",index=False)
    pd.concat(weeks).to_csv(D/"weeks.csv")
    for (v,y),h in paths.items():pd.DataFrame(h).to_csv(D/(v+y+".csv"))
    ok=d[(d.year!="2025")&(d.bp==14)&d.name.isin(paths["bybit","2025"])]
    g=ok.groupby("name").agg(worst=("total","min"),avg=("total","mean"),dd=("dd","max"))
    print(g[(g.avg>0)&(g.dd<=.2)].sort_values("worst",ascending=False).head())
    g.to_csv(D/"train.csv")
    tests=[]
    for (v,y),h in paths.items():
        if y!="2025":continue
        monthly=(1+pd.DataFrame(h)).resample("ME").prod()-1
        for k in h:
            diff=monthly[k]-monthly.core
            lo,hi,prob=bootstrap(diff)
            tests.append(dict(venue=v,name=k,lo=lo,hi=hi,p=prob,mean=diff.mean()))
    tests=pd.DataFrame(tests)
    tests["holm"]=holm(tests.p)
    tests.to_csv(D/"tests.csv",index=False)

if __name__=="__main__":run()


