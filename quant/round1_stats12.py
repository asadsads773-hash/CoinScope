"""Attribution for non-overlapping, fully settled local V12 research periods.

Amounts are in USDT. Returns, exposure and losses are fractions of initial
capital, except for drawdown, which is relative to each running equity peak.
"""
from math import ceil, expm1, fsum, isclose, isfinite, log1p
from statistics import pstdev


YEAR_MS = 365 * 86_400_000
_FIELDS = ("price", "fees", "slippage", "funding", "gross", "signed",
           "marketReturn", "benchmark", "trades", "heldMs")


def _finite(*values):
    if not all(type(v) in (float, int) and isfinite(v) for v in values):
        raise ValueError("expected finite numbers")


def summarize(periods, capital, start, end, reference):
    """Reconcile periodic paths with cash flows and charge the entire capital.

    reference is a signed market exposure fixed *before* this sample. Each
    period's path is cumulative P&L relative to its own start. The externally
    costed equal-gross benchmark is distinct from the price decomposition.
    The alpha field is a selection residual, not a test of independent alpha.
    """
    _finite(capital, start, end, reference)
    if capital <= 0 or end <= start:
        raise ValueError("invalid capital or time interval")

    periods = list(periods)
    if not periods:
        raise ValueError("no observations")
    period_pnl = []
    peak = equity = capital
    dd = 0.0
    for row in periods:
        _finite(*(row[k] for k in _FIELDS))
        if min(row["fees"], row["slippage"], row["gross"], row["heldMs"]) < 0:
            raise ValueError("negative friction, gross exposure or holding time")
        if abs(row["signed"]) > row["gross"] + 1e-9:
            raise ValueError("signed exposure exceeds gross")
        if type(row["trades"]) is not int or row["trades"] < 0:
            raise ValueError("invalid trade count")
        path = row["path"]
        if not path:
            raise ValueError("missing period path")
        _finite(*path)
        pnl = fsum((row["price"], row["funding"], -row["fees"], -row["slippage"]))
        if not isclose(path[-1], pnl, rel_tol=1e-10, abs_tol=1e-8):
            raise ValueError("period P&L differs from marks")
        for mark in path:
            value = equity + mark
            peak = max(peak, value)
            dd = max(dd, (peak - value) / peak)
        period_pnl.append(pnl)
        equity += pnl

    span = end - start
    if fsum(r["heldMs"] for r in periods) > span:
        raise ValueError("overlapping holding periods")
    years = span / YEAR_MS
    usage = fsum(r["gross"] * (r["heldMs"] / span) for r in periods) / capital
    net = fsum(period_pnl)
    rate = net / capital
    # Match the prior research convention: average the worst ceil(n * 5%) periods.
    count = ceil(len(periods) / 20)
    tail = max(0.0, -fsum(sorted(period_pnl)[:count]) / count / capital)
    annual = None
    if years >= 1 and dd < 1 and rate > -1:
        annual = expm1(log1p(rate) / years)
    costs = {str(k): net - capital * (k / 100) * years for k in (0, 3, 5, 8)}

    price = fsum(r["price"] for r in periods)
    market = reference * fsum(r["marketReturn"] for r in periods)
    timing = fsum((r["signed"] - reference) * r["marketReturn"] for r in periods)
    alpha = fsum(r["price"] - r["signed"] * r["marketReturn"] for r in periods)
    fees = fsum(r["fees"] for r in periods)
    slippage = fsum(r["slippage"] for r in periods)
    funding = fsum(r["funding"] for r in periods)
    if not isclose(net, fsum((market, timing, alpha, funding, -fees, -slippage)),
                   rel_tol=1e-10, abs_tol=1e-8):
        raise ValueError("attribution does not reconcile")
    benchmark = fsum(r["benchmark"] for r in periods)
    result = dict(net=net, rate=rate, dd=dd, tail=tail, usage=usage,
                  trades=sum(r["trades"] for r in periods),
                  price=price, market=market, timing=timing, alpha=alpha,
                  fees=fees, slippage=slippage, funding=funding,
                  benchmark=benchmark, excess=net - benchmark,
                  stability=pstdev(period_pnl) / capital,
                  efficiency=rate / usage if usage else 0.0)
    _finite(*result.values(), *costs.values())
    if annual is not None:
        _finite(annual)
    return dict(result, annual=annual, capitalCosts=costs)


def rank_key(stats):
    """Ascending training-only order. Eligibility is a separate decision.

    Avoid ruin and capital losses first. A period with no trades cannot win
    over profitable evidence on the strength of its zero loss tail alone.
    """
    return (stats["dd"] >= 1, stats["net"] < 0, not stats["trades"],
            stats["tail"], -stats["capitalCosts"]["5"], stats["dd"],
            stats["stability"], -stats["efficiency"], -stats["rate"])
