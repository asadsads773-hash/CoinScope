"""Read-only experiment registry. Cannot promote any trading account."""
from hashlib import sha256
from pathlib import Path
import json
import subprocess
import pandas as pd

ROOT = Path("output/alpha03")
STAGES = ["hypothesis","data","pilot","development","independent","robustness","frozen",
          "shadow","paper","manual_review"]
GATES = ["mechanism","coverage","costs","replication","unseen","stress","one_time_test",
         "shadow_match","paper_match"]


def stage(evidence):
    if evidence.get("invalidated"):
        return "review"
    if evidence.get("rejected"):
        return "retired"
    if evidence.get("blocked"):
        return "paused"
    for i,gate in enumerate(GATES):
        if evidence.get(gate) is not True:
            return STAGES[i]
    return STAGES[-1]


def register():
    cap = pd.read_csv(ROOT/"capital.csv")
    spread = pd.read_csv(ROOT/"spread.csv")
    vol = pd.read_csv(ROOT/"dvol/audit.csv")
    phase = pd.read_csv(ROOT/"transfer.csv")
    crowd = pd.read_csv(ROOT/"crowd.csv")
    if (len(cap),len(spread),len(vol),len(phase),len(crowd))!=(80,4,16,288,40):
        raise ValueError("incomplete experiment")
    subset = cap[cap.year==2025]
    tasks = []
    def add(name,priority,stop,reason):
        evidence = dict(rejected=bool(stop),blocked=not bool(stop))
        tasks.append(dict(name=name,priority=priority,stage=stage(evidence),reason=reason))
    add("BTC DVOL",1,False,"missing historical executable option chain and collateral path")
    add("carry",2,False,"positive before hurdle, venue failure and margin risks")
    add("AI paired forward",3,False,"no time-isolated timestamped paired predictions")
    add("ETH DVOL",4,False,"uncertain variance premium")
    add("crowd transfer",5,phase.query("coin=='ETHUSDT' and venue=='bybit'")["mean"].median()<=0,
        "negative median transfer")
    add("perp spread",6,spread.netBp.max()<=0,"negative both directions")
    for i,name in enumerate(["rotate28","rotate84","basis","positive","budget","guard"]):
        values = subset.pivot(index=["venue","coin"],columns="mode",values="stressBp")
        add(name,i+7,(values[name]<=values.hold).all(),"no stress improvement over holding")
    return tasks


if __name__=="__main__":
    tasks = register()
    paths = [*Path("quant").glob("alpha3*.py"),Path("quant/tests/test_alpha3.py"),
             Path("docs/Alpha03协议.md"),Path("output/alpha02/evidence.lock"),
             Path("quant/alpha_panel.py"),Path("quant/alpha_checks.py"),
             Path("output/btc-event-backtest-3000/snapshot.json"),
             Path("frontend/src/data/quantRealPresets.json")]
    paths += [p for p in ROOT.rglob("*") if p.suffix in {".csv",".gz",".json"}]
    item = dict(id="CS-20261213-03",git=subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip(),
                seed=20261213,independent=False,heldOutEligible=False,queue=tasks,
                hashes={p.as_posix():sha256(p.read_bytes()).hexdigest() for p in sorted(paths)})
    (ROOT/"evidence.lock").write_text(json.dumps(item,indent=2))
