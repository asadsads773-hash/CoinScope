"""Publish only aggregated historical research. No ledgers or credentials."""
import csv
import hashlib
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1]
sources = {}

def read(name):
    p = root / "output" / name
    digest = hashlib.sha256(p.read_bytes()).hexdigest()
    manifest = (p.parent / "manifest.sha256").read_text().splitlines()
    if f"{digest}  output/{name}" not in manifest:
        raise ValueError(f"Unverified research input {name}")
    sources[name] = digest
    with p.open(encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f))

def metrics(row, keys):
    return {k:round(float(row[k]), 9) for k in keys.split()}

def export():
    rows = []
    for n in ("07", "08"):
        for row in read(f"alpha{n}/results.csv"):
            if n == "07" and row["name"] != "core":
                continue
            data = metrics(row, "year bp total dd price funding cost worst trimmed")
            if abs(data["price"] + data["funding"] - data["cost"] - data["total"]) > 1e-6:
                raise ValueError("PnL identity failed")
            rows.append(dict(data, name=row["name"], venue=row["venue"]))
    pools = [dict(metrics(row,"year total dd cost funding trimmed"),name=row["pool"])
             for row in read("alpha08/pool.csv")]
    tests = [dict(metrics(row,"year p"), venue=row["venue"]) for row in read("alpha08/null.csv")]
    out = root / "frontend/src/research-history.json"
    out.write_text(json.dumps(dict(rows=rows,pools=pools,tests=tests,sources=sources),allow_nan=False,indent=1)+"\n")
    print(len(rows),len(pools),len(tests))

if __name__ == "__main__":
    export()
