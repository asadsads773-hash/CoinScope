from alpha7 import *
from alpha7_pool import DAY,END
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
    result=[]
    for days in (7,28):
        score=panel("rate").where(valid).rolling(days).sum().shift()
        for size in (10,20,30,50,60):
            for year in range(2022,2026):
                dates=idx[(idx.year==year)&(idx>=pd.Timestamp("2022-02-01"))]
                qty=pd.Series(0.,index=names)
                nav=1.
                path=[nav]
                bad=miss=0
                active=[]
                for t in dates[:-1]:
                    tomorrow=t+pd.Timedelta(days=1)
                    px=price.loc[t]
                    if tomorrow in lists:
                        nav-=(qty.abs()*px).sum()*.0014
                        qty[:]=0
                    elif t.day_of_week==0:
                        pool=lists[max(d for d in lists if d<=t)]
                        top=volume.loc[t,pool].dropna().nlargest(size).index
                        a=score.loc[t,top].dropna().sort_values()
                        active.append(len(a))
                        n=size*3//10
                        target=qty*0
                        if len(a)>=2*n:
                            target[a.index[:n]]=.25/n
                            target[a.index[-n:]]=-.25/n
                        miss+=int(((target!=0)&px.isna()).sum())
                        new=(target*nav/px).fillna(0.)
                        nav-=((new-qty).abs()*px).sum()*.0014
                        qty=new
                    change=price.loc[tomorrow]-px-paid.loc[tomorrow]
                    lost=change.isna()&(qty!=0)
                    bad+=int(lost.sum())
                    nav+=(qty*change).sum()-(qty[lost].abs()*px[lost]).sum()
                    qty[lost]=0
                    path.append(nav)
                path[-1]-=(qty.abs()*price.loc[dates[-1]]).sum()*.0014
                result.append(dict(days=days,size=size,year=year,total=path[-1]-1,dd=max(1-np.array(path)/np.maximum.accumulate(path)),
                    missing_exits=bad,missed=miss,available=np.mean(active)))
    pd.DataFrame(result).to_csv(D/"dynamic.csv",index=False)
if __name__=="__main__":run()

