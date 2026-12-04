"""Protective BTC execution model for local replay. This engine has no order transport."""

from datetime import timedelta
from decimal import ROUND_CEILING, ROUND_DOWN, ROUND_FLOOR

from maker_stress import HighFirstMaker
from robustness import ContractDatasetEngine
from trade_ledger import TradeLedger, ZERO, decimal
from vnpy.trader.constant import Direction, Offset


class ProtectedBtcMaker(HighFirstMaker):
    def __init__(self, warmup, *, exchange, limits, funding, high_first):
        super().__init__(warmup, 1, exchange["lotSz"], exchange["minSz"])
        self.high_first = high_first
        self.limits = {key: decimal(value) for key, value in limits.items()}
        self.ledger = TradeLedger(exchange["ctVal"])
        self.funding = funding
        self.peak = self.limits["capitalUsdt"]
        self.max_drawdown = ZERO
        self.max_notional = ZERO
        self.events = []
        self._capacity = ZERO
        self._close_deadline = None
        self._protect_reason = None
        self._frozen = False
        self._references = {}

    def new_bar(self, bar):
        # An entire bar has one budget across all path points. A gap is rejected
        # by the data validator before the engine can apply any fills.
        self._capacity = self._floor(decimal(bar.volume) * self.limits["volumeParticipation"])
        when = int(bar.datetime.timestamp() * 1000)
        settlement = self.funding.get(when)
        if settlement is not None:
            rate, mark = settlement
            cashflow = -self.ledger.position * self.ledger.contract_value * mark * rate
            self.ledger.settle_funding(str(when), when, cashflow)
        super().new_bar(bar)

    def _floor(self, contracts):
        return (contracts / self.lot).to_integral_value(rounding=ROUND_DOWN) * self.lot

    def send_order(self, strategy, direction, offset, price, volume, stop, lock, net):
        if offset == Offset.OPEN:
            if self._frozen or self._protect_reason or self.ledger.position or self.active_limit_orders:
                return []
            entry = decimal(price)
            loss_fraction = (self.limits["stopFraction"] + self.limits["exitSlippageFraction"]
                             + self.limits["feeFraction"] * 2)
            quote = min(self.limits["maxNotionalUsdt"], self.limits["maxTradeLossUsdt"] / loss_fraction)
            volume = float(self._floor(quote / (entry * self.ledger.contract_value)))
            if decimal(volume) < self.minimum:
                return []
        elif self._protect_reason:
            return []
        ids = super().send_order(strategy, direction, offset, price, volume, stop, lock, net)
        for order_id in ids:
            self._references[order_id] = decimal(price)
        if ids and offset == Offset.CLOSE and self._close_deadline is None:
            # The candle is indexed by its open. The signal becomes known at its close.
            self._close_deadline = self.datetime + timedelta(hours=8)
        return ids

    def _limit_fill_volume(self, volume):
        return float(min(decimal(volume), self._capacity)) if self._capacity >= self.minimum else 0.0

    def _record_fill(self, order, volume, price, *, terminal=True):
        if order.offset == Offset.OPEN:
            price_decimal = decimal(price)
            loss_fraction = (self.limits["stopFraction"] + self.limits["exitSlippageFraction"]
                             + 2 * self.limits["feeFraction"])
            allowed = min(self.limits["maxNotionalUsdt"], self.limits["maxTradeLossUsdt"] / loss_fraction)
            remaining = self._floor(allowed / (price_decimal * self.ledger.contract_value)) - abs(self.ledger.position)
            if remaining < self.minimum:
                self.cancel_limit_order(self.strategy, order.vt_orderid)
                return
            volume = min(volume, float(remaining))
        exact = self._floor(decimal(volume) + self.lot * decimal("0.000000001"))
        self._capacity -= exact
        trade = super()._record_fill(order, float(exact), price, terminal=terminal)
        side = "buy" if order.direction == Direction.LONG else "sell"
        fee = -exact * decimal(price) * self.ledger.contract_value * self.limits["feeFraction"]
        self.ledger.fill(trade.tradeid, int(self.datetime.timestamp() * 1000), side, exact, price, fee,
                         self._references.get(order.vt_orderid), self._protect_reason or "maker")
        if not self.ledger.position:
            self._close_deadline = None
            self._protect_reason = None

    def _mark_risk(self, point):
        cashflow = self.ledger.realized + self.ledger.fees + self.ledger.funding
        equity = self.limits["capitalUsdt"] + cashflow + self.ledger.unrealized(point)
        self.peak = max(self.peak, equity)
        self.max_drawdown = max(self.max_drawdown, self.peak - equity)
        self.max_notional = max(self.max_notional, abs(self.ledger.position) * self.ledger.contract_value * point)
        if not self._frozen and self.peak - equity >= self.limits["maxDrawdownUsdt"]:
            self._frozen = True
            self.strategy.cancel_all()
            self.events.append({"bar": self.datetime.isoformat(), "event": "drawdown_halt"})

    def _protect(self, previous, point):
        if not self.ledger.position:
            return False
        long = self.ledger.position > 0
        stop_fraction = self.limits["stopFraction"]
        stop = self.ledger.average_price * (1 - stop_fraction if long else 1 + stop_fraction)
        crossed = point <= stop if long else point >= stop
        timeout = self._close_deadline is not None and self.datetime >= self._close_deadline
        reference = point
        if self._protect_reason is None:
            if self._frozen:
                self._protect_reason = "drawdown_exit"
            elif crossed:
                self._protect_reason = "protective_exit"
                reference = min(previous, stop) if long else max(previous, stop)
            elif timeout:
                self._protect_reason = "maker_close_timeout"
            else:
                return False
            self.strategy.cancel_all()
            self.events.append({"bar": self.datetime.isoformat(), "event": self._protect_reason})
        volume = min(self._capacity, abs(self.ledger.position))
        if volume >= self.minimum:
            direction = Direction.SHORT if long else Direction.LONG
            slip = self.limits["exitSlippageFraction"]
            price = reference * (1 - slip if long else 1 + slip)
            price_tick = decimal(self.pricetick)
            # Round protective fills against the position.
            steps = (price / price_tick).to_integral_value(rounding=ROUND_FLOOR if long else ROUND_CEILING)
            price = max(price_tick, steps * price_tick)
            child = ContractDatasetEngine.send_limit_order(self, direction, Offset.CLOSE, float(price), float(volume))
            self._references[child] = reference
            self._record_fill(self.limit_orders[child], float(volume), float(price))
        return True

    def _observe_point(self, previous, point):
        previous, point_decimal = map(decimal, (previous, point))
        if self._protect(previous, point_decimal):
            self._mark_risk(point_decimal)
            return
        self._mark_risk(point_decimal)
        if not self._protect(point_decimal, point_decimal):
            super()._observe_point(float(previous), point)
            self._protect(point_decimal, point_decimal)
            self._mark_risk(point_decimal)
