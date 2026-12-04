"""CoinScope adapter for pinned upstream examples and separate project templates.

The supported official examples retain upstream indicators and signals. The five
project templates share causal indicators; matching and daily PnL stay upstream.
"""
from datetime import datetime, timedelta, timezone
import math
import uuid

import vnpy
import vnpy_ctastrategy
from vnpy.trader.constant import Exchange, Interval
from vnpy.trader.object import BarData, TickData
from vnpy_ctastrategy.backtesting import BacktestingEngine
from vnpy_ctastrategy.strategies.double_ma_strategy import DoubleMaStrategy
from vnpy_ctastrategy.strategies.boll_channel_strategy import BollChannelStrategy
from vnpy_ctastrategy.strategies.atr_rsi_strategy import AtrRsiStrategy
from vnpy_ctastrategy.strategies.dual_thrust_strategy import DualThrustStrategy
from vnpy_ctastrategy.strategies.test_strategy import TestStrategy
from vnpy_ctastrategy.strategies.turtle_signal_strategy import TurtleSignalStrategy
from strategies import (AdxRegimeStrategy, EmaCrossStrategy, TsmomStrategy, ZscoreReversionStrategy,
                        SupertrendStrategy, SqueezeStrategy, TrendPullbackStrategy)
from indicators import BOUNDS as INDICATOR_BOUNDS, INTERVAL_SECONDS as INTERVALS, WARMUP_BARS, _evaluate_validated_indicators
from instruments import valid_spot
from parallel_demo_strategies import DonchianOneStrategy, KeltnerBreakoutStrategy, RsiTrendPullbackStrategy
from btc_drift_strategy import BtcDriftStrategy, TEMPLATE as BTC_DRIFT

