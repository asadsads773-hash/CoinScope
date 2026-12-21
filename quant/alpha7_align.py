from alpha7 import *
from math import fsum
def run():
    p,f,r,_=data()
    rows=[]
    for venue,(p,f,r) in [("binance",(p,f,r)),("bybit",bybit())]:
        for days in [7,28]:
            a=r.rolling(days*6).apply(fsum,raw=True).shift()
            for timing in ["weekly","delay"]:
                for year in (["2025"] if venue=="bybit" else ["2022","2023","2024","2025"]):
                    z=p.loc[year]
                    if timing=="weekly":
                        b=a.loc[(a.index.day_of_week==0)&(a.index.hour==4)]
                    else:
                        z=z.loc["2022-02-01":]
                        b=a.shift(5).loc[(a.index.day_of_week==0)&(a.index.hour==0)]
                        for t in z.index[(z.index.day==1)&z.index.month.isin([2,8])]:
                            b.loc[t-pd.Timedelta(days=1)]=np.nan
                        b=b.sort_index()
                    rank=b.rank(axis=1,method="first")
                    w=((rank<=3).astype(float)-(rank>7).astype(float))/12
                    for bp in [14,28]:
                        h,n,pos=ledger(z,f.loc[z.index],w,bp)
                        if timing=="delay":
                            v=(1+h.ret).cumprod()
                            h=h.iloc[::6].copy()
                            path=v.iloc[5::6]
                            if path.index[-1]!=v.index[-1]:path=pd.concat([path,v.iloc[-1:]])
                            h.ret=(path/path.shift(fill_value=1)-1).values
                            rows.append(dict(venue=venue,days=days,timing=timing,year=year,bp=bp,total=v.iloc[-1]-1,
                                             dd=(1-path/path.cummax().clip(lower=1)).max()))
                        else:
                            rows.append(dict(venue=venue,days=days,timing=timing,year=year,bp=bp,**report(h)))
    pd.DataFrame(rows).to_csv(D/"aligned.csv",index=False)
if __name__=="__main__":run()
