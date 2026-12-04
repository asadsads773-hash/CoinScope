"""Read-only, fixed-parameter chronological checks. Never uses LiveRegistry.

Costs are applied to identical fills because these templates do not size from
account equity. Each segment starts flat and warms up only on preceding bars.
This is a diagnostic, not a parameter search or an independent OOS experiment.
"""
from collections import defaultdict
from datetime import datetime, timedelta, timezone
from decimal import Decimal, ROUND_DOWN, ROUND_HALF_UP
from functools import partial
import hashlib
import json
import math

from instruments import valid_swap
from runner import (DatasetEngine, InputError, INTERVALS, _run_validated,
                    engine_info, number, validate, warmup_count)
from strategies import VolatilityTargetStrategy
from vnpy.trader.constant import Direction, Offset


class ContractDatasetEngine(DatasetEngine):
    """Apply live contract-unit rules while retaining upstream historical matching."""
    def __init__(self, warmup, unit, lot, minimum):
        super().__init__(warmup)
        self.unit = Decimal(str(unit))
        self.lot = Decimal(str(lot))
        self.minimum = Decimal(str(minimum))
        self.contract_position = Decimal(0)
        self._accounted_trade_ids = set()
        self.input_error = None

    @staticmethod
    def _volume(value, minimum):
        if isinstance(value, bool) or not isinstance(value, (str, int, float, Decimal)):
            raise InputError("策略委托单位必须为有效数值。")
        try:
            result = Decimal(str(value))
            if not result.is_finite() or result < minimum or result > 1000000:
                raise ValueError()
            return result
        except (ValueError, ArithmeticError):
            raise InputError("策略委托单位超出有效范围。") from None

    def _filled_contract_position(self):
        # Upstream bars fill complete orders. Every accepted order is an exact
        # lot multiple, so nearest-lot reconstruction removes only float display
        # error from TradeData.volume (e.g. (1 / 3) * 3), never rounds an order up.
        for trade_id, trade in self.trades.items():
            if trade_id in self._accounted_trade_ids:
                continue
            quantity = (Decimal(str(trade.volume)) * self.unit / self.lot)
            quantity = quantity.to_integral_value(rounding=ROUND_HALF_UP) * self.lot
            self.contract_position += quantity if trade.direction == Direction.LONG else -quantity
            self._accounted_trade_ids.add(trade_id)
        return self.contract_position

    def round_strategy_volume(self, volume):
        quantity = self._volume(volume, Decimal(0)) * self.unit
        quantity = (quantity / self.lot).to_integral_value(rounding=ROUND_DOWN) * self.lot
        return float(quantity / self.unit) if quantity >= self.minimum else 0.0

    def send_order(self, strategy, direction, offset, price, volume, stop, lock, net):
        custom = isinstance(strategy, VolatilityTargetStrategy)
        try:
            quantity = self._volume(volume, Decimal(0) if custom else Decimal("0.00000001")) * self.unit
            position = self._filled_contract_position()
            if custom:
                if offset == Offset.CLOSE and math.isclose(float(volume), abs(strategy.pos), rel_tol=1e-12, abs_tol=1e-12):
                    quantity = abs(position)
                quantity = (quantity / self.lot).to_integral_value(rounding=ROUND_DOWN) * self.lot
                if quantity < self.minimum:
                    return []
            if quantity < self.minimum or quantity > 100 or quantity % self.lot:
                raise InputError("策略委托张数不符合合约最小数量/步长或超过 100 张单笔上限。", 422)
            if offset == Offset.CLOSE:
                if direction == Direction.SHORT and position <= 0 or direction == Direction.LONG and position >= 0:
                    return []
                quantity = min(quantity, abs(position))
                if quantity < self.minimum or quantity % self.lot:
                    raise InputError("剩余策略持仓不满足合约委托数量规则。", 422)
            return super().send_order(strategy, direction, offset, price,
                                      float(quantity / self.unit), stop, lock, net)
        except InputError as exception:
            self.input_error = InputError(str(exception), 422)
            raise


def _drawdown(balances, capital):
    peak, maximum = capital, 0.0
    for balance in balances:
        peak = max(peak, balance)
        maximum = max(maximum, (peak - balance) / peak * 100)
    return maximum


