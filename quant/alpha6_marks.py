from alpha6_data import *
def mark(c):
    path=ROOT/(c+"-mark.json")
    if path.exists():return
    t=1640995200000
    end=1700000000000
    out={}
    for beg,last,period in [(t,end,"4h")]+([(1667952000000,1668902400000,"1h")] if c=="SOL" else []):
        while beg<last:
            for i in range(4):
                try:
                    with urllib.request.urlopen(f"https://fapi.binance.com/fapi/v1/markPriceKlines?symbol={c}USDT&interval={period}&startTime={beg}&endTime={last-1}&limit=1000",timeout=15) as f:part=json.load(f)
                    break
                except OSError:
                    if i==3:raise
                    time.sleep(2**i)
            if not part: break
            out.update({r[0]//1000:r[1] for r in part})
            beg=part[-1][6]+1
            time.sleep(.5)
    with path.open("x") as f:json.dump(out,f)
if __name__=="__main__":
    with concurrent.futures.ThreadPoolExecutor(2) as pool:list(pool.map(mark,COINS))
