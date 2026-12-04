from datetime import date, datetime, time, timedelta, timezone
from decimal import Decimal, InvalidOperation
import math
import re
from zoneinfo import ZoneInfo

QUARTER_HOUR = 15 * 60 * 1000
FIVE_MINUTES = 5 * 60 * 1000
VXN_MAX_AGE = 5 * 24 * 60 * 60 * 1000
DAILY_BAR = 24 * 60 * 60 * 1000
NEW_YORK = ZoneInfo("America/New_York")
METRIC = "US_CORE_CPI_MOM"
MARKET_INDICES = {"QQQ-USDT-SWAP": "VXN", "SPY-USDT-SWAP": "VIX", "XAU-USDT-SWAP": "GVZ"}
OBSERVED_BARS = ("15m", "1H", "4H")
DEFAULT_MARKETS = ("BTC-USDT-SWAP", "ETH-USDT-SWAP", *MARKET_INDICES)


def supported_market(symbol):
    return (isinstance(symbol, str) and re.fullmatch(r"[A-Z0-9]{1,20}-USDT-SWAP", symbol) is not None
            and symbol.split("-", 1)[0] not in {"SOL", "XRP"})


def opening_reasons(calendar_active, volatility):
    reasons = ["CALENDAR"] if calendar_active else []
    if volatility.get("status") == "READY" and volatility.get("high"):
        reasons.append(volatility["source"])
    return reasons


def instant_ms(value):
    if not isinstance(value, str):
        raise ValueError("timestamp must be text")
    stamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if stamp.tzinfo is None:
        raise ValueError("timestamp must include timezone")
    return int(stamp.timestamp() * 1000)


def instant_text(value):
    return datetime.fromtimestamp(value / 1000, timezone.utc).isoformat()


def percent(value):
    if value is None or isinstance(value, bool):
        return None
    try:
        number = Decimal(str(value).strip().replace("％", "%").removesuffix("%"))
        return number if number.is_finite() and -100 <= number <= 100 else None
    except InvalidOperation:
        return None


def schedule_context(events, now):
    current = next((event for event in events if event["at"] - QUARTER_HOUR * 2 <= now < event["at"] + QUARTER_HOUR * 4), None)
    upcoming = next((event for event in events if event["at"] >= now), None)
    return current, upcoming


def cpi_event(events, published_ms):
    if published_ms is None:
        return None
    return next((event for event in events
                 if event["kind"] == "CPI" and abs(event["at"] - published_ms) <= QUARTER_HOUR * 4), None)


def is_us_core_cpi(payload):
    text = " ".join(str(payload.get(key, "")) for key in ("country", "name", "title", "content")).lower()
    country = str(payload.get("country", "")).strip().lower()
    us = country in {"us", "usa", "united states", "美国"} or "美国" in text or "u.s." in text
    return us and any(word in text for word in ("核心cpi", "核心 cpi", "核心消费者物价", "core cpi")) and any(
        word in text for word in ("月率", "环比", "m/m", "mom", "month-over-month"))


def initial_cpi(payload, published, received, schedule, consensus, extracted=None):
    if payload.get("locked") or not is_us_core_cpi(payload):
        return None
    if schedule is None or published is None or received < published - FIVE_MINUTES or received > published + QUARTER_HOUR:
        return {"status": "PENDING", "reason": "发布时间或对应排期待核实"}
    period = schedule.get("period")
    stated = re.search(r"\b(20\d{2}-\d{2})\b", str(payload.get("time_period", "")))
    month = re.search(r"(\d{1,2})月", str(payload.get("time_period", "")))
    if (stated and stated.group(1) != period) or (month and int(month.group(1)) != int(period[-2:])):
        return {"status": "PENDING", "reason": "消息与排期的统计月份不一致"}
    raw = payload.get("actual")
    actual = percent(raw)
    if raw is not None and "%" not in str(raw) and str(payload.get("unit", "")).strip() not in {"%", "％"}:
        actual = None
    if actual is None and extracted is not None:
        actual = percent(extracted)
    if actual is None:
        return {"status": "PENDING", "reason": "核心 CPI 月率的公布值待核实"}
    result = {"actualPct": float(actual), "period": period}
    if consensus is None or consensus["recordedMs"] >= published or consensus["period"] != period:
        return {**result, "status": "PENDING", "reason": "缺少公布前保存的同口径预期"}
    expected = percent(consensus.get("value"))
    if expected is None:
        return {**result, "status": "PENDING", "reason": "市场预期数值无效"}
    gap = actual - expected
    label = "INITIAL_BEARISH" if gap > 0 else "INITIAL_BULLISH" if gap < 0 else "NEUTRAL"
    reason = "核心 CPI 月率高于预期" if gap > 0 else "核心 CPI 月率低于预期" if gap < 0 else "核心 CPI 月率符合预期"
    return {**result, "status": label, "reason": reason, "expectedPct": float(expected),
            "surprisePoints": float(gap), "consensusRecordedAt": instant_text(consensus["recordedMs"])}


