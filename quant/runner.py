"""CoinScope adapter for pinned upstream examples and separate project templates.

The supported official examples retain upstream indicators and signals. The five
project templates share causal indicators; matching and daily PnL stay upstream.
"""
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
from decimal import Decimal, ROUND_CEILING, ROUND_DOWN
from functools import lru_cache
import hashlib
import inspect
import json
import math
from numbers import Real
from pathlib import Path
import random
import re
import uuid

import vnpy
import vnpy_ctastrategy
from vnpy.trader.constant import Direction, Exchange, Interval, Offset, Status
from vnpy.trader.object import BarData, TickData
from vnpy.trader.utility import round_to
from vnpy_ctastrategy.backtesting import BacktestingEngine
from vnpy_ctastrategy.base import StopOrderStatus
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
DEFAULT_STRATEGY_VERSION = "1.0.0"
MATCHING_RULE = "next-bar-open-ohlc-no-intrabar-ordering-v1"
MATCHING_MODEL = "next-bar-open-ohlc-all-or-none"
EXECUTION_MODES = {"research", "executable"}
BUDGET_REFERENCE_USDT = 200.0
MAX_ORDER_SIZE = Decimal("100")
FUNDS_EPSILON = Decimal("0.00000001")
SYMBOLS = {"BTC-USDT", "ETH-USDT", "XAUT-USDT"}
SWAP_SYMBOLS = {"BTC-USDT-SWAP", "ETH-USDT-SWAP"}
BOUNDS = {
    "capital": (10, 100000000, 100000),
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


STRATEGY_VERSIONS = {
    key: tuple(spec.get("versions", (DEFAULT_STRATEGY_VERSION,)))
    for key, spec in SPECS.items()
}


def warmup_count(spec, bar):
    if "warmupBars" in spec:
        return spec["warmupBars"][bar]
    return 100


class InputError(ValueError):
    def __init__(self, message, status=400, code=None):
        super().__init__(message)
        self.status = status
        self.code = code


def engine_info():
    return {"name": "vn.py CTA", "version": vnpy.__version__, "ctaVersion": vnpy_ctastrategy.__version__, "ctaCommit": CTA_COMMIT}


@lru_cache(maxsize=None)
def strategy_code_digest(strategy_class):
    try:
        source = inspect.getsource(strategy_class)
    except (OSError, TypeError):
        source = Path(inspect.getsourcefile(strategy_class)).read_text(encoding="utf-8")
    chunks = [f"class:{strategy_class.__module__}.{strategy_class.__qualname__}\n{source}"]
    paths = set()
    class_file = inspect.getsourcefile(strategy_class)
    if class_file:
        paths.add(Path(class_file).resolve())
    project = Path(__file__).resolve().parent
    for name in ("strategies.py", "indicators.py", "parallel_demo_strategies.py", "btc_drift_strategy.py"):
        path = project / name
        if path.is_file():
            paths.add(path.resolve())
    engine_file = inspect.getsourcefile(BacktestingEngine)
    if engine_file:
        engine_path = Path(engine_file).resolve()
        paths.add(engine_path)
        template = engine_path.with_name("template.py")
        if template.is_file():
            paths.add(template.resolve())
    for path in sorted(paths, key=lambda item: item.as_posix()):
        chunks.append(f"file:{path.name}\n{path.read_text(encoding='utf-8')}")
    return hashlib.sha256("\n\0\n".join(chunks).encode("utf-8")).hexdigest()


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
                      "version": STRATEGY_VERSIONS[key][0], "versions": list(STRATEGY_VERSIONS[key]),
                      "codeDigest": strategy_code_digest(spec["class"]),
                      "allowedBars": spec["allowedBars"], "minimumBars": spec["minimumBars"],
                      "warmupBars": {bar: warmup_count(spec, bar) for bar in spec["allowedBars"]},
                      "origin": spec.get("origin", "vnpy"), "priority": spec.get("priority", ""),
                      **({"paperOnly": True} if spec.get("paperOnly") else {}),
                      "sourceUrl": spec.get("sourceUrl") if "sourceUrl" in spec else f"https://github.com/vnpy/vnpy_ctastrategy/blob/{CTA_COMMIT}/vnpy_ctastrategy/strategies/{spec['file']}"})
    return {"engine": engine_info(), "templates": items,
            "rules": {"maxBars": 3000, "symbols": sorted(SYMBOLS), "model": "双向虚拟合约回测",
                      "swapSymbols": sorted(SWAP_SYMBOLS),
                      "matchingRule": MATCHING_RULE, "budgetReferenceUsdt": BUDGET_REFERENCE_USDT,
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
    versions = STRATEGY_VERSIONS[payload["templateId"]]
    strategy_version = payload.get("strategyVersion", versions[0])
    if not isinstance(strategy_version, str) or strategy_version not in versions:
        raise InputError("所选策略版本不在白名单中。")
    count = number(payload.get("bars"), "K 线根数", spec["minimumBars"][bar], 3000, True)
    settings = {key: number(payload.get(key, default), key, low, high)
                for key, (low, high, default) in BOUNDS.items()}
    settings["strategyVersion"] = strategy_version
    settings["seed"] = number(payload.get("seed", 0), "随机种子", 0, 2147483647, True)
    settings["minSize"] = number(payload.get("minSize", 0.000001), "最小下单量", 0.000001, 100)
    settings["lotSize"] = number(payload.get("lotSize", 0.000001), "数量步长", 0.000001, 100)
    settings["matchingRule"] = payload.get("matchingRule", MATCHING_RULE)
    if settings["matchingRule"] != MATCHING_RULE:
        raise InputError("撮合规则不在白名单中。")
    execution_mode = payload.get("executionMode", "research")
    if not isinstance(execution_mode, str) or execution_mode not in EXECUTION_MODES:
        raise InputError("executionMode 必须为 research 或 executable。")
    leverage = number(
        payload.get("leverage", 1), "杠杆倍数",
        0.00000001 if execution_mode == "research" else 1, 100000000)
    max_leverage = (
        number(payload.get("maxLeverage"), "公开最大杠杆", 1, 100000000)
        if payload.get("maxLeverage") is not None else None
    )
    participation_default = 0.01 if execution_mode == "executable" else 0
    participation = number(
        payload.get("maxVolumeParticipationRate", participation_default),
        "最大成交量参与率", 0, 1)
    if execution_mode == "executable" and participation <= 0:
        raise InputError("可执行验证的最大成交量参与率必须大于 0。")
    settings["executionMode"] = execution_mode
    settings["marketType"] = "SWAP" if symbol.endswith("-SWAP") else "SPOT"
    if execution_mode == "executable" and settings["marketType"] == "SPOT" and leverage != 1:
        raise InputError("可执行现货验证的 leverage 必须为 1。")
    if (execution_mode == "executable" and settings["marketType"] == "SWAP"
            and max_leverage is not None and leverage > max_leverage):
        raise InputError("可执行永续验证的 leverage 不得高于公开最大杠杆。")
    settings["leverage"] = (
        leverage if execution_mode == "executable" and settings["marketType"] == "SWAP" else 1
    )
    settings["maxLeverage"] = max_leverage
    settings["liquidityPolicy"] = (
        "bar_volume_participation" if execution_mode == "executable" else "none")
    settings["maxVolumeParticipationRate"] = participation if execution_mode == "executable" else 0.0
    include_funding = payload.get("includeFunding", False)
    if not isinstance(include_funding, bool):
        raise InputError("includeFunding 必须为布尔值。")
    settings["includeFunding"] = include_funding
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
        _reject_sub_microsecond(row.get("datetime"), "历史 K 线时间")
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
    settings["startAt"] = bars[0].datetime.isoformat()
    settings["endAt"] = bars[-1].datetime.isoformat()
    if ("startAt" in payload) != ("endAt" in payload):
        raise InputError("数据区间必须同时提供 startAt 和 endAt。")
    if "startAt" in payload:
        if parse_utc(payload["startAt"], "startAt") != bars[0].datetime:
            raise InputError("startAt 与首根历史 K 线时间不一致。")
        if parse_utc(payload["endAt"], "endAt") != bars[-1].datetime:
            raise InputError("endAt 与末根历史 K 线时间不一致。")
    settings["fundingEvents"] = validate_funding_events(
        payload.get("fundingEvents", []), bars, warmup_count(spec, bar), include_funding)
    settings["parameters"] = parameters
    return spec, bars, settings


def parse_utc(value, label):
    if not isinstance(value, str):
        raise InputError(f"{label} 必须为 UTC 时间文本。")
    _reject_sub_microsecond(value, label)
    try:
        timestamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if timestamp.tzinfo is None:
            raise ValueError()
        return timestamp.astimezone(timezone.utc)
    except (ValueError, TypeError, AttributeError):
        raise InputError(f"{label} 时间无效。") from None


def _reject_sub_microsecond(value, label):
    if not isinstance(value, str):
        return
    match = re.search(r"[Tt ]\d{2}:\d{2}:\d{2}[.,](\d+)", value)
    if match and len(match.group(1)) > 6:
        raise InputError(f"{label} 不得包含超过微秒的精度，不能截断。", 422)


def validate_funding_events(rows, bars, warmup, enabled):
    if rows is None:
        rows = []
    if not isinstance(rows, list):
        raise InputError("fundingEvents 必须为数组。")
    if not enabled:
        if rows:
            raise InputError("未启用资金费时不得提供 fundingEvents。")
        return []
    if not rows:
        raise InputError("启用资金费时必须提供至少一条 fundingEvents。", 422)
    if len(rows) > 5000:
        raise InputError("fundingEvents 数量超过上限。")
    study = {_as_utc(item.datetime) for item in bars[warmup:]}
    by_time = {}
    for row in rows:
        if not isinstance(row, dict) or set(row) - {"datetime", "rate"}:
            raise InputError("fundingEvents 每条仅允许 datetime 和 rate。")
        stamp = parse_utc(row.get("datetime"), "资金费结算时间")
        if stamp not in study:
            raise InputError("资金费结算时间必须与交易区间内的 K 线起点对齐。", 422)
        rate = number(row.get("rate"), "资金费率", -0.01, 0.01)
        if stamp in by_time and by_time[stamp] != rate:
            raise InputError("同一资金费结算时间存在冲突费率。", 422)
        by_time[stamp] = rate
    return [{"datetime": stamp.isoformat(), "rate": rate}
            for stamp, rate in sorted(by_time.items())]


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


class ExecutionDatasetEngine(DatasetEngine):
    """Keep upstream signals and matching, adding contract, funding and audit rules."""

    def __init__(self, warmup, settings):
        super().__init__(warmup)
        self.settings = settings
        self.minimum = Decimal(str(settings["minSize"]))
        self.lot = Decimal(str(settings["lotSize"]))
        self.effective_minimum = (
            self.minimum / self.lot
        ).to_integral_value(rounding=ROUND_CEILING) * self.lot
        self.position = Decimal(0)
        self.average_entry = Decimal(0)
        self._accounted_trade_ids = set()
        self._order_meta = {}
        self._order_sequence = 0
        self._reserved_capital = {}
        self._liquidity_deferred_ids = set()
        self._peak_order_notional = Decimal(0)
        self.execution_mode = settings["executionMode"]
        self.executable = self.execution_mode == "executable"
        self.market_type = settings["marketType"]
        self.leverage = Decimal(str(settings["leverage"]))
        self.starting_capital = Decimal(str(settings["capital"]))
        self.size_value = Decimal(str(settings["size"]))
        self.fee_rate = Decimal(str(settings["rate"]))
        self.slippage_rate = Decimal(str(settings["slippage"]))
        self._spot_cash = self.starting_capital if self.market_type == "SPOT" else Decimal(0)
        self._realized_gross = Decimal(0)
        self._fees = Decimal(0)
        self._slippage_cost = Decimal(0)
        self._funding_total = Decimal(0)
        self.funding_events = []
        self.funding_rates = {
            _as_utc(datetime.fromisoformat(event["datetime"])): float(event["rate"])
            for event in settings.get("fundingEvents", [])
        }

    def _volume(self, value):
        if isinstance(value, bool) or not isinstance(value, (Real, Decimal)):
            return None
        try:
            result = Decimal(str(value))
            if not result.is_finite() or result < 0 or result > Decimal("1000000"):
                return None
            return result
        except (ArithmeticError, ValueError):
            return None

    def _normalise_volume(self, requested, direction, offset):
        if requested is None:
            return None, "INVALID_ORDER_VOLUME"
        if requested < 0:
            return None, "INVALID_ORDER_VOLUME"
        if self._is_close(offset):
            if direction == Direction.LONG and self.position >= 0:
                return None, "NO_POSITION_TO_CLOSE"
            if direction == Direction.SHORT and self.position <= 0:
                return None, "NO_POSITION_TO_CLOSE"
            available = abs(self.position)
            if requested >= available:
                quantity = available
            else:
                quantity = (requested / self.lot).to_integral_value(rounding=ROUND_DOWN) * self.lot
        else:
            quantity = (requested / self.lot).to_integral_value(rounding=ROUND_DOWN) * self.lot
        if quantity <= 0 or quantity < self.effective_minimum:
            return None, "BELOW_MIN_ORDER_SIZE"
        if not self._is_close(offset) and quantity > MAX_ORDER_SIZE:
            return None, "ORDER_ABOVE_MAX_SIZE"
        return quantity, None

    def _is_close(self, offset):
        return offset in {Offset.CLOSE, Offset.CLOSETODAY, Offset.CLOSEYESTERDAY}

    def _track_order_notional(self, quantity, price):
        notional = abs(quantity) * self.size_value * Decimal(str(price))
        self._peak_order_notional = max(self._peak_order_notional, notional)

    def _mark_price(self, explicit=None):
        if explicit is not None:
            return Decimal(str(explicit))
        bar = getattr(self, "bar", None)
        if bar is None:
            return self.average_entry
        return Decimal(str(bar.close_price))

    def _occupied_capital(self):
        if not self.executable or self.position == 0:
            return Decimal(0)
        if self.market_type == "SWAP":
            return abs(self.position) * self.size_value * self.average_entry / self.leverage
        return max(self.position, Decimal(0)) * self.size_value * self.average_entry

    def _reserved_funds(self):
        return sum(self._reserved_capital.values(), Decimal(0)) if self.executable else Decimal(0)

    def _unrealized_pnl(self, mark_price):
        if self.position > 0:
            return (mark_price - self.average_entry) * self.position * self.size_value
        if self.position < 0:
            return (self.average_entry - mark_price) * abs(self.position) * self.size_value
        return Decimal(0)

    def _available_funds(self, mark_price=None):
        if not self.executable:
            return self.starting_capital
        reserved = self._reserved_funds()
        if self.market_type == "SPOT":
            return self._spot_cash - reserved
        mark = self._mark_price(mark_price)
        equity = (
            self.starting_capital + self._realized_gross - self._fees
            - self._slippage_cost + self._funding_total + self._unrealized_pnl(mark)
        )
        return equity - self._occupied_capital() - reserved

    def _required_funds(self, direction, offset, quantity, price):
        if not self.executable:
            return None
        if self._is_close(offset):
            return Decimal(0)
        notional = abs(quantity) * self.size_value * Decimal(str(price))
        costs = notional * self.fee_rate + abs(quantity) * self.size_value * self.slippage_rate
        if self.market_type == "SPOT":
            return notional + costs if direction == Direction.LONG else Decimal(0)
        return notional / self.leverage + costs

    def _funds_snapshot(self, mark_price=None):
        occupied = self._occupied_capital()
        reserved = self._reserved_funds()
        return occupied, reserved, self._available_funds(mark_price)

    def _reject(self, direction, offset, price, requested, reason, kind, *, normalised=None,
                required_funds=None, available_funds=None, occupied_funds=None, reserved_funds=None,
                liquidity_cap=None, fillable_volume=None):
        self._order_sequence += 1
        order_id = f"REJECTED-{self._order_sequence}"
        self._order_meta[order_id] = {
            "orderId": order_id,
            "kind": kind,
            "sequence": self._order_sequence,
            "submittedAt": self.datetime.isoformat() if self.datetime else None,
            "direction": direction.name,
            "offset": offset.name,
            "price": float(price) if price is not None and math.isfinite(float(price)) else None,
            "requestedVolume": float(requested) if requested is not None else None,
            "normalisedVolume": float(normalised) if normalised is not None else None,
            "requiredFunds": float(required_funds) if required_funds is not None else None,
            "availableFunds": float(available_funds) if available_funds is not None else None,
            "occupiedFunds": float(occupied_funds) if occupied_funds is not None else None,
            "reservedFunds": float(reserved_funds) if reserved_funds is not None else None,
            "liquidityCap": float(liquidity_cap) if liquidity_cap is not None else None,
            "fillableVolume": float(fillable_volume) if fillable_volume is not None else None,
            "status": "REJECTED",
            "reasonCode": reason,
            "reason": reason,
            "zeroVolumeBars": 0,
            "priceCheckedBars": 0,
            "liquidityBlockedBars": 0,
            "lastCheckedAt": None,
        }
        return []

    def send_order(self, strategy, direction, offset, price, volume, stop, lock, net):
        requested = self._volume(volume)
        if requested is None:
            return self._reject(direction, offset, price, None, "INVALID_ORDER_VOLUME", "STOP" if stop else "LIMIT")
        if isinstance(price, bool) or not isinstance(price, Real) or not math.isfinite(float(price)) or price <= 0:
            return self._reject(direction, offset, price, requested, "INVALID_ORDER_PRICE", "STOP" if stop else "LIMIT")
        quantity, reason = self._normalise_volume(requested, direction, offset)
        if reason:
            return self._reject(direction, offset, price, requested, reason, "STOP" if stop else "LIMIT")
        rounded_price = round_to(float(price), float(self.settings["priceTick"]))
        self._track_order_notional(quantity, rounded_price)
        required = None
        occupied = reserved = available = None
        if self.executable:
            occupied, reserved, available = self._funds_snapshot()
            if self.market_type == "SPOT" and not self._is_close(offset) and direction == Direction.SHORT:
                return self._reject(
                    direction, offset, rounded_price, requested, "SPOT_SHORT_NOT_ALLOWED",
                    "STOP" if stop else "LIMIT", normalised=quantity,
                    available_funds=available, occupied_funds=occupied, reserved_funds=reserved)
            required = self._required_funds(direction, offset, quantity, rounded_price)
            if not self._is_close(offset) and required > available + FUNDS_EPSILON:
                reason = (
                    "INSUFFICIENT_BUYING_POWER"
                    if self.market_type == "SPOT" else "INSUFFICIENT_MARGIN"
                )
                return self._reject(
                    direction, offset, rounded_price, requested, reason, "STOP" if stop else "LIMIT",
                    normalised=quantity, required_funds=required, available_funds=available,
                    occupied_funds=occupied, reserved_funds=reserved)
        order_ids = super().send_order(strategy, direction, offset, rounded_price, float(quantity), stop, lock, net)
        if not order_ids:
            return self._reject(
                direction, offset, rounded_price, requested, "ORDER_NOT_ACCEPTED",
                "STOP" if stop else "LIMIT", normalised=quantity, required_funds=required,
                available_funds=available, occupied_funds=occupied, reserved_funds=reserved)
        self._order_sequence += 1
        order_id = order_ids[0]
        self._order_meta[order_id] = {
            "orderId": order_id,
            "kind": "STOP" if stop else "LIMIT",
            "sequence": self._order_sequence,
            "submittedAt": self.datetime.isoformat() if self.datetime else None,
            "direction": direction.name,
            "offset": offset.name,
            "price": float(rounded_price),
            "requestedVolume": float(requested),
            "normalisedVolume": float(quantity),
            "sizeAdjusted": not math.isclose(float(requested), float(quantity), rel_tol=0, abs_tol=1e-15),
            "requiredFunds": float(required) if required is not None else None,
            "availableFunds": float(available) if available is not None else None,
            "occupiedFunds": float(occupied) if occupied is not None else None,
            "reservedFunds": float(reserved) if reserved is not None else None,
            "liquidityCap": None,
            "fillableVolume": None,
            "status": "PENDING",
            "reasonCode": None,
            "reason": None,
            "zeroVolumeBars": 0,
            "priceCheckedBars": 0,
            "liquidityBlockedBars": 0,
            "lastCheckedAt": None,
        }
        if self.executable and required is not None and required > 0:
            self._reserved_capital[order_id] = required
        return order_ids

    def _release_reservation(self, order_id):
        self._reserved_capital.pop(order_id, None)

    def _reject_active_order(self, order_id, reason, is_stop):
        meta = self._order_meta.get(order_id)
        if is_stop:
            order = self.active_stop_orders.pop(order_id, None)
            if order is not None:
                order.status = StopOrderStatus.CANCELLED
                self.strategy.on_stop_order(order)
        else:
            order = self.active_limit_orders.pop(order_id, None)
            if order is not None:
                order.status = Status.REJECTED
                self.strategy.on_order(order)
        if meta is not None:
            meta["status"] = "REJECTED"
            meta["reasonCode"] = reason
            meta["reason"] = reason
        self._release_reservation(order_id)

    def _pending_reason(self, meta):
        if meta.get("liquidityBlockedBars"):
            return "LIQUIDITY_LIMIT"
        if meta["zeroVolumeBars"] and meta["priceCheckedBars"]:
            return "ZERO_VOLUME_AND_NO_PRICE_CROSS"
        if meta["zeroVolumeBars"]:
            return "ZERO_VOLUME"
        if meta["priceCheckedBars"]:
            return "NO_PRICE_CROSS"
        return "CANCELLED_BY_STRATEGY"

    def _mark_cancelled(self, order_id):
        meta = self._order_meta.get(order_id)
        if not meta or meta["status"] in {"FILLED", "REJECTED", "CANCELLED"}:
            return
        meta["status"] = "CANCELLED"
        reason = self._pending_reason(meta)
        meta["reasonCode"] = reason
        meta["reason"] = reason
        self._release_reservation(order_id)

    def cancel_order(self, strategy, vt_orderid):
        self._mark_cancelled(vt_orderid)
        return super().cancel_order(strategy, vt_orderid)

    def cancel_limit_order(self, strategy, vt_orderid):
        self._mark_cancelled(vt_orderid)
        return super().cancel_limit_order(strategy, vt_orderid)

    def cancel_stop_order(self, strategy, vt_orderid):
        self._mark_cancelled(vt_orderid)
        return super().cancel_stop_order(strategy, vt_orderid)

    def _charge_funding(self, bar):
        stamp = _as_utc(bar.datetime)
        if stamp not in self.funding_rates:
            return
        rate = self.funding_rates[stamp]
        notional = float(self.position) * self.settings["size"] * bar.open_price
        fee = -notional * rate
        self._funding_total += Decimal(str(fee))
        if self.market_type == "SPOT":
            self._spot_cash += Decimal(str(fee))
        self.funding_events.append({
            "datetime": stamp.isoformat(),
            "rate": rate,
            "positionBefore": float(self.position),
            "markPrice": bar.open_price,
            "notional": notional,
            "fee": fee,
        })

    def _apply_fill_accounting(self, trade):
        signed = Decimal(str(trade.volume)) * _trade_direction(trade.direction)
        trade_price = Decimal(str(trade.price))
        before = self.position
        if before == 0 or before * signed > 0:
            total = abs(before) + abs(signed)
            self.average_entry = (
                self.average_entry * abs(before) + trade_price * abs(signed)
            ) / total
            self.position = before + signed
        else:
            closed = min(abs(before), abs(signed))
            direction = Decimal(1) if before > 0 else Decimal(-1)
            self._realized_gross += (
                (trade_price - self.average_entry) * closed
                * direction * self.size_value
            )
            remaining = abs(signed) - closed
            if remaining:
                self.position = Decimal(_trade_direction(trade.direction)) * remaining
                self.average_entry = trade_price
            else:
                self.position = before + signed
                if self.position == 0:
                    self.average_entry = Decimal(0)
        notional = abs(signed) * self.size_value * trade_price
        fee = notional * self.fee_rate
        slippage = abs(signed) * self.size_value * self.slippage_rate
        self._fees += fee
        self._slippage_cost += slippage
        if self.market_type == "SPOT":
            if trade.direction == Direction.LONG:
                self._spot_cash -= notional + fee + slippage
            else:
                self._spot_cash += notional - fee - slippage

    def _record_new_trades(self, before_trade_ids, before_stop_ids):
        for trade_id, trade in self.trades.items():
            if trade_id in before_trade_ids:
                continue
            meta = self._order_meta.get(trade.vt_orderid)
            if meta is None:
                for stop_id in before_stop_ids:
                    stop = self.stop_orders.get(stop_id)
                    if stop and trade.vt_orderid in stop.vt_orderids:
                        meta = self._order_meta.get(stop_id)
                        self._order_meta[trade.vt_orderid] = meta
                        break
            if meta is not None:
                meta["status"] = "FILLED"
                meta["reasonCode"] = None
                meta["reason"] = None
                meta["filledAt"] = trade.datetime.isoformat()
                meta["fillPrice"] = float(trade.price)
                meta["fillVolume"] = float(trade.volume)
                meta["tradeId"] = trade.tradeid
                self._release_reservation(meta["orderId"])
            self._apply_fill_accounting(trade)
            self._accounted_trade_ids.add(trade_id)

    def _limit_cross_price(self, order, bar):
        if order.direction == Direction.LONG:
            if order.price >= bar.low_price and bar.low_price > 0:
                return min(order.price, bar.open_price)
        elif order.price <= bar.high_price and bar.high_price > 0:
            return max(order.price, bar.open_price)
        return None

    def _stop_cross_price(self, order, bar):
        if order.direction == Direction.LONG:
            if order.price <= bar.high_price:
                return max(order.price, bar.open_price)
        elif order.price >= bar.low_price:
            return min(order.price, bar.open_price)
        return None

    def _fillable_volume(self, capacity):
        if capacity <= 0:
            return Decimal(0)
        return (capacity / self.lot).to_integral_value(rounding=ROUND_DOWN) * self.lot

    def _gate_order_funds(self, order_id, direction, offset, quantity, trade_price, mark_price, is_stop):
        meta = self._order_meta.get(order_id)
        if meta is None:
            return True
        own = self._reserved_capital.get(order_id, Decimal(0))
        occupied = self._occupied_capital()
        total_reserved = self._reserved_funds()
        reserved_other = total_reserved - own
        available_for_order = self._available_funds(mark_price) + own
        required = self._required_funds(direction, offset, quantity, trade_price)
        meta["requiredFunds"] = float(required) if required is not None else None
        meta["availableFunds"] = float(available_for_order)
        meta["occupiedFunds"] = float(occupied)
        meta["reservedFunds"] = float(reserved_other)
        if self._is_close(offset):
            self._release_reservation(order_id)
            return True
        if required <= available_for_order + FUNDS_EPSILON:
            if required > 0:
                self._reserved_capital[order_id] = required
            else:
                self._release_reservation(order_id)
            return True
        reason = "INSUFFICIENT_BUYING_POWER" if self.market_type == "SPOT" else "INSUFFICIENT_MARGIN"
        self._reject_active_order(order_id, reason, is_stop)
        return False

    def _gate_orders(self, bar):
        total_capacity = (
            Decimal(str(bar.volume))
            * Decimal(str(self.settings["maxVolumeParticipationRate"]))
        )
        remaining_capacity = total_capacity
        mark_price = bar.open_price
        held_limits = {}
        held_stops = {}
        for order_id, order in list(self.active_limit_orders.items()):
            trade_price = self._limit_cross_price(order, bar)
            if trade_price is None:
                continue
            quantity = Decimal(str(order.volume))
            if not self._gate_order_funds(
                    order_id, order.direction, order.offset, quantity, trade_price, mark_price, False):
                continue
            meta = self._order_meta.get(order_id)
            fillable = min(quantity, self._fillable_volume(remaining_capacity))
            if meta is not None:
                meta["liquidityCap"] = float(total_capacity)
                meta["fillableVolume"] = float(fillable)
            if quantity > remaining_capacity + FUNDS_EPSILON:
                if meta is not None:
                    meta["liquidityBlockedBars"] += 1
                    meta["lastCheckedAt"] = bar.datetime.isoformat()
                    meta["reasonCode"] = "LIQUIDITY_LIMIT"
                    meta["reason"] = "LIQUIDITY_LIMIT"
                self._liquidity_deferred_ids.add(order_id)
                held_limits[order_id] = self.active_limit_orders.pop(order_id)
                continue
            if meta is not None:
                meta["reasonCode"] = None
                meta["reason"] = None
            remaining_capacity -= quantity
        for order_id, order in list(self.active_stop_orders.items()):
            trade_price = self._stop_cross_price(order, bar)
            if trade_price is None:
                continue
            quantity = Decimal(str(order.volume))
            if not self._gate_order_funds(
                    order_id, order.direction, order.offset, quantity, trade_price, mark_price, True):
                continue
            meta = self._order_meta.get(order_id)
            fillable = min(quantity, self._fillable_volume(remaining_capacity))
            if meta is not None:
                meta["liquidityCap"] = float(total_capacity)
                meta["fillableVolume"] = float(fillable)
            if quantity > remaining_capacity + FUNDS_EPSILON:
                if meta is not None:
                    meta["liquidityBlockedBars"] += 1
                    meta["lastCheckedAt"] = bar.datetime.isoformat()
                    meta["reasonCode"] = "LIQUIDITY_LIMIT"
                    meta["reason"] = "LIQUIDITY_LIMIT"
                self._liquidity_deferred_ids.add(order_id)
                held_stops[order_id] = self.active_stop_orders.pop(order_id)
                continue
            if meta is not None:
                meta["reasonCode"] = None
                meta["reason"] = None
            remaining_capacity -= quantity
        return held_limits, held_stops

    def new_bar(self, bar):
        self.bar = bar
        self.datetime = bar.datetime
        self._charge_funding(bar)
        before_trade_ids = set(self.trades)
        before_stop_ids = set(self.active_stop_orders)
        original_limit_ids = list(self.active_limit_orders)
        original_stop_ids = list(self.active_stop_orders)
        active_ids = set(self.active_limit_orders) | before_stop_ids
        if bar.volume <= 0:
            for order_id in active_ids:
                meta = self._order_meta.get(order_id)
                if meta is not None:
                    meta["zeroVolumeBars"] += 1
                    meta["lastCheckedAt"] = bar.datetime.isoformat()
                    meta["reasonCode"] = "ZERO_VOLUME"
                    meta["reason"] = "ZERO_VOLUME"
        else:
            for order_id in active_ids:
                meta = self._order_meta.get(order_id)
                if meta is not None:
                    meta["priceCheckedBars"] += 1
                    meta["lastCheckedAt"] = bar.datetime.isoformat()
            held_limits, held_stops = ({}, {}) if not self.executable else self._gate_orders(bar)
            self.cross_limit_order()
            self.cross_stop_order()
            for order_id, order in held_limits.items():
                self.active_limit_orders.setdefault(order_id, order)
            for order_id, order in held_stops.items():
                self.active_stop_orders.setdefault(order_id, order)
            current_limits = dict(self.active_limit_orders)
            self.active_limit_orders = {
                order_id: current_limits[order_id]
                for order_id in original_limit_ids if order_id in current_limits
            }
            for order_id, order in current_limits.items():
                if order_id not in self.active_limit_orders:
                    self.active_limit_orders[order_id] = order
            current_stops = dict(self.active_stop_orders)
            self.active_stop_orders = {
                order_id: current_stops[order_id]
                for order_id in original_stop_ids if order_id in current_stops
            }
            for order_id, order in current_stops.items():
                if order_id not in self.active_stop_orders:
                    self.active_stop_orders[order_id] = order
            self._record_new_trades(before_trade_ids, before_stop_ids)
        self.strategy.on_bar(bar)
        self.update_daily_close(bar.close_price)

    def unfilled(self):
        rows = []
        for meta in self._order_meta.values():
            if meta["status"] == "FILLED":
                continue
            if meta["status"] == "PENDING":
                meta["status"] = "OPEN_AT_END"
                reason = self._pending_reason(meta)
                if reason == "CANCELLED_BY_STRATEGY":
                    reason = "OPEN_AT_END"
                meta["reasonCode"] = reason
                meta["reason"] = reason
            elif meta["status"] == "OPEN_AT_END":
                reason = self._pending_reason(meta)
                if reason != "CANCELLED_BY_STRATEGY":
                    meta["reasonCode"] = reason
                    meta["reason"] = reason
            rows.append({
                "orderId": meta["orderId"],
                "kind": meta["kind"],
                "submittedAt": meta["submittedAt"],
                "direction": meta["direction"],
                "offset": meta["offset"],
                "price": meta["price"],
                "requestedVolume": meta["requestedVolume"],
                "normalisedVolume": meta["normalisedVolume"],
                "requiredFunds": meta.get("requiredFunds"),
                "availableFunds": meta.get("availableFunds"),
                "occupiedFunds": meta.get("occupiedFunds"),
                "reservedFunds": meta.get("reservedFunds"),
                "liquidityCap": meta.get("liquidityCap"),
                "fillableVolume": meta.get("fillableVolume"),
                "status": meta["status"],
                "reasonCode": meta["reasonCode"],
                "reason": meta["reason"],
                "zeroVolumeBars": meta["zeroVolumeBars"],
                "priceCheckedBars": meta["priceCheckedBars"],
                "liquidityBlockedBars": meta["liquidityBlockedBars"],
                "lastCheckedAt": meta["lastCheckedAt"],
                "sequence": meta["sequence"],
            })
        return sorted(rows, key=lambda row: row["sequence"])

    def execution_validation(self, unfilled_orders):
        starting_capital = float(self.starting_capital)
        if self.executable:
            occupied = float(self._occupied_capital())
            reserved = float(self._reserved_funds())
            available = float(self._available_funds())
            funds_model = "spot_cash" if self.market_type == "SPOT" else "isolated_margin"
            capital_constrained = True
            liquidity_constrained = True
            liquidity_policy = "bar_volume_participation"
            spot_buying_power = starting_capital if self.market_type == "SPOT" else None
            limitations = [
                "可执行验证按起始本金冻结资金并按成交量参与率限额，不模拟逐档盘口深度、部分成交、排队、真实延迟或强平。",
                "成交量参与率是容量假设而非历史盘口证明；手续费、滑点和资金费均按输入假设计算。",
                "撮合仍为下一根 K 线 OHLC 的全量成交或无成交近似，不能替代模拟盘或逐笔执行验证。",
            ]
        else:
            occupied = reserved = 0.0
            available = starting_capital
            funds_model = "none"
            capital_constrained = False
            liquidity_constrained = False
            liquidity_policy = "none"
            spot_buying_power = None
            limitations = [
                "当前为无资金约束研究回放：起始本金仅用于收益归一化和结果记录，不校验保证金、现货购买力、占用或预留资金，不能用于资金可行性判断。",
                "不限制成交量参与率，正成交量只作为成交挡板，不能据此判断 200 USDT 等实际资金规模可执行。",
                "撮合为下一根 K 线 OHLC 的全量成交或无成交近似，不模拟盘口深度、部分成交、排队、延迟、冲击成本或强平。",
            ]
        rejected = sum(1 for meta in self._order_meta.values() if meta["status"] == "REJECTED")
        return {
            "mode": self.execution_mode,
            "capitalConstrained": capital_constrained,
            "liquidityConstrained": liquidity_constrained,
            "fundsModel": funds_model,
            "constraints": {
                "startingCapital": starting_capital,
                "leverage": float(self.leverage),
                "maxLeverage": (
                    float(self.settings["maxLeverage"])
                    if self.settings.get("maxLeverage") is not None else None),
                "spotBuyingPower": spot_buying_power,
                "liquidityPolicy": liquidity_policy,
                "maxVolumeParticipationRate": float(self.settings["maxVolumeParticipationRate"]),
                "volumeUnit": "contract" if self.market_type == "SWAP" else "base",
                "quantityRule": "min_size_and_lot_step",
            },
            "capitalUsage": {
                "initialCapital": starting_capital,
                "endingOccupiedCapital": occupied,
                "endingReservedCapital": reserved,
                "endingAvailableCapital": available,
                "peakOrderNotional": float(self._peak_order_notional),
            },
            "counts": {
                "rejectedOrders": rejected,
                "liquidityDeferredOrders": len(self._liquidity_deferred_ids),
                "unfilledAtEnd": sum(
                    1 for row in unfilled_orders if row["status"] == "OPEN_AT_END"),
            },
            "matchingModel": MATCHING_MODEL,
            "idealizedMatching": True,
            "limitations": limitations,
        }


def clean_number(value):
    return float(value) if value is not None and math.isfinite(float(value)) else None


def run_backtest(payload):
    symbol = payload.get("instId") if isinstance(payload, dict) else None
    validator = (lambda value: value in SWAP_SYMBOLS) if isinstance(symbol, str) and symbol.endswith("-SWAP") else valid_spot
    spec, bars, settings = validate(payload, validator)
    count = warmup_count(spec, payload["bar"])
    return _run_research_backtest(payload, spec, bars, settings, count)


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


def _canonical_input(payload, spec, bars, settings):
    return {
        "schema": "coinscope-backtest-v2",
        "templateId": payload["templateId"],
        "strategyVersion": settings["strategyVersion"],
        "strategyCodeDigest": strategy_code_digest(spec["class"]),
        "instId": payload["instId"],
        "bar": payload["bar"],
        "bars": len(bars),
        "startAt": bars[0].datetime.isoformat(),
        "endAt": bars[-1].datetime.isoformat(),
        "capital": settings["capital"],
        "rate": settings["rate"],
        "slippage": settings["slippage"],
        "size": settings["size"],
        "priceTick": settings["priceTick"],
        "minSize": settings["minSize"],
        "lotSize": settings["lotSize"],
        "seed": settings["seed"],
        "matchingRule": settings["matchingRule"],
        "executionMode": settings["executionMode"],
        "leverage": settings["leverage"],
        "liquidityPolicy": settings["liquidityPolicy"],
        "maxVolumeParticipationRate": settings["maxVolumeParticipationRate"],
        "includeFunding": settings["includeFunding"],
        "fundingEvents": settings["fundingEvents"],
        "parameters": settings["parameters"],
        "candles": [{
            "datetime": item.datetime.isoformat(),
            "open": item.open_price,
            "high": item.high_price,
            "low": item.low_price,
            "close": item.close_price,
            "volume": item.volume,
        } for item in bars],
    }


def _input_digest(payload, spec, bars, settings):
    canonical = json.dumps(_canonical_input(payload, spec, bars, settings),
                           ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _request_digest(payload, spec, bars, settings):
    canonical = _canonical_input(payload, spec, bars, settings)
    canonical.pop("candles")
    encoded = json.dumps(canonical, ensure_ascii=False, sort_keys=True,
                         separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def _seed_random(seed):
    random.seed(seed)
    try:
        import numpy
        numpy.random.seed(seed)
    except ImportError:
        pass


def _funding_by_day(funding_events, frame):
    by_day = defaultdict(float)
    for event in funding_events:
        day = datetime.fromisoformat(event["datetime"]).date()
        if day not in frame.index:
            raise RuntimeError("资金费结算日不在回测权益日期内。")
        by_day[day] += event["fee"]
    return by_day


def _apply_funding(frame, funding_events):
    by_day = _funding_by_day(funding_events, frame)
    frame["funding"] = [by_day.get(day, 0.0) for day in frame.index]
    frame["net_pnl"] = frame["net_pnl"] + frame["funding"]


def _trade_direction(direction):
    return 1 if direction == Direction.LONG else -1


def _as_utc(value):
    return value.astimezone(timezone.utc) if value.tzinfo else value.replace(tzinfo=timezone.utc)


def _build_trade_ledger(engine, bars, settings, count, bar_period):
    trading_bars = bars[count:]
    rates = {
        _as_utc(datetime.fromisoformat(event["datetime"])): float(event["rate"])
        for event in settings["fundingEvents"]
    }
    raw_trades = list(engine.trades.values())
    by_stamp = defaultdict(list)
    for trade in raw_trades:
        by_stamp[_as_utc(trade.datetime)].append(trade)
    position = Decimal(0)
    average_entry = Decimal(0)
    realized_gross = 0.0
    fees = 0.0
    slippage_cost = 0.0
    funding_total = 0.0
    daily_equity = {}
    trade_rows = []
    expected_funding = []
    multiplier = float(settings["size"])
    rate = float(settings["rate"])
    slippage = float(settings["slippage"])
    for bar in trading_bars:
        stamp = _as_utc(bar.datetime)
        if stamp in rates:
            notional = float(position) * multiplier * bar.open_price
            fee = -notional * rates[stamp]
            funding_total += fee
            expected_funding.append({
                "datetime": stamp.isoformat(),
                "rate": rates[stamp],
                "positionBefore": float(position),
                "markPrice": bar.open_price,
                "notional": notional,
                "fee": fee,
            })
        for trade in by_stamp.pop(stamp, []):
            signed = Decimal(str(trade.volume)) * _trade_direction(trade.direction)
            trade_price = Decimal(str(trade.price))
            before = position
            gross = 0.0
            if before == 0 or before * signed > 0:
                total = abs(before) + abs(signed)
                average_entry = ((average_entry * abs(before)) + trade_price * abs(signed)) / total
                position = before + signed
            else:
                closed = min(abs(before), abs(signed))
                gross = float(
                    (trade_price - average_entry if before > 0 else average_entry - trade_price)
                    * closed * Decimal(str(multiplier))
                )
                remaining = abs(signed) - closed
                if remaining:
                    position = Decimal(_trade_direction(trade.direction)) * remaining
                    average_entry = trade_price
                else:
                    position = before + signed
                    if position == 0:
                        average_entry = Decimal(0)
            quantity = float(abs(signed))
            trade_fee = quantity * multiplier * float(trade_price) * rate
            trade_slippage = quantity * multiplier * slippage
            fees += trade_fee
            slippage_cost += trade_slippage
            realized_gross += gross
            unrealized = float(
                (Decimal(str(bar.close_price)) - average_entry) * position * Decimal(str(multiplier))
            ) if position > 0 else float(
                (average_entry - Decimal(str(bar.close_price))) * abs(position) * Decimal(str(multiplier))
            ) if position < 0 else 0.0
            meta = engine._order_meta.get(trade.vt_orderid)
            submitted_at = meta.get("submittedAt") if meta else None
            bars_to_fill = None
            if submitted_at:
                submitted = datetime.fromisoformat(submitted_at)
                bars_to_fill = int((bar.datetime - submitted).total_seconds() // INTERVALS[bar_period])
                if bars_to_fill <= 0:
                    raise RuntimeError("撮合出现同根 K 线前视成交。")
            trade_rows.append({
                "tradeId": trade.tradeid,
                "orderId": trade.orderid,
                "datetime": _as_utc(trade.datetime).isoformat(),
                "direction": trade.direction.name,
                "offset": trade.offset.name,
                "price": float(trade.price),
                "volume": quantity,
                "requestedVolume": meta.get("requestedVolume") if meta else None,
                "normalisedVolume": meta.get("normalisedVolume") if meta else quantity,
                "submittedAt": submitted_at,
                "barsToFill": bars_to_fill,
                "delayedByZeroVolumeBars": meta.get("zeroVolumeBars", 0) if meta else 0,
                "delayedByLiquidityBars": meta.get("liquidityBlockedBars", 0) if meta else 0,
                "fee": trade_fee,
                "slippageCost": trade_slippage,
                "fundingFee": 0.0,
                "grossPnl": gross,
                "netPnl": gross - trade_fee - trade_slippage,
                "cashFlow": gross - trade_fee - trade_slippage,
                "positionAfter": float(position),
                "entryPriceAfter": float(average_entry) if position else None,
                "unrealizedPnlAfter": unrealized,
                "barClose": float(bar.close_price),
                "equityAfter": settings["capital"] + realized_gross - fees - slippage_cost
                + funding_total + unrealized,
                "matchingRule": settings["matchingRule"],
            })
        unrealized = float(
            (Decimal(str(bar.close_price)) - average_entry) * position * Decimal(str(multiplier))
        ) if position > 0 else float(
            (average_entry - Decimal(str(bar.close_price))) * abs(position) * Decimal(str(multiplier))
        ) if position < 0 else 0.0
        daily_equity[bar.datetime.date()] = (
            settings["capital"] + realized_gross - fees - slippage_cost + funding_total + unrealized
        )
    if by_stamp:
        raise RuntimeError("成交时间超出回测交易区间。")
    if len(expected_funding) != len(engine.funding_events):
        raise RuntimeError("资金费结算次数与资金费事件不一致。")
    for expected, actual in zip(expected_funding, engine.funding_events):
        for key in ("datetime", "rate", "positionBefore", "markPrice", "notional", "fee"):
            if isinstance(expected[key], str):
                if expected[key] != actual[key]:
                    raise RuntimeError("资金费结算记录与独立账本不一致。")
            elif not math.isclose(expected[key], actual[key], rel_tol=1e-12, abs_tol=1e-10):
                raise RuntimeError("资金费结算记录与独立账本不一致。")
    unrealized_end = float(
        (Decimal(str(trading_bars[-1].close_price)) - average_entry) * position
        * Decimal(str(multiplier))
    ) if position > 0 else float(
        (average_entry - Decimal(str(trading_bars[-1].close_price))) * abs(position)
        * Decimal(str(multiplier))
    ) if position < 0 else 0.0
    return {
        "trades": trade_rows,
        "fundingEvents": expected_funding,
        "fundingTotal": funding_total,
        "realizedGross": realized_gross,
        "fees": fees,
        "slippageCost": slippage_cost,
        "endingPosition": float(position),
        "endingUnrealized": unrealized_end,
        "endingEquity": settings["capital"] + realized_gross - fees - slippage_cost
        + funding_total + unrealized_end,
        "dailyEquity": daily_equity,
    }


def _run_research_backtest(payload, spec, bars, settings, count):
    digest = _input_digest(payload, spec, bars, settings)
    _seed_random(settings["seed"])
    engine = ExecutionDatasetEngine(bars[:count], settings)
    engine.set_parameters(vt_symbol=f"{payload['instId']}.LOCAL", interval=bars[0].interval,
                          start=bars[count].datetime, end=bars[-1].datetime,
                          rate=settings["rate"], slippage=settings["slippage"], size=settings["size"],
                          pricetick=settings["priceTick"], capital=settings["capital"], annual_days=365)
    engine.add_strategy(spec["class"], settings["parameters"])
    if payload["templateId"] in CUSTOM_CLASSES:
        engine.strategy.coinscope_bar = payload["bar"]
        engine.strategy.indicator_evaluator = _evaluate_validated_indicators
    if spec["class"] is BollChannelStrategy:
        engine.strategy.on_bar = engine.strategy.on_15min_bar
    elif spec["class"] is TestStrategy:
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
    if frame.empty:
        raise RuntimeError("没有生成回测结果。")
    _apply_funding(frame, engine.funding_events)
    frame["balance"] = frame["net_pnl"].cumsum() + settings["capital"]
    engine.calculate_statistics(df=frame, output=False)
    frame["highlevel"] = frame["balance"].cummax().clip(lower=settings["capital"])
    frame["drawdown"] = frame["balance"] - frame["highlevel"]
    frame["ddpercent"] = frame["drawdown"] / frame["highlevel"] * 100
    ledger = _build_trade_ledger(engine, bars, settings, count, payload["bar"])
    reported_end = float(frame["balance"].iloc[-1])
    ledger_end = float(ledger["endingEquity"])
    tolerance = max(1e-6, abs(ledger_end) * 1e-9)
    daily_errors = [
        abs(float(frame.loc[day, "balance"]) - ledger["dailyEquity"][day])
        for day in frame.index if day in ledger["dailyEquity"]
    ]
    if len(daily_errors) != len(frame) or max(daily_errors, default=0.0) > tolerance:
        raise RuntimeError("回测日权益与独立逐笔账本不一致。")
    if abs(reported_end - ledger_end) > tolerance:
        raise RuntimeError("回测期末权益与独立逐笔账本不一致。")
    sharpe = None
    if len(frame) > 1 and frame["balance"].min() > 0:
        returns = (frame["balance"] / frame["balance"].shift(1).fillna(settings["capital"])).map(math.log)
        deviation = float(returns.std())
        if deviation > 0:
            sharpe = clean_number(float(returns.mean()) / deviation * math.sqrt(365))
    end_balance = float(frame["balance"].iloc[-1])
    statistics = {
        "startingBudget": settings["capital"],
        "totalReturn": (end_balance / settings["capital"] - 1) * 100,
        "endBalance": end_balance,
        "totalNetPnl": float(frame["net_pnl"].sum()),
        "maxDrawdown": float(frame["drawdown"].min()),
        "maxDdPercent": float(frame["ddpercent"].min()),
        "totalTradeCount": len(engine.trades),
        "totalCommission": float(frame["commission"].sum()),
        "totalSlippage": float(frame["slippage"].sum()),
        "totalFunding": float(frame["funding"].sum()),
        "tradeNetPnl": sum(row["netPnl"] for row in ledger["trades"]),
        "endingUnrealizedPnl": ledger["endingUnrealized"],
        "endingPosition": ledger["endingPosition"],
        "totalDays": len(frame),
        "sharpeRatio": sharpe,
    }
    equity = [{
        "date": str(day),
        "openingBalance": settings["capital"] if index == 0 else clean_number(frame["balance"].iloc[index - 1]),
        "balance": clean_number(row["balance"]),
        "drawdown": clean_number(row["drawdown"]),
        "netPnl": clean_number(row["net_pnl"]),
        "funding": clean_number(row["funding"]),
        "commission": clean_number(row["commission"]),
        "slippage": clean_number(row["slippage"]),
    } for index, (day, row) in enumerate(frame.iterrows())]
    funding_events = engine.funding_events
    funding = {
        "enabled": settings["includeFunding"],
        "totalFee": sum(event["fee"] for event in funding_events),
        "eventCount": len(settings["fundingEvents"]),
        "chargedCount": len(funding_events),
        "events": funding_events,
    }
    unfilled_orders = engine.unfilled()
    unfilled_reasons = dict(Counter(row["reasonCode"] for row in unfilled_orders))
    execution_validation = engine.execution_validation(unfilled_orders)
    warnings = []
    if payload["templateId"] in CUSTOM_CLASSES:
        warnings.append("CoinScope 自定义策略：目标波动率仅缩放策略持仓单位，不代表账户权益风险预算；反向信号先平仓后在后续 K 线开仓。")
    if spec["class"] is TestStrategy:
        warnings.append("委托流程演示使用已收盘 K 线派生的测试 Tick 和模拟报价范围，不是真实 Tick 回测。")
    if spec["class"] is DualThrustStrategy:
        warnings.append("沿用官方日内规则：UTC 日切，14:55 UTC 后发出平仓委托。")
    warnings.append("撮合规则固定为下一根 K 线开盘窗口的 OHLC 成交：策略在已收盘 K 线产生委托，最早下一根 K 线成交；不模拟盘口深度、部分成交或盘中路径。")
    if settings["executionMode"] == "research":
        warnings.append(
            f"当前为无资金约束研究回放：起始预算 {settings['capital']:g} USDT 仅用于收益归一化，"
            f"{BUDGET_REFERENCE_USDT:g} USDT 仅为参考值，不校验保证金、现货购买力或成交量容量，不可用于资金可行性判断。")
    else:
        warnings.append(
            f"当前为资金规模可执行验证：起始本金 {settings['capital']:g} USDT，"
            f"杠杆 {settings['leverage']:g}，单根 K 线共享成交量参与率 "
            f"{settings['maxVolumeParticipationRate']:g}；资金不足拒绝，流动性不足顺延至下一可成交 K 线。")
    if settings["includeFunding"]:
        warnings.append("资金费按结算 K 线开盘价和结算前持仓扣收，正费率多头付费、负费率多头收取；每个事件只计一次。")
    if len(frame) < 2:
        warnings.append("回测不足两个交易日，夏普比率暂不计算。")
    if not ledger["trades"]:
        warnings.append("本次历史范围没有触发成交，可扩大范围或调整策略参数。")
    if frame["balance"].min() <= 0:
        warnings.append("回测权益出现非正值，夏普比率不适用；该模型没有保证金和强平检查。")
    reconciliation = {
        "startingEquity": settings["capital"],
        "endingEquity": ledger_end,
        "reportedEndBalance": reported_end,
        "reportedTotalNetPnl": statistics["totalNetPnl"],
        "realizedGrossPnl": ledger["realizedGross"],
        "tradeNetPnl": statistics["tradeNetPnl"],
        "fundingFee": ledger["fundingTotal"],
        "unrealizedPnl": ledger["endingUnrealized"],
        "endingPosition": ledger["endingPosition"],
        "identityError": settings["capital"] + statistics["tradeNetPnl"]
        + ledger["fundingTotal"] + ledger["endingUnrealized"] - ledger_end,
        "reportedMinusLedger": reported_end - ledger_end,
        "maxDailyError": max(daily_errors, default=0.0),
        "dailyPointsChecked": len(daily_errors),
        "balanced": True,
        "identity": "startingEquity + tradeNetPnl + fundingFee + unrealizedPnl = endingEquity",
    }
    return {
        "runId": str(uuid.uuid4()),
        "templateId": payload["templateId"],
        "strategyName": spec["name"],
        "strategyVersion": settings["strategyVersion"],
        "strategyCodeDigest": strategy_code_digest(spec["class"]),
        "strategyVersionWhitelist": list(STRATEGY_VERSIONS[payload["templateId"]]),
        "seed": settings["seed"],
        "inputDigest": digest,
        "requestDigest": _request_digest(payload, spec, bars, settings),
        "startingBudget": settings["capital"],
        "budgetReferenceUsdt": BUDGET_REFERENCE_USDT,
        "executionMode": settings["executionMode"],
        "executionValidation": execution_validation,
        "matchingRule": settings["matchingRule"],
        "contract": {
            "instId": payload["instId"],
            "marketType": "SWAP" if payload["instId"].endswith("-SWAP") else "SPOT",
            "ctVal": settings["size"],
            "ctType": "linear" if payload["instId"].endswith("-SWAP") else "spot",
            "settleCcy": "USDT",
            "size": settings["size"],
            "priceTick": settings["priceTick"],
            "tickSz": settings["priceTick"],
            "minSize": settings["minSize"],
            "minSz": settings["minSize"],
            "lotSize": settings["lotSize"],
            "lotSz": settings["lotSize"],
            "effectiveMinSize": float(engine.effective_minimum),
            "maxOrderSize": float(MAX_ORDER_SIZE),
        },
        "funding": funding,
        "unfilledOrders": unfilled_orders,
        "unfilledReasons": unfilled_reasons,
        "equityReconciliation": reconciliation,
        "engine": {**engine_info(), "strategyCodeDigest": strategy_code_digest(spec["class"])},
        "data": {
            "instId": payload["instId"],
            "bar": payload["bar"],
            "bars": len(bars),
            "warmupBars": count,
            "tradingBars": len(bars) - count,
            "start": bars[count].datetime.isoformat(),
            "end": bars[-1].datetime.isoformat(),
            "rangeStart": bars[0].datetime.isoformat(),
            "rangeEnd": bars[-1].datetime.isoformat(),
            "source": payload.get("dataSource", "provided"),
            "warnings": warnings,
        },
        "settings": settings,
        "statistics": statistics,
        "equity": equity,
        "trades": ledger["trades"],
        "logs": [str(entry).removeprefix("None\t")[:1200]
                 for entry in (engine.logs + [message for message in engine.messages
                                             if not message.startswith("回放进度")])[-40:]],
    }
