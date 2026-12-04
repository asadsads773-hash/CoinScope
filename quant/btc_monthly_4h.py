"""Compare each 4H preset and bounded neighboring parameters using the project engine."""
from decimal import Decimal, ROUND_DOWN
from functools import partial

from candidate_baseline import candle, ledger
from instruments import valid_swap
from maker_stress import HighFirstMaker, LowFirstMaker
from runner import InputError, SPECS, _run_validated, templates, validate, warmup_count


def variants(fields, baseline):
    yield baseline
    # Adjust the first two numeric controls listed by the project catalog, one at a time.
    active = [field for field in fields
              if field["type"] != "boolean" and field["key"] in baseline
              and baseline[field["key"]] != 0 and field["step"] and field["min"] != field["max"]][:2]
    for field in active:
        key = field["key"]
        current = Decimal(str(baseline[key]))
        step = Decimal(str(field["step"]))
        width = max(step, (abs(current)*Decimal(".1")/step).to_integral_value()*step)
        for sign in (-1,1):
            value = current+sign*width
            if not Decimal(str(field["min"]))<=value<=Decimal(str(field["max"])):
                continue
            yield baseline | {key:int(value) if field["type"]=="integer" else float(value)}

def simulate(template, params, market_rows, history_count, mark, rates, spec, unit, fees):
    request={"instId":"BTC-USDT-SWAP","bar":"4H","templateId":template,"parameters":params,
             "priceTick":float(spec["tickSz"]),"capital":10_000,"rate":0,"slippage":0,
             "size":1,"candles":market_rows,"bars":len(market_rows)}
    defined, validated, settings = validate(request,valid_swap)
    lot, floor, face = (Decimal(spec[key]) for key in ("lotSz","minSz","ctVal"))
    value=face*Decimal(spec.get("ctMult","1"))
    price=Decimal(str(market_rows[history_count-1]["close"]))
    quantity=(Decimal(str(unit))/(price*value*lot)).to_integral_value(rounding=ROUND_DOWN)*lot
    if quantity < floor:
        raise InputError("单位名义金额不足合约最小张数")
    settings["size"]=float(quantity*value)
    results=[]
    for engine in (HighFirstMaker,LowFirstMaker):
        replay=_run_validated(request,defined,validated,settings,history_count,
                              partial(engine, unit=quantity,lot=lot,minimum=floor))
        results.append(ledger(replay["trades"],validated[history_count:],settings["size"],rates,mark,fees))
    return {"net":min(r["netUsdt"] for r in results), "closed":min(r["closedTrades"] for r in results),
            "drawdown":max(r["drawdownUsdt"] for r in results)}

def review_four_hour(market, source, rates, plan):
    left,end=source["start"],source["end"]
    from btc_monthly_market import STEP
    warm=300
    rows=[candle(row) for row in market.candles("4H",left-warm*STEP,end)]
    marks={int(row[0]):Decimal(row[1]) for row in market.candles("4H-mark",left,end)}
    catalog={row["id"]:row for row in templates()["templates"]}
    output=[]

    def evaluate(key, params, a, b, cost, unit):
        history=max(warmup_count(SPECS[key],"4H"), SPECS[key]["minimumBars"]["4H"]-(b-a))
        offset=warm+a
        return simulate(key,params,rows[offset-history:warm+b],history,marks,rates,source["instrument"],unit,cost)

    for key,preset in plan["fourHour"].items():
        base = preset["parameters"]
        unit = preset["unitNotionalUsdt"]
        if key not in catalog:
            output.append({"template":key,"eligible":False,"error":"当前策略目录中没有该模板"})
            continue
        fields=catalog[key]["parameters"]
        limit=plan["trainingBars"]
        normal_cost, stress_cost=plan["fee4hBps"]
        ranking=[]
        for params in variants(fields,base):
            try:
                a=evaluate(key,params,0,limit//2,stress_cost,unit)
                b=evaluate(key,params,limit//2,limit,stress_cost,unit)
                enough=min(a["closed"],b["closed"])>=plan["minFourHourTrainHalf"]
                rank=(enough,min(a["net"],b["net"])>0,min(a["net"],b["net"]), a["net"]+b["net"])
                ranking.append((rank,params,a,b))
            except InputError:
                continue
        if not ranking:
            output.append({"template":key,"eligible":False,"error":"参数或仓位未通过项目回测校验"})
            continue
        rank,params,a,b=max(ranking,key=lambda row:row[0])
        normal=evaluate(key,params,limit,plan["bars"],normal_cost,unit)
        stress=evaluate(key,params,limit,plan["bars"],stress_cost,unit)
        base_later=evaluate(key,base,limit,plan["bars"],stress_cost,unit)
        eligible=rank[0] and rank[1] and min(normal["net"],stress["net"])>0 and stress["closed"]>=plan["minFourHourLater"] \
            and stress["net"]>=base_later["net"]
        output.append({"template":key,"name":catalog[key]["name"],"eligible":eligible,"checked":len(ranking),
                       "parameters":params,"baseline":base,"trainingStress":[a,b],
                       "later":normal,"laterStress":stress,"baselineLaterStress":base_later,
                       "unitNotionalUsdt":unit})
    return output
