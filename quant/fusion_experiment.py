"""Matched vn.py, VectorBT, NautilusTrader and Qlib comparison on one snapshot."""
from hashlib import sha256
from importlib.metadata import version
import json


def filtered_strategy(allowed, observed, fills):
    from candidate_baseline import STEP, time_string, timestamp
    from vnpy_ctastrategy.strategies.double_ma_strategy import DoubleMaStrategy

    class FilteredDoubleMa(DoubleMaStrategy):
        def on_bar(self, bar):
            self.stamp = timestamp(bar.datetime.isoformat())
            super().on_bar(bar)
            if self.trading and self.am.inited:
                if self.fast_ma0 > self.slow_ma0 and self.fast_ma1 < self.slow_ma1:
                    observed.add((self.stamp, 1))
                if self.fast_ma0 < self.slow_ma0 and self.fast_ma1 > self.slow_ma1:
                    observed.add((self.stamp, -1))

        def buy(self, *args, **kwargs):
            return super().buy(*args, **kwargs) if self.stamp in allowed else []

        def short(self, *args, **kwargs):
            return super().short(*args, **kwargs) if self.stamp in allowed else []

        def on_trade(self, trade):
            if self.cta_engine.high_first:
                fills.append({'bar': time_string(timestamp(trade.datetime.isoformat())),
                              'signalAt': time_string(self.stamp + STEP), 'direction': trade.direction.name,
                              'offset': trade.offset.name, 'price': trade.price, 'units': trade.volume})

    return FilteredDoubleMa


def summarize(windows):
    return {key: round(sum(w[key]['netUsdt'] for w in windows), 6) for key in ('base', 'stress')} | {
        'closedTrades': sum(w['stress']['closedTrades'] for w in windows),
        'maxWindowDrawdown': max(w['stress']['drawdownUsdt'] for w in windows),
        'orders': sum(w['orders'] for w in windows),
        'windows': windows,
    }


def entry_attribution(data, fills, windows, rates, marks):
    """Trace each entry to a close or the same window's marked exit."""
    from candidate_baseline import (STRESS_COST_BPS, WARM_RESERVE, WINDOW, time_string, timestamp)

    entries = []
    for index, window in enumerate(windows):
        first = WARM_RESERVE + index * WINDOW
        end = timestamp(window['to'])
        last = float(data['candles'][first + WINDOW - 1][4])
        quantity = float(data['instrument']['ctVal']) * window['paths']['highFirst']['contracts']
        trades = [t for t in fills if window['from'] <= t['bar'] < window['to']]
        for offset, trade in enumerate(trades):
            if trade['offset'] != 'OPEN':
                continue
            exit_fill = trades[offset + 1] if offset + 1 < len(trades) else None
            exit_price = exit_fill['price'] if exit_fill else last
            exit_time = timestamp(exit_fill['bar']) if exit_fill else end
            position = quantity if trade['direction'] == 'LONG' else -quantity
            start = timestamp(trade['bar'])
            funding = -position * sum(float(marks[t] * rate) for t, rate in rates.items()
                                      if start < t <= exit_time and t < end)
            turnover = quantity * (trade['price'] + exit_price)
            cost = turnover * STRESS_COST_BPS / 10000
            net = position * (exit_price - trade['price']) + funding - cost
            entries.append({'signalAt': trade['signalAt'], 'markedExit': exit_fill is None,
                            'direction': trade['direction'], 'exitAt': time_string(exit_time),
                            'entryPrice': trade['price'], 'exitPrice': exit_price, 'fundingUsdt': funding,
                            'turnoverUsdt': turnover, 'costUsdt': cost, 'stressNetUsdt': net})
    return entries


def trade_diagnostics(entries, windows):
    """Attribute stress P&L on the high-first path, including its terminal marks."""
    total = sum(entry['stressNetUsdt'] for entry in entries)
    recorded = sum(w['paths']['highFirst']['stress']['netUsdt'] for w in windows)
    if abs(total - recorded) > len(windows) * 0.000001:
        raise ValueError('Trade attribution does not reconcile to the high-first ledger')
    marks = [entry for entry in entries if entry['markedExit']]
    marked_net = sum(entry['stressNetUsdt'] for entry in marks)
    best = max((entry['stressNetUsdt'] for entry in entries), default=0)
    turnover = sum(entry['turnoverUsdt'] for entry in entries)
    gross = total + sum(entry['costUsdt'] for entry in entries)
    return {
        'closedNetUsdt': round(total - marked_net, 6),
        'markedNetUsdt': round(marked_net, 6),
        'markedExits': len(marks),
        'withoutBestUsdt': round(total - max(0, best), 6),
        'breakEvenCostBps': round(gross / turnover * 10000, 6) if turnover else None,
    }


