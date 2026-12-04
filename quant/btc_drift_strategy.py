"""BTC single-timeframe trend resumption from completed fifteen-minute candles."""
from collections import deque
from datetime import timedelta
from decimal import Decimal, ROUND_CEILING, ROUND_FLOOR
from math import fsum

from vnpy.trader.constant import Direction
from vnpy_ctastrategy import CtaTemplate
from vnpy_ctastrategy.base import EngineType

TEMPLATE = "btc-drift-15m"
BAR_SECONDS = 900


class DriftSignals:
    def __init__(self, window):
        self.fast = window // 4
        self.closes = deque(maxlen=window + 1)
        self.ranges = deque(maxlen=14)
        self.ema = None
        self.weight = 2 / (window + 1)

    def push(self, close, high, low):
        prev = self.closes[-1] if self.closes else close
        previous_fast = prev - self.closes[-self.fast-1] if len(self.closes) > self.fast else 0
        self.ranges.append(max(high-low, abs(high-prev), abs(low-prev)))
        self.closes.append(close)
        self.ema = close if self.ema is None else self.ema + self.weight*(close-self.ema)
        if len(self.closes) < self.closes.maxlen:
            return 0, 0.0
        points = tuple(self.closes)
        displacement = close-points[0]
        path = fsum(abs(b-a) for a,b in zip(points,points[1:]))
        atr = fsum(self.ranges)/14
        if path == 0 or atr <= 0:
            return 0, atr
        efficiency = displacement/path
        move = close/points[0]-1
        fast = close-points[-self.fast-1]
        if efficiency>.18 and move>.012 and close>self.ema and previous_fast<=0<fast:
            return 1, atr
        if efficiency<-.18 and move<-.012 and close<self.ema and previous_fast>=0>fast:
            return -1, atr
        return 0, atr


class BtcDriftStrategy(CtaTemplate):
    author = "CoinScope"
    trend_window = 96
    stop_atr = 2.75
    reward_ratio = 5.0
    hold_bars = 192
    parameters = ["trend_window","stop_atr","reward_ratio","hold_bars"]

    entry_price = 0.0
    stop_loss = 0.0
    take_profit = 0.0
    initial_risk = 0.0
    close_requested = False
    variables = ["entry_price","stop_loss","take_profit","initial_risk","close_requested"]

    def on_init(self):
        self.signal = DriftSignals(self.trend_window)
        self.pending = set()
        self.entry_signal = None
        self.intent_stop = 0.0
        self.expiry = None
        self.is_live = self.get_engine_type() == EngineType.LIVE
        self.load_bar(10)

    def on_bar(self, bar):
        side, atr = self.signal.push(bar.close_price,bar.high_price,bar.low_price)
        if not self.trading:
            return
        close_time = bar.datetime + timedelta(seconds=BAR_SECONDS)
        if self.pos:
            direction = 1 if self.pos>0 else -1
            if (bar.close_price-self.entry_price)*direction>=self.initial_risk:
                proposal=bar.close_price-direction*(self.stop_atr+1)*atr
                if (proposal-self.stop_loss)*direction>0:
                    self.stop_loss=proposal
            if not self.is_live:
                self.review_exit(bar.close_price,close_time,bar.close_price,bar.close_price)
            return
        self.entry_signal = (side,bar.close_price-side*self.stop_atr*atr,atr,close_time) if side else None
        if not self.is_live:
            self.send_entry(close_time,bar.close_price,bar.close_price,bar.close_price)

    def on_tick(self, tick):
        if self.pos:
            self.review_exit(tick.last_price,tick.datetime,tick.bid_price_1,tick.ask_price_1)
        else:
            self.send_entry(tick.datetime,tick.last_price,tick.bid_price_1,tick.ask_price_1)

    def send_entry(self, now, last, bid, ask):
        if not self.entry_signal or self.pending:
            return
        side,stop,atr,opened=self.entry_signal
        if now<opened:
            return
        self.entry_signal=None
        deadline=opened+timedelta(seconds=60)
        if now>=deadline:
            return
        price=ask if side==1 else bid
        tick=Decimal(str(self.get_pricetick()))
        stop=float((Decimal(str(stop))/tick).to_integral_value(
            rounding=ROUND_FLOOR if side==1 else ROUND_CEILING)*tick)
        risk=(price-stop)*side
        if price<=0 or (last-stop)*side<=0 or not .55*atr<=risk<=5.8*atr:
            return
        self.intent_stop=stop
        self.expiry=opened+timedelta(seconds=self.hold_bars*BAR_SECONDS)
        orders=self.buy(price,1) if side==1 else self.short(price,1)
        self.pending.update(orders)
        if self.is_live and orders:
            self.cta_engine.route_drift_orders(orders,deadline)

    def review_exit(self,last,now,bid,ask):
        if self.pending or self.expiry is None:
            return
        side=1 if self.pos>0 else -1
        crossed=(last-self.stop_loss)*side<=0 or (last-self.take_profit)*side>=0
        self.close_requested |= crossed or now>=self.expiry
        if not self.close_requested:
            return
        orders=self.sell(bid,self.pos) if side==1 else self.cover(ask,-self.pos)
        self.pending.update(orders)
        if self.is_live and orders:
            self.cta_engine.route_drift_orders(orders)

    def on_order(self,order):
        if not order.is_active():
            self.pending.discard(order.vt_orderid)

    def on_trade(self,trade):
        if not self.pos:
            self.entry_price=self.stop_loss=self.take_profit=self.initial_risk=0.0
            self.close_requested=False
            self.expiry=None
        elif self.entry_price==0:
            side=1 if trade.direction==Direction.LONG else -1
            self.entry_price=trade.price
            self.stop_loss=self.intent_stop
            self.initial_risk=(trade.price-self.stop_loss)*side
            self.take_profit=trade.price+side*self.reward_ratio*self.initial_risk
            self.close_requested=self.initial_risk<=0
