"""V12 Q47-Q58 deterministic policy model. Offline only."""
from __future__ import annotations

import datetime as dt
from dataclasses import dataclass, fields, is_dataclass
from enum import Enum
import hashlib
import json
import math
import re
from typing import Any, Mapping, Sequence


ROUND5_VERSION = "V12.5"
SCHEMA_VERSION = "V12.5-round5-1"
PERMISSIONS = {
    "live": False,
    "orders": False,
    "aiOverride": False,
    "network": False,
    "database": False,
    "server": False,
    "externalNotifications": False,
    "riskExecution": False,
}
ASSETS = ("BTC", "XAU", "QQQ", "SPY")
BEIJING_OFFSET = dt.timedelta(hours=8)
BEIJING_TZ = dt.timezone(BEIJING_OFFSET, "Asia/Shanghai")
REPORT_DAILY_HOUR = 8
REPORT_WEEKLY_WEEKDAY = 0
REPORT_TIMEZONE = "Asia/Shanghai"
EPOCH = dt.datetime(1970, 1, 1, tzinfo=dt.timezone.utc)
MAX_SINGLE_RISK_USDT = 1.0
TOTAL_RISK_BUDGET_USDT = 4.0
OOS_MAX_CAPITAL_USDT = 1_000_000.0
OOS_MAX_ELAPSED_DAYS = 3650.0
OOS_MAX_ANNUALIZED_RETURN = 10.0


def canonical_value(value: Any) -> Any:
    if is_dataclass(value) and not isinstance(value, type):
        return {
            _camel(field.name): canonical_value(getattr(value, field.name))
            for field in fields(value)
        }
    if isinstance(value, Enum):
        return value.value
    if isinstance(value, Mapping):
        result = {}
        for key, item in value.items():
            if not isinstance(key, str):
                raise ValueError("canonical mappings require string keys")
            result[key] = canonical_value(item)
        return result
    if isinstance(value, (list, tuple)):
        return [canonical_value(item) for item in value]
    if isinstance(value, float):
        if not math.isfinite(value):
            raise ValueError("canonical values must be finite")
        return 0.0 if value == 0.0 else value
    return value


def canonical_json(value: Any) -> str:
    return json.dumps(
        canonical_value(value),
        sort_keys=True,
        ensure_ascii=False,
        allow_nan=False,
        separators=(",", ":"),
    )


def digest_value(value: Any) -> str:
    return hashlib.sha256(canonical_json(value).encode("utf-8")).hexdigest()


def _camel(name: str) -> str:
    head, *tail = name.split("_")
    return head + "".join(part[:1].upper() + part[1:] for part in tail)


def _is_number(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool)


def _number(value: Any, name: str, *, positive: bool = False, nonnegative: bool = False) -> float:
    if not _is_number(value) or not math.isfinite(value):
        raise ValueError(f"{name} must be finite")
    result = float(value)
    if positive and result <= 0:
        raise ValueError(f"{name} must be positive")
    if nonnegative and result < 0:
        raise ValueError(f"{name} must be non-negative")
    return result


def _integer(value: Any, name: str, *, minimum: int = 0) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
        raise ValueError(f"{name} must be an integer >= {minimum}")
    return value


def _text(value: Any, name: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"{name} must be non-empty text")
    return value.strip()


def _sequence(value: Any, name: str) -> tuple[Any, ...]:
    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        raise ValueError(f"{name} must be a sequence")
    return tuple(value)


def _text_sequence(value: Any, name: str) -> tuple[str, ...]:
    items = _sequence(value, name)
    result = tuple(_text(item, f"{name} item") for item in items)
    if len(set(result)) != len(result):
        raise ValueError(f"{name} must not contain duplicates")
    return result


def parse_instant(value: Any) -> dt.datetime:
    if isinstance(value, dt.datetime):
        if value.tzinfo is None or value.utcoffset() is None:
            raise ValueError("datetime values must include a timezone")
        return value.astimezone(dt.timezone.utc)
    if _is_number(value):
        numeric = float(value)
        if not math.isfinite(numeric):
            raise ValueError("timestamp must be finite")
        divisor = 1000.0 if abs(numeric) >= 100_000_000_000 else 1.0
        return dt.datetime.fromtimestamp(numeric / divisor, tz=dt.timezone.utc)
    if isinstance(value, str) and value.strip():
        text = value.strip()
        if text.endswith("Z"):
            text = text[:-1] + "+00:00"
        try:
            parsed = dt.datetime.fromisoformat(text)
        except ValueError as error:
            raise ValueError(f"invalid timestamp: {value}") from error
        if parsed.tzinfo is None or parsed.utcoffset() is None:
            raise ValueError("timestamp text must include a timezone")
        return parsed.astimezone(dt.timezone.utc)
    raise ValueError("timestamp must be ISO text, datetime, or epoch number")


def to_utc(value: Any) -> dt.datetime:
    return parse_instant(value).astimezone(dt.timezone.utc)


def to_beijing(value: Any) -> dt.datetime:
    return to_utc(value).astimezone(BEIJING_TZ)


def iso_utc(value: Any) -> str:
    return to_utc(value).isoformat(timespec="seconds").replace("+00:00", "Z")


def iso_beijing(value: Any) -> str:
    return to_beijing(value).isoformat(timespec="seconds")


def instant_view(value: Any) -> dict[str, Any]:
    moment = to_utc(value)
    local = moment.astimezone(BEIJING_TZ)
    return {
        "utc": moment.isoformat(timespec="seconds").replace("+00:00", "Z"),
        "beijing": local.isoformat(timespec="seconds"),
        "beijingDate": local.date().isoformat(),
        "epochSeconds": moment.timestamp(),
        "epochMilliseconds": int(round(moment.timestamp() * 1000)),
    }


def _beijing_midnight(day: dt.date) -> dt.datetime:
    return dt.datetime(day.year, day.month, day.day, tzinfo=BEIJING_TZ)


@dataclass(frozen=True)
class TimeWindow:
    kind: str
    label: str
    start_utc: str
    end_utc: str
    start_beijing: str
    end_beijing: str
    complete: bool
    start_millis: int
    end_millis: int
    scheduled_run_beijing: str | None = None
    on_schedule: bool | None = None
    timezone: str = REPORT_TIMEZONE


class ReportKind(str, Enum):
    DAILY = "daily"
    WEEKLY = "weekly"


def _report_kind(value: str | ReportKind) -> ReportKind:
    if isinstance(value, ReportKind):
        return value
    try:
        return ReportKind(value)
    except (TypeError, ValueError) as error:
        raise ValueError("report kind must be daily or weekly") from error


def _window_from_bounds(
    kind: str,
    label: str,
    start: dt.datetime,
    end: dt.datetime,
    *,
    complete: bool,
    scheduled: dt.datetime | None = None,
    on_schedule: bool | None = None,
) -> TimeWindow:
    start_utc_value = start.astimezone(dt.timezone.utc)
    end_utc_value = end.astimezone(dt.timezone.utc)
    if end_utc_value <= start_utc_value:
        raise ValueError("time window end must be after start")
    return TimeWindow(
        kind=kind,
        label=label,
        start_utc=start_utc_value.isoformat(timespec="seconds").replace("+00:00", "Z"),
        end_utc=end_utc_value.isoformat(timespec="seconds").replace("+00:00", "Z"),
        start_beijing=start.astimezone(BEIJING_TZ).isoformat(timespec="seconds"),
        end_beijing=end.astimezone(BEIJING_TZ).isoformat(timespec="seconds"),
        complete=complete,
        start_millis=int(round(start_utc_value.timestamp() * 1000)),
        end_millis=int(round(end_utc_value.timestamp() * 1000)),
        scheduled_run_beijing=(
            scheduled.astimezone(BEIJING_TZ).isoformat(timespec="seconds")
            if scheduled is not None
            else None
        ),
        on_schedule=on_schedule,
    )


def report_window(run_at: Any, kind: str | ReportKind) -> TimeWindow:
    selected_kind = _report_kind(kind)
    run_utc = to_utc(run_at)
    local = run_utc.astimezone(BEIJING_TZ)
    midnight = _beijing_midnight(local.date())
    if selected_kind is ReportKind.DAILY:
        target_start = midnight - dt.timedelta(days=1)
        target_end = midnight
        scheduled = midnight + dt.timedelta(hours=REPORT_DAILY_HOUR)
        label = f"{target_start.date().isoformat()} 北京自然日"
        return _window_from_bounds(
            "daily",
            label,
            target_start,
            target_end,
            complete=True,
            scheduled=scheduled,
            on_schedule=run_utc == scheduled.astimezone(dt.timezone.utc),
        )
    monday = midnight - dt.timedelta(days=local.weekday())
    target_start = monday - dt.timedelta(days=7)
    target_end = monday
    scheduled = monday + dt.timedelta(hours=REPORT_DAILY_HOUR)
    label = f"{target_start.date().isoformat()} 至 {(target_end.date() - dt.timedelta(days=1)).isoformat()}"
    return _window_from_bounds(
        "weekly",
        label,
        target_start,
        target_end,
        complete=True,
        scheduled=scheduled,
        on_schedule=run_utc == scheduled.astimezone(dt.timezone.utc),
    )


def next_report_run(after: Any, kind: str | ReportKind, *, inclusive: bool = False) -> dict[str, Any]:
    selected_kind = _report_kind(kind)
    after_utc = to_utc(after)
    local = after_utc.astimezone(BEIJING_TZ)
    midnight = _beijing_midnight(local.date())
    if selected_kind is ReportKind.DAILY:
        candidate = midnight + dt.timedelta(hours=REPORT_DAILY_HOUR)
        while candidate.astimezone(dt.timezone.utc) < after_utc or (
            not inclusive and candidate.astimezone(dt.timezone.utc) == after_utc
        ):
            candidate += dt.timedelta(days=1)
    else:
        monday = midnight - dt.timedelta(days=local.weekday())
        candidate = monday + dt.timedelta(hours=REPORT_DAILY_HOUR)
        while candidate.astimezone(dt.timezone.utc) < after_utc or (
            not inclusive and candidate.astimezone(dt.timezone.utc) == after_utc
        ):
            candidate += dt.timedelta(days=7)
    view = instant_view(candidate)
    return {
        "kind": selected_kind.value,
        "runAtUtc": view["utc"],
        "runAtBeijing": view["beijing"],
        "timezone": REPORT_TIMEZONE,
    }


INCOME_PERIODS = ("today", "yesterday", "week", "month", "cumulative")
INCOME_ENVIRONMENTS = ("backtest", "shadow", "demo", "live")
INCOME_ENVIRONMENT_ALIASES = {
    "backtest": "backtest",
    "shadow": "shadow",
    "demo": "demo",
    "live": "live",
    "real": "live",
}


def _income_environment(value: Any) -> str:
    raw = _text(value, "environment").lower()
    normalized = INCOME_ENVIRONMENT_ALIASES.get(raw)
    if normalized is None:
        raise ValueError("income trade environment must be backtest, shadow, demo, or live")
    return normalized


def validate_income_trade_cohort(
    trades: Sequence[Mapping[str, Any]],
    *,
    account_id: str | None = None,
    environment: str | None = None,
) -> dict[str, Any]:
    if isinstance(trades, (str, bytes)) or not isinstance(trades, Sequence):
        raise ValueError("income trades must be a sequence")
    expected_account = (
        _text(account_id, "account_id") if account_id is not None else None
    )
    expected_environment = (
        _income_environment(environment) if environment is not None else None
    )
    if not trades:
        empty_blockers = []
        if expected_account is None:
            empty_blockers.append("missing_account_id")
        if expected_environment is None:
            empty_blockers.append("missing_or_invalid_environment")
        return {
            "ok": not empty_blockers,
            "accountId": expected_account,
            "environment": expected_environment,
            "accounts": [] if expected_account is None else [expected_account],
            "environments": [] if expected_environment is None else [expected_environment],
            "blockers": empty_blockers,
        }
    accounts = set()
    environments = set()
    blockers = []
    for index, trade in enumerate(trades):
        if not isinstance(trade, Mapping):
            blockers.append(f"trade_invalid:{index}")
            continue
        account = trade.get("accountId")
        if isinstance(account, str) and account.strip():
            accounts.add(account.strip())
        else:
            blockers.append(f"missing_account_id:{index}")
        try:
            environment = _income_environment(trade.get("environment"))
        except ValueError:
            blockers.append(f"missing_or_invalid_environment:{index}")
        else:
            environments.add(environment)
    if len(accounts) > 1:
        blockers.append("mixed_accounts")
    if len(environments) > 1:
        blockers.append("mixed_environments")
    single_account = next(iter(accounts)) if len(accounts) == 1 else None
    single_environment = next(iter(environments)) if len(environments) == 1 else None
    if (
        expected_account is not None
        and single_account is not None
        and single_account != expected_account
    ):
        blockers.append("account_mismatch")
    if (
        expected_environment is not None
        and single_environment is not None
        and single_environment != expected_environment
    ):
        blockers.append("environment_mismatch")
    if not accounts and not any(
        item.startswith("missing_account_id:") for item in blockers
    ):
        blockers.append("missing_account_id")
    if not environments and not any(
        item.startswith("missing_or_invalid_environment:") for item in blockers
    ):
        blockers.append("missing_or_invalid_environment")
    return {
        "ok": not blockers,
        "accountId": single_account,
        "environment": single_environment,
        "accounts": sorted(accounts),
        "environments": sorted(environments),
        "blockers": list(dict.fromkeys(blockers)),
    }


def period_bounds(
    as_of: Any,
    period: str,
    *,
    inception: Any | None = None,
) -> TimeWindow:
    if period not in INCOME_PERIODS:
        raise ValueError(f"unknown period: {period}")
    as_of_utc = to_utc(as_of)
    local = as_of_utc.astimezone(BEIJING_TZ)
    midnight = _beijing_midnight(local.date())
    complete = False
    if period == "today":
        start = midnight
        end = as_of_utc
        label = f"{local.date().isoformat()} 今日至今"
    elif period == "yesterday":
        start = midnight - dt.timedelta(days=1)
        end = midnight
        label = f"{(local.date() - dt.timedelta(days=1)).isoformat()} 昨日"
        complete = True
    elif period == "week":
        start = midnight - dt.timedelta(days=local.weekday())
        end = as_of_utc
        label = f"{start.date().isoformat()} 本周至今"
    elif period == "month":
        start = dt.datetime(local.year, local.month, 1, tzinfo=BEIJING_TZ)
        end = as_of_utc
        label = f"{local.year:04d}-{local.month:02d} 本月至今"
    else:
        if inception is None:
            raise ValueError("inception is required for cumulative period")
        start = to_utc(inception)
        end = as_of_utc
        label = "累计"
        complete = True
    return _window_from_bounds(period, label, start, end, complete=complete)


def settlement_cycle(value: Any, *, cycle_hours: int = 8) -> dict[str, Any]:
    if isinstance(cycle_hours, bool) or not isinstance(cycle_hours, int) or cycle_hours <= 0 or 24 % cycle_hours:
        raise ValueError("cycle_hours must divide 24")
    moment = to_utc(value)
    step_seconds = cycle_hours * 3600
    epoch_seconds = int(math.floor(moment.timestamp()))
    start_seconds = math.floor(epoch_seconds / step_seconds) * step_seconds
    start = dt.datetime.fromtimestamp(start_seconds, tz=dt.timezone.utc)
    end = start + dt.timedelta(hours=cycle_hours)
    return {
        "kind": f"utc_{cycle_hours}h_funding_cycle",
        "cycleHours": cycle_hours,
        "startUtc": start.isoformat(timespec="seconds").replace("+00:00", "Z"),
        "endUtc": end.isoformat(timespec="seconds").replace("+00:00", "Z"),
        "startBeijing": start.astimezone(BEIJING_TZ).isoformat(timespec="seconds"),
        "endBeijing": end.astimezone(BEIJING_TZ).isoformat(timespec="seconds"),
    }


class TradingEnvironment(str, Enum):
    SHADOW = "shadow"
    DEMO = "demo"
    REAL = "real"


DEFAULT_ENVIRONMENT = TradingEnvironment.DEMO


@dataclass(frozen=True)
class EnvironmentPolicy:
    environment: TradingEnvironment
    label: str
    shadow_orders: bool
    demo_orders: bool
    real_orders: bool
    requires_independent_authorization: bool
    ledger_namespace: str
    account_namespace: str
    risk_namespace: str


ENVIRONMENT_POLICIES = {
    TradingEnvironment.SHADOW: EnvironmentPolicy(
        TradingEnvironment.SHADOW,
        "影子观察",
        False,
        False,
        False,
        False,
        "shadow.ledger",
        "shadow.account",
        "shadow.risk",
    ),
    TradingEnvironment.DEMO: EnvironmentPolicy(
        TradingEnvironment.DEMO,
        "OKX 模拟盘",
        False,
        True,
        False,
        False,
        "demo.ledger",
        "demo.account",
        "demo.risk",
    ),
    TradingEnvironment.REAL: EnvironmentPolicy(
        TradingEnvironment.REAL,
        "OKX 实盘",
        False,
        False,
        True,
        True,
        "real.ledger",
        "real.account",
        "real.risk",
    ),
}


def _environment(value: str | TradingEnvironment) -> TradingEnvironment:
    if isinstance(value, TradingEnvironment):
        return value
    try:
        return TradingEnvironment(value)
    except (TypeError, ValueError) as error:
        raise ValueError("environment must be shadow, demo, or real") from error


def environment_policy(environment: str | TradingEnvironment) -> EnvironmentPolicy:
    return ENVIRONMENT_POLICIES[_environment(environment)]


@dataclass(frozen=True)
class EnvironmentSwitchDecision:
    current_environment: TradingEnvironment
    requested_environment: TradingEnvironment
    active_environment: TradingEnvironment
    switched: bool
    allowed: bool
    auto_started: bool
    auto_stopped: bool
    started_strategy_ids: tuple[str, ...]
    stopped_strategy_ids: tuple[str, ...]
    session_ids_before: tuple[str, ...]
    session_ids_after: tuple[str, ...]
    reasons: tuple[str, ...]
    policy: EnvironmentPolicy


def switch_environment(
    current: str | TradingEnvironment,
    target: str | TradingEnvironment,
    *,
    running_sessions: Sequence[Mapping[str, Any]] = (),
    real_authorization: bool = False,
    actor_can_trade: bool = True,
) -> EnvironmentSwitchDecision:
    current_env = _environment(current)
    target_env = _environment(target)
    session_ids = tuple(
        sorted(_text(session.get("sessionId"), "sessionId") for session in running_sessions)
    )
    reasons = []
    if len(set(session_ids)) != len(session_ids):
        raise ValueError("running_sessions contains duplicate sessionId values")
    if target_env is TradingEnvironment.REAL:
        if not actor_can_trade:
            reasons.append("trade_permission_required")
        if not real_authorization:
            reasons.append("real_independent_authorization_required")
    allowed = not reasons
    active = target_env if allowed else current_env
    switched = bool(allowed and target_env is not current_env)
    return EnvironmentSwitchDecision(
        current_environment=current_env,
        requested_environment=target_env,
        active_environment=active,
        switched=switched,
        allowed=allowed,
        auto_started=False,
        auto_stopped=False,
        started_strategy_ids=(),
        stopped_strategy_ids=(),
        session_ids_before=session_ids,
        session_ids_after=session_ids,
        reasons=tuple(reasons),
        policy=environment_policy(active),
    )


class DecisionAction(str, Enum):
    TRADE = "trade"
    WAIT = "wait"
    REJECT = "reject"


@dataclass(frozen=True)
class DecisionCheck:
    key: str
    passed: bool
    observed: Any
    required: Any
    reason: str | None


@dataclass(frozen=True)
class DecisionTrace:
    decision_id: str
    symbol: str
    side: int
    signal_at_utc: str
    action: DecisionAction
    checks: tuple[DecisionCheck, ...]
    failed_checks: tuple[str, ...]
    pending_conditions: tuple[str, ...]
    cost_coverage_usdt: float
    minimum_cost_coverage_usdt: float
    required_risk_usdt: float
    available_risk_usdt: float
    trade_plan: Mapping[str, Any] | None
    execution_allowed: bool
    summary: str
    input: Mapping[str, Any]
    input_digest: str
    trace_digest: str


def _valid_trade_plan(plan: Any, side: int) -> bool:
    if not isinstance(plan, Mapping):
        return False
    trigger = plan.get("trigger")
    stop = plan.get("stop")
    targets = plan.get("targets")
    exit_rules = plan.get("exitRules")
    quantity = plan.get("quantity")
    if not (_is_number(trigger) and math.isfinite(trigger) and trigger > 0):
        return False
    if not (_is_number(stop) and math.isfinite(stop) and stop > 0):
        return False
    if not (_is_number(quantity) and math.isfinite(quantity) and quantity > 0):
        return False
    if not isinstance(targets, Sequence) or isinstance(targets, (str, bytes)) or not targets:
        return False
    if not all(_is_number(target) and math.isfinite(target) and target > 0 for target in targets):
        return False
    if (
        not isinstance(exit_rules, Sequence)
        or isinstance(exit_rules, (str, bytes))
        or not exit_rules
        or any(not isinstance(rule, str) or not rule.strip() for rule in exit_rules)
    ):
        return False
    if side == 1:
        return stop < trigger and all(target > trigger for target in targets)
    return stop > trigger and all(target < trigger for target in targets)


def evaluate_decision(
    *,
    symbol: str,
    side: int,
    signal_at: Any,
    triggered: bool,
    pending_conditions: Sequence[str] = (),
    data_fresh: bool,
    evidence_verified: bool,
    cost_coverage_usdt: float,
    minimum_cost_coverage_usdt: float,
    required_risk_usdt: float,
    available_risk_usdt: float,
    trade_plan: Mapping[str, Any] | None = None,
) -> DecisionTrace:
    symbol_text = _text(symbol, "symbol")
    if side not in (-1, 1):
        raise ValueError("side must be -1 or 1")
    if not isinstance(triggered, bool) or not isinstance(data_fresh, bool) or not isinstance(evidence_verified, bool):
        raise ValueError("triggered, data_fresh, and evidence_verified must be boolean")
    pending = _text_sequence(pending_conditions, "pending_conditions")
    cost = _number(cost_coverage_usdt, "cost_coverage_usdt")
    minimum_cost = _number(minimum_cost_coverage_usdt, "minimum_cost_coverage_usdt", nonnegative=True)
    required_risk = _number(required_risk_usdt, "required_risk_usdt", nonnegative=True)
    available_risk = _number(available_risk_usdt, "available_risk_usdt", nonnegative=True)
    plan_ok = _valid_trade_plan(trade_plan, side)
    checks = (
        DecisionCheck(
            "signal_triggered",
            triggered,
            triggered,
            True,
            None if triggered else "signal_not_triggered",
        ),
        DecisionCheck(
            "data_fresh",
            data_fresh,
            data_fresh,
            True,
            None if data_fresh else "data_stale_or_unverified",
        ),
        DecisionCheck(
            "evidence_verified",
            evidence_verified,
            evidence_verified,
            True,
            None if evidence_verified else "evidence_unverified",
        ),
        DecisionCheck(
            "cost_coverage",
            cost >= minimum_cost,
            cost,
            minimum_cost,
            None if cost >= minimum_cost else "cost_coverage_insufficient",
        ),
        DecisionCheck(
            "risk_budget",
            available_risk >= required_risk,
            available_risk,
            required_risk,
            None if available_risk >= required_risk else "risk_budget_insufficient",
        ),
        DecisionCheck(
            "trade_plan",
            plan_ok if triggered else True,
            bool(plan_ok),
            True,
            None if plan_ok or not triggered else "trade_plan_incomplete",
        ),
    )
    failed_checks = tuple(check.key for check in checks if not check.passed)
    blockers = tuple(check.key for check in checks if not check.passed and check.key != "signal_triggered")
    if not triggered and not blockers:
        action = DecisionAction.WAIT
    elif blockers:
        action = DecisionAction.REJECT
    else:
        action = DecisionAction.TRADE
    execution_allowed = action is DecisionAction.TRADE
    input_payload = {
        "symbol": symbol_text,
        "side": side,
        "signalAtUtc": iso_utc(signal_at),
        "triggered": triggered,
        "pendingConditions": list(pending),
        "dataFresh": data_fresh,
        "evidenceVerified": evidence_verified,
        "costCoverageUsdt": cost,
        "minimumCostCoverageUsdt": minimum_cost,
        "requiredRiskUsdt": required_risk,
        "availableRiskUsdt": available_risk,
        "tradePlan": canonical_value(trade_plan) if trade_plan is not None else None,
    }
    input_digest = digest_value(input_payload)
    failed_text = ",".join(failed_checks) or "none"
    pending_text = ",".join(pending) or "none"
    summary = (
        f"{symbol_text} {('long' if side == 1 else 'short')} "
        f"{action.value}: failed={failed_text}; pending={pending_text}; "
        f"cost={cost:.4f}/{minimum_cost:.4f}; risk={available_risk:.4f}/{required_risk:.4f}"
    )
    trace_body = {
        "inputDigest": input_digest,
        "action": action.value,
        "checks": checks,
        "tradePlan": input_payload["tradePlan"],
    }
    trace_digest = digest_value(trace_body)
    decision_id = digest_value(
        {
            "inputDigest": input_digest,
            "traceDigest": trace_digest,
        }
    )
    return DecisionTrace(
        decision_id=decision_id,
        symbol=symbol_text,
        side=side,
        signal_at_utc=iso_utc(signal_at),
        action=action,
        checks=checks,
        failed_checks=failed_checks,
        pending_conditions=pending,
        cost_coverage_usdt=cost,
        minimum_cost_coverage_usdt=minimum_cost,
        required_risk_usdt=required_risk,
        available_risk_usdt=available_risk,
        trade_plan=canonical_value(trade_plan) if trade_plan is not None else None,
        execution_allowed=execution_allowed,
        summary=summary,
        input=input_payload,
        input_digest=input_digest,
        trace_digest=trace_digest,
    )


