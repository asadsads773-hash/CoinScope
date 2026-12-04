"""CoinScope project CTA templates; pinned upstream examples remain unmodified."""
from collections import deque
from vnpy_ctastrategy import ArrayManager, CtaTemplate
from indicators import WARMUP_BARS, evaluate_indicators

RISK_PARAMETERS = ["fixed_size", "target_volatility", "volatility_window", "max_position"]


class EmaCrossStrategy(CtaTemplate):
    """Trade the confirmed EMA direction with one strategy unit."""
    author = "CoinScope"
    fast_window = 20
    slow_window = 60
    fast_ema = None
    slow_ema = None
    parameters = ["fast_window", "slow_window"]
    variables = ["fast_ema", "slow_ema"]

    def on_init(self):
        self.seed = deque(maxlen=self.slow_window)
        self.pending = set()
        self.signal = 0
        self.load_bar(10)

    def on_order(self, order):
        if not order.is_active():
            self.pending.discard(order.vt_orderid)

    def on_bar(self, bar):
        price = bar.close_price
        if self.slow_ema is None:
            self.seed.append(price)
        self.fast_ema = self._advance(self.fast_ema, self.fast_window, price)
        self.slow_ema = self._advance(self.slow_ema, self.slow_window, price)
        if self.slow_ema is None or not self.trading:
            return
        direction = (self.fast_ema > self.slow_ema) - (self.fast_ema < self.slow_ema)
        if direction:
            self.signal = direction
        if self.pending:
            self.cancel_all()
            return
        if self.signal > 0:
            if self.pos < 0:
                self.pending.update(self.cover(price, -self.pos))
            elif self.pos == 0:
                self.pending.update(self.buy(price, 1))
        elif self.signal < 0:
            if self.pos > 0:
                self.pending.update(self.sell(price, self.pos))
            elif self.pos == 0:
                self.pending.update(self.short(price, 1))
        self.put_event()

    def _advance(self, previous, window, price):
        if previous is not None:
            return previous + 2 / (window + 1) * (price - previous)
        if len(self.seed) == window:
            return sum(self.seed) / window
        return None


class TrendPullbackStrategy(CtaTemplate):
    """Confirm a pullback in an established trend and hold at most one unit."""
    author = "CoinScope"
    fast_window = 20
    slow_window = 60
    atr_window = 14
    trail_atr = 3
    trail_anchor = None
    trail_level = None
    exiting = False
    parameters = ["fast_window", "slow_window", "atr_window", "trail_atr"]
    variables = ["trail_anchor", "trail_level", "exiting"]

    def on_init(self):
        self.am = ArrayManager(size=100)
        self.pending = set()
        self.last_bar = None
        self.load_bar(10)

    def on_order(self, order):
        if not order.is_active():
            self.pending.discard(order.vt_orderid)

    def on_bar(self, bar):
        if self.last_bar is not None and bar.datetime <= self.last_bar:
            return
        self.last_bar = bar.datetime
        self.am.update_bar(bar)
        if not self.am.inited or not self.trading:
            return
        fast = self.am.ema(self.fast_window, array=True)
        slow = self.am.ema(self.slow_window, array=True)
        atr = self.am.atr(self.atr_window)
        price, prior_close = bar.close_price, self.am.close[-2]
        if self.pos > 0:
            self.trail_anchor = max(self.trail_anchor or price, price)
            level = float(self.trail_anchor - self.trail_atr * atr)
            self.trail_level = level if self.trail_level is None else max(self.trail_level, level)
            self.exiting = self.exiting or bool(price <= slow[-1] or price <= self.trail_level)
        elif self.pos < 0:
            self.trail_anchor = min(self.trail_anchor or price, price)
            level = float(self.trail_anchor + self.trail_atr * atr)
            self.trail_level = level if self.trail_level is None else min(self.trail_level, level)
            self.exiting = self.exiting or bool(price >= slow[-1] or price >= self.trail_level)
        else:
            self.trail_anchor = None
            self.trail_level = None
            self.exiting = False
        if self.pending:
            self.cancel_all()
            return
        if self.exiting:
            exits = self.sell(price, self.pos) if self.pos > 0 else self.cover(price, -self.pos)
            self.pending.update(exits)
        elif not self.pos and atr > 0:
            if fast[-1] > slow[-1] > slow[-2] and prior_close <= fast[-2] and price > fast[-1]:
                self.pending.update(self.buy(price, 1))
            elif fast[-1] < slow[-1] < slow[-2] and prior_close >= fast[-2] and price < fast[-1]:
                self.pending.update(self.short(price, 1))
        self.put_event()


