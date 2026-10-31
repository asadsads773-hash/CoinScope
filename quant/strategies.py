"""CoinScope project CTA templates; pinned upstream examples remain unmodified."""
from vnpy_ctastrategy import CtaTemplate
from indicators import WARMUP_BARS, evaluate_indicators

RISK_PARAMETERS = ["fixed_size", "target_volatility", "volatility_window", "max_position"]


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
