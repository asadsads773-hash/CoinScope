"""CS-20261213-02E. Fixed development-snapshot, offline vn.py execution audit."""
from collections import Counter
from decimal import Decimal, ROUND_HALF_UP
from hashlib import sha256
import json
from pathlib import Path
from subprocess import check_output
from unittest.mock import patch

import candidate_baseline as cb
from development_audit import FOUR, SHORT, crosscheck
from maker_stress import HighFirstMaker, LowFirstMaker
from vnpy.trader.constant import Offset

OUT = Path('output/alpha02/execution')
STEP15 = cb.STEP // 16
TEMPLATES = ('boll-channel', 'turtle-signal', 'zscore-reversion', 'atr-rsi')
MODES = ('full', 'lag15', 'missThird', 'halfOpen')


def groups(data, short):
    quality = crosscheck(data, short)
    if quality['mismatches']:
        raise ValueError('Mismatched 4H and 15m OHLCV')
    parts = {int(r[0]): tuple(map(float, r[1:6])) for r in short['candles']}
    start = max(data['start'], ((min(parts) + cb.STEP - 1) // cb.STEP) * cb.STEP)
    end = min(data['end'], short['end'] // cb.STEP * cb.STEP)
    if start >= end:
        raise ValueError('No usable overlap')
    return {t: [parts[t + i*STEP15] for i in range(16)] for t in range(start, end, cb.STEP)}


class SubBarMaker(HighFirstMaker):
    def __init__(self, *args, children, mode, high_first, audit):
        super().__init__(*args)
        if mode not in MODES:
            raise ValueError(mode)
        self.children, self.execution_mode, self.high_first, self.audit = children, mode, high_first, audit

    def new_bar(self, bar):
        # Keep parent timestamps for cb.ledger. Funding is charged at 4H opens
        # to the old position. Only matching sees the sub-bars, never the CTA.
        self.bar, self.datetime = bar, bar.datetime
        stamp = cb.timestamp(bar.datetime.isoformat())
        for i, (opening, high, low, close, volume) in enumerate(self.children[stamp]):
            if not volume or (self.execution_mode == 'lag15' and i == 0):
                continue
            self.bucket = stamp + i * STEP15
            previous = opening
            middle = (high, low) if self.high_first else (low, high)
            for point in (opening, *middle, close):
                self._reference = point
                self._observe_point(previous, point)
                previous = point
        self._reference = bar.close_price
        self.strategy.on_bar(bar)
        self.update_daily_close(bar.close_price)

    def _record_fill(self, order, volume, price, *, terminal=True):
        # Stress only orders that would otherwise fill, once per order.
        stats = self.audit['counts']
        stats['eligible'] += 1
        if self.execution_mode == 'missThird' and stats['eligible'] % 3 == 0:
            stats['missed'] += 1
            self.cancel_limit_order(self.strategy, order.vt_orderid)
            return
        if self.execution_mode == 'halfOpen' and order.offset == Offset.OPEN:
            lots = (Decimal(str(volume)) * self.unit / self.lot).to_integral_value(rounding=ROUND_HALF_UP)
            qty = (lots // 2) * self.lot
            if qty < self.minimum:
                stats['belowMinimum'] += 1
                self.cancel_limit_order(self.strategy, order.vt_orderid)
                return
            stats['partial'] += 1
            volume = float(qty / self.unit)
        trade = super()._record_fill(order, volume, price, terminal=terminal)
        self.audit['fills'].append(dict(bucket=cb.time_string(self.bucket), order=trade.orderid,
                                        units=volume, price=price, direction=order.direction.name,
                                        offset=order.offset.name, positionUnits=self.strategy.pos))
        return trade


def compare(data, short):
    funding, marks = cb.validate_snapshot(data)
    children = groups(data, short)
    start, end = min(children), max(children) + cb.STEP
    first = cb.WARM_RESERVE + (start-data['start'])//cb.STEP
    rows = [cb.candle(r) for r in data['candles']]
    sequences = Counter()
    for parts in children.values():
        hi = max(range(16), key=lambda i: parts[i][1])
        lo = min(range(16), key=lambda i: parts[i][2])
        sequences['highFirst' if hi < lo else 'lowFirst' if lo < hi else 'same15m'] += 1
    result = dict(startUTC=cb.time_string(start), endExclusiveUTC=cb.time_string(end), bars=len(children),
                  firstExtreme=sequences, fundingEvents=sum(start <= t < end for t in funding),
                  singleSideBps=[cb.BASE_COST_BPS, cb.STRESS_COST_BPS], runs={})
    with patch.object(cb, 'WINDOW', len(children)):
        for key in TEMPLATES:
            runs = result['runs'][key] = {}
            for label, engine in [('high', HighFirstMaker), ('low', LowFirstMaker)]:
                runs['4H-'+label] = cb.evaluate(key, rows, first, data['instrument'], funding, marks, engine)
                for mode in MODES:
                    audit = dict(counts=Counter(), fills=[])
                    def factory(*args):
                        return SubBarMaker(*args, children=children, mode=mode, high_first=label == 'high', audit=audit)
                    metrics = cb.evaluate(key, rows, first, data['instrument'], funding, marks, factory)
                    if len(audit['fills']) != metrics['stress']['fills']:
                        raise RuntimeError('Mismatch in event count')
                    runs[mode+'-'+label] = {**metrics, **audit}
    return result


if __name__ == '__main__':
    paths = [FOUR, SHORT, Path(__file__), *[Path('quant')/(k+'.py') for k in
             ('candidate_baseline', 'development_audit', 'maker_stress', 'robustness', 'runner', 'strategies')]]
    report = compare(json.loads(FOUR.read_bytes()), json.loads(SHORT.read_bytes()))
    report.update(id='CS-20261213-02E', gitHead=check_output(['git','rev-parse','HEAD'], text=True).strip(),
                  sha256={str(p): sha256(p.read_bytes()).hexdigest() for p in paths})
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT/'report.json').write_text(json.dumps(report, allow_nan=False, indent=2), encoding='utf-8')