def summarize(result, capital, size, rate, slippage_bps, last_price, interval_seconds, funding_by_day=None):
    """Mark to market and reserve an explicit terminal exit cost, without a fake fill."""
    costs = defaultdict(float)
    position, completed, traded_notional = 0.0, 0, 0.0
    for trade in result["trades"]:
        day = datetime.fromisoformat(trade["datetime"]).astimezone(timezone.utc).date().isoformat()
        turnover = abs(trade["volume"]) * size * trade["price"]
        traded_notional += turnover
        costs[day] += turnover * (rate + slippage_bps / 10000)
        change = trade["volume"] * (1 if trade["direction"] == "LONG" else -1)
        updated = position + change
        if abs(updated) < 1e-10:
            updated = 0.0
        if position and (updated == 0 or position * updated < 0):
            completed += 1
        position = updated
    exit_notional = abs(position) * size * last_price
    exit_cost = exit_notional * (rate + slippage_bps / 10000)
    costs[result["equity"][-1]["date"]] += exit_cost
    cumulative = carry = 0.0
    funding_by_day = funding_by_day or {}
    base_balances, stress_balances = [], []
    for row in result["equity"]:
        cumulative += costs[row["date"]]
        carry += funding_by_day.get(row["date"], 0.0)
        base_balances.append(row["balance"] - cumulative + carry)
        stress_balances.append(row["balance"] - 2 * cumulative + carry)
    start = datetime.fromisoformat(result["data"]["start"])
    end = datetime.fromisoformat(result["data"]["end"]) + timedelta(seconds=interval_seconds)
    gross_pnl = result["equity"][-1]["balance"] - capital
    evaluated_notional = traded_notional + exit_notional
    # A signed, same-fills threshold, not an estimate of actual execution costs.
    # A losing gross path has a negative threshold; no exposure has no threshold.
    break_even_bps = (gross_pnl + carry) / evaluated_notional * 10000 if evaluated_notional else None
    return {"start": start.isoformat(), "end": end.isoformat(),
            "tradingDays": (end - start).total_seconds() / 86400,
            "fillCount": len(result["trades"]), "closedTradeCount": completed,
            "netReturnPercent": (base_balances[-1] / capital - 1) * 100,
            "stressReturnPercent": (stress_balances[-1] / capital - 1) * 100,
            "netPnl": base_balances[-1] - capital, "stressNetPnl": stress_balances[-1] - capital,
            "fundingPnl": carry,
            "maxDrawdownPercent": _drawdown(base_balances, capital),
            "stressMaxDrawdownPercent": _drawdown(stress_balances, capital),
            "minimumBalance": min([capital] + stress_balances),
            "totalCost": cumulative, "stressTotalCost": 2 * cumulative,
            "terminalPositionUnits": position, "terminalExitCost": exit_cost,
            "costDiagnostics": {"grossPnl": gross_pnl,
                                "grossReturnPercent": gross_pnl / capital * 100,
                                "tradedNotional": traded_notional,
                                "terminalExitNotional": exit_notional,
                                "evaluatedNotional": evaluated_notional,
                                "assumedCostBps": rate * 10000 + slippage_bps,
                                "breakEvenCostBps": break_even_bps}}


def assess(segments, baseline=None):
    reasons = []
    if any(row["tradingDays"] < 30 for row in segments):
        reasons.append("至少一段交易范围不足 30 天，时间覆盖不足。")
    if any(row["closedTradeCount"] < 10 for row in segments):
        reasons.append("至少一段完整平仓次数不足 10 次，成交证据不足。")
    insufficient = bool(reasons)
    fragile = any(row["netReturnPercent"] <= 0 or row["stressReturnPercent"] <= 0 for row in segments)
    if fragile:
        reasons.append("存在净收益或双倍成本收益不为正的时间段，表现依赖历史区间或成本假设。")
    if baseline and (baseline["netReturnPercent"] <= 0 or baseline["stressReturnPercent"] <= 0):
        fragile = True
        reasons.append("全区间净收益或双倍成本收益不为正，不能仅依据分段结果判断。")
    if any(row["minimumBalance"] <= 0 for row in segments) or (baseline and baseline["minimumBalance"] <= 0):
        fragile = True
        reasons.append("全区间或分段的压力情景曾出现非正权益；模型未模拟保证金和强平，期末恢复盈利不能消除该风险。")
    status = "INSUFFICIENT_EVIDENCE" if insufficient else "FRAGILE" if fragile else "NO_FAILURE_DETECTED"
    if not reasons:
        reasons.append("当前分段和成本检查未发现上述问题；仍需更长历史、独立留出期和模拟盘验证。")
    return {"status": status, "reasons": reasons}


