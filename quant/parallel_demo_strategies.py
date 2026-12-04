"""Single-unit, closed-bar rules evaluated in the BTC 4H research replay."""

from collections import deque

import numpy as np
import talib
from vnpy_ctastrategy import CtaTemplate


class OneUnitRule(CtaTemplate):
    author = "CoinScope"
    variables = []

    def on_init(self):
        self.previous = deque(maxlen=200)
        self.pending = set()
        self.exit_requested = False
        self.load_bar(10)

    def on_order(self, order):
        if not order.is_active():
            self.pending.discard(order.vt_orderid)

    def on_bar(self, bar):
        signal, exit_now = self.conditions(bar)
        self.previous.append(bar)
        if not self.trading:
            return
        self.exit_requested = bool(self.pos and (self.exit_requested or exit_now))
        if self.pending:
            self.cancel_all()
            return
        price = bar.close_price
        if self.exit_requested:
            self.pending.update(self.sell(price, self.pos) if self.pos > 0 else self.cover(price, -self.pos))
        elif self.pos == 0 and signal:
            self.pending.update(self.buy(price, 1) if signal > 0 else self.short(price, 1))


class DonchianOneStrategy(OneUnitRule):
    entry_window = 60
    exit_window = 24
    parameters = ["entry_window", "exit_window"]

    def conditions(self, bar):
        if len(self.previous) < self.entry_window:
            return 0, False
        close = bar.close_price
        history = list(self.previous)[-self.entry_window:]
        enter = int(close > max(row.high_price for row in history)) - int(close < min(row.low_price for row in history))
        exit_range = history[-self.exit_window:]
        exit_now = (self.pos > 0 and close < min(row.low_price for row in exit_range)
                    or self.pos < 0 and close > max(row.high_price for row in exit_range))
        return enter, exit_now


class KeltnerBreakoutStrategy(OneUnitRule):
    ema_window = 72
    atr_window = 14
    band_atr = 2.3
    parameters = ["ema_window", "atr_window", "band_atr"]

    def conditions(self, bar):
        if len(self.previous) < max(self.ema_window, self.atr_window + 1):
            return 0, False
        closes = np.fromiter((b.close_price for b in self.previous), dtype=float)
        middle = talib.EMA(closes, self.ema_window)[-1]
        atr = talib.ATR(np.fromiter((b.high_price for b in self.previous), dtype=float),
                        np.fromiter((b.low_price for b in self.previous), dtype=float),
                        closes, self.atr_window)[-1]
        delta = bar.close_price - middle
        spread = atr * self.band_atr
        enter = int(delta > spread) - int(delta < -spread)
        return enter, self.pos * delta < 0


class RsiTrendPullbackStrategy(OneUnitRule):
    ema_window = 96
    rsi_window = 10
    lower_rsi = 38
    exit_rsi = 66
    parameters = ["ema_window", "rsi_window", "lower_rsi", "exit_rsi"]

    def conditions(self, bar):
        if len(self.previous) < max(self.ema_window, self.rsi_window + 1):
            return 0, False
        close = bar.close_price
        series = np.fromiter((b.close_price for b in self.previous), dtype=float)
        ema = talib.EMA(series, self.ema_window)[-1]
        before, now = talib.RSI(np.append(series, close), self.rsi_window)[-2:]
        upper = 100 - self.lower_rsi
        enter = int(close > ema and before <= self.lower_rsi < now) - int(close < ema and before >= upper > now)
        exit_now = (self.pos > 0 and (close <= ema or now >= self.exit_rsi)
                    or self.pos < 0 and (close >= ema or now <= 100 - self.exit_rsi))
        return enter, exit_now