CTA_COMMIT = "7a8768de9784dda35a7b261a7ade1dbfbff50919"
SYMBOLS = {"BTC-USDT", "ETH-USDT", "XAUT-USDT"}
BOUNDS = {
    "capital": (10000, 100000000, 100000),
    "rate": (0, 0.01, 0.001),
    "slippage": (0, 100000, 0),
    "size": (0.000001, 100, 1),
    "priceTick": (0.00000001, 10000, 0.01),
}
SPECS = {
    "double-ma": {
        "class": DoubleMaStrategy, "name": "双均线策略",
        "category": "趋势跟随",
        "description": "快慢均线交叉产生开平仓信号，每次交易 1 张合约。",
        "file": "double_ma_strategy.py", "allowedBars": list(INTERVALS),
        "minimumBars": {bar: 300 for bar in INTERVALS},
        "fields": {
            "fast_window": ("快均线周期", "integer", 2, 98, 1),
            "slow_window": ("慢均线周期", "integer", 3, 99, 1),
        },
    },
    "ema-cross": {
        "class": EmaCrossStrategy, "name": "EMA 双均线策略", "category": "趋势跟随",
        "description": "按已收盘 K 线的快慢 EMA 方向交易，每次最多持有 1 个策略单位。",
        "origin": "coinscope", "sourceUrl": "", "allowedBars": list(INTERVALS),
        "minimumBars": {bar: 300 for bar in INTERVALS},
        "warmupBars": {bar: 200 for bar in INTERVALS},
        "fields": {
            "fast_window": ("快 EMA 周期", "integer", 2, 119, 1),
            "slow_window": ("慢 EMA 周期", "integer", 3, 120, 1),
        },
    },
    "boll-channel": {
        "class": BollChannelStrategy, "name": "布林通道策略",
        "category": "通道突破",
        "description": "按所选周期的布林通道突破配合 CCI 过滤，使用 ATR 移动止损。",
        "file": "boll_channel_strategy.py", "allowedBars": ["15m", "4H"],
        "minimumBars": {"15m": 300, "4H": 300},
        "fields": {
            "boll_window": ("布林周期", "integer", 2, 99, 1),
            "boll_dev": ("布林标准差倍数", "number", 0.1, 10, 0.1),
            "cci_window": ("CCI 周期", "integer", 2, 99, 1),
            "atr_window": ("ATR 周期", "integer", 2, 99, 1),
            "sl_multiplier": ("止损 ATR 倍数", "number", 0.1, 20, 0.1),
            "fixed_size": ("每次交易张数", "number", 0.000001, 100, 0.01),
        },
    },
    "atr-rsi": {
        "class": AtrRsiStrategy, "name": "ATR / RSI 策略", "category": "趋势跟随",
        "description": "ATR 放量过滤配合 RSI 方向信号，使用百分比跟踪止损。",
        "file": "atr_rsi_strategy.py", "allowedBars": list(INTERVALS),
        "minimumBars": {bar: 300 for bar in INTERVALS},
        "notes": ["ATR 周期与 ATR 均值周期之和不得超过 100。"],
        "fields": {
            "atr_length": ("ATR 周期", "integer", 2, 98, 1),
            "atr_ma_length": ("ATR 均值周期", "integer", 1, 98, 1),
            "rsi_length": ("RSI 周期", "integer", 2, 99, 1),
            "rsi_entry": ("RSI 入场偏移", "integer", 0, 49, 1),
            "trailing_percent": ("跟踪止损百分比", "number", 0.01, 50, 0.01),
            "fixed_size": ("每次交易张数", "number", 0.000001, 100, 0.01),
        },
    },
    "dual-thrust": {
        "class": DualThrustStrategy, "name": "Dual Thrust 策略", "category": "通道突破",
        "description": "按前一日振幅和当日开盘价设置双向突破轨道。",
        "file": "dual_thrust_strategy.py", "allowedBars": list(INTERVALS),
        "minimumBars": {"15m": 400, "1H": 300, "4H": 300},
        "warmupBars": {"15m": 192, "1H": 100, "4H": 100},
        "notes": ["沿用原版日内规则：按 UTC 日期切换，14:55 UTC 后发出平仓委托。"],
        "fields": {
            "k1": ("上轨振幅系数", "number", 0.01, 5, 0.01),
            "k2": ("下轨振幅系数", "number", 0.01, 5, 0.01),
            "fixed_size": ("每次交易张数", "number", 0.000001, 100, 0.01),
        },
    },
    "turtle-signal": {
        "class": TurtleSignalStrategy, "name": "海龟信号策略", "category": "通道突破",
        "description": "唐奇安通道突破分批加仓，ATR 止损与出场通道平仓。",
        "file": "turtle_signal_strategy.py", "allowedBars": list(INTERVALS),
        "minimumBars": {bar: 300 for bar in INTERVALS},
        "notes": ["沿用原版分批加仓逻辑，最多累积四个 fixed_size 持仓单位。"],
        "fields": {
            "entry_window": ("入场通道周期", "integer", 2, 99, 1),
            "exit_window": ("出场通道周期", "integer", 2, 99, 1),
            "atr_window": ("ATR 周期", "integer", 2, 99, 1),
            "fixed_size": ("每个持仓单位张数", "integer", 1, 100, 1),
        },
    },
    "test-strategy": {
        "class": TestStrategy, "name": "委托测试策略", "category": "委托测试",
        "description": "演示限价委托、全部撤单和条件触发流程。",
        "file": "test_strategy.py", "allowedBars": list(INTERVALS),
        "minimumBars": {bar: 300 for bar in INTERVALS},
        "warmupBars": {bar: 0 for bar in INTERVALS},
        "notes": ["这是委托流程测试模板；每根已收盘 K 线的收盘价派生一个测试 Tick，不代表真实盘口或 Tick 历史。", "测试买价范围设为收盘价上下 10%，卖一价为收盘价加一个最小跳动，成交仍由后续 K 线撮合。"],
        "fields": {"test_trigger": ("每项测试间隔（根 K 线）", "integer", 1, 50, 1)},
    },
}

