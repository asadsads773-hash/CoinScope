from alpha8_risk import *
def run():
    p,f,r,_=data()
    w=choices(p,r)
    # No future data dependence on a rebalance boundary.
    t=pd.Timestamp("2025-06-02 04:00")
    q,u=p.copy(),r.copy()
    q.loc[t:]*=1.7
    u.loc[t:]+=.01
    other=choices(q,u)
    for k in w:
        np.testing.assert_allclose(w[k].loc[:t],other[k].loc[:t],atol=1e-10)
        assert w[k].abs().sum(axis=1).max()<=.5000001
    rows=[]
    for y in ["2022","2023","2024","2025"]:
        a=p.loc[y];g=f.loc[y]
        orig=w["base"].loc[y]
        ref,_,_=ledger(a,g,orig,14)
        np.testing.assert_allclose(ref.ret,simulate(a,g,orig,.0014).ret,atol=1e-10)
        for k in ["momentum","neutral","inverse","buffer","squeeze"]:
            target=w[k].loc[y]
            control=orig.mul(target.abs().sum(axis=1)*2,axis=0)
            actual,_,_=ledger(a,g,target,14)
            eq,_,_=ledger(a,g,control,14)
            row=report(actual);b=report(eq)
            rows.append(dict(year=y,name=k,total=row["total"],same_gross=b["total"],excess=row["total"]-b["total"],dd=row["dd"],control_dd=b["dd"]))
    pd.DataFrame(rows).to_csv(O/"controls.csv",index=False)
    print("prefix invariance, target gross, independent PnL reconciliation passed")
if __name__=="__main__":run()
