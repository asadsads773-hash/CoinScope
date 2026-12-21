"""Public, low-rate connectivity smoke test. Optional websockets==15.0.1."""
import concurrent.futures,json,time,urllib.request
feeds={
"Binance":("https://fapi.binance.com/fapi/v1/time","wss://fstream.binance.com/market/ws/btcusdt@aggTrade",None),
"Bybit":("https://api.bybit.com/v5/market/time","wss://stream.bybit.com/v5/public/linear",dict(op="subscribe",args=["tickers.BTCUSDT"])),
"OKX":("https://www.okx.com/api/v5/public/time","wss://ws.okx.com:8443/ws/v5/public",dict(op="subscribe",args=[dict(channel="tickers",instId="BTC-USDT")])),
"Deribit":("https://www.deribit.com/api/v2/public/get_time","wss://www.deribit.com/ws/api/v2",dict(jsonrpc="2.0",id=1,method="public/subscribe",params=dict(channels=["ticker.BTC-PERPETUAL.100ms"])))}
def check(name):
    url,ws,sub=feeds[name]
    try:
        with urllib.request.urlopen(url,timeout=10) as f:
            obj=json.load(f)
            stamp=float({"Binance":lambda:obj["serverTime"],"OKX":lambda:obj["data"][0]["ts"],"Bybit":lambda:obj["time"],"Deribit":lambda:obj["result"]}[name]())
            if abs(stamp/1000-time.time())>30:raise ValueError("clock")
            print(name,"REST",f.status,"quota",f.headers.get("X-MBX-USED-WEIGHT-1M",f.headers.get("X-Bapi-Limit-Status","unknown")),flush=True)
        ok=True
    except Exception as e:
        print(name,"REST",type(e).__name__,getattr(e,"code",None),flush=True)
        ok=False
    try:
        from websockets.sync.client import connect
        with connect(ws,open_timeout=10,close_timeout=2) as conn:
            if sub:conn.send(json.dumps(sub))
            count=0
            end=time.monotonic()+15
            while count<3 and time.monotonic()<end:
                a=json.loads(conn.recv(timeout=8))
                if a.get("data") or a.get("params",{}).get("data") or a.get("e")=="aggTrade":count+=1
            print(name,"WS messages",count,flush=True)
            return ok and count==3
    except Exception as e:
        print(name,"WS",type(e).__name__,flush=True)
        return False
with concurrent.futures.ThreadPoolExecutor(4) as pool:
    raise SystemExit(int(not all(list(pool.map(check,feeds)))))