def attach_ai_note(trace: DecisionTrace, note: str, *, provider: str | None = None) -> dict[str, Any]:
    note_text = _text(note, "note")
    return {
        "decisionId": trace.decision_id,
        "canonicalTraceDigest": trace.trace_digest,
        "advisoryOnly": True,
        "canOverrideDecision": False,
        "provider": provider,
        "note": note_text,
        "decisionUnchanged": True,
    }


class StrategyTraceError(ValueError):
    pass


@dataclass(frozen=True)
class StrategyVersion:
    strategy_id: str
    name: str
    version: str
    mechanism: str
    factors: tuple[str, ...]
    entry_rules: tuple[str, ...]
    exit_rules: tuple[str, ...]
    products: tuple[str, ...]
    timeframes: tuple[str, ...]
    invalidation_conditions: tuple[str, ...]
    backtest: Mapping[str, Any]
    out_of_sample: Mapping[str, Any]
    shadow: Mapping[str, Any] | None
    demo: Mapping[str, Any] | None
    live: Mapping[str, Any] | None
    drawdown: Mapping[str, Any] | None
    positions: tuple[Mapping[str, Any], ...]
    promotion_record: Mapping[str, Any]
    elimination_records: tuple[Mapping[str, Any], ...]
    evidence_refs: tuple[str, ...]
    definition_digest: str
    evidence_digest: str
    version_fingerprint: str


def build_strategy_version(
    *,
    strategy_id: str,
    name: str,
    version: str,
    mechanism: str,
    factors: Sequence[str],
    entry_rules: Sequence[str],
    exit_rules: Sequence[str],
    products: Sequence[str],
    timeframes: Sequence[str],
    invalidation_conditions: Sequence[str],
    backtest: Mapping[str, Any],
    out_of_sample: Mapping[str, Any],
    shadow: Mapping[str, Any] | None,
    demo: Mapping[str, Any] | None,
    live: Mapping[str, Any] | None,
    drawdown: Mapping[str, Any] | None,
    positions: Sequence[Mapping[str, Any]] = (),
    promotion_record: Mapping[str, Any],
    elimination_records: Sequence[Mapping[str, Any]] = (),
    evidence_refs: Sequence[str],
) -> StrategyVersion:
    definition = {
        "strategyId": _text(strategy_id, "strategy_id"),
        "name": _text(name, "name"),
        "version": _text(version, "version"),
        "mechanism": _text(mechanism, "mechanism"),
        "factors": list(_text_sequence(factors, "factors")),
        "entryRules": list(_text_sequence(entry_rules, "entry_rules")),
        "exitRules": list(_text_sequence(exit_rules, "exit_rules")),
        "products": list(_text_sequence(products, "products")),
        "timeframes": list(_text_sequence(timeframes, "timeframes")),
        "invalidationConditions": list(_text_sequence(invalidation_conditions, "invalidation_conditions")),
    }
    definition_digest = digest_value(definition)
    evidence = {
        "backtest": canonical_value(backtest),
        "outOfSample": canonical_value(out_of_sample),
        "shadow": canonical_value(shadow),
        "demo": canonical_value(demo),
        "live": canonical_value(live),
        "drawdown": canonical_value(drawdown),
        "positions": canonical_value(tuple(positions)),
        "promotion": canonical_value(promotion_record),
        "elimination": canonical_value(tuple(elimination_records)),
        "evidenceRefs": list(_text_sequence(evidence_refs, "evidence_refs")),
    }
    evidence_digest = digest_value(evidence)
    fingerprint = digest_value(
        {
            "definitionDigest": definition_digest,
            "evidenceDigest": evidence_digest,
        }
    )
    return StrategyVersion(
        strategy_id=definition["strategyId"],
        name=definition["name"],
        version=definition["version"],
        mechanism=definition["mechanism"],
        factors=tuple(definition["factors"]),
        entry_rules=tuple(definition["entryRules"]),
        exit_rules=tuple(definition["exitRules"]),
        products=tuple(definition["products"]),
        timeframes=tuple(definition["timeframes"]),
        invalidation_conditions=tuple(definition["invalidationConditions"]),
        backtest=canonical_value(backtest),
        out_of_sample=canonical_value(out_of_sample),
        shadow=canonical_value(shadow),
        demo=canonical_value(demo),
        live=canonical_value(live),
        drawdown=canonical_value(drawdown),
        positions=tuple(canonical_value(item) for item in positions),
        promotion_record=canonical_value(promotion_record),
        elimination_records=tuple(canonical_value(item) for item in elimination_records),
        evidence_refs=tuple(evidence["evidenceRefs"]),
        definition_digest=definition_digest,
        evidence_digest=evidence_digest,
        version_fingerprint=fingerprint,
    )


def trace_order(order: Mapping[str, Any], versions: Sequence[StrategyVersion]) -> dict[str, Any]:
    if not isinstance(order, Mapping):
        raise StrategyTraceError("order must be a mapping")
    order_id = _text(order.get("orderId"), "orderId")
    strategy_id = _text(order.get("strategyId"), "strategyId")
    version = _text(order.get("version"), "version")
    definition_digest = _text(order.get("definitionDigest"), "definitionDigest")
    evidence_digest = _text(order.get("evidenceDigest"), "evidenceDigest")
    matches = [
        item
        for item in versions
        if item.strategy_id == strategy_id and item.version == version
    ]
    if len(matches) != 1:
        raise StrategyTraceError("order strategy version is missing or ambiguous")
    selected = matches[0]
    if definition_digest != selected.definition_digest:
        raise StrategyTraceError("order definition digest does not match strategy version")
    if evidence_digest != selected.evidence_digest:
        raise StrategyTraceError("order evidence digest does not match strategy version")
    payload = order.get("payload")
    payload_digest = digest_value(payload) if payload is not None else None
    declared_payload_digest = order.get("payloadDigest")
    if declared_payload_digest is not None and declared_payload_digest != payload_digest:
        raise StrategyTraceError("order payload digest does not match order payload")
    return {
        "orderId": order_id,
        "strategyId": strategy_id,
        "version": version,
        "definitionDigest": selected.definition_digest,
        "evidenceDigest": selected.evidence_digest,
        "versionFingerprint": selected.version_fingerprint,
        "payloadDigest": payload_digest,
        "createdAtUtc": iso_utc(order.get("createdAt")),
        "evidenceRefs": list(selected.evidence_refs),
        "traceable": True,
    }


@dataclass(frozen=True)
class ChartLayerSpec:
    key: str
    label: str
    group: str
    default_enabled: bool
    supports_clickback: bool = True


CHART_LAYER_SPECS = (
    ChartLayerSpec("support", "支撑", "structure", True),
    ChartLayerSpec("resistance", "阻力", "structure", True),
    ChartLayerSpec("trend", "趋势", "structure", False),
    ChartLayerSpec("entry_long", "多头入场", "entry", True),
    ChartLayerSpec("entry_short", "空头入场", "entry", False),
    ChartLayerSpec("actual_fill", "模型历史成交", "execution", True),
    ChartLayerSpec("take_profit", "止盈", "exit", False),
    ChartLayerSpec("stop_loss", "止损", "exit", True),
    ChartLayerSpec("position_cost", "持仓成本线", "execution", False),
    ChartLayerSpec("historical_close", "历史平仓", "exit", False),
    ChartLayerSpec("risk_rejection", "风控拒绝", "risk", False),
    ChartLayerSpec("ai_analysis_time", "AI 分析时间点", "ai", False),
)
CHART_LAYER_BY_KEY = {item.key: item for item in CHART_LAYER_SPECS}
CHART_FILL_CLASSIFICATIONS = {
    "historical_model_fill",
    "fixture_fill",
    "exchange_fill",
}


class LayerEvidenceError(ValueError):
    pass


def _validate_chart_marker(marker: Mapping[str, Any]) -> dict[str, Any]:
    if not isinstance(marker, Mapping):
        raise LayerEvidenceError("chart marker must be a mapping")
    normalized = canonical_value(marker)
    marker_id = _text(normalized.get("id"), "marker.id")
    layer = _text(normalized.get("layer"), "marker.layer")
    if layer not in CHART_LAYER_BY_KEY:
        raise LayerEvidenceError(f"unknown chart layer: {layer}")
    _text(normalized.get("symbol"), "marker.symbol")
    normalized["atUtc"] = iso_utc(normalized.get("at"))
    evidence = normalized.get("evidence")
    if not isinstance(evidence, Mapping) or not evidence:
        raise LayerEvidenceError("chart marker requires clickback evidence")
    for key in ("factorSnapshot", "marketSnapshot", "orderRefs", "finalPnlUsdt"):
        if key not in evidence:
            raise LayerEvidenceError(f"chart marker evidence missing {key}")
    for key in ("factorSnapshot", "marketSnapshot"):
        snapshot = evidence[key]
        if not isinstance(snapshot, Mapping) or not snapshot:
            raise LayerEvidenceError(f"marker.evidence.{key} must be a non-empty mapping")
    if not isinstance(evidence["orderRefs"], list):
        raise LayerEvidenceError("marker.evidence.orderRefs must be a list")
    final_pnl = evidence["finalPnlUsdt"]
    if final_pnl is not None and not (_is_number(final_pnl) and math.isfinite(final_pnl)):
        raise LayerEvidenceError("marker.evidence.finalPnlUsdt must be finite or null")
    provenance = _text(normalized.get("provenance"), "marker.provenance")
    if provenance not in {"cached_evidence", "deterministic_offline_fixture"}:
        raise LayerEvidenceError("marker provenance must be cached_evidence or deterministic_offline_fixture")
    refs = normalized.get("evidenceRefs", [])
    if not isinstance(refs, list) or not refs or any(not isinstance(ref, str) or not ref.strip() for ref in refs):
        raise LayerEvidenceError("chart marker requires non-empty evidenceRefs")
    state = normalized.get("stateAtMarker")
    if not isinstance(state, Mapping) or not state:
        raise LayerEvidenceError("chart marker requires non-empty stateAtMarker")
    if layer in {"support", "resistance"}:
        zone = normalized.get("zone")
        if not isinstance(zone, Mapping):
            raise LayerEvidenceError("support and resistance markers require a real zone")
        lower = zone.get("lower")
        upper = zone.get("upper")
        center = zone.get("center")
        if not (_is_number(lower) and _is_number(upper) and _is_number(center)):
            raise LayerEvidenceError("support and resistance zone bounds must be finite numbers")
        if not (0 < lower < center < upper):
            raise LayerEvidenceError("support and resistance zone bounds must be ordered lower < center < upper")
        price = normalized.get("price")
        if not (_is_number(price) and math.isclose(price, center, rel_tol=0.0, abs_tol=1e-9)):
            raise LayerEvidenceError("support and resistance marker price must equal zone center")
        level_source = normalized.get("zoneLevelSource")
        if not isinstance(level_source, Mapping) or not level_source:
            raise LayerEvidenceError("support and resistance markers require non-empty derived level evidence")
    if layer == "actual_fill":
        classification = _text(normalized.get("fillClassification"), "marker.fillClassification")
        if classification not in CHART_FILL_CLASSIFICATIONS:
            raise LayerEvidenceError("invalid actual_fill classification")
        exchange_fill = normalized.get("exchangeFill")
        if not isinstance(exchange_fill, bool):
            raise LayerEvidenceError("actual_fill requires boolean exchangeFill")
        if (classification == "exchange_fill") != exchange_fill:
            raise LayerEvidenceError("actual_fill classification and exchangeFill disagree")
    normalized["id"] = marker_id
    normalized["layer"] = layer
    return normalized


