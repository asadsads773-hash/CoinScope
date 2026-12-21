from alpha7 import *
def run():
    paths=[pd.read_csv(D/f"binance{y}.csv",index_col=0,parse_dates=True) for y in range(2022,2026)]
    rows=[]
    for other in ["core","momentum","risk_mom","market_neutral","buffer","f7"]:
        for share in ([1] if other=="f7" else [0,.25,.5,.75]):
            for capital in [.25,.5,.75,1]:
                def evaluate(path):
                    v=(1+path).cumprod()
                    wealth=1-capital+capital*(share*v.f7+(1-share)*v[other])
                    a=wealth/wealth.shift(fill_value=1)-1
                    d=(1+a).resample("D").prod()-1
                    return dict(cagr=wealth.iloc[-1]**(2190/len(path))-1,dd=(1-wealth/wealth.cummax().clip(lower=1)).max(),
                      sharpe=d.mean()/d.std()*365**.5,worst=d.min(),week=((1+a).resample("W-SUN").prod()-1).min(),es=d.nsmallest(int(len(d)*.05)).mean())
                train=evaluate(pd.concat(paths[:3]))
                audit=evaluate(paths[-1])
                rows.append(dict(other=other,f7=share,capital=capital,corr=paths[-1].f7.corr(paths[-1][other]),
                                 train=train["cagr"],train_dd=train["dd"],**audit))
    g=pd.DataFrame(rows).sort_values(["train_dd","train"],ascending=[True,False])
    g.to_csv(D/"grid.csv",index=False)
    g=g[g.train>g.train.cummax().shift(fill_value=0)]
    g.to_csv(D/"pareto.csv",index=False)
    out=[]
    for b in [.05,.1,.15,.2]:
        z=g[g.train_dd<=b].iloc[-1]
        for goal in [.1,.2,.3,.5]:
            out.append(dict(budget=b,goal=goal,pass_both=bool(z.train>=goal and z.cagr>=goal and z.dd<=b),**z.to_dict()))
    pd.DataFrame(out).to_csv(D/"targets.csv",index=False)
    p,f,r,_=data()
    from math import fsum
    score=r.rolling(42).apply(fsum,raw=True).shift()
    score=score.loc[(score.index.hour==4)&(score.index.day_of_week==0)]
    results=[]
    for year in ["2022","2023","2024","2025"]:
        s=score.loc[year]
        for omit in ["none"]+COINS:
            a=s.drop(columns=[] if omit=="none" else [omit]).rank(axis=1,method="first")
            w=((a<=3).astype(float)-(a>a.shape[1]-3).astype(float)).reindex(columns=COINS,fill_value=0)/12
            h,n,pos=ledger(p.loc[year],f.loc[year],w,14)
            results.append(dict(year=year,omit=omit,**report(h)))
            if omit=="none":
                x=np.log(p.loc[year]).diff().iloc[1:]
                factors=np.column_stack((np.ones(len(x)),x.BTC,x.ETH,x.drop(columns=["BTC","ETH"]).mean(axis=1)))
                print(year,"beta",np.linalg.lstsq(factors,h.ret,rcond=None)[0],"pnl",n.sum(),"short max",(-pos).max())
    pd.DataFrame(results).to_csv(D/"leave.csv",index=False)
if __name__=="__main__":run()

