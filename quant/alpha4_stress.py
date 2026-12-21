"""Current quoted packages. No orders, no assumed closing liquidity."""
import json
from alpha4_options import ROOT,parse,save,payoff,SIZE
from alpha4_forward import verify
from alpha4_combo import bs


def scenario(folder):
    verify(folder/"record.json")
    def read(name):
        return json.loads(json.loads((folder/(name+".json")).read_bytes())["raw"])["result"]
    chain = {r["instrument_name"]:r for r in read("BTC_chain")}
    books = {p.stem[6:]:read(p.stem) for p in folder.glob("depth_*.json")}
    near,far=sorted({k.split("-")[1] for k in books},key=lambda e:parse("BTC-"+e+"-1-C")[0])
    s=next(iter(books.values()))["index_price"]
    days = json.loads((folder/"BTC_chain.json").read_bytes())["exchange"]
    def name(k,cp,e=near):
        return f"BTC-{e}-{k}-{cp}"
    atm=int(next(k for k in books if k.split("-")[1]==near).split("-")[2])
    strikes=sorted({int(k.split("-")[2]) for k in chain if k.split("-")[1]==near})
    def strike(f):
        return min(strikes,key=lambda x:abs(x/s-f))
    a,b,c,d=map(strike,[.9,.95,1.05,1.1])
    if not a<b<atm<c<d:
        raise ValueError("wing grid")
    cross=[(name(atm,x),1) for x in "CP"]
    wings=[(name(a,"P"),1),(name(d,"C"),1)]
    inner=[(name(b,"P"),-1),(name(c,"C"),-1)]
    short=[(n,-1) for n,q in cross]
    plans=dict(longStraddle=cross,shortStraddle=short,shortStrangle=inner,
               condor=inner+wings,fly=short+wings,vertical=[inner[0],wings[0]],
               calendar=[short[0],(name(atm,"C",far),1)],
               diagonal=[short[0],(name(c,"C",far),1)])
    result=[]
    for label,plan in plans.items():
        legs=[]
        for n,q in plan:
            r=chain.get(n)
            if not r or not r["bid_price"] or not r["ask_price"] or r["bid_price"]>r["ask_price"]:
                break
            bid,ask=r["bid_price"],r["ask_price"]
            if n in books:
                book=books[n]
                if min(book["asks"][0][1],book["bids"][0][1])<SIZE:
                    break
                bid,ask=book["bids"][0][0],book["asks"][0][0]
            exp,k,cp=parse(n)
            legs.append((q*SIZE,k,cp,(exp.timestamp()-days)/31536000,r["mark_iv"]/100,bid,ask))
        if len(legs)!=len(plan):
            result.append(dict(slot=folder.name,plan=label,status="missing quote"))
            continue
        for move in (-.5,-.3,-.2,-.1,0,.1,.2,.3,.5):
            spot=s*(1+move)
            for failure in ("normal","ivUp30","spread3","lastLegMissing","halfLast"):
                credit=fee=expiry=marked=roundtrip=0.
                for i,(q,k,cp,t,v,bid,ask) in enumerate(legs):
                    if i==len(legs)-1:
                        q*={"lastLegMissing":0,"halfLast":.5}.get(failure,1)
                    price=ask if q>0 else bid
                    credit-=q*price
                    fee+=abs(q)*min(.0003,.125*price)
                    intrinsic=payoff(k,cp,spot)
                    expiry+=q*intrinsic-abs(q)*min(.00015,.125*intrinsic)
                    roundtrip+=abs(q)*(ask-bid+min(.0003,bid*.125)+min(.0003,ask*.125))
                    model,_=bs(spot,k,cp,v+(.30 if failure=="ivUp30" else 0),t)
                    marked+=q*model-abs(q)*spot*((ask-bid)*(.5 if failure!="spread3" else 1.5)+.0003)
                result.append(dict(slot=folder.name,plan=label,status="snapshot",legs=" ".join(x[0] for x in plan),
                    shock=move,failure=failure,index=s,creditBTC=credit,entryFeeBTC=fee,
                    roundTripUSD=roundtrip*s,modelCloseUSD=marked+(credit-fee)*spot,
                    sameExpiryUSD=None if label in ("calendar","diagonal") else (credit-fee+expiry)*spot))
    return result


if __name__=="__main__":
    save("stress.csv",[r for p in sorted((ROOT/"forward").glob("*/record.json")) for r in scenario(p.parent)])