def reaction_window(published):
    start = (published + QUARTER_HOUR - 1) // QUARTER_HOUR * QUARTER_HOUR
    return start, start + QUARTER_HOUR


def confirm_direction(status, qqq_move, yield_move):
    if status not in {"INITIAL_BEARISH", "INITIAL_BULLISH"}:
        return {"status": "PENDING", "reason": "初判方向待确认"}
    if qqq_move is None or yield_move is None:
        return {"status": "PENDING", "reason": "等待完整 QQQ K 线及同期美国 2 年期收益率"}
    result = {"qqqReturnPct": qqq_move, "yieldChangeBp": yield_move}
    bearish = status == "INITIAL_BEARISH"
    if (bearish and qqq_move < 0 < yield_move) or (not bearish and yield_move < 0 < qqq_move):
        return {**result, "status": "CONFIRMED_BEARISH" if bearish else "CONFIRMED_BULLISH", "reason": "QQQ 和 2 年期收益率支持初判"}
    if qqq_move == 0 or yield_move == 0:
        return {**result, "status": "PENDING", "reason": "价格或收益率变化不足以区分方向"}
    return {**result, "status": "DIVERGENT", "reason": "QQQ 或 2 年期收益率与初判分歧"}


def vxn_available_at(session_date):
    following_day = date.fromisoformat(session_date) + timedelta(days=1)
    return int(datetime.combine(following_day, time(10), NEW_YORK).timestamp() * 1000)


def vxn_context(rows, as_of, max_age=VXN_MAX_AGE):
    """Each row has a session date, close, and the actual time it was received."""
    elapsed = [row for row in rows if row["availableMs"] <= as_of]
    if len(elapsed) < 21:
        return {"status": "PENDING"}
    latest = elapsed[-1]
    if as_of - latest.get("policyAvailableMs", latest["availableMs"]) > max_age:
        return {"status": "STALE", "date": latest["date"], "close": latest["close"]}
    threshold = sorted(row["close"] for row in elapsed[-21:-1])[15]
    return {"status": "READY", "date": latest["date"], "close": latest["close"],
            "threshold": threshold, "high": latest["close"] > threshold}


def realized_volatility_rows(raw, received):
    """Compute rolling daily volatility from seven consecutive completed returns."""
    closes = {}
    for row in raw:
        opened = int(row[0])
        close = float(row[4])
        if row[8] == "1" and opened % DAILY_BAR == 0 and opened + DAILY_BAR <= received and math.isfinite(close) and close > 0:
            closes[opened] = close
    for opened in sorted(closes):
        times = [opened - i * DAILY_BAR for i in range(7, -1, -1)]
        if not all(t in closes for t in times):
            continue
        returns = [math.log(closes[b] / closes[a]) for a, b in zip(times, times[1:])]
        yield opened + DAILY_BAR, {
            "date": datetime.fromtimestamp(opened / 1000, timezone.utc).date().isoformat(),
            "close": 100 * math.sqrt(sum(x * x for x in returns) / len(returns)),
        }