def funding_cashflows(trades, bars, size, interval_seconds, funding):
    changes = defaultdict(float)
    for trade in trades:
        stamp = int(datetime.fromisoformat(trade["datetime"]).timestamp())
        changes[stamp] += trade["volume"] * (1 if trade["direction"] == "LONG" else -1)
    rates = defaultdict(list)
    for stamp, rate in funding:
        rates[stamp // interval_seconds * interval_seconds].append(rate)
    position = 0.0
    daily = defaultdict(float)
    for bar in bars:
        stamp = int(bar.datetime.timestamp())
        if stamp in rates:
            daily[bar.datetime.date().isoformat()] -= position * size * bar.open_price * sum(rates[stamp])
        position += changes[stamp]
    return daily


def run_robustness(payload, *, engine_type=ContractDatasetEngine, shared_warmup=None, strategy_class=None, funding=()):
    if not isinstance(payload, dict):
        raise InputError("稳健性验证请求必须为 JSON 对象。")
    unit = number(payload.get("unitVolume", 1), "每策略单位张数", .00000001, 100)
    if Decimal(str(unit)).normalize().as_tuple().exponent < -8:
        raise InputError("每策略单位张数最多支持 8 位小数。")
    rate = number(payload.get("rate", .0005), "手续费率", .000001, .01)
    slippage = number(payload.get("slippageBps", 2), "滑点基点", .01, 100)
    instrument = payload.get("instrument")
    if not isinstance(instrument, dict) or instrument.get("instId") != payload.get("instId"):
        raise InputError("合约规格与所选品种不一致。")
    if (instrument.get("ctType") != "linear" or instrument.get("settleCcy") != "USDT"
            or instrument.get("state") != "live"
            or instrument.get("ctValCcy") != str(payload.get("instId", "")).removesuffix("-USDT-SWAP")):
        raise InputError("需要有效的 USDT 线性永续合约规格。")
    meta = {key: number(instrument.get(key), key, .00000001, 1e12)
            for key in ("ctVal", "lotSz", "minSz", "tickSz")}
    unit_decimal, lot = Decimal(str(unit)), Decimal(str(meta["lotSz"]))
    if unit < meta["minSz"] or unit_decimal % lot:
        raise InputError("每策略单位张数需满足合约最小委托量和数量步长。")
    # Validate the full input once using existing strategy/candle rules. Contract
    # value is applied only after validation; it is not the old spot 'size'.
    prepared = dict(payload, rate=0, slippage=0, size=1, priceTick=meta["tickSz"])
    spec, bars, settings = validate(prepared, valid_swap)
    if payload["templateId"] == "test-strategy":
        raise InputError("委托测试模板用于流程演示，不参与收益稳健性验证。")
    warmup = max(warmup_count(spec, payload["bar"]), shared_warmup or 0)
    if strategy_class is not None:
        spec = {**spec, "class": strategy_class}
    if len(bars) - warmup < 300:
        raise InputError("分成三段后每段至少需要 100 根交易 K 线，请增加数据量或更换周期。", 422)
    now = datetime.now(timezone.utc)
    if bars[-1].datetime + timedelta(seconds=INTERVALS[payload["bar"]]) > now:
        raise InputError("稳健性验证只接受已经结束的时间桶。", 422)
    settings["size"] = meta["ctVal"] * unit
    factory = partial(engine_type, unit=unit, lot=meta["lotSz"], minimum=meta["minSz"])

    def evaluate(first, last):
        selected = bars[first - warmup:last]
        result = _run_validated(prepared, spec, selected, settings, warmup, factory)
        interval = INTERVALS[payload["bar"]]
        carry = funding_cashflows(result["trades"], bars[first:last], settings["size"], interval, funding) if funding else None
        return summarize(result, settings["capital"], settings["size"], rate, slippage,
                         selected[-1].close_price, interval, carry)

    baseline = evaluate(warmup, len(bars))
    segments = []
    count = len(bars) - warmup
    for index in range(3):
        first = warmup + count * index // 3
        last = warmup + count * (index + 1) // 3
        segments.append(dict(evaluate(first, last), number=index + 1))
    assumptions = {"capital": settings["capital"], "rate": rate, "slippageBps": slippage,
                   "unitVolume": unit, "contractSize": meta["ctVal"], "parameters": settings["parameters"]}
    digest = hashlib.sha256(json.dumps({"templateId": payload["templateId"], "bar": payload["bar"],
                                      "candles": payload["candles"], "settings": assumptions,
                                      "instrument": instrument, **({"funding": funding} if funding else {})}, sort_keys=True,
                                     separators=(",", ":"), allow_nan=False).encode()).hexdigest()
    return {"method": "fixed-parameter-chronological", "methodVersion": 2, "inputDigest": digest, "engine": engine_info(),
            "templateId": payload["templateId"], "instId": payload["instId"], "bar": payload["bar"],
            "bars": len(bars), "warmupBars": warmup,
            "settings": assumptions,
            "instrument": instrument, "baseline": baseline, "segments": segments,
            "assessment": assess(segments, baseline), "warnings": [
                "按相同参数将交易范围顺序分为三段；每段从零仓位开始，仅用该段之前的 K 线预热。没有自动寻优，也不构成独立样本外验证。",
                "手续费率和按成交额计的滑点基点由用户假设；压力情景将两项成本同时翻倍，撮合与信号保持相同。",
                "每段末尾按收盘价计未实现盈亏，并额外预留一次平仓手续费与滑点；该估计不生成虚构成交。",
                "只使用收盘 OHLC 撮合；数量按合约步长向下取整，不模拟盘口深度、延迟、部分成交和资金容量。",
                ("资金费按历史结算费率、结算所在 K 线开盘价和该根之前持仓估算。未模拟保证金和强平。"
                 if funding else "未包含历史资金费率、保证金、强平和账户组合风险，不能据此判断稳定盈利。"),
                "最大回撤按日末权益计算，包含初始本金；盘中回撤可能更大。",
                "30 天及 10 次完整平仓仅为诊断提示阈值，并非统计显著性或盈利认证。",
                *(["常规撮合允许触价成交、开盘价格改善及停止单直接成交；实盘使用 Maker 挂单，实际可能错过入场或延迟平仓。"]
                  if engine_type is ContractDatasetEngine else [])]}
