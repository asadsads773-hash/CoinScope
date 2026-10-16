"""Read-only candidate signals. Research never imports or invokes LiveRegistry."""
from datetime import datetime, timezone
import math

import numpy as np

from indicators import evaluate_indicators
from runner import InputError, INTERVALS
from instruments import valid_swap


SYMBOLS = {"BTC-USDT-SWAP", "ETH-USDT-SWAP"}
PAIR_WINDOW = 120


def numeric(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError("Invalid numeric input")
    if not math.isfinite(value):
        raise ValueError("Nonfinite input")
    return float(value)


def instant(value):
    if not isinstance(value, str):
        raise ValueError("Missing timestamp")
    result = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if result.tzinfo is None:
        raise ValueError("Timestamp requires timezone")
    return result.astimezone(timezone.utc)


def candidate(key, priority, name, signal, value, detail, ready=True, mode="live", inputs=None):
    result = {"id": key, "priority": priority, "name": name, "signal": signal,
              "value": value, "detail": detail, "dataReady": ready, "executionMode": mode}
    if inputs is not None:
        result["inputs"] = inputs
    return result


def side(value, threshold=0):
    return "long" if value > threshold else "short" if value < -threshold else "flat"


def unavailable_status(payload, key):
    checks = payload.get("dataChecks", [])
    return "unsupported" if isinstance(checks, list) and any(isinstance(check, dict)
        and check.get("key") == key and check.get("status") == "unsupported" for check in checks) else "unavailable"


def order_flow_signal(payload, now):
    unavailable = lambda detail: candidate("order-flow", "P2", "订单流研究", unavailable_status(payload, "orderFlow"), None,
                                            detail, False, "research")
    data = payload.get("orderFlow")
    try:
        coin = payload["instId"].split("-")[0]
        if not isinstance(data, dict) or data.get("instId") != payload["instId"] or data.get("source") != "OKX" \
                or data.get("marketType") != "CONTRACTS" or data.get("unit") != coin or data.get("period") != "5m":
            return unavailable("当前永续的五分钟主动成交数据尚未就绪。")
        end = instant(data.get("windowEnd"))
        if not -5 <= (now - end).total_seconds() <= 600:
            return unavailable("主动成交统计已过期，等待完整新窗口。")
        points = data.get("points")
        if not isinstance(points, list) or len(points) < 12:
            return unavailable("至少需要十二个连续五分钟成交桶。")
        rows = points[-12:]
        buy, sell, previous = 0.0, 0.0, None
        for row in rows:
            at = instant(row.get("timestamp"))
            b, s = numeric(row.get("buyVolume")), numeric(row.get("sellVolume"))
            if b < 0 or s < 0 or previous is not None and (at - previous).total_seconds() != 300:
                return unavailable("主动成交桶缺失或数值无效。")
            buy += b; sell += s; previous = at
        if (end - previous).total_seconds() != 300 or previous > now:
            return unavailable("主动成交窗口边界无效。")
        if buy + sell <= 0:
            return unavailable("窗口内没有可计算的主动成交量。")
        imbalance = (buy - sell) / (buy + sell)
        return candidate("order-flow", "P2", "订单流研究", side(imbalance, .1), imbalance,
                         "最近一小时主动买卖差额占比；超过 ±10% 给出方向候选，统计可能延迟，仅供研究。",
                         mode="research", inputs={"buyVolume": buy, "sellVolume": sell, "delta": buy - sell,
                             "buckets": 12, "unit": coin, "windowStart": rows[0]["timestamp"], "windowEnd": data["windowEnd"],
                             "executionReady": False})
    except (ValueError, TypeError, KeyError, OverflowError):
        return unavailable("主动成交数据不完整，暂不生成研究信号。")


def funding_signal(payload, now):
    unavailable = lambda detail: candidate("funding", "P2", "资金费率研究", unavailable_status(payload, "funding"), None,
                                            detail, False, "research")
    data = payload.get("funding")
    try:
        if not isinstance(data, dict) or data.get("instId") != payload["instId"] or data.get("stale") is not False:
            return unavailable("需要当前合约的新鲜费率，缓存费率不生成研究信号。")
        at, settlement, following = instant(data.get("datetime")), instant(data.get("fundingTime")), instant(data.get("nextFundingTime"))
        rate = numeric(data.get("fundingRate"))
        if abs(rate) > 1 or not -5 <= (now - at).total_seconds() <= 120 or following <= settlement:
            return unavailable("资金费率或结算时间无效。")
        interval = (following - settlement).total_seconds() / 3600
        signal = "short" if rate >= .0001 else "long" if rate <= -.0001 else "flat"
        return candidate("funding", "P2", "资金费率研究", signal, rate,
                         "绝对预估费率达到 0.01% 时观察反向拥挤候选；未构建现货对冲，不能当作资金费套利收益。",
                         mode="research", inputs={"fundingRate": rate, "intervalHours": interval,
                             "fundingTime": data["fundingTime"], "nextFundingTime": data["nextFundingTime"],
                             "paymentDirection": "long-pays-short" if rate > 0 else "short-pays-long" if rate < 0 else "none",
                             "executionReady": False})
    except (ValueError, TypeError, KeyError, OverflowError):
        return unavailable("资金费率缺少结算信息，暂不生成研究信号。")


def aligned_closes(rows):
    if not isinstance(rows, list) or len(rows) > 3000:
        raise ValueError("Invalid paired history")
    result, previous = {}, None
    for row in rows:
        if not isinstance(row, dict) or row.get("confirmed") is not True:
            raise ValueError("Only closed observations may enter pair fitting")
        at, close = instant(row.get("datetime")), numeric(row.get("close"))
        if close <= 0 or previous is not None and at <= previous:
            raise ValueError("Invalid history ordering")
        result[at] = close; previous = at
    return result


def statistical_arbitrage(payload):
    if payload.get("instId") not in SYMBOLS:
        return candidate("stat-arb", "P2", "BTC / ETH 统计套利研究", "unsupported", None,
                         "配对模型仅适用于 BTC / ETH，当前合约的 P0 / P1 信号仍独立计算。", False, "research")
    unavailable = lambda detail, inputs=None: candidate("stat-arb", "P2", "BTC / ETH 统计套利研究", "unavailable", None,
                                                          detail, False, "research", inputs)
    try:
        other = "ETH-USDT-SWAP" if payload["instId"] == "BTC-USDT-SWAP" else "BTC-USDT-SWAP"
        if payload.get("pairedInstId") != other:
            return unavailable("需要同平台 BTC / ETH 永续的同步已收盘数据。")
        selected, paired = aligned_closes(payload["candles"]), aligned_closes(payload.get("pairedCandles", []))
        times = sorted(selected.keys() & paired.keys())
        if len(times) < PAIR_WINDOW + 1 or times[-1] != max(selected) or times[-1] != max(paired):
            return unavailable("至少需要一百二十一个同步且覆盖最新收盘的 BTC / ETH 数据点。")
        times = times[-(PAIR_WINDOW + 1):]
        seconds = INTERVALS[payload["bar"]]
        if any((b - a).total_seconds() != seconds for a, b in zip(times, times[1:])):
            return unavailable("配对窗口不连续，暂不拟合价差。")
        y = np.log(np.asarray([selected[t] for t in times], dtype=float))
        x = np.log(np.asarray([paired[t] for t in times], dtype=float))
        # Fit ONLY the previous window. The current bar is the held-out residual.
        train_x, train_y = x[:-1], y[:-1]
        design = np.column_stack((np.ones(PAIR_WINDOW), train_x))
        if np.std(train_x) <= 1e-10 or np.std(train_y) <= 1e-10:
            return unavailable("配对价格变化不足，无法估计对冲系数。")
        alpha, beta = np.linalg.lstsq(design, train_y, rcond=None)[0]
        residuals = train_y - alpha - beta * train_x
        deviation = float(np.std(residuals, ddof=2))
        if deviation <= 1e-10:
            return unavailable("历史残差波动过小，无法稳定计算价差 Z-Score。")
        current = float(y[-1] - alpha - beta * x[-1])
        zscore = (current - float(np.mean(residuals))) / deviation
        correlation = float(np.corrcoef(np.diff(train_x), np.diff(train_y))[0, 1])
        lagged = residuals[:-1]
        ar_design = np.column_stack((np.ones(len(lagged)), lagged))
        phi = float(np.linalg.lstsq(ar_design, residuals[1:], rcond=None)[0][1])
        mean_reverting = 0 < phi < 1
        half_life = -math.log(2) / math.log(phi) if mean_reverting else None
        quality = beta > 0 and correlation >= .3 and mean_reverting and half_life <= PAIR_WINDOW
        values = [float(alpha), float(beta), current, zscore, correlation, phi]
        if not all(math.isfinite(v) for v in values):
            return unavailable("配对统计不稳定，暂不生成候选。")
        signal = "short" if quality and zscore >= 2 else "long" if quality and zscore <= -2 else "flat"
        detail = "历史窗口拟合对数价差，当前收盘作样本外 Z-Score；方向指所选合约，另一合约需反向对冲。"
        if not quality:
            detail += " 当前相关性或残差回归诊断未达到候选条件。"
        detail += " 尚未验证正式协整、双腿执行和交易成本，仅作研究。"
        return candidate("stat-arb", "P2", "BTC / ETH 统计套利研究", signal, zscore, detail,
                         mode="research", inputs={"pairedInstId": other, "trainingBars": PAIR_WINDOW,
                             "alpha": float(alpha), "hedgeRatio": float(beta), "returnCorrelation": correlation,
                             "residualAr1": phi, "halfLifeBars": half_life, "diagnosticPass": quality,
                             "cointegrationValidated": False, "executionReady": False,
                             "windowStart": times[0].isoformat(), "windowEnd": times[-1].isoformat()})
    except (ValueError, TypeError, KeyError, OverflowError, np.linalg.LinAlgError):
        return unavailable("配对历史不可用，暂不生成统计套利研究信号。")


def run_research(payload):
    if not isinstance(payload, dict) or not valid_swap(payload.get("instId")) or payload.get("bar") not in INTERVALS:
        raise InputError("研究需要有效的 OKX USDT 永续与 1m、15m、1H、4H 周期。")
    try:
        now = instant(payload["observedAt"])
        snapshot = evaluate_indicators(payload.get("candles"), payload["bar"])
    except (ValueError, TypeError, KeyError, OverflowError):
        raise InputError("研究需要连续、有效的已收盘行情。", 422) from None
    if not snapshot["ready"]:
        raise InputError("已收盘历史不足，暂不能计算策略研究指标。", 422)
    momentum, zscore = snapshot["momentum"], snapshot["zscore"]
    trend_signal = side(momentum) if momentum is not None else "unavailable"
    reversion_signal = "unavailable" if zscore is None else "short" if zscore >= 2 else "long" if zscore <= -2 else "flat"
    regime_name = {"TREND": "trend", "RANGE": "range", "UNKNOWN": "transition"}.get(snapshot["regime"], "unavailable")
    selected = "tsmom" if regime_name == "trend" else "zscore-reversion" if regime_name == "range" else None
    routed = trend_signal if selected == "tsmom" else reversion_signal if selected else "flat"
    supertrend = snapshot["supertrend"]
    squeeze = snapshot["squeeze"]
    release_signal = "unavailable" if squeeze["momentum"] is None else side(squeeze["momentum"]) if squeeze["release"] else "flat"
    signals = [
        candidate("adx-regime", "P0", "ADX 市场状态识别", routed, snapshot["adx"], "ADX 衡量趋势强度；≥25 采用动量，≤20 采用均值回归，中间区间保持原状态，初始状态未知时继续观察。"),
        candidate("tsmom", "P0", "TSMOM 时间序列动量", trend_signal, momentum, "二十根已收盘 K 线累计收益的方向；周期由所选 K 线决定。"),
        candidate("zscore-reversion", "P0", "Z-Score 均值回归", reversion_signal, zscore, "收盘价偏离二十根均值达到 ±2 标准差时给出反向入场候选；零标准差不计算信号。", zscore is not None),
        candidate("supertrend", "P1", "Supertrend", supertrend["direction"].lower() if supertrend["value"] is not None else "unavailable", supertrend["value"], "ATR 波动通道跟踪方向；候选使用默认十根 ATR 与三倍通道。", supertrend["value"] is not None),
        candidate("squeeze", "P1", "Squeeze 波动挤压", release_signal, squeeze["momentum"], "布林带收缩于肯特纳通道内后，释放时观察线性回归动量；仅提示本根释放。", squeeze["momentum"] is not None),
    ]
    # Squeeze's ATR default differs from the general research helper.
    squeeze_snapshot = evaluate_indicators(payload["candles"], payload["bar"], {"atr_window": 20})
    squeeze = squeeze_snapshot["squeeze"]
    signals[-1]["value"] = squeeze["momentum"]
    signals[-1]["signal"] = "unavailable" if squeeze["momentum"] is None else side(squeeze["momentum"]) if squeeze["release"] else "flat"
    signals[-1]["dataReady"] = squeeze["momentum"] is not None
    factor = min(1.0, max(0.0, snapshot["riskFactor"]))
    risk = {"annualizedVolatility": snapshot["annualizedVol"], "targetVolatility": .2,
            "positionFactor": factor, "maxPosition": 1, "mode": "relative-units",
            "detail": "基准策略单位 × 目标年化波动率 / 实际年化波动率，再按仓位上限裁剪；不是账户资金比例或交易所杠杆。"}
    data_checks = payload.get("dataChecks", [])
    if not isinstance(data_checks, list):
        raise InputError("研究数据检查格式无效。")
    return {"instId": payload["instId"], "bar": payload["bar"], "updatedAt": snapshot["timestamp"],
            "observedAt": now.isoformat(), "executionMode": "research", "defaults": True,
            "regime": {"state": regime_name, "adx": snapshot["adx"], "plusDi": snapshot.get("plusDi"),
                       "minusDi": snapshot.get("minusDi"), "selectedStrategy": selected},
            "signals": signals, "risk": risk,
            "research": [order_flow_signal(payload, now), funding_signal(payload, now), statistical_arbitrage(payload)],
            "dataChecks": data_checks}