def run_experiment(data, source_digest=None, depth=None):
    """Dispatch bounded fusion experiments without loading the legacy heavy runtime.

    Legacy callers retain the original vn.py/Qlib comparison. Multi-factor fusion callers use
    the standard-library implementation and never start ``fusion_worker``.
    """
    if isinstance(data, dict) and data.get("experimentType") == "MULTI_FACTOR_FUSION_V1":
        if depth is not None:
            raise ValueError("Multi-factor fusion does not accept depth replay")
        from multifactor_fusion import (ALGORITHM_VERSION, LEGACY_ALGORITHM_VERSION,
                                        run_legacy_multifactor_experiment,
                                        run_multifactor_experiment)
        requested_version = data.get("algorithmVersion", ALGORITHM_VERSION)
        if requested_version == ALGORITHM_VERSION:
            return run_multifactor_experiment(data)
        if requested_version == LEGACY_ALGORITHM_VERSION:
            return run_legacy_multifactor_experiment(data)
        raise ValueError("unsupported multi-factor fusion algorithm version")
    return _run_legacy_experiment(data, source_digest, depth)


def _run_legacy_experiment(data, source_digest=None, depth=None):
    from candidate_baseline import (BAR, STEP, STRESS_COST_BPS, SYMBOL, WARM_RESERVE, WINDOW, compare,
                                    time_string, timestamp, validate_snapshot)
    from fusion_depth import check_entry
    from fusion_plan import ATR_MULTIPLE, CASES, HORIZON, PLAN
    from fusion_replay import replay
    from fusion_signals import signals

    rates, marks = validate_snapshot(data)
    digest = source_digest or sha256(json.dumps(data, ensure_ascii=False, separators=(',', ':')).encode()).hexdigest()
    events, folds = signals(data['candles'])
    observed = {key: set() for key in CASES}
    fills = {key: [] for key in CASES}
    groups = []
    for key in CASES:
        allowed = {e['barOpen'] for e in events if e['allow'][key]}
        strategy = filtered_strategy(allowed, observed[key], fills[key])
        groups.append((key, 'double-ma', key, strategy))
    report = compare(data, digest, groups)
    expected = {(e['barOpen'], e['direction']) for e in events}
    for key, actual in observed.items():
        if actual != expected:
            raise ValueError(f'VectorBT/vn.py crossover mismatch for {key}: {sorted(actual ^ expected)}')
    runs = {}
    entries = {}
    for result in report['scenarios']:
        key = result['templateId']
        decisions = {e['barOpen'] + STEP: (e['direction'], e['allow'][key]) for e in events}
        replays = {}
        for scenario in ('normal', 'delay', 'miss', 'half'):
            windows = []
            for index, window in enumerate(result['windows']):
                first = WARM_RESERVE + index * WINDOW
                rows = data['candles'][first:first + WINDOW]
                units = window['paths']['highFirst']['contracts']
                windows.append(replay(rows, data['instrument'], decisions, units, rates, marks, scenario))
            replays[scenario] = summarize(windows)
        entries[key] = entry_attribution(data, fills[key], result['windows'], rates, marks)
        runs[key] = {
            'allowed': sum(e['allow'][key] for e in events),
            'vnBase': round(sum(min(path['base']['netUsdt'] for path in w['paths'].values())
                                for w in result['windows']), 6),
            'vnStress': result['stressNetUsdt'], 'closedTrades': result['closedTrades'],
            'maxWindowDrawdown': result['drawdownUsdt'], 'vnHighFirstFills': fills[key],
            'tradeDiagnostics': trade_diagnostics(entries[key], result['windows']),
            'nautilus': replays,
        }
    by_time = {event['signalAt']: event for event in events}
    for key, run in runs.items():
        run['stressDelta'] = round(run['vnStress'] - runs['baseline']['vnStress'], 6)
        skipped = [entry for entry in entries['baseline'] if not by_time[entry['signalAt']]['allow'][key]]
        run['skippedBaseline'] = {
            'missedProfit': round(sum(max(e['stressNetUsdt'], 0) for e in skipped), 6),
            'avoidedLoss': round(sum(max(-e['stressNetUsdt'], 0) for e in skipped), 6),
            'associatedCost': round(sum(e['costUsdt'] for e in skipped), 6),
            'entries': skipped,
        }
    checks = []
    if depth:
        for event in events:
            stamp = event['barOpen'] + STEP
            path = depth / f'{stamp}.jsonl'
            if not path.is_file():
                continue
            index = (event['barOpen'] - data['start']) // STEP
            window = report['scenarios'][0]['windows'][index // WINDOW]
            units = window['paths']['highFirst']['contracts']
            checks.append(check_entry(path, data['instrument'], data['candles'][WARM_RESERVE + index],
                                      event['direction'], units))
        if not checks:
            raise ValueError('No matching order book files for this snapshot')
    return {'plan': PLAN, 'instId': SYMBOL, 'bar': BAR, 'from': report['from'], 'to': report['to'],
            'inputSha256': digest, 'versions': {name: version(name) for name in
                                                ('vectorbt', 'nautilus_trader', 'pyqlib')},
            'atrCostMultiple': ATR_MULTIPLE, 'forecastBars': HORIZON, 'folds': folds,
            'signals': events, 'matched': len(expected), 'depthChecks': checks,
            'baselineEntries': entries['baseline'], 'runs': runs, 'vnpy': report}
