from alpha7 import *
from alpha6_match import rounded
from alpha7_shadow import signal
from alpha7_verify import check
import math
def main():
    p,f,r,_=data()
    a=specs(p,r,True)["f7"]
    rows=[]
    for y in ("2022","2023","2024","2025"):
        z=p.loc[y]
        for t in a.loc[y].index:
            ix=r.loc[t-pd.Timedelta(days=7):t].iloc[:-1]
            rates={s:dict(data=[dict(fundingTime=int(j.timestamp()*1000),fundingRate=v) for j,v in ix[s].items()]) for s in COINS}
            assert signal(rates,int(t.timestamp())-14400)==a.loc[t].to_dict()
        for bp in (14,28):
            rows.append(dict(year=y,bp=bp,**rounded(z,f.loc[y],a,bp)))
    pd.DataFrame(rows).to_csv(D/"lots.csv",index=False)
    print("all weekly weights match under four-hour funding aggregation")
if __name__=="__main__":main()
