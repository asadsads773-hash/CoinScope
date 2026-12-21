from alpha7_data import *
import csv,io,zipfile
def archive(s):
    out=[]
    for y in range(2022,2026):
        for m in range(1,13):
            t=f"{y}-{m:02d}"
            uri=f"https://data.binance.vision/data/futures/um/monthly/klines/{s}/1d/{s}-1d-{t}.zip"
            try:
                z=zipfile.ZipFile(io.BytesIO(u.urlopen(uri,timeout=10).read()))
            except OSError as e:
                if getattr(e,"code",0)==404:continue
                raise
            a=[r for r in csv.reader(io.TextIOWrapper(z.open(z.namelist()[0]))) if r[0].isdigit()]
            for r in a:r[0]=int(r[0])
            out+=a
    dest=D/(s+".json")
    if dest.exists():assert out[:len(json.loads(dest.read_bytes()))]==json.loads(dest.read_bytes())
    tmp=dest.with_suffix(".part")
    tmp.write_text(json.dumps(out))
    tmp.replace(dest)
    print(s,len(out),flush=True)
if __name__=="__main__":
    with cf.ThreadPoolExecutor(3) as pool:list(pool.map(archive,sys.argv[1:]))

