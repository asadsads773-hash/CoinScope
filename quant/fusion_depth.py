"""Optional, bounded L2 execution check for individual 4H signal entries."""
import json
from decimal import Decimal
from itertools import islice

from nautilus_trader.backtest.engine import BacktestEngine
from nautilus_trader.config import BacktestEngineConfig, LoggingConfig
from nautilus_trader.model.currencies import USDT
from nautilus_trader.model.data import Bar, BarType, BookOrder, OrderBookDelta, OrderBookDeltas, TradeTick
from nautilus_trader.model.enums import AccountType, AggressorSide, BookAction, BookType, OmsType, OrderSide, RecordFlag
from nautilus_trader.model.identifiers import TradeId
from nautilus_trader.model.objects import Money

from candidate_baseline import STEP, SYMBOL, time_string
from fusion_replay import CrossReplay, perpetual


class DepthEntry(CrossReplay):
    def on_order_filled(self, event):
        self.fills.append({'timestamp': event.ts_event // 1_000_000,
                           'price': float(event.last_px), 'contracts': float(event.last_qty)})


def depth_events(stream, instrument, signal_bar):
    """Normalized, chronologically merged OKX books and trades, one record per line."""
    sequence = None
    last = 0
    last_book = None
    trade_ids = set()
    sent = False
    trade_count = 0
    signal = signal_bar.ts_event // 1_000_000
    for line in stream:
        row = json.loads(line)
        stamp = int(row['ts'])
        if row['instId'] != SYMBOL or stamp < last or stamp > signal + STEP:
            raise ValueError('Unexpected symbol or event time')
        if stamp > signal and not sent:
            if last_book is None or signal - last_book > 1000:
                raise ValueError('Missing book at signal close')
            yield signal_bar
            sent = True
        last = stamp
        ns = stamp * 1_000_000
        if row['type'] == 'trade':
            if sequence is None or row['side'] not in ('buy', 'sell'):
                raise ValueError('Invalid trade before book or missing aggressor')
            side = AggressorSide.BUYER if row['side'] == 'buy' else AggressorSide.SELLER
            trade_id = str(row['tradeId'])
            if not trade_id or trade_id in trade_ids:
                raise ValueError('Missing or duplicate trade ID')
            trade_ids.add(trade_id)
            price, size = checked_level(instrument, row['px'], row['sz'])
            if not size:
                raise ValueError('Trade size must be positive')
            yield TradeTick(instrument.id, instrument.make_price(price), instrument.make_qty(size),
                            side, TradeId(trade_id), ns, ns)
            trade_count += int(sent)
            continue
        snapshot = sequence is None
        if snapshot:
            if row['type'] != 'snapshot' or not row['bids'] or not row['asks']:
                raise ValueError('Expected a two-sided initial snapshot')
        elif row['type'] != 'update' or int(row['prevSeqId']) != sequence:
            raise ValueError('Book sequence gap')
        current = int(row['seqId'])
        if current < 0 or (sequence == current and (row['bids'] or row['asks'])):
            raise ValueError('Invalid book sequence for changed levels')
        sequence = current
        last_book = stamp
        deltas = [OrderBookDelta.clear(instrument.id, sequence, ns, ns)] if snapshot else []
        levels = [(side, level) for key, side in [('bids', OrderSide.BUY), ('asks', OrderSide.SELL)]
                  for level in row[key]]
        for index, (side, level) in enumerate(levels):
            price, size = checked_level(instrument, *level[:2])
            if snapshot and not size:
                raise ValueError('Empty level in initial book')
            action = BookAction.ADD if snapshot else BookAction.UPDATE
            order = BookOrder(side, instrument.make_price(price), instrument.make_qty(size), 0)
            flags = int(RecordFlag.F_LAST) if index == len(levels) - 1 else 0
            deltas.append(OrderBookDelta(instrument.id, action if size else BookAction.DELETE,
                                         order, flags, sequence, ns, ns))
        if deltas:
            yield OrderBookDeltas(instrument.id, deltas)
    if not sent or not trade_count:
        raise ValueError('Missing post-signal transactions')


def checked_level(instrument, price, size):
    price, size = Decimal(price), Decimal(size)
    if (not price.is_finite() or not size.is_finite() or price <= 0 or size < 0
            or price % instrument.price_increment.as_decimal() or size % instrument.size_increment.as_decimal()):
        raise ValueError('Invalid price or size for contract increments')
    return price, size


def check_entry(path, spec, row, direction, contracts):
    instrument = perpetual(spec)
    series = BarType.from_str(f'{instrument.id}-4-HOUR-LAST-EXTERNAL')
    signal = int(row[0]) + STEP
    ns = signal * 1_000_000
    prices = [instrument.make_price(Decimal(value)) for value in row[1:5]]
    bar = Bar(series, *prices, instrument.make_qty(Decimal(row[5])), ns, ns)
    engine = BacktestEngine(config=BacktestEngineConfig(logging=LoggingConfig(bypass_logging=True), run_analysis=False))
    try:
        engine.add_venue(venue=instrument.id.venue, oms_type=OmsType.NETTING, account_type=AccountType.MARGIN,
                         starting_balances=[Money(10_000, USDT)], book_type=BookType.L2_MBP,
                         bar_execution=False, trade_execution=True, queue_position=True, liquidity_consumption=True)
        engine.add_instrument(instrument)
        strategy = DepthEntry(instrument, series, {signal: (direction, True)}, contracts, 'normal')
        engine.add_strategy(strategy)
        with path.open(encoding='utf-8') as stream:
            events = depth_events(stream, instrument, bar)
            while batch := list(islice(events, 2048)):
                end = batch[-1].ts_event // 1_000_000
                # Nautilus validates each add_data batch by its first record type.
                engine.add_data(batch, validate=False)
                engine.run(streaming=True)
                engine.clear_data()
        engine.end()
        if strategy.submitted != 1:
            raise ValueError('Depth signal order missing')
        return {'signalAt': time_string(signal), 'observedUntil': time_string(end),
                'contracts': contracts, 'fills': strategy.fills, 'rejections': strategy.failures}
    finally:
        engine.dispose()
