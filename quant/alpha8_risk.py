from alpha7 import *
from pathlib import Path
from math import fsum
O=Path("output/alpha08")
def choices(p,r):
    w=specs(p,r,False)
    h=w["f7"].loc[max(pd.Timestamp("2022"),p.index[0]+pd.Timedelta(days=29)):]
    x=np.log(p).diff()
    mom=p.pct_change(42).shift().loc[h.index]
    vol=x.rolling(168).std().shift().loc[h.index]
    freq=r.rolling(42).apply(fsum,raw=True).shift().loc[h.index]
    rank=freq.rank(axis=1,method="first")
    trend=sum(np.sign(p.pct_change(n)) for n in (42,168,504)).shift().loc[h.index]/60
    a={"base":h,"band":h,"four":((rank<=4).astype(float)-(rank>6).astype(float))/16,
       "momentum":(h+w["momentum"].loc[h.index]*1)/2,"trend":(trend+h)/2,
       "pause":h.mul((vol.BTC*np.sqrt(2190)<1).astype(float),axis=0),
       "squeeze":h.copy(),"buffer":h.copy(),"residual":h.copy(),"neutral":h.copy(),"within":h.copy()}
    iv=h/vol
    a["inverse"]=iv.clip(lower=0).div(iv.clip(lower=0).sum(axis=1),axis=0)*.25+iv.clip(upper=0).div(-iv.clip(upper=0).sum(axis=1),axis=0)*.25
    old=np.zeros(10)
    for t in h.index:
        if t.month==1 and t.day<=7:old=np.zeros(10)
        y=h.loc[t].values
        z=rank.loc[t].values
        keep=np.zeros(10)
        for sign in [1,-1]:
            order=np.argsort(z*sign)
            chosen=[i for i in order[:4] if old[i]*sign>0]
            chosen+=[i for i in order if i not in chosen][:3-len(chosen)]
            keep[chosen]=sign/12
        old=keep
        a["buffer"].loc[t]=keep
        mask=(mom.loc[t].values>.25)&(y<0)
        tmp=y.copy()
        tmp[mask]=0
        tmp[tmp>0]*=1-mask.sum()/3
        a["squeeze"].loc[t]=tmp
        past=x.loc[:t].iloc[-169:-1].values
        beta=np.linalg.lstsq(past[:,:2],past,rcond=None)[0].T
        B=np.column_stack([np.ones(10),beta])
        proj=y-B@np.linalg.lstsq(B,y,rcond=None)[0]
        a["neutral"].loc[t]=proj*min(.5/abs(proj).sum(),1/12/abs(proj).max())
        M=np.column_stack([B,mom.loc[t],vol.loc[t]])
        res=z-M@np.linalg.lstsq(M,z,rcond=None)[0]
        order=np.argsort(res)
        q=np.zeros(10)
        q[order[:3]]=1/12
        q[order[-3:]]=-1/12
        a["residual"].loc[t]=q
        # Compare funding inside adjacent momentum pairs.
        q*=0
        for pair in np.argsort(mom.loc[t].values).reshape(5,2):
            i,j=sorted(pair,key=lambda i:z[i])
            q[i],q[j]=.05,-.05
        a["within"].loc[t]=q
    return a

def null(p,f,w):
    ix=p.index.get_indexer(w.index)
    rng=np.random.default_rng(20261214)
    sign=np.repeat(rng.choice([-1,1],(1000,60)),4,axis=1)
    sign[0]=1
    nav=np.ones(1000)
    qty=np.zeros((1000,10))
    for k,(i,j) in enumerate(zip(ix,np.r_[ix[1:],len(p)-1])):
        target=nav[:,None]*sign[:,k,None]*w.values[k]/p.values[i]
        nav-=abs(target-qty)@p.values[i]*.0014
        qty=target
        nav+=qty@(p.values[j]-p.values[i]-f.values[i+1:j+1].sum(axis=0))
    nav-=abs(qty)@p.values[-1]*.0014
    return nav-1

def run():
    p,f,r,_=data()
    rows=[]; grid=[]; draws=[]; tails=[]
    for v,(q,u,s) in [("binance",(p,f,r)),("bybit",bybit())]:
        variants=choices(q,s)
        for yr in (["2022","2023","2024","2025"] if v=="binance" else ["2025"]):
            b,g=q.loc[yr],u.loc[yr]
            for k,w in variants.items():
                if v=="bybit" and k=="trend":continue
                for bp in [14,28]:
                    a,n,pos=ledger(b,g,w,bp,k=="band")
                    rows.append(dict(venue=v,year=yr,name=k,bp=bp,**report(a)))
                    if k in ("base","inverse","buffer","momentum") and bp==14:
                        nav=10000+np.r_[0,n.sum(axis=1).cumsum()[:-1]]
                        shorts=-np.minimum(pos,0)
                        for jump in [.5,1,2]:
                            for count in [1,3]:
                                exposure=np.sort(shorts,axis=1)[:,-count:].sum(axis=1)
                                gross=abs(pos).sum(axis=1)+exposure*jump
                                loss=exposure*jump+gross*.02
                                tails.append(dict(name=k,venue=v,year=yr,n=count,jump=jump,maxloss=max(loss/nav),
                                    min_buffer_5pct=min((nav-loss-.05*gross)/nav)))
            d=null(b,g,variants["base"].loc[yr])
            draws.append(dict(venue=v,year=yr,actual=d[0],mean=d[1:].mean(),p=(d>=d[0]).mean(),q95=np.quantile(d[1:],.95)))
        if v=="binance":
            for k,w in variants.items():
                for scale in [.25,.5,.75,1]:
                    z=dict(name=k,scale=scale)
                    for label,window in [("dev",slice("2022","2024")),("audit",slice("2025","2025"))]:
                        a,_,_=ledger(q.loc[window],u.loc[window],w*scale,14,k=="band")
                        z.update({label+key:val for key,val in report(a).items()})
                    grid.append(z)
    for name,tab in [("results",rows),("null",draws),("tail",tails),("grid",grid)]:
        pd.DataFrame(tab).to_csv(O/(name+".csv"),index=False)
    b=pd.DataFrame(grid).sort_values("devdd",kind="stable")
    frontier=b[b.devann>b.devann.cummax().shift(fill_value=0)]
    frontier.to_csv(O/"pareto.csv",index=False)
    out=[]
    for dd in [.05,.1,.15,.2,.3]:
        z=frontier[frontier.devdd<=dd].iloc[-1]
        for goal in [.1,.2,.3,.4,.5,.6]:
            out.append(dict(dd=dd,goal=goal,passed=min(z.devann,z.auditann)>=goal and z.auditdd<=dd,**z.to_dict()))
    pd.DataFrame(out).to_csv(O/"targets.csv",index=False)
if __name__=="__main__":run()


