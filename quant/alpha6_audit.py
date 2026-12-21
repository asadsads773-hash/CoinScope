"""Post-screen falsification, never a new holdout."""
from alpha6 import *

def carry(x):
    a=x.rank(axis=1,method="first")
    return ((a>len(x.columns)-3).astype(float)-(a<=3).astype(float))/6

def run():
    p,f,r,s=data()
    x=-r.rolling(168).sum().shift()
    x=x[(x.index.hour==4)&(x.index.day_of_week==0)]
    x=x.loc["2022":]
    base=carry(x)
    variants={"primary":base,"reverse_ties":carry(x[x.columns[::-1]])[x.columns],
              "half":base*.5,"delay4":base.shift(1,freq="4h"),"delay24":base.shift(1,freq="24h"),
              "fortnight":base.iloc[::2]}
    for c in COINS:
        variants["omit_"+c]=carry(x.drop(columns=c)).reindex(columns=COINS,fill_value=0)
    rows=[]
    for name,w in variants.items():
        for year in ["2022","2023","2024","2025"]:
            for bp in [14,28]:
                h=simulate(p.loc[year],f.loc[year],w,bp/10000)
                wk=(1+h.ret).resample("W-SUN").prod()-1
                rows.append(dict(name=name,year=year,bp=bp,remove_top3=(1+wk.sort_values().iloc[:-3]).prod()-1,
                                 **stats(h)))
    pd.DataFrame(rows).to_csv(ROOT/"audit.csv",index=False)
    # Intra-bar adverse bound using worst extremes simultaneously and funding.
    lows,highs={},{}
    for c in COINS:
        a=json.loads((ROOT/(c+"-klines.json")).read_bytes())
        lows[c]=[float(y[3]) for y in a]
        highs[c]=[float(y[2]) for y in a]
    for year in ["2022","2023","2024","2025"]:
        z=p.loc[year]
        b=base.loc[year]
        adv=pd.DataFrame(lows,index=p.loc["2022":].index).loc[year].where(b.reindex(z.index).ffill()>0,
            pd.DataFrame(highs,index=p.loc["2022":].index).loc[year])
        qty=(b/z.loc[b.index]).reindex(z.index).ffill()
        loss=((adv-z.where(z.index.isin(b.index)[:,None].repeat(10,1)).ffill())*qty).sum(axis=1)
        print(year,"adverse from reset before funding",loss.min())
if __name__=="__main__":run()