SPECS["trend-pullback"] = {
    "class": TrendPullbackStrategy, "name": "趋势回踩策略", "category": "趋势跟随",
    "origin": "coinscope", "sourceUrl": "", "paperOnly": True,
    "description": "顺 4 小时趋势等待均线回踩后的收盘确认，持仓最多一单位。",
    "allowedBars": ["4H"], "minimumBars": {"4H": 300}, "warmupBars": {"4H": 120},
    "fields": {
        "fast_window": ("快 EMA 周期", "integer", 2, 98, 1),
        "slow_window": ("慢 EMA 周期", "integer", 3, 99, 1),
        "atr_window": ("ATR 周期", "integer", 2, 50, 1),
        "trail_atr": ("跟踪退出 ATR 倍数", "number", 1, 8, .1),
    },
    "notes": ["按已收盘 K 线判断，不加仓。跌破慢均线或跟踪线时提交平仓委托，成交以回执为准。"],
}

for strategy_id, cls, name, note, fields in (
    ("rsi-trend-pullback", RsiTrendPullbackStrategy, "顺势 RSI 回撤", "EMA 判断方向，RSI 回穿入场阈值后开仓。",
     {"ema_window": ("EMA 周期", "integer", 2, 150, 1), "rsi_window": ("RSI 周期", "integer", 2, 50, 1),
      "lower_rsi": ("多头入场 RSI", "integer", 1, 49, 1), "exit_rsi": ("多头离场 RSI", "integer", 51, 99, 1)}),
    ("keltner-breakout", KeltnerBreakoutStrategy, "肯特纳通道突破", "收盘越过前一根通道边界开仓，回穿中线平仓。",
     {"ema_window": ("EMA 周期", "integer", 2, 150, 1), "atr_window": ("ATR 周期", "integer", 2, 100, 1),
      "band_atr": ("通道 ATR 倍数", "number", .1, 10, .1)}),
    ("donchian-one", DonchianOneStrategy, "唐奇安单仓突破", "收盘突破前序入场通道开仓，反穿较短通道平仓。",
     {"entry_window": ("入场通道周期", "integer", 3, 150, 1), "exit_window": ("离场通道周期", "integer", 2, 149, 1)}),
):
    SPECS[strategy_id] = {"class": cls, "name": name, "description": note, "category": "趋势跟随",
                          "origin": "coinscope", "sourceUrl": "", "paperOnly": True, "allowedBars": ["4H"],
                          "minimumBars": {"4H": 300}, "warmupBars": {"4H": 200}, "fields": fields}


SPECS[BTC_DRIFT] = {
    "class": BtcDriftStrategy, "name": "BTC 双向趋势动量", "category": "趋势跟随",
    "origin": "coinscope", "sourceUrl": "", "paperOnly": True, "allowedBars": ["15m"],
    "minimumBars": {"15m": 480}, "warmupBars": {"15m": 384},
    "description": "只读 15 分钟 K 线，以较长趋势定方向，较短动量回到同向后尝试开仓。",
    "fields": {
        "trend_window": ("趋势周期", "integer", 48, 192, 1),
        "stop_atr": ("初始止损 ATR 倍数", "number", 1, 5, .05),
        "reward_ratio": ("止盈 R 倍数", "number", 1, 10, .25),
        "hold_bars": ("最长持仓 K 线", "integer", 16, 384, 1),
    },
    "notes": ["仅 BTC 永续模拟盘可启动。等待已收盘信号，在下一根开盘窗口尝试成交。",
              "按实际成交价计算目标。止盈、止损、跟踪与超时退出由后台监控。"],
}

