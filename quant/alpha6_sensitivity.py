"""Secondary diagnostics, no selection or deployment. Fixed 50% gross at rebalance."""
from alpha6 import *
from alpha6_audit import carry

def run():
    p,f,r,s=data()
    rows=[]
    for days,step in [(21,1),(28,1),(35,1),(28,2)]:
        x=-r.rolling(days*6).sum().shift()
        w=carry(x[(x.index.hour==4)&(x.index.day_of_week==0)].loc["2022":].iloc[::step])*.5
        for year in ["2022","2023","2024","2025"]:
            def sim(bp):return simulate(p.loc[year],f.loc[year],w,bp/10000)
            h=sim(14)
            lo,hi=0,200
            for _ in range(14):
                mid=(lo+hi)/2
                if (1+sim(mid).ret).prod()>1:lo=mid
                else:hi=mid
            m=(1+h.ret).resample("ME").prod()-1
            a,b,prob=bootstrap(m)
            rows.append(dict(days=days,step=step,year=year,break_even_bp=lo,lo=a,hi=b,p=prob,
                             double=stats(sim(28))["total"],**stats(h)))
    d=pd.DataFrame(rows)
    d["holm"]=holm(d.p)
    d.to_csv(ROOT/"sensitivity.csv",index=False)
if __name__=="__main__":run()
