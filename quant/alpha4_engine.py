"""Bounded research queue. Only allowlisted local replay and audit jobs."""
import argparse,hashlib,json,os,sqlite3,subprocess,sys,time
from pathlib import Path
import numpy as np
import pandas as pd
from alpha3_crowd import bootstrap
from alpha3_registry import stage
from alpha4_forward import verify

R = Path("output/alpha04")
P = Path("quant")
POLICY = dict(seed=20261213,confirmatory=False,budgetSeconds=180,maxJobs=10,timeout=60,
              attempts=2,independent=False,maxReadBytes=500_000_000)
LOCK = Path("docs/Alpha04协议.md")
OUTPUTS = dict(vol=[],prints=["prints.csv"],combo=["combos.csv","hedge.csv.gz"],
               stress=["stress.csv"],basis=["futures/results.csv"],direction=["recovery.csv"],
               crossed=["crossed.csv"])


def sha(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()


def fingerprint(files,params):
    hashes = {p.as_posix():sha(p) for p in sorted(set(files))}
    return hashlib.sha256(json.dumps([hashes,params],sort_keys=True).encode()).hexdigest(),hashes


def tasks():
    common = [LOCK,Path(__file__),P/"alpha3_registry.py",P/"alpha3_crowd.py"]
    history = list((R/"history").glob("*.prints"))+[R/"history/delivery.json"]
    observed = [p for record in (R/"forward").glob("*/record.json") for p in record.parent.glob("*.json")]
    local = [P/"alpha4_fetch.py",P/"alpha4_options.py"]
    market = [P/"alpha_panel.py",Path("output/alpha02/evidence.lock")]
    extra = []
    if len(list((R/"forward").glob("*/record.json")))>=2:
        extra.append(("crossed",15,2,observed+common+local+[P/"alpha4_forward.py",P/"alpha4_crossed.py"],"alpha4_crossed"))
    return extra+[
        ("vol",12,1,[Path("output/alpha03/dvol/windows.csv"),Path("output/alpha03/dvol/audit.csv")]+common,None),
        ("prints",9,2,history+common+local,"alpha4_options"),
        ("combo",15,8,history+common+local+market+[P/"alpha4_combo.py"],"alpha4_combo"),
        ("stress",16,4,observed+common+local+[P/"alpha4_stress.py",P/"alpha4_forward.py",P/"alpha4_combo.py"],"alpha4_stress"),
        ("basis",9,4,list((R/"futures").glob("*.zip"))+common+market+[P/"alpha4_basis.py",P/"alpha_checks.py"],"alpha4_basis"),
        ("direction",8,6,common+local+market+[P/"alpha4_recovery.py"],"alpha4_recovery")]


def audit(name):
    if name=="crossed":
        d=pd.read_csv(R/"crossed.csv")
        if not np.allclose(d.grossBTC-d.feesBTC,d.netBTC) or not (d.elapsed>0).all():
            raise ValueError("paired flow or timing")
        return dict(state="paused",pairs=len(d),mean=d.groupby("extra").netUSD.mean().to_dict(),
                    why="quoted sides only, no simultaneous fill guarantee")
    if name=="vol":
        d=pd.read_csv("output/alpha03/dvol/windows.csv").query("coin=='BTCUSDT'")
        stats=pd.read_csv("output/alpha03/dvol/audit.csv").query("coin=='BTCUSDT' and series=='perp15'")
        return dict(state="paused",annual=d.groupby("year").gap.mean().to_dict(),
                    # Sensitivity only. Searches differ and were not prespecified together.
                    bonferroni156={r.kind:min(1,r.p*156) for r in stats.itertuples()},
                    why="prior search sensitivity; no replicating price")
    if name=="stress":
        last=None
        for p in sorted((R/"forward").glob("*/record.json")):
            record=verify(p)
            if record["previous"]!=last or not record["complete"]:
                raise ValueError("forward chain")
            last=sha(p)
        d=pd.read_csv(R/"stress.csv")
        if last is None or d.empty:
            raise ValueError("missing quotes")
        d=d[d.slot==d.slot.max()]
        return dict(state="paused",worst=d.groupby(["plan"]).sameExpiryUSD.min().dropna().to_dict(),
                    why="no realized path or margin schedule")
    if name=="prints":
        d=pd.read_csv(R/"prints.csv")
        if len(d)!=48 or not d.month.is_unique:
            raise ValueError("incomplete months")
        return dict(state="paused",coverage=d.reason.value_counts().to_dict(),why="no simultaneous bid and ask")
    if name=="combo":
        d=pd.read_csv(R/"combos.csv",dtype={"id":str})
        if not np.allclose(d.optionUSD+d.hedgeGross-d.hedgeCost+d.funding,d.netUSD):
            raise ValueError("ledger mismatch")
        if d.duplicated(["id","mode"]).any() or d.groupby("id").size().ne(7).any():
            raise ValueError("missing paired modes")
        clusters=d.groupby(["combo","mode"]).netUSD.mean().unstack()
        return dict(state="paused",groupCount=len(clusters),means=d.groupby("mode").netUSD.mean().to_dict(),
                    equalStructure=clusters.mean().to_dict(),why="dependent prints, no entry control")
    d=pd.read_csv(R/("futures/results.csv" if name=="basis" else "recovery.csv"))
    if name=="basis":
        d=d.query("reason=='ok'")
        key="after3"
    else:
        d=d.query("year==2025 and name=='recover'")
        key="stress"
    metrics={}
    for c,g in d.groupby("coin"):
        v=g[key].dropna()
        if len(v)<5:
            raise ValueError("insufficient coverage")
        metrics[c]=dict(n=len(v),mean=v.mean(),noBest=(v.sum()-v.max())/(len(v)-1),
                        bootstrap95=list(bootstrap(v)[:2]))
    if len(metrics)!=2:
        raise ValueError("missing market")
    reject=all(x["mean"]<=0 for x in metrics.values())
    return dict(state=stage(dict(rejected=reject,blocked=not reject)),metrics=metrics,
                why="negative cost-adjusted mean" if reject else "no independent test")


def run():
    start=time.monotonic()
    R.mkdir(parents=True,exist_ok=True)
    db=sqlite3.connect(R/"memory.sqlite",timeout=5)
    db.execute("create table if not exists runs (id text primary key,name text,state text,tries integer,updated real,details text)")
    jobs=[]
    for name,value,cost,files,script in tasks():
        if name in ("direction","basis","combo"):
            files += [p for p in Path("output/alpha02/dev").glob("*/*/*.zip")]
            files += list(Path("output/alpha02/daily").glob("*/*/*.zip"))
        if name=="basis":
            files += list(Path("output/alpha02/spot").glob("*/*.zip"))
        if sum(p.stat().st_size for p in files)>POLICY["maxReadBytes"]:
            raise ValueError("input budget")
        key,hashes=fingerprint(files,dict(**POLICY,job=name))
        previous=db.execute("select details from runs where name=? and state='done' order by updated desc limit 1",(name,)).fetchone()
        old=json.loads(previous[0])["files"] if previous else {}
        novelty=sum(old.get(k)!=v for k,v in hashes.items())/len(hashes)
        jobs.append((value*(1+novelty)/cost,name,key,hashes,script))
    count=0
    for score,name,key,hashes,script in sorted(jobs,reverse=True):
        remaining=POLICY["budgetSeconds"]-(time.monotonic()-start)
        if count>=POLICY["maxJobs"] or remaining<2:
            break
        db.execute("begin immediate")
        old=db.execute("select state,tries,updated,details from runs where id=?",(key,)).fetchone()
        if old and old[0]=="done":
            outputs=json.loads(old[3]).get("outputs",{})
            if any(not Path(p).is_file() or sha(Path(p))!=v for p,v in outputs.items()):
                db.commit()
                raise ValueError("output drift; preserve and review before resuming "+name)
        if old and (old[0]=="done" or old[1]>=POLICY["attempts"] or
                    (old[0]=="running" and time.time()-old[2]<POLICY["timeout"]+15)):
            db.commit()
            print("skip",name)
            continue
        meta=dict(files=hashes,score=score,policy=POLICY,script=script)
        db.execute("insert or replace into runs values(?,?,?,?,?,?)",
                   (key,name,"running",1 if not old else old[1]+1,time.time(),json.dumps(meta)))
        db.commit()
        count+=1
        try:
            if script:
                result=subprocess.run([sys.executable,str(P/(script+".py"))],capture_output=True,text=True,
                                      timeout=min(remaining,POLICY["timeout"]))
                if result.returncode:
                    raise RuntimeError(result.stderr[-700:])
            meta["result"]=audit(name)
            meta["outputs"]={str(R/p):sha(R/p) for p in OUTPUTS[name]}
            state="done"
        except Exception as exc:
            meta["error"]=str(exc)
            state="failed"
        db.execute("update runs set state=?,updated=?,details=? where id=?",(state,time.time(),json.dumps(meta),key))
        db.commit()
        print(state,name,meta.get("error",""),flush=True)
    latest={}
    for _,name,key,_,_ in jobs:
        entry=db.execute("select state,details from runs where id=?",(key,)).fetchone()
        data=json.loads(entry[1]) if entry else {}
        latest[name]=dict(id=key,status=entry[0] if entry else "pending",
                          result=data.get("result",data.get("error")))
    db.close()
    (R/"queue.json").write_text(json.dumps(latest,indent=2))
    lines=["# Alpha 04","", "|Task|Run|Decision|Evidence|","|---|---|---|---|"]
    for name,item in latest.items():
        result=item["result"]
        state=result.get("state") if isinstance(result,dict) else "review"
        lines.append(f"|{name}|{item['status']}|{state}|{item['id'][:12]}|")
    (R/"status.md").write_text("\n".join(lines)+"\n")
    print("executed",count)
    if any(v["status"]=="failed" for v in latest.values()):
        raise SystemExit(1)


if __name__=="__main__":
    run()