CUSTOM_CLASSES = {
    "adx-regime": (AdxRegimeStrategy, "ADX 市场状态路由", "市场状态", "P0", "ADX 滞回识别趋势或区间，分别路由至时序动量或 Z-score 均值回归。"),
    "tsmom": (TsmomStrategy, "时序动量策略", "趋势跟随", "P0", "按历史收益方向持仓，波动率目标控制策略单位数量。"),
    "zscore-reversion": (ZscoreReversionStrategy, "Z-score 均值回归", "均值回归", "P0", "价格偏离滚动均值时反向入场，回归离场阈值后平仓。"),
    "supertrend": (SupertrendStrategy, "Supertrend 趋势策略", "趋势跟随", "P1", "使用 Wilder ATR 递归跟踪趋势轨道，方向切换后先平仓再开仓。"),
    "squeeze": (SqueezeStrategy, "波动率挤压突破", "波动突破", "P1", "布林带进入肯特纳通道后等待释放，以因果线性回归动量确认方向。"),
}
CUSTOM_LABELS = {
    "fixed_size": "基础持仓单位", "target_volatility": "年化目标波动率（%）；0 关闭", "volatility_window": "波动率窗口", "max_position": "持仓单位上限",
    "adx_window": "ADX 周期", "adx_lower": "ADX 区间阈值", "adx_upper": "ADX 趋势阈值",
    "momentum_window": "动量回看周期", "momentum_threshold": "动量入场阈值（%）",
    "zscore_window": "Z-score 窗口", "entry_z": "Z-score 入场阈值", "exit_z": "Z-score 离场阈值",
    "atr_window": "ATR 周期", "atr_multiplier": "ATR 趋势倍数", "squeeze_window": "挤压窗口",
    "boll_dev": "布林标准差倍数", "kc_multiplier": "肯特纳 ATR 倍数",
}
for custom_id, (custom_class, custom_name, custom_category, priority, description) in CUSTOM_CLASSES.items():
    fields = {}
    for field in custom_class.parameters:
        minimum, maximum, integer = INDICATOR_BOUNDS[field]
        fields[field] = (CUSTOM_LABELS[field], "integer" if integer else "number", minimum, maximum,
                         1 if integer else .000001 if field in ("fixed_size", "max_position") else .1)
    SPECS[custom_id] = {"class": custom_class, "name": custom_name, "category": custom_category,
                        "description": description, "origin": "coinscope", "priority": priority, "sourceUrl": "",
                        "allowedBars": list(INTERVALS), "minimumBars": {bar: 300 for bar in INTERVALS},
                        "warmupBars": {bar: WARMUP_BARS for bar in INTERVALS}, "fields": fields,
                        "notes": ["CoinScope 项目自定义模板，使用 vn.py CTA 撮合与回测。",
                                  "波动率目标是相对策略单位缩放，并非账户权益仓位百分比；零波动或数据不足时保持空仓。",
                                  "使用已收盘 K 线；切换方向先平仓，后续回调再开仓；模拟盘数量向下取合约步长，低于最小量跳过。"]}


def warmup_count(spec, bar):
    if "warmupBars" in spec:
        return spec["warmupBars"][bar]
    return 100


class InputError(ValueError):
    def __init__(self, message, status=400):
        super().__init__(message)
        self.status = status


def engine_info():
    return {"name": "vn.py CTA", "version": vnpy.__version__, "ctaVersion": vnpy_ctastrategy.__version__, "ctaCommit": CTA_COMMIT}


def templates():
    items = []
    for key, spec in SPECS.items():
        fields = []
        for name, (label, kind, minimum, maximum, step) in spec["fields"].items():
            fields.append({"key": name, "label": label, "type": kind,
                           "default": getattr(spec["class"], name), "min": minimum, "max": maximum, "step": step})
        items.append({"id": key, "name": spec["name"], "className": spec["class"].__name__,
                      "category": spec["category"], "notes": spec.get("notes", []),
                      "description": spec["description"], "parameters": fields,
                      "allowedBars": spec["allowedBars"], "minimumBars": spec["minimumBars"],
                      "warmupBars": {bar: warmup_count(spec, bar) for bar in spec["allowedBars"]},
                      "origin": spec.get("origin", "vnpy"), "priority": spec.get("priority", ""),
                      **({"paperOnly": True} if spec.get("paperOnly") else {}),
                      "sourceUrl": spec.get("sourceUrl") if "sourceUrl" in spec else f"https://github.com/vnpy/vnpy_ctastrategy/blob/{CTA_COMMIT}/vnpy_ctastrategy/strategies/{spec['file']}"})
    return {"engine": engine_info(), "templates": items,
            "rules": {"maxBars": 3000, "symbols": sorted(SYMBOLS), "model": "双向虚拟合约回测",
                      "settings": {key: {"min": low, "max": high, "default": default} for key, (low, high, default) in BOUNDS.items()}}}


