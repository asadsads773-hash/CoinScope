"""Offline cash-and-carry counterfactuals. All flow columns are USDT per coin."""
import json
from pathlib import Path
import numpy as np
import pandas as pd
from alpha_panel import COINS, market
from alpha_checks import spot

OUT = Path("output/alpha03")
MODES = ("flat","hold","rotate28","rotate84","positive","basis","budget","guard")


def hourly(coin, m, cash, venue):
    if venue == "bybit":
        def series(key):
            v = json.loads((OUT/"bybit"/coin/(key+".json")).read_text())
            return pd.Series(list(v.values()),index=pd.to_datetime([int(k) for k in v],unit="ms"))
        perp, mark, rates = map(series, ("kline","mark-price-kline","funding"))
    else:
        perp = m.open.iloc[::4].where(m.volume.iloc[::4]>0)
        mark = m.mark.iloc[::4]
        rates = m.rate.iloc[::32]
    h = pd.DataFrame(dict(perp=perp,mark=mark))
    h["cash"] = cash
    h["rate"] = rates
    if rates.isna().any() or not rates.index.equals(h.index[::8]) or h.mark.isna().any():
        raise ValueError("settlement coverage")
    h["forecast"] = rates.rolling(21).sum().reindex(h.index).ffill().shift(1)*4
    h["basis"] = (perp/cash-1).reindex(h.index).shift(1)
    h["flow"] = h.rate.fillna(0)*h.mark
    return h


def decisions(h,mode):
    state = False
    entry = 0.
    pos = []
    for i,row in enumerate(h.itertuples()):
        if i==len(h)-1:
            state = False
        elif i%24==0:
            budget = row.forecast > .0056+.06*28/365
            target = {"hold":True,"flat":False,"rotate28":True,"rotate84":True,
                      "positive":row.forecast>0,"basis":row.basis>0,
                      "budget":budget,"guard":budget}[mode]
            if mode=="guard" and state and prev > 1.25*entry:
                target = False
            if np.isfinite(row.cash+row.perp):
                if target and not state:
                    entry = row.perp
                state = target
        pos.append(int(state))
        prev = row.mark
    return pd.Series(pos,index=h.index)


def simulate(h,mode):
    pos = decisions(h,mode)
    prior = pos.shift(fill_value=0)
    rotate = pd.Series(False,index=h.index)
    if mode.startswith("rotate"):
        rotate = (np.arange(len(h))%(24*int(mode[6:]))==0)&(prior*pos>0)
    change = pos-prior
    legs = change.abs()+2*rotate
    if h.loc[legs>0,["cash","perp"]].isna().any().any():
        raise ValueError("unpriced trade")
    gross = h.cash.iloc[0]+h.perp.iloc[0]
    margin = h.perp.iloc[0]
    capital = gross+margin*.5
    funding = prior*h.flow
    spot_flow = -change*h.cash.fillna(0)
    short_flow = change*h.perp.fillna(0)
    turnover = legs*(h.cash+h.perp).fillna(0)
    fees = turnover*.0014
    wallet = (short_flow+funding-legs*h.perp.fillna(0)*.0014).cumsum()-pos*h.mark
    free = margin*1.5+wallet-.01*pos*h.mark
    shock = free-.303*pos*h.mark
    equity = (spot_flow+short_flow+funding-fees).cumsum()+pos*(h.cash-h.mark)
    exit_value = equity-pos*(h.cash+h.mark)*.0014
    net = equity.iloc[-1]
    flow = funding.sum()
    basis = (spot_flow+short_flow).sum()
    if not np.isclose(net,flow+basis-fees.sum()) or pos.iloc[-1]:
        raise ValueError("ledger mismatch")
    bp = 10000/capital
    # Acquisition fee paid from buffer. Charge it to collateral when spot cash is exhausted.
    spot_balance = h.cash.iloc[0]+(spot_flow-legs*h.cash.fillna(0)*.0014).cumsum()
    free += spot_balance.clip(upper=0)
    shock += spot_balance.clip(upper=0)
    invalid = free<=0
    ledger = pd.DataFrame(dict(spot=h.cash,perp=h.perp,mark=h.mark,position=pos,legs=legs,
                               funding=funding,spotCashflow=spot_flow,shortNotionalFlow=short_flow,
                               fees=fees,netEquity=equity,exitPnl=exit_value,freeMargin=free,shockFree=shock))
    report = dict(hours=int(pos.sum()),orders=int(legs.sum()*2),unpriced=int(equity.isna().sum()),
                  capital=capital,gross=gross,margin=margin,net=net,fees=fees.sum(),basis=basis,funding=flow,
                  baseBp=(net+fees.sum()/2)*bp,stressBp=net*bp,grossCapitalBp=net/gross*10000,
                  marginOnlyBp=net/margin*10000,breakevenFeeBp=(basis+flow)*10000/turnover.sum() if turnover.sum() else None,
                  freeMin=free.min(),failHours=invalid.sum(),shockHours=(shock<=0).sum(),
                  unbufferedFailHours=(free<=margin*.5).sum(),drawdownBp=(exit_value.cummax().clip(lower=0)-exit_value).max()*bp,
                  worstHourBp=exit_value.diff().min()*bp,
                  **{f"hurdle{k}":net*bp-100*k*(len(h)-1)/8760 for k in (0,3,5,8)})
    return ledger,report


def main():
    summaries, forecasts = [],[]
    for coin in COINS:
        m = market(coin)[0]
        cash = spot(coin)
        for venue in ("binance","bybit"):
            full = hourly(coin,m,cash,venue)
            for year in sorted(set(full.index.year)):
                first = pd.Timestamp(year,1,1,1)
                h = full.loc[first:first+pd.Timedelta(days=336)].copy()
                if len(h)!=8065:
                    raise ValueError("coverage")
                fwd = full.rate.fillna(0).rolling(672).sum().shift(-672).reindex(h.index)
                errors = (h.forecast-fwd).iloc[::672].dropna()
                rates = h.rate.dropna()
                forecasts.append(dict(coin=coin,venue=venue,year=year,maeBp=errors.abs().mean()*1e4,
                    persistence=rates.autocorr(),positiveToNegative=((rates.shift()>0)&(rates<0)).sum(),
                    basisMedianBp=h.basis.median()*1e4,basisP01=h.basis.quantile(.01)*1e4,
                    basisP99=h.basis.quantile(.99)*1e4))
                for mode in MODES:
                    ledger,row = simulate(h,mode)
                    # Actual one-hour hedge delay at position transitions, including final exit.
                    change = ledger.position.diff().fillna(ledger.position)
                    difference = full.perp.shift(-1).reindex(h.index)-h.perp
                    lag = (change-.0014*ledger.legs)*difference
                    row["lagDeltaBp"] = lag.sum()*1e4/row["capital"] if lag[ledger.legs!=0].notna().all() else np.nan
                    summaries.append(dict(coin=coin,year=year,venue=venue,mode=mode,**row))
                    ledger.to_csv(OUT/"hourly"/f"{coin}-{venue}-{year}-{mode}.csv.gz",float_format="%.9g",
                                  compression={"method":"gzip","mtime":0})
    pd.DataFrame(summaries).to_csv(OUT/"capital.csv",index=False)
    pd.DataFrame(forecasts).to_csv(OUT/"forecasts.csv",index=False)


if __name__=="__main__":
    (OUT/"hourly").mkdir(parents=True,exist_ok=True)
    main()
