"""Post-hoc executable-side snapshots. Cannot establish actual fills."""
import json
from alpha4_forward import BASE,verify
from alpha4_options import SIZE,save


def side_cost(book,q,extra=0):
    raw,amount=book["asks" if q>0 else "bids"][0]
    if amount<abs(q):
        raise ValueError("insufficient displayed size")
    price=raw+(extra if q>0 else -extra)
    if price<=0:
        raise ValueError("invalid limit")
    return -price*q,abs(q)*min(.0003,price*.125)


def quotes(folder):
    verify(folder/"record.json")
    return {p.stem[6:]:json.loads(json.loads(p.read_bytes())["raw"])["result"]
            for p in folder.glob("depth_*.json")}


def compare(a,b):
    entry,exit=quotes(a),quotes(b)
    names=sorted(entry.keys()&exit.keys())
    result=[]
    for expiry in sorted({n.split("-")[1] for n in names}):
        legs=[n for n in names if n.split("-")[1]==expiry]
        if len(legs)!=2 or len({n.split("-")[2] for n in legs})!=1:
            continue
        for direction in (1,-1):
            for stress in (0,.0005):
                cash=fees=0
                for books,sign in ((entry,direction),(exit,-direction)):
                    for n in legs:
                        change,cost=side_cost(books[n],SIZE*sign,stress)
                        cash+=change
                        fees+=cost
                result.append(dict(first=a.name,last=b.name,expiry=expiry,direction=direction,extra=stress,
                    elapsed=(exit[legs[0]]["timestamp"]-entry[legs[0]]["timestamp"])/1000,
                    grossBTC=cash,feesBTC=fees,netBTC=cash-fees,netUSD=(cash-fees)*exit[legs[0]]["index_price"]))
    return result


if __name__=="__main__":
    slots=sorted(p.parent for p in BASE.glob("*/record.json"))
    save("crossed.csv",[row for a,b in zip(slots,slots[1:]) if int(b.name)-int(a.name)==1 for row in compare(a,b)])