def number(value, label, minimum, maximum, integer=False):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise InputError(f"{label}必须为有限数值。")
    # Compare integers before conversion: a large valid JSON integer must be a
    # validation error, never overflow while math.isfinite converts it to float.
    if value < minimum or value > maximum:
        raise InputError(f"{label}需在 {minimum} 至 {maximum} 范围内。")
    if not math.isfinite(value):
        raise InputError(f"{label}必须为有限数值。")
    if integer and int(value) != value:
        raise InputError(f"{label}必须为整数。")
    return int(value) if integer else float(value)


def validate(payload, allowed_symbols=valid_spot):
    if not isinstance(payload, dict):
        raise InputError("回测请求必须为 JSON 对象。")
    if any(not isinstance(payload.get(key), str) for key in ("templateId", "instId", "bar")):
        raise InputError("策略、品种和周期必须为有效文本。")
    spec = SPECS.get(payload.get("templateId"))
    if spec is None:
        raise InputError("请选择支持的策略模板。")
    symbol, bar = payload.get("instId"), payload.get("bar")
    accepted_symbol = allowed_symbols(symbol) if callable(allowed_symbols) else symbol in allowed_symbols
    if payload["templateId"] == BTC_DRIFT and symbol not in ("BTC-USDT","BTC-USDT-SWAP"):
        raise InputError("该策略只支持 BTC。")
    if not accepted_symbol or bar not in spec["allowedBars"]:
        raise InputError("该策略不支持所选交易品种或 K 线周期。")
    count = number(payload.get("bars"), "K 线根数", spec["minimumBars"][bar], 3000, True)
    settings = {key: number(payload.get(key, default), key, low, high)
                for key, (low, high, default) in BOUNDS.items()}
    raw_parameters = payload.get("parameters", {})
    if not isinstance(raw_parameters, dict) or set(raw_parameters) - set(spec["fields"]):
        raise InputError("策略参数包含未知字段。")
    parameters = {}
    for key, (label, kind, low, high, _) in spec["fields"].items():
        parameters[key] = number(raw_parameters.get(key, getattr(spec["class"], key)), label, low, high, kind == "integer")
    if "fast_window" in parameters and parameters["fast_window"] >= parameters["slow_window"]:
        raise InputError("快均线周期必须小于慢均线周期。")
    if spec["class"] is AtrRsiStrategy and parameters["atr_length"] + parameters["atr_ma_length"] > 100:
        raise InputError("ATR 周期与 ATR 均值周期之和不得超过 100。")
    if "adx_lower" in parameters and parameters["adx_lower"] >= parameters["adx_upper"]:
        raise InputError("ADX 区间阈值必须小于趋势阈值。")
    if "exit_z" in parameters and parameters["exit_z"] >= parameters["entry_z"]:
        raise InputError("Z-score 离场阈值必须小于入场阈值。")
    if spec["class"] is DonchianOneStrategy and parameters["exit_window"] >= parameters["entry_window"]:
        raise InputError("离场通道周期必须小于入场通道周期。")
    rows = payload.get("candles")
    if not isinstance(rows, list) or len(rows) != count:
        raise InputError("历史 K 线数量不足，请缩短回测范围后重试。", 422)
    bars = []
    for row in rows:
        if not isinstance(row, dict) or row.get("confirmed") is not True:
            raise InputError("回测只接受已收盘的历史 K 线。", 422)
        try:
            timestamp = datetime.fromisoformat(row["datetime"].replace("Z", "+00:00"))
            if timestamp.tzinfo is None:
                raise ValueError()
            timestamp = timestamp.astimezone(timezone.utc)
        except (KeyError, ValueError, TypeError, AttributeError):
            raise InputError("历史 K 线时间无效。", 422) from None
        prices = {key: number(row.get(key), "历史价格", 0.00000001, 1000000000) for key in ("open", "high", "low", "close")}
        volume = number(row.get("volume"), "历史成交量", 0, 1e18)
        if prices["high"] < max(prices["open"], prices["close"]) or prices["low"] > min(prices["open"], prices["close"]):
            raise InputError("历史 K 线价格不一致。", 422)
        if int(timestamp.timestamp()) % INTERVALS[bar] or timestamp.microsecond:
            raise InputError("历史 K 线时间与周期不一致。", 422)
        if bars and timestamp - bars[-1].datetime != timedelta(seconds=INTERVALS[bar]):
            raise InputError("历史 K 线有缺口或重复，请选择其他回测范围。", 422)
        bars.append(BarData(symbol=symbol, exchange=Exchange.LOCAL, datetime=timestamp,
                            interval=Interval.MINUTE if bar == "15m" else Interval.HOUR,
                            open_price=prices["open"], high_price=prices["high"], low_price=prices["low"],
                            close_price=prices["close"], volume=volume, gateway_name="COINSCOPE_HISTORY"))
    settings["parameters"] = parameters
    return spec, bars, settings


