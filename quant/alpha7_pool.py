from alpha7_data import *
from datetime import date,timedelta
DAY=86400000
def stamp(d):return (d-date(1970,1,1)).days*DAY
def cohort(d):
    t=stamp(d)
    rank={}
    for s,first in roster().items():
        if first>t:continue
        path=D/(s+".json")
        if not path.exists():continue
        candles=json.loads(path.read_bytes())
        values=[float(x[7]) for x in candles if t-29*DAY<=x[0]<t-DAY]
        if len(values)==28 and min(values)>0:rank[s]=sum(values)
    return sorted(rank,key=rank.get,reverse=True)[:60]

def window(args):
    s,t,end=args
    for i in range(3):
        name=f"rates{t}-{s}-{i}"
        if (D/(name+".json")).exists():
            a=json.loads((D/(name+".json")).read_bytes())
        else:
            a=get(name,f"fundingRate?symbol={s}&startTime={begin if i else t-31*DAY}&endTime={end-1}&limit=1000")
            time.sleep(1.45)
        if len(a)<1000:return
        begin=a[-1]["fundingTime"]+1
    raise ValueError(s)
if __name__=="__main__":
    import glob
    for y in [2022,2025,2023,2024]:
        for m in (2,8):
            d=date(y,m,1)
            t=stamp(d)
            end=min(END,stamp(date(y+(m==8),8 if m==2 else 2,1)))
            needed=[s for s,first in roster().items() if first<=t]
            while not all((D/(s+".json")).exists() for s in needed):
                if (D/"daily.done").exists():break
                time.sleep(3)
            top=cohort(d)
            (D/f"pool{t}.txt").write_text(json.dumps(top))
            print(d,len(top),flush=True)
            with cf.ThreadPoolExecutor(3) as pool:list(pool.map(window,[(s,t,end) for s in top]))

