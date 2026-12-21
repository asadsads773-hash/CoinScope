"""Concentration, jump-capital diagnostics and hard evidence lock."""
from pathlib import Path
import json
import subprocess
import pandas as pd
from alpha4_engine import R,sha


def risk():
    d=pd.read_csv(R/"stress.csv")
    d=d[d.sameExpiryUSD.notna()].copy()
    out=[]
    for (slot,name),g in d.groupby(["slot","plan"]):
        base=g[g.failure=="normal"]
        partial=g[g.failure=="lastLegMissing"]
        s=base["index"].iloc[0]
        at=base.set_index("shock").sameExpiryUSD
        shock=base[base.shock!=0]
        worst=max(0,-at.min())
        broken=max(0,-partial.sameExpiryUSD.min())
        # USD loss converted at the stressed price, not the initial BTC mark.
        btc=(-g.sameExpiryUSD/(s*(1+g.shock))).max()
        out.append(dict(slot=slot,plan=name,flat=at[0],down50=at[-.5],up50=at[.5],
                        lossGridUSD=worst,missingWingLossUSD=broken,gridReserveBTC=max(0,btc),
                        markShockLoss=max(0,-g.modelCloseUSD.min()),
                        spread3flat=g[(g.shock==0)&(g.failure=="spread3")].modelCloseUSD.iloc[0]))
    pd.DataFrame(out).to_csv(R/"capital_floor.csv",index=False)
    short=d[(d.failure=="normal")&d.plan.isin(["shortStraddle","shortStrangle","fly","condor"])]
    short.groupby(["slot","shock"]).sameExpiryUSD.sum().to_csv(R/"joint_shock.csv")


if __name__=="__main__":
    risk()
    files=[p for p in R.rglob("*") if p.is_file() and p.suffix not in (".sqlite",".lock",".log")]
    files.extend(Path("quant").glob("alpha4*"))
    files.extend([Path("docs/Alpha04协议.md"),Path("compose.alpha04.yaml"),Path("quant/tests/test_alpha4.py"),
                  Path("output/alpha03/evidence.lock"),R/"tests.log",R/"finalskip.log",R/"finalrun.log"])
    data=dict(id="CS-20261213-04",head=subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip(),
              hashes={p.as_posix():sha(p) for p in sorted(files)})
    (R/"evidence.lock").write_text(json.dumps(data,indent=2))
    assert all(sha(Path(k))==v for k,v in data["hashes"].items())
    print(len(data["hashes"]))
