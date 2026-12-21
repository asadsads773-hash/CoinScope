"""Summarize settled episodes, carry sensitivity, and capture local evidence hashes."""
import hashlib
import json
from pathlib import Path
import subprocess
import numpy as np
import pandas as pd

ROOT = Path("output/alpha02")
SEED = 20261213


def zscore():
    rows = []
    for path in sorted((ROOT/"zscore").glob("*USDT.json")):
        for year, result in json.loads(path.read_bytes()).items():
            episodes = pd.DataFrame(result["episodes"])
            for axis in ("trend","flow","side","carry"):
                for name,group in episodes.groupby(axis):
                    net = group.net.to_numpy()
                    path_net = np.r_[0,net.cumsum()]
                    rows.append(dict(coin=path.stem,year=year,axis=axis,state=name,n=len(net),
                                     net=net.sum(),mean=net.mean(),win=(net>0).mean(),worst=net.min(),
                                     closedDrawdown=max(np.maximum.accumulate(path_net)-path_net)))
            daily = np.array(result["daily"])
            if abs(daily.sum()-result["netUsdt"])>1e-6:
                raise ValueError("Z ledger")
            starts = np.random.default_rng(SEED).integers(len(daily),size=(10000,(len(daily)+6)//7,1))
            sim = daily[(starts+np.arange(7))%len(daily)].reshape(10000,-1)[:,:len(daily)].sum(axis=1)
            rows.append(dict(coin=path.stem,year=year,axis="total",state="all",n=len(episodes),
                             net=daily.sum(),base=result["base"]["netUsdt"],cost=result["costUsdt"],
                             funding=result["fundingUsdt"],worst=episodes.net.min(),dd=result["drawdownUsdt"],
                             lower=np.quantile(sim,.025),upper=np.quantile(sim,.975)))
    pd.DataFrame(rows).to_csv(ROOT/"zsummary.csv",index=False)


def manifest():
    files = [*Path("quant").glob("alpha*.py"),*Path("quant/tests").glob("test_alpha*.py"),
             Path("docs/Alpha02研究约定.md"),*ROOT.glob("*.csv"),*ROOT.glob("*.json"),
             *ROOT.glob("daily/*/*/*.zip"),*ROOT.glob("spot/*/*.zip"),*ROOT.glob("zscore/*.json"),
             ROOT/"execution/report.json",ROOT/"oi/sample28.json"]
    info = dict(id="CS-20261213-02",seed=SEED,head=subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip(),
                hashes={p.as_posix():hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(files)})
    (ROOT/"evidence.lock").write_text(json.dumps(info,indent=2))


if __name__=="__main__":
    zscore()
    manifest()
