from alpha7_dynamic import *
from scipy.optimize import linear_sum_assignment
from scipy.spatial.distance import cdist
from pathlib import Path
O=Path("output/alpha08")
def assess(price,vol,paid,valid,volume,lists,rates):
    fixed=[s+"USDT" for s in COINS]
    x=np.log(price).diff()
    risk=x.rolling(28).std().shift()
    corr=x.rolling(28).corr(x.BTCUSDT).shift()
    beta=corr.mul(risk).div(risk.BTCUSDT,axis=0)
    jump=x.abs().rolling(28).max().shift()
    age=vol.gt(0).astype(int)
    age=age.apply(lambda a:a.groupby(a.eq(0).cumsum()).cumsum()).shift(2)
    rates=rates.where(valid)
    score=rates.rolling(7).sum().shift()
    stability=-rates.rolling(28).std().shift()
    rows=[]
    selections=[]
    for yr in range(2022,2026):
        dates=price.index[(price.index.year==yr)&(price.index>=pd.Timestamp("2022-02-01"))]
        trades={}
        for t in dates[:-1]:
            if t.day_of_week or t+pd.Timedelta(days=1) in lists:continue
            names=lists[max(d for d in lists if d<=t)]
            a=pd.DataFrame(dict(volume=np.log(volume.loc[t]),age=age.loc[t],corr=corr.loc[t],
                jump=-jump.loc[t],stable=stability.loc[t],risk=risk.loc[t],beta=beta.loc[t],score=score.loc[t])).loc[names]
            a=a.replace([np.inf,-np.inf],np.nan).dropna(subset=["volume","age","corr","risk","jump","beta","score"])
            if len(a)<20 or not set(fixed)<=set(a.index):
                trades[t]=None
                continue
            a["quality"]=a[["age","corr","jump","volume"]].rank(pct=True).mean(axis=1)
            feat=a[["volume","risk","beta"]]
            feat=(feat-feat.mean())/feat.std()
            others=feat.drop(index=fixed)
            _,ix=linear_sum_assignment(cdist(feat.loc[fixed],others))
            pools={"fixed":fixed,"matched":list(others.index[ix])}
            for k in ["volume","age","corr","jump","stable","quality"]:
                pools[k]=list(a.sort_values([k,"volume"] if k!="volume" else [k],ascending=False).index[:10])
            trades[t]={}
            for k,pool in pools.items():
                b=a.loc[pool].sort_values("score",kind="stable")
                trades[t][k]=dict(zip(b.index,[1/12]*3+[0]*4+[-1/12]*3))
                selections.append(dict(date=t,pool=k,overlap=len(set(pool)&set(fixed)),basket=" ".join(b.index),
                    **b[["volume","age","corr","jump","risk","beta"]].mean().to_dict()))
        for key in pools:
            nav=1.
            qty={}
            curve=[nav]
            cost=funding=0.
            missing=0
            for t,u in zip(dates,dates[1:]):
                if t in trades or u in lists or u==dates[-1]:
                    targets=trades[t][key] if trades.get(t) and u not in lists else {}
                    new={s:v*nav/price.at[t,s] for s,v in targets.items() if v and pd.notna(price.at[t,s])}
                    missing+=sum(v!=0 and s not in new for s,v in targets.items())
                    fee=sum(abs(new.get(s,0)-qty.get(s,0))*price.at[t,s] for s in new.keys()|qty.keys())*.0014
                    cost+=fee
                    nav-=fee
                    qty=new
                for s,q in list(qty.items()):
                    if pd.isna(price.at[u,s]) or pd.isna(paid.at[u,s]) or not valid.at[u,s]:
                        nav-=abs(q)*price.at[t,s]
                        del qty[s]
                        missing+=1
                    else:
                        funding-=q*paid.at[u,s]
                        nav+=q*(price.at[u,s]-price.at[t,s]-paid.at[u,s])
                curve.append(nav)
            weekly=pd.Series(curve,index=dates).resample("W-SUN").last()
            gains=weekly/weekly.shift(fill_value=1)-1
            rows.append(dict(trimmed=(1+gains.sort_values().iloc[:-3]).prod()-1,best=gains.max(),pool=key,year=yr,total=nav-1,dd=max(1-np.array(curve)/np.maximum.accumulate(curve)),funding=funding,
                cost=cost,failures=missing,skips=sum(v is None for v in trades.values())))
    pd.DataFrame(rows).to_csv(O/"pool.csv",index=False)
    pd.DataFrame(selections).to_csv(O/"selection.csv",index=False)

def run():
    files=sorted(D.glob("pool*.txt"))
    events=[]
    lists={}
    for i,file in enumerate(files):
        t=int(file.stem[4:])
        end=int(files[i+1].stem[4:]) if i+1<len(files) else END
        names=json.loads(file.read_bytes())
        lists[pd.Timestamp(t,unit="ms")]=names
        for s in names:
            rows=sum([json.loads(z.read_bytes()) for z in sorted(D.glob(f"rates{t}-{s}-*.json"))],[])
            for a in rows:
                b=a["fundingTime"]//1000*1000
                if t-31*DAY<=b<end:events.append((s,b,float(a["fundingRate"]),float(a["markPrice"] or 0)))
    z=pd.DataFrame(events,columns=["s","t","rate","mark"]).drop_duplicates(["s","t"])
    idx=pd.date_range("2022","2025-12-31")
    names=sorted(set(sum(lists.values(),[])))
    def frame():return pd.DataFrame(index=idx,columns=names,dtype=float)
    price,vol=frame(),frame()
    for s in names:
        a=json.loads((D/(s+".json")).read_bytes())
        v=pd.to_datetime([int(x[0]) for x in a],unit="ms")
        assert v.is_unique
        price.loc[v,s]=[float(x[1]) for x in a]
        vol.loc[v,s]=[float(x[7]) for x in a]
    price=price.where(vol>0)
    z["day"]=pd.to_datetime(z.t,unit="ms").dt.ceil("D")
    z["paid"]=z.rate*z.mark
    z["fallback"]=z.rate*(z.mark==0)
    def panel(k):return z.groupby(["day","s"])[k].sum().unstack().reindex_like(price)
    paid=panel("paid")+panel("fallback")*price.shift()
    valid=panel("rate").notna()
    for s,g in z.groupby("s"):
        gaps=g.sort_values("t").t.diff()>28800000
        valid.loc[g.sort_values("t").loc[gaps,"day"].unique(),s]=False
    volume=vol.replace(0,np.nan).rolling(28).sum().shift(2)
    print(len(names),len(z),sum(z.mark==0),flush=True)
    assess(price,vol,paid,valid,volume,lists,panel("rate"))
if __name__=="__main__":run()

