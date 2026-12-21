"""Research-only daily derivatives panel. No private endpoints."""
import argparse
import concurrent.futures
import datetime as dt
import hashlib
import io
import json
from pathlib import Path
import urllib.request
import zipfile

ROOT = Path("output/alpha02/oi")
COINS = ["BTCUSDT", "ETHUSDT"]


def download(item):
    coin, date = item
    dest = ROOT / coin / f"{date}.zip"
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file():
        return
    url = f"https://data.binance.vision/data/futures/um/daily/metrics/{coin}/{coin}-metrics-{date}.zip"
    try:
        with urllib.request.urlopen(url, timeout=8) as src:
            raw = src.read()
        with zipfile.ZipFile(io.BytesIO(raw)) as z:
            if len(z.namelist()) != 1 or z.testzip() is not None:
                raise ValueError("zip crc")
        tmp = dest.with_suffix(".part")
        tmp.write_bytes(raw)
        tmp.replace(dest)
    except Exception as exc:
        print(coin, date, str(exc), flush=True)


def jobs():
    for days in [range(1, 5), range(5, 9), range(9, 16), range(16, 29)]:
        for months in [[1, 4, 7, 10], [2, 5, 8, 11], [3, 6, 9, 12]]:
            for day in days:
                for month in months:
                    for year in [2024, 2025]:
                        for coin in COINS:
                            yield coin, dt.date(year, month, day)


def collect(days=8):
    ROOT.mkdir(parents=True, exist_ok=True)
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        list(pool.map(download, (j for j in jobs() if j[1].day <= days)))


def read_panel(coin, days):
    """Use observed 5m metrics at t; decision at t+15m, fill t+30m."""
    import numpy as np
    import pandas as pd
    from scipy.stats import binomtest

    files, hashes = [], {}
    missing = []
    for c, date in jobs():
        if c != coin or date.day > days:
            continue
        file = ROOT / c / f"{date}.zip"
        if not file.exists():
            missing.append(str(date))
            continue
        raw = file.read_bytes()
        hashes[str(file)] = hashlib.sha256(raw).hexdigest()
        frame = pd.read_csv(io.BytesIO(raw), compression='zip')
        assert frame.symbol.eq(coin).all()
        frame.index = pd.to_datetime(frame.create_time, utc=True)
        files.append(frame)
    panel = pd.concat(files).sort_index()
    dup = panel.index.duplicated(keep=False)
    bad_ts = (panel.index != panel.index.floor("5min"))
    quality = dict(missingArchives=missing, rows=len(panel), duplicates=int(dup.sum()),
                   offGrid=int(bad_ts.sum()), expected5m=days*24*288)
    panel = panel.loc[~(dup | bad_ts)]
    def market(kind):
        parts = []
        for file in sorted((ROOT.parent / "dev" / coin / kind).glob("202[45]-*.zip")):
            raw = file.read_bytes()
            hashes[str(file)] = hashlib.sha256(raw).hexdigest()
            parts.append(pd.read_csv(io.BytesIO(raw), compression='zip'))
        data = pd.concat(parts)
        stamp = pd.to_datetime(data.iloc[:, 0], unit='ms', utc=True)
        data.index = stamp
        if not data.index.is_unique or not data.index.is_monotonic_increasing:
            raise ValueError(kind)
        return data
    k = market("klines")
    grid = pd.date_range("2024-01-01", "2026-01-01", inclusive='left', freq="15min", tz="UTC")
    if not grid.equals(k.index) or not k.open.gt(0).all():
        raise ValueError("15m prices")
    rates = market("fundingRate")
    rate_t = rates.index.round("8h")
    if (not rate_t.equals(grid[::32]) or
            abs(rate_t-rates.index).max() >= pd.Timedelta("1min")):
        raise ValueError("funding")
    quality['funding'] = len(rates)
    # Keep trades entirely outside funding events, including both boundaries.
    event = pd.Series(grid.isin(rate_t), index=grid).astype(float)
    event.iloc[-1] = 1
    panel = panel.reindex(grid)
    oi = panel.sum_open_interest.where(panel.sum_open_interest > 0)
    change = np.log(oi / oi.shift(4))
    ret = np.log(k.open / k.open.shift(4))
    def crowd(column):
        ratio = panel[column].where(panel[column] > 0)
        return -np.log(ratio)
    scores = pd.DataFrame(dict(oiFade=-np.sign(ret)*change,
                               globalFade=crowd("count_long_short_ratio"),
                               topFade=crowd("sum_toptrader_long_short_ratio"),
                               priceFade=-ret), index=grid).shift(2)
    rows = []
    for n in [1, 4, 16]:
        before_settlement = event.rolling(n+1).max().shift(-n).eq(0)
        allowed = ((np.arange(len(grid)) % n == (1 % n)) & before_settlement
                   & (k.volume > 0) & (k.volume.shift(-n) > 0))
        target = 1e4*(k.open.shift(-n)/k.open-1)
        data = scores.assign(y=target).loc[allowed].dropna()
        # Split at entry. Settlement exclusion prevents labels crossing the year.
        train, valid = data.loc["2024"], data.loc["2025"]
        for col in scores:
            lo, hi = train[col].quantile([.2, .8])
            if lo >= hi:
                raise ValueError('degenerate score')
            stats = {}
            for name, frame in [('discovery', train), ('validation', valid)]:
                side = (frame[col] > hi).astype(int) - (frame[col] < lo).astype(int)
                gross = (frame.y * side)[side != 0]
                turnover = 2 + frame.y.loc[gross.index] / 1e4
                net = gross - 7 * turnover
                monthly = net.groupby(net.index.month).mean().reindex(range(1, 13))
                positive = int((monthly > 0).sum())
                p = binomtest(positive, monthly.count(), alternative='greater').pvalue
                q = pd.qcut(frame[col].rank(method="first"), 5, labels=False)
                price = frame.priceFade
                partial = float(frame[col].corr(frame.y))
                if col != "priceFade":
                    rho = frame[col].corr(price)
                    bg = frame.y.corr(price)
                    partial = (partial-rho*bg)/np.sqrt((1-rho**2)*(1-bg**2))
                stats[name] = dict(n=len(frame), ic=frame[col].corr(frame.y),
                    rankIC=frame[col].corr(frame.y, method="spearman"), partialIC=partial,
                    quintiles=frame.y.groupby(q).mean().tolist(), trades=len(gross),
                    grossBp=gross.mean(), netBp=net.mean(), stressBp=(gross-14*turnover).mean(),
                    months=monthly.dropna().size, monthlyNetBp=monthly.dropna().to_dict(),
                    monthsPositive=positive, monthSignBonferroni=min(1.,24*p))
            rows.append(dict(coin=coin, holdMinutes=n*15, factor=col, thresholds=[lo,hi], **stats))
    return dict(quality=quality, hashes=hashes, correlations=scores.loc["2024"].corr().to_dict(), rows=rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", nargs="?", default="study", choices=["fetch", "study"])
    parser.add_argument("--days", type=int, default=8, choices=[4, 8, 15, 28])
    args = parser.parse_args()
    if args.mode == "fetch":
        collect(args.days)
        raise SystemExit
    result = {coin: read_panel(coin, args.days) for coin in COINS}
    target = ROOT / f"sample{args.days}.json"
    target.write_text(json.dumps(result, allow_nan=False, indent=2, default=int))

