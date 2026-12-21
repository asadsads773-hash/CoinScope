"""Consistent copy of research state only. Refuse existing targets."""
import hashlib,json,os,shutil,sqlite3,sys,tempfile
from pathlib import Path
DIRS="alpha02/dev alpha02/daily alpha02/spot alpha02/evidence.lock alpha03/dvol alpha04 alpha05/paper alpha06/freeze2.lock alpha06/shadow2 alpha07/forward".split()
def digest(p):
    with p.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()
def files(root):
    for name in DIRS:
        base=root/name
        if not base.exists():raise FileNotFoundError(base)
        for p in ([base] if base.is_file() else base.rglob("*")):
            if p.is_symlink():raise ValueError(p)
            if p.is_file() and not (p.name.endswith((".log",".lck",".sqlite-wal",".sqlite-shm",".sqlite-journal")) or ".tmp" in p.name):
                yield p.relative_to(root)
def hashes(root):
    return {p.as_posix():digest(root/p) for p in files(root) if not p.name.endswith(".sqlite")}
def validate(root):
    m=json.loads((root/"snapshot.json").read_bytes())
    if m["files"]!=hashes(root) or digest(root/"alpha04/memory.sqlite")!=m["sqlite"]:raise ValueError("snapshot mismatch")
    for name,h in m["source"].items():
        if digest(Path("quant")/name)!=h:raise ValueError("source mismatch "+name)
    print("verified",len(m["files"]),m["sqlite"])
def copy(src,dst,restore=False):
    if dst.exists() or dst==src or any(dst.is_relative_to(src/name) or (src/name).is_relative_to(dst) for name in DIRS):
        raise ValueError("use a new destination outside the input trees")
    if restore:validate(src)
    dst.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dst.parent) as tmp:
        target=Path(tmp)/"state"
        before=hashes(src)
        for key in before:
            (target/key).parent.mkdir(exist_ok=True,parents=True)
            shutil.copyfile(src/key,target/key)
        db="alpha04/memory.sqlite"
        a=sqlite3.connect((src/db).as_uri()+"?mode=ro",uri=True)
        b=sqlite3.connect(target/db)
        try:
            a.backup(b)
            if b.execute("pragma integrity_check").fetchone()!=("ok",):raise ValueError("sqlite integrity")
        finally:a.close();b.close()
        if before!=hashes(src):raise ValueError("source changed, retry")
        source={p.name:digest(p) for p in Path("quant").glob("alpha*.py")}
        (target/"snapshot.json").write_text(json.dumps(dict(files=before,sqlite=digest(target/db),source=source),sort_keys=True))
        validate(target)
        target.rename(dst)
if __name__=="__main__":
    cmd,src,*rest=sys.argv[1:]
    if cmd=="verify":validate(Path(src))
    elif cmd in ("save","restore"):copy(Path(src).resolve(),Path(rest[0]).resolve(),cmd=="restore")
    else:raise SystemExit("save | restore | verify")