class VolatilityTargetStrategy(CtaTemplate):
    author = "CoinScope"
    fixed_size = 1
    target_volatility = 20
    volatility_window = 20
    max_position = 1
    adx = 0.0
    regime = "UNKNOWN"
    momentum = 0.0
    zscore = 0.0
    annualized_volatility = 0.0
    risk_factor = 0.0
    target_units = 0.0
    variables = ["adx", "regime", "momentum", "zscore", "annualized_volatility", "risk_factor", "target_units"]

    def __init__(self, cta_engine, strategy_name, vt_symbol, setting):
        super().__init__(cta_engine, strategy_name, vt_symbol, setting)
        self.history = []
        self.pending = set()
        self.snapshot = None
        self.indicator_evaluator = evaluate_indicators
        self.coinscope_bar = getattr(cta_engine, "bar", "15m")

    def on_init(self):
        self.write_log("预热 CoinScope 项目策略；历史数据不发送委托。")
        self.load_bar(10)

    def on_order(self, order):
        if not order.is_active():
            self.pending.discard(order.vt_orderid)

    def on_bar(self, bar):
        if self.history and bar.datetime <= self.history[-1].datetime:
            return
        self.history.append(bar)
        # Keep long live sessions bounded, using only an earlier-bar prefix.
        if len(self.history) > 3000:
            self.history.pop(0)
        if len(self.history) < WARMUP_BARS:
            return
        settings = {name: getattr(self, name) for name in self.parameters}
        self.snapshot = self.indicator_evaluator(self.history, self.coinscope_bar, settings)
        self.adx = self.snapshot["adx"]
        self.regime = self.snapshot["regime"]
        self.momentum = self.snapshot["momentum"]
        self.zscore = self.snapshot["zscore"]
        self.annualized_volatility = self.snapshot["annualizedVol"]
        self.risk_factor = self.snapshot["riskFactor"]
        direction = self.signal(self.snapshot)
        units = min(self.max_position, self.fixed_size * self.risk_factor) if direction else 0
        self.target_units = direction * units
        if not self.trading:
            return
        if self.pending:
            self.cancel_all()
            return  # Wait for terminal acknowledgement; never overlap replacement orders.
        self._rebalance(bar.close_price, self.target_units)
        self.put_event()

    def _rebalance(self, price, target):
        rounding = getattr(self.cta_engine, "round_strategy_volume", None)
        if rounding is not None:
            target = (1 if target >= 0 else -1) * rounding(abs(target))
        position = self.pos
        # A reversal must finish closing before a later bar can open its new side.
        if position > 0 and target <= 0:
            self.pending.update(self.sell(price, position)); return
        if position < 0 and target >= 0:
            self.pending.update(self.cover(price, -position)); return
        difference = target - position
        if abs(difference) <= 1e-12:
            return
        if difference > 0:
            ids = self.cover(price, difference) if position < 0 else self.buy(price, difference)
        else:
            ids = self.sell(price, -difference) if position > 0 else self.short(price, -difference)
        self.pending.update(ids)

    def signal(self, state):
        return 0

    def _momentum_signal(self, state):
        value = state["momentum"]
        threshold = self.momentum_threshold / 100
        return 1 if value is not None and value > threshold else -1 if value is not None and value < -threshold else 0

    def _reversion_signal(self, state):
        value = state["zscore"]
        if value is None:
            return 0
        if self.pos > 0:
            return 1 if value < -self.exit_z else 0
        if self.pos < 0:
            return -1 if value > self.exit_z else 0
        return 1 if value <= -self.entry_z else -1 if value >= self.entry_z else 0


class TsmomStrategy(VolatilityTargetStrategy):
    momentum_window = 20
    momentum_threshold = 0
    parameters = ["momentum_window", "momentum_threshold"] + RISK_PARAMETERS
    def signal(self, state):
        return self._momentum_signal(state)


class ZscoreReversionStrategy(VolatilityTargetStrategy):
    zscore_window = 20
    entry_z = 2
    exit_z = .5
    parameters = ["zscore_window", "entry_z", "exit_z"] + RISK_PARAMETERS
    def signal(self, state):
        return self._reversion_signal(state)


class AdxRegimeStrategy(VolatilityTargetStrategy):
    adx_window = 14
    adx_lower = 20
    adx_upper = 25
    momentum_window = 20
    momentum_threshold = 0
    zscore_window = 20
    entry_z = 2
    exit_z = .5
    parameters = ["adx_window", "adx_lower", "adx_upper", "momentum_window", "momentum_threshold",
                  "zscore_window", "entry_z", "exit_z"] + RISK_PARAMETERS
    def signal(self, state):
        return self._momentum_signal(state) if state["regime"] == "TREND" else self._reversion_signal(state) if state["regime"] == "RANGE" else 0


class SupertrendStrategy(VolatilityTargetStrategy):
    atr_window = 10
    atr_multiplier = 3
    parameters = ["atr_window", "atr_multiplier"] + RISK_PARAMETERS
    def signal(self, state):
        return {"LONG": 1, "SHORT": -1}.get(state["supertrend"]["direction"], 0)


class SqueezeStrategy(VolatilityTargetStrategy):
    squeeze_window = 20
    atr_window = 20
    boll_dev = 2
    kc_multiplier = 1.5
    parameters = ["squeeze_window", "atr_window", "boll_dev", "kc_multiplier"] + RISK_PARAMETERS
    def signal(self, state):
        squeeze = state["squeeze"]
        momentum = squeeze["momentum"]
        if squeeze["on"] is True or momentum is None:
            return 0
        if self.pos:
            return 1 if self.pos > 0 and momentum > 0 else -1 if self.pos < 0 and momentum < 0 else 0
        if squeeze["release"]:
            return 1 if momentum > 0 else -1 if momentum < 0 else 0
        return 0
