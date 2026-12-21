"""NautilusTrader event replay on confirmed 4H bars. No venue connection."""
from datetime import datetime, timezone
from decimal import Decimal
from types import SimpleNamespace

from nautilus_trader.backtest.engine import BacktestEngine
from nautilus_trader.config import BacktestEngineConfig, LoggingConfig
from nautilus_trader.model.currencies import BTC, USDT
from nautilus_trader.model.data import Bar, BarType, CustomData, DataType
from nautilus_trader.model.enums import AccountType, OmsType, OrderSide
from nautilus_trader.model.identifiers import ClientId, InstrumentId, Symbol, Venue
from nautilus_trader.model.instruments import CryptoPerpetual
from nautilus_trader.model.objects import Money, Price, Quantity
from nautilus_trader.trading.strategy import Strategy

from candidate_baseline import BASE_COST_BPS, STEP, STRESS_COST_BPS, SYMBOL, ledger, time_string


def perpetual(spec):
    tick = Price.from_str(spec['tickSz'])
    lot = Quantity.from_str(spec['lotSz'])
    return CryptoPerpetual(
        instrument_id=InstrumentId(Symbol(SYMBOL), Venue('OKX')), raw_symbol=Symbol(SYMBOL),
        base_currency=BTC, quote_currency=USDT, settlement_currency=USDT, is_inverse=False,
        price_precision=tick.precision, size_precision=lot.precision,
        price_increment=tick, size_increment=lot, lot_size=lot,
        min_quantity=Quantity.from_str(spec['minSz']), multiplier=Quantity.from_str(spec['ctVal']),
        ts_event=0, ts_init=0,
    )


class CrossReplay(Strategy):
    """Submit at the signal close, expire residual orders after one bar."""

    def __init__(self, instrument, bar_type, decisions, units, scenario, empty_bar_clock=False):
        super().__init__()
        self.contract = instrument
        self.series = bar_type
        self.decisions = decisions
        self.units = Decimal(str(units))
        self.scenario = scenario
        self.empty_bar_clock = empty_bar_clock
        self.fills = []
        self.position_units = Decimal(0)
        self.attempts = 0
        self.submitted = 0
        self.order_times = {}
        self.failures = []

    def on_start(self):
        self.subscribe_bars(self.series)
        if self.empty_bar_clock:
            self.subscribe_data(DataType(Bar), client_id=ClientId('EMPTY-BAR'))

    def on_data(self, bar):
        self.on_bar(bar)

    def on_bar(self, bar):
        self.cancel_all_orders(self.contract.id)
        stamp = bar.ts_event // 1_000_000
        decision = self.decisions.get(stamp - STEP if self.scenario == 'delay' else stamp)
        if decision is None:
            return
        direction, allowed = decision
        if self.position_units * direction > 0:
            return
        target = self.units if allowed else Decimal(0)
        if allowed:
            self.attempts += 1
            if self.scenario == 'miss' and self.attempts % 3 == 0:
                target = Decimal(0)
            if self.scenario == 'half':
                lot = self.contract.size_increment.as_decimal()
                target = (target // (2 * lot)) * lot
                if target < self.contract.min_quantity.as_decimal():
                    target = Decimal(0)
        amount = abs(self.position_units) + target
        if not amount:
            return
        price = bar.close.as_decimal() - direction * self.contract.price_increment.as_decimal()
        order = self.order_factory.limit(
            instrument_id=self.contract.id,
            order_side=OrderSide.BUY if direction > 0 else OrderSide.SELL,
            quantity=self.contract.make_qty(amount), price=self.contract.make_price(price),
            post_only=True,
        )
        signal_time = stamp - STEP if self.scenario == 'delay' else stamp
        self.order_times[order.client_order_id] = signal_time, stamp
        self.submitted += 1
        self.submit_order(order)

    def on_order_denied(self, event):
        self.failures.append(str(event.reason))

    def on_order_rejected(self, event):
        self.failures.append(str(event.reason))

    def on_order_filled(self, event):
        # Nautilus timestamps its synthetic OHLC ticks at the bar close. Charge funding
        # on the pre-fill position at the fill bar's open, as in the vn.py ledger.
        close = event.ts_event // 1_000_000
        stamp = close - STEP
        signal_time, submitted = self.order_times[event.client_order_id]
        if stamp != submitted:
            raise ValueError('Synthetic fill outside the one-bar order lifetime')
        buy = event.order_side == OrderSide.BUY
        amount = event.last_qty.as_decimal()
        self.position_units += amount if buy else -amount
        self.fills.append(dict(datetime=time_string(stamp), fillBarClose=time_string(close),
                               signalAt=time_string(signal_time), submittedAt=time_string(submitted),
                               direction='LONG' if buy else 'SHORT',
                               price=float(event.last_px), volume=float(amount)))


def replay(rows, spec, decisions, contracts, rates, marks, scenario='normal'):
    instrument = perpetual(spec)
    series = BarType.from_str(f'{instrument.id}-4-HOUR-LAST-EXTERNAL')
    events = []
    empty_bars = []
    bars = []
    for row in rows:
        start = int(row[0])
        end_ns = (start + STEP) * 1_000_000
        prices = [instrument.make_price(Decimal(value)) for value in row[1:5]]
        volume = instrument.make_qty(Decimal(row[5]))
        bar = Bar(series, *prices, volume, end_ns, end_ns)
        if volume.as_decimal():
            events.append(bar)
        else:
            # Still expire orders and take decisions, without manufacturing
            # synthetic OHLC trade ticks on a bar which had no executions.
            empty_bars.append(CustomData(DataType(Bar), bar))
        bars.append(SimpleNamespace(datetime=datetime.fromtimestamp(start / 1000, timezone.utc),
                                    close_price=float(row[4])))
    engine = BacktestEngine(config=BacktestEngineConfig(
        logging=LoggingConfig(bypass_logging=True), run_analysis=False))
    try:
        engine.add_venue(venue=instrument.id.venue, oms_type=OmsType.NETTING,
                         account_type=AccountType.MARGIN, starting_balances=[Money(10_000, USDT)])
        engine.add_instrument(instrument)
        if events:
            engine.add_data(events)
        if empty_bars:
            engine.add_data(empty_bars, client_id=ClientId('EMPTY-BAR'))
        # Each independent window starts flat. A crossover closing exactly at the
        # window's open belongs to the previous window, even in the delay scenario.
        decisions_in_window = {t: decision for t, decision in decisions.items()
                               if int(rows[0][0]) < t <= int(rows[-1][0]) + STEP}
        strategy = CrossReplay(instrument, series, decisions_in_window, contracts, scenario, bool(empty_bars))
        engine.add_strategy(strategy)
        engine.run()
        if strategy.failures:
            raise RuntimeError(f'Nautilus order failed: {strategy.failures[0]}')
        args = strategy.fills, bars, float(spec['ctVal']), rates, marks
        return {'orders': strategy.submitted, 'trades': strategy.fills,
                'base': ledger(*args, BASE_COST_BPS), 'stress': ledger(*args, STRESS_COST_BPS)}
    finally:
        engine.dispose()
