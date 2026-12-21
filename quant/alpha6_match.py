"""Post-screen controls for the shadow candidate. Cyclic relabelings preserve leg counts."""
from alpha6 import *
from alpha6_audit import carry
from alpha6_shadow import STEP,MINIMUM

def rounded(p,f,w,bp):
    # Dollar accounting with frozen illustrative lot grid. Weekly, no backfills.
    nav=10000.
    pos=np.zeros(len(COINS))
    step=np.array(list(STEP.values()))
    minimum=np.array(list(MINIMUM.values()))
    path=[]
    orders=0
    peak=nav
    halt=False
    for i,t in enumerate(p.index[:-1]):
        x=p.values[i]
        start=nav
        halt=halt or nav<peak*.80
        if t in w.index or halt:
            target=np.zeros(len(pos)) if halt else w.loc[t].values*nav/x
            delta=np.trunc((target-pos)/step)*step
            delta[abs(delta)*x<minimum]=0.
            orders+=np.count_nonzero(delta)
            nav-=abs(delta)@x*bp/10000
            pos+=delta
        nav+=pos@(p.values[i+1]-x-f.values[i+1])
        if i==len(p)-2:nav-=abs(pos)@p.values[-1]*bp/10000
        peak=max(peak,nav)
        path.append([nav/start-1,abs(pos)@x/start,pos@x/start])
    a=pd.DataFrame(path,index=p.index[:-1],columns=["ret","gross","net"])
    v=(1+a.ret).cumprod()
    return dict(total=nav/10000-1,dd=(1-v/v.cummax().clip(lower=1)).max(),peak=a.gross.max(),
                residual=a.net.abs().mean(),orders=orders,halt=halt)

def check():
    p,f,r,s=data()
    x=-r.rolling(168).sum().shift()
    w=carry(x[(x.index.hour==4)&(x.index.day_of_week==0)])*.5
    rows=[]
    for year in ("2022","2023","2024","2025"):
        q,u=p.loc[year],f.loc[year]
        for i in range(10):
            v=pd.DataFrame(np.roll(w.values,i,axis=1),index=w.index,columns=w.columns)
            h=simulate(q,u,v)
            rows.append(dict(year=year,shift=i,bp=14,**stats(h)))
        for bp in (14,28):
            rows.append(dict(year=year,shift="lots",bp=bp,**rounded(q,u,w,bp)))
    pd.DataFrame(rows).to_csv(ROOT/"match.csv",index=False)
if __name__=="__main__":check()