class DatasetEngine(BacktestingEngine):
    """Inject only earlier warmup bars; all upstream matching and PnL stay intact."""
    def __init__(self, warmup):
        super().__init__()
        self.warmup = warmup
        self.messages = []

    def load_bar(self, vt_symbol, days, interval, callback, use_database):
        self.callback = callback
        return list(self.warmup)

    def output(self, message):
        self.messages.append(str(message))


def clean_number(value):
    return float(value) if value is not None and math.isfinite(float(value)) else None


def run_backtest(payload):
    spec, bars, settings = validate(payload)
    count = warmup_count(spec, payload["bar"])
    return _run_validated(payload, spec, bars, settings, count)


def _run_validated(payload, spec, bars, settings, count, engine_factory=DatasetEngine):
    """Run already validated candles; callers must provide only preceding warmup."""
    engine = engine_factory(bars[:count])
    engine.set_parameters(vt_symbol=f"{payload['instId']}.LOCAL", interval=bars[0].interval,
                          start=bars[count].datetime, end=bars[-1].datetime,
                          rate=settings["rate"], slippage=settings["slippage"], size=settings["size"],
                          pricetick=settings["priceTick"], capital=settings["capital"], annual_days=365)
    engine.add_strategy(spec["class"], settings["parameters"])
    if payload["templateId"] in CUSTOM_CLASSES:
        engine.strategy.coinscope_bar = payload["bar"]
        engine.strategy.indicator_evaluator = _evaluate_validated_indicators
    if spec["class"] is BollChannelStrategy:
        # Dispatch already aggregated OHLC directly, for both supported periods.
        engine.strategy.on_bar = engine.strategy.on_15min_bar
    elif spec["class"] is TestStrategy:
        # Upstream TestStrategy is tick-only. An explicit order-flow demonstration
        # feeds one derived tick per CLOSED bar; fills still use next-bar OHLC.
        # No derived quote is used by the other strategy examples.
        def on_test_bar(bar):
            tick = TickData(symbol=bar.symbol, exchange=bar.exchange, datetime=bar.datetime,
                            gateway_name="COINSCOPE_BAR_DERIVED_TEST", last_price=bar.close_price,
                            volume=bar.volume, limit_up=bar.close_price * 1.1,
                            limit_down=bar.close_price * 0.9,
                            ask_price_1=bar.close_price + settings["priceTick"],
                            bid_price_1=max(0, bar.close_price - settings["priceTick"]))
            engine.strategy.on_tick(tick)
        engine.strategy.on_bar = on_test_bar
    engine.history_data = bars[count:]
    engine.run_backtesting()
    if getattr(engine, "input_error", None) is not None:
        raise engine.input_error
    if engine.datetime != bars[-1].datetime or any("Traceback (most recent call last)" in item for item in engine.messages):
        raise RuntimeError("官方策略运行未完成，请检查回测参数。")
    frame = engine.calculate_result()
    engine.calculate_statistics(output=False)
    if frame.empty:
        raise RuntimeError("没有生成回测结果。")
    # The upstream daily high-water mark starts at the first day's balance.
    # Include initial capital so a loss on day one is not reported as zero DD.
    frame["highlevel"] = frame["balance"].cummax().clip(lower=settings["capital"])
    frame["drawdown"] = frame["balance"] - frame["highlevel"]
    frame["ddpercent"] = frame["drawdown"] / frame["highlevel"] * 100
    sharpe = None
    if len(frame) > 1 and frame["balance"].min() > 0:
        returns = (frame["balance"] / frame["balance"].shift(1).fillna(settings["capital"])).map(math.log)
        deviation = float(returns.std())
        if deviation > 0:
            sharpe = clean_number(float(returns.mean()) / deviation * math.sqrt(365))
    equity = [{"date": str(day), "balance": clean_number(row["balance"]),
               "drawdown": clean_number(row["drawdown"]), "netPnl": clean_number(row["net_pnl"])} for day, row in frame.iterrows()]
    end_balance = float(frame["balance"].iloc[-1])
    statistics = {
        "totalReturn": (end_balance / settings["capital"] - 1) * 100,
        "endBalance": end_balance, "totalNetPnl": float(frame["net_pnl"].sum()),
        "maxDrawdown": float(frame["drawdown"].min()), "maxDdPercent": float(frame["ddpercent"].min()),
        "totalTradeCount": len(engine.trades), "totalCommission": float(frame["commission"].sum()),
        "totalSlippage": float(frame["slippage"].sum()), "totalDays": len(frame),
        "sharpeRatio": sharpe,
    }
    trades = [{"tradeId": trade.tradeid, "datetime": trade.datetime.isoformat(),
               "direction": trade.direction.name, "offset": trade.offset.name,
               "price": float(trade.price), "volume": float(trade.volume)} for trade in engine.trades.values()]
    warnings = []
    if payload["templateId"] in CUSTOM_CLASSES:
        warnings.append("CoinScope 自定义策略：目标波动率仅缩放策略持仓单位，不代表账户权益风险预算；反向信号先平仓后在后续 K 线开仓。")
    if spec["class"] is TestStrategy:
        warnings.append("委托流程演示使用已收盘 K 线派生的测试 Tick 和模拟报价范围，不是真实 Tick 回测。")
    if spec["class"] is DualThrustStrategy:
        warnings.append("沿用官方日内规则：UTC 日切，14:55 UTC 后发出平仓委托。")
    if len(frame) < 2:
        warnings.append("回测不足两个交易日，夏普比率暂不计算。")
    if not trades:
        warnings.append("本次历史范围没有触发成交，可扩大范围或调整策略参数。")
    if frame["balance"].min() <= 0:
        warnings.append("回测权益出现非正值，夏普比率不适用；该模型没有保证金和强平检查。")
    return {"runId": str(uuid.uuid4()), "templateId": payload["templateId"], "strategyName": spec["name"],
            "engine": engine_info(), "data": {"instId": payload["instId"], "bar": payload["bar"], "bars": len(bars),
                                           "warmupBars": count, "tradingBars": len(bars) - count,
            "start": bars[count].datetime.isoformat(), "end": bars[-1].datetime.isoformat(),
            "source": payload.get("dataSource", "provided"), "warnings": warnings},
            "settings": settings, "statistics": statistics, "equity": equity, "trades": trades,
            "logs": [str(entry).removeprefix("None\t")[:1200]
                     for entry in (engine.logs + [message for message in engine.messages
                                                 if not message.startswith("回放进度")])[-40:]]}