def chart_layer_matrix(markers: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    normalized = tuple(_validate_chart_marker(marker) for marker in markers)
    ids = [marker["id"] for marker in normalized]
    if len(ids) != len(set(ids)):
        raise LayerEvidenceError("chart marker ids must be unique")
    layers = []
    for spec in CHART_LAYER_SPECS:
        selected = [marker for marker in normalized if marker["layer"] == spec.key]
        cached_count = sum(marker["provenance"] == "cached_evidence" for marker in selected)
        fixture_count = sum(marker["provenance"] == "deterministic_offline_fixture" for marker in selected)
        layers.append(
            {
                "key": spec.key,
                "label": spec.label,
                "group": spec.group,
                "defaultEnabled": spec.default_enabled,
                "supportsClickback": spec.supports_clickback,
                "markerCount": len(selected),
                "cachedMarkerCount": cached_count,
                "fixtureMarkerCount": fixture_count,
                "availableFromCachedEvidence": cached_count > 0,
                "markers": selected,
            }
        )
    return {
        "specs": [
            {
                "key": spec.key,
                "label": spec.label,
                "group": spec.group,
                "defaultEnabled": spec.default_enabled,
                "supportsClickback": spec.supports_clickback,
            }
            for spec in CHART_LAYER_SPECS
        ],
        "defaultEnabled": [spec.key for spec in CHART_LAYER_SPECS if spec.default_enabled],
        "layers": layers,
        "markerCount": len(normalized),
        "allMarkersCarryEvidence": True,
    }


def enabled_chart_layers(
    toggles: Mapping[str, bool] | None = None,
) -> dict[str, Any]:
    toggles = toggles or {}
    unknown = sorted(set(toggles) - set(CHART_LAYER_BY_KEY))
    if unknown:
        raise ValueError(f"unknown chart layer toggles: {', '.join(unknown)}")
    for key, value in toggles.items():
        if not isinstance(value, bool):
            raise ValueError(f"chart layer toggle {key} must be boolean")
    result = {
        spec.key: toggles.get(spec.key, spec.default_enabled)
        for spec in CHART_LAYER_SPECS
    }
    return {
        "layers": result,
        "enabled": [key for key, enabled in result.items() if enabled],
        "defaultOnly": not toggles,
    }


def chart_marker_clickback(
    marker_id: str,
    markers: Sequence[Mapping[str, Any]],
) -> dict[str, Any]:
    normalized = tuple(_validate_chart_marker(marker) for marker in markers)
    matches = [marker for marker in normalized if marker["id"] == marker_id]
    if len(matches) != 1:
        raise LayerEvidenceError("chart marker is missing or ambiguous")
    marker = matches[0]
    spec = CHART_LAYER_BY_KEY[marker["layer"]]
    state = marker.get("stateAtMarker")
    if not isinstance(state, Mapping):
        raise LayerEvidenceError("chart marker requires stateAtMarker")
    return {
        "marker": marker,
        "layer": {"key": spec.key, "label": spec.label},
        "factorSnapshot": marker["evidence"]["factorSnapshot"],
        "marketSnapshot": marker["evidence"]["marketSnapshot"],
        "orderRefs": marker["evidence"]["orderRefs"],
        "stateAtMarker": canonical_value(state),
        "finalPnlUsdt": marker["evidence"]["finalPnlUsdt"],
        "evidenceRefs": marker["evidenceRefs"],
        "readOnly": True,
    }


def _trade_time_in_period(moment: dt.datetime, window: TimeWindow, *, include_end: bool) -> bool:
    millis = int(round(moment.timestamp() * 1000))
    return window.start_millis <= millis and (
        millis <= window.end_millis if include_end else millis < window.end_millis
    )


def _normalized_income_trade(trade: Mapping[str, Any], as_of: dt.datetime) -> dict[str, Any]:
    if not isinstance(trade, Mapping):
        raise ValueError("income trade must be a mapping")
    trade_id = _text(trade.get("tradeId"), "tradeId")
    symbol = _text(trade.get("symbol"), "symbol")
    side = _text(trade.get("side"), "side")
    if side not in {"long", "short"}:
        raise ValueError("side must be long or short")
    opened = to_utc(trade.get("openedAt"))
    closed = to_utc(trade.get("closedAt"))
    if closed < opened:
        raise ValueError("closedAt must not precede openedAt")
    gross = _number(trade.get("grossPnlUsdt"), "grossPnlUsdt")
    fees = _number(trade.get("feesUsdt"), "feesUsdt", nonnegative=True)
    funding = _number(trade.get("fundingUsdt"), "fundingUsdt")
    execution_deviation = _number(
        trade.get("executionDeviationUsdt"),
        "executionDeviationUsdt",
        nonnegative=True,
    )
    expected_net = trade.get("expectedNetPnlUsdt")
    if expected_net is not None:
        expected_net = _number(expected_net, "expectedNetPnlUsdt")
    calculated_net = gross - fees + funding - execution_deviation
    declared_net = trade.get("netPnlUsdt")
    if declared_net is not None:
        declared_value = _number(declared_net, "netPnlUsdt")
        if not math.isclose(declared_value, calculated_net, rel_tol=0.0, abs_tol=1e-9):
            raise ValueError("netPnlUsdt does not match gross/fees/funding/execution attribution")
    margin = _number(trade.get("marginUsdt"), "marginUsdt", nonnegative=True)
    planned_risk = _number(trade.get("plannedRiskUsdt"), "plannedRiskUsdt", nonnegative=True)
    order_ids = _text_sequence(trade.get("orderIds", ()), "orderIds")
    reason = _text(trade.get("reason"), "reason")
    strategy_id = _text(trade.get("strategyId"), "strategyId")
    strategy_version = _text(trade.get("strategyVersion"), "strategyVersion")
    account_id = _text(trade.get("accountId"), "accountId")
    environment = _income_environment(trade.get("environment"))
    cycle = settlement_cycle(closed)
    opened_view = instant_view(opened)
    closed_view = instant_view(closed)
    return {
        "tradeId": trade_id,
        "symbol": symbol,
        "side": side,
        "strategyId": strategy_id,
        "strategyVersion": strategy_version,
        "accountId": account_id,
        "environment": environment,
        "openedAtUtc": opened_view["utc"],
        "openedAtBeijing": opened_view["beijing"],
        "closedAtUtc": closed_view["utc"],
        "closedAtBeijing": closed_view["beijing"],
        "beijingDate": closed_view["beijingDate"],
        "utcDate": closed.date().isoformat(),
        "settlementCycleStartUtc": cycle["startUtc"],
        "settlementCycleEndUtc": cycle["endUtc"],
        "settlementCycleKind": cycle["kind"],
        "grossPnlUsdt": gross,
        "feesUsdt": fees,
        "fundingUsdt": funding,
        "executionDeviationUsdt": execution_deviation,
        "netPnlUsdt": calculated_net,
        "expectedNetPnlUsdt": expected_net,
        "marginUsdt": margin,
        "plannedRiskUsdt": planned_risk,
        "orderIds": list(order_ids),
        "reason": reason,
        "abnormalFill": trade.get("abnormalFill") is True,
        "abnormalReason": trade.get("abnormalReason"),
        "_openedMoment": opened,
        "_closedMoment": closed,
    }


def _attribution_bucket() -> dict[str, Any]:
    return {
        "tradeCount": 0,
        "grossPnlUsdt": 0.0,
        "feesUsdt": 0.0,
        "fundingUsdt": 0.0,
        "executionDeviationUsdt": 0.0,
        "netPnlUsdt": 0.0,
    }


def _add_attribution(bucket: dict[str, Any], trade: Mapping[str, Any]) -> None:
    bucket["tradeCount"] += 1
    for key in ("grossPnlUsdt", "feesUsdt", "fundingUsdt", "executionDeviationUsdt", "netPnlUsdt"):
        bucket[key] = float(bucket[key]) + float(trade[key])


def _income_attribution(trades: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    by_product: dict[str, dict[str, Any]] = {}
    by_side = {"long": _attribution_bucket(), "short": _attribution_bucket()}
    total_bucket = _attribution_bucket()
    for trade in trades:
        _add_attribution(total_bucket, trade)
        _add_attribution(by_side[trade["side"]], trade)
        product_bucket = by_product.setdefault(trade["symbol"], _attribution_bucket())
        _add_attribution(product_bucket, trade)
    residual = total_bucket["netPnlUsdt"] - (
        total_bucket["grossPnlUsdt"]
        - total_bucket["feesUsdt"]
        + total_bucket["fundingUsdt"]
        - total_bucket["executionDeviationUsdt"]
    )
    if not math.isclose(residual, 0.0, rel_tol=0.0, abs_tol=1e-9):
        raise ValueError("income attribution does not reconcile")
    return {
        "total": total_bucket,
        "byProduct": {key: by_product[key] for key in sorted(by_product)},
        "bySide": by_side,
        "attributionResidualUsdt": residual,
    }


def _peak_portfolio_exposure(
    trades: Sequence[Mapping[str, Any]],
) -> tuple[float, float]:
    intervals = [
        trade
        for trade in trades
        if trade["_openedMoment"] < trade["_closedMoment"]
    ]
    events = []
    for trade in intervals:
        events.append(
            (
                trade["_openedMoment"],
                1,
                trade["tradeId"],
                trade["marginUsdt"],
                trade["plannedRiskUsdt"],
            )
        )
        events.append(
            (
                trade["_closedMoment"],
                -1,
                trade["tradeId"],
                trade["marginUsdt"],
                trade["plannedRiskUsdt"],
            )
        )
    events.sort(key=lambda event: (event[0], event[1], event[2]))
    active_margin = 0.0
    active_risk = 0.0
    peak_margin = max((trade["marginUsdt"] for trade in trades), default=0.0)
    peak_risk = max((trade["plannedRiskUsdt"] for trade in trades), default=0.0)
    for _, direction, _, margin, risk in events:
        active_margin += direction * margin
        active_risk += direction * risk
        peak_margin = max(peak_margin, active_margin)
        peak_risk = max(peak_risk, active_risk)
    return peak_margin, peak_risk


def calculate_income_center(
    as_of: Any,
    trades: Sequence[Mapping[str, Any]],
    *,
    inception: Any,
    principal_usdt: float = 200.0,
    risk_budget_usdt: float = TOTAL_RISK_BUDGET_USDT,
    decisions: Sequence[Mapping[str, Any]] = (),
    account_id: str | None = None,
    environment: str | None = None,
) -> dict[str, Any]:
    as_of_utc = to_utc(as_of)
    inception_utc = to_utc(inception)
    if as_of_utc <= inception_utc:
        raise ValueError("as_of must be after inception")
    principal = _number(principal_usdt, "principal_usdt", positive=True)
    risk_budget = _number(risk_budget_usdt, "risk_budget_usdt", positive=True)
    cohort = validate_income_trade_cohort(
        trades,
        account_id=account_id,
        environment=environment,
    )
    if not cohort["ok"]:
        raise ValueError("income trade cohort rejected: " + ", ".join(cohort["blockers"]))
    normalized_all = [
        _normalized_income_trade(item, as_of_utc)
        for item in trades
    ]
    ids = [item["tradeId"] for item in normalized_all]
    if len(ids) != len(set(ids)):
        raise ValueError("income trade ids must be unique")
    selected = [
        item
        for item in normalized_all
        if inception_utc <= item["_closedMoment"] <= as_of_utc
    ]
    selected.sort(key=lambda item: (item["_closedMoment"], item["tradeId"]))
    public_trades = [
        {
            key: value
            for key, value in trade.items()
            if key not in {"_openedMoment", "_closedMoment"}
        }
        for trade in selected
    ]
    attribution = _income_attribution(selected)
    periods = {}
    period_attribution = {}
    for period in INCOME_PERIODS:
        window = period_bounds(as_of_utc, period, inception=inception_utc)
        include_end = period != "yesterday"
        period_trades = [
            trade
            for trade in selected
            if _trade_time_in_period(trade["_closedMoment"], window, include_end=include_end)
        ]
        period_net = math.fsum(trade["netPnlUsdt"] for trade in period_trades)
        cutoff = window.end_millis
        cumulative_cutoff = [
            trade
            for trade in selected
            if (
                int(round(trade["_closedMoment"].timestamp() * 1000)) < cutoff
                if period == "yesterday"
                else int(round(trade["_closedMoment"].timestamp() * 1000)) <= cutoff
            )
        ]
        equity = principal + math.fsum(trade["netPnlUsdt"] for trade in cumulative_cutoff)
        periods[period] = {
            "label": window.label,
            "fromUtc": window.start_utc,
            "toUtc": window.end_utc,
            "complete": window.complete,
            "tradeCount": len(period_trades),
            "netPnlUsdt": period_net,
            "totalEquityUsdt": equity,
            "actualPrincipalReturnFraction": period_net / principal,
            "actualPrincipalReturnPct": period_net / principal * 100.0,
        }
        period_attribution[period] = _income_attribution(period_trades)
    equity = principal
    peak = principal
    max_drawdown = 0.0
    max_drawdown_pct = 0.0
    current_drawdown = 0.0
    streak = 0
    longest_streak = 0
    worst_trade = None
    max_margin = 0.0
    max_planned_risk = 0.0
    adverse_losses = []
    for trade in selected:
        equity += trade["netPnlUsdt"]
        peak = max(peak, equity)
        drawdown = peak - equity
        drawdown_pct = drawdown / peak if peak > 0 else 0.0
        if drawdown > max_drawdown:
            max_drawdown = drawdown
            max_drawdown_pct = drawdown_pct
        current_drawdown = drawdown
        if trade["netPnlUsdt"] < 0:
            streak += 1
            longest_streak = max(longest_streak, streak)
            adverse_losses.append(trade["netPnlUsdt"])
        else:
            streak = 0
        if worst_trade is None or trade["netPnlUsdt"] < worst_trade["netPnlUsdt"]:
            worst_trade = trade
        max_margin = max(max_margin, trade["marginUsdt"])
        max_planned_risk = max(max_planned_risk, trade["plannedRiskUsdt"])
    ended_equity = equity
    current_drawdown = peak - ended_equity
    current_drawdown_pct = current_drawdown / peak if peak > 0 else 0.0
    portfolio_max_margin, portfolio_max_risk = _peak_portfolio_exposure(selected)
    extreme_loss = math.fsum(adverse_losses) * 3.0
    decision_list = [
        {
            "atUtc": iso_utc(item.get("at")),
            "symbol": _text(item.get("symbol"), "decision.symbol"),
            "decision": _text(item.get("decision"), "decision.decision"),
            "reason": _text(item.get("reason"), "decision.reason"),
            "orderId": item.get("orderId"),
            "_moment": to_utc(item.get("at")),
        }
        for item in decisions
    ]
    calendar_start = to_beijing(inception_utc).date()
    calendar_end = to_beijing(as_of_utc).date()
    calendar = []
    day = calendar_start
    while day <= calendar_end:
        start = _beijing_midnight(day)
        end = start + dt.timedelta(days=1)
        day_trades = [
            trade
            for trade in selected
            if start <= trade["_closedMoment"] < end
        ]
        day_decisions = [
            item
            for item in decision_list
            if start <= item["_moment"] < end
        ]
        day_net = math.fsum(trade["netPnlUsdt"] for trade in day_trades)
        cumulative_end = end if day < calendar_end else as_of_utc
        day_equity = principal + math.fsum(
            trade["netPnlUsdt"]
            for trade in selected
            if trade["_closedMoment"] < cumulative_end
            or (day == calendar_end and trade["_closedMoment"] == as_of_utc)
        )
        reasons = [item["reason"] for item in day_decisions if item["decision"] in {"wait", "reject"}]
        calendar.append(
            {
                "beijingDate": day.isoformat(),
                "fromUtc": start.astimezone(dt.timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z"),
                "toUtc": end.astimezone(dt.timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z"),
                "netPnlUsdt": day_net,
                "totalEquityUsdt": day_equity,
                "tradeCount": len(day_trades),
                "trades": [
                    {
                        "tradeId": trade["tradeId"],
                        "closedAtUtc": trade["closedAtUtc"],
                        "closedAtBeijing": trade["closedAtBeijing"],
                        "orderIds": trade["orderIds"],
                        "reason": trade["reason"],
                        "netPnlUsdt": trade["netPnlUsdt"],
                        "strategyId": trade["strategyId"],
                        "strategyVersion": trade["strategyVersion"],
                        "settlementCycleStartUtc": trade["settlementCycleStartUtc"],
                    }
                    for trade in day_trades
                ],
                "noTradeReason": None if day_trades else (reasons if reasons else ["unknown_no_trade_reason"]),
            }
        )
        day += dt.timedelta(days=1)
    cycles: dict[str, dict[str, Any]] = {}
    for trade in selected:
        cycle = cycles.setdefault(
            trade["settlementCycleStartUtc"],
            {
                "settlementCycleStartUtc": trade["settlementCycleStartUtc"],
                "settlementCycleEndUtc": trade["settlementCycleEndUtc"],
                "kind": trade["settlementCycleKind"],
                "tradeCount": 0,
                "netPnlUsdt": 0.0,
                "beijingDates": set(),
                "utcDates": set(),
            },
        )
        cycle["tradeCount"] += 1
        cycle["netPnlUsdt"] += trade["netPnlUsdt"]
        cycle["beijingDates"].add(trade["beijingDate"])
        cycle["utcDates"].add(trade["utcDate"])
    settlement_cycles = []
    for key in sorted(cycles):
        cycle = cycles[key]
        cycle["beijingDates"] = sorted(cycle["beijingDates"])
        cycle["utcDates"] = sorted(cycle["utcDates"])
        settlement_cycles.append(cycle)
    return {
        "asOfUtc": iso_utc(as_of_utc),
        "asOfBeijing": iso_beijing(as_of_utc),
        "timezone": REPORT_TIMEZONE,
        "inceptionUtc": iso_utc(inception_utc),
        "principalUsdt": principal,
        "cohort": cohort,
        "accountId": cohort["accountId"],
        "environment": cohort["environment"],
        "periods": periods,
        "attribution": attribution,
        "periodAttribution": period_attribution,
        "metrics": {
            "endingEquityUsdt": ended_equity,
            "currentDrawdownUsdt": current_drawdown,
            "currentDrawdownPct": current_drawdown_pct * 100.0,
            "maxDrawdownUsdt": max_drawdown,
            "maxDrawdownPct": max_drawdown_pct * 100.0,
            "longestLosingStreak": longest_streak,
            "worstTradeId": None if worst_trade is None else worst_trade["tradeId"],
            "worstTradeNetPnlUsdt": None if worst_trade is None else worst_trade["netPnlUsdt"],
            "highestMarginUsedUsdt": portfolio_max_margin,
            "highestSingleTradeMarginUsdt": max_margin,
            "maximumPortfolioRiskUsdt": portfolio_max_risk,
            "maximumSingleTradeRiskUsdt": max_planned_risk,
            "riskBudgetUsdt": risk_budget,
            "riskBudgetUtilizationPct": portfolio_max_risk / risk_budget * 100.0,
            "adverseLossStressFixture": {
                "multiplier": 3.0,
                "realizedLossesUsdt": math.fsum(adverse_losses),
                "stressLossUsdt": extreme_loss,
                "formula": "3x sum of realized losing trades",
            },
        },
        "trades": public_trades,
        "calendar": calendar,
        "settlementCycles": settlement_cycles,
        "provenance": "deterministic_offline_fixture",
    }


AI_RESEARCH_STAGES = (
    "input",
    "data_check",
    "factor_calculation",
    "backtest",
    "out_of_sample",
    "audit",
    "output",
)
AI_STAGE_STATUSES = {"pending", "in_progress", "completed", "failed", "skipped"}
AI_TASK_STATUSES = {"planned", "running", "completed", "failed", "cancelled"}
AI_FORBIDDEN_REASONING_KEYS = {
    "chainofthought",
    "hiddenreasoning",
    "internalreasoning",
    "internalmonologue",
    "modelreasoning",
    "reasoningcontent",
    "thoughts",
}


def _forbidden_reasoning_paths(value: Any, path: str = "$") -> list[str]:
    found = []
    if isinstance(value, Mapping):
        for key, item in value.items():
            normalized = re.sub(r"[^a-z]", "", str(key).lower())
            child = f"{path}.{key}"
            if normalized in AI_FORBIDDEN_REASONING_KEYS:
                found.append(child)
            found.extend(_forbidden_reasoning_paths(item, child))
    elif isinstance(value, (list, tuple)):
        for index, item in enumerate(value):
            found.extend(_forbidden_reasoning_paths(item, f"{path}[{index}]"))
    return found


def validate_ai_task(task: Mapping[str, Any]) -> dict[str, Any]:
    if not isinstance(task, Mapping):
        raise ValueError("AI task must be a mapping")
    forbidden = _forbidden_reasoning_paths(task)
    if forbidden:
        raise ValueError("AI task exposes forbidden internal reasoning: " + ", ".join(forbidden))
    normalized = canonical_value(task)
    declared_digest = normalized.pop("taskDigest", None)
    declared_progress = normalized.pop("progressFraction", None)
    declared_completed_count = normalized.pop("completedStageCount", None)
    if declared_digest is not None:
        declared_digest = _text(declared_digest, "taskDigest")
    if declared_progress is not None:
        declared_progress = _number(
            declared_progress,
            "progressFraction",
            nonnegative=True,
        )
    if declared_completed_count is not None:
        declared_completed_count = _integer(
            declared_completed_count,
            "completedStageCount",
        )
    task_id = _text(normalized.get("taskId"), "taskId")
    title = _text(normalized.get("title"), "title")
    mode = _text(normalized.get("mode"), "mode")
    status = _text(normalized.get("status"), "status")
    if status not in AI_TASK_STATUSES:
        raise ValueError("invalid AI task status")
    if normalized.get("internalReasoningExposed") is not False:
        raise ValueError("internalReasoningExposed must be false")
    _integer(normalized.get("apiCalls"), "apiCalls")
    estimated_cost = normalized.get("estimatedCostUsd")
    if estimated_cost is not None:
        _number(estimated_cost, "estimatedCostUsd", nonnegative=True)
    server_cost = normalized.get("serverCostUsd")
    if server_cost is not None:
        _number(server_cost, "serverCostUsd", nonnegative=True)
    resources = normalized.get("resources")
    if not isinstance(resources, Mapping):
        raise ValueError("resources must be a mapping")
    for key, value in resources.items():
        if value is not None:
            _number(value, f"resources.{key}", nonnegative=True)
    stages = normalized.get("stages")
    if not isinstance(stages, list) or len(stages) != len(AI_RESEARCH_STAGES):
        raise ValueError("AI task must contain all seven research stages")
    if [stage.get("stage") for stage in stages] != list(AI_RESEARCH_STAGES):
        raise ValueError("AI task stages are out of order")
    completed_indices = []
    failed_indices = []
    in_progress_indices = []
    previous_stage_end = None
    for index, stage in enumerate(stages):
        stage_status = _text(stage.get("status"), "stage.status")
        if stage_status not in AI_STAGE_STATUSES:
            raise ValueError("invalid AI stage status")
        if stage_status == "completed":
            completed_indices.append(index)
            _text(stage.get("inputDigest"), "stage.inputDigest")
            _text(stage.get("outputDigest"), "stage.outputDigest")
            _text(stage.get("evidenceRef"), "stage.evidenceRef")
            started_utc = to_utc(stage.get("startedAt"))
            completed_utc = to_utc(stage.get("completedAt"))
            if completed_utc < started_utc:
                raise ValueError("AI stage completedAt precedes startedAt")
            if previous_stage_end is not None and started_utc < previous_stage_end:
                raise ValueError("AI stage timestamps are not monotonic")
            stage["startedAt"] = iso_utc(started_utc)
            stage["completedAt"] = iso_utc(completed_utc)
            previous_stage_end = completed_utc
        elif stage_status == "in_progress":
            in_progress_indices.append(index)
            started_utc = to_utc(stage.get("startedAt"))
            if previous_stage_end is not None and started_utc < previous_stage_end:
                raise ValueError("AI stage timestamps are not monotonic")
            stage["startedAt"] = iso_utc(started_utc)
        elif stage_status == "failed":
            failed_indices.append(index)
            started_utc = to_utc(stage.get("startedAt"))
            failed_utc = to_utc(stage.get("failedAt"))
            if failed_utc < started_utc:
                raise ValueError("AI stage failedAt precedes startedAt")
            if previous_stage_end is not None and started_utc < previous_stage_end:
                raise ValueError("AI stage timestamps are not monotonic")
            stage["startedAt"] = iso_utc(started_utc)
            stage["failedAt"] = iso_utc(failed_utc)
            previous_stage_end = failed_utc
            _text(stage.get("reason"), "stage.reason")
        elif stage_status == "pending" and any(
            stage.get(key) is not None
            for key in ("startedAt", "completedAt", "failedAt")
        ):
            raise ValueError("pending AI stage cannot contain execution timestamps")
    if completed_indices and completed_indices != list(range(len(completed_indices))):
        raise ValueError("completed stages must be a contiguous prefix")
    next_index = len(completed_indices)
    if any(index != next_index for index in in_progress_indices):
        raise ValueError("in_progress stage must be the next incomplete stage")
    if failed_indices and any(index != next_index for index in failed_indices):
        raise ValueError("failed stage must be the next incomplete stage")
    if failed_indices and in_progress_indices:
        raise ValueError("task cannot have failed and in_progress stages together")
    if any(stages[index]["status"] == "completed" for index in range(next_index + 1, len(stages))):
        raise ValueError("completed task stage cannot follow an incomplete stage")
    if status == "completed" and len(completed_indices) != len(stages):
        raise ValueError("completed task requires all stages completed")
    if status == "planned" and any(stage["status"] != "pending" for stage in stages):
        raise ValueError("planned task must keep every stage pending")
    if status == "running" and (
        not in_progress_indices or len(completed_indices) == len(stages)
    ):
        raise ValueError("running task needs an in-progress stage and unfinished work")
    if status == "failed" and not failed_indices:
        raise ValueError("failed task needs an explicit failed stage")
    active_index = next_index if (in_progress_indices or failed_indices) else None
    if active_index is not None and any(
        stage["status"] != "pending" for stage in stages[active_index + 1 :]
    ):
        raise ValueError("unfinished task cannot have completed or active later stages")
    progress = len(completed_indices) / len(stages)
    if declared_progress is not None:
        if not math.isclose(declared_progress, progress, rel_tol=0.0, abs_tol=1e-12):
            raise ValueError("declared progress does not match completed evidence")
    if declared_completed_count is not None and declared_completed_count != len(completed_indices):
        raise ValueError("declared completedStageCount does not match evidence")
    for key in ("findings", "eliminated", "candidates", "conclusions", "evidence"):
        if not isinstance(normalized.get(key), list):
            raise ValueError(f"{key} must be a list")
    normalized["taskId"] = task_id
    normalized["title"] = title
    normalized["mode"] = mode
    normalized["progressFraction"] = progress
    normalized["completedStageCount"] = len(completed_indices)
    task_digest = digest_value(normalized)
    if declared_digest is not None and declared_digest != task_digest:
        raise ValueError("AI task digest does not match canonical task content")
    normalized["taskDigest"] = task_digest
    return normalized


def build_ai_task_fixture() -> dict[str, Any]:
    stamps = [
        "2026-12-16T23:50:00Z",
        "2026-12-16T23:51:00Z",
        "2026-12-16T23:52:00Z",
        "2026-12-16T23:54:00Z",
        "2026-12-16T23:55:00Z",
        "2026-12-16T23:56:00Z",
        "2026-12-16T23:57:00Z",
    ]
    labels = {
        "input": "真实任务输入",
        "data_check": "数据完整性检查",
        "factor_calculation": "因子计算",
        "backtest": "隔离回测",
        "out_of_sample": "样本外验证",
        "audit": "反方审计",
        "output": "候选与结论输出",
    }
    stages = []
    for index, stage in enumerate(AI_RESEARCH_STAGES):
        digest = digest_value({"fixtureStage": stage, "index": index})
        stages.append(
            {
                "stage": stage,
                "label": labels[stage],
                "status": "completed",
                "startedAt": stamps[index],
                "completedAt": stamps[index],
                "inputDigest": digest,
                "outputDigest": digest_value({"output": stage, "input": digest}),
                "evidenceRef": f"deterministic_offline_fixture#stage/{stage}",
                "summary": labels[stage],
            }
        )
    return validate_ai_task(
        {
            "taskId": "fixture-ai-research-task",
            "title": "AI 研究中心失败关闭夹具",
            "mode": "deterministic_offline_fixture",
            "status": "completed",
            "stages": stages,
            "findings": ["仅验证任务账本结构，未调用真实 AI Provider。"],
            "eliminated": [{"id": "fixture-eliminated", "reason": "evidence_insufficient"}],
            "candidates": [{"id": "fixture-candidate", "status": "shadow_candidate_only"}],
            "conclusions": [{"text": "离线夹具不能作为交易或晋级证据。"}],
            "evidence": ["deterministic_offline_fixture"],
            "apiCalls": 2,
            "estimatedCostUsd": 0.02,
            "serverCostUsd": 0.0,
            "resources": {
                "computeUnits": 3.5,
                "cpuSeconds": 12.0,
                "memoryMegabyteSeconds": 960.0,
            },
            "internalReasoningExposed": False,
        }
    )


def _period_items(items: Sequence[Mapping[str, Any]], window: TimeWindow, key: str = "at") -> list[dict[str, Any]]:
    selected = []
    for item in items:
        if not isinstance(item, Mapping):
            raise ValueError("report item must be a mapping")
        normalized = canonical_value(item)
        if key in normalized:
            moment = to_utc(normalized[key])
            if not (window.start_millis <= int(round(moment.timestamp() * 1000)) < window.end_millis):
                continue
            normalized[f"{key}Utc"] = iso_utc(moment)
        selected.append(normalized)
    return selected


def _trade_summary(trade: Mapping[str, Any] | None) -> dict[str, Any] | None:
    if trade is None:
        return None
    return {
        "tradeId": trade["tradeId"],
        "symbol": trade["symbol"],
        "side": trade["side"],
        "netPnlUsdt": trade["netPnlUsdt"],
        "strategyId": trade["strategyId"],
        "strategyVersion": trade["strategyVersion"],
        "closedAtUtc": trade["closedAtUtc"],
    }


def _weekly_profitability_review(
    source: Mapping[str, Any],
    *,
    fees_usdt: float,
    funding_usdt: float,
    execution_deviation_usdt: float,
    gross_pnl_usdt: float,
    net_pnl_usdt: float,
    account_equity_usdt: float | None,
    elapsed_days: float,
    expectation_deviation_usdt: float | None,
    protection_trigger_count: int,
    abnormal_fill_count: int,
    strategy_health_checked: int,
) -> dict[str, Any]:
    inputs = source.get("profitabilityReviewInputs", {})
    if not isinstance(inputs, Mapping):
        raise ValueError("profitabilityReviewInputs must be a mapping")

    def bounded(
        value: Any,
        name: str,
        *,
        minimum: float = 0.0,
        maximum: float | None = None,
        strictly_positive: bool = False,
    ) -> tuple[float | None, str | None]:
        try:
            parsed = _number(
                value,
                name,
                positive=strictly_positive,
                nonnegative=not strictly_positive and minimum >= 0,
            )
        except ValueError as error:
            return None, str(error)
        if parsed < minimum or (
            maximum is not None and parsed > maximum + 1e-12
        ):
            if maximum is None:
                return parsed, f"{name} must be >= {minimum:g}"
            return parsed, f"{minimum:g} <= {name} <= {maximum:g}"
        return parsed, None

    def display_number(value: float | None) -> float | None:
        return None if value is None else float(value)

    def unavailable(
        reason: str,
        *,
        missing_fields: Sequence[str] = (),
        invalid_fields: Sequence[str] = (),
        validation_errors: Sequence[str] = (),
        evidence_ref: str | None = None,
        **values: Any,
    ) -> dict[str, Any]:
        status = (
            "invalid"
            if invalid_fields or validation_errors
            else "missing"
        )
        return {
            "available": False,
            "status": status,
            "evidenceRef": evidence_ref,
            "missingFields": list(dict.fromkeys(missing_fields)),
            "invalidFields": list(dict.fromkeys(invalid_fields)),
            "validationErrors": list(dict.fromkeys(validation_errors)),
            "reason": reason,
            **values,
        }

    equity_value = None
    if account_equity_usdt is not None:
        parsed_equity = _number(
            account_equity_usdt,
            "accountEquityUsdt",
            nonnegative=True,
        )
        equity_value = parsed_equity if parsed_equity > 0 else None
    gross_pnl_value = _number(gross_pnl_usdt, "gross_pnl_usdt")
    net_pnl_value = _number(net_pnl_usdt, "net_pnl_usdt")
    elapsed_value = _number(elapsed_days, "elapsed_days", positive=True)
    cost_bound = max(
        abs(gross_pnl_value),
        abs(net_pnl_value),
        equity_value or 0.0,
    )

    drawdown_raw = inputs.get("drawdown")
    if drawdown_raw is None:
        drawdown = {
            **unavailable(
                "drawdown_inputs_missing",
                missing_fields=[
                    "maxDrawdownUsdt",
                    "maxDrawdownPct",
                    "evidenceRef",
                ],
            ),
            "maxDrawdownUsdt": None,
            "maxDrawdownPct": None,
            "equityBaseUsdt": None,
            "expectedPctAtBaseEquity": None,
        }
    elif not isinstance(drawdown_raw, Mapping):
        raise ValueError("profitabilityReviewInputs.drawdown must be a mapping")
    else:
        missing = [
            key
            for key in ("maxDrawdownUsdt", "maxDrawdownPct")
            if drawdown_raw.get(key) is None
        ]
        invalid_fields: list[str] = []
        validation_errors: list[str] = []
        usd_value = None
        pct_value = None
        if drawdown_raw.get("maxDrawdownUsdt") is not None:
            usd_value, error = bounded(
                drawdown_raw.get("maxDrawdownUsdt"),
                "drawdown.maxDrawdownUsdt",
                maximum=cost_bound,
            )
            if error:
                invalid_fields.append("maxDrawdownUsdt")
                validation_errors.append(error)
        if drawdown_raw.get("maxDrawdownPct") is not None:
            pct_value, error = bounded(
                drawdown_raw.get("maxDrawdownPct"),
                "drawdown.maxDrawdownPct",
                maximum=100.0,
            )
            if error:
                invalid_fields.append("maxDrawdownPct")
                validation_errors.append(error)
        evidence_ref = drawdown_raw.get("evidenceRef")
        if not isinstance(evidence_ref, str) or not evidence_ref.strip():
            missing.append("evidenceRef")
            evidence_ref = None
        else:
            evidence_ref = evidence_ref.strip()
        base_equity = equity_value
        raw_base = drawdown_raw.get("equityBaseUsdt")
        if raw_base is not None:
            base_equity, error = bounded(
                raw_base,
                "drawdown.equityBaseUsdt",
                strictly_positive=True,
                maximum=cost_bound,
            )
            if error:
                base_equity = None
                invalid_fields.append("equityBaseUsdt")
                validation_errors.append(error)
        expected_pct = None
        if usd_value is not None and pct_value is not None:
            if base_equity is None:
                missing.append("equityBaseUsdt")
            else:
                expected_pct = usd_value / base_equity * 100.0
                if not math.isclose(
                    pct_value,
                    expected_pct,
                    rel_tol=0.0,
                    abs_tol=0.01,
                ):
                    invalid_fields.append("maxDrawdownPct")
                    validation_errors.append(
                        "drawdown.maxDrawdownPct does not match "
                        "maxDrawdownUsdt / equityBaseUsdt"
                    )
        if missing or invalid_fields or validation_errors:
            drawdown = {
                **unavailable(
                    (
                        "drawdown_inputs_invalid"
                        if invalid_fields or validation_errors
                        else "drawdown_inputs_incomplete"
                    ),
                    missing_fields=missing,
                    invalid_fields=invalid_fields,
                    validation_errors=validation_errors,
                    evidence_ref=evidence_ref,
                ),
                "maxDrawdownUsdt": display_number(usd_value),
                "maxDrawdownPct": display_number(pct_value),
                "equityBaseUsdt": display_number(base_equity),
                "expectedPctAtBaseEquity": display_number(expected_pct),
            }
        else:
            drawdown = {
                "available": True,
                "status": "available",
                "maxDrawdownUsdt": float(usd_value),
                "maxDrawdownPct": float(pct_value),
                "equityBaseUsdt": float(base_equity),
                "expectedPctAtBaseEquity": float(expected_pct),
                "evidenceRef": evidence_ref,
                "missingFields": [],
                "invalidFields": [],
                "validationErrors": [],
                "reason": None,
            }

    capital_raw = inputs.get("capitalOpportunity")
    if capital_raw is None:
        capital = {
            **unavailable(
                "capital_opportunity_missing",
                missing_fields=["annualRate", "costUsdt", "evidenceRef"],
            ),
            "annualRate": None,
            "costUsdt": None,
            "capitalBaseUsdt": None,
            "rateDerivedMaxCostUsdt": None,
        }
    elif not isinstance(capital_raw, Mapping):
        raise ValueError("profitabilityReviewInputs.capitalOpportunity must be a mapping")
    else:
        missing = [
            key
            for key in ("annualRate", "costUsdt")
            if capital_raw.get(key) is None
        ]
        invalid_fields = []
        validation_errors = []
        annual_value = None
        cost_value = None
        if capital_raw.get("annualRate") is not None:
            annual_value, error = bounded(
                capital_raw.get("annualRate"),
                "capitalOpportunity.annualRate",
                maximum=1.0,
            )
            if error:
                invalid_fields.append("annualRate")
                validation_errors.append(error)
        if capital_raw.get("costUsdt") is not None:
            cost_value, error = bounded(
                capital_raw.get("costUsdt"),
                "capitalOpportunity.costUsdt",
                maximum=cost_bound,
            )
            if error:
                invalid_fields.append("costUsdt")
                validation_errors.append(error)
        evidence_ref = capital_raw.get("evidenceRef")
        if not isinstance(evidence_ref, str) or not evidence_ref.strip():
            missing.append("evidenceRef")
            evidence_ref = None
        else:
            evidence_ref = evidence_ref.strip()
        capital_base = equity_value
        raw_base = capital_raw.get("capitalUsdt")
        if raw_base is not None:
            capital_base, error = bounded(
                raw_base,
                "capitalOpportunity.capitalUsdt",
                strictly_positive=True,
                maximum=max(cost_bound, 1.0),
            )
            if error:
                capital_base = None
                invalid_fields.append("capitalUsdt")
                validation_errors.append(error)
        rate_cap = None
        if annual_value is not None and capital_base is not None:
            rate_cap = capital_base * annual_value * elapsed_value / 365.0
            if cost_value is not None and cost_value > rate_cap + 1e-9:
                invalid_fields.append("costUsdt")
                validation_errors.append(
                    "capitalOpportunity.costUsdt exceeds the "
                    "annualRate-based opportunity ceiling"
                )
        elif (
            annual_value is not None
            and cost_value is not None
            and capital_base is None
        ):
            missing.append("capitalUsdt")
        if missing or invalid_fields or validation_errors:
            capital = {
                **unavailable(
                    (
                        "capital_opportunity_invalid"
                        if invalid_fields or validation_errors
                        else "capital_opportunity_incomplete"
                    ),
                    missing_fields=missing,
                    invalid_fields=invalid_fields,
                    validation_errors=validation_errors,
                    evidence_ref=evidence_ref,
                ),
                "annualRate": display_number(annual_value),
                "costUsdt": display_number(cost_value),
                "capitalBaseUsdt": display_number(capital_base),
                "rateDerivedMaxCostUsdt": display_number(rate_cap),
            }
        else:
            capital = {
                "available": True,
                "status": "available",
                "annualRate": float(annual_value),
                "costUsdt": float(cost_value),
                "capitalBaseUsdt": float(capital_base),
                "rateDerivedMaxCostUsdt": float(rate_cap),
                "evidenceRef": evidence_ref,
                "missingFields": [],
                "invalidFields": [],
                "validationErrors": [],
                "reason": None,
            }

    oos_raw = inputs.get("outOfSample")
    if oos_raw is None:
        out_of_sample = {
            **unavailable(
                "independent_oos_missing",
                missing_fields=[
                    "available",
                    "independent",
                    "netPnlUsdt",
                    "capitalUsdt",
                    "elapsedDays",
                    "evidenceRef",
                ],
            ),
            "independent": False,
            "netPnlUsdt": None,
            "capitalUsdt": None,
            "elapsedDays": None,
            "maxAbsNetPnlUsdt": None,
            "annualizedReturnRate": None,
            "annualizedAbsReturnRate": None,
            "withinPlausibilityBounds": None,
            "plausibilityBoundFormula": (
                "capitalUsdt * 10 * elapsedDays / 365"
            ),
        }
    elif not isinstance(oos_raw, Mapping):
        raise ValueError("profitabilityReviewInputs.outOfSample must be a mapping")
    else:
        missing = []
        invalid_fields = []
        validation_errors = []
        if oos_raw.get("available") is not True:
            missing.append("available")
        if oos_raw.get("independent") is not True:
            missing.append("independent")
        raw_net_value = oos_raw.get("netPnlUsdt")
        net_value = None
        if raw_net_value is None:
            missing.append("netPnlUsdt")
        else:
            try:
                net_value = _number(raw_net_value, "outOfSample.netPnlUsdt")
            except ValueError as error:
                validation_errors.append(str(error))
                invalid_fields.append("netPnlUsdt")
        raw_capital = oos_raw.get("capitalUsdt")
        capital_value = None
        if raw_capital is None:
            missing.append("capitalUsdt")
        else:
            capital_value, error = bounded(
                raw_capital,
                "outOfSample.capitalUsdt",
                strictly_positive=True,
                maximum=OOS_MAX_CAPITAL_USDT,
            )
            if error:
                invalid_fields.append("capitalUsdt")
                validation_errors.append(error)
        raw_elapsed = oos_raw.get("elapsedDays")
        elapsed_field = "elapsedDays"
        if raw_elapsed is None and oos_raw.get("periodDays") is not None:
            raw_elapsed = oos_raw.get("periodDays")
            elapsed_field = "periodDays"
        elapsed_oos_value = None
        if raw_elapsed is None:
            missing.append("elapsedDays")
        else:
            elapsed_oos_value, error = bounded(
                raw_elapsed,
                f"outOfSample.{elapsed_field}",
                strictly_positive=True,
                maximum=OOS_MAX_ELAPSED_DAYS,
            )
            if error:
                invalid_fields.append("elapsedDays")
                validation_errors.append(error)
        plausibility_bound = None
        annualized_return = None
        if capital_value is not None and elapsed_oos_value is not None:
            plausibility_bound = (
                capital_value
                * OOS_MAX_ANNUALIZED_RETURN
                * elapsed_oos_value
                / 365.0
            )
            if net_value is not None:
                annualized_return = (
                    net_value / capital_value * 365.0 / elapsed_oos_value
                )
                if abs(net_value) > plausibility_bound + 1e-9:
                    invalid_fields.append("netPnlUsdt")
                    validation_errors.append(
                        "outOfSample.netPnlUsdt exceeds the "
                        "capital/period plausibility bound"
                    )
        evidence_ref = oos_raw.get("evidenceRef")
        if not isinstance(evidence_ref, str) or not evidence_ref.strip():
            missing.append("evidenceRef")
            evidence_ref = None
        else:
            evidence_ref = evidence_ref.strip()
        bounds_missing = any(
            field in missing for field in ("capitalUsdt", "elapsedDays")
        )
        bounds_valid = (
            capital_value is not None
            and elapsed_oos_value is not None
            and "capitalUsdt" not in invalid_fields
            and "elapsedDays" not in invalid_fields
        )
        within_bounds = (
            bounds_valid
            and net_value is not None
            and plausibility_bound is not None
            and abs(net_value) <= plausibility_bound + 1e-9
            and "netPnlUsdt" not in invalid_fields
        )
        oos_diagnostics = {
            "capitalUsdt": display_number(capital_value),
            "elapsedDays": display_number(elapsed_oos_value),
            "maxAbsNetPnlUsdt": display_number(plausibility_bound),
            "annualizedReturnRate": display_number(annualized_return),
            "annualizedAbsReturnRate": (
                display_number(abs(annualized_return))
                if annualized_return is not None
                else None
            ),
            "withinPlausibilityBounds": (
                within_bounds
                if plausibility_bound is not None and net_value is not None
                else None
            ),
            "plausibilityBoundFormula": (
                "capitalUsdt * 10 * elapsedDays / 365"
            ),
        }
        if missing or invalid_fields or validation_errors:
            if invalid_fields or validation_errors:
                oos_reason = "independent_oos_plausibility_or_bounds_invalid"
            elif bounds_missing:
                oos_reason = "independent_oos_bounds_missing"
            else:
                oos_reason = "independent_oos_incomplete"
            out_of_sample = {
                **unavailable(
                    oos_reason,
                    missing_fields=missing,
                    invalid_fields=invalid_fields,
                    validation_errors=validation_errors,
                    evidence_ref=evidence_ref,
                ),
                "independent": oos_raw.get("independent") is True,
                "netPnlUsdt": display_number(net_value),
                **oos_diagnostics,
            }
        else:
            out_of_sample = {
                "available": True,
                "status": "available",
                "independent": True,
                "netPnlUsdt": float(net_value),
                "evidenceRef": evidence_ref,
                "missingFields": [],
                "invalidFields": [],
                "validationErrors": [],
                "reason": None,
                **oos_diagnostics,
            }

    concentration_raw = inputs.get("concentration")
    if concentration_raw is None:
        concentration = {
            **unavailable(
                "concentration_inputs_missing",
                missing_fields=[
                    "maxProductRiskFraction",
                    "maxTradePnlShare",
                    "evidenceRef",
                ],
            ),
            "maxProductRiskFraction": None,
            "maxTradePnlShare": None,
        }
    elif not isinstance(concentration_raw, Mapping):
        raise ValueError("profitabilityReviewInputs.concentration must be a mapping")
    else:
        missing = [
            key
            for key in ("maxProductRiskFraction", "maxTradePnlShare")
            if concentration_raw.get(key) is None
        ]
        invalid_fields = []
        validation_errors = []
        concentration_values: dict[str, float | None] = {}
        for key in ("maxProductRiskFraction", "maxTradePnlShare"):
            if concentration_raw.get(key) is not None:
                value, error = bounded(
                    concentration_raw.get(key),
                    f"concentration.{key}",
                    maximum=1.0,
                )
                concentration_values[key] = value
                if error:
                    invalid_fields.append(key)
                    validation_errors.append(error)
            else:
                concentration_values[key] = None
        evidence_ref = concentration_raw.get("evidenceRef")
        if not isinstance(evidence_ref, str) or not evidence_ref.strip():
            missing.append("evidenceRef")
            evidence_ref = None
        else:
            evidence_ref = evidence_ref.strip()
        if missing or invalid_fields or validation_errors:
            concentration = {
                **unavailable(
                    (
                        "concentration_inputs_invalid"
                        if invalid_fields or validation_errors
                        else "concentration_inputs_incomplete"
                    ),
                    missing_fields=missing,
                    invalid_fields=invalid_fields,
                    validation_errors=validation_errors,
                    evidence_ref=evidence_ref,
                ),
                "maxProductRiskFraction": display_number(
                    concentration_values["maxProductRiskFraction"]
                ),
                "maxTradePnlShare": display_number(
                    concentration_values["maxTradePnlShare"]
                ),
            }
        else:
            concentration = {
                "available": True,
                "status": "available",
                "maxProductRiskFraction": float(
                    concentration_values["maxProductRiskFraction"]
                ),
                "maxTradePnlShare": float(
                    concentration_values["maxTradePnlShare"]
                ),
                "evidenceRef": evidence_ref,
                "missingFields": [],
                "invalidFields": [],
                "validationErrors": [],
                "reason": None,
            }

    operating_cost = inputs.get("operatingCostUsd")
    missing_cost_fields: list[str] = []
    invalid_cost_fields: list[str] = []
    cost_validation_errors: list[str] = []
    if not capital["available"]:
        missing_cost_fields.append("capitalOpportunityUsdt")
        invalid_cost_fields.extend(
            f"capitalOpportunity.{field}"
            for field in capital.get("invalidFields", ())
        )
        cost_validation_errors.extend(capital.get("validationErrors", ()))
    if operating_cost is None:
        missing_cost_fields.append("operatingCostUsd")
    else:
        operating_cost, error = bounded(
            operating_cost,
            "profitabilityReviewInputs.operatingCostUsd",
            maximum=cost_bound,
        )
        if error:
            invalid_cost_fields.append("operatingCostUsd")
            cost_validation_errors.append(error)
            operating_cost = display_number(operating_cost)
    capital_cost = capital["costUsdt"] if capital["available"] else None
    trading_costs = {
        "feesUsdt": fees_usdt,
        "fundingNetUsdt": funding_usdt,
        "executionDeviationUsdt": execution_deviation_usdt,
    }
    for field, value in trading_costs.items():
        parsed_cost = _number(value, field)
        if abs(parsed_cost) > cost_bound + 1e-9:
            invalid_cost_fields.append(field)
            cost_validation_errors.append(
                f"{field} exceeds the report capital/PnL evidence ceiling"
            )
    full_costs_complete = not (
        missing_cost_fields or invalid_cost_fields or cost_validation_errors
    )
    net_total_cost = None
    net_after_full_costs = None
    if full_costs_complete:
        net_total_cost = (
            fees_usdt
            - funding_usdt
            + execution_deviation_usdt
            + float(capital_cost)
            + float(operating_cost)
        )
        if abs(net_total_cost) > cost_bound + 1e-9:
            invalid_cost_fields.append("netTotalCostUsdt")
            cost_validation_errors.append(
                "netTotalCostUsdt exceeds the report capital/PnL evidence ceiling"
            )
            full_costs_complete = False
        else:
            net_after_full_costs = gross_pnl_value - net_total_cost
    full_costs = {
        "feesUsdt": fees_usdt,
        "fundingNetUsdt": funding_usdt,
        "executionDeviationUsdt": execution_deviation_usdt,
        "capitalOpportunityUsdt": capital_cost,
        "operatingCostUsd": operating_cost,
        "capitalBaseUsdt": display_number(
            capital.get("capitalBaseUsdt")
            if capital.get("capitalBaseUsdt") is not None
            else equity_value
        ),
        "costBoundUsdt": cost_bound,
        "complete": full_costs_complete,
        "missingFields": list(dict.fromkeys(missing_cost_fields)),
        "invalidFields": list(dict.fromkeys(invalid_cost_fields)),
        "validationErrors": list(dict.fromkeys(cost_validation_errors)),
        "netTotalCostUsdt": net_total_cost,
        "netAfterFullCostsUsdt": net_after_full_costs,
        "formula": "fees - netFunding + executionDeviation + capitalOpportunity + operatingCost",
        "netAfterFullCostsFormula": "grossPnl - netTotalCost",
        "costsBoundedByCapitalAndPnl": full_costs_complete,
    }
    components = {
        "drawdown": drawdown["available"],
        "fullCosts": full_costs["complete"],
        "capitalOpportunity": capital["available"],
        "outOfSample": out_of_sample["available"],
        "concentration": concentration["available"],
    }
    missing_components = [key for key, available in components.items() if not available]
    validation_errors = []
    for component in (
        drawdown,
        capital,
        out_of_sample,
        concentration,
        full_costs,
    ):
        validation_errors.extend(component.get("validationErrors", ()))
    review_complete = not missing_components
    return {
        "reviewComplete": review_complete,
        "allComponentsAvailable": review_complete,
        "profitabilityClaimed": False,
        "components": components,
        "missingComponents": missing_components,
        "validationErrors": list(dict.fromkeys(validation_errors)),
        "drawdown": drawdown,
        "fullCosts": full_costs,
        "capitalOpportunity": capital,
        "outOfSample": out_of_sample,
        "concentration": concentration,
        "elapsedDays": elapsed_value,
        "accountEquityBasisUsdt": display_number(equity_value),
        "costBoundUsdt": cost_bound,
        "grossPnlUsdt": gross_pnl_value,
        "netPnlUsdt": net_pnl_usdt,
        "expectationDeviationUsdt": expectation_deviation_usdt,
        "protectionTriggerCount": protection_trigger_count,
        "abnormalFillCount": abnormal_fill_count,
        "strategyHealthChecked": strategy_health_checked,
        "reason": "offline_operating_report_cannot_claim_future_profitability",
    }


def build_operating_report(
    kind: str | ReportKind,
    run_at: Any,
    source: Mapping[str, Any],
) -> dict[str, Any]:
    if not isinstance(source, Mapping):
        raise ValueError("operating report source must be a mapping")
    window = report_window(run_at, kind)
    raw_trades = list(source.get("trades", ()))
    cohort = validate_income_trade_cohort(raw_trades) if raw_trades else None
    if cohort is not None and not cohort["ok"]:
        raise ValueError("operating report trade cohort rejected: " + ", ".join(cohort["blockers"]))
    trades_all = [
        _normalized_income_trade(item, to_utc(run_at))
        for item in raw_trades
    ]
    trade_ids = [trade["tradeId"] for trade in trades_all]
    if len(trade_ids) != len(set(trade_ids)):
        raise ValueError("operating report tradeIds must be unique")
    coverage_complete = source.get("coverageComplete") is True
    trades = [
        trade
        for trade in trades_all
        if window.start_millis <= int(round(trade["_closedMoment"].timestamp() * 1000)) < window.end_millis
    ]
    trades.sort(key=lambda item: (item["_closedMoment"], item["tradeId"]))
    fees = math.fsum(trade["feesUsdt"] for trade in trades)
    funding = math.fsum(trade["fundingUsdt"] for trade in trades)
    execution_deviation = math.fsum(trade["executionDeviationUsdt"] for trade in trades)
    gross_pnl = math.fsum(trade["grossPnlUsdt"] for trade in trades)
    net_pnl = math.fsum(trade["netPnlUsdt"] for trade in trades)
    expected_values = [
        trade["expectedNetPnlUsdt"]
        for trade in trades
        if trade["expectedNetPnlUsdt"] is not None
    ]
    expectation_known = len(expected_values) == len(trades)
    expectation_deviation = (
        math.fsum(
            trade["netPnlUsdt"] - trade["expectedNetPnlUsdt"]
            for trade in trades
            if trade["expectedNetPnlUsdt"] is not None
        )
        if expected_values
        else None
    )
    best = max(trades, key=lambda item: (item["netPnlUsdt"], item["tradeId"]), default=None)
    worst = min(trades, key=lambda item: (item["netPnlUsdt"], item["tradeId"]), default=None)
    abnormal = [
        {
            "tradeId": item["tradeId"],
            "reason": item.get("abnormalReason") or "abnormal_fill_flag",
            "closedAtUtc": item["closedAtUtc"],
        }
        for item in trades
        if item.get("abnormalFill") is True or item.get("abnormalReason")
    ]
    flows = _period_items(source.get("capitalFlows", ()), window)
    net_flows = math.fsum(
        _number(item.get("amountUsdt"), "capitalFlow.amountUsdt")
        for item in flows
    )
    start_equity = source.get("accountStartEquityUsdt")
    end_equity = source.get("accountEndEquityUsdt")
    if start_equity is not None:
        start_equity = _number(start_equity, "accountStartEquityUsdt")
    if end_equity is not None:
        end_equity = _number(end_equity, "accountEndEquityUsdt")
    positive_equities = [
        value
        for value in (start_equity, end_equity)
        if value is not None and value > 0
    ]
    account_equity_basis = max(positive_equities) if positive_equities else None
    capital_change = (
        end_equity - start_equity
        if start_equity is not None and end_equity is not None
        else None
    )
    residual = (
        capital_change - (net_pnl + net_flows)
        if capital_change is not None
        else None
    )
    complete = bool(
        start_equity is not None
        and end_equity is not None
        and coverage_complete
    )
    decisions = _period_items(source.get("decisions", ()), window)
    no_trade_reason = None
    no_trade_reason_known = False
    if not trades:
        explicit = source.get("noTradeReason")
        if isinstance(explicit, str) and explicit.strip():
            no_trade_reason = explicit.strip()
            no_trade_reason_known = True
        else:
            reasons = [
                _text(item.get("reason"), "decision.reason")
                for item in decisions
                if item.get("decision") in {"wait", "reject"}
            ]
            if reasons:
                counts: dict[str, int] = {}
                for reason in reasons:
                    counts[reason] = counts.get(reason, 0) + 1
                no_trade_reason = "; ".join(
                    f"{reason} x{counts[reason]}" for reason in sorted(counts)
                )
                no_trade_reason_known = True
            else:
                no_trade_reason = "unknown_no_trade_reason"
    protection = _period_items(source.get("protectionEvents", ()), window)
    new_factors = _period_items(source.get("newFactors", ()), window)
    failed_experiments = _period_items(source.get("failedExperiments", ()), window)
    strategy_health = _period_items(source.get("strategyHealth", ()), window)
    follow_up = _period_items(source.get("followUpTasks", ()), window)
    core = {
        "reportType": window.kind,
        "window": window,
        "accountId": None if cohort is None else cohort["accountId"],
        "environment": None if cohort is None else cohort["environment"],
        "tradeCohort": cohort,
        "coverageComplete": coverage_complete,
        "complete": complete,
        "tradeCount": len(trades),
        "netPnlUsdt": net_pnl,
        "feesUsdt": fees,
        "fundingUsdt": funding,
        "executionDeviationUsdt": execution_deviation,
        "capitalChangeUsdt": capital_change,
        "accountReconciliationResidualUsdt": residual,
        "accountReconciled": residual is not None and math.isclose(residual, 0.0, rel_tol=0.0, abs_tol=1e-9),
        "bestTrade": _trade_summary(best),
        "worstTrade": _trade_summary(worst),
        "expectationDeviationUsdt": expectation_deviation,
        "expectationCoverageKnown": expectation_known and bool(trades),
        "abnormalFills": abnormal,
        "protectionTriggers": protection,
        "newFactors": new_factors,
        "failedExperiments": failed_experiments,
        "strategyHealth": strategy_health,
        "followUpTasks": follow_up,
        "noTradeReason": no_trade_reason,
        "noTradeReasonKnown": no_trade_reason_known,
    }
    profitability_review = None
    if window.kind == "weekly":
        profitability_review = _weekly_profitability_review(
            source,
            fees_usdt=fees,
            funding_usdt=funding,
            execution_deviation_usdt=execution_deviation,
            gross_pnl_usdt=gross_pnl,
            net_pnl_usdt=net_pnl,
            account_equity_usdt=account_equity_basis,
            elapsed_days=(window.end_millis - window.start_millis)
            / (24.0 * 60.0 * 60.0 * 1000.0),
            expectation_deviation_usdt=expectation_deviation,
            protection_trigger_count=len(protection),
            abnormal_fill_count=len(abnormal),
            strategy_health_checked=len(strategy_health),
        )
    program_digest = digest_value(
        core
        if profitability_review is None
        else {**core, "profitabilityReview": profitability_review}
    )
    result = {
        "reportId": digest_value({"programDigest": program_digest}),
        "programStatsDigest": program_digest,
        "scheduled": window.on_schedule,
        "aiSupplement": {
            "used": False,
            "provider": None,
            "estimatedCostUsd": 0.0,
            "reason": "offline_ai_calls_disabled",
        },
        "provenance": "deterministic_offline_report_fixture",
        **canonical_value(core),
    }
    if profitability_review is not None:
        result["profitabilityReview"] = profitability_review
    return result


class NotificationSeverity(str, Enum):
    EMERGENCY = "emergency"
    IMPORTANT = "important"
    NORMAL = "normal"


SEVERITY_RANK = {
    NotificationSeverity.NORMAL: 1,
    NotificationSeverity.IMPORTANT: 2,
    NotificationSeverity.EMERGENCY: 3,
}

NOTIFICATION_KIND_SEVERITY = {
    "leverage_mismatch": NotificationSeverity.EMERGENCY,
    "reconciliation_anomaly": NotificationSeverity.EMERGENCY,
    "market_disconnect": NotificationSeverity.EMERGENCY,
    "drawdown_circuit": NotificationSeverity.EMERGENCY,
    "insufficient_margin": NotificationSeverity.EMERGENCY,
    "position_opened": NotificationSeverity.IMPORTANT,
    "position_closed": NotificationSeverity.IMPORTANT,
    "take_profit_hit": NotificationSeverity.IMPORTANT,
    "stop_loss_hit": NotificationSeverity.IMPORTANT,
    "strategy_paused": NotificationSeverity.IMPORTANT,
    "candidate_validated": NotificationSeverity.NORMAL,
    "operating_report_ready": NotificationSeverity.NORMAL,
}

DEFAULT_NOTIFICATION_CHANNELS = {
    "inApp": True,
    "email": False,
    "wecom": False,
    "dingTalk": False,
}

SENSITIVE_FIELD_NAMES = {
    "account",
    "accountid",
    "apikey",
    "email",
    "passphrase",
    "phone",
    "secret",
    "secretkey",
    "token",
    "username",
}


def _redact_scalar(value: Any, secrets: tuple[str, ...]) -> Any:
    if isinstance(value, str):
        text = value
        for secret in secrets:
            if secret:
                text = text.replace(secret, "[redacted]")
        text = re.sub(
            r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}",
            "[redacted-email]",
            text,
        )
        text = re.sub(
            r"\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-5][0-9a-fA-F]{3}-"
            r"[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}\b",
            "[redacted-account]",
            text,
        )
        text = re.sub(
            r"(?<!\d)(?:\+?86[- ]?)?1[3-9]\d{9}(?!\d)",
            "[redacted-phone]",
            text,
        )
        text = re.sub(r"\bsk-[A-Za-z0-9_-]{8,}\b", "[redacted-secret]", text)
        return text
    return value


def redact_identifiers(value: Any, *, secrets: Sequence[str] = ()) -> Any:
    exact = tuple(sorted({item for item in secrets if isinstance(item, str) and item}, key=len, reverse=True))
    if isinstance(value, Mapping):
        result = {}
        for key, item in value.items():
            name = str(key)
            normalized = re.sub(r"[^a-z]", "", name.lower())
            if normalized in SENSITIVE_FIELD_NAMES:
                result[name] = "[redacted]"
            else:
                result[name] = redact_identifiers(item, secrets=exact)
        return result
    if isinstance(value, list):
        return [redact_identifiers(item, secrets=exact) for item in value]
    if isinstance(value, tuple):
        return tuple(redact_identifiers(item, secrets=exact) for item in value)
    return _redact_scalar(value, exact)


def _ordered_union(left: Sequence[str], right: Sequence[str]) -> list[str]:
    result = []
    for value in (*left, *right):
        if value not in result:
            result.append(value)
    return result


class NotificationCenter:
    def __init__(
        self,
        *,
        secrets: Sequence[str] = (),
        channels: Mapping[str, bool] | None = None,
        external_authorized: bool = False,
    ):
        supplied = dict(DEFAULT_NOTIFICATION_CHANNELS)
        if channels is not None:
            unknown = set(channels) - set(supplied)
            if unknown:
                raise ValueError("unknown notification channels: " + ", ".join(sorted(unknown)))
            for key, enabled in channels.items():
                if not isinstance(enabled, bool):
                    raise ValueError("notification channels must be boolean")
                supplied[key] = enabled
        if any(value for key, value in supplied.items() if key != "inApp") and not external_authorized:
            raise ValueError("external notification channels require separate authorization")
        self.channels = supplied
        self.external_authorized = bool(external_authorized)
        self._secrets = tuple(
            sorted({item for item in secrets if isinstance(item, str) and item}, key=len, reverse=True)
        )
        self._records: dict[str, dict[str, Any]] = {}
        self._order: list[str] = []
        self._active: dict[str, str] = {}
        self._recovery_by_key: dict[str, str] = {}
        self._resolved_count: dict[str, int] = {}

    def _base_key(self, kind: str, environment: str, scope: str, incident_key: str) -> tuple[str, str]:
        if kind not in NOTIFICATION_KIND_SEVERITY:
            raise ValueError(f"unknown notification kind: {kind}")
        environment_value = _environment(environment).value
        raw = {
            "kind": kind,
            "environment": environment_value,
            "scope": scope,
            "incidentKey": incident_key,
        }
        token = digest_value(raw)
        return f"notif:{token[:24]}", token

    def ingest(self, event: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(event, Mapping):
            raise ValueError("notification event must be a mapping")
        kind = _text(event.get("kind"), "kind")
        environment = _environment(event.get("environment"))
        scope = _text(event.get("scope"), "scope")
        incident_key = _text(event.get("incidentKey"), "incidentKey")
        summary = _text(event.get("summary"), "summary")
        occurred = to_utc(event.get("occurredAt"))
        severity = NOTIFICATION_KIND_SEVERITY.get(kind)
        if severity is None:
            raise ValueError(f"unknown notification kind: {kind}")
        if "severity" in event:
            override = event["severity"]
            override = NotificationSeverity(override) if not isinstance(override, NotificationSeverity) else override
            if SEVERITY_RANK[override] < SEVERITY_RANK[severity]:
                raise ValueError("notification severity cannot be downgraded")
            severity = override
        dedupe_key, token = self._base_key(kind, environment.value, scope, incident_key)
        redacted_summary = _redact_scalar(summary, self._secrets)
        raw_details = event.get("details", {})
        if not isinstance(raw_details, Mapping):
            raise ValueError("details must be a mapping")
        redacted_details = redact_identifiers(raw_details, secrets=self._secrets)
        requested_channels = event.get("channels", ["inApp"])
        if isinstance(requested_channels, str) or not isinstance(requested_channels, Sequence):
            raise ValueError("channels must be a list")
        requested = tuple(_text(item, "channel") for item in requested_channels)
        unknown_channels = set(requested) - set(DEFAULT_NOTIFICATION_CHANNELS)
        if unknown_channels:
            raise ValueError("unknown notification channels")
        allowed_channels = tuple(
            key
            for key in requested
            if key == "inApp" and self.channels["inApp"]
            or key != "inApp" and self.channels.get(key) and self.external_authorized
        )
        blocked_channels = tuple(key for key in requested if key not in allowed_channels)
        if dedupe_key in self._active:
            existing = self._records[self._active[dedupe_key]]
            previous_severity = NotificationSeverity(existing["severity"])
            effective_severity = (
                severity
                if SEVERITY_RANK[severity] >= SEVERITY_RANK[previous_severity]
                else previous_severity
            )
            escalated = SEVERITY_RANK[effective_severity] > SEVERITY_RANK[previous_severity]
            previous_first = to_utc(existing["firstSeenAt"])
            previous_last = to_utc(existing["lastSeenAt"])
            first_seen = min(previous_first, occurred)
            last_seen = max(previous_last, occurred)
            updates_content = occurred >= previous_last
            existing["occurrenceCount"] += 1
            arrival_sequence = existing["occurrenceCount"]
            existing["firstSeenAt"] = iso_utc(first_seen)
            existing["lastSeenAt"] = iso_utc(last_seen)
            existing["severity"] = effective_severity.value
            if escalated:
                existing["escalated"] = True
                history_at = max(occurred, previous_last)
                existing["severityHistory"].append(
                    {
                        "at": iso_utc(history_at),
                        "occurredAt": iso_utc(occurred),
                        "from": previous_severity.value,
                        "to": effective_severity.value,
                        "escalated": True,
                    }
                )
                existing["severityHistory"].sort(key=lambda item: item["at"])
            if updates_content:
                content_version = existing.get("contentVersion", 1) + 1
                content_update_reason = (
                    "newer_timestamp"
                    if occurred > previous_last
                    else "same_timestamp_arrival_order"
                )
                existing["contentVersion"] = content_version
                existing["contentUpdatedBySequence"] = arrival_sequence
                existing["contentUpdatedAt"] = iso_utc(occurred)
                existing["contentUpdateReason"] = content_update_reason
                existing["summary"] = redacted_summary
                existing["details"] = redacted_details
                existing.setdefault("contentHistory", []).append(
                    {
                        "version": content_version,
                        "arrivalSequence": arrival_sequence,
                        "occurredAt": iso_utc(occurred),
                        "updateReason": content_update_reason,
                        "summary": redacted_summary,
                        "details": redacted_details,
                    }
                )
            else:
                existing["ignoredOlderContentCount"] = (
                    existing.get("ignoredOlderContentCount", 0) + 1
                )
            existing["deliveredChannels"] = _ordered_union(
                existing["deliveredChannels"],
                allowed_channels,
            )
            existing["blockedExternalChannels"] = _ordered_union(
                existing["blockedExternalChannels"],
                blocked_channels,
            )
            existing["externalAuthorizationRequired"] = bool(
                existing["externalAuthorizationRequired"]
                or any(key != "inApp" for key in requested)
            )
            return {
                "created": False,
                "deduplicated": True,
                "active": True,
                "escalated": escalated,
                "record": canonical_value(existing),
            }
        epoch = self._resolved_count.get(dedupe_key, 0) + 1
        record_id = f"{dedupe_key}:epoch-{epoch}"
        record = {
            "id": record_id,
            "dedupeKey": dedupe_key,
            "incidentToken": token,
            "kind": kind,
            "severity": severity.value,
            "environment": environment.value,
            "scope": _redact_scalar(scope, self._secrets),
            "notificationType": "incident",
            "status": "open",
            "summary": redacted_summary,
            "details": redacted_details,
            "occurrenceCount": 1,
            "contentVersion": 1,
            "contentUpdatedBySequence": 1,
            "contentUpdatedAt": iso_utc(occurred),
            "contentUpdateReason": "initial",
            "ignoredOlderContentCount": 0,
            "contentHistory": [
                {
                    "version": 1,
                    "arrivalSequence": 1,
                    "occurredAt": iso_utc(occurred),
                    "updateReason": "initial",
                    "summary": redacted_summary,
                    "details": redacted_details,
                }
            ],
            "escalated": False,
            "severityHistory": [
                {
                    "at": iso_utc(occurred),
                    "from": None,
                    "to": severity.value,
                    "escalated": False,
                }
            ],
            "firstSeenAt": iso_utc(occurred),
            "lastSeenAt": iso_utc(occurred),
            "resolvedAt": None,
            "recoveryOf": None,
            "deliveredChannels": list(allowed_channels),
            "blockedExternalChannels": list(blocked_channels),
            "externalAuthorizationRequired": any(key != "inApp" for key in requested),
        }
        self._records[record_id] = record
        self._order.append(record_id)
        self._active[dedupe_key] = record_id
        return {
            "created": True,
            "deduplicated": False,
            "active": True,
            "escalated": False,
            "record": canonical_value(record),
        }

    def recover(
        self,
        *,
        kind: str,
        environment: str | TradingEnvironment,
        scope: str,
        incident_key: str,
        occurred_at: Any,
        summary: str | None = None,
    ) -> dict[str, Any]:
        dedupe_key, token = self._base_key(kind, _environment(environment).value, scope, incident_key)
        base_id = self._active.get(dedupe_key)
        if base_id is None:
            if dedupe_key in self._recovery_by_key:
                return {
                    "created": False,
                    "deduplicated": True,
                    "matched": True,
                    "record": canonical_value(self._records[self._recovery_by_key[dedupe_key]]),
                }
            return {
                "created": False,
                "deduplicated": False,
                "matched": False,
                "record": None,
            }
        recovered_at = to_utc(occurred_at)
        base = self._records[base_id]
        resolved_at = max(recovered_at, to_utc(base["lastSeenAt"]))
        base["status"] = "resolved"
        base["resolvedAt"] = iso_utc(resolved_at)
        del self._active[dedupe_key]
        self._resolved_count[dedupe_key] = self._resolved_count.get(dedupe_key, 0) + 1
        recovery_id = f"{dedupe_key}:recovery:{self._resolved_count[dedupe_key]}"
        recovery_summary = _redact_scalar(
            summary or f"已恢复：{base['summary']}",
            self._secrets,
        )
        recovery = {
            "id": recovery_id,
            "dedupeKey": dedupe_key,
            "incidentToken": token,
            "kind": f"{kind}:recovery",
            "severity": base["severity"],
            "environment": base["environment"],
            "scope": base["scope"],
            "notificationType": "recovery",
            "status": "resolved",
            "summary": recovery_summary,
            "details": {"resolvedIncident": base_id},
            "occurrenceCount": 1,
            "firstSeenAt": iso_utc(resolved_at),
            "lastSeenAt": iso_utc(resolved_at),
            "resolvedAt": iso_utc(resolved_at),
            "recoveryOf": base_id,
            "deliveredChannels": ["inApp"] if self.channels["inApp"] else [],
            "blockedExternalChannels": [],
            "externalAuthorizationRequired": False,
        }
        self._records[recovery_id] = recovery
        self._order.append(recovery_id)
        self._recovery_by_key[dedupe_key] = recovery_id
        return {
            "created": True,
            "deduplicated": False,
            "matched": True,
            "record": canonical_value(recovery),
        }

    def mark_read(self, record_id: str, at: Any) -> dict[str, Any]:
        if record_id not in self._records:
            raise ValueError("unknown notification record")
        record = self._records[record_id]
        if record.get("readAt") is None:
            record["readAt"] = iso_utc(at)
        return canonical_value(record)

    def snapshot(self) -> dict[str, Any]:
        records = [self._records[record_id] for record_id in self._order]
        counts = {severity.value: 0 for severity in NotificationSeverity}
        for record in records:
            counts[record["severity"]] += 1
        return {
            "channels": dict(self.channels),
            "externalAuthorizationRequired": True,
            "externalAuthorized": self.external_authorized,
            "records": canonical_value(records),
            "recordCount": len(records),
            "countsBySeverity": counts,
            "openIncidentCount": len(self._active),
        }


class RiskAction(str, Enum):
    PAUSE_OPEN = "pause_open"
    PAUSE_RESEARCH = "pause_research"
    CANCEL_UNFILLED_OPEN_ORDERS = "cancel_unfilled_open_orders"
    CLOSE_LONG_ONLY = "close_long_only"
    CLOSE_SHORT_ONLY = "close_short_only"
    CLOSE_PRODUCT = "close_product"
    CLOSE_ALL_STRATEGIES = "close_all_strategies"
    EMERGENCY_PROTECT = "emergency_protect"


@dataclass(frozen=True)
class RiskActionSpec:
    action: RiskAction
    title: str
    direction: str
    requires_product: bool
    closes_positions: bool
    cancels_opening_orders: bool
    stops_strategies: bool
    pauses_new_entries: bool
    pauses_research: bool
    emergency: bool
    reduce_only: bool


RISK_ACTION_SPECS = (
    RiskActionSpec(
        RiskAction.PAUSE_OPEN,
        "暂停开仓",
        "none",
        False,
        False,
        False,
        False,
        True,
        False,
        False,
        False,
    ),
    RiskActionSpec(
        RiskAction.PAUSE_RESEARCH,
        "暂停研究",
        "none",
        False,
        False,
        False,
        False,
        False,
        True,
        False,
        False,
    ),
    RiskActionSpec(
        RiskAction.CANCEL_UNFILLED_OPEN_ORDERS,
        "撤销未成交开仓挂单",
        "none",
        False,
        False,
        True,
        False,
        False,
        False,
        False,
        False,
    ),
    RiskActionSpec(
        RiskAction.CLOSE_LONG_ONLY,
        "只平多头",
        "long",
        False,
        True,
        True,
        False,
        False,
        False,
        False,
        True,
    ),
    RiskActionSpec(
        RiskAction.CLOSE_SHORT_ONLY,
        "只平空头",
        "short",
        False,
        True,
        True,
        False,
        False,
        False,
        False,
        True,
    ),
    RiskActionSpec(
        RiskAction.CLOSE_PRODUCT,
        "单产品平仓",
        "both",
        True,
        True,
        True,
        False,
        False,
        False,
        False,
        True,
    ),
    RiskActionSpec(
        RiskAction.CLOSE_ALL_STRATEGIES,
        "全部策略平仓",
        "both",
        False,
        True,
        True,
        True,
        False,
        False,
        False,
        True,
    ),
    RiskActionSpec(
        RiskAction.EMERGENCY_PROTECT,
        "紧急保护",
        "both",
        False,
        False,
        True,
        False,
        True,
        False,
        True,
        False,
    ),
)
RISK_SPEC_BY_ACTION = {spec.action: spec for spec in RISK_ACTION_SPECS}


@dataclass(frozen=True)
class RiskPosition:
    position_id: str
    environment: TradingEnvironment
    symbol: str
    side: str
    contracts: float
    average_price: float
    owner_type: str = "strategy"
    strategy_id: str | None = None

    def __post_init__(self):
        object.__setattr__(self, "environment", _environment(self.environment))


@dataclass(frozen=True)
class RiskOrder:
    order_id: str
    environment: TradingEnvironment
    symbol: str
    side: str
    purpose: str
    status: str
    quantity: float
    reduce_only: bool
    owner_type: str = "strategy"
    strategy_id: str | None = None
    filled_quantity: float = 0.0

    def __post_init__(self):
        object.__setattr__(self, "environment", _environment(self.environment))
        normalized_status = normalize_order_status(
            self.status,
            filled_quantity=self.filled_quantity,
            quantity=self.quantity,
        )
        if normalized_status is not None:
            object.__setattr__(self, "status", normalized_status)


def _risk_action(value: str | RiskAction) -> RiskAction:
    if isinstance(value, RiskAction):
        return value
    try:
        return RiskAction(value)
    except (TypeError, ValueError) as error:
        raise ValueError("unknown risk action") from error


def _coerce_position(item: RiskPosition | Mapping[str, Any]) -> RiskPosition:
    if isinstance(item, RiskPosition):
        raw = {
            "positionId": item.position_id,
            "environment": item.environment,
            "symbol": item.symbol,
            "side": item.side,
            "contracts": item.contracts,
            "averagePrice": item.average_price,
            "ownerType": item.owner_type,
            "strategyId": item.strategy_id,
        }
    elif isinstance(item, Mapping):
        raw = item
    else:
        raise ValueError("risk position must be RiskPosition or mapping")
    position = RiskPosition(
        position_id=_text(raw.get("positionId"), "positionId"),
        environment=_environment(raw.get("environment")),
        symbol=_text(raw.get("symbol"), "symbol"),
        side=_text(raw.get("side"), "side"),
        contracts=_number(raw.get("contracts"), "contracts", positive=True),
        average_price=_number(raw.get("averagePrice"), "averagePrice", positive=True),
        owner_type=_text(raw.get("ownerType", "manual"), "ownerType"),
        strategy_id=raw.get("strategyId"),
    )
    if position.side not in {"long", "short"}:
        raise ValueError("risk position side must be long or short")
    if position.owner_type not in {"strategy", "manual"}:
        raise ValueError("ownerType must be strategy or manual")
    if position.owner_type == "strategy":
        if position.strategy_id is None:
            raise ValueError("strategy-owned risk position requires strategyId")
        _text(position.strategy_id, "strategyId")
    elif position.strategy_id is not None:
        _text(position.strategy_id, "strategyId")
    return position


def _coerce_order(item: RiskOrder | Mapping[str, Any]) -> RiskOrder:
    if isinstance(item, RiskOrder):
        raw = {
            "orderId": item.order_id,
            "environment": item.environment,
            "symbol": item.symbol,
            "side": item.side,
            "purpose": item.purpose,
            "status": item.status,
            "quantity": item.quantity,
            "reduceOnly": item.reduce_only,
            "ownerType": item.owner_type,
            "strategyId": item.strategy_id,
            "filledQuantity": item.filled_quantity,
        }
    elif isinstance(item, Mapping):
        raw = item
    else:
        raise ValueError("risk order must be RiskOrder or mapping")
    if "reduceOnly" in raw and not isinstance(raw.get("reduceOnly"), bool):
        raise ValueError("reduceOnly must be boolean")
    raw_status = _text(raw.get("status"), "status")
    quantity = _number(raw.get("quantity"), "quantity", positive=True)
    filled_quantity = _number(
        raw.get("filledQuantity", 0.0),
        "filledQuantity",
        nonnegative=True,
    )
    normalized_status = normalize_order_status(
        raw_status,
        filled_quantity=filled_quantity,
        quantity=quantity,
    )
    order = RiskOrder(
        order_id=_text(raw.get("orderId"), "orderId"),
        environment=_environment(raw.get("environment")),
        symbol=_text(raw.get("symbol"), "symbol"),
        side=_text(raw.get("side"), "side"),
        purpose=_text(raw.get("purpose"), "purpose"),
        status=normalized_status or raw_status,
        quantity=quantity,
        reduce_only=raw.get("reduceOnly") is True,
        owner_type=_text(raw.get("ownerType", "manual"), "ownerType"),
        strategy_id=raw.get("strategyId"),
        filled_quantity=filled_quantity,
    )
    if order.side not in {"long", "short"}:
        raise ValueError("risk order side must be long or short")
    if order.purpose not in {"open", "increase", "protect", "close"}:
        raise ValueError("invalid risk order purpose")
    if order.owner_type not in {"strategy", "manual"}:
        raise ValueError("order ownerType must be strategy or manual")
    if order.owner_type == "strategy":
        if order.strategy_id is None:
            raise ValueError("strategy-owned risk order requires strategyId")
        _text(order.strategy_id, "strategyId")
    elif order.strategy_id is not None:
        _text(order.strategy_id, "strategyId")
    if order.filled_quantity > order.quantity:
        raise ValueError("filledQuantity cannot exceed quantity")
    return order


RISK_ORDER_STATUS_ALIASES = {
    "NOTTRADED": "NOTTRADED",
    "NOT_TRADED": "NOTTRADED",
    "OPEN": "NOTTRADED",
    "NEW": "NOTTRADED",
    "PARTTRADED": "PARTTRADED",
    "PART_TRADED": "PARTTRADED",
    "PARTIALLY_FILLED": "PARTTRADED",
    "PARTIAL": "PARTTRADED",
    "PARTIAL_FILL": "PARTTRADED",
    "SUBMITTING": "SUBMITTING",
    "SUBMITTED": "SUBMITTING",
    "ALLTRADED": "ALLTRADED",
    "ALL_TRADED": "ALLTRADED",
    "FILLED": "ALLTRADED",
    "CANCELLED": "CANCELLED",
    "CANCELED": "CANCELLED",
    "REJECTED": "REJECTED",
    "REJECT": "REJECTED",
}
RISK_OPEN_ORDER_STATUSES = {"NOTTRADED", "PARTTRADED", "SUBMITTING"}
RISK_TERMINAL_ORDER_STATUSES = {"ALLTRADED", "CANCELLED", "REJECTED"}
RISK_ORDER_STATUSES = RISK_OPEN_ORDER_STATUSES | RISK_TERMINAL_ORDER_STATUSES
RISK_CLOSE_ACTIONS = {
    RiskAction.CLOSE_LONG_ONLY,
    RiskAction.CLOSE_SHORT_ONLY,
    RiskAction.CLOSE_PRODUCT,
    RiskAction.CLOSE_ALL_STRATEGIES,
}


def normalize_order_status(
    value: Any,
    *,
    filled_quantity: Any | None = None,
    quantity: Any | None = None,
) -> str | None:
    if not isinstance(value, str) or not value.strip():
        return None
    key = re.sub(r"[^A-Z0-9]+", "_", value.strip().upper()).strip("_")
    normalized = RISK_ORDER_STATUS_ALIASES.get(key)
    if (
        normalized in RISK_OPEN_ORDER_STATUSES
        and filled_quantity is not None
        and quantity is not None
    ):
        filled = _number(
            filled_quantity,
            "filledQuantity",
            nonnegative=True,
        )
        total = _number(quantity, "quantity", positive=True)
        if math.isclose(filled, total, rel_tol=0.0, abs_tol=1e-9):
            return "ALLTRADED"
    return normalized


def _normalize_strategy_refs(
    strategy_ids: Sequence[Any],
    selected_environment: TradingEnvironment,
) -> tuple[tuple[str, ...], tuple[str, ...]]:
    if isinstance(strategy_ids, (str, bytes)) or not isinstance(strategy_ids, Sequence):
        raise ValueError("strategy_ids must be a sequence")
    included = set()
    excluded = set()
    for item in strategy_ids:
        if isinstance(item, Mapping):
            strategy_id = _text(item.get("strategyId"), "strategyId")
            strategy_environment = _environment(item.get("environment"))
        else:
            strategy_id = _text(item, "strategyId")
            strategy_environment = selected_environment
        if strategy_environment is selected_environment:
            included.add(strategy_id)
        else:
            excluded.add(strategy_id)
    return tuple(sorted(included)), tuple(sorted(excluded))


def risk_state_digest(
    environment: str | TradingEnvironment,
    positions: Sequence[RiskPosition | Mapping[str, Any]] = (),
    orders: Sequence[RiskOrder | Mapping[str, Any]] = (),
    *,
    strategy_ids: Sequence[Any] = (),
    new_entries_paused: bool = False,
    state_version: str = "offline-v1",
    account_id: str | None = None,
) -> str:
    selected_environment = _environment(environment)
    if not isinstance(new_entries_paused, bool):
        raise ValueError("new_entries_paused must be boolean")
    account_value = _text(account_id, "account_id") if account_id is not None else None
    normalized_positions = tuple(_coerce_position(item) for item in positions)
    normalized_orders = tuple(_coerce_order(item) for item in orders)
    position_ids = [item.position_id for item in normalized_positions]
    order_ids = [item.order_id for item in normalized_orders]
    if len(position_ids) != len(set(position_ids)):
        raise ValueError("risk position ids must be unique")
    if len(order_ids) != len(set(order_ids)):
        raise ValueError("risk order ids must be unique")
    included_strategies, excluded_strategies = _normalize_strategy_refs(
        strategy_ids,
        selected_environment,
    )
    environment_positions = [
        item for item in normalized_positions if item.environment is selected_environment
    ]
    environment_orders = [
        item for item in normalized_orders if item.environment is selected_environment
    ]
    payload = {
        "stateVersion": _text(state_version, "state_version"),
        "environment": selected_environment.value,
        "accountId": account_value,
        "positions": [
            canonical_value(item)
            for item in sorted(environment_positions, key=lambda row: row.position_id)
        ],
        "orders": [
            canonical_value(item)
            for item in sorted(environment_orders, key=lambda row: row.order_id)
        ],
        "strategyIds": list(included_strategies),
        "excludedStrategyIds": list(excluded_strategies),
        "newEntriesPaused": new_entries_paused,
    }
    return digest_value(payload)


def _timestamp_bounds(
    *,
    snapshot: Any,
    reconciliation: Any,
    selected_environment: TradingEnvironment,
    expected_state_digest: str,
    now: Any | None,
    max_snapshot_age_seconds: int,
    max_reconciliation_age_seconds: int,
    expected_account_id: str | None = None,
) -> tuple[list[str], dict[str, Any]]:
    errors: list[str] = []
    info: dict[str, Any] = {
        "snapshotId": None,
        "reconciliationId": None,
        "snapshotCapturedAt": None,
        "reconciliationCompletedAt": None,
        "snapshotExpiresAt": None,
        "newEntriesPaused": None,
        "accountId": None,
    }
    now_utc = None
    if now is None:
        errors.append("evaluation_timestamp_missing")
    else:
        try:
            now_utc = to_utc(now)
        except ValueError:
            errors.append("evaluation_timestamp_invalid")
    if isinstance(max_snapshot_age_seconds, bool) or not isinstance(max_snapshot_age_seconds, int) or max_snapshot_age_seconds <= 0:
        raise ValueError("max_snapshot_age_seconds must be a positive integer")
    if isinstance(max_reconciliation_age_seconds, bool) or not isinstance(max_reconciliation_age_seconds, int) or max_reconciliation_age_seconds <= 0:
        raise ValueError("max_reconciliation_age_seconds must be a positive integer")
    if not isinstance(snapshot, Mapping):
        errors.append("snapshot_missing")
    else:
        snapshot_account = snapshot.get("accountId")
        snapshot_account_value = None
        if isinstance(snapshot_account, str) and snapshot_account.strip():
            snapshot_account_value = snapshot_account.strip()
            info["accountId"] = snapshot_account_value
        else:
            errors.append("snapshot_account_id_missing")
        if (
            snapshot_account_value is not None
            and expected_account_id is not None
            and snapshot_account_value != expected_account_id
        ):
            errors.append("snapshot_account_mismatch")
        snapshot_id = snapshot.get("snapshotId")
        if isinstance(snapshot_id, str) and snapshot_id.strip():
            info["snapshotId"] = snapshot_id.strip()
        else:
            errors.append("snapshot_id_missing")
        try:
            snapshot_environment = _environment(snapshot.get("environment"))
        except ValueError:
            errors.append("snapshot_environment_invalid")
        else:
            if snapshot_environment is not selected_environment:
                errors.append("snapshot_environment_mismatch")
        required_booleans = (
            ("verified", "snapshot_not_verified"),
            ("connected", "snapshot_not_connected"),
            ("complete", "snapshot_incomplete"),
            ("positionsComplete", "snapshot_positions_incomplete"),
            ("ordersComplete", "snapshot_orders_incomplete"),
            ("strategiesComplete", "snapshot_strategies_incomplete"),
        )
        for field, reason in required_booleans:
            if snapshot.get(field) is not True:
                errors.append(reason)
        new_entries_paused = snapshot.get("newEntriesPaused")
        if not isinstance(new_entries_paused, bool):
            errors.append("snapshot_pause_state_missing")
        else:
            info["newEntriesPaused"] = new_entries_paused
        captured_utc = None
        if snapshot.get("capturedAt") is None:
            errors.append("snapshot_timestamp_missing")
        else:
            try:
                captured_utc = to_utc(snapshot.get("capturedAt"))
            except ValueError:
                errors.append("snapshot_timestamp_invalid")
            else:
                info["snapshotCapturedAt"] = iso_utc(captured_utc)
        expires_utc = None
        if snapshot.get("expiresAt") is not None:
            try:
                expires_utc = to_utc(snapshot.get("expiresAt"))
            except ValueError:
                errors.append("snapshot_expiry_invalid")
        if captured_utc is not None and now_utc is not None:
            age = (now_utc - captured_utc).total_seconds()
            if age < 0:
                errors.append("snapshot_timestamp_in_future")
            elif age > max_snapshot_age_seconds:
                errors.append("snapshot_stale")
            computed_expiry = captured_utc + dt.timedelta(seconds=max_snapshot_age_seconds)
            effective_expiry = (
                min(computed_expiry, expires_utc)
                if expires_utc is not None
                else computed_expiry
            )
            info["snapshotExpiresAt"] = iso_utc(effective_expiry)
            if now_utc > effective_expiry:
                errors.append("snapshot_expired")
        state_digest = snapshot.get("stateDigest")
        if not isinstance(state_digest, str) or not state_digest.strip():
            errors.append("snapshot_state_digest_missing")
        elif state_digest != expected_state_digest:
            errors.append("snapshot_state_mismatch")
    if not isinstance(reconciliation, Mapping):
        errors.append("reconciliation_missing")
    else:
        reconciliation_account = reconciliation.get("accountId")
        reconciliation_account_value = None
        if isinstance(reconciliation_account, str) and reconciliation_account.strip():
            reconciliation_account_value = reconciliation_account.strip()
            if info["accountId"] is None:
                info["accountId"] = reconciliation_account_value
        else:
            errors.append("reconciliation_account_id_missing")
        snapshot_account_value = (
            snapshot.get("accountId").strip()
            if isinstance(snapshot, Mapping)
            and isinstance(snapshot.get("accountId"), str)
            and snapshot.get("accountId").strip()
            else None
        )
        if (
            snapshot_account_value is not None
            and reconciliation_account_value is not None
            and snapshot_account_value != reconciliation_account_value
        ):
            errors.append("account_mismatch")
        if (
            reconciliation_account_value is not None
            and expected_account_id is not None
            and reconciliation_account_value != expected_account_id
        ):
            errors.append("reconciliation_account_mismatch")
        reconciliation_id = reconciliation.get("reconciliationId")
        if isinstance(reconciliation_id, str) and reconciliation_id.strip():
            info["reconciliationId"] = reconciliation_id.strip()
        else:
            errors.append("reconciliation_id_missing")
        try:
            reconciliation_environment = _environment(reconciliation.get("environment"))
        except ValueError:
            errors.append("reconciliation_environment_invalid")
        else:
            if reconciliation_environment is not selected_environment:
                errors.append("reconciliation_environment_mismatch")
        if reconciliation.get("verified") is not True:
            errors.append("reconciliation_not_verified")
        if reconciliation.get("complete") is not True:
            errors.append("reconciliation_incomplete")
        if reconciliation.get("completedAt") is None:
            errors.append("reconciliation_timestamp_missing")
        else:
            try:
                completed_utc = to_utc(reconciliation.get("completedAt"))
            except ValueError:
                errors.append("reconciliation_timestamp_invalid")
            else:
                info["reconciliationCompletedAt"] = iso_utc(completed_utc)
                if now_utc is not None:
                    age = (now_utc - completed_utc).total_seconds()
                    if age < 0:
                        errors.append("reconciliation_timestamp_in_future")
                    elif age > max_reconciliation_age_seconds:
                        errors.append("reconciliation_stale")
        state_digest = reconciliation.get("stateDigest")
        if not isinstance(state_digest, str) or not state_digest.strip():
            errors.append("reconciliation_state_digest_missing")
        elif state_digest != expected_state_digest:
            errors.append("reconciliation_state_mismatch")
    return list(dict.fromkeys(errors)), info


@dataclass(frozen=True)
class RiskControlPreview:
    preview_id: str
    idempotency_key: str
    action: RiskAction
    title: str
    environment: TradingEnvironment
    allowed: bool
    blockers: tuple[str, ...]
    direction: str
    scope: Mapping[str, Any]
    affected_strategy_ids: tuple[str, ...]
    positions_to_close: tuple[Mapping[str, Any], ...]
    orders_to_cancel: tuple[Mapping[str, Any], ...]
    strategies_to_stop: tuple[str, ...]
    manual_positions_excluded: tuple[str, ...]
    manual_orders_excluded: tuple[str, ...]
    planned_commands: tuple[Mapping[str, Any], ...]
    new_risk_allowed_after: bool
    manage_existing_allowed: bool
    research_paused: bool
    pause_new_entries: bool
    emergency_latch: bool
    cancellation_only: bool
    reduce_only_close_orders: bool
    confirmation_required: bool
    real_money_confirmation_required: bool
    executed: bool = False
    network_called: bool = False
    exchange_final_status: str = "NOT_SUBMITTED"
    state_digest: str = ""
    provenance: str = "offline_preview_only"
    snapshot_id: str = ""
    reconciliation_id: str = ""
    snapshot_captured_at: str = ""
    reconciliation_completed_at: str = ""
    snapshot_expires_at: str = ""
    snapshot_max_age_seconds: int = 0
    reconciliation_max_age_seconds: int = 0
    new_entries_paused_before: bool = False
    excluded_strategy_ids: tuple[str, ...] = ()
    unknown_order_statuses: tuple[Mapping[str, Any], ...] = ()
    account_id: str = ""


def preview_risk_action(
    action: str | RiskAction,
    environment: str | TradingEnvironment,
    positions: Sequence[RiskPosition | Mapping[str, Any]] = (),
    orders: Sequence[RiskOrder | Mapping[str, Any]] = (),
    *,
    strategy_ids: Sequence[Any] = (),
    product: str | None = None,
    controls_manual_positions: bool = False,
    operator_authorized: bool = True,
    state_version: str = "offline-v1",
    snapshot: Mapping[str, Any] | None = None,
    reconciliation: Mapping[str, Any] | None = None,
    now: Any | None = None,
    max_snapshot_age_seconds: int = 30,
    max_reconciliation_age_seconds: int = 60,
) -> RiskControlPreview:
    selected_action = _risk_action(action)
    spec = RISK_SPEC_BY_ACTION[selected_action]
    selected_environment = _environment(environment)
    normalized_positions = tuple(_coerce_position(item) for item in positions)
    normalized_orders = tuple(_coerce_order(item) for item in orders)
    position_ids = [item.position_id for item in normalized_positions]
    order_ids = [item.order_id for item in normalized_orders]
    if len(position_ids) != len(set(position_ids)):
        raise ValueError("risk position ids must be unique")
    if len(order_ids) != len(set(order_ids)):
        raise ValueError("risk order ids must be unique")
    included_strategy_ids, excluded_strategy_ids = _normalize_strategy_refs(
        strategy_ids,
        selected_environment,
    )
    product_value = _text(product, "product") if product is not None else None
    environment_positions = [
        item for item in normalized_positions if item.environment is selected_environment
    ]
    environment_orders = [
        item for item in normalized_orders if item.environment is selected_environment
    ]
    paused_value = (
        snapshot.get("newEntriesPaused")
        if isinstance(snapshot, Mapping) and isinstance(snapshot.get("newEntriesPaused"), bool)
        else False
    )
    snapshot_account_value = (
        snapshot.get("accountId").strip()
        if isinstance(snapshot, Mapping)
        and isinstance(snapshot.get("accountId"), str)
        and snapshot.get("accountId").strip()
        else None
    )
    state_digest = risk_state_digest(
        selected_environment,
        normalized_positions,
        normalized_orders,
        strategy_ids=strategy_ids,
        new_entries_paused=paused_value,
        state_version=state_version,
        account_id=snapshot_account_value,
    )
    proof_errors, proof_info = _timestamp_bounds(
        snapshot=snapshot,
        reconciliation=reconciliation,
        selected_environment=selected_environment,
        expected_state_digest=state_digest,
        now=now,
        max_snapshot_age_seconds=max_snapshot_age_seconds,
        max_reconciliation_age_seconds=max_reconciliation_age_seconds,
        expected_account_id=snapshot_account_value,
    )
    blockers = list(proof_errors)
    if not operator_authorized:
        blockers.append("operator_authorization_required")
    if spec.requires_product and not product_value:
        blockers.append("product_scope_required")
    if controls_manual_positions:
        blockers.append("manual_position_takeover_forbidden")
    unknown_order_statuses = []
    for item in environment_orders:
        if normalize_order_status(item.status) is None:
            unknown_order_statuses.append(
                {"orderId": item.order_id, "rawStatus": item.status}
            )
            blockers.append(f"unknown_order_status:{item.order_id}:{item.status}")
    manual_positions = [item for item in environment_positions if item.owner_type != "strategy"]
    manual_orders = [item for item in environment_orders if item.owner_type != "strategy"]

    def position_matches(item: RiskPosition) -> bool:
        if item.owner_type != "strategy":
            return False
        if spec.action is RiskAction.CLOSE_LONG_ONLY:
            return item.side == "long"
        if spec.action is RiskAction.CLOSE_SHORT_ONLY:
            return item.side == "short"
        if spec.action is RiskAction.CLOSE_PRODUCT:
            return product_value is not None and item.symbol == product_value
        if spec.action is RiskAction.CLOSE_ALL_STRATEGIES:
            return True
        return False

    def order_matches(item: RiskOrder) -> bool:
        normalized_status = normalize_order_status(item.status)
        if (
            item.owner_type != "strategy"
            or normalized_status not in RISK_OPEN_ORDER_STATUSES
        ):
            return False
        if item.purpose not in {"open", "increase"} or item.reduce_only:
            return False
        if spec.action in {
            RiskAction.CANCEL_UNFILLED_OPEN_ORDERS,
            RiskAction.EMERGENCY_PROTECT,
        }:
            return True
        if not spec.cancels_opening_orders:
            return False
        if spec.action is RiskAction.CLOSE_LONG_ONLY:
            return item.side == "long"
        if spec.action is RiskAction.CLOSE_SHORT_ONLY:
            return item.side == "short"
        if spec.action is RiskAction.CLOSE_PRODUCT:
            return product_value is not None and item.symbol == product_value
        if spec.action is RiskAction.CLOSE_ALL_STRATEGIES:
            return True
        return False

    matched_positions = (
        sorted(
            (item for item in environment_positions if position_matches(item)),
            key=lambda item: (item.symbol, item.side, item.position_id),
        )
        if spec.closes_positions
        else []
    )
    matched_orders = sorted(
        (item for item in environment_orders if order_matches(item)),
        key=lambda item: item.order_id,
    )
    if spec.action is RiskAction.CLOSE_ALL_STRATEGIES:
        affected_strategies = {
            item.strategy_id
            for item in (*environment_positions, *environment_orders)
            if item.owner_type == "strategy" and item.strategy_id
        }
        affected_strategies.update(included_strategy_ids)
    else:
        affected_strategies = {
            item.strategy_id
            for item in (*matched_positions, *matched_orders)
            if item.strategy_id
        }
    strategies_to_stop = (
        tuple(sorted(affected_strategies))
        if spec.stops_strategies
        else ()
    )
    commands: list[dict[str, Any]] = []
    for strategy_id in strategies_to_stop:
        commands.append(
            {
                "kind": "stop_strategy",
                "strategyId": strategy_id,
                "environment": selected_environment.value,
            }
        )
    if spec.pauses_new_entries:
        commands.append(
            {
                "kind": "pause_new_entries",
                "environment": selected_environment.value,
                "scope": "all",
                "manageExistingAllowed": True,
            }
        )
    if spec.pauses_research:
        commands.append(
            {
                "kind": "pause_research",
                "environment": selected_environment.value,
                "scope": "all",
            }
        )
    for order in matched_orders:
        commands.append(
            {
                "kind": "cancel_order",
                "orderId": order.order_id,
                "symbol": order.symbol,
                "side": order.side,
                "purpose": order.purpose,
                "remainingQuantity": order.quantity - order.filled_quantity,
                "quantity": order.quantity,
                "previewFilledQuantity": order.filled_quantity,
                "reduceOnly": False,
            }
        )
    for position in matched_positions:
        commands.append(
            {
                "kind": "close_position",
                "positionId": position.position_id,
                "strategyId": position.strategy_id,
                "symbol": position.symbol,
                "positionSide": position.side,
                "orderSide": "sell" if position.side == "long" else "buy",
                "quantity": position.contracts,
                "reduceOnly": True,
                "purpose": "close",
            }
        )
    request_payload = {
        "action": selected_action.value,
        "environment": selected_environment.value,
        "product": product_value,
        "controlsManualPositions": bool(controls_manual_positions),
        "operatorAuthorized": bool(operator_authorized),
        "stateDigest": state_digest,
    }
    preview_id = digest_value(request_payload)
    is_close = selected_action in RISK_CLOSE_ACTIONS
    is_real_money = bool(
        selected_environment is TradingEnvironment.REAL
        and selected_action is not RiskAction.PAUSE_RESEARCH
    )
    confirmation_required = bool(is_close or spec.emergency or spec.pauses_new_entries or is_real_money)
    allowed = not blockers
    new_entries_paused_before = proof_info["newEntriesPaused"] is True
    new_risk_allowed_after = bool(
        not new_entries_paused_before
        and not spec.pauses_new_entries
        and not spec.stops_strategies
    )
    return RiskControlPreview(
        preview_id=preview_id,
        idempotency_key=f"risk:{preview_id}",
        action=selected_action,
        title=spec.title,
        environment=selected_environment,
        allowed=allowed,
        blockers=tuple(blockers),
        direction=spec.direction,
        scope={
            "environment": selected_environment.value,
            "product": product_value,
            "strategies": list(strategies_to_stop),
            "allStrategies": selected_action is RiskAction.CLOSE_ALL_STRATEGIES,
            "excludedStrategyIds": list(excluded_strategy_ids),
        },
        affected_strategy_ids=tuple(sorted(affected_strategies)),
        positions_to_close=tuple(canonical_value(item) for item in matched_positions),
        orders_to_cancel=tuple(canonical_value(item) for item in matched_orders),
        strategies_to_stop=strategies_to_stop,
        manual_positions_excluded=tuple(sorted(item.position_id for item in manual_positions)),
        manual_orders_excluded=tuple(sorted(item.order_id for item in manual_orders)),
        planned_commands=tuple(commands),
        new_risk_allowed_after=new_risk_allowed_after,
        manage_existing_allowed=True,
        research_paused=spec.pauses_research,
        pause_new_entries=spec.pauses_new_entries,
        emergency_latch=spec.emergency,
        cancellation_only=selected_action is RiskAction.CANCEL_UNFILLED_OPEN_ORDERS,
        reduce_only_close_orders=is_close,
        confirmation_required=confirmation_required,
        real_money_confirmation_required=is_real_money,
        executed=False,
        network_called=False,
        exchange_final_status="NOT_SUBMITTED",
        state_digest=state_digest,
        snapshot_id=proof_info["snapshotId"] or "",
        reconciliation_id=proof_info["reconciliationId"] or "",
        snapshot_captured_at=proof_info["snapshotCapturedAt"] or "",
        reconciliation_completed_at=proof_info["reconciliationCompletedAt"] or "",
        snapshot_expires_at=proof_info["snapshotExpiresAt"] or "",
        snapshot_max_age_seconds=max_snapshot_age_seconds,
        reconciliation_max_age_seconds=max_reconciliation_age_seconds,
        new_entries_paused_before=new_entries_paused_before,
        excluded_strategy_ids=excluded_strategy_ids,
        unknown_order_statuses=tuple(unknown_order_statuses),
        account_id=proof_info["accountId"] or "",
    )


def _command_target_id(command: Mapping[str, Any]) -> str:
    kind = _text(command.get("kind"), "command.kind")
    if kind == "stop_strategy":
        return "strategy:" + _text(command.get("strategyId"), "command.strategyId")
    if kind == "cancel_order":
        return "order:" + _text(command.get("orderId"), "command.orderId")
    if kind == "close_position":
        return "position:" + _text(command.get("positionId"), "command.positionId")
    if kind in {"pause_new_entries", "pause_research"}:
        environment = _environment(command.get("environment")).value
        return f"control:{kind}:{environment}"
    raise ValueError(f"unknown risk command kind: {kind}")


def _unverified_evidence_result(
    authorization: "RiskAuthorization",
    reasons: Sequence[str],
    *,
    extra: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    result = {
        "status": "BLOCKED_UNVERIFIED_FINAL_EVIDENCE",
        "blocked": True,
        "newRiskAllowed": False,
        "manualReviewRequired": True,
        "automaticRetryAllowed": False,
        "manualRetryAllowed": False,
        "retryRequiresReconciliation": False,
        "executionPerformedByModel": False,
        "networkCalled": False,
        "authorizationId": authorization.authorization_id,
        "previewId": authorization.preview_id,
        "evidenceVerified": False,
        "reasons": list(dict.fromkeys(reasons)),
    }
    if extra:
        result.update(extra)
    return result


@dataclass(frozen=True)
class RiskAuthorization:
    authorization_id: str
    preview_id: str
    idempotency_key: str
    action: RiskAction
    environment: TradingEnvironment
    allowed: bool
    status: str
    reasons: tuple[str, ...]
    planned_commands: tuple[Mapping[str, Any], ...]
    reduce_only_close_orders: bool
    executed: bool = False
    network_called: bool = False
    provenance: str = "offline_confirmation_only"
    snapshot_id: str = ""
    reconciliation_id: str = ""
    confirmed_at_utc: str = ""
    new_risk_allowed_after: bool = False
    pause_new_entries: bool = False
    stops_strategies: bool = False
    target_ids: tuple[str, ...] = ()
    account_id: str = ""


def confirm_risk_action(
    preview: RiskControlPreview,
    *,
    confirmed: bool,
    scope_confirmed: bool,
    real_money_confirmed: bool = False,
    current_snapshot: Mapping[str, Any] | None = None,
    current_reconciliation: Mapping[str, Any] | None = None,
    now: Any | None = None,
    max_snapshot_age_seconds: int | None = None,
    max_reconciliation_age_seconds: int | None = None,
) -> RiskAuthorization:
    reasons = []
    if not preview.allowed:
        reasons.extend(preview.blockers or ("preview_blocked",))
    if not confirmed:
        reasons.append("confirmation_required")
    if not scope_confirmed:
        reasons.append("scope_confirmation_required")
    if preview.real_money_confirmation_required and not real_money_confirmed:
        reasons.append("real_money_confirmation_required")
    snapshot_age = (
        preview.snapshot_max_age_seconds
        if max_snapshot_age_seconds is None
        else max_snapshot_age_seconds
    )
    reconciliation_age = (
        preview.reconciliation_max_age_seconds
        if max_reconciliation_age_seconds is None
        else max_reconciliation_age_seconds
    )
    if (
        not preview.snapshot_id
        or not preview.reconciliation_id
        or not preview.account_id
        or not preview.snapshot_expires_at
        or snapshot_age <= 0
        or reconciliation_age <= 0
    ):
        reasons.append("preview_snapshot_proof_missing")
    now_utc = None
    if now is None:
        reasons.append("confirmation_timestamp_missing")
    else:
        try:
            now_utc = to_utc(now)
        except ValueError:
            reasons.append("confirmation_timestamp_invalid")
    preview_captured = None
    preview_expires = None
    try:
        if preview.snapshot_captured_at:
            preview_captured = to_utc(preview.snapshot_captured_at)
        if preview.snapshot_expires_at:
            preview_expires = to_utc(preview.snapshot_expires_at)
    except ValueError:
        reasons.append("preview_snapshot_timestamp_invalid")
    if now_utc is not None and preview_expires is not None and now_utc > preview_expires:
        reasons.append("preview_expired")
    if now_utc is not None and preview_captured is not None and now_utc < preview_captured:
        reasons.append("confirmation_clock_precedes_preview")
    current_errors, current_info = _timestamp_bounds(
        snapshot=current_snapshot,
        reconciliation=current_reconciliation,
        selected_environment=preview.environment,
        expected_state_digest=preview.state_digest,
        now=now_utc,
        max_snapshot_age_seconds=snapshot_age,
        max_reconciliation_age_seconds=reconciliation_age,
        expected_account_id=preview.account_id or None,
    )
    reasons.extend(current_errors)
    if preview_captured is not None and current_info["snapshotCapturedAt"] is not None:
        if to_utc(current_info["snapshotCapturedAt"]) < preview_captured:
            reasons.append("confirmation_snapshot_older_than_preview")
    preview_reconciliation = None
    try:
        if preview.reconciliation_completed_at:
            preview_reconciliation = to_utc(preview.reconciliation_completed_at)
    except ValueError:
        reasons.append("preview_reconciliation_timestamp_invalid")
    if (
        preview_reconciliation is not None
        and current_info["reconciliationCompletedAt"] is not None
        and to_utc(current_info["reconciliationCompletedAt"]) < preview_reconciliation
    ):
        reasons.append("confirmation_reconciliation_older_than_preview")
    planned_target_ids = tuple(
        _command_target_id(command)
        for command in preview.planned_commands
    )
    if len(planned_target_ids) != len(set(planned_target_ids)):
        reasons.append("preview_duplicate_target_ids")
    unique_reasons = tuple(dict.fromkeys(reasons))
    allowed = not unique_reasons
    target_ids = planned_target_ids if allowed else ()
    payload = {
        "previewId": preview.preview_id,
        "confirmed": bool(confirmed),
        "scopeConfirmed": bool(scope_confirmed),
        "realMoneyConfirmed": bool(real_money_confirmed),
        "snapshotId": current_info["snapshotId"],
        "reconciliationId": current_info["reconciliationId"],
        "snapshotStateDigest": preview.state_digest,
        "accountId": current_info["accountId"],
        "confirmedAtUtc": iso_utc(now_utc) if now_utc is not None else None,
        "allowed": allowed,
    }
    authorization_id = digest_value(payload)
    return RiskAuthorization(
        authorization_id=authorization_id,
        preview_id=preview.preview_id,
        idempotency_key=preview.idempotency_key,
        action=preview.action,
        environment=preview.environment,
        allowed=allowed,
        status="READY_FOR_SUBMISSION" if allowed else "REFUSED",
        reasons=unique_reasons,
        planned_commands=preview.planned_commands if allowed else (),
        reduce_only_close_orders=preview.reduce_only_close_orders,
        executed=False,
        network_called=False,
        snapshot_id=current_info["snapshotId"] or "",
        reconciliation_id=current_info["reconciliationId"] or "",
        confirmed_at_utc=iso_utc(now_utc) if now_utc is not None else "",
        new_risk_allowed_after=preview.new_risk_allowed_after,
        pause_new_entries=preview.pause_new_entries,
        stops_strategies=any(
            command.get("kind") == "stop_strategy"
            for command in preview.planned_commands
        ),
        target_ids=target_ids,
        account_id=current_info["accountId"] or "",
    )


def _evidence_timestamp_errors(
    value: Any,
    *,
    label: str,
    now_utc: dt.datetime | None,
    max_age_seconds: int,
) -> list[str]:
    if value is None:
        return [f"{label}_timestamp_missing"]
    try:
        observed = to_utc(value)
    except ValueError:
        return [f"{label}_timestamp_invalid"]
    if now_utc is None:
        return []
    age = (now_utc - observed).total_seconds()
    if age < 0:
        return [f"{label}_timestamp_in_future"]
    if age > max_age_seconds:
        return [f"{label}_stale"]
    return []


def reconcile_risk_action(
    authorization: RiskAuthorization,
    final_state: Mapping[str, Any],
    *,
    now: Any | None = None,
    max_evidence_age_seconds: int = 60,
) -> dict[str, Any]:
    if not authorization.allowed:
        return {
            "status": "BLOCKED_NOT_AUTHORIZED",
            "blocked": True,
            "newRiskAllowed": False,
            "manualReviewRequired": True,
            "automaticRetryAllowed": False,
            "manualRetryAllowed": False,
            "retryRequiresReconciliation": False,
            "executionPerformedByModel": False,
            "networkCalled": False,
            "reasons": list(authorization.reasons),
        }
    if not isinstance(final_state, Mapping):
        raise ValueError("final_state must be a mapping")
    known = final_state.get("known")
    if not isinstance(known, bool):
        raise ValueError("final_state.known must be boolean")
    if not known:
        return {
            "status": "BLOCKED_UNKNOWN_FINAL_STATUS",
            "blocked": True,
            "newRiskAllowed": False,
            "manualReviewRequired": True,
            "automaticRetryAllowed": False,
            "manualRetryAllowed": False,
            "retryRequiresReconciliation": False,
            "executionPerformedByModel": False,
            "networkCalled": False,
            "authorizationId": authorization.authorization_id,
            "previewId": authorization.preview_id,
            "reasons": ["exchange_final_status_unknown"],
        }
    observed = final_state.get("status")
    if observed not in {"applied", "partially_applied", "failed"}:
        raise ValueError("invalid final_state.status")
    if (
        isinstance(max_evidence_age_seconds, bool)
        or not isinstance(max_evidence_age_seconds, int)
        or max_evidence_age_seconds <= 0
    ):
        raise ValueError("max_evidence_age_seconds must be a positive integer")
    evidence_errors: list[str] = []
    authorization_account = None
    try:
        authorization_account = _text(
            authorization.account_id,
            "authorization.accountId",
        )
    except ValueError:
        evidence_errors.append("authorization_account_id_missing")
    authorization_environment = None
    try:
        authorization_environment = _environment(authorization.environment)
    except ValueError:
        evidence_errors.append("authorization_environment_invalid")

    def check_evidence_context(
        evidence: Mapping[str, Any],
        label: str,
        suffix: str | None = None,
    ) -> None:
        suffix_text = "" if suffix is None else f":{suffix}"
        raw_account = evidence.get("accountId")
        if not isinstance(raw_account, str) or not raw_account.strip():
            evidence_errors.append(f"{label}_account_id_missing{suffix_text}")
        elif (
            authorization_account is not None
            and raw_account.strip() != authorization_account
        ):
            evidence_errors.append(f"{label}_account_mismatch{suffix_text}")
        raw_environment = evidence.get("environment")
        if raw_environment is None or (
            isinstance(raw_environment, str) and not raw_environment.strip()
        ):
            evidence_errors.append(f"{label}_environment_missing{suffix_text}")
            return
        try:
            normalized_environment = _environment(raw_environment)
        except ValueError:
            evidence_errors.append(f"{label}_environment_invalid{suffix_text}")
        else:
            if (
                authorization_environment is not None
                and normalized_environment is not authorization_environment
            ):
                evidence_errors.append(f"{label}_environment_mismatch{suffix_text}")

    check_evidence_context(final_state, "final_state")
    authorization_action = None
    try:
        authorization_action = _risk_action(authorization.action)
    except ValueError:
        evidence_errors.append("authorization_action_invalid")
    action_spec = (
        RISK_SPEC_BY_ACTION.get(authorization_action)
        if authorization_action is not None
        else None
    )
    if action_spec is not None:
        if not isinstance(authorization.pause_new_entries, bool) or (
            authorization.pause_new_entries is not action_spec.pauses_new_entries
        ):
            evidence_errors.append(
                "authorization_pause_new_entries_inconsistent_with_action"
            )
        if not isinstance(authorization.reduce_only_close_orders, bool) or (
            authorization.reduce_only_close_orders
            is not (authorization_action in RISK_CLOSE_ACTIONS)
        ):
            evidence_errors.append(
                "authorization_reduce_only_close_inconsistent_with_action"
            )
        commands = tuple(authorization.planned_commands)
        has_stop_command = any(
            isinstance(command, Mapping)
            and command.get("kind") == "stop_strategy"
            for command in commands
        )
        if not isinstance(authorization.stops_strategies, bool) or (
            authorization.stops_strategies is not has_stop_command
        ):
            evidence_errors.append(
                "authorization_stop_strategy_flag_inconsistent_with_commands"
            )
        if not isinstance(authorization.new_risk_allowed_after, bool):
            evidence_errors.append("authorization_new_risk_flag_invalid")
        elif authorization.new_risk_allowed_after and (
            action_spec.pauses_new_entries
            or action_spec.stops_strategies
            or authorization.pause_new_entries is True
            or authorization.stops_strategies is True
        ):
            evidence_errors.append(
                "authorization_new_risk_inconsistent_with_action"
            )
        allowed_command_kinds = set()
        if action_spec.cancels_opening_orders:
            allowed_command_kinds.add("cancel_order")
        if action_spec.closes_positions:
            allowed_command_kinds.add("close_position")
        if action_spec.stops_strategies:
            allowed_command_kinds.add("stop_strategy")
        if action_spec.pauses_new_entries:
            allowed_command_kinds.add("pause_new_entries")
        if action_spec.pauses_research:
            allowed_command_kinds.add("pause_research")
        seen_command_targets = set()
        planned_target_ids = []
        command_kinds = []
        for index, command in enumerate(commands):
            if not isinstance(command, Mapping):
                evidence_errors.append(
                    f"authorization_planned_command_invalid:{index}"
                )
                continue
            kind = command.get("kind")
            command_kinds.append(kind)
            if kind not in allowed_command_kinds:
                evidence_errors.append(
                    f"authorization_command_action_mismatch:{index}:{kind}"
                )
            if kind == "close_position" and command.get("reduceOnly") is not True:
                evidence_errors.append(
                    f"authorization_close_command_not_reduce_only:{index}"
                )
            if kind == "cancel_order":
                try:
                    command_quantity = _number(
                        command.get("quantity"),
                        "command.quantity",
                        positive=True,
                    )
                    command_preview_filled = _number(
                        command.get("previewFilledQuantity"),
                        "command.previewFilledQuantity",
                        nonnegative=True,
                    )
                    command_remaining = _number(
                        command.get("remainingQuantity"),
                        "command.remainingQuantity",
                        positive=True,
                    )
                except ValueError:
                    evidence_errors.append(
                        f"authorization_cancel_command_fill_metadata_invalid:{index}"
                    )
                else:
                    if command_preview_filled >= command_quantity:
                        evidence_errors.append(
                            f"authorization_cancel_preview_already_full:{index}"
                        )
                    if not math.isclose(
                        command_preview_filled + command_remaining,
                        command_quantity,
                        rel_tol=0.0,
                        abs_tol=1e-9,
                    ):
                        evidence_errors.append(
                            f"authorization_cancel_quantity_conservation_mismatch:{index}"
                        )
            raw_command_environment = command.get("environment")
            if raw_command_environment is None:
                if kind in {
                    "stop_strategy",
                    "pause_new_entries",
                    "pause_research",
                }:
                    evidence_errors.append(
                        f"authorization_command_environment_missing:{index}"
                    )
            else:
                try:
                    command_environment = _environment(raw_command_environment)
                except ValueError:
                    evidence_errors.append(
                        f"authorization_command_environment_invalid:{index}"
                    )
                else:
                    if (
                        authorization_environment is not None
                        and command_environment is not authorization_environment
                    ):
                        evidence_errors.append(
                            f"authorization_command_environment_mismatch:{index}"
                        )
            try:
                command_target_id = _command_target_id(command)
            except ValueError:
                evidence_errors.append(
                    f"authorization_planned_command_target_invalid:{index}"
                )
            else:
                planned_target_ids.append(command_target_id)
                if command_target_id in seen_command_targets:
                    evidence_errors.append(
                        f"authorization_duplicate_target_id:{command_target_id}"
                    )
                seen_command_targets.add(command_target_id)
        if (
            action_spec.pauses_new_entries
            and "pause_new_entries" not in command_kinds
        ):
            evidence_errors.append(
                "authorization_required_pause_new_entries_command_missing"
            )
        if action_spec.pauses_research and "pause_research" not in command_kinds:
            evidence_errors.append(
                "authorization_required_pause_research_command_missing"
            )
        if not isinstance(authorization.target_ids, Sequence) or isinstance(
            authorization.target_ids,
            (str, bytes),
        ):
            evidence_errors.append("authorization_target_ids_invalid")
        elif tuple(authorization.target_ids) != tuple(planned_target_ids):
            evidence_errors.append(
                "authorization_target_ids_inconsistent_with_commands"
            )
    now_utc = None
    if now is None:
        evidence_errors.append("reconciliation_evaluation_timestamp_missing")
    else:
        try:
            now_utc = to_utc(now)
        except ValueError:
            evidence_errors.append("reconciliation_evaluation_timestamp_invalid")
    if final_state.get("evidenceComplete") is not True:
        evidence_errors.append("final_evidence_incomplete")
    evidence_errors.extend(
        _evidence_timestamp_errors(
            final_state.get("observedAt"),
            label="final_observation",
            now_utc=now_utc,
            max_age_seconds=max_evidence_age_seconds,
        )
    )
    expected_target_specs = {}
    for command in authorization.planned_commands:
        target_id = _command_target_id(command)
        kind = command["kind"]
        if kind == "cancel_order":
            try:
                order_quantity = _number(
                    command.get("quantity"),
                    "command.quantity",
                    positive=True,
                )
                preview_filled = _number(
                    command.get("previewFilledQuantity"),
                    "command.previewFilledQuantity",
                    nonnegative=True,
                )
                remaining_quantity = _number(
                    command.get("remainingQuantity"),
                    "command.remainingQuantity",
                    positive=True,
                )
            except ValueError:
                evidence_errors.append(
                    f"cancel_order_command_fill_metadata_invalid:{target_id}"
                )
                continue
            expected_target_specs[target_id] = {
                "kind": kind,
                "orderId": command["orderId"],
                "quantity": remaining_quantity,
                "orderQuantity": order_quantity,
                "previewFilledQuantity": preview_filled,
            }
        elif kind == "close_position":
            expected_target_specs[target_id] = {
                "kind": kind,
                "positionId": command["positionId"],
                "orderSide": command["orderSide"],
                "quantity": float(command["quantity"]),
                "reduceOnly": True,
            }
        else:
            expected_target_specs[target_id] = {"kind": kind}
    target_evidence = final_state.get("targetEvidence")
    target_statuses: dict[str, str] = {}
    if not isinstance(target_evidence, list):
        evidence_errors.append("target_evidence_missing")
    else:
        for index, item in enumerate(target_evidence):
            if not isinstance(item, Mapping):
                evidence_errors.append(f"target_evidence_invalid:{index}")
                continue
            target_id = item.get("targetId")
            target_status = item.get("status")
            if not isinstance(target_id, str) or not target_id.strip():
                evidence_errors.append(f"target_evidence_id_missing:{index}")
                continue
            target_id = target_id.strip()
            if target_id in target_statuses:
                evidence_errors.append(f"target_evidence_duplicate:{target_id}")
            check_evidence_context(item, "target_evidence", target_id)
            if target_status not in {"applied", "unchanged", "pending", "failed"}:
                evidence_errors.append(f"target_evidence_status_invalid:{target_id}")
            if not isinstance(item.get("evidenceRef"), str) or not item["evidenceRef"].strip():
                evidence_errors.append(f"target_evidence_ref_missing:{target_id}")
            expected_spec = expected_target_specs.get(target_id)
            if expected_spec is not None and "quantity" in expected_spec:
                try:
                    observed_quantity = _number(
                        item.get("quantity"),
                        "targetEvidence.quantity",
                        nonnegative=True,
                    )
                except ValueError:
                    evidence_errors.append(f"target_evidence_quantity_missing:{target_id}")
                else:
                    if not math.isclose(
                        observed_quantity,
                        expected_spec["quantity"],
                        rel_tol=0.0,
                        abs_tol=1e-9,
                    ):
                        evidence_errors.append(f"target_evidence_quantity_mismatch:{target_id}")
            evidence_errors.extend(
                _evidence_timestamp_errors(
                    item.get("observedAt"),
                    label=f"target_{target_id}",
                    now_utc=now_utc,
                    max_age_seconds=max_evidence_age_seconds,
                )
            )
            target_statuses[target_id] = target_status
        expected_targets = set(expected_target_specs)
        actual_targets = set(target_statuses)
        if expected_targets - actual_targets:
            evidence_errors.extend(
                f"target_evidence_missing:{target_id}"
                for target_id in sorted(expected_targets - actual_targets)
            )
        if actual_targets - expected_targets:
            evidence_errors.extend(
                f"target_evidence_unexpected:{target_id}"
                for target_id in sorted(actual_targets - expected_targets)
            )
    order_evidence = final_state.get("orderEvidence")
    observed_order_statuses: list[str] = []
    observed_order_ids: set[str] = set()
    observed_order_target_ids: set[str] = set()
    observed_orders_by_target: dict[str, dict[str, Any]] = {}
    latency_fill_order_ids: list[str] = []
    latency_order_observed_at: list[dt.datetime] = []
    expected_order_targets = {
        target_id: spec
        for target_id, spec in expected_target_specs.items()
        if spec["kind"] in {"cancel_order", "close_position"}
    }
    order_evidence_count = 0
    order_affecting = any(
        command.get("kind") in {"cancel_order", "close_position"}
        for command in authorization.planned_commands
    )
    if not isinstance(order_evidence, Mapping):
        evidence_errors.append("order_evidence_missing")
    else:
        check_evidence_context(order_evidence, "order_evidence")
        if order_evidence.get("complete") is not True:
            evidence_errors.append("order_evidence_incomplete")
        if not isinstance(order_evidence.get("source"), str) or not order_evidence["source"].strip():
            evidence_errors.append("order_evidence_source_missing")
        evidence_errors.extend(
            _evidence_timestamp_errors(
                order_evidence.get("observedAt"),
                label="order_evidence",
                now_utc=now_utc,
                max_age_seconds=max_evidence_age_seconds,
            )
        )
        entries = order_evidence.get("orders")
        if not isinstance(entries, list):
            evidence_errors.append("order_evidence_entries_missing")
            entries = []
        order_evidence_count = len(entries)
        if order_affecting and not entries:
            evidence_errors.append("order_evidence_entries_missing")
        for index, item in enumerate(entries):
            if not isinstance(item, Mapping):
                evidence_errors.append(f"order_evidence_entry_invalid:{index}")
                continue
            target_id = item.get("targetId")
            if not isinstance(target_id, str) or not target_id.strip():
                evidence_errors.append(f"order_evidence_target_id_missing:{index}")
                target_id = None
            else:
                target_id = target_id.strip()
                if target_id in observed_order_target_ids:
                    evidence_errors.append(f"order_evidence_duplicate_target:{target_id}")
                observed_order_target_ids.add(target_id)
                if target_id not in expected_order_targets:
                    evidence_errors.append(f"order_evidence_unexpected:{target_id}")
            order_id = item.get("orderId")
            if not isinstance(order_id, str) or not order_id.strip():
                evidence_errors.append(f"order_evidence_id_missing:{index}")
                order_id = str(index)
            else:
                order_id = order_id.strip()
                if order_id in observed_order_ids:
                    evidence_errors.append(f"order_evidence_duplicate_id:{order_id}")
                observed_order_ids.add(order_id)
            check_evidence_context(item, "order_evidence_item", order_id)
            status_key = normalize_order_status(item.get("status"))
            if status_key is None:
                evidence_errors.append(f"order_evidence_status_unknown:{order_id}")
            else:
                observed_order_statuses.append(status_key)
            observed_quantity = None
            filled_quantity = None
            preview_filled_quantity = None
            canceled_quantity = None
            if not isinstance(item.get("evidenceRef"), str) or not item["evidenceRef"].strip():
                evidence_errors.append(f"order_evidence_ref_missing:{order_id}")
            expected_spec = expected_order_targets.get(target_id) if target_id else None
            if expected_spec is not None:
                expected_order_quantity = (
                    expected_spec["orderQuantity"]
                    if expected_spec["kind"] == "cancel_order"
                    else expected_spec["quantity"]
                )
                try:
                    observed_quantity = _number(
                        item.get("quantity"),
                        "orderEvidence.quantity",
                        nonnegative=True,
                    )
                except ValueError:
                    evidence_errors.append(
                        f"order_evidence_quantity_missing:{target_id}"
                    )
                else:
                    if not math.isclose(
                        observed_quantity,
                        expected_order_quantity,
                        rel_tol=0.0,
                        abs_tol=1e-9,
                    ):
                        evidence_errors.append(
                            f"order_evidence_quantity_mismatch:{target_id}"
                        )
                if expected_spec["kind"] == "cancel_order":
                    if order_id != expected_spec["orderId"]:
                        evidence_errors.append(
                            f"order_evidence_order_id_mismatch:{target_id}"
                        )
                    try:
                        preview_filled_quantity = _number(
                            item.get("previewFilledQuantity"),
                            "orderEvidence.previewFilledQuantity",
                            nonnegative=True,
                        )
                    except ValueError:
                        evidence_errors.append(
                            f"order_evidence_preview_filled_quantity_missing:{target_id}"
                        )
                    else:
                        if not math.isclose(
                            preview_filled_quantity,
                            expected_spec["previewFilledQuantity"],
                            rel_tol=0.0,
                            abs_tol=1e-9,
                        ):
                            evidence_errors.append(
                                f"order_evidence_preview_filled_quantity_mismatch:{target_id}"
                            )
                    try:
                        filled_quantity = _number(
                            item.get("filledQuantity"),
                            "orderEvidence.filledQuantity",
                            nonnegative=True,
                        )
                    except ValueError:
                        evidence_errors.append(
                            f"order_evidence_filled_quantity_missing:{target_id}"
                        )
                    else:
                        if filled_quantity < expected_spec["previewFilledQuantity"] - 1e-9:
                            evidence_errors.append(
                                f"order_evidence_filled_quantity_below_preview:{target_id}"
                            )
                        if (
                            observed_quantity is not None
                            and filled_quantity > expected_order_quantity + 1e-9
                        ):
                            evidence_errors.append(
                                f"order_evidence_filled_quantity_exceeds_quantity:{target_id}"
                            )
                    try:
                        canceled_quantity = _number(
                            item.get("canceledQuantity"),
                            "orderEvidence.canceledQuantity",
                            nonnegative=True,
                        )
                    except ValueError:
                        evidence_errors.append(
                            f"order_evidence_canceled_quantity_missing:{target_id}"
                        )
                    quantities_consistent = (
                        observed_quantity is not None
                        and filled_quantity is not None
                        and canceled_quantity is not None
                        and expected_spec["previewFilledQuantity"] - 1e-9
                        <= filled_quantity
                        <= expected_order_quantity + 1e-9
                        and math.isclose(
                            canceled_quantity + filled_quantity,
                            expected_order_quantity,
                            rel_tol=0.0,
                            abs_tol=1e-9,
                        )
                    )
                    if (
                        target_statuses.get(target_id) == "applied"
                        and filled_quantity is not None
                        and canceled_quantity is not None
                        and not quantities_consistent
                    ):
                        evidence_errors.append(
                            f"order_evidence_canceled_quantity_mismatch:{target_id}"
                        )
                    if (
                        quantities_consistent
                        and filled_quantity > expected_spec["previewFilledQuantity"] + 1e-9
                    ):
                        latency_fill_order_ids.append(order_id)
                        try:
                            latency_order_observed_at.append(
                                to_utc(item.get("observedAt"))
                            )
                        except ValueError:
                            pass
                    if (
                        observed_quantity is not None
                        and filled_quantity is not None
                        and canceled_quantity is not None
                        and math.isclose(
                            filled_quantity,
                            expected_order_quantity,
                            rel_tol=0.0,
                            abs_tol=1e-9,
                        )
                        and math.isclose(
                            canceled_quantity,
                            0.0,
                            rel_tol=0.0,
                            abs_tol=1e-9,
                        )
                    ):
                        evidence_errors.append(
                            f"cancel_order_cancelled_fully_filled_contradiction:{target_id}"
                        )
                else:
                    if item.get("positionId") != expected_spec["positionId"]:
                        evidence_errors.append(
                            f"order_evidence_position_mismatch:{target_id}"
                        )
                    if item.get("orderSide") != expected_spec["orderSide"]:
                        evidence_errors.append(
                            f"order_evidence_side_mismatch:{target_id}"
                        )
                    if item.get("reduceOnly") is not True:
                        evidence_errors.append(
                            f"order_evidence_not_reduce_only:{target_id}"
                        )
                    try:
                        filled_quantity = _number(
                            item.get("filledQuantity"),
                            "orderEvidence.filledQuantity",
                            nonnegative=True,
                        )
                    except ValueError:
                        evidence_errors.append(
                            f"order_evidence_filled_quantity_missing:{target_id}"
                        )
                    else:
                        if (
                            observed_quantity is not None
                            and filled_quantity > observed_quantity + 1e-9
                        ):
                            evidence_errors.append(
                                f"order_evidence_filled_quantity_exceeds_quantity:{target_id}"
                            )
            if target_id is not None:
                observed_orders_by_target.setdefault(
                    target_id,
                    {
                        "orderId": order_id,
                        "status": status_key,
                        "quantity": observed_quantity,
                        "filledQuantity": filled_quantity,
                        "previewFilledQuantity": preview_filled_quantity,
                        "canceledQuantity": canceled_quantity,
                    },
                )
            evidence_errors.extend(
                _evidence_timestamp_errors(
                    item.get("observedAt"),
                    label=f"order_{order_id}",
                    now_utc=now_utc,
                    max_age_seconds=max_evidence_age_seconds,
                )
            )
        for target_id in sorted(set(expected_order_targets) - observed_order_target_ids):
            evidence_errors.append(f"order_evidence_missing:{target_id}")
        if len(entries) != len(expected_order_targets):
            evidence_errors.append(
                f"order_evidence_count_mismatch:{len(entries)}:{len(expected_order_targets)}"
            )
    equity_evidence = final_state.get("equityEvidence")
    equity_number = None
    if not isinstance(equity_evidence, Mapping):
        evidence_errors.append("equity_evidence_missing")
    else:
        check_evidence_context(equity_evidence, "equity_evidence")
        if equity_evidence.get("verified") is not True:
            evidence_errors.append("equity_evidence_unverified")
        if not isinstance(equity_evidence.get("source"), str) or not equity_evidence["source"].strip():
            evidence_errors.append("equity_evidence_source_missing")
        evidence_errors.extend(
            _evidence_timestamp_errors(
                equity_evidence.get("observedAt"),
                label="equity_evidence",
                now_utc=now_utc,
                max_age_seconds=max_evidence_age_seconds,
            )
        )
        try:
            equity_number = _number(
                equity_evidence.get("valueUsdt"),
                "equityEvidence.valueUsdt",
                nonnegative=True,
            )
        except ValueError:
            evidence_errors.append("equity_evidence_value_invalid")
    latency_fill_order_ids_unique = list(dict.fromkeys(latency_fill_order_ids))
    position_risk_reconciliation_required = bool(latency_fill_order_ids_unique)
    position_risk_reconciliation_verified = False
    position_risk_reconciliation_id = None
    if position_risk_reconciliation_required:
        proof = final_state.get("positionRiskReconciliation")
        if proof is None:
            proof = final_state.get("positionRiskEvidence")
        if not isinstance(proof, Mapping):
            evidence_errors.extend(
                f"cancel_latency_fill_requires_position_risk_reconciliation:{order_id}"
                for order_id in latency_fill_order_ids_unique
            )
            evidence_errors.append("position_risk_reconciliation_missing")
        else:
            before_proof_errors = len(evidence_errors)
            check_evidence_context(
                proof,
                "position_risk_reconciliation",
            )
            reconciliation_id = proof.get("reconciliationId")
            if (
                isinstance(reconciliation_id, str)
                and reconciliation_id.strip()
            ):
                position_risk_reconciliation_id = reconciliation_id.strip()
            else:
                evidence_errors.append(
                    "position_risk_reconciliation_id_missing"
                )
            authorization_reconciliation_id = (
                authorization.reconciliation_id.strip()
                if isinstance(authorization.reconciliation_id, str)
                and authorization.reconciliation_id.strip()
                else None
            )
            if authorization_reconciliation_id is None:
                evidence_errors.append(
                    "authorization_reconciliation_id_missing"
                )
            elif (
                position_risk_reconciliation_id is not None
                and position_risk_reconciliation_id
                == authorization_reconciliation_id
            ):
                evidence_errors.append(
                    "position_risk_reconciliation_id_reused_from_confirmation"
                )
            for field, reason in (
                ("evidenceRef", "position_risk_reconciliation_evidence_ref_missing"),
                ("source", "position_risk_reconciliation_source_missing"),
            ):
                value = proof.get(field)
                if not isinstance(value, str) or not value.strip():
                    evidence_errors.append(reason)
            for field, reason in (
                ("verified", "position_risk_reconciliation_unverified"),
                ("complete", "position_risk_reconciliation_incomplete"),
            ):
                if proof.get(field) is not True:
                    evidence_errors.append(reason)
            if not (
                proof.get("positionReconciled") is True
                or proof.get("positionsComplete") is True
            ):
                evidence_errors.append(
                    "position_risk_reconciliation_positions_unverified"
                )
            if not (
                proof.get("riskReconciled") is True
                or proof.get("riskComplete") is True
            ):
                evidence_errors.append(
                    "position_risk_reconciliation_risk_unverified"
                )
            evidence_errors.extend(
                _evidence_timestamp_errors(
                    proof.get("observedAt"),
                    label="position_risk_reconciliation",
                    now_utc=now_utc,
                    max_age_seconds=max_evidence_age_seconds,
                )
            )
            proof_observed = None
            try:
                proof_observed = to_utc(proof.get("observedAt"))
            except ValueError:
                pass
            authorization_confirmed_at = None
            try:
                authorization_confirmed_at = to_utc(
                    authorization.confirmed_at_utc
                )
            except ValueError:
                evidence_errors.append(
                    "authorization_confirmation_timestamp_invalid"
                    if authorization.confirmed_at_utc
                    else "authorization_confirmation_timestamp_missing"
                )
            final_observed_at = None
            try:
                final_observed_at = to_utc(final_state.get("observedAt"))
            except ValueError:
                pass
            if (
                proof_observed is not None
                and latency_order_observed_at
                and proof_observed < max(latency_order_observed_at)
            ):
                evidence_errors.append(
                    "position_risk_reconciliation_precedes_latency_fill_evidence"
                )
            if (
                proof_observed is not None
                and final_observed_at is not None
                and proof_observed < final_observed_at
            ):
                evidence_errors.append(
                    "position_risk_reconciliation_precedes_final_evidence"
                )
            if (
                proof_observed is not None
                and authorization_confirmed_at is not None
                and proof_observed < authorization_confirmed_at
            ):
                evidence_errors.append(
                    "position_risk_reconciliation_precedes_confirmation"
                )
            reconciled_ids = proof.get("reconciledOrderIds")
            normalized_reconciled_ids = []
            if (
                isinstance(reconciled_ids, (str, bytes))
                or not isinstance(reconciled_ids, Sequence)
            ):
                evidence_errors.append(
                    "position_risk_reconciliation_order_ids_missing"
                )
            else:
                for index, order_id in enumerate(reconciled_ids):
                    if not isinstance(order_id, str) or not order_id.strip():
                        evidence_errors.append(
                            f"position_risk_reconciliation_order_id_invalid:{index}"
                        )
                    else:
                        normalized_reconciled_ids.append(order_id.strip())
                if len(normalized_reconciled_ids) != len(
                    set(normalized_reconciled_ids)
                ):
                    evidence_errors.append(
                        "position_risk_reconciliation_order_ids_duplicate"
                    )
                if set(normalized_reconciled_ids) != set(
                    latency_fill_order_ids_unique
                ):
                    evidence_errors.append(
                        "position_risk_reconciliation_order_ids_mismatch"
                    )
            if len(evidence_errors) != before_proof_errors:
                evidence_errors.extend(
                    f"cancel_latency_fill_requires_position_risk_reconciliation:{order_id}"
                    for order_id in latency_fill_order_ids_unique
                )
            else:
                position_risk_reconciliation_verified = True
    latency_metadata = {
        "latencyFillOrderIds": latency_fill_order_ids_unique,
        "positionRiskReconciliationRequired": (
            position_risk_reconciliation_required
        ),
        "positionRiskReconciliationVerified": (
            position_risk_reconciliation_verified
        ),
        "positionRiskReconciliationId": position_risk_reconciliation_id,
    }
    for target_id, target_status in target_statuses.items():
        expected_spec = expected_target_specs.get(target_id)
        if (
            expected_spec is None
            or expected_spec["kind"] not in {"cancel_order", "close_position"}
            or target_status != "applied"
        ):
            continue
        observed_order = observed_orders_by_target.get(target_id)
        if observed_order is None or observed_order["status"] is None:
            continue
        order_status = observed_order["status"]
        if expected_spec["kind"] == "cancel_order":
            if order_status == "ALLTRADED":
                evidence_errors.append(
                    f"cancel_order_alltraded_contradiction:{target_id}"
                )
            elif order_status != "CANCELLED":
                evidence_errors.append(
                    f"cancel_order_applied_requires_cancelled:{target_id}"
                )
            continue
        if order_status in {"CANCELLED", "REJECTED"}:
            evidence_errors.append(
                f"close_position_terminal_not_applied:{target_id}"
            )
            continue
        if order_status != "ALLTRADED":
            evidence_errors.append(
                f"close_position_applied_requires_alltraded:{target_id}"
            )
            continue
        filled_quantity = observed_order["filledQuantity"]
        if filled_quantity is None:
            continue
        if not math.isclose(
            filled_quantity,
            expected_spec["quantity"],
            rel_tol=0.0,
            abs_tol=1e-9,
        ):
            evidence_errors.append(
                f"order_evidence_filled_quantity_mismatch:{target_id}"
            )
    remaining_from_targets = sum(
        status in {"pending", "failed"} for status in target_statuses.values()
    )
    declared_remaining = final_state.get("remainingTargets")
    if declared_remaining is not None:
        if (
            isinstance(declared_remaining, bool)
            or not isinstance(declared_remaining, int)
            or declared_remaining < 0
        ):
            evidence_errors.append("remaining_targets_invalid")
        elif declared_remaining != remaining_from_targets:
            evidence_errors.append("remaining_targets_mismatch")
    remaining = remaining_from_targets
    if observed == "applied":
        if remaining != 0 or any(
            target_statuses.get(target_id)
            not in (
                {"applied"}
                if expected_target_specs[target_id]["kind"]
                in {"cancel_order", "close_position"}
                else {"applied", "unchanged"}
            )
            for target_id in expected_target_specs
        ):
            evidence_errors.append("applied_status_target_contradiction")
        if any(status in RISK_OPEN_ORDER_STATUSES for status in observed_order_statuses):
            evidence_errors.append("applied_status_pending_order_contradiction")
    elif observed == "partially_applied":
        if remaining == 0:
            evidence_errors.append("partial_status_requires_pending_targets")
    elif observed == "failed":
        if not any(status == "failed" for status in target_statuses.values()):
            evidence_errors.append("failed_status_requires_failed_target")
    if evidence_errors:
        return _unverified_evidence_result(
            authorization,
            evidence_errors,
            extra=latency_metadata,
        )
    reduce_only_violation = bool(
        final_state.get("reduceOnlyViolation") is True
        or any(
            isinstance(item, Mapping) and item.get("reduceOnlyViolation") is True
            for item in (order_evidence.get("orders") if isinstance(order_evidence, Mapping) else [])
        )
    )
    if reduce_only_violation:
        return {
            "status": "BLOCKED_REDUCE_ONLY_VIOLATION",
            "blocked": True,
            "newRiskAllowed": False,
            "manualReviewRequired": True,
            "automaticRetryAllowed": False,
            "manualRetryAllowed": False,
            "retryRequiresReconciliation": False,
            "executionPerformedByModel": False,
            "networkCalled": False,
            "authorizationId": authorization.authorization_id,
            "previewId": authorization.preview_id,
            "evidenceVerified": True,
            "reasons": ["reduce_only_violation"],
            **latency_metadata,
        }
    if observed == "partially_applied":
        status = "PARTIAL_PENDING_RECONCILIATION"
        blocked = True
        manual_retry = True
        retry_requires_reconciliation = True
        new_risk_allowed = False
    elif observed == "failed":
        status = "FAILED_MANUAL_REVIEW"
        blocked = True
        manual_retry = True
        retry_requires_reconciliation = True
        new_risk_allowed = False
    else:
        status = "VERIFIED_APPLIED"
        blocked = False
        manual_retry = False
        retry_requires_reconciliation = False
        new_risk_allowed = bool(
            authorization.new_risk_allowed_after
            and not authorization.pause_new_entries
            and not authorization.stops_strategies
            and action_spec is not None
            and not action_spec.pauses_new_entries
            and not action_spec.stops_strategies
        )
    return {
        "status": status,
        "blocked": blocked,
        "newRiskAllowed": new_risk_allowed,
        "manualReviewRequired": blocked,
        "automaticRetryAllowed": False,
        "manualRetryAllowed": manual_retry,
        "retryRequiresReconciliation": retry_requires_reconciliation,
        "executionPerformedByModel": False,
        "networkCalled": False,
        "authorizationId": authorization.authorization_id,
        "previewId": authorization.preview_id,
        "evidenceVerified": True,
        "targetEvidenceCount": len(target_statuses),
        "orderEvidenceCount": order_evidence_count,
        "finalEquityUsdt": equity_number,
        "remainingTargets": remaining,
        "reasons": [] if not blocked else [status.lower()],
        **latency_metadata,
    }


def risk_control_matrix() -> dict[str, Any]:
    return {
        "actionCount": len(RISK_ACTION_SPECS),
        "actions": [canonical_value(spec) for spec in RISK_ACTION_SPECS],
        "recognizedOrderStatuses": sorted(RISK_ORDER_STATUSES),
        "openOrderStatuses": sorted(RISK_OPEN_ORDER_STATUSES),
        "requiresVerifiedFreshSnapshot": True,
        "requiresVerifiedReconciliation": True,
        "requiresFinalExchangeEvidence": True,
        "defaultManualPositionPolicy": "excluded_and_untouched",
        "requiresRealMoneyConfirmation": True,
        "modelExecutionAllowed": False,
    }


HEALTH_STATUSES = {"HEALTHY", "STALE", "DEGRADED", "DOWN", "UNKNOWN", "RECOVERING"}


@dataclass(frozen=True)
class HealthCheckSpec:
    key: str
    label: str
    max_age_seconds: int | None
    critical: bool = True


HEALTH_CHECK_SPECS = (
    HealthCheckSpec("market_collection", "监控采集", 180),
    HealthCheckSpec("latest_candle", "最新 K 线", 300),
    HealthCheckSpec("websocket", "WebSocket", 90),
    HealthCheckSpec("strategy_computation", "策略计算时间", 300),
    HealthCheckSpec("reconciliation", "对账时间", 300),
    HealthCheckSpec("running_strategies", "运行策略数", 300),
    HealthCheckSpec("research_queue", "研究队列", 300),
    HealthCheckSpec("ai_service", "AI 服务", 600),
    HealthCheckSpec("cpu", "CPU", 60),
    HealthCheckSpec("memory", "内存", 60),
    HealthCheckSpec("disk", "磁盘", 300),
    HealthCheckSpec("successful_backup", "成功备份", 129600),
    HealthCheckSpec("version", "版本", 3600),
    HealthCheckSpec("restarts_and_exceptions", "重启与异常", 300),
)
HEALTH_REPORTED_STATUSES = {
    "ok",
    "healthy",
    "down",
    "degraded",
    "recovering",
    "unknown",
}


def _empty_health_value(value: Any) -> bool:
    if value is None:
        return True
    if isinstance(value, str):
        return not value.strip()
    if isinstance(value, (Mapping, list, tuple, set)):
        return len(value) == 0
    return False


def build_health_snapshot(raw: Mapping[str, Any], as_of: Any) -> dict[str, Any]:
    if not isinstance(raw, Mapping):
        raise ValueError("health snapshot input must be a mapping")
    as_of_utc = to_utc(as_of)
    checks = []
    for spec in HEALTH_CHECK_SPECS:
        entry = raw.get(spec.key)
        item = {
            "key": spec.key,
            "label": spec.label,
            "critical": spec.critical,
            "maxAgeSeconds": spec.max_age_seconds,
            "status": "UNKNOWN",
            "observedAtUtc": None,
            "ageSeconds": None,
            "value": None,
            "source": None,
            "reason": "missing_observation",
        }
        if isinstance(entry, Mapping):
            value = canonical_value(entry.get("value"))
            source = entry.get("source")
            item["value"] = value
            item["source"] = source if isinstance(source, str) and source.strip() else None
            raw_status = entry.get("status")
            normalized_status = (
                raw_status.strip().lower()
                if isinstance(raw_status, str)
                else None
            )
            if normalized_status in {None, ""}:
                item["reason"] = "missing_reported_status"
            elif normalized_status not in HEALTH_REPORTED_STATUSES:
                item["reason"] = "invalid_reported_status"
            elif normalized_status == "unknown":
                item["reason"] = "reported_unknown"
            elif _empty_health_value(value):
                item["reason"] = "missing_or_empty_value"
            elif entry.get("observedAt") is None:
                item["reason"] = "missing_observation_timestamp"
            else:
                try:
                    observed_utc = to_utc(entry.get("observedAt"))
                except ValueError:
                    item["reason"] = "invalid_observation_timestamp"
                else:
                    age = (as_of_utc - observed_utc).total_seconds()
                    item["observedAtUtc"] = iso_utc(observed_utc)
                    item["ageSeconds"] = age
                    if age < 0:
                        item["reason"] = "future_observation_timestamp"
                    elif normalized_status in {"down", "degraded", "recovering"}:
                        item["status"] = normalized_status.upper()
                        reason = entry.get("reason")
                        item["reason"] = (
                            reason.strip()
                            if isinstance(reason, str) and reason.strip()
                            else f"reported_{normalized_status}"
                        )
                    elif spec.max_age_seconds is not None and age > spec.max_age_seconds:
                        item["status"] = "STALE"
                        item["reason"] = "observation_age_exceeds_threshold"
                    else:
                        item["status"] = "HEALTHY"
                        item["reason"] = None
        elif entry is not None:
            item["reason"] = "invalid_observation_object"
        checks.append(item)
    critical_down = sum(item["status"] == "DOWN" and item["critical"] for item in checks)
    critical_unknown = sum(item["status"] == "UNKNOWN" and item["critical"] for item in checks)
    any_down = sum(item["status"] == "DOWN" for item in checks)
    stale = sum(item["status"] == "STALE" for item in checks)
    degraded = sum(item["status"] in {"DEGRADED", "RECOVERING"} for item in checks)
    if critical_down:
        overall = "DOWN"
    elif critical_unknown:
        overall = "UNKNOWN"
    elif any_down:
        overall = "DEGRADED"
    elif stale:
        overall = "STALE"
    elif degraded:
        overall = "DEGRADED"
    else:
        overall = "HEALTHY"
    return {
        "asOfUtc": iso_utc(as_of_utc),
        "asOfBeijing": iso_beijing(as_of_utc),
        "overallStatus": overall,
        "checks": checks,
        "counts": {
            "healthy": sum(item["status"] == "HEALTHY" for item in checks),
            "stale": stale,
            "degraded": degraded,
            "down": sum(item["status"] == "DOWN" for item in checks),
            "unknown": sum(item["status"] == "UNKNOWN" for item in checks),
        },
        "unknownFields": [item["key"] for item in checks if item["status"] == "UNKNOWN"],
        "staleFields": [item["key"] for item in checks if item["status"] == "STALE"],
        "provenance": "deterministic_health_policy_input_not_live_probe",
    }


def recovery_plan(
    *,
    environment: str | TradingEnvironment = DEFAULT_ENVIRONMENT,
    demo_reconciliation_verified: bool = False,
    demo_recovery_authorized: bool = False,
    live_reconciliation_verified: bool = False,
    live_recovery_authorized: bool = False,
) -> dict[str, Any]:
    selected_environment = _environment(environment)
    market_shadow_steps = [
        "restore_market_data",
        "resume_research",
        "resume_shadow_observation",
        "reconcile_pending_intents_before_resubmission",
    ]
    demo_resume = bool(demo_reconciliation_verified and demo_recovery_authorized)
    live_resume = bool(live_reconciliation_verified and live_recovery_authorized)
    return {
        "activeEnvironment": selected_environment.value,
        "steps": market_shadow_steps,
        "demo": {
            "reconcileFirst": True,
            "reconciliationVerified": demo_reconciliation_verified,
            "authorizationVerified": demo_recovery_authorized,
            "resumeAllowed": demo_resume,
            "blockers": [] if demo_resume else [
                reason
                for reason, valid in (
                    ("demo_reconciliation_not_verified", demo_reconciliation_verified),
                    ("demo_recovery_not_authorized", demo_recovery_authorized),
                )
                if not valid
            ],
        },
        "live": {
            "independentAuthorizationRequired": True,
            "reconcileFirst": True,
            "reconciliationVerified": live_reconciliation_verified,
            "authorizationVerified": live_recovery_authorized,
            "resumeAllowed": live_resume,
            "blockers": [] if live_resume else [
                reason
                for reason, valid in (
                    ("live_reconciliation_not_verified", live_reconciliation_verified),
                    ("live_independent_authorization_missing", live_recovery_authorized),
                )
                if not valid
            ],
        },
        "fabricateMissedTrades": False,
        "duplicateOrdersAllowed": False,
        "pendingOrdersMustReconcileByClientOrderId": True,
        "windowsAutoStartEnabled": False,
        "executed": False,
        "networkCalled": False,
    }


WORKBENCH_PANELS = (
    ("environment", "当前环境"),
    ("serviceStatus", "服务与数据状态"),
    ("account", "账户权益、今日及累计净收益、当前回撤"),
    ("markets", "四市场、多周期 K 线、支撑阻力与市场状态"),
    ("strategyEvidence", "主策略方向、多空证据、交易成本与风险预算"),
    ("waitReason", "等待理由与 AI 辅助分析"),
    ("positions", "持仓"),
    ("orders", "活动订单"),
    ("fills", "成交"),
    ("decisions", "决策"),
    ("riskEvents", "风控事件"),
    ("researchStatus", "研究状态"),
)


def workbench_panel_matrix(
    availability: Mapping[str, bool],
    *,
    reasons: Mapping[str, str] | None = None,
) -> dict[str, Any]:
    reasons = reasons or {}
    unknown = set(availability) - {key for key, _ in WORKBENCH_PANELS}
    if unknown:
        raise ValueError("unknown workbench panels: " + ", ".join(sorted(unknown)))
    rows = []
    for key, label in WORKBENCH_PANELS:
        available = availability.get(key)
        rows.append(
            {
                "key": key,
                "label": label,
                "available": available is True,
                "state": "available" if available is True else "unavailable_or_unknown",
                "reason": reasons.get(key),
            }
        )
    return {
        "panels": rows,
        "panelCount": len(rows),
        "availableCount": sum(item["available"] for item in rows),
        "allRequiredAvailable": all(item["available"] for item in rows),
    }


VISUAL_VIEWPORTS = (
    {"key": "desktopWide", "label": "大屏", "width": 1440, "height": 900},
    {"key": "desktop", "label": "桌面", "width": 1280, "height": 800},
    {"key": "tabletLandscape", "label": "平板横屏", "width": 1024, "height": 768},
    {"key": "tabletPortrait", "label": "平板竖屏", "width": 768, "height": 1024},
    {"key": "mobile", "label": "移动端", "width": 390, "height": 844},
    {"key": "mobileCompact", "label": "紧凑移动端", "width": 320, "height": 568},
)

VISUAL_SYSTEM_CHECKS = (
    {
        "key": "brand",
        "requirement": "保留 CoinScope 品牌",
        "status": "existing",
        "evidence": ["frontend/src/App.vue:120-161", "frontend/src/style.css:4-20"],
        "gap": None,
        "acceptanceTest": "brand-visible-all-viewports",
    },
    {
        "key": "primaryNavigation",
        "requirement": "主导航为工作台、量化研究、自动交易、收益分析、系统管理",
        "status": "partial",
        "evidence": ["frontend/src/App.vue:19-41"],
        "gap": "自动交易与实盘仍分离，缺收益分析和统一系统管理入口",
        "acceptanceTest": "five-main-sections-and-route-guards",
    },
    {
        "key": "collapsibleMenu",
        "requirement": "可折叠菜单",
        "status": "missing",
        "evidence": ["frontend/src/App.vue:118-148", "frontend/src/style.css:43-79"],
        "gap": "桌面导航固定 208px，无折叠状态和持久化",
        "acceptanceTest": "desktop-collapse-expand-keyboard-focus",
    },
    {
        "key": "themes",
        "requirement": "深浅主题",
        "status": "partial",
        "evidence": ["frontend/src/style.css:5-21"],
        "gap": "仅浅色 CSS 变量，无深色主题、切换或偏好持久化",
        "acceptanceTest": "light-dark-system-theme-persistence",
    },
    {
        "key": "responsive",
        "requirement": "自适应大屏、平板和移动端布局",
        "status": "partial",
        "evidence": ["frontend/src/style.css:367-510", "frontend/tests/responsiveNavigation.test.mjs"],
        "gap": "已有 1180/980/760/480 断点，缺全页面视觉回归和平板展开态验收",
        "acceptanceTest": "viewport-screenshot-and-overflow-matrix",
    },
    {
        "key": "charts",
        "requirement": "所有 K 线支持拖动、缩放、全屏与恢复视图",
        "status": "partial",
        "evidence": [
            "frontend/src/components/MarketChart.vue:586-624",
            "frontend/src/components/WorkbenchPlot.vue:52-90",
        ],
        "gap": "MarketChart 有缩放和恢复视图，WorkbenchPlot 仅拖动；两者均无全屏",
        "acceptanceTest": "drag-zoom-fullscreen-reset-keyboard",
    },
    {
        "key": "tables",
        "requirement": "表格支持固定表头、排序和筛选",
        "status": "partial",
        "evidence": [
            "frontend/src/components/QuoteTable.vue:20-101",
            "frontend/src/views/PaperTradingView.css:114",
            "frontend/src/views/QuantStrategiesView.css:126-138",
        ],
        "gap": "行情表可排序、模拟表固定表头，但策略和研究表未统一支持",
        "acceptanceTest": "table-sticky-header-sort-filter-stable-aria",
    },
    {
        "key": "returns",
        "requirement": "收益同时显示金额和百分比",
        "status": "partial",
        "evidence": [
            "frontend/src/components/UnifiedAccount.vue:78-119",
            "frontend/src/components/QuantIncomePanel.vue:47-69",
        ],
        "gap": "多数组件只显示金额或百分比，缺统一金额加比例格式",
        "acceptanceTest": "income-amount-percent-consistency",
    },
    {
        "key": "stateSemantics",
        "requirement": "清晰标明环境、实际更新时间、过期状态、异常原因与处理方法",
        "status": "partial",
        "evidence": [
            "frontend/src/components/UnifiedAccount.vue:69-76",
            "frontend/src/components/ResearchAccounts.vue:37-54",
            "frontend/src/components/QuantStrategiesView.vue:633-641",
        ],
        "gap": "各页面字段和写法不一致，部分仅展示错误或时间",
        "acceptanceTest": "environment-time-stale-reason-remediation",
    },
    {
        "key": "reducedCards",
        "requirement": "减少重复卡片与说明",
        "status": "partial",
        "evidence": ["frontend/src/components/RoundThree12.vue:2038-2173"],
        "gap": "存在多层卡片和重复边界说明，缺统一信息密度审计",
        "acceptanceTest": "duplicate-card-inventory",
    },
    {
        "key": "accessibility",
        "requirement": "键盘、语义、焦点和减弱动态效果",
        "status": "partial",
        "evidence": [
            "frontend/src/App.vue:117-161",
            "frontend/src/style.css:31-41",
            "frontend/src/style.css:501-506",
        ],
        "gap": "已有跳转链接、焦点样式和 reduced-motion，复杂画布仍缺完整键盘操作",
        "acceptanceTest": "keyboard-only-aria-focus-reduced-motion",
    },
)


def visual_system_matrix() -> dict[str, Any]:
    checks = [canonical_value(item) for item in VISUAL_SYSTEM_CHECKS]
    gaps = [
        {
            "key": item["key"],
            "gap": item["gap"],
            "acceptanceTest": item["acceptanceTest"],
        }
        for item in checks
        if item["gap"]
    ]
    return {
        "viewports": [canonical_value(item) for item in VISUAL_VIEWPORTS],
        "checks": checks,
        "checkCount": len(checks),
        "existingCount": sum(item["status"] == "existing" for item in checks),
        "partialCount": sum(item["status"] == "partial" for item in checks),
        "missingCount": sum(item["status"] == "missing" for item in checks),
        "gaps": gaps,
        "browserAcceptanceVerified": False,
        "provenance": "source_inventory_and_deterministic_visual_policy",
    }


__all__ = [
    "AI_RESEARCH_STAGES",
    "ASSETS",
    "BEIJING_OFFSET",
    "BEIJING_TZ",
    "CHART_FILL_CLASSIFICATIONS",
    "CHART_LAYER_SPECS",
    "ChartLayerSpec",
    "DEFAULT_ENVIRONMENT",
    "DEFAULT_NOTIFICATION_CHANNELS",
    "DecisionAction",
    "DecisionCheck",
    "DecisionTrace",
    "ENVIRONMENT_POLICIES",
    "EnvironmentPolicy",
    "EnvironmentSwitchDecision",
    "HEALTH_CHECK_SPECS",
    "INCOME_PERIODS",
    "LayerEvidenceError",
    "MAX_SINGLE_RISK_USDT",
    "NOTIFICATION_KIND_SEVERITY",
    "NotificationCenter",
    "NotificationSeverity",
    "PERMISSIONS",
    "REPORT_TIMEZONE",
    "RISK_ACTION_SPECS",
    "RISK_ORDER_STATUSES",
    "RISK_ORDER_STATUS_ALIASES",
    "RISK_OPEN_ORDER_STATUSES",
    "RISK_TERMINAL_ORDER_STATUSES",
    "ROUND5_VERSION",
    "RiskAction",
    "RiskActionSpec",
    "RiskAuthorization",
    "RiskControlPreview",
    "RiskOrder",
    "RiskPosition",
    "SCHEMA_VERSION",
    "StrategyTraceError",
    "StrategyVersion",
    "TOTAL_RISK_BUDGET_USDT",
    "TimeWindow",
    "TradingEnvironment",
    "VISUAL_SYSTEM_CHECKS",
    "VISUAL_VIEWPORTS",
    "WORKBENCH_PANELS",
    "attach_ai_note",
    "build_ai_task_fixture",
    "build_health_snapshot",
    "build_operating_report",
    "build_strategy_version",
    "calculate_income_center",
    "canonical_json",
    "canonical_value",
    "chart_layer_matrix",
    "chart_marker_clickback",
    "confirm_risk_action",
    "digest_value",
    "enabled_chart_layers",
    "environment_policy",
    "evaluate_decision",
    "instant_view",
    "iso_beijing",
    "iso_utc",
    "next_report_run",
    "normalize_order_status",
    "parse_instant",
    "period_bounds",
    "preview_risk_action",
    "reconcile_risk_action",
    "recovery_plan",
    "redact_identifiers",
    "report_window",
    "risk_control_matrix",
    "risk_state_digest",
    "settlement_cycle",
    "switch_environment",
    "to_beijing",
    "to_utc",
    "trace_order",
    "validate_ai_task",
    "visual_system_matrix",
    "workbench_panel_matrix",
]
