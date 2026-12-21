"""Point-in-time quarterly USD-M settlement rosters, including retired contracts."""
import http.client,json,time,datetime as dt,urllib.request as u,concurrent.futures as cf,sys
from pathlib import Path
D=Path("output/alpha07")
END=1767225600000
START=1640995200000
def get(name,uri):
    path=D/(name+".json")
    if path.exists():return json.loads(path.read_bytes())
    for i in range(4):
        try:
            with u.urlopen("https://fapi.binance.com/fapi/v1/"+uri,timeout=12) as f:
                data=json.load(f)
            assert isinstance(data,list)
            with path.open("x") as f:json.dump(data,f)
            return data
        except (OSError,http.client.HTTPException) as e:
            if getattr(e,"code",0) in (418,429):raise
            if i==3:raise
            time.sleep(2**i)
def roster():
    first={}
    for year in range(2022,2026):
        for m in (1,4,7,10):
            t=int(dt.datetime(year,m,1,tzinfo=dt.timezone.utc).timestamp()*1000)
            a=get("list"+str(t),f"fundingRate?startTime={t}&endTime={t+999}&limit=1000")
            assert 100<len(a)<1000
            for x in a:
                s=x["symbol"]
                if s.endswith("USDT") and s.isascii():first.setdefault(s,t)
    return first
def daily(s):
    if (D/(s+".json")).exists():return
    try:
        a=get(s,f"klines?symbol={s}&interval=1d&startTime={START}&endTime={END-1}&limit=1500")
        print(s,len(a),flush=True)
    except (OSError,http.client.HTTPException) as e:
        print("missing",s,e,flush=True)
        if getattr(e,"code",0) in (418,429):raise
    time.sleep(.85)
def funding(s):
    t=START
    for j in range(10):
        a=get("fee"+s+str(j),f"fundingRate?symbol={s}&startTime={t}&endTime={END-1}&limit=1000")
        time.sleep(1.6)
        if len(a)<1000:break
        t=a[-1]["fundingTime"]+1
    print(s,j,flush=True)
if __name__=="__main__":
    fees="--fees" in sys.argv
    symbols=json.loads((D/"eligible.txt").read_bytes()) if fees else roster()
    print("symbols",len(symbols),flush=True)
    with cf.ThreadPoolExecutor(3 if fees else 5) as pool:list(pool.map(funding if fees else daily,symbols))


