"""Read only archived public OKX data. Never cross the 2026 H1 holdout."""
import argparse, datetime as dt, hashlib, json, time, urllib.parse, subprocess
from pathlib import Path

START = int(dt.datetime(2026,7,1,tzinfo=dt.timezone.utc).timestamp()*1000)
STEP = 14400000
SYMBOLS = ("BTC","XAU","QQQ")

def fetch(folder, opener, path, **params):
    url = "https://www.okx.com/api/v5/"+path+"?"+urllib.parse.urlencode(params)
    file = folder/(hashlib.sha256(url.encode()).hexdigest()+".json")
    if not file.exists():
        for retry in range(3):
            try:
                time.sleep(.32)
                body = subprocess.check_output([*opener,url])
                if json.loads(body)["code"]!="0":
                    raise ValueError(body[:150])
                file.write_bytes(body)
                break
            except (OSError,ValueError,subprocess.CalledProcessError):
                if retry==2: raise
                time.sleep(2**retry)
    return json.loads(file.read_bytes())["data"]

def collect(folder, opener, symbol, end, lower=START):
    if not START<=lower<end:
        raise ValueError('invalid research dates')
    inst = symbol+"-USDT-SWAP"
    rows, funding = {}, {}
    meta=fetch(folder,opener,"public/instruments",instType="SWAP",instId=inst)
    assert len(meta)==1 and meta[0]["instId"]==inst
    for path,dest in [("market/history-candles",rows),("public/funding-rate-history",funding)]:
        cursor=end
        for _ in range(16):
            args=dict(instId=inst,before=lower-1,after=cursor,limit=100)
            if dest is rows: args["bar"]="4H"
            page=fetch(folder,opener,path,**args)
            if not page: break
            for item in page:
                stamp=int(item[0] if dest is rows else item["fundingTime"])
                if not lower<=stamp<cursor or stamp in dest: raise ValueError((inst,path,stamp,cursor))
                if dest is rows:
                    if stamp%STEP or item[8]!="1": raise ValueError("invalid candle")
                elif item["instId"]!=inst: raise ValueError("funding symbol")
                dest[stamp]=item
            cursor=min(dest)
            if cursor<=lower or len(page)<100: break
    data=dict(instId=inst,cutoff=end,metadata=meta[0],bars=[rows[t] for t in sorted(rows)],funding=[funding[t] for t in sorted(funding)])
    raw=json.dumps(data,sort_keys=True).encode()
    (folder/(symbol+".json")).write_bytes(raw)
    print(inst,len(rows),len(funding),meta[0]["state"],hashlib.sha256(raw).hexdigest(),flush=True)

if __name__=="__main__":
    ap=argparse.ArgumentParser()
    ap.add_argument("--proxy")
    ap.add_argument("--rolling", action="store_true")
    ap.add_argument("--out",type=Path,required=True)
    opts=ap.parse_args()
    opts.out.mkdir(exist_ok=True,parents=True)
    mark=opts.out/"cutoff"
    if not mark.exists(): mark.write_text(str(int(time.time()*1000)//STEP*STEP))
    end=int(mark.read_text())
    if end<=START or end>time.time()*1000: raise ValueError("invalid cutoff")
    op=["curl","-fsS","--max-time","15"]+(["--proxy",opts.proxy] if opts.proxy else [])
    for name in SYMBOLS: collect(opts.out,op,name,end,max(START,end-96*6*STEP) if opts.rolling else START)
