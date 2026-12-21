"""V12 Q35-Q44 and Q46 deterministic policy model. Offline only."""
from __future__ import annotations

import math
import re
import datetime as dt
from collections import Counter
from dataclasses import dataclass
from enum import Enum
from math import fsum, isclose
from typing import Iterable, Mapping, Sequence

try:
    from round3_model12 import (
        COST_POLICY,
        evaluate_cost_gate,
        score_opportunity,
        size_contract,
    )
except ImportError:
    from .round3_model12 import (
        COST_POLICY,
        evaluate_cost_gate,
        score_opportunity,
        size_contract,
    )


ROUND4_VERSION = 'V12.4'
PERMISSIONS = {'live': False, 'orders': False, 'aiOverride': False}

INITIAL_CAPITAL_USDT = 200.0
BASELINE_RISK_FRACTION = 0.005
RISK_BUDGET_FRACTIONS = (0.0025, 0.005, 0.0075, 0.01)
RISK_BUDGET_USDT_ON_200 = tuple(
    INITIAL_CAPITAL_USDT * fraction for fraction in RISK_BUDGET_FRACTIONS
)

DEFAULT_CORRELATION_GROUPS = (('QQQ', 'SPY'),)
DEFAULT_GROSS_EXPOSURE_USDT = 200.0
DEFAULT_MINIMUM_CASH_BUFFER_USDT = 60.0
MINIMUM_CASH_BUFFER_FRACTION = 0.30

DAILY_LOSS_PAUSE_PCT = 1.5
WEEKLY_LOSS_PAUSE_PCT = 3.0
DRAWDOWN_RISK_REDUCTION_PCT = 5.0
DRAWDOWN_OPEN_HALT_PCT = 8.0
DRAWDOWN_PROTECT_PCT = 10.0
RISK_REDUCTION_MULTIPLIER = 0.5

UNCERTAINTY_MULTIPLIER = 1.0
CORRELATION_RISK_CHARGE_RATE = 0.25
REGIME_MISFIT_CHARGE_RATE = 0.10
EXIT_EPSILON = 1e-12


def _is_number(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool)


def _finite(*values):
    return all(_is_number(value) and math.isfinite(value) for value in values)


def _require_text(value, field_name):
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f'{field_name} must be a non-empty string')
    return value.strip()


def _require_finite(value, field_name):
    if not _finite(value):
        raise ValueError(f'{field_name} must be finite')
    return float(value)


def _require_positive(value, field_name):
    value = _require_finite(value, field_name)
    if value <= 0:
        raise ValueError(f'{field_name} must be positive')
    return value


def _require_non_negative(value, field_name):
    value = _require_finite(value, field_name)
    if value < 0:
        raise ValueError(f'{field_name} must be non-negative')
    return value


def _require_bool(value, field_name):
    if not isinstance(value, bool):
        raise ValueError(f'{field_name} must be a boolean')
    return value


def _require_positive_integer(value, field_name):
    if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
        raise ValueError(f'{field_name} must be a positive integer')
    return value


def _require_fraction(value, field_name, *, allow_one=False, allow_zero=False):
    value = _require_finite(value, field_name)
    lower_ok = value >= 0.0 if allow_zero else value > 0.0
    upper_ok = value <= 1.0 if allow_one else value < 1.0
    if not lower_ok or not upper_ok:
        raise ValueError(f'{field_name} is outside the allowed range')
    return value


def _enum_value(enum_type, value, field_name):
    if isinstance(value, enum_type):
        return value
    try:
        return enum_type(value)
    except (TypeError, ValueError) as error:
        raise ValueError(f'invalid {field_name}') from error


def _is_close(left, right):
    return isclose(left, right, rel_tol=1e-12, abs_tol=1e-12)


class LeverageCheckpoint(str, Enum):
    STARTUP = 'startup'
    PRE_ENTRY = 'pre_entry'
    NEW_INSTANCE = 'new_instance'
    RECOVERY = 'recovery'
    CONFIG_CHANGE = 'config_change'


LEVERAGE_CHECKPOINTS = tuple(item.value for item in LeverageCheckpoint)


class LeverageRiskAction(str, Enum):
    OPEN = 'open'
    INCREASE = 'increase'
    NEW_INSTANCE = 'new_instance'
    REDUCE = 'reduce'
    CLOSE = 'close'
    HOLD = 'hold'


NEW_RISK_ACTIONS = frozenset({
    LeverageRiskAction.OPEN,
    LeverageRiskAction.INCREASE,
    LeverageRiskAction.NEW_INSTANCE,
})
REDUCIBLE_ACTIONS = frozenset({
    LeverageRiskAction.REDUCE,
    LeverageRiskAction.CLOSE,
})


@dataclass(frozen=True)
class LeverageCheck:
    symbol: str
    checkpoint: LeverageCheckpoint
    expected_leverage: float
    observed_leverage: float | None
    risk_action: LeverageRiskAction = LeverageRiskAction.OPEN
    exchange_query_ok: bool = True
    strategy_requested_leverage: float | None = None

    def __post_init__(self):
        _require_text(self.symbol, 'symbol')
        object.__setattr__(
            self,
            'checkpoint',
            _enum_value(LeverageCheckpoint, self.checkpoint, 'checkpoint'),
        )
        object.__setattr__(
            self,
            'risk_action',
            _enum_value(LeverageRiskAction, self.risk_action, 'risk_action'),
        )
        _require_positive(self.expected_leverage, 'expected_leverage')
        if self.observed_leverage is not None:
            _require_positive(self.observed_leverage, 'observed_leverage')
        _require_bool(self.exchange_query_ok, 'exchange_query_ok')
        if self.strategy_requested_leverage is not None:
            _require_positive(
                self.strategy_requested_leverage,
                'strategy_requested_leverage',
            )


@dataclass(frozen=True)
class LeverageDecision:
    symbol: str
    checkpoint: LeverageCheckpoint
    expected_leverage: float
    observed_leverage: float | None
    matches: bool
    exchange_query_ok: bool
    risk_action: LeverageRiskAction
    risk_action_allowed: bool
    allow_new_risk: bool
    allow_reduce: bool
    allow_close: bool
    manual_review_required: bool
    requested_leverage_change: bool
    strategy_may_change_leverage: bool
    reasons: tuple[str, ...]


def evaluate_leverage_checkpoint(check: LeverageCheck) -> LeverageDecision:
    reasons = []
    observed_present = check.observed_leverage is not None
    matches = bool(
        check.exchange_query_ok
        and observed_present
        and _is_close(check.expected_leverage, check.observed_leverage)
    )
    if not check.exchange_query_ok:
        reasons.append('exchange_query_unavailable')
    elif not observed_present:
        reasons.append('observed_leverage_missing')
    elif not matches:
        reasons.append('leverage_mismatch')

    requested_change = bool(
        check.strategy_requested_leverage is not None
        and not _is_close(
            check.strategy_requested_leverage,
            check.expected_leverage,
        )
    )
    if requested_change:
        reasons.append('strategy_leverage_change_forbidden')

    risk_action_allowed = check.risk_action in REDUCIBLE_ACTIONS
    if check.risk_action is LeverageRiskAction.HOLD:
        risk_action_allowed = matches
    elif check.risk_action in NEW_RISK_ACTIONS:
        risk_action_allowed = bool(matches and not requested_change)
    elif check.risk_action in REDUCIBLE_ACTIONS:
        risk_action_allowed = True

    allow_new_risk = bool(
        check.risk_action in NEW_RISK_ACTIONS
        and matches
        and not requested_change
    )
    manual_review_required = bool(reasons)
    return LeverageDecision(
        symbol=check.symbol,
        checkpoint=check.checkpoint,
        expected_leverage=float(check.expected_leverage),
        observed_leverage=(
            None if check.observed_leverage is None
            else float(check.observed_leverage)
        ),
        matches=matches,
        exchange_query_ok=check.exchange_query_ok,
        risk_action=check.risk_action,
        risk_action_allowed=risk_action_allowed,
        allow_new_risk=allow_new_risk,
        allow_reduce=True,
        allow_close=True,
        manual_review_required=manual_review_required,
        requested_leverage_change=requested_change,
        strategy_may_change_leverage=False,
        reasons=tuple(reasons),
    )


@dataclass(frozen=True)
class LeverageSymbolCycleDecision:
    symbol: str
    decisions: tuple[LeverageDecision, ...]
    observed_checkpoints: tuple[str, ...]
    missing_checkpoints: tuple[str, ...]
    expected_leverage: float | None
    consistent_leverage: bool
    allow_new_risk: bool
    reasons: tuple[str, ...]


@dataclass(frozen=True)
class LeverageCycleDecision:
    decisions: tuple[LeverageDecision, ...]
    required_symbols: tuple[str, ...]
    symbol_decisions: tuple[LeverageSymbolCycleDecision, ...]
    missing_checkpoints: tuple[str, ...]
    missing_by_symbol: tuple[tuple[str, tuple[str, ...]], ...]
    mixed_checkpoints: tuple[str, ...]
    allow_new_risk: bool
    allow_reduce: bool
    allow_close: bool
    manual_review_required: bool
    reasons: tuple[str, ...]


def evaluate_leverage_cycle(
    checks: Sequence[LeverageCheck],
    *,
    required_checkpoints: Sequence[str | LeverageCheckpoint] = LEVERAGE_CHECKPOINTS,
    required_symbols: Sequence[str] | None = None,
) -> LeverageCycleDecision:
    required = tuple(
        _enum_value(LeverageCheckpoint, checkpoint, 'required_checkpoint').value
        for checkpoint in required_checkpoints
    )
    if not required or len(set(required)) != len(required):
        raise ValueError('required checkpoints must be unique and non-empty')
    normalized_checks = tuple(checks)
    if not all(isinstance(check, LeverageCheck) for check in normalized_checks):
        raise ValueError('all leverage checks must be LeverageCheck instances')
    explicit_symbols = ()
    if required_symbols is not None:
        explicit_symbols = tuple(
            _require_text(symbol, 'required_symbol')
            for symbol in required_symbols
        )
        if not explicit_symbols or len(set(explicit_symbols)) != len(explicit_symbols):
            raise ValueError('required_symbols must be unique and non-empty')
    inferred_symbols = tuple(
        sorted({check.symbol for check in normalized_checks})
    )
    relevant_symbols = tuple(sorted(set(explicit_symbols).union(inferred_symbols)))
    if not relevant_symbols:
        return LeverageCycleDecision(
            decisions=(),
            required_symbols=(),
            symbol_decisions=(),
            missing_checkpoints=required,
            missing_by_symbol=(),
            mixed_checkpoints=(),
            allow_new_risk=False,
            allow_reduce=True,
            allow_close=True,
            manual_review_required=True,
            reasons=('no_leverage_checks',),
        )

    grouped = {
        symbol: tuple(
            sorted(
                (
                    check for check in normalized_checks
                    if check.symbol == symbol
                ),
                key=lambda check: (
                    required.index(check.checkpoint.value)
                    if check.checkpoint.value in required
                    else len(required),
                    check.checkpoint.value,
                ),
            )
        )
        for symbol in relevant_symbols
    }
    symbol_decisions = []
    flattened_decisions = []
    missing_by_symbol = []
    mixed_checkpoints = []
    reasons = []
    for symbol in relevant_symbols:
        symbol_checks = grouped[symbol]
        symbol_results = tuple(
            evaluate_leverage_checkpoint(check)
            for check in symbol_checks
        )
        flattened_decisions.extend(symbol_results)
        observed_values = [
            decision.checkpoint.value for decision in symbol_results
        ]
        observed_unique = tuple(dict.fromkeys(observed_values))
        symbol_missing = tuple(
            checkpoint for checkpoint in required
            if checkpoint not in observed_unique
        )
        if symbol_missing:
            missing_by_symbol.append((symbol, symbol_missing))
        symbol_reasons = [
            f'{symbol}:{reason}'
            for decision in symbol_results
            for reason in decision.reasons
        ]
        for checkpoint in symbol_missing:
            symbol_reasons.append(
                f'missing_leverage_checkpoint:{symbol}:{checkpoint}'
            )
        duplicate_checkpoints = tuple(
            checkpoint
            for checkpoint, count in Counter(observed_values).items()
            if count > 1
        )
        if duplicate_checkpoints:
            mixed_checkpoints.extend(
                f'{symbol}:{checkpoint}'
                for checkpoint in duplicate_checkpoints
            )
            symbol_reasons.append(
                f'mixed_checkpoint_records:{symbol}'
            )
        expected_values = [
            check.expected_leverage for check in symbol_checks
        ]
        expected_consistent = bool(
            expected_values
            and all(
                _is_close(value, expected_values[0])
                for value in expected_values[1:]
            )
        )
        if not expected_consistent:
            mixed_checkpoints.append(f'{symbol}:expected')
            symbol_reasons.append(
                f'expected_leverage_mixed:{symbol}'
            )
        observed_leverages = [
            check.observed_leverage
            for check in symbol_checks
            if check.observed_leverage is not None
        ]
        observed_consistent = bool(
            observed_leverages
            and all(
                _is_close(value, observed_leverages[0])
                for value in observed_leverages[1:]
            )
        )
        if observed_leverages and not observed_consistent:
            mixed_checkpoints.append(f'{symbol}:observed')
            symbol_reasons.append(
                f'observed_leverage_mixed:{symbol}'
            )
        symbol_allow = bool(
            not symbol_missing
            and expected_consistent
            and observed_consistent
            and all(
                decision.matches
                and decision.exchange_query_ok
                and not decision.requested_leverage_change
                for decision in symbol_results
            )
            and not duplicate_checkpoints
        )
        symbol_reasons = list(dict.fromkeys(symbol_reasons))
        if not symbol_results:
            symbol_reasons.append(f'no_checks_for_symbol:{symbol}')
        for reason in symbol_reasons:
            if reason not in reasons:
                reasons.append(reason)
        symbol_decisions.append(
            LeverageSymbolCycleDecision(
                symbol=symbol,
                decisions=symbol_results,
                observed_checkpoints=observed_unique,
                missing_checkpoints=symbol_missing,
                expected_leverage=(
                    float(expected_values[0]) if expected_values else None
                ),
                consistent_leverage=bool(
                    expected_consistent
                    and observed_consistent
                    and not duplicate_checkpoints
                    and all(decision.matches for decision in symbol_results)
                ),
                allow_new_risk=symbol_allow,
                reasons=tuple(symbol_reasons),
            )
        )

    if (
        len(relevant_symbols) == 1
        and explicit_symbols == ()
    ):
        missing_flat = symbol_decisions[0].missing_checkpoints
    else:
        missing_flat = tuple(
            f'{symbol}:{checkpoint}'
            for symbol, missing in missing_by_symbol
            for checkpoint in missing
        )
    if missing_by_symbol:
        reasons.append('required_leverage_checkpoint_missing')
    if mixed_checkpoints:
        reasons.append('mixed_leverage_cycle_records')
    unique_reasons = tuple(dict.fromkeys(reasons))
    return LeverageCycleDecision(
        decisions=tuple(flattened_decisions),
        required_symbols=relevant_symbols,
        symbol_decisions=tuple(symbol_decisions),
        missing_checkpoints=missing_flat,
        missing_by_symbol=tuple(missing_by_symbol),
        mixed_checkpoints=tuple(dict.fromkeys(mixed_checkpoints)),
        allow_new_risk=bool(
            not unique_reasons
            and all(
                symbol_decision.allow_new_risk
                for symbol_decision in symbol_decisions
            )
        ),
        allow_reduce=True,
        allow_close=True,
        manual_review_required=bool(unique_reasons),
        reasons=unique_reasons,
    )


@dataclass(frozen=True)
class DualPositionRequest:
    symbol: str
    existing_side: int
    candidate_side: int
    existing_signal_id: str
    candidate_signal_id: str
    existing_instance_id: str
    candidate_instance_id: str
    existing_mechanism: str
    candidate_mechanism: str
    existing_timeframe: str
    candidate_timeframe: str
    existing_evidence_id: str
    candidate_evidence_id: str
    existing_evidence_verified: bool
    candidate_evidence_verified: bool
    candidate_evidence_independent: bool
    existing_sample_size: int
    candidate_sample_size: int
    existing_remaining_expected_pnl_usdt: float
    existing_remaining_exit_cost_usdt: float
    existing_mark_to_market_pnl_usdt: float
    candidate_expected_gross_pnl_usdt: float
    candidate_entry_exit_cost_usdt: float
    candidate_incremental_holding_cost_usdt: float
    reduce_existing_fraction: float
    existing_reduce_cost_usdt: float
    existing_close_cost_usdt: float
    shared_budget_ok: bool

    def __post_init__(self):
        _require_text(self.symbol, 'symbol')
        _require_text(self.existing_signal_id, 'existing_signal_id')
        _require_text(self.candidate_signal_id, 'candidate_signal_id')
        _require_text(self.existing_instance_id, 'existing_instance_id')
        _require_text(self.candidate_instance_id, 'candidate_instance_id')
        _require_text(self.existing_mechanism, 'existing_mechanism')
        _require_text(self.candidate_mechanism, 'candidate_mechanism')
        _require_text(self.existing_timeframe, 'existing_timeframe')
        _require_text(self.candidate_timeframe, 'candidate_timeframe')
        _require_text(self.existing_evidence_id, 'existing_evidence_id')
        _require_text(self.candidate_evidence_id, 'candidate_evidence_id')
        if self.existing_side not in (-1, 1) or isinstance(self.existing_side, bool):
            raise ValueError('existing_side must be -1 or 1')
        if self.candidate_side not in (-1, 1) or isinstance(self.candidate_side, bool):
            raise ValueError('candidate_side must be -1 or 1')
        if self.existing_side == self.candidate_side:
            raise ValueError('candidate_side must oppose existing_side')
        _require_bool(
            self.existing_evidence_verified,
            'existing_evidence_verified',
        )
        _require_bool(
            self.candidate_evidence_verified,
            'candidate_evidence_verified',
        )
        _require_bool(
            self.candidate_evidence_independent,
            'candidate_evidence_independent',
        )
        _require_positive_integer(self.existing_sample_size, 'existing_sample_size')
        _require_positive_integer(self.candidate_sample_size, 'candidate_sample_size')
        _require_finite(
            self.existing_remaining_expected_pnl_usdt,
            'existing_remaining_expected_pnl_usdt',
        )
        _require_non_negative(
            self.existing_remaining_exit_cost_usdt,
            'existing_remaining_exit_cost_usdt',
        )
        _require_finite(
            self.existing_mark_to_market_pnl_usdt,
            'existing_mark_to_market_pnl_usdt',
        )
        _require_finite(
            self.candidate_expected_gross_pnl_usdt,
            'candidate_expected_gross_pnl_usdt',
        )
        _require_non_negative(
            self.candidate_entry_exit_cost_usdt,
            'candidate_entry_exit_cost_usdt',
        )
        _require_non_negative(
            self.candidate_incremental_holding_cost_usdt,
            'candidate_incremental_holding_cost_usdt',
        )
        _require_fraction(self.reduce_existing_fraction, 'reduce_existing_fraction')
        _require_non_negative(
            self.existing_reduce_cost_usdt,
            'existing_reduce_cost_usdt',
        )
        _require_non_negative(
            self.existing_close_cost_usdt,
            'existing_close_cost_usdt',
        )
        _require_bool(self.shared_budget_ok, 'shared_budget_ok')


@dataclass(frozen=True)
class DualPositionDecision:
    hold_both_allowed: bool
    selected_action: str
    reasons: tuple[str, ...]
    existing_net_if_held_usdt: float
    candidate_net_usdt: float
    hold_both_net_usdt: float
    reduce_existing_net_usdt: float
    close_existing_net_usdt: float
    incremental_hold_both_cost_usdt: float
    hold_both_vs_reduce_usdt: float
    hold_both_vs_close_usdt: float
    duplicate_or_independent_thesis: bool


def evaluate_dual_positions(request: DualPositionRequest) -> DualPositionDecision:
    existing_net = (
        request.existing_remaining_expected_pnl_usdt
        - request.existing_remaining_exit_cost_usdt
    )
    candidate_net = (
        request.candidate_expected_gross_pnl_usdt
        - request.candidate_entry_exit_cost_usdt
        - request.candidate_incremental_holding_cost_usdt
    )
    hold_both_net = existing_net + candidate_net
    reduce_existing_net = (
        (1.0 - request.reduce_existing_fraction) * existing_net
        - request.existing_reduce_cost_usdt
    )
    close_existing_net = -request.existing_close_cost_usdt

    duplicate_signal = (
        request.existing_signal_id == request.candidate_signal_id
        or request.existing_instance_id == request.candidate_instance_id
        or request.existing_evidence_id == request.candidate_evidence_id
    )
    same_thesis = (
        request.existing_mechanism == request.candidate_mechanism
        and request.existing_timeframe == request.candidate_timeframe
    )
    reasons = []
    if duplicate_signal:
        reasons.append('duplicate_signal')
    if (
        same_thesis
        or not request.candidate_evidence_independent
    ):
        reasons.append('meaningless_hedge_not_independent')
    if not request.existing_evidence_verified:
        reasons.append('existing_expectancy_unverified')
    if not request.candidate_evidence_verified:
        reasons.append('candidate_expectancy_unverified')
    if existing_net <= 0:
        reasons.append('existing_expectancy_not_positive')
        if request.existing_mark_to_market_pnl_usdt < 0:
            reasons.append('loss_masking_without_positive_existing_expectancy')
    if candidate_net <= 0:
        reasons.append('candidate_not_positive_after_incremental_cost')
    if not request.shared_budget_ok:
        reasons.append('shared_budget_unavailable')

    hold_both_allowed = not reasons
    scenarios = {
        'hold_both': hold_both_net,
        'reduce_existing': reduce_existing_net,
        'close_existing': close_existing_net,
    }
    if hold_both_allowed:
        eligible_scenarios = scenarios
    else:
        eligible_scenarios = {
            'reduce_existing': reduce_existing_net,
            'close_existing': close_existing_net,
        }
    safety_rank = {
        'close_existing': 0,
        'reduce_existing': 1,
        'hold_both': 2,
    }
    selected_action = min(
        eligible_scenarios,
        key=lambda key: (-eligible_scenarios[key], safety_rank[key]),
    )
    return DualPositionDecision(
        hold_both_allowed=hold_both_allowed,
        selected_action=selected_action,
        reasons=tuple(dict.fromkeys(reasons)),
        existing_net_if_held_usdt=existing_net,
        candidate_net_usdt=candidate_net,
        hold_both_net_usdt=hold_both_net,
        reduce_existing_net_usdt=reduce_existing_net,
        close_existing_net_usdt=close_existing_net,
        incremental_hold_both_cost_usdt=(
            request.candidate_entry_exit_cost_usdt
            + request.candidate_incremental_holding_cost_usdt
        ),
        hold_both_vs_reduce_usdt=hold_both_net - reduce_existing_net,
        hold_both_vs_close_usdt=hold_both_net - close_existing_net,
        duplicate_or_independent_thesis=bool(
            duplicate_signal
            or same_thesis
            or not request.candidate_evidence_independent
        ),
    )


class BatchAction(str, Enum):
    ENTRY = 'entry'
    ADD = 'add'
    PARTIAL_TAKE_PROFIT = 'partial_take_profit'
    DERISK = 'derisk'
    CLOSE = 'close'


@dataclass(frozen=True)
class PlannedBatch:
    batch_number: int
    max_notional_usdt: float
    max_risk_usdt: float

    def __post_init__(self):
        _require_positive_integer(self.batch_number, 'batch_number')
        _require_positive(self.max_notional_usdt, 'max_notional_usdt')
        _require_positive(self.max_risk_usdt, 'max_risk_usdt')


@dataclass(frozen=True)
class BatchPlan:
    plan_id: str
    symbol: str
    side: int
    max_batches: int
    total_risk_budget_usdt: float
    round_trip_cost_rate: float
    batches: tuple[PlannedBatch, ...]

    def __post_init__(self):
        _require_text(self.plan_id, 'plan_id')
        _require_text(self.symbol, 'symbol')
        if self.side not in (-1, 1) or isinstance(self.side, bool):
            raise ValueError('side must be -1 or 1')
        _require_positive_integer(self.max_batches, 'max_batches')
        if self.max_batches > 3:
            raise ValueError('max_batches cannot exceed 3')
        _require_positive(
            self.total_risk_budget_usdt,
            'total_risk_budget_usdt',
        )
        _require_non_negative(self.round_trip_cost_rate, 'round_trip_cost_rate')
        batches = tuple(self.batches)
        if len(batches) != self.max_batches:
            raise ValueError('batches must match max_batches')
        expected_numbers = tuple(range(1, self.max_batches + 1))
        observed_numbers = tuple(batch.batch_number for batch in batches)
        if observed_numbers != expected_numbers:
            raise ValueError('batches must be sequentially predeclared')
        if fsum(batch.max_risk_usdt for batch in batches) > (
            self.total_risk_budget_usdt + 1e-9
        ):
            raise ValueError('planned batch risk exceeds total risk budget')
        object.__setattr__(self, 'batches', batches)


@dataclass(frozen=True)
class BatchState:
    plan_id: str
    symbol: str
    side: int
    quantity: float
    average_entry_price: float | None
    stop_price: float | None
    planned_risk_usdt: float
    round_trip_cost_rate: float
    batches_filled: int
    used_evidence_ids: tuple[str, ...]
    realized_pnl_usdt: float = 0.0
    closed: bool = False

    def __post_init__(self):
        _require_text(self.plan_id, 'plan_id')
        _require_text(self.symbol, 'symbol')
        if self.side not in (-1, 1) or isinstance(self.side, bool):
            raise ValueError('side must be -1 or 1')
        _require_non_negative(self.quantity, 'quantity')
        _require_non_negative(self.planned_risk_usdt, 'planned_risk_usdt')
        _require_non_negative(self.round_trip_cost_rate, 'round_trip_cost_rate')
        if isinstance(self.batches_filled, bool) or self.batches_filled < 0:
            raise ValueError('batches_filled must be a non-negative integer')
        _require_finite(self.realized_pnl_usdt, 'realized_pnl_usdt')
        _require_bool(self.closed, 'closed')
        used = tuple(_require_text(item, 'used_evidence_id') for item in self.used_evidence_ids)
        if len(set(used)) != len(used):
            raise ValueError('used_evidence_ids must be unique')
        object.__setattr__(self, 'used_evidence_ids', used)
        if self.quantity == 0:
            if self.average_entry_price is not None or self.stop_price is not None:
                raise ValueError('flat state cannot retain average entry or stop')
            if abs(self.planned_risk_usdt) > 1e-12:
                raise ValueError('flat state cannot retain planned risk')
        else:
            _require_positive(self.average_entry_price, 'average_entry_price')
            _require_positive(self.stop_price, 'stop_price')
            if self.closed:
                raise ValueError('closed state cannot retain quantity')


def initial_batch_state(plan: BatchPlan) -> BatchState:
    return BatchState(
        plan_id=plan.plan_id,
        symbol=plan.symbol,
        side=plan.side,
        quantity=0.0,
        average_entry_price=None,
        stop_price=None,
        planned_risk_usdt=0.0,
        round_trip_cost_rate=plan.round_trip_cost_rate,
        batches_filled=0,
        used_evidence_ids=(),
        realized_pnl_usdt=0.0,
        closed=False,
    )


@dataclass(frozen=True)
class BatchEntryRequest:
    batch_number: int
    evidence_id: str
    evidence_verified: bool
    fill_price: float
    mark_price: float
    quantity: float
    stop_price: float

    def __post_init__(self):
        _require_positive_integer(self.batch_number, 'batch_number')
        _require_text(self.evidence_id, 'evidence_id')
        _require_bool(self.evidence_verified, 'evidence_verified')
        _require_positive(self.fill_price, 'fill_price')
        _require_positive(self.mark_price, 'mark_price')
        _require_positive(self.quantity, 'quantity')
        _require_positive(self.stop_price, 'stop_price')


@dataclass(frozen=True)
class BatchEntryDecision:
    allowed: bool
    action: str
    reasons: tuple[str, ...]
    recalculated_total_risk_usdt: float | None
    incremental_risk_usdt: float | None
    planned_batch_risk_limit_usdt: float
    plan_risk_remaining_usdt: float
    stop_widened: bool
    averaging_down: bool
    state_after: BatchState | None


def evaluate_batch_entry(
    plan: BatchPlan,
    state: BatchState,
    request: BatchEntryRequest,
) -> BatchEntryDecision:
    plan_risk_remaining = max(
        0.0,
        plan.total_risk_budget_usdt - state.planned_risk_usdt,
    )
    planned_batch = next(
        (
            item for item in plan.batches
            if item.batch_number == request.batch_number
        ),
        None,
    )
    planned_batch_limit = (
        0.0 if planned_batch is None else planned_batch.max_risk_usdt
    )
    reasons = []
    if state.plan_id != plan.plan_id or state.symbol != plan.symbol:
        reasons.append('state_plan_mismatch')
    if state.closed:
        reasons.append('plan_closed')
    if request.batch_number > 3:
        reasons.append('maximum_three_batches')
    if request.batch_number > plan.max_batches:
        reasons.append('batch_exceeds_plan')
    expected_batch = state.batches_filled + 1
    if request.batch_number != expected_batch:
        reasons.append('batch_out_of_sequence')
    if planned_batch is None:
        reasons.append('batch_not_predeclared')
    if not request.evidence_verified:
        reasons.append('unverified_evidence')
    if request.evidence_id in state.used_evidence_ids:
        reasons.append('evidence_not_new')
    if not _is_close(state.round_trip_cost_rate, plan.round_trip_cost_rate):
        reasons.append('plan_cost_rate_mismatch')
    if state.side != plan.side:
        reasons.append('state_side_mismatch')

    side = plan.side
    averaging_down = False
    if state.quantity > 0 and state.average_entry_price is not None:
        if side > 0:
            averaging_down = bool(
                request.fill_price + 1e-12 < state.average_entry_price
                or request.mark_price + 1e-12 < state.average_entry_price
            )
        else:
            averaging_down = bool(
                request.fill_price - 1e-12 > state.average_entry_price
                or request.mark_price - 1e-12 > state.average_entry_price
            )
        if averaging_down:
            reasons.append('averaging_down_forbidden')
        if side > 0 and request.mark_price < state.average_entry_price - 1e-12:
            reasons.append('loss_doubling_forbidden')
        if side < 0 and request.mark_price > state.average_entry_price + 1e-12:
            reasons.append('loss_doubling_forbidden')

    opening_stop_valid = (
        request.stop_price < request.fill_price
        if side > 0
        else request.stop_price > request.fill_price
    )
    if not opening_stop_valid:
        reasons.append('stop_on_wrong_side')

    stop_widened = False
    if state.stop_price is not None:
        if side > 0:
            stop_widened = request.stop_price < state.stop_price - 1e-12
        else:
            stop_widened = request.stop_price > state.stop_price + 1e-12
    if stop_widened:
        reasons.append('stop_widened')

    batch_notional = request.fill_price * request.quantity
    if planned_batch is not None and batch_notional > planned_batch.max_notional_usdt + 1e-9:
        reasons.append('planned_batch_notional_exceeded')

    new_quantity = state.quantity + request.quantity
    previous_average = state.average_entry_price or 0.0
    weighted_average = (
        previous_average * state.quantity
        + request.fill_price * request.quantity
    ) / new_quantity
    stop_distance = (
        weighted_average - request.stop_price
        if side > 0
        else request.stop_price - weighted_average
    )
    if stop_distance <= 0:
        reasons.append('aggregate_stop_invalid')
        recalculated_risk = None
        incremental_risk = None
    else:
        aggregate_notional = weighted_average * new_quantity
        recalculated_risk = (
            new_quantity * stop_distance
            + aggregate_notional * plan.round_trip_cost_rate
        )
        incremental_risk = recalculated_risk - state.planned_risk_usdt
        if planned_batch is not None and incremental_risk > planned_batch.max_risk_usdt + 1e-9:
            reasons.append('planned_batch_risk_exceeded')
        if recalculated_risk > plan.total_risk_budget_usdt + 1e-9:
            reasons.append('plan_total_risk_exceeded')

    if reasons:
        return BatchEntryDecision(
            allowed=False,
            action='rejected',
            reasons=tuple(dict.fromkeys(reasons)),
            recalculated_total_risk_usdt=recalculated_risk,
            incremental_risk_usdt=incremental_risk,
            planned_batch_risk_limit_usdt=planned_batch_limit,
            plan_risk_remaining_usdt=plan_risk_remaining,
            stop_widened=stop_widened,
            averaging_down=averaging_down,
            state_after=None,
        )

    updated = BatchState(
        plan_id=plan.plan_id,
        symbol=plan.symbol,
        side=side,
        quantity=new_quantity,
        average_entry_price=weighted_average,
        stop_price=request.stop_price,
        planned_risk_usdt=recalculated_risk,
        round_trip_cost_rate=plan.round_trip_cost_rate,
        batches_filled=request.batch_number,
        used_evidence_ids=state.used_evidence_ids + (request.evidence_id,),
        realized_pnl_usdt=state.realized_pnl_usdt,
        closed=False,
    )
    return BatchEntryDecision(
        allowed=True,
        action='entry' if request.batch_number == 1 else 'add',
        reasons=(),
        recalculated_total_risk_usdt=recalculated_risk,
        incremental_risk_usdt=incremental_risk,
        planned_batch_risk_limit_usdt=planned_batch_limit,
        plan_risk_remaining_usdt=max(
            0.0,
            plan.total_risk_budget_usdt - recalculated_risk,
        ),
        stop_widened=False,
        averaging_down=False,
        state_after=updated,
    )


@dataclass(frozen=True)
class PartialExitRequest:
    fraction: float
    current_price: float
    reason: str
    target_price: float | None = None

    def __post_init__(self):
        _require_fraction(self.fraction, 'fraction', allow_one=True)
        _require_positive(self.current_price, 'current_price')
        _require_text(self.reason, 'reason')
        if self.target_price is not None:
            _require_positive(self.target_price, 'target_price')
        valid_reasons = {'partial_take_profit', 'derisk', 'close', 'stop'}
        if self.reason not in valid_reasons:
            raise ValueError('invalid reduction reason')


@dataclass(frozen=True)
class PartialExitDecision:
    allowed: bool
    action: str
    reasons: tuple[str, ...]
    closed_fraction: float
    closed_quantity: float
    remaining_quantity: float
    gross_realized_pnl_usdt: float
    entry_cost_allocated_usdt: float
    exit_cost_usdt: float
    net_realized_pnl_usdt: float
    cumulative_realized_pnl_usdt: float
    stop_widened: bool
    state_after: BatchState | None


def evaluate_partial_exit(
    state: BatchState,
    request: PartialExitRequest,
) -> PartialExitDecision:
    if state.quantity <= 0 or state.closed:
        return PartialExitDecision(
            allowed=False,
            action=request.reason,
            reasons=('no_open_position',),
            closed_fraction=0.0,
            closed_quantity=0.0,
            remaining_quantity=state.quantity,
            gross_realized_pnl_usdt=0.0,
            entry_cost_allocated_usdt=0.0,
            exit_cost_usdt=0.0,
            net_realized_pnl_usdt=0.0,
            cumulative_realized_pnl_usdt=state.realized_pnl_usdt,
            stop_widened=False,
            state_after=None,
        )
    average_entry = state.average_entry_price
    reasons = []
    if request.reason == 'partial_take_profit':
        if request.fraction >= 1.0:
            reasons.append('partial_take_profit_must_be_partial')
        target = request.target_price
        if target is None:
            reasons.append('take_profit_target_missing')
        elif state.side > 0:
            if target <= average_entry:
                reasons.append('take_profit_target_not_profitable')
            if request.current_price < target:
                reasons.append('take_profit_target_not_reached')
        else:
            if target >= average_entry:
                reasons.append('take_profit_target_not_profitable')
            if request.current_price > target:
                reasons.append('take_profit_target_not_reached')
    if reasons:
        return PartialExitDecision(
            allowed=False,
            action=request.reason,
            reasons=tuple(dict.fromkeys(reasons)),
            closed_fraction=0.0,
            closed_quantity=0.0,
            remaining_quantity=state.quantity,
            gross_realized_pnl_usdt=0.0,
            entry_cost_allocated_usdt=0.0,
            exit_cost_usdt=0.0,
            net_realized_pnl_usdt=0.0,
            cumulative_realized_pnl_usdt=state.realized_pnl_usdt,
            stop_widened=False,
            state_after=None,
        )

    closed_quantity = min(state.quantity, state.quantity * request.fraction)
    remaining_quantity = max(0.0, state.quantity - closed_quantity)
    if remaining_quantity <= EXIT_EPSILON:
        remaining_quantity = 0.0
        closed_quantity = state.quantity
        closed_fraction = 1.0
    else:
        closed_fraction = closed_quantity / state.quantity
    gross_pnl = (
        state.side
        * (request.current_price - average_entry)
        * closed_quantity
    )
    entry_cost = (
        average_entry
        * closed_quantity
        * state.round_trip_cost_rate
        / 2.0
    )
    exit_cost = (
        request.current_price
        * closed_quantity
        * state.round_trip_cost_rate
        / 2.0
    )
    net_pnl = gross_pnl - entry_cost - exit_cost
    cumulative_pnl = state.realized_pnl_usdt + net_pnl
    if remaining_quantity == 0.0:
        state_after = BatchState(
            plan_id=state.plan_id,
            symbol=state.symbol,
            side=state.side,
            quantity=0.0,
            average_entry_price=None,
            stop_price=None,
            planned_risk_usdt=0.0,
            round_trip_cost_rate=state.round_trip_cost_rate,
            batches_filled=state.batches_filled,
            used_evidence_ids=state.used_evidence_ids,
            realized_pnl_usdt=cumulative_pnl,
            closed=True,
        )
    else:
        remaining_ratio = remaining_quantity / state.quantity
        state_after = BatchState(
            plan_id=state.plan_id,
            symbol=state.symbol,
            side=state.side,
            quantity=remaining_quantity,
            average_entry_price=average_entry,
            stop_price=state.stop_price,
            planned_risk_usdt=state.planned_risk_usdt * remaining_ratio,
            round_trip_cost_rate=state.round_trip_cost_rate,
            batches_filled=state.batches_filled,
            used_evidence_ids=state.used_evidence_ids,
            realized_pnl_usdt=cumulative_pnl,
            closed=False,
        )
    return PartialExitDecision(
        allowed=True,
        action=request.reason,
        reasons=(),
        closed_fraction=closed_fraction,
        closed_quantity=closed_quantity,
        remaining_quantity=remaining_quantity,
        gross_realized_pnl_usdt=gross_pnl,
        entry_cost_allocated_usdt=entry_cost,
        exit_cost_usdt=exit_cost,
        net_realized_pnl_usdt=net_pnl,
        cumulative_realized_pnl_usdt=cumulative_pnl,
        stop_widened=False,
        state_after=state_after,
    )


@dataclass(frozen=True)
class RiskSizingRequest:
    symbol: str
    side: int
    account_equity_usdt: float
    allowed_loss_usdt: float
    stop_rate: float
    round_trip_cost_rate: float
    price: float
    contract_unit: float
    lot: float
    minimum: float
    leverage: float
    available_margin_usdt: float
    minimum_cash_buffer_usdt: float
    exposure_cap_usdt: float
    existing_gross_exposure_usdt: float
    gap_move_rate: float
    top_level_depth_notional_usdt: float
    max_depth_participation: float = 1.0

    def __post_init__(self):
        _require_text(self.symbol, 'symbol')
        if self.side not in (-1, 1) or isinstance(self.side, bool):
            raise ValueError('side must be -1 or 1')
        _require_positive(self.account_equity_usdt, 'account_equity_usdt')
        _require_positive(self.allowed_loss_usdt, 'allowed_loss_usdt')
        _require_positive(self.stop_rate, 'stop_rate')
        _require_non_negative(self.round_trip_cost_rate, 'round_trip_cost_rate')
        _require_positive(self.price, 'price')
        _require_positive(self.contract_unit, 'contract_unit')
        _require_positive(self.lot, 'lot')
        _require_positive(self.minimum, 'minimum')
        _require_positive(self.leverage, 'leverage')
        _require_non_negative(self.available_margin_usdt, 'available_margin_usdt')
        _require_non_negative(
            self.minimum_cash_buffer_usdt,
            'minimum_cash_buffer_usdt',
        )
        _require_positive(self.exposure_cap_usdt, 'exposure_cap_usdt')
        _require_non_negative(
            self.existing_gross_exposure_usdt,
            'existing_gross_exposure_usdt',
        )
        _require_positive(self.gap_move_rate, 'gap_move_rate')
        _require_positive(
            self.top_level_depth_notional_usdt,
            'top_level_depth_notional_usdt',
        )
        _require_fraction(
            self.max_depth_participation,
            'max_depth_participation',
            allow_one=True,
        )
        minimum_steps = self.minimum / self.lot
        if not isclose(minimum_steps, round(minimum_steps), rel_tol=0.0, abs_tol=1e-9):
            raise ValueError('minimum must be aligned to lot')


@dataclass(frozen=True)
class RiskSizingDecision:
    approved: bool
    reasons: tuple[str, ...]
    formula_requested_notional_usdt: float
    formula: str
    constraint_caps_usdt: tuple[tuple[str, float], ...]
    binding_constraints: tuple[str, ...]
    raw_contracts: float
    rounded_contracts: float
    approved_contracts: float
    approved_notional_usdt: float
    planned_stop_risk_usdt: float
    gap_stress_loss_usdt: float
    margin_used_usdt: float
    cash_buffer_remaining_usdt: float
    exposure_after_usdt: float
    unit_value_usdt: float
    lot_value_usdt: float
    minimum_notional_usdt: float
    rounding_waste_usdt: float


def evaluate_risk_sizing(request: RiskSizingRequest) -> RiskSizingDecision:
    denominator = request.stop_rate + request.round_trip_cost_rate
    formula_notional = request.allowed_loss_usdt / max(1e-12, denominator)
    exposure_headroom = max(
        0.0,
        request.exposure_cap_usdt - request.existing_gross_exposure_usdt,
    )
    usable_margin = max(
        0.0,
        request.available_margin_usdt - request.minimum_cash_buffer_usdt,
    )
    margin_notional_cap = usable_margin * request.leverage
    gap_denominator = request.gap_move_rate + request.round_trip_cost_rate
    gap_notional_cap = (
        request.allowed_loss_usdt / gap_denominator
        if gap_denominator > 0
        else math.inf
    )
    depth_notional_cap = (
        request.top_level_depth_notional_usdt
        * request.max_depth_participation
    )
    constraint_caps = (
        ('riskFormula', formula_notional),
        ('exposureHeadroom', exposure_headroom),
        ('availableMargin', margin_notional_cap),
        ('gapStress', gap_notional_cap),
        ('liquidityDepth', depth_notional_cap),
    )
    final_cap = max(0.0, min(value for _, value in constraint_caps))
    sized = size_contract(
        request.price,
        request.stop_rate,
        request.allowed_loss_usdt,
        request.contract_unit,
        request.lot,
        request.minimum,
        capital=request.account_equity_usdt,
        gross_cap=final_cap,
        cost_rate=request.round_trip_cost_rate,
    )
    contracts = sized['contracts']
    notional = sized['notionalUsdt']
    planned_risk = notional * denominator
    gap_stress_loss = notional * gap_denominator
    margin_used = notional / request.leverage
    cash_after = request.available_margin_usdt - margin_used
    exposure_after = request.existing_gross_exposure_usdt + notional
    binding_constraints = tuple(
        name
        for name, cap in constraint_caps
        if name != 'riskFormula' and cap < formula_notional - 1e-9
    )

    reasons = []
    if contracts + 1e-12 < request.minimum or contracts <= 0:
        reasons.append('below_minimum_order')
    if notional > final_cap + 1e-9:
        reasons.append('constraint_cap_exceeded')
    if planned_risk > request.allowed_loss_usdt + 1e-9:
        reasons.append('allowed_loss_exceeded')
    if gap_stress_loss > request.allowed_loss_usdt + 1e-9:
        reasons.append('gap_stress_budget_exceeded')
    if exposure_after > request.exposure_cap_usdt + 1e-9:
        reasons.append('exposure_cap_exceeded')
    if margin_used > usable_margin + 1e-9:
        reasons.append('available_margin_exceeded')
    if cash_after + 1e-9 < request.minimum_cash_buffer_usdt:
        reasons.append('cash_buffer_breached')
    if notional > depth_notional_cap + 1e-9:
        reasons.append('liquidity_depth_exceeded')
    if not sized['feasible'] and sized['reason'] and sized['reason'] not in reasons:
        reasons.insert(0, sized['reason'])
    unique_reasons = tuple(dict.fromkeys(reasons))
    approved = not unique_reasons
    return RiskSizingDecision(
        approved=approved,
        reasons=unique_reasons,
        formula_requested_notional_usdt=formula_notional,
        formula='notional = allowedLoss / (stopRate + roundTripCostRate)',
        constraint_caps_usdt=constraint_caps,
        binding_constraints=binding_constraints,
        raw_contracts=sized['rawContracts'],
        rounded_contracts=contracts,
        approved_contracts=contracts if approved else 0.0,
        approved_notional_usdt=notional if approved else 0.0,
        planned_stop_risk_usdt=planned_risk if approved else 0.0,
        gap_stress_loss_usdt=gap_stress_loss if approved else 0.0,
        margin_used_usdt=margin_used if approved else 0.0,
        cash_buffer_remaining_usdt=cash_after if approved else request.available_margin_usdt,
        exposure_after_usdt=(
            exposure_after if approved else request.existing_gross_exposure_usdt
        ),
        unit_value_usdt=request.price * request.contract_unit,
        lot_value_usdt=request.price * request.contract_unit * request.lot,
        minimum_notional_usdt=request.price * request.contract_unit * request.minimum,
        rounding_waste_usdt=max(0.0, request.allowed_loss_usdt - planned_risk),
    )


@dataclass(frozen=True)
class RiskBudgetSignal:
    signal_id: str
    side: int
    entry_price: float
    exit_price: float
    stop_rate: float
    round_trip_cost_rate: float
    contract_unit: float
    lot: float
    minimum: float
    funding_cost_rate: float = 0.0

    def __post_init__(self):
        _require_text(self.signal_id, 'signal_id')
        if self.side not in (-1, 1) or isinstance(self.side, bool):
            raise ValueError('side must be -1 or 1')
        _require_positive(self.entry_price, 'entry_price')
        _require_positive(self.exit_price, 'exit_price')
        _require_positive(self.stop_rate, 'stop_rate')
        _require_non_negative(self.round_trip_cost_rate, 'round_trip_cost_rate')
        _require_positive(self.contract_unit, 'contract_unit')
        _require_positive(self.lot, 'lot')
        _require_positive(self.minimum, 'minimum')
        _require_finite(self.funding_cost_rate, 'funding_cost_rate')
        minimum_steps = self.minimum / self.lot
        if not isclose(minimum_steps, round(minimum_steps), rel_tol=0.0, abs_tol=1e-9):
            raise ValueError('minimum must be aligned to lot')


@dataclass(frozen=True)
class RiskBudgetTradeResult:
    signal_id: str
    taken: bool
    reason: str
    contracts: float
    notional_usdt: float
    planned_risk_usdt: float
    gross_pnl_usdt: float
    direct_cost_usdt: float
    funding_cost_usdt: float
    net_pnl_usdt: float
    equity_after_usdt: float
    realized_drawdown_usdt: float


@dataclass(frozen=True)
class RiskBudgetScenario:
    risk_fraction: float
    risk_budget_usdt: float
    trades_taken: int
    trades_skipped: int
    total_net_pnl_usdt: float
    final_equity_usdt: float
    max_drawdown_usdt: float
    max_drawdown_pct: float
    trades: tuple[RiskBudgetTradeResult, ...]


@dataclass(frozen=True)
class RiskBudgetComparison:
    initial_capital_usdt: float
    gross_cap_usdt: float
    baseline_risk_fraction: float
    same_signals: tuple[str, ...]
    scenarios: tuple[RiskBudgetScenario, ...]
    net_delta_vs_baseline_usdt: tuple[tuple[float, float], ...]
    drawdown_delta_vs_baseline_usdt: tuple[tuple[float, float], ...]
    formula: str


def run_risk_budget_comparison(
    signals: Sequence[RiskBudgetSignal],
    *,
    initial_capital_usdt: float = INITIAL_CAPITAL_USDT,
    risk_fractions: Sequence[float] = RISK_BUDGET_FRACTIONS,
    gross_cap_usdt: float = INITIAL_CAPITAL_USDT,
) -> RiskBudgetComparison:
    initial_capital = _require_positive(
        initial_capital_usdt,
        'initial_capital_usdt',
    )
    gross_cap = _require_positive(gross_cap_usdt, 'gross_cap_usdt')
    fractions = tuple(
        _require_fraction(fraction, 'risk_fraction', allow_one=True)
        for fraction in risk_fractions
    )
    if not fractions or len(set(fractions)) != len(fractions):
        raise ValueError('risk_fractions must be unique and non-empty')
    if BASELINE_RISK_FRACTION not in fractions:
        raise ValueError('baseline risk fraction 0.005 is required')
    ordered_signals = tuple(signals)
    signal_ids = tuple(signal.signal_id for signal in ordered_signals)
    if len(set(signal_ids)) != len(signal_ids):
        raise ValueError('signal_id values must be unique')

    scenarios = []
    for fraction in fractions:
        risk_budget = initial_capital * fraction
        equity = initial_capital
        peak_equity = initial_capital
        max_drawdown = 0.0
        max_drawdown_pct = 0.0
        trade_results = []
        for signal in ordered_signals:
            sized = size_contract(
                signal.entry_price,
                signal.stop_rate,
                risk_budget,
                signal.contract_unit,
                signal.lot,
                signal.minimum,
                capital=initial_capital,
                gross_cap=gross_cap,
                cost_rate=signal.round_trip_cost_rate,
            )
            if not sized['feasible']:
                trade_results.append(
                    RiskBudgetTradeResult(
                        signal_id=signal.signal_id,
                        taken=False,
                        reason=sized['reason'] or 'sizing_infeasible',
                        contracts=0.0,
                        notional_usdt=0.0,
                        planned_risk_usdt=0.0,
                        gross_pnl_usdt=0.0,
                        direct_cost_usdt=0.0,
                        funding_cost_usdt=0.0,
                        net_pnl_usdt=0.0,
                        equity_after_usdt=equity,
                        realized_drawdown_usdt=max(0.0, peak_equity - equity),
                    )
                )
                continue
            notional = sized['notionalUsdt']
            gross_return_rate = signal.side * (
                signal.exit_price / signal.entry_price - 1.0
            )
            gross_pnl = notional * gross_return_rate
            direct_cost = notional * signal.round_trip_cost_rate
            funding_cost = notional * signal.funding_cost_rate
            net_pnl = gross_pnl - direct_cost - funding_cost
            equity += net_pnl
            peak_equity = max(peak_equity, equity)
            drawdown = max(0.0, peak_equity - equity)
            drawdown_pct = (
                drawdown / peak_equity * 100.0
                if peak_equity > 0
                else 100.0
            )
            max_drawdown = max(max_drawdown, drawdown)
            max_drawdown_pct = max(max_drawdown_pct, drawdown_pct)
            trade_results.append(
                RiskBudgetTradeResult(
                    signal_id=signal.signal_id,
                    taken=True,
                    reason='approved',
                    contracts=sized['contracts'],
                    notional_usdt=notional,
                    planned_risk_usdt=sized['plannedRiskUsdt'],
                    gross_pnl_usdt=gross_pnl,
                    direct_cost_usdt=direct_cost,
                    funding_cost_usdt=funding_cost,
                    net_pnl_usdt=net_pnl,
                    equity_after_usdt=equity,
                    realized_drawdown_usdt=drawdown,
                )
            )
        scenarios.append(
            RiskBudgetScenario(
                risk_fraction=fraction,
                risk_budget_usdt=risk_budget,
                trades_taken=sum(trade.taken for trade in trade_results),
                trades_skipped=sum(not trade.taken for trade in trade_results),
                total_net_pnl_usdt=equity - initial_capital,
                final_equity_usdt=equity,
                max_drawdown_usdt=max_drawdown,
                max_drawdown_pct=max_drawdown_pct,
                trades=tuple(trade_results),
            )
        )

    baseline = next(
        scenario
        for scenario in scenarios
        if _is_close(scenario.risk_fraction, BASELINE_RISK_FRACTION)
    )
    net_deltas = tuple(
        (
            scenario.risk_fraction,
            scenario.total_net_pnl_usdt - baseline.total_net_pnl_usdt,
        )
        for scenario in scenarios
    )
    drawdown_deltas = tuple(
        (
            scenario.risk_fraction,
            scenario.max_drawdown_usdt - baseline.max_drawdown_usdt,
        )
        for scenario in scenarios
    )
    return RiskBudgetComparison(
        initial_capital_usdt=initial_capital,
        gross_cap_usdt=gross_cap,
        baseline_risk_fraction=BASELINE_RISK_FRACTION,
        same_signals=signal_ids,
        scenarios=tuple(scenarios),
        net_delta_vs_baseline_usdt=net_deltas,
        drawdown_delta_vs_baseline_usdt=drawdown_deltas,
        formula='riskBudget = initialCapital * riskFraction; net = notional * (signedReturn - roundTripCost - fundingCost)',
    )


@dataclass(frozen=True)
class PortfolioLimits:
    capital_usdt: float = INITIAL_CAPITAL_USDT
    trade_risk_usdt: float = 1.0
    total_risk_usdt: float = 4.0
    product_risk_usdt: float = 2.0
    correlated_group_risk_usdt: float = 2.0
    gross_exposure_usdt: float = DEFAULT_GROSS_EXPOSURE_USDT
    minimum_cash_buffer_usdt: float = DEFAULT_MINIMUM_CASH_BUFFER_USDT
    net_exposure_usdt: float | None = None
    correlation_groups: tuple[tuple[str, ...], ...] = DEFAULT_CORRELATION_GROUPS

    def __post_init__(self):
        _require_positive(self.capital_usdt, 'capital_usdt')
        _require_positive(self.trade_risk_usdt, 'trade_risk_usdt')
        _require_positive(self.total_risk_usdt, 'total_risk_usdt')
        _require_positive(self.product_risk_usdt, 'product_risk_usdt')
        _require_positive(
            self.correlated_group_risk_usdt,
            'correlated_group_risk_usdt',
        )
        _require_positive(self.gross_exposure_usdt, 'gross_exposure_usdt')
        _require_non_negative(
            self.minimum_cash_buffer_usdt,
            'minimum_cash_buffer_usdt',
        )
        if self.gross_exposure_usdt > self.capital_usdt + 1e-9:
            raise ValueError('gross exposure cannot exceed capital')
        required_buffer = self.capital_usdt * MINIMUM_CASH_BUFFER_FRACTION
        if self.minimum_cash_buffer_usdt < required_buffer - 1e-9:
            raise ValueError('cash buffer must be at least 30% of capital')
        if self.minimum_cash_buffer_usdt > self.capital_usdt + 1e-9:
            raise ValueError('cash buffer cannot exceed capital')
        if self.trade_risk_usdt > self.product_risk_usdt + 1e-9:
            raise ValueError('trade risk cannot exceed product risk limit')
        if self.product_risk_usdt > self.total_risk_usdt + 1e-9:
            raise ValueError('product risk cannot exceed total risk limit')
        if self.correlated_group_risk_usdt > self.total_risk_usdt + 1e-9:
            raise ValueError('group risk cannot exceed total risk limit')
        if self.net_exposure_usdt is not None:
            _require_non_negative(self.net_exposure_usdt, 'net_exposure_usdt')
            if self.net_exposure_usdt > self.gross_exposure_usdt + 1e-9:
                raise ValueError('net exposure limit cannot exceed gross limit')
        groups = []
        seen_symbols = set()
        for raw_group in self.correlation_groups:
            group = tuple(_require_text(symbol, 'group_symbol') for symbol in raw_group)
            if len(group) < 2 or len(set(group)) != len(group):
                raise ValueError('correlation groups need at least two unique symbols')
            if seen_symbols.intersection(group):
                raise ValueError('correlation groups cannot overlap')
            seen_symbols.update(group)
            groups.append(group)
        object.__setattr__(self, 'correlation_groups', tuple(groups))


DEFAULT_PORTFOLIO_LIMITS = PortfolioLimits()


@dataclass(frozen=True)
class PortfolioPosition:
    instance_id: str
    symbol: str
    side: int
    notional_usdt: float
    planned_risk_usdt: float
    leverage: float

    def __post_init__(self):
        _require_text(self.instance_id, 'instance_id')
        _require_text(self.symbol, 'symbol')
        if self.side not in (-1, 1) or isinstance(self.side, bool):
            raise ValueError('side must be -1 or 1')
        _require_positive(self.notional_usdt, 'notional_usdt')
        _require_positive(self.planned_risk_usdt, 'planned_risk_usdt')
        _require_positive(self.leverage, 'leverage')


@dataclass(frozen=True)
class PortfolioViolation:
    code: str
    subject: str
    observed: float
    limit: float


@dataclass(frozen=True)
class PortfolioMetrics:
    capital_usdt: float
    gross_exposure_usdt: float
    long_exposure_usdt: float
    short_exposure_usdt: float
    signed_net_exposure_usdt: float
    absolute_net_exposure_usdt: float
    gross_margin_used_usdt: float
    available_cash_buffer_usdt: float
    available_cash_buffer_pct: float
    total_planned_risk_usdt: float
    product_risk_usdt: tuple[tuple[str, float], ...]
    correlated_group_risk_usdt: tuple[tuple[str, float], ...]


@dataclass(frozen=True)
class PortfolioEvaluation:
    valid: bool
    violations: tuple[PortfolioViolation, ...]
    metrics: PortfolioMetrics
    headroom_usdt: tuple[tuple[str, float], ...]


def evaluate_portfolio(
    positions: Sequence[PortfolioPosition],
    *,
    limits: PortfolioLimits = DEFAULT_PORTFOLIO_LIMITS,
) -> PortfolioEvaluation:
    if not isinstance(limits, PortfolioLimits):
        raise ValueError('limits must be PortfolioLimits')
    ordered_positions = tuple(sorted(
        positions,
        key=lambda position: (
            position.instance_id,
            position.symbol,
            position.side,
            position.notional_usdt,
            position.planned_risk_usdt,
            position.leverage,
        ),
    ))
    violations = []
    instance_counts = Counter(
        position.instance_id for position in ordered_positions
    )
    for instance_id, count in sorted(instance_counts.items()):
        if count > 1:
            violations.append(
                PortfolioViolation(
                    code='duplicate_instance',
                    subject=instance_id,
                    observed=float(count),
                    limit=1.0,
                )
            )
    for position in ordered_positions:
        if position.planned_risk_usdt > limits.trade_risk_usdt + 1e-9:
            violations.append(
                PortfolioViolation(
                    code='trade_risk',
                    subject=position.instance_id,
                    observed=position.planned_risk_usdt,
                    limit=limits.trade_risk_usdt,
                )
            )

    gross_exposure = fsum(
        position.notional_usdt for position in ordered_positions
    )
    long_exposure = fsum(
        position.notional_usdt
        for position in ordered_positions
        if position.side > 0
    )
    short_exposure = fsum(
        position.notional_usdt
        for position in ordered_positions
        if position.side < 0
    )
    signed_net = long_exposure - short_exposure
    absolute_net = abs(signed_net)
    gross_margin = fsum(
        position.notional_usdt / position.leverage
        for position in ordered_positions
    )
    cash_buffer = limits.capital_usdt - gross_margin
    cash_buffer_pct = (
        cash_buffer / limits.capital_usdt * 100.0
        if limits.capital_usdt > 0
        else 0.0
    )
    total_risk = fsum(
        position.planned_risk_usdt for position in ordered_positions
    )
    product_risk = Counter()
    for position in ordered_positions:
        product_risk[position.symbol] += position.planned_risk_usdt
    group_risk = []
    for group in limits.correlation_groups:
        group_symbols = frozenset(group)
        observed = fsum(
            position.planned_risk_usdt
            for position in ordered_positions
            if position.symbol in group_symbols
        )
        label = '|'.join(group)
        group_risk.append((label, observed))

    if total_risk > limits.total_risk_usdt + 1e-9:
        violations.append(
            PortfolioViolation(
                code='total_risk',
                subject='portfolio',
                observed=total_risk,
                limit=limits.total_risk_usdt,
            )
        )
    for symbol, observed in sorted(product_risk.items()):
        if observed > limits.product_risk_usdt + 1e-9:
            violations.append(
                PortfolioViolation(
                    code='product_risk',
                    subject=symbol,
                    observed=observed,
                    limit=limits.product_risk_usdt,
                )
            )
    for label, observed in group_risk:
        if observed > limits.correlated_group_risk_usdt + 1e-9:
            violations.append(
                PortfolioViolation(
                    code='correlated_group_risk',
                    subject=label,
                    observed=observed,
                    limit=limits.correlated_group_risk_usdt,
                )
            )
    if gross_exposure > limits.gross_exposure_usdt + 1e-9:
        violations.append(
            PortfolioViolation(
                code='gross_exposure',
                subject='portfolio',
                observed=gross_exposure,
                limit=limits.gross_exposure_usdt,
            )
        )
    if (
        limits.net_exposure_usdt is not None
        and absolute_net > limits.net_exposure_usdt + 1e-9
    ):
        violations.append(
            PortfolioViolation(
                code='net_exposure',
                subject='portfolio',
                observed=absolute_net,
                limit=limits.net_exposure_usdt,
            )
        )
    if cash_buffer < limits.minimum_cash_buffer_usdt - 1e-9:
        violations.append(
            PortfolioViolation(
                code='cash_buffer',
                subject='portfolio',
                observed=cash_buffer,
                limit=limits.minimum_cash_buffer_usdt,
            )
        )

    headroom = [
        ('grossExposure', limits.gross_exposure_usdt - gross_exposure),
        ('totalRisk', limits.total_risk_usdt - total_risk),
        ('cashBuffer', cash_buffer - limits.minimum_cash_buffer_usdt),
    ]
    if limits.net_exposure_usdt is not None:
        headroom.append(
            ('netExposure', limits.net_exposure_usdt - absolute_net)
        )
    for symbol, observed in sorted(product_risk.items()):
        headroom.append(
            (f'productRisk:{symbol}', limits.product_risk_usdt - observed)
        )
    for label, observed in group_risk:
        headroom.append(
            (
                f'correlatedGroupRisk:{label}',
                limits.correlated_group_risk_usdt - observed,
            )
        )
    metrics = PortfolioMetrics(
        capital_usdt=limits.capital_usdt,
        gross_exposure_usdt=gross_exposure,
        long_exposure_usdt=long_exposure,
        short_exposure_usdt=short_exposure,
        signed_net_exposure_usdt=signed_net,
        absolute_net_exposure_usdt=absolute_net,
        gross_margin_used_usdt=gross_margin,
        available_cash_buffer_usdt=cash_buffer,
        available_cash_buffer_pct=cash_buffer_pct,
        total_planned_risk_usdt=total_risk,
        product_risk_usdt=tuple(sorted(product_risk.items())),
        correlated_group_risk_usdt=tuple(group_risk),
    )
    return PortfolioEvaluation(
        valid=not violations,
        violations=tuple(violations),
        metrics=metrics,
        headroom_usdt=tuple(headroom),
    )


@dataclass(frozen=True)
class PortfolioAdmissionDecision:
    allowed: bool
    reasons: tuple[str, ...]
    binding_constraints: tuple[str, ...]
    candidate: PortfolioPosition
    before: PortfolioEvaluation
    after: PortfolioEvaluation


def evaluate_portfolio_admission(
    candidate: PortfolioPosition,
    existing: Sequence[PortfolioPosition] = (),
    *,
    limits: PortfolioLimits = DEFAULT_PORTFOLIO_LIMITS,
) -> PortfolioAdmissionDecision:
    existing_positions = tuple(existing)
    before = evaluate_portfolio(existing_positions, limits=limits)
    if not before.valid:
        reasons = ('existing_portfolio_invalid',) + tuple(
            dict.fromkeys(
                violation.code for violation in before.violations
            )
        )
        return PortfolioAdmissionDecision(
            allowed=False,
            reasons=tuple(dict.fromkeys(reasons)),
            binding_constraints=tuple(
                dict.fromkeys(
                    violation.code for violation in before.violations
                )
            ),
            candidate=candidate,
            before=before,
            after=before,
        )
    if any(
        position.instance_id == candidate.instance_id
        for position in existing_positions
    ):
        return PortfolioAdmissionDecision(
            allowed=False,
            reasons=('duplicate_instance',),
            binding_constraints=('duplicate_instance',),
            candidate=candidate,
            before=before,
            after=before,
        )
    after = evaluate_portfolio(
        existing_positions + (candidate,),
        limits=limits,
    )
    reasons = tuple(
        dict.fromkeys(violation.code for violation in after.violations)
    )
    return PortfolioAdmissionDecision(
        allowed=after.valid,
        reasons=reasons,
        binding_constraints=reasons,
        candidate=candidate,
        before=before,
        after=after,
    )


class CircuitLevel(str, Enum):
    NORMAL = 'normal'
    RISK_REDUCED = 'risk_reduced'
    DAILY_PAUSED = 'daily_paused'
    WEEKLY_PAUSED = 'weekly_paused'
    OPEN_HALTED = 'open_halted'
    PROTECTED = 'protected'


class OperationalFault(str, Enum):
    DISCONNECT = 'disconnect'
    MARKET_STALE = 'market_stale'
    BALANCE_MISMATCH = 'balance_mismatch'
    POSITION_MISMATCH = 'position_mismatch'
    EXTERNAL_LEVERAGE_CHANGE = 'external_leverage_change'
    DUPLICATE_ORDER = 'duplicate_order'
    EXTREME_SLIPPAGE = 'extreme_slippage'
    INSUFFICIENT_MARGIN = 'insufficient_margin'


OPERATIONAL_FAULTS = tuple(fault.value for fault in OperationalFault)
SEVERE_OPERATIONAL_FAULTS = frozenset({
    OperationalFault.BALANCE_MISMATCH,
    OperationalFault.POSITION_MISMATCH,
    OperationalFault.EXTERNAL_LEVERAGE_CHANGE,
    OperationalFault.DUPLICATE_ORDER,
    OperationalFault.EXTREME_SLIPPAGE,
    OperationalFault.INSUFFICIENT_MARGIN,
})


@dataclass(frozen=True)
class CircuitMetrics:
    equity_usdt: float
    day_start_equity_usdt: float
    week_start_equity_usdt: float
    peak_equity_usdt: float
    operational_faults: tuple[OperationalFault | str, ...] = ()
    manual_reset_approved: bool = False
    manual_reset_reference: str = ''

    def __post_init__(self):
        _require_positive(self.equity_usdt, 'equity_usdt')
        _require_positive(self.day_start_equity_usdt, 'day_start_equity_usdt')
        _require_positive(self.week_start_equity_usdt, 'week_start_equity_usdt')
        _require_positive(self.peak_equity_usdt, 'peak_equity_usdt')
        if self.peak_equity_usdt + 1e-9 < self.equity_usdt:
            raise ValueError('peak_equity_usdt cannot be below equity_usdt')
        _require_bool(self.manual_reset_approved, 'manual_reset_approved')
        if not isinstance(self.manual_reset_reference, str):
            raise ValueError('manual_reset_reference must be a string')
        normalized_faults = tuple(
            _enum_value(OperationalFault, fault, 'operational_fault')
            for fault in self.operational_faults
        )
        object.__setattr__(self, 'operational_faults', normalized_faults)


@dataclass(frozen=True)
class CircuitDecision:
    level: CircuitLevel
    previous_level: CircuitLevel | None
    transitioned: bool
    reasons: tuple[str, ...]
    daily_loss_pct: float
    weekly_loss_pct: float
    drawdown_pct: float
    risk_multiplier: float
    allow_new_risk: bool
    allow_hold: bool
    allow_reduce: bool
    allow_close: bool
    reduce_only_mode: bool
    manual_review_required: bool
    manual_reset_required: bool
    latched: bool
    manual_reset_performed: bool


_CIRCUIT_SEVERITY = {
    CircuitLevel.NORMAL: 0,
    CircuitLevel.RISK_REDUCED: 1,
    CircuitLevel.DAILY_PAUSED: 2,
    CircuitLevel.WEEKLY_PAUSED: 3,
    CircuitLevel.OPEN_HALTED: 4,
    CircuitLevel.PROTECTED: 5,
}


def evaluate_circuit_breaker(
    metrics: CircuitMetrics,
    *,
    previous: CircuitDecision | None = None,
) -> CircuitDecision:
    daily_loss_pct = max(
        0.0,
        (metrics.day_start_equity_usdt - metrics.equity_usdt)
        / metrics.day_start_equity_usdt
        * 100.0,
    )
    weekly_loss_pct = max(
        0.0,
        (metrics.week_start_equity_usdt - metrics.equity_usdt)
        / metrics.week_start_equity_usdt
        * 100.0,
    )
    drawdown_pct = max(
        0.0,
        (metrics.peak_equity_usdt - metrics.equity_usdt)
        / metrics.peak_equity_usdt
        * 100.0,
    )
    active_faults = tuple(dict.fromkeys(metrics.operational_faults))
    severe_faults = tuple(
        fault for fault in active_faults
        if fault in SEVERE_OPERATIONAL_FAULTS
    )
    previous_latched = bool(
        previous is not None
        and (previous.latched or previous.manual_reset_required)
    )
    reset_conditions_met = bool(
        metrics.manual_reset_approved
        and metrics.manual_reset_reference.strip()
        and not active_faults
        and drawdown_pct < DRAWDOWN_PROTECT_PCT - 1e-12
    )
    manual_reset_performed = previous_latched and reset_conditions_met
    latch_persists = previous_latched and not reset_conditions_met
    current_latched = bool(
        severe_faults
        or drawdown_pct >= DRAWDOWN_PROTECT_PCT - 1e-12
        or latch_persists
    )
    manual_reset_required = bool(
        current_latched or severe_faults
    )

    reasons = []
    if drawdown_pct >= DRAWDOWN_PROTECT_PCT - 1e-12:
        reasons.append('drawdown_10pct_protection')
    if severe_faults:
        reasons.extend(
            f'severe_operational_fault:{fault.value}'
            for fault in severe_faults
        )
    if latch_persists:
        reasons.append('manual_reset_latch')
    if active_faults:
        reasons.extend(
            f'operational_fault:{fault.value}'
            for fault in active_faults
        )
    if drawdown_pct >= DRAWDOWN_OPEN_HALT_PCT - 1e-12:
        reasons.append('drawdown_8pct_open_halt')
    if weekly_loss_pct >= WEEKLY_LOSS_PAUSE_PCT - 1e-12:
        reasons.append('weekly_loss_3pct_pause')
    if daily_loss_pct >= DAILY_LOSS_PAUSE_PCT - 1e-12:
        reasons.append('daily_loss_1_5pct_pause')
    if drawdown_pct >= DRAWDOWN_RISK_REDUCTION_PCT - 1e-12:
        reasons.append('drawdown_5pct_risk_reduction')

    candidate_levels = [CircuitLevel.NORMAL]
    if drawdown_pct >= DRAWDOWN_RISK_REDUCTION_PCT - 1e-12:
        candidate_levels.append(CircuitLevel.RISK_REDUCED)
    if daily_loss_pct >= DAILY_LOSS_PAUSE_PCT - 1e-12:
        candidate_levels.append(CircuitLevel.DAILY_PAUSED)
    if weekly_loss_pct >= WEEKLY_LOSS_PAUSE_PCT - 1e-12:
        candidate_levels.append(CircuitLevel.WEEKLY_PAUSED)
    if drawdown_pct >= DRAWDOWN_OPEN_HALT_PCT - 1e-12:
        candidate_levels.append(CircuitLevel.OPEN_HALTED)
    if current_latched or active_faults:
        candidate_levels.append(CircuitLevel.PROTECTED)
    level = max(candidate_levels, key=lambda item: _CIRCUIT_SEVERITY[item])
    allow_new_risk = level in {
        CircuitLevel.NORMAL,
        CircuitLevel.RISK_REDUCED,
    }
    risk_multiplier = (
        RISK_REDUCTION_MULTIPLIER
        if drawdown_pct >= DRAWDOWN_RISK_REDUCTION_PCT - 1e-12
        else 1.0
    )
    manual_review_required = bool(
        reasons
        or level in {CircuitLevel.PROTECTED, CircuitLevel.OPEN_HALTED}
    )
    previous_level = None if previous is None else previous.level
    unique_reasons = tuple(dict.fromkeys(reasons))
    return CircuitDecision(
        level=level,
        previous_level=previous_level,
        transitioned=previous_level is not None and previous_level is not level,
        reasons=unique_reasons,
        daily_loss_pct=daily_loss_pct,
        weekly_loss_pct=weekly_loss_pct,
        drawdown_pct=drawdown_pct,
        risk_multiplier=risk_multiplier,
        allow_new_risk=allow_new_risk,
        allow_hold=True,
        allow_reduce=True,
        allow_close=True,
        reduce_only_mode=not allow_new_risk,
        manual_review_required=manual_review_required,
        manual_reset_required=manual_reset_required,
        latched=current_latched,
        manual_reset_performed=manual_reset_performed,
    )


class ExitFamily(str, Enum):
    FIXED_STOP = 'fixed_stop'
    ATR_STOP = 'atr_stop'
    SUPPORT_RESISTANCE_FAILURE = 'support_resistance_failure'
    TRAILING_TAKE_PROFIT = 'trailing_take_profit'
    PARTIAL_TAKE_PROFIT = 'partial_take_profit'
    TIME_EXIT = 'time_exit'
    MARKET_REGIME_CHANGE = 'market_regime_change'
    SIGNAL_DECAY = 'signal_decay'


EXIT_FAMILIES = tuple(family.value for family in ExitFamily)


@dataclass(frozen=True)
class ExitBar:
    time: int | float
    open: float
    high: float
    low: float
    close: float
    atr: float
    support: float
    resistance: float
    regime: str
    signal_strength: float
    funding_cost_rate: float = 0.0

    def __post_init__(self):
        if not _finite(self.time):
            raise ValueError('time must be finite')
        _require_positive(self.open, 'open')
        _require_positive(self.high, 'high')
        _require_positive(self.low, 'low')
        _require_positive(self.close, 'close')
        _require_positive(self.atr, 'atr')
        _require_positive(self.support, 'support')
        _require_positive(self.resistance, 'resistance')
        _require_text(self.regime, 'regime')
        _require_finite(self.signal_strength, 'signal_strength')
        _require_finite(self.funding_cost_rate, 'funding_cost_rate')
        if self.low > min(self.open, self.close) + 1e-12:
            raise ValueError('low cannot exceed open or close')
        if self.high < max(self.open, self.close) - 1e-12:
            raise ValueError('high cannot be below open or close')
        if self.support > self.resistance + 1e-12:
            raise ValueError('support cannot exceed resistance')


@dataclass(frozen=True)
class PartialTakeProfit:
    target_price: float
    fraction: float

    def __post_init__(self):
        _require_positive(self.target_price, 'target_price')
        _require_fraction(self.fraction, 'fraction', allow_one=True)


@dataclass(frozen=True)
class ExitTrade:
    trade_id: str
    symbol: str
    side: int
    entry_time: int | float
    entry_price: float
    stop_price: float
    notional_usdt: float
    round_trip_cost_rate_per_side: float
    entry_regime: str
    bars: tuple[ExitBar, ...]
    atr_stop_multiple: float = 1.5
    trailing_activation_rate: float = 0.03
    trailing_distance_rate: float = 0.02
    partial_take_profits: tuple[PartialTakeProfit, ...] = ()
    time_exit_bars: int = 12
    signal_decay_threshold: float = 0.2

    def __post_init__(self):
        _require_text(self.trade_id, 'trade_id')
        _require_text(self.symbol, 'symbol')
        if self.side not in (-1, 1) or isinstance(self.side, bool):
            raise ValueError('side must be -1 or 1')
        if not _finite(self.entry_time):
            raise ValueError('entry_time must be finite')
        _require_positive(self.entry_price, 'entry_price')
        _require_positive(self.stop_price, 'stop_price')
        _require_positive(self.notional_usdt, 'notional_usdt')
        _require_non_negative(
            self.round_trip_cost_rate_per_side,
            'round_trip_cost_rate_per_side',
        )
        _require_text(self.entry_regime, 'entry_regime')
        _require_positive(self.atr_stop_multiple, 'atr_stop_multiple')
        _require_non_negative(
            self.trailing_activation_rate,
            'trailing_activation_rate',
        )
        _require_positive(
            self.trailing_distance_rate,
            'trailing_distance_rate',
        )
        _require_positive_integer(self.time_exit_bars, 'time_exit_bars')
        _require_finite(self.signal_decay_threshold, 'signal_decay_threshold')
        if self.side > 0 and self.stop_price >= self.entry_price:
            raise ValueError('long stop must be below entry')
        if self.side < 0 and self.stop_price <= self.entry_price:
            raise ValueError('short stop must be above entry')
        bars = tuple(self.bars)
        if not bars:
            raise ValueError('at least one future bar is required')
        previous_time = self.entry_time
        for bar in bars:
            if bar.time <= previous_time:
                raise ValueError('bars must follow entry_time in strict order')
            previous_time = bar.time
        targets = tuple(self.partial_take_profits)
        if targets:
            earlier_target = None
            for target in targets:
                if self.side > 0 and target.target_price <= self.entry_price:
                    raise ValueError('long take-profit target must exceed entry')
                if self.side < 0 and target.target_price >= self.entry_price:
                    raise ValueError('short take-profit target must be below entry')
                if earlier_target is not None:
                    if self.side > 0 and target.target_price <= earlier_target:
                        raise ValueError('long take-profit targets must ascend')
                    if self.side < 0 and target.target_price >= earlier_target:
                        raise ValueError('short take-profit targets must descend')
                earlier_target = target.target_price
            if fsum(target.fraction for target in targets) > 1.0 + 1e-9:
                raise ValueError('partial take-profit fractions exceed one')
        object.__setattr__(self, 'bars', bars)
        object.__setattr__(self, 'partial_take_profits', targets)


@dataclass(frozen=True)
class ExitFill:
    time: int | float
    price: float
    quantity: float
    reason: str
    gross_pnl_usdt: float
    exit_cost_usdt: float


@dataclass(frozen=True)
class ExitStopRecord:
    time: int | float | None
    phase: str
    stop_price: float


@dataclass(frozen=True)
class ExitTradeResult:
    family: ExitFamily
    trade_id: str
    exit_reason: str
    exit_time: int | float
    exit_price: float
    bars_held: int
    initial_notional_usdt: float
    gross_pnl_usdt: float
    entry_cost_usdt: float
    exit_cost_usdt: float
    funding_cost_usdt: float
    net_pnl_usdt: float
    net_return_pct: float
    fills: tuple[ExitFill, ...]
    stop_history: tuple[ExitStopRecord, ...]
    final_stop_price: float
    stop_widened: bool
    stop_widening_blocked_count: int


@dataclass(frozen=True)
class ExitFamilyResult:
    family: ExitFamily
    trade_count: int
    gross_pnl_usdt: float
    entry_cost_usdt: float
    exit_cost_usdt: float
    funding_cost_usdt: float
    net_pnl_usdt: float
    net_return_pct: float
    trades: tuple[ExitTradeResult, ...]


@dataclass(frozen=True)
class ExitFamilyComparison:
    family: ExitFamily
    baseline_family: ExitFamily
    delta_net_pnl_usdt: float
    delta_net_return_pct: float


@dataclass(frozen=True)
class ExitComparison:
    baseline_family: ExitFamily
    variants: tuple[ExitFamilyResult, ...]
    comparisons: tuple[ExitFamilyComparison, ...]
    same_entries: bool
    same_sizing: bool
    same_cost_model: bool
    same_funding_schedule: bool


def _apply_tighter_stop(current_stop, candidate, side):
    if not math.isfinite(candidate) or candidate <= 0:
        return current_stop, False
    if side > 0:
        if candidate > current_stop + EXIT_EPSILON:
            return candidate, False
        if candidate < current_stop - EXIT_EPSILON:
            return current_stop, True
    else:
        if candidate < current_stop - EXIT_EPSILON:
            return candidate, False
        if candidate > current_stop + EXIT_EPSILON:
            return current_stop, True
    return current_stop, False


def _simulate_exit_family(
    trade: ExitTrade,
    family: ExitFamily,
) -> ExitTradeResult:
    initial_quantity = trade.notional_usdt / trade.entry_price
    remaining_quantity = initial_quantity
    current_stop = trade.stop_price
    entry_cost = (
        trade.notional_usdt * trade.round_trip_cost_rate_per_side
    )
    gross_pnl = 0.0
    exit_cost = 0.0
    funding_cost = 0.0
    fills = []
    stop_history = [
        ExitStopRecord(
            time=trade.entry_time,
            phase='initial',
            stop_price=current_stop,
        )
    ]
    widening_blocked = 0
    trailing_extreme = trade.entry_price
    trailing_active = False
    partial_triggered = [False] * len(trade.partial_take_profits)
    final_reason = ''
    final_time = trade.bars[-1].time
    final_price = trade.bars[-1].close
    bars_held = 0

    for bar_index, bar in enumerate(trade.bars):
        if remaining_quantity <= EXIT_EPSILON:
            break
        bars_held = bar_index + 1
        quantity_at_bar_start = remaining_quantity
        funding_cost += (
            quantity_at_bar_start
            * trade.entry_price
            * bar.funding_cost_rate
        )

        stop_fill_price = None
        stop_reason = ''
        if trade.side > 0:
            if bar.open <= current_stop + EXIT_EPSILON:
                stop_fill_price = bar.open
                stop_reason = 'gap_stop'
            elif bar.low <= current_stop + EXIT_EPSILON:
                stop_fill_price = current_stop
                stop_reason = 'stop_loss'
        else:
            if bar.open >= current_stop - EXIT_EPSILON:
                stop_fill_price = bar.open
                stop_reason = 'gap_stop'
            elif bar.high >= current_stop - EXIT_EPSILON:
                stop_fill_price = current_stop
                stop_reason = 'stop_loss'

        if stop_fill_price is not None:
            trade_pnl = (
                trade.side
                * (stop_fill_price - trade.entry_price)
                * remaining_quantity
            )
            fill_cost = (
                stop_fill_price
                * remaining_quantity
                * trade.round_trip_cost_rate_per_side
            )
            gross_pnl += trade_pnl
            exit_cost += fill_cost
            fills.append(
                ExitFill(
                    time=bar.time,
                    price=stop_fill_price,
                    quantity=remaining_quantity,
                    reason=stop_reason,
                    gross_pnl_usdt=trade_pnl,
                    exit_cost_usdt=fill_cost,
                )
            )
            remaining_quantity = 0.0
            final_reason = stop_reason
            final_time = bar.time
            final_price = stop_fill_price
            break

        if family is ExitFamily.PARTIAL_TAKE_PROFIT:
            for target_index, target in enumerate(trade.partial_take_profits):
                if partial_triggered[target_index]:
                    continue
                target_reached = (
                    bar.high >= target.target_price - EXIT_EPSILON
                    if trade.side > 0
                    else bar.low <= target.target_price + EXIT_EPSILON
                )
                if not target_reached:
                    continue
                if trade.side > 0:
                    fill_price = max(bar.open, target.target_price)
                else:
                    fill_price = min(bar.open, target.target_price)
                close_quantity = min(
                    remaining_quantity,
                    initial_quantity * target.fraction,
                )
                if close_quantity <= EXIT_EPSILON:
                    partial_triggered[target_index] = True
                    continue
                trade_pnl = (
                    trade.side
                    * (fill_price - trade.entry_price)
                    * close_quantity
                )
                fill_cost = (
                    fill_price
                    * close_quantity
                    * trade.round_trip_cost_rate_per_side
                )
                gross_pnl += trade_pnl
                exit_cost += fill_cost
                fills.append(
                    ExitFill(
                        time=bar.time,
                        price=fill_price,
                        quantity=close_quantity,
                        reason='partial_take_profit',
                        gross_pnl_usdt=trade_pnl,
                        exit_cost_usdt=fill_cost,
                    )
                )
                partial_triggered[target_index] = True
                remaining_quantity -= close_quantity
                if remaining_quantity <= EXIT_EPSILON:
                    remaining_quantity = 0.0
                    break
            if remaining_quantity == 0.0:
                final_reason = 'partial_take_profit_complete'
                final_time = bar.time
                final_price = fills[-1].price
                break

        close_reason = ''
        if family is ExitFamily.SUPPORT_RESISTANCE_FAILURE:
            if trade.side > 0 and bar.close < bar.support - EXIT_EPSILON:
                close_reason = 'support_failure'
            elif trade.side < 0 and bar.close > bar.resistance + EXIT_EPSILON:
                close_reason = 'resistance_failure'
        elif family is ExitFamily.TIME_EXIT and bars_held >= trade.time_exit_bars:
            close_reason = 'time_exit'
        elif (
            family is ExitFamily.MARKET_REGIME_CHANGE
            and bar.regime != trade.entry_regime
        ):
            close_reason = 'market_regime_change'
        elif (
            family is ExitFamily.SIGNAL_DECAY
            and bar.signal_strength <= trade.signal_decay_threshold + EXIT_EPSILON
        ):
            close_reason = 'signal_decay'

        if close_reason:
            trade_pnl = (
                trade.side
                * (bar.close - trade.entry_price)
                * remaining_quantity
            )
            fill_cost = (
                bar.close
                * remaining_quantity
                * trade.round_trip_cost_rate_per_side
            )
            gross_pnl += trade_pnl
            exit_cost += fill_cost
            fills.append(
                ExitFill(
                    time=bar.time,
                    price=bar.close,
                    quantity=remaining_quantity,
                    reason=close_reason,
                    gross_pnl_usdt=trade_pnl,
                    exit_cost_usdt=fill_cost,
                )
            )
            remaining_quantity = 0.0
            final_reason = close_reason
            final_time = bar.time
            final_price = bar.close
            break

        if family is ExitFamily.ATR_STOP:
            candidate_stop = (
                bar.close - trade.atr_stop_multiple * bar.atr
                if trade.side > 0
                else bar.close + trade.atr_stop_multiple * bar.atr
            )
            new_stop, blocked = _apply_tighter_stop(
                current_stop,
                candidate_stop,
                trade.side,
            )
            if blocked:
                widening_blocked += 1
            if not _is_close(new_stop, current_stop):
                current_stop = new_stop
                stop_history.append(
                    ExitStopRecord(
                        time=bar.time,
                        phase='atr_tighten',
                        stop_price=current_stop,
                    )
                )
        elif family is ExitFamily.TRAILING_TAKE_PROFIT:
            if trade.side > 0:
                trailing_extreme = max(trailing_extreme, bar.high)
                if trailing_extreme >= (
                    trade.entry_price * (1.0 + trade.trailing_activation_rate)
                ) - EXIT_EPSILON:
                    trailing_active = True
                candidate_stop = (
                    trailing_extreme
                    - trade.entry_price * trade.trailing_distance_rate
                )
            else:
                trailing_extreme = min(trailing_extreme, bar.low)
                if trailing_extreme <= (
                    trade.entry_price * (1.0 - trade.trailing_activation_rate)
                ) + EXIT_EPSILON:
                    trailing_active = True
                candidate_stop = (
                    trailing_extreme
                    + trade.entry_price * trade.trailing_distance_rate
                )
            if trailing_active:
                new_stop, blocked = _apply_tighter_stop(
                    current_stop,
                    candidate_stop,
                    trade.side,
                )
                if blocked:
                    widening_blocked += 1
                if not _is_close(new_stop, current_stop):
                    current_stop = new_stop
                    stop_history.append(
                        ExitStopRecord(
                            time=bar.time,
                            phase='trailing_tighten',
                            stop_price=current_stop,
                        )
                    )

    if remaining_quantity > EXIT_EPSILON:
        last_bar = trade.bars[bars_held - 1]
        trade_pnl = (
            trade.side
            * (last_bar.close - trade.entry_price)
            * remaining_quantity
        )
        fill_cost = (
            last_bar.close
            * remaining_quantity
            * trade.round_trip_cost_rate_per_side
        )
        gross_pnl += trade_pnl
        exit_cost += fill_cost
        fills.append(
            ExitFill(
                time=last_bar.time,
                price=last_bar.close,
                quantity=remaining_quantity,
                reason='end_of_data',
                gross_pnl_usdt=trade_pnl,
                exit_cost_usdt=fill_cost,
            )
        )
        remaining_quantity = 0.0
        final_reason = 'end_of_data'
        final_time = last_bar.time
        final_price = last_bar.close

    net_pnl = gross_pnl - entry_cost - exit_cost - funding_cost
    return ExitTradeResult(
        family=family,
        trade_id=trade.trade_id,
        exit_reason=final_reason,
        exit_time=final_time,
        exit_price=final_price,
        bars_held=bars_held,
        initial_notional_usdt=trade.notional_usdt,
        gross_pnl_usdt=gross_pnl,
        entry_cost_usdt=entry_cost,
        exit_cost_usdt=exit_cost,
        funding_cost_usdt=funding_cost,
        net_pnl_usdt=net_pnl,
        net_return_pct=net_pnl / trade.notional_usdt * 100.0,
        fills=tuple(fills),
        stop_history=tuple(stop_history),
        final_stop_price=current_stop,
        stop_widened=False,
        stop_widening_blocked_count=widening_blocked,
    )


def compare_exit_families(
    trades: Sequence[ExitTrade],
    *,
    families: Sequence[ExitFamily | str] = EXIT_FAMILIES,
) -> ExitComparison:
    ordered_trades = tuple(trades)
    if not ordered_trades:
        raise ValueError('at least one exit trade is required')
    trade_ids = tuple(trade.trade_id for trade in ordered_trades)
    if len(set(trade_ids)) != len(trade_ids):
        raise ValueError('trade_id values must be unique')
    normalized_families = tuple(
        _enum_value(ExitFamily, family, 'exit_family')
        for family in families
    )
    if len(set(normalized_families)) != len(normalized_families):
        raise ValueError('exit families must be unique')
    if ExitFamily.FIXED_STOP not in normalized_families:
        raise ValueError('fixed_stop baseline is required')
    initial_notional = fsum(trade.notional_usdt for trade in ordered_trades)
    results = []
    for family in normalized_families:
        trade_results = tuple(
            _simulate_exit_family(trade, family)
            for trade in ordered_trades
        )
        gross_pnl = fsum(result.gross_pnl_usdt for result in trade_results)
        entry_cost = fsum(result.entry_cost_usdt for result in trade_results)
        exit_cost = fsum(result.exit_cost_usdt for result in trade_results)
        funding_cost = fsum(result.funding_cost_usdt for result in trade_results)
        net_pnl = fsum(result.net_pnl_usdt for result in trade_results)
        results.append(
            ExitFamilyResult(
                family=family,
                trade_count=len(trade_results),
                gross_pnl_usdt=gross_pnl,
                entry_cost_usdt=entry_cost,
                exit_cost_usdt=exit_cost,
                funding_cost_usdt=funding_cost,
                net_pnl_usdt=net_pnl,
                net_return_pct=net_pnl / initial_notional * 100.0,
                trades=trade_results,
            )
        )
    baseline = next(
        result for result in results
        if result.family is ExitFamily.FIXED_STOP
    )
    comparisons = tuple(
        ExitFamilyComparison(
            family=result.family,
            baseline_family=ExitFamily.FIXED_STOP,
            delta_net_pnl_usdt=result.net_pnl_usdt - baseline.net_pnl_usdt,
            delta_net_return_pct=(
                result.net_return_pct - baseline.net_return_pct
            ),
        )
        for result in results
    )
    return ExitComparison(
        baseline_family=ExitFamily.FIXED_STOP,
        variants=tuple(results),
        comparisons=comparisons,
        same_entries=True,
        same_sizing=True,
        same_cost_model=True,
        same_funding_schedule=True,
    )


@dataclass(frozen=True)
class TradeOpportunity:
    opportunity_id: str
    strategy_id: str
    signal_id: str
    instance_id: str
    symbol: str
    side: int
    notional_usdt: float
    planned_risk_usdt: float
    leverage: float
    expected_net_usdt: float
    uncertainty_usdt: float
    holding_hours: float
    correlation: float
    liquidity: float
    reliability: float
    estimated_execution_cost_usdt: float
    market_regime: str
    regime_fit: float
    executable: bool
    evidence_verified: bool
    data_fresh: bool
    evidence_id: str
    opposite_independent_evidence: bool | None = None

    def __post_init__(self):
        _require_text(self.opportunity_id, 'opportunity_id')
        _require_text(self.strategy_id, 'strategy_id')
        _require_text(self.signal_id, 'signal_id')
        _require_text(self.instance_id, 'instance_id')
        _require_text(self.symbol, 'symbol')
        _require_text(self.market_regime, 'market_regime')
        _require_text(self.evidence_id, 'evidence_id')
        if self.side not in (-1, 1) or isinstance(self.side, bool):
            raise ValueError('side must be -1 or 1')
        _require_positive(self.notional_usdt, 'notional_usdt')
        _require_positive(self.planned_risk_usdt, 'planned_risk_usdt')
        _require_positive(self.leverage, 'leverage')
        _require_finite(self.expected_net_usdt, 'expected_net_usdt')
        _require_non_negative(self.uncertainty_usdt, 'uncertainty_usdt')
        _require_positive(self.holding_hours, 'holding_hours')
        correlation = _require_finite(self.correlation, 'correlation')
        if not -1.0 <= correlation <= 1.0:
            raise ValueError('correlation must be within [-1, 1]')
        liquidity = _require_fraction(
            self.liquidity,
            'liquidity',
            allow_one=True,
            allow_zero=True,
        )
        reliability = _require_fraction(
            self.reliability,
            'reliability',
            allow_one=True,
            allow_zero=True,
        )
        del liquidity, reliability
        _require_non_negative(
            self.estimated_execution_cost_usdt,
            'estimated_execution_cost_usdt',
        )
        _require_fraction(
            self.regime_fit,
            'regime_fit',
            allow_one=True,
            allow_zero=True,
        )
        _require_bool(self.executable, 'executable')
        _require_bool(self.evidence_verified, 'evidence_verified')
        _require_bool(self.data_fresh, 'data_fresh')
        if self.opposite_independent_evidence is not None:
            _require_bool(
                self.opposite_independent_evidence,
                'opposite_independent_evidence',
            )


@dataclass(frozen=True)
class QueueDecisionRecord:
    status: str
    opportunity_id: str
    strategy_id: str
    signal_id: str
    rank: int | None
    incremental_account_value_usdt: float
    risk_adjusted_expected_net_usdt: float
    round3_score: float
    reasons: tuple[str, ...]
    binding_constraints: tuple[str, ...]
    displaced_by: tuple[str, ...]
    competing_selected_ids: tuple[str, ...]
    position: PortfolioPosition | None


@dataclass(frozen=True)
class OpportunityQueueDecision:
    selected: tuple[QueueDecisionRecord, ...]
    displaced: tuple[QueueDecisionRecord, ...]
    rejected: tuple[QueueDecisionRecord, ...]
    final_portfolio: PortfolioEvaluation
    current_regime: str | None
    ranking_formula: str
    value_formula: str


def _opportunity_economics(opportunity: TradeOpportunity, current_regime):
    risk_adjusted = (
        opportunity.expected_net_usdt
        - UNCERTAINTY_MULTIPLIER * opportunity.uncertainty_usdt
    )
    annual_rate = COST_POLICY['capitalOpportunityAnnual']
    capital_opportunity_cost = (
        opportunity.notional_usdt
        * annual_rate
        * opportunity.holding_hours
        / (365.0 * 24.0)
    )
    correlation_charge = (
        CORRELATION_RISK_CHARGE_RATE
        * max(0.0, opportunity.correlation)
        * opportunity.planned_risk_usdt
    )
    regime_admissible = bool(
        current_regime is not None
        and opportunity.market_regime == current_regime
    )
    effective_regime_fit = (
        opportunity.regime_fit if regime_admissible else 0.0
    )
    regime_charge = (
        REGIME_MISFIT_CHARGE_RATE
        * (1.0 - effective_regime_fit)
        * max(0.0, opportunity.expected_net_usdt)
    )
    incremental_value = (
        risk_adjusted
        - capital_opportunity_cost
        - correlation_charge
        - regime_charge
    )
    gate_pass = bool(
        opportunity.expected_net_usdt > 0
        and risk_adjusted > 0
        and opportunity.executable
        and opportunity.data_fresh
        and regime_admissible
    )
    scored = score_opportunity(
        expected_net_usdt=opportunity.expected_net_usdt,
        potential_loss_usdt=opportunity.planned_risk_usdt,
        spread_cost_usdt=opportunity.estimated_execution_cost_usdt,
        reliability=opportunity.reliability,
        liquidity=opportunity.liquidity,
        correlation=opportunity.correlation,
        holding_hours=opportunity.holding_hours,
        marginal_risk_usdt=(
            opportunity.planned_risk_usdt
            * (1.0 + 0.25 * max(0.0, opportunity.correlation))
        ),
        gate_pass=gate_pass,
        triggered=opportunity.executable,
    )
    return {
        'riskAdjustedExpectedNetUsdt': risk_adjusted,
        'capitalOpportunityCostUsdt': capital_opportunity_cost,
        'correlationChargeUsdt': correlation_charge,
        'regimeChargeUsdt': regime_charge,
        'effectiveRegimeFit': effective_regime_fit,
        'incrementalAccountValueUsdt': incremental_value,
        'gatePass': gate_pass,
        'round3Score': scored['score'],
        'round3Eligible': scored['eligible'],
        'regimeAdmissible': regime_admissible,
    }


def _canonical_opportunity_key(opportunity: TradeOpportunity):
    return (
        opportunity.opportunity_id,
        opportunity.strategy_id,
        opportunity.signal_id,
        opportunity.instance_id,
        opportunity.symbol,
        opportunity.side,
        opportunity.notional_usdt,
        opportunity.planned_risk_usdt,
        opportunity.leverage,
        opportunity.expected_net_usdt,
        opportunity.uncertainty_usdt,
        opportunity.holding_hours,
        opportunity.correlation,
        opportunity.liquidity,
        opportunity.reliability,
        opportunity.estimated_execution_cost_usdt,
        opportunity.market_regime,
        opportunity.regime_fit,
        opportunity.executable,
        opportunity.evidence_verified,
        opportunity.data_fresh,
        opportunity.evidence_id,
        opportunity.opposite_independent_evidence is None,
        bool(opportunity.opposite_independent_evidence),
    )


def rank_opportunity_queue(
    opportunities: Sequence[TradeOpportunity],
    *,
    existing_positions: Sequence[PortfolioPosition] = (),
    existing_signal_ids: Sequence[str] = (),
    existing_evidence_ids: Sequence[str] = (),
    current_regime: str | None = None,
    limits: PortfolioLimits = DEFAULT_PORTFOLIO_LIMITS,
) -> OpportunityQueueDecision:
    if current_regime is not None:
        current_regime = _require_text(current_regime, 'current_regime')
    ordered_candidates = tuple(
        sorted(opportunities, key=_canonical_opportunity_key)
    )
    existing_tuple = tuple(sorted(
        existing_positions,
        key=lambda position: (
            position.instance_id,
            position.symbol,
            position.side,
            position.notional_usdt,
            position.planned_risk_usdt,
            position.leverage,
        ),
    ))
    existing_signals = frozenset(
        _require_text(signal_id, 'existing_signal_id')
        for signal_id in existing_signal_ids
    )
    existing_evidence = frozenset(
        _require_text(evidence_id, 'existing_evidence_id')
        for evidence_id in existing_evidence_ids
    )
    existing_instance_ids = {
        position.instance_id for position in existing_tuple
    }

    opportunity_counts = Counter(
        opportunity.opportunity_id for opportunity in ordered_candidates
    )
    signal_counts = Counter(
        opportunity.signal_id for opportunity in ordered_candidates
    )
    instance_counts = Counter(
        opportunity.instance_id for opportunity in ordered_candidates
    )
    evidence_counts = Counter(
        opportunity.evidence_id for opportunity in ordered_candidates
    )
    leverage_by_symbol = {}
    for position in existing_tuple:
        values = leverage_by_symbol.setdefault(position.symbol, [])
        values.append(position.leverage)
    for opportunity in ordered_candidates:
        values = leverage_by_symbol.setdefault(opportunity.symbol, [])
        values.append(opportunity.leverage)
    inconsistent_symbols = {
        symbol
        for symbol, values in leverage_by_symbol.items()
        if values and any(not _is_close(value, values[0]) for value in values[1:])
    }
    existing_portfolio = evaluate_portfolio(existing_tuple, limits=limits)

    preassessments = []
    for opportunity in ordered_candidates:
        economics = _opportunity_economics(opportunity, current_regime)
        position = PortfolioPosition(
            instance_id=opportunity.instance_id,
            symbol=opportunity.symbol,
            side=opportunity.side,
            notional_usdt=opportunity.notional_usdt,
            planned_risk_usdt=opportunity.planned_risk_usdt,
            leverage=opportunity.leverage,
        )
        reasons = []
        if not existing_portfolio.valid:
            reasons.append('existing_portfolio_invalid')
        if opportunity_counts[opportunity.opportunity_id] > 1:
            reasons.append('duplicate_opportunity_id')
        if signal_counts[opportunity.signal_id] > 1 or (
            opportunity.signal_id in existing_signals
        ):
            reasons.append('duplicate_signal')
        if instance_counts[opportunity.instance_id] > 1 or (
            opportunity.instance_id in existing_instance_ids
        ):
            reasons.append('duplicate_instance')
        if evidence_counts[opportunity.evidence_id] > 1 or (
            opportunity.evidence_id in existing_evidence
        ):
            reasons.append('duplicate_evidence')
        if opportunity.symbol in inconsistent_symbols:
            reasons.append('product_leverage_inconsistent')
        if not opportunity.executable:
            reasons.append('not_executable')
        if not opportunity.data_fresh:
            reasons.append('data_not_fresh')
        if not opportunity.evidence_verified:
            reasons.append('evidence_unverified')
        if current_regime is None:
            reasons.append('current_regime_unknown')
        elif opportunity.market_regime != current_regime:
            reasons.append('market_regime_mismatch')
        if opportunity.expected_net_usdt <= 0:
            reasons.append('expected_net_not_positive')
        if economics['riskAdjustedExpectedNetUsdt'] <= 0:
            reasons.append('risk_adjusted_expected_net_not_positive')
        if economics['incrementalAccountValueUsdt'] <= 0:
            reasons.append('incremental_account_value_not_positive')
        opposite_existing = any(
            position.symbol == opportunity.symbol
            and position.side != opportunity.side
            for position in existing_tuple
        )
        if opposite_existing and opportunity.opposite_independent_evidence is not True:
            reasons.append('opposite_position_requires_independent_evidence')
        admission = evaluate_portfolio_admission(
            position,
            existing_tuple,
            limits=limits,
        )
        if not admission.allowed and existing_portfolio.valid:
            reasons.extend(admission.binding_constraints)
        unique_reasons = tuple(dict.fromkeys(reasons))
        preassessments.append({
            'opportunity': opportunity,
            'position': position,
            'economics': economics,
            'soloReasons': unique_reasons,
        })

    eligible = [
        item for item in preassessments
        if not item['soloReasons']
    ]
    eligible.sort(
        key=lambda item: (
            -item['economics']['incrementalAccountValueUsdt'],
            -item['economics']['riskAdjustedExpectedNetUsdt'],
            -item['economics']['round3Score'],
            item['opportunity'].holding_hours,
            _canonical_opportunity_key(item['opportunity']),
        )
    )
    for rank, item in enumerate(eligible, 1):
        item['rank'] = rank

    selected_positions = list(existing_tuple)
    selected_records = []
    displaced_records = []
    for item in eligible:
        opportunity = item['opportunity']
        position = item['position']
        economics = item['economics']
        opposite_selected = tuple(
            record.opportunity_id
            for record in selected_records
            if record.position is not None
            and record.position.symbol == opportunity.symbol
            and record.position.side != opportunity.side
        )
        if (
            opposite_selected
            and opportunity.opposite_independent_evidence is not True
        ):
            displaced_records.append(
                QueueDecisionRecord(
                    status='displaced',
                    opportunity_id=opportunity.opportunity_id,
                    strategy_id=opportunity.strategy_id,
                    signal_id=opportunity.signal_id,
                    rank=item['rank'],
                    incremental_account_value_usdt=economics[
                        'incrementalAccountValueUsdt'
                    ],
                    risk_adjusted_expected_net_usdt=economics[
                        'riskAdjustedExpectedNetUsdt'
                    ],
                    round3_score=economics['round3Score'],
                    reasons=('opposite_position_requires_independent_evidence',),
                    binding_constraints=(
                        'opposite_position_requires_independent_evidence',
                    ),
                    displaced_by=opposite_selected,
                    competing_selected_ids=tuple(
                        record.opportunity_id for record in selected_records
                    ),
                    position=None,
                )
            )
            continue
        admission = evaluate_portfolio_admission(
            position,
            selected_positions,
            limits=limits,
        )
        if admission.allowed:
            selected_positions.append(position)
            selected_records.append(
                QueueDecisionRecord(
                    status='selected',
                    opportunity_id=opportunity.opportunity_id,
                    strategy_id=opportunity.strategy_id,
                    signal_id=opportunity.signal_id,
                    rank=item['rank'],
                    incremental_account_value_usdt=economics[
                        'incrementalAccountValueUsdt'
                    ],
                    risk_adjusted_expected_net_usdt=economics[
                        'riskAdjustedExpectedNetUsdt'
                    ],
                    round3_score=economics['round3Score'],
                    reasons=(
                        'positive_incremental_account_value',
                        'market_regime_admissible',
                        'portfolio_admission_passed',
                    ),
                    binding_constraints=(),
                    displaced_by=(),
                    competing_selected_ids=(),
                    position=position,
                )
            )
            continue

        blockers = []
        for selected_record in selected_records:
            other_positions = tuple(
                record.position
                for record in selected_records
                if record.opportunity_id != selected_record.opportunity_id
                and record.position is not None
            )
            test_admission = evaluate_portfolio_admission(
                position,
                existing_tuple + other_positions,
                limits=limits,
            )
            if test_admission.allowed:
                blockers.append(selected_record.opportunity_id)
        displaced_records.append(
            QueueDecisionRecord(
                status='displaced',
                opportunity_id=opportunity.opportunity_id,
                strategy_id=opportunity.strategy_id,
                signal_id=opportunity.signal_id,
                rank=item['rank'],
                incremental_account_value_usdt=economics[
                    'incrementalAccountValueUsdt'
                ],
                risk_adjusted_expected_net_usdt=economics[
                    'riskAdjustedExpectedNetUsdt'
                ],
                round3_score=economics['round3Score'],
                reasons=admission.reasons,
                binding_constraints=admission.binding_constraints,
                displaced_by=tuple(blockers),
                competing_selected_ids=tuple(
                    record.opportunity_id for record in selected_records
                ),
                position=None,
            )
        )

    rejected_records = []
    for item in preassessments:
        if not item['soloReasons']:
            continue
        opportunity = item['opportunity']
        economics = item['economics']
        rejected_records.append(
            QueueDecisionRecord(
                status='rejected',
                opportunity_id=opportunity.opportunity_id,
                strategy_id=opportunity.strategy_id,
                signal_id=opportunity.signal_id,
                rank=None,
                incremental_account_value_usdt=economics[
                    'incrementalAccountValueUsdt'
                ],
                risk_adjusted_expected_net_usdt=economics[
                    'riskAdjustedExpectedNetUsdt'
                ],
                round3_score=economics['round3Score'],
                reasons=item['soloReasons'],
                binding_constraints=item['soloReasons'],
                displaced_by=(),
                competing_selected_ids=tuple(
                    record.opportunity_id for record in selected_records
                ),
                position=None,
            )
        )
    final_portfolio = evaluate_portfolio(
        selected_positions,
        limits=limits,
    )
    return OpportunityQueueDecision(
        selected=tuple(sorted(
            selected_records,
            key=lambda record: (
                record.rank,
                record.opportunity_id,
            ),
        )),
        displaced=tuple(sorted(
            displaced_records,
            key=lambda record: (
                record.rank,
                record.opportunity_id,
            ),
        )),
        rejected=tuple(sorted(
            rejected_records,
            key=lambda record: record.opportunity_id,
        )),
        final_portfolio=final_portfolio,
        current_regime=current_regime,
        ranking_formula='descending incrementalAccountValueUsdt, then risk-adjusted net, round3 score, shorter occupancy and canonical identifiers',
        value_formula=(
            'incrementalAccountValueUsdt = expectedNetUsdt - uncertaintyUsdt '
            '- capitalOpportunityCostUsdt - correlationChargeUsdt - regimeChargeUsdt; '
            'regimeChargeUsdt zeroes regime_fit when current_regime is missing or mismatched'
        ),
    )


class PromotionStage(str, Enum):
    L0 = 'L0'
    L1 = 'L1'
    L2 = 'L2'
    L3 = 'L3'
    L4 = 'L4'
    L5 = 'L5'


PROMOTION_STAGES = tuple(stage.value for stage in PromotionStage)
STAGE_RANK = {stage: index for index, stage in enumerate(PromotionStage)}

PROMOTION_STAGE_CHECKS = {
    PromotionStage.L0: (
        'economicMechanism',
        'testableRule',
    ),
    PromotionStage.L1: (
        'dataQuality',
        'costAdjustedBacktest',
        'benchmark',
    ),
    PromotionStage.L2: (
        'rollingOutOfSample',
        'costStress',
        'parameterStability',
        'regimes',
        'removeBest',
        'doubleCost',
        'monthlyConcentration',
        'annualConcentration',
        'capital200Applicability',
        'independentSamples',
        'multiplicitySelectionBias',
    ),
    PromotionStage.L3: (
        'newLiveMarketSignals',
        'observedAfterFreeze',
    ),
    PromotionStage.L4: (
        'exchangeSimulatedFills',
        'returnsReconciled',
    ),
    PromotionStage.L5: (
        'fullEvidenceReviewed',
        'humanApproved',
    ),
}

PROMOTION_STAGE_METRICS = {
    PromotionStage.L0: (
        'testablePredictionCount',
    ),
    PromotionStage.L1: (
        'sampleCount',
        'netPnlUsdt',
        'benchmarkDeltaUsdt',
        'costAdjustedReturnPct',
    ),
    PromotionStage.L2: (
        'effectiveIndependentSamples',
        'adjustedPValue',
        'monthlyConcentrationPct',
        'annualConcentrationPct',
        'rollingOutOfSampleWindows',
        'regimeCount',
        'doubleCostNetPnlUsdt',
        'removeBestNetPnlUsdt',
        'requiredCapitalUsdt',
        'minimumContractNotionalUsdt',
    ),
    PromotionStage.L3: (
        'prospectiveObservationCount',
        'prospectiveTradingDays',
        'prospectiveNetPnlUsdt',
    ),
    PromotionStage.L4: (
        'simulatedFillCount',
        'reconciledTradeCount',
        'reconciliationDifferenceUsdt',
        'reconciliationToleranceUsdt',
        'simulatedNetPnlUsdt',
    ),
    PromotionStage.L5: (
        'reviewedGateCount',
        'reviewedEvidenceCount',
        'openFindingCount',
    ),
}

PROMOTION_STAGE_DETAILS = {
    PromotionStage.L0: (
        'asOfDate',
        'proofHash',
    ),
    PromotionStage.L1: (
        'asOfDate',
        'proofHash',
    ),
    PromotionStage.L2: (
        'asOfDate',
        'proofHash',
    ),
    PromotionStage.L3: (
        'asOfDate',
        'freezeDate',
        'proofHash',
    ),
    PromotionStage.L4: (
        'asOfDate',
        'proofHash',
    ),
    PromotionStage.L5: (
        'approvalDecision',
        'asOfDate',
        'evidenceBundleHash',
        'proofHash',
        'reviewDate',
        'reviewProofHash',
        'reviewer',
    ),
}


@dataclass(frozen=True)
class PromotionThresholds:
    min_l0_testable_predictions: int = 1
    min_l1_samples: int = 30
    min_l1_net_pnl_usdt: float = 0.0
    min_l1_benchmark_delta_usdt: float = 0.0
    min_l1_cost_adjusted_return_pct: float = 0.0
    min_l2_effective_samples: int = 30
    max_l2_adjusted_p_value: float = 0.05
    max_l2_monthly_concentration_pct: float = 50.0
    max_l2_annual_concentration_pct: float = 75.0
    min_l2_rolling_windows: int = 3
    min_l2_regimes: int = 3
    min_l2_double_cost_net_pnl_usdt: float = 0.0
    min_l2_remove_best_net_pnl_usdt: float = 0.0
    max_l2_required_capital_usdt: float = 200.0
    max_l2_minimum_contract_notional_usdt: float = 200.0
    min_l3_observations: int = 10
    min_l3_trading_days: int = 5
    min_l3_net_pnl_usdt: float = 0.0
    min_l4_fills: int = 5
    min_l4_reconciled_trades: int = 5
    min_l4_net_pnl_usdt: float = 0.0
    min_l4_reconciliation_tolerance_usdt: float = 1e-6
    min_l5_reviewed_gates: int = 10
    min_l5_reviewed_evidence: int = 5
    max_l5_open_findings: int = 0
    max_l5_review_lag_days: int = 30

    def __post_init__(self):
        positive_integers = (
            'min_l0_testable_predictions',
            'min_l1_samples',
            'min_l2_effective_samples',
            'min_l2_rolling_windows',
            'min_l2_regimes',
            'min_l3_observations',
            'min_l3_trading_days',
            'min_l4_fills',
            'min_l4_reconciled_trades',
            'min_l5_reviewed_gates',
            'min_l5_reviewed_evidence',
            'max_l5_review_lag_days',
        )
        for field_name in positive_integers:
            _require_positive_integer(
                getattr(self, field_name),
                field_name,
            )
        finite_fields = (
            'min_l1_net_pnl_usdt',
            'min_l1_benchmark_delta_usdt',
            'min_l1_cost_adjusted_return_pct',
            'max_l2_adjusted_p_value',
            'max_l2_monthly_concentration_pct',
            'max_l2_annual_concentration_pct',
            'min_l2_double_cost_net_pnl_usdt',
            'min_l2_remove_best_net_pnl_usdt',
            'max_l2_required_capital_usdt',
            'max_l2_minimum_contract_notional_usdt',
            'min_l3_net_pnl_usdt',
            'min_l4_net_pnl_usdt',
            'min_l4_reconciliation_tolerance_usdt',
        )
        for field_name in finite_fields:
            _require_finite(getattr(self, field_name), field_name)
        _require_non_negative(
            self.max_l5_open_findings,
            'max_l5_open_findings',
        )
        if not 0.0 <= self.max_l2_adjusted_p_value <= 1.0:
            raise ValueError('max_l2_adjusted_p_value must be within [0, 1]')
        if not 0.0 < self.max_l2_monthly_concentration_pct <= 100.0:
            raise ValueError('monthly concentration threshold is invalid')
        if not 0.0 < self.max_l2_annual_concentration_pct <= 100.0:
            raise ValueError('annual concentration threshold is invalid')
        _require_positive(
            self.max_l2_required_capital_usdt,
            'max_l2_required_capital_usdt',
        )
        _require_positive(
            self.max_l2_minimum_contract_notional_usdt,
            'max_l2_minimum_contract_notional_usdt',
        )
        _require_positive(
            self.min_l4_reconciliation_tolerance_usdt,
            'min_l4_reconciliation_tolerance_usdt',
        )


DEFAULT_PROMOTION_THRESHOLDS = PromotionThresholds()
_ISO_DATE_PATTERN = re.compile(r'^\d{4}-\d{2}-\d{2}$')
_SHA256_PATTERN = re.compile(r'^[0-9a-fA-F]{64}$')


@dataclass(frozen=True)
class ReviewGateSpec:
    gate_id: str
    stage: PromotionStage
    required_checks: tuple[str, ...]


REVIEW_GATE_SPECS = (
    ReviewGateSpec('benchmark', PromotionStage.L1, ('benchmark',)),
    ReviewGateSpec('marketRegimes', PromotionStage.L2, ('regimes',)),
    ReviewGateSpec('removeBestTrade', PromotionStage.L2, ('removeBest',)),
    ReviewGateSpec('doubleCost', PromotionStage.L2, ('doubleCost',)),
    ReviewGateSpec(
        'monthlyAndAnnualConcentration',
        PromotionStage.L2,
        ('monthlyConcentration', 'annualConcentration'),
    ),
    ReviewGateSpec(
        'capital200Applicability',
        PromotionStage.L2,
        ('capital200Applicability',),
    ),
    ReviewGateSpec(
        'effectiveIndependentSamples',
        PromotionStage.L2,
        ('independentSamples',),
    ),
    ReviewGateSpec(
        'multiplicityAndSelectionBias',
        PromotionStage.L2,
        ('multiplicitySelectionBias',),
    ),
    ReviewGateSpec(
        'l3Prospective',
        PromotionStage.L3,
        ('newLiveMarketSignals', 'observedAfterFreeze'),
    ),
    ReviewGateSpec(
        'l4SimulationReconciliation',
        PromotionStage.L4,
        ('exchangeSimulatedFills', 'returnsReconciled'),
    ),
)
REVIEW_GATES = tuple(spec.gate_id for spec in REVIEW_GATE_SPECS)


@dataclass(frozen=True)
class PromotionStageEvidence:
    stage: PromotionStage
    evidence_id: str
    completed: bool
    checks: tuple[tuple[str, bool], ...]
    metrics: tuple[tuple[str, float], ...] = ()
    details: tuple[tuple[str, str], ...] = ()

    def __post_init__(self):
        object.__setattr__(
            self,
            'stage',
            _enum_value(PromotionStage, self.stage, 'stage'),
        )
        _require_text(self.evidence_id, 'evidence_id')
        _require_bool(self.completed, 'completed')
        if isinstance(self.checks, Mapping):
            raw_checks = tuple(self.checks.items())
        else:
            raw_checks = tuple(self.checks)
        normalized_checks = []
        seen_checks = set()
        for check_name, check_value in raw_checks:
            check_name = _require_text(check_name, 'check_name')
            _require_bool(check_value, f'check:{check_name}')
            if check_name in seen_checks:
                raise ValueError('duplicate evidence check key')
            seen_checks.add(check_name)
            normalized_checks.append((check_name, check_value))
        normalized_checks.sort()
        object.__setattr__(self, 'checks', tuple(normalized_checks))

        if isinstance(self.metrics, Mapping):
            raw_metrics = tuple(self.metrics.items())
        else:
            raw_metrics = tuple(self.metrics)
        normalized_metrics = []
        seen_metrics = set()
        for metric_name, metric_value in raw_metrics:
            metric_name = _require_text(metric_name, 'metric_name')
            metric_value = _require_finite(metric_value, f'metric:{metric_name}')
            if metric_name in seen_metrics:
                raise ValueError('duplicate evidence metric key')
            seen_metrics.add(metric_name)
            normalized_metrics.append((metric_name, metric_value))
        normalized_metrics.sort()
        object.__setattr__(self, 'metrics', tuple(normalized_metrics))

        if isinstance(self.details, Mapping):
            raw_details = tuple(self.details.items())
        else:
            raw_details = tuple(self.details)
        normalized_details = []
        seen_details = set()
        for detail_name, detail_value in raw_details:
            detail_name = _require_text(detail_name, 'detail_name')
            detail_value = _require_text(detail_value, f'detail:{detail_name}')
            if detail_name in seen_details:
                raise ValueError('duplicate evidence detail key')
            if (
                detail_name in {
                    'proofHash',
                    'evidenceBundleHash',
                    'reviewProofHash',
                }
                and _SHA256_PATTERN.fullmatch(detail_value)
            ):
                detail_value = detail_value.lower()
            seen_details.add(detail_name)
            normalized_details.append((detail_name, detail_value))
        normalized_details.sort()
        object.__setattr__(self, 'details', tuple(normalized_details))

    @classmethod
    def create(
        cls,
        stage,
        evidence_id,
        completed,
        checks=None,
        metrics=None,
        details=None,
        **extra_checks,
    ):
        combined_checks = dict(checks or {})
        overlap = set(combined_checks).intersection(extra_checks)
        if overlap:
            raise ValueError('duplicate evidence check key')
        combined_checks.update(extra_checks)
        return cls(
            stage=stage,
            evidence_id=evidence_id,
            completed=completed,
            checks=combined_checks,
            metrics=metrics or {},
            details=details or {},
        )


@dataclass(frozen=True)
class ReviewGateResult:
    gate_id: str
    stage: PromotionStage
    passed: bool
    reasons: tuple[str, ...]
    evidence_ids: tuple[str, ...]


@dataclass(frozen=True)
class PromotionStageAssessment:
    stage: PromotionStage
    evidence_present: bool
    evidence_complete: bool
    passed: bool
    qualifies_for_highest_stage: bool
    reasons: tuple[str, ...]
    missing_checks: tuple[str, ...]
    missing_metrics: tuple[str, ...]
    missing_details: tuple[str, ...]
    evidence_ids: tuple[str, ...]


@dataclass(frozen=True)
class PromotionAssessment:
    requested_stage: PromotionStage
    highest_stage: PromotionStage | None
    highest_rank: int
    approved_for_requested_stage: bool
    stages: tuple[PromotionStageAssessment, ...]
    review_gates: tuple[ReviewGateResult, ...]
    ten_review_gates_passed: bool
    l5_human_approval_present: bool
    skipped_evidence_detected: bool
    proof_hashes_verified: bool
    dates_ordered: bool
    invalid_evidence_reasons: tuple[str, ...]
    non_skippable: bool


def _parse_iso_date(value):
    if not isinstance(value, str) or not _ISO_DATE_PATTERN.fullmatch(value):
        return None
    try:
        return dt.date.fromisoformat(value)
    except ValueError:
        return None


def _is_sha256_hash(value):
    return isinstance(value, str) and _SHA256_PATTERN.fullmatch(value) is not None


def _metric_consistency_failures(
    stage: PromotionStage,
    evidence: PromotionStageEvidence,
    thresholds: PromotionThresholds,
):
    metrics = dict(evidence.metrics)
    required_metrics = PROMOTION_STAGE_METRICS[stage]
    missing_metrics = tuple(
        metric_name
        for metric_name in required_metrics
        if metric_name not in metrics
    )
    reasons = [f'missing_metric:{name}' for name in missing_metrics]

    def metric_value(name):
        return metrics.get(name)

    if stage is PromotionStage.L0:
        value = metric_value('testablePredictionCount')
        if value is not None and value < thresholds.min_l0_testable_predictions:
            reasons.append('testable_prediction_count_below_minimum')
    elif stage is PromotionStage.L1:
        value = metric_value('sampleCount')
        if value is not None and value < thresholds.min_l1_samples:
            reasons.append('sample_count_below_minimum')
        value = metric_value('netPnlUsdt')
        if value is not None and value <= thresholds.min_l1_net_pnl_usdt:
            reasons.append('net_pnl_not_above_minimum')
        value = metric_value('benchmarkDeltaUsdt')
        if value is not None and value <= thresholds.min_l1_benchmark_delta_usdt:
            reasons.append('benchmark_delta_not_above_minimum')
        value = metric_value('costAdjustedReturnPct')
        if (
            value is not None
            and value <= thresholds.min_l1_cost_adjusted_return_pct
        ):
            reasons.append('cost_adjusted_return_not_above_minimum')
    elif stage is PromotionStage.L2:
        value = metric_value('effectiveIndependentSamples')
        if value is not None and value < thresholds.min_l2_effective_samples:
            reasons.append('effective_independent_samples_below_minimum')
        value = metric_value('adjustedPValue')
        if (
            value is not None
            and not 0.0 <= value <= thresholds.max_l2_adjusted_p_value
        ):
            reasons.append('adjusted_p_value_above_maximum')
        value = metric_value('monthlyConcentrationPct')
        if (
            value is not None
            and not 0.0
            <= value
            <= thresholds.max_l2_monthly_concentration_pct
        ):
            reasons.append('monthly_concentration_above_maximum')
        value = metric_value('annualConcentrationPct')
        if (
            value is not None
            and not 0.0
            <= value
            <= thresholds.max_l2_annual_concentration_pct
        ):
            reasons.append('annual_concentration_above_maximum')
        value = metric_value('rollingOutOfSampleWindows')
        if value is not None and value < thresholds.min_l2_rolling_windows:
            reasons.append('rolling_windows_below_minimum')
        value = metric_value('regimeCount')
        if value is not None and value < thresholds.min_l2_regimes:
            reasons.append('regime_count_below_minimum')
        value = metric_value('doubleCostNetPnlUsdt')
        if (
            value is not None
            and value <= thresholds.min_l2_double_cost_net_pnl_usdt
        ):
            reasons.append('double_cost_net_not_above_minimum')
        value = metric_value('removeBestNetPnlUsdt')
        if (
            value is not None
            and value <= thresholds.min_l2_remove_best_net_pnl_usdt
        ):
            reasons.append('remove_best_net_not_above_minimum')
        value = metric_value('requiredCapitalUsdt')
        if (
            value is not None
            and not 0.0
            < value
            <= thresholds.max_l2_required_capital_usdt
        ):
            reasons.append('required_capital_not_applicable_to_200')
        value = metric_value('minimumContractNotionalUsdt')
        if (
            value is not None
            and not 0.0
            < value
            <= thresholds.max_l2_minimum_contract_notional_usdt
        ):
            reasons.append('minimum_contract_notional_not_applicable_to_200')
    elif stage is PromotionStage.L3:
        value = metric_value('prospectiveObservationCount')
        if value is not None and value < thresholds.min_l3_observations:
            reasons.append('prospective_observations_below_minimum')
        value = metric_value('prospectiveTradingDays')
        if value is not None and value < thresholds.min_l3_trading_days:
            reasons.append('prospective_trading_days_below_minimum')
        value = metric_value('prospectiveNetPnlUsdt')
        if value is not None and value <= thresholds.min_l3_net_pnl_usdt:
            reasons.append('prospective_net_not_above_minimum')
    elif stage is PromotionStage.L4:
        value = metric_value('simulatedFillCount')
        if value is not None and value < thresholds.min_l4_fills:
            reasons.append('simulated_fills_below_minimum')
        value = metric_value('reconciledTradeCount')
        if value is not None and value < thresholds.min_l4_reconciled_trades:
            reasons.append('reconciled_trades_below_minimum')
        difference = metric_value('reconciliationDifferenceUsdt')
        tolerance = metric_value('reconciliationToleranceUsdt')
        if difference is not None and difference < 0.0:
            reasons.append('reconciliation_difference_negative')
        if (
            tolerance is not None
            and tolerance < thresholds.min_l4_reconciliation_tolerance_usdt
        ):
            reasons.append('reconciliation_tolerance_below_minimum')
        if (
            difference is not None
            and tolerance is not None
            and difference >= 0.0
            and tolerance > 0.0
            and difference > tolerance + 1e-12
        ):
            reasons.append('reconciliation_difference_exceeds_tolerance')
        value = metric_value('simulatedNetPnlUsdt')
        if value is not None and value <= thresholds.min_l4_net_pnl_usdt:
            reasons.append('simulated_net_not_above_minimum')
    elif stage is PromotionStage.L5:
        value = metric_value('reviewedGateCount')
        if value is not None and value < thresholds.min_l5_reviewed_gates:
            reasons.append('reviewed_gate_count_below_minimum')
        value = metric_value('reviewedEvidenceCount')
        if value is not None and value < thresholds.min_l5_reviewed_evidence:
            reasons.append('reviewed_evidence_count_below_minimum')
        value = metric_value('openFindingCount')
        if value is not None and value < 0.0:
            reasons.append('open_finding_count_negative')
        if value is not None and value > thresholds.max_l5_open_findings:
            reasons.append('open_finding_count_above_maximum')
    return tuple(dict.fromkeys(reasons)), missing_metrics


def _detail_consistency_failures(
    stage: PromotionStage,
    evidence: PromotionStageEvidence,
    duplicate_proof_hashes,
):
    details = dict(evidence.details)
    required_details = PROMOTION_STAGE_DETAILS[stage]
    missing_details = tuple(
        detail_name
        for detail_name in required_details
        if detail_name not in details
    )
    reasons = [f'missing_detail:{name}' for name in missing_details]
    as_of_date = _parse_iso_date(details.get('asOfDate'))
    if 'asOfDate' in details and as_of_date is None:
        reasons.append('invalid_iso_date:asOfDate')
    proof_hash = details.get('proofHash')
    proof_hash_valid = _is_sha256_hash(proof_hash)
    if proof_hash_valid:
        proof_hash = proof_hash.lower()
    if 'proofHash' in details and not proof_hash_valid:
        reasons.append('invalid_sha256:proofHash')
    if proof_hash_valid and proof_hash in duplicate_proof_hashes:
        reasons.append('duplicate_proof_hash:proofHash')
    freeze_date = None
    review_date = None
    if stage is PromotionStage.L3:
        freeze_date = _parse_iso_date(details.get('freezeDate'))
        if 'freezeDate' in details and freeze_date is None:
            reasons.append('invalid_iso_date:freezeDate')
    if stage is PromotionStage.L5:
        if details.get('approvalDecision') != 'approved':
            reasons.append('approval_decision_not_approved')
        review_date = _parse_iso_date(details.get('reviewDate'))
        if 'reviewDate' in details and review_date is None:
            reasons.append('invalid_iso_date:reviewDate')
        extra_hashes = {
            'evidenceBundleHash': details.get('evidenceBundleHash'),
            'reviewProofHash': details.get('reviewProofHash'),
        }
        for hash_name, hash_value in extra_hashes.items():
            if hash_name in details and not _is_sha256_hash(hash_value):
                reasons.append(f'invalid_sha256:{hash_name}')
            if _is_sha256_hash(hash_value):
                hash_value = hash_value.lower()
                extra_hashes[hash_name] = hash_value
            if (
                _is_sha256_hash(hash_value)
                and hash_value in duplicate_proof_hashes
            ):
                reasons.append(f'duplicate_proof_hash:{hash_name}')
        valid_hashes = [
            value for value in (
                proof_hash,
                extra_hashes['evidenceBundleHash'],
                extra_hashes['reviewProofHash'],
            )
            if _is_sha256_hash(value)
        ]
        if len(valid_hashes) == 3 and len(set(valid_hashes)) != 3:
            reasons.append('l5_proof_hashes_not_distinct')
    info = {
        'asOfDate': as_of_date,
        'freezeDate': freeze_date,
        'proofHash': proof_hash if proof_hash_valid else None,
        'reviewDate': review_date,
    }
    return tuple(dict.fromkeys(reasons)), missing_details, info


def _promotion_timeline_failures(stage_infos, thresholds):
    failures = {stage: [] for stage in PromotionStage}

    def stage_dates(stage):
        return [
            info['asOfDate']
            for info in stage_infos[stage]
            if info['asOfDate'] is not None
        ]

    for earlier, later in zip(
        PROMOTION_STAGES[:-1],
        PROMOTION_STAGES[1:],
    ):
        earlier_stage = PromotionStage(earlier)
        later_stage = PromotionStage(later)
        earlier_dates = stage_dates(earlier_stage)
        later_dates = stage_dates(later_stage)
        if (
            earlier_dates
            and later_dates
            and min(later_dates) < max(earlier_dates)
        ):
            failures[later_stage].append(
                'stage_date_before_prior_stage'
            )

    l2_dates = stage_dates(PromotionStage.L2)
    for info in stage_infos[PromotionStage.L3]:
        freeze_date = info['freezeDate']
        as_of_date = info['asOfDate']
        if (
            freeze_date is not None
            and as_of_date is not None
            and freeze_date >= as_of_date
        ):
            failures[PromotionStage.L3].append(
                'freeze_date_not_before_observation'
            )
        if (
            freeze_date is not None
            and l2_dates
            and freeze_date < max(l2_dates)
        ):
            failures[PromotionStage.L3].append(
                'freeze_date_before_l2_completion'
            )

    l4_dates = stage_dates(PromotionStage.L4)
    for info in stage_infos[PromotionStage.L5]:
        review_date = info['reviewDate']
        as_of_date = info['asOfDate']
        if (
            review_date is not None
            and as_of_date is not None
            and review_date < as_of_date
        ):
            failures[PromotionStage.L5].append(
                'review_date_before_evidence_date'
            )
        if (
            review_date is not None
            and l4_dates
            and review_date < max(l4_dates)
        ):
            failures[PromotionStage.L5].append(
                'review_date_before_l4_completion'
            )
        if review_date is not None and l4_dates:
            lag_days = (review_date - max(l4_dates)).days
            if lag_days > thresholds.max_l5_review_lag_days:
                failures[PromotionStage.L5].append(
                    'review_lag_exceeds_maximum'
                )

    dates_ordered = True
    for stage in PromotionStage:
        dates = stage_dates(stage)
        if not dates:
            dates_ordered = False
        if failures[stage]:
            dates_ordered = False
    for info in stage_infos[PromotionStage.L3]:
        if info['freezeDate'] is None:
            dates_ordered = False
    for info in stage_infos[PromotionStage.L5]:
        if info['reviewDate'] is None:
            dates_ordered = False
    return failures, dates_ordered


def evaluate_promotion(
    evidence: Iterable[PromotionStageEvidence],
    *,
    requested_stage: PromotionStage | str = PromotionStage.L5,
    thresholds: PromotionThresholds = DEFAULT_PROMOTION_THRESHOLDS,
) -> PromotionAssessment:
    requested = _enum_value(PromotionStage, requested_stage, 'requested_stage')
    if not isinstance(thresholds, PromotionThresholds):
        raise ValueError('thresholds must be PromotionThresholds')
    raw_records = tuple(evidence)
    if not all(isinstance(item, PromotionStageEvidence) for item in raw_records):
        raise ValueError('all evidence items must be PromotionStageEvidence')
    records = tuple(sorted(
        raw_records,
        key=lambda item: (
            STAGE_RANK[item.stage],
            item.evidence_id,
            item.checks,
            item.metrics,
            item.details,
        ),
    ))
    id_counts = Counter(item.evidence_id for item in records)
    proof_hash_counts = Counter()
    for record in records:
        details = dict(record.details)
        hash_fields = ['proofHash']
        if record.stage is PromotionStage.L5:
            hash_fields.extend(('evidenceBundleHash', 'reviewProofHash'))
        for field_name in hash_fields:
            value = details.get(field_name)
            if _is_sha256_hash(value):
                proof_hash_counts[value.lower()] += 1
    duplicate_proof_hashes = {
        proof_hash
        for proof_hash, count in proof_hash_counts.items()
        if count > 1
    }
    invalid_evidence_reasons = []
    for evidence_id, count in sorted(id_counts.items()):
        if count > 1:
            invalid_evidence_reasons.append(
                f'duplicate_evidence_id:{evidence_id}:{count}'
            )
    for proof_hash, count in sorted(proof_hash_counts.items()):
        if count > 1:
            invalid_evidence_reasons.append(
                f'duplicate_proof_hash:{proof_hash}:{count}'
            )

    by_stage = {
        stage: tuple(
            item for item in records
            if item.stage is stage
        )
        for stage in PromotionStage
    }
    stage_entries = []
    stage_infos = {stage: [] for stage in PromotionStage}
    for stage in PromotionStage:
        stage_records = by_stage[stage]
        required_checks = PROMOTION_STAGE_CHECKS[stage]
        evidence_ids = tuple(
            sorted(item.evidence_id for item in stage_records)
        )
        reasons = []
        missing_checks = []
        missing_metrics = []
        missing_details = []
        if not stage_records:
            reasons.append('missing_stage_evidence')
            missing_checks.extend(required_checks)
            missing_metrics.extend(PROMOTION_STAGE_METRICS[stage])
            missing_details.extend(PROMOTION_STAGE_DETAILS[stage])
            stage_entries.append({
                'stage': stage,
                'evidence_present': False,
                'evidence_ids': (),
                'reasons': reasons,
                'missing_checks': missing_checks,
                'missing_metrics': missing_metrics,
                'missing_details': missing_details,
                'structural_complete': False,
            })
            continue

        duplicate_evidence_ids = tuple(
            sorted(
                item.evidence_id
                for item in stage_records
                if id_counts[item.evidence_id] > 1
            )
        )
        if duplicate_evidence_ids:
            reasons.append('duplicate_evidence_id')
        for stage_record in stage_records:
            if not stage_record.completed:
                reasons.append('stage_incomplete')
            metric_reasons, stage_missing_metrics = (
                _metric_consistency_failures(
                    stage,
                    stage_record,
                    thresholds,
                )
            )
            reasons.extend(metric_reasons)
            missing_metrics.extend(stage_missing_metrics)
            detail_reasons, stage_missing_details, info = (
                _detail_consistency_failures(
                    stage,
                    stage_record,
                    duplicate_proof_hashes,
                )
            )
            reasons.extend(detail_reasons)
            missing_details.extend(stage_missing_details)
            stage_infos[stage].append(info)

        check_maps = [dict(item.checks) for item in stage_records]
        for check_name in required_checks:
            values = [check_map.get(check_name) for check_map in check_maps]
            check_present = all(value is not None for value in values)
            check_passed = bool(
                check_present and all(value is True for value in values)
            )
            if not check_present:
                missing_checks.append(check_name)
            elif not check_passed:
                reasons.append(f'check_failed:{check_name}')
        structural_complete = bool(
            all(item.completed for item in stage_records)
            and not duplicate_evidence_ids
            and not missing_metrics
            and not missing_details
        )
        stage_entries.append({
            'stage': stage,
            'evidence_present': True,
            'evidence_ids': evidence_ids,
            'reasons': reasons,
            'missing_checks': missing_checks,
            'missing_metrics': missing_metrics,
            'missing_details': missing_details,
            'structural_complete': structural_complete,
        })

    timeline_failures, dates_ordered = _promotion_timeline_failures(
        stage_infos,
        thresholds,
    )
    stage_assessments = []
    for entry in stage_entries:
        stage = entry['stage']
        reasons = list(entry['reasons'])
        reasons.extend(timeline_failures[stage])
        unique_reasons = tuple(dict.fromkeys(reasons))
        passed = bool(
            entry['evidence_present']
            and entry['structural_complete']
            and not entry['missing_checks']
            and not unique_reasons
        )
        stage_assessments.append(
            PromotionStageAssessment(
                stage=stage,
                evidence_present=entry['evidence_present'],
                evidence_complete=entry['structural_complete'],
                passed=passed,
                qualifies_for_highest_stage=False,
                reasons=unique_reasons,
                missing_checks=tuple(dict.fromkeys(entry['missing_checks'])),
                missing_metrics=tuple(dict.fromkeys(entry['missing_metrics'])),
                missing_details=tuple(dict.fromkeys(entry['missing_details'])),
                evidence_ids=entry['evidence_ids'],
            )
        )
        for failure in timeline_failures[stage]:
            invalid_evidence_reasons.append(f'{stage.value}:{failure}')

    highest_stage = None
    highest_rank = -1
    prefix_open = True
    final_stage_assessments = []
    for assessment in stage_assessments:
        qualifies = prefix_open and assessment.passed
        if qualifies:
            highest_stage = assessment.stage
            highest_rank = STAGE_RANK[assessment.stage]
        else:
            prefix_open = False
        final_stage_assessments.append(
            PromotionStageAssessment(
                stage=assessment.stage,
                evidence_present=assessment.evidence_present,
                evidence_complete=assessment.evidence_complete,
                passed=assessment.passed,
                qualifies_for_highest_stage=qualifies,
                reasons=assessment.reasons,
                missing_checks=assessment.missing_checks,
                missing_metrics=assessment.missing_metrics,
                missing_details=assessment.missing_details,
                evidence_ids=assessment.evidence_ids,
            )
        )

    review_gate_results = []
    for spec in REVIEW_GATE_SPECS:
        stage_records = by_stage[spec.stage]
        stage_passed = next(
            assessment.passed
            for assessment in stage_assessments
            if assessment.stage is spec.stage
        )
        check_maps = [dict(item.checks) for item in stage_records]
        reasons = []
        if not stage_records:
            reasons.append('missing_stage_evidence')
        for check_name in spec.required_checks:
            if not any(
                check_map.get(check_name) is True
                for check_map in check_maps
            ):
                reasons.append(f'check_not_passed:{check_name}')
        if stage_records and not stage_passed:
            reasons.append('stage_evidence_not_passed')
        passed = bool(stage_passed and not reasons)
        review_gate_results.append(
            ReviewGateResult(
                gate_id=spec.gate_id,
                stage=spec.stage,
                passed=passed,
                reasons=tuple(dict.fromkeys(reasons)),
                evidence_ids=tuple(
                    sorted(item.evidence_id for item in stage_records)
                ),
            )
        )

    proof_hashes_verified = bool(
        not duplicate_proof_hashes
        and all(
            entry['evidence_present']
            and not any(
                detail_name.endswith('Hash')
                for detail_name in entry['missing_details']
            )
            for entry in stage_entries
        )
        and all(
            'invalid_sha256' not in reason
            and 'l5_proof_hashes_not_distinct' not in reason
            and 'duplicate_proof_hash' not in reason
            for entry in stage_entries
            for reason in entry['reasons']
        )
        and all(
            any(info['proofHash'] is not None for info in stage_infos[stage])
            for stage in PromotionStage
        )
    )
    skipped_evidence_detected = any(
        assessment.evidence_present and not assessment.qualifies_for_highest_stage
        for index, assessment in enumerate(final_stage_assessments)
        if index > highest_rank + 1
    )
    approved = highest_rank >= STAGE_RANK[requested]
    return PromotionAssessment(
        requested_stage=requested,
        highest_stage=highest_stage,
        highest_rank=highest_rank,
        approved_for_requested_stage=approved,
        stages=tuple(final_stage_assessments),
        review_gates=tuple(review_gate_results),
        ten_review_gates_passed=all(
            gate.passed for gate in review_gate_results
        ),
        l5_human_approval_present=final_stage_assessments[5].passed,
        skipped_evidence_detected=skipped_evidence_detected,
        proof_hashes_verified=proof_hashes_verified,
        dates_ordered=dates_ordered,
        invalid_evidence_reasons=tuple(dict.fromkeys(invalid_evidence_reasons)),
        non_skippable=True,
    )


class CompoundingProfile(str, Enum):
    FIXED = 'fixed_200'
    COMPOUND = 'reconciled_effective_equity'


class ReconciliationStatus(str, Enum):
    CLEAN = 'clean'
    RECONCILED = 'reconciled'
    UNRECONCILED = 'unreconciled'
    UNKNOWN = 'unknown'


_CLEAN_RECONCILIATION_STATUSES = frozenset({
    ReconciliationStatus.CLEAN,
    ReconciliationStatus.RECONCILED,
})


@dataclass(frozen=True)
class RiskBasisReconciliation:
    status: ReconciliationStatus
    reconciled_settled_equity_usdt: float | None
    manual_reset_approved: bool = False
    manual_reset_reference: str = ''

    def __post_init__(self):
        object.__setattr__(
            self,
            'status',
            _enum_value(
                ReconciliationStatus,
                self.status,
                'reconciliation_status',
            ),
        )
        if self.status in _CLEAN_RECONCILIATION_STATUSES:
            if self.reconciled_settled_equity_usdt is None:
                raise ValueError(
                    'clean reconciliation requires settled equity'
                )
            _require_non_negative(
                self.reconciled_settled_equity_usdt,
                'reconciled_settled_equity_usdt',
            )
        elif self.reconciled_settled_equity_usdt is not None:
            _require_non_negative(
                self.reconciled_settled_equity_usdt,
                'reconciled_settled_equity_usdt',
            )
        _require_bool(self.manual_reset_approved, 'manual_reset_approved')
        if not isinstance(self.manual_reset_reference, str):
            raise ValueError('manual_reset_reference must be a string')
        if (
            self.manual_reset_approved
            and not self.manual_reset_reference.strip()
        ):
            raise ValueError(
                'manual reset requires a non-empty reference'
            )


def calculate_risk_basis(
    initial_equity_usdt: float = INITIAL_CAPITAL_USDT,
    *,
    settled_pnl_history: Sequence[float] | float = (),
    unrealized_pnl_usdt: float = 0.0,
    net_deposit_usdt: float = 0.0,
    reconciliation_status: ReconciliationStatus | str = (
        ReconciliationStatus.UNKNOWN
    ),
    reconciled_settled_equity_usdt: float | None = None,
    tolerance_usdt: float = 1e-9,
) -> float:
    initial_equity = _require_positive(
        initial_equity_usdt,
        'initial_equity_usdt',
    )
    _require_finite(unrealized_pnl_usdt, 'unrealized_pnl_usdt')
    _require_finite(net_deposit_usdt, 'net_deposit_usdt')
    if _finite(settled_pnl_history):
        settled_pnl = (float(settled_pnl_history),)
    else:
        settled_pnl = tuple(
            _require_finite(value, 'settled_pnl')
            for value in settled_pnl_history
        )
    status = _enum_value(
        ReconciliationStatus,
        reconciliation_status,
        'reconciliation_status',
    )
    if status not in _CLEAN_RECONCILIATION_STATUSES:
        raise ValueError('reconciliation_status_not_clean')
    if reconciled_settled_equity_usdt is None:
        raise ValueError('reconciled_settled_equity_missing')
    supplied_equity = _require_non_negative(
        reconciled_settled_equity_usdt,
        'reconciled_settled_equity_usdt',
    )
    tolerance = _require_non_negative(tolerance_usdt, 'tolerance_usdt')
    del unrealized_pnl_usdt, net_deposit_usdt
    computed = max(0.0, initial_equity + fsum(settled_pnl))
    if abs(supplied_equity - computed) > tolerance + 1e-12:
        raise ValueError('reconciled_settled_equity_mismatch')
    return computed


@dataclass(frozen=True)
class CompoundingPolicy:
    initial_capital_usdt: float = INITIAL_CAPITAL_USDT
    risk_fraction: float = BASELINE_RISK_FRACTION
    configured_leverage: float = 1.0
    maximum_leverage: float = 1.0
    risk_budget_cap_usdt: float | None = None
    live_mode: bool = False
    limits: PortfolioLimits = DEFAULT_PORTFOLIO_LIMITS

    def __post_init__(self):
        _require_positive(self.initial_capital_usdt, 'initial_capital_usdt')
        _require_fraction(
            self.risk_fraction,
            'risk_fraction',
            allow_one=True,
        )
        _require_positive(self.configured_leverage, 'configured_leverage')
        _require_positive(self.maximum_leverage, 'maximum_leverage')
        _require_bool(self.live_mode, 'live_mode')
        if self.configured_leverage > self.maximum_leverage + 1e-12:
            raise ValueError('configured leverage exceeds maximum leverage')
        if not isinstance(self.limits, PortfolioLimits):
            raise ValueError('limits must be PortfolioLimits')
        if not isclose(
            self.initial_capital_usdt,
            self.limits.capital_usdt,
            rel_tol=0.0,
            abs_tol=1e-9,
        ):
            raise ValueError('initial capital must match portfolio capital limit')
        baseline_risk = self.initial_capital_usdt * self.risk_fraction
        if self.risk_budget_cap_usdt is not None:
            cap = _require_positive(
                self.risk_budget_cap_usdt,
                'risk_budget_cap_usdt',
            )
            if self.live_mode and cap > baseline_risk + 1e-9:
                raise ValueError('live mode cannot expand the baseline risk budget')
        if self.live_mode and self.risk_budget_cap_usdt is None:
            object.__setattr__(self, 'risk_budget_cap_usdt', baseline_risk)


@dataclass(frozen=True)
class CompoundSignal:
    signal_id: str
    side: int
    entry_price: float
    exit_price: float
    stop_rate: float
    round_trip_cost_rate: float
    contract_unit: float
    lot: float
    minimum: float
    requested_leverage: float
    reconciliation: RiskBasisReconciliation
    fixed_reconciliation: RiskBasisReconciliation
    unrealized_pnl_usdt: float = 0.0
    net_deposit_usdt: float = 0.0
    funding_cost_rate: float = 0.0

    def __post_init__(self):
        _require_text(self.signal_id, 'signal_id')
        if self.side not in (-1, 1) or isinstance(self.side, bool):
            raise ValueError('side must be -1 or 1')
        _require_positive(self.entry_price, 'entry_price')
        _require_positive(self.exit_price, 'exit_price')
        _require_positive(self.stop_rate, 'stop_rate')
        _require_non_negative(self.round_trip_cost_rate, 'round_trip_cost_rate')
        _require_positive(self.contract_unit, 'contract_unit')
        _require_positive(self.lot, 'lot')
        _require_positive(self.minimum, 'minimum')
        _require_positive(self.requested_leverage, 'requested_leverage')
        if not isinstance(self.reconciliation, RiskBasisReconciliation):
            raise ValueError(
                'reconciliation must be RiskBasisReconciliation'
            )
        if not isinstance(
            self.fixed_reconciliation,
            RiskBasisReconciliation,
        ):
            raise ValueError(
                'fixed_reconciliation must be RiskBasisReconciliation'
            )
        _require_finite(self.unrealized_pnl_usdt, 'unrealized_pnl_usdt')
        _require_finite(self.net_deposit_usdt, 'net_deposit_usdt')
        _require_finite(self.funding_cost_rate, 'funding_cost_rate')
        minimum_steps = self.minimum / self.lot
        if not isclose(minimum_steps, round(minimum_steps), rel_tol=0.0, abs_tol=1e-9):
            raise ValueError('minimum must be aligned to lot')


@dataclass(frozen=True)
class CompoundingDecision:
    signal_id: str
    profile: CompoundingProfile
    risk_basis_before_usdt: float
    risk_budget_before_cap_usdt: float
    effective_risk_budget_usdt: float
    expected_reconciled_settled_equity_usdt: float
    provided_reconciled_settled_equity_usdt: float | None
    reconciliation_status: ReconciliationStatus
    reconciliation_clean: bool
    pending_reconciled_settled_equity_usdt: float
    circuit_level: CircuitLevel
    circuit_risk_multiplier: float
    drawdown_pct_from_peak: float
    allow_new_risk: bool
    manual_review_required: bool
    manual_reset_required: bool
    latched: bool
    circuit_reasons: tuple[str, ...]
    ignored_unrealized_pnl_usdt: float
    ignored_deposit_usdt: float
    configured_leverage: float
    requested_leverage: float
    trade_taken: bool
    reason: str
    contracts: float
    notional_usdt: float
    margin_used_usdt: float
    planned_risk_usdt: float
    exposure_cap_usdt: float
    cash_after_trade_usdt: float
    gross_pnl_usdt: float
    direct_cost_usdt: float
    funding_cost_usdt: float
    settled_pnl_usdt: float
    realized_equity_after_usdt: float
    risk_basis_after_usdt: float
    caps_preserved: bool
    leverage_unchanged: bool


@dataclass(frozen=True)
class CompoundingPath:
    profile: CompoundingProfile
    initial_capital_usdt: float
    final_realized_equity_usdt: float
    final_risk_basis_usdt: float
    final_pending_reconciled_settled_equity_usdt: float
    total_settled_pnl_usdt: float
    maximum_notional_usdt: float
    maximum_risk_budget_usdt: float
    max_drawdown_usdt: float
    max_drawdown_pct: float
    all_caps_preserved: bool
    leverage_unchanged: bool
    all_reconciliations_clean: bool
    final_circuit_level: CircuitLevel
    manual_review_required: bool
    protected_latched: bool
    decisions: tuple[CompoundingDecision, ...]


@dataclass(frozen=True)
class CompoundingStudy:
    policy: CompoundingPolicy
    fixed_path: CompoundingPath
    compound_path: CompoundingPath
    compound_minus_fixed_final_equity_usdt: float
    settled_pnl_only_for_next_risk: bool
    unrealized_pnl_excluded: bool
    deposits_excluded: bool
    leverage_unchanged: bool
    caps_preserved: bool
    reconciled_risk_basis_only: bool
    all_reconciliations_clean: bool
    drawdown_circuit_applied: bool
    formula: str


def _reconciliation_failure(reconciliation, expected_equity):
    if reconciliation.status is ReconciliationStatus.UNKNOWN:
        return 'reconciliation_unknown'
    if reconciliation.status is ReconciliationStatus.UNRECONCILED:
        return 'reconciliation_unreconciled'
    if reconciliation.status not in _CLEAN_RECONCILIATION_STATUSES:
        return 'reconciliation_status_invalid'
    if reconciliation.reconciled_settled_equity_usdt is None:
        return 'reconciled_settled_equity_missing'
    if not isclose(
        reconciliation.reconciled_settled_equity_usdt,
        expected_equity,
        rel_tol=1e-9,
        abs_tol=1e-8,
    ):
        return 'reconciliation_mismatch'
    return ''


def _circuit_decision_for_state(
    *,
    equity_usdt,
    peak_equity_usdt,
    previous,
    manual_reset_approved,
    manual_reset_reference,
):
    return evaluate_circuit_breaker(
        CircuitMetrics(
            equity_usdt=equity_usdt,
            day_start_equity_usdt=equity_usdt,
            week_start_equity_usdt=equity_usdt,
            peak_equity_usdt=max(peak_equity_usdt, equity_usdt),
            operational_faults=(),
            manual_reset_approved=manual_reset_approved,
            manual_reset_reference=manual_reset_reference,
        ),
        previous=previous,
    )


def _run_compounding_path(
    profile: CompoundingProfile,
    signals: Sequence[CompoundSignal],
    policy: CompoundingPolicy,
):
    fixed_basis = policy.initial_capital_usdt
    confirmed_risk_basis = policy.initial_capital_usdt
    pending_settled_equity = policy.initial_capital_usdt
    circuit_peak_equity = policy.initial_capital_usdt
    summary_peak_equity = policy.initial_capital_usdt
    max_drawdown = 0.0
    max_drawdown_pct = 0.0
    maximum_notional = 0.0
    maximum_risk_budget = 0.0
    decisions = []
    all_caps_preserved = True
    leverage_unchanged = True
    all_reconciliations_clean = True
    previous_circuit = _circuit_decision_for_state(
        equity_usdt=policy.initial_capital_usdt,
        peak_equity_usdt=policy.initial_capital_usdt,
        previous=None,
        manual_reset_approved=False,
        manual_reset_reference='',
    )
    final_circuit = previous_circuit
    is_compound = profile is CompoundingProfile.COMPOUND

    for signal in signals:
        path_reconciliation = (
            signal.reconciliation
            if is_compound
            else signal.fixed_reconciliation
        )
        expected_reconciled_equity = pending_settled_equity
        reconciliation_reason = _reconciliation_failure(
            path_reconciliation,
            expected_reconciled_equity,
        )
        if (
            not reconciliation_reason
            and path_reconciliation.reconciled_settled_equity_usdt <= 0
        ):
            reconciliation_reason = 'reconciled_equity_depleted'
        account_capital_before = (
            confirmed_risk_basis
            if is_compound
            else min(
                fixed_basis,
                max(0.0, pending_settled_equity),
            )
        )
        reconciliation_clean = not reconciliation_reason
        if not reconciliation_clean:
            all_reconciliations_clean = False

        if reconciliation_clean:
            pending_settled_equity = (
                path_reconciliation.reconciled_settled_equity_usdt
            )
            if is_compound:
                confirmed_risk_basis = pending_settled_equity
                account_capital_before = confirmed_risk_basis
            else:
                account_capital_before = min(
                    fixed_basis,
                    max(0.0, pending_settled_equity),
                )
            circuit_equity = account_capital_before
            circuit_peak_equity = max(circuit_peak_equity, circuit_equity)
            circuit = _circuit_decision_for_state(
                equity_usdt=circuit_equity,
                peak_equity_usdt=circuit_peak_equity,
                previous=previous_circuit,
                manual_reset_approved=(
                    path_reconciliation.manual_reset_approved
                ),
                manual_reset_reference=(
                    path_reconciliation.manual_reset_reference
                ),
            )
            previous_circuit = circuit
        else:
            circuit = _circuit_decision_for_state(
                equity_usdt=(
                    confirmed_risk_basis if is_compound else account_capital_before
                ),
                peak_equity_usdt=circuit_peak_equity,
                previous=previous_circuit,
                manual_reset_approved=False,
                manual_reset_reference='',
            )
        final_circuit = circuit

        risk_basis_before = (
            confirmed_risk_basis if is_compound else fixed_basis
        )
        raw_risk_budget = risk_basis_before * policy.risk_fraction
        capped_risk_budget = raw_risk_budget
        if policy.risk_budget_cap_usdt is not None:
            capped_risk_budget = min(
                capped_risk_budget,
                policy.risk_budget_cap_usdt,
            )
        effective_risk_budget = (
            capped_risk_budget * circuit.risk_multiplier
            if reconciliation_clean and circuit.allow_new_risk
            else 0.0
        )
        requested_leverage = signal.requested_leverage
        leverage_ok = bool(
            _is_close(requested_leverage, policy.configured_leverage)
            and requested_leverage <= policy.maximum_leverage + 1e-12
        )
        if not leverage_ok:
            leverage_unchanged = False
        exposure_cap = policy.limits.gross_exposure_usdt
        usable_margin = max(
            0.0,
            account_capital_before
            - policy.limits.minimum_cash_buffer_usdt,
        )
        margin_notional_cap = usable_margin * policy.configured_leverage
        notional_cap = max(0.0, min(exposure_cap, margin_notional_cap))
        cash_after_trade = account_capital_before
        gross_pnl = 0.0
        direct_cost = 0.0
        funding_cost = 0.0
        settled_pnl = 0.0
        contracts = 0.0
        notional = 0.0
        margin_used = 0.0
        planned_risk = 0.0
        trade_taken = False
        reason = ''
        caps_preserved = bool(
            exposure_cap <= policy.limits.gross_exposure_usdt + 1e-9
            and notional_cap <= policy.limits.gross_exposure_usdt + 1e-9
        )

        if not reconciliation_clean:
            reason = reconciliation_reason
        elif not circuit.allow_new_risk:
            reason = (
                circuit.reasons[0]
                if circuit.reasons
                else 'circuit_breaker_blocks_entry'
            )
        elif not leverage_ok:
            reason = 'leverage_change_forbidden'
        elif effective_risk_budget <= 0:
            reason = 'risk_budget_exhausted'
        elif notional_cap <= 0:
            reason = 'cash_buffer_blocks_entry'
            caps_preserved = True
        else:
            sized = size_contract(
                signal.entry_price,
                signal.stop_rate,
                effective_risk_budget,
                signal.contract_unit,
                signal.lot,
                signal.minimum,
                capital=account_capital_before,
                gross_cap=notional_cap,
                cost_rate=signal.round_trip_cost_rate,
            )
            contracts = sized['contracts']
            notional = sized['notionalUsdt']
            planned_risk = sized['plannedRiskUsdt']
            if sized['feasible']:
                trade_taken = True
                reason = 'approved'
                margin_used = notional / policy.configured_leverage
                cash_after_trade = account_capital_before - margin_used
                gross_return_rate = signal.side * (
                    signal.exit_price / signal.entry_price - 1.0
                )
                gross_pnl = notional * gross_return_rate
                direct_cost = notional * signal.round_trip_cost_rate
                funding_cost = notional * signal.funding_cost_rate
                settled_pnl = gross_pnl - direct_cost - funding_cost
                caps_preserved = bool(
                    caps_preserved
                    and notional <= policy.limits.gross_exposure_usdt + 1e-9
                    and notional <= notional_cap + 1e-9
                    and margin_used <= usable_margin + 1e-9
                    and cash_after_trade
                    >= policy.limits.minimum_cash_buffer_usdt - 1e-9
                    and planned_risk <= effective_risk_budget + 1e-9
                    and requested_leverage
                    <= policy.maximum_leverage + 1e-12
                )
            else:
                reason = sized['reason'] or 'sizing_infeasible'
                caps_preserved = True
        if not caps_preserved:
            all_caps_preserved = False

        pending_settled_equity += settled_pnl
        summary_peak_equity = max(
            summary_peak_equity,
            pending_settled_equity,
        )
        summary_drawdown = max(
            0.0,
            summary_peak_equity - pending_settled_equity,
        )
        summary_drawdown_pct = (
            summary_drawdown / summary_peak_equity * 100.0
            if summary_peak_equity > 0
            else 100.0
        )
        max_drawdown = max(max_drawdown, summary_drawdown)
        max_drawdown_pct = max(
            max_drawdown_pct,
            summary_drawdown_pct,
        )
        risk_basis_after = (
            confirmed_risk_basis if is_compound else fixed_basis
        )
        maximum_notional = max(maximum_notional, notional)
        maximum_risk_budget = max(
            maximum_risk_budget,
            effective_risk_budget,
        )
        decisions.append(
            CompoundingDecision(
                signal_id=signal.signal_id,
                profile=profile,
                risk_basis_before_usdt=risk_basis_before,
                risk_budget_before_cap_usdt=raw_risk_budget,
                effective_risk_budget_usdt=effective_risk_budget,
                expected_reconciled_settled_equity_usdt=(
                    expected_reconciled_equity
                ),
                provided_reconciled_settled_equity_usdt=(
                    path_reconciliation.reconciled_settled_equity_usdt
                ),
                reconciliation_status=path_reconciliation.status,
                reconciliation_clean=reconciliation_clean,
                pending_reconciled_settled_equity_usdt=(
                    pending_settled_equity
                ),
                circuit_level=circuit.level,
                circuit_risk_multiplier=circuit.risk_multiplier,
                drawdown_pct_from_peak=circuit.drawdown_pct,
                allow_new_risk=circuit.allow_new_risk,
                manual_review_required=circuit.manual_review_required,
                manual_reset_required=circuit.manual_reset_required,
                latched=circuit.latched,
                circuit_reasons=circuit.reasons,
                ignored_unrealized_pnl_usdt=signal.unrealized_pnl_usdt,
                ignored_deposit_usdt=signal.net_deposit_usdt,
                configured_leverage=policy.configured_leverage,
                requested_leverage=requested_leverage,
                trade_taken=trade_taken,
                reason=reason,
                contracts=contracts,
                notional_usdt=notional,
                margin_used_usdt=margin_used,
                planned_risk_usdt=planned_risk,
                exposure_cap_usdt=exposure_cap,
                cash_after_trade_usdt=cash_after_trade,
                gross_pnl_usdt=gross_pnl,
                direct_cost_usdt=direct_cost,
                funding_cost_usdt=funding_cost,
                settled_pnl_usdt=settled_pnl,
                realized_equity_after_usdt=pending_settled_equity,
                risk_basis_after_usdt=risk_basis_after,
                caps_preserved=caps_preserved,
                leverage_unchanged=leverage_ok,
            )
        )

    path = CompoundingPath(
        profile=profile,
        initial_capital_usdt=policy.initial_capital_usdt,
        final_realized_equity_usdt=pending_settled_equity,
        final_risk_basis_usdt=(
            confirmed_risk_basis if is_compound else fixed_basis
        ),
        final_pending_reconciled_settled_equity_usdt=pending_settled_equity,
        total_settled_pnl_usdt=(
            pending_settled_equity - policy.initial_capital_usdt
        ),
        maximum_notional_usdt=maximum_notional,
        maximum_risk_budget_usdt=maximum_risk_budget,
        max_drawdown_usdt=max_drawdown,
        max_drawdown_pct=max_drawdown_pct,
        all_caps_preserved=all_caps_preserved,
        leverage_unchanged=leverage_unchanged,
        all_reconciliations_clean=all_reconciliations_clean,
        final_circuit_level=final_circuit.level,
        manual_review_required=final_circuit.manual_review_required,
        protected_latched=final_circuit.latched,
        decisions=tuple(decisions),
    )
    return path


def compare_fixed_and_compound(
    signals: Sequence[CompoundSignal],
    *,
    policy: CompoundingPolicy = CompoundingPolicy(),
) -> CompoundingStudy:
    if not isinstance(policy, CompoundingPolicy):
        raise ValueError('policy must be CompoundingPolicy')
    ordered_signals = tuple(signals)
    signal_ids = tuple(signal.signal_id for signal in ordered_signals)
    if len(set(signal_ids)) != len(signal_ids):
        raise ValueError('signal_id values must be unique')
    compound_path = _run_compounding_path(
        CompoundingProfile.COMPOUND,
        ordered_signals,
        policy,
    )
    fixed_path = _run_compounding_path(
        CompoundingProfile.FIXED,
        ordered_signals,
        policy,
    )
    return CompoundingStudy(
        policy=policy,
        fixed_path=fixed_path,
        compound_path=compound_path,
        compound_minus_fixed_final_equity_usdt=(
            compound_path.final_realized_equity_usdt
            - fixed_path.final_realized_equity_usdt
        ),
        settled_pnl_only_for_next_risk=True,
        unrealized_pnl_excluded=True,
        deposits_excluded=True,
        leverage_unchanged=bool(
            fixed_path.leverage_unchanged
            and compound_path.leverage_unchanged
        ),
        caps_preserved=bool(
            fixed_path.all_caps_preserved
            and compound_path.all_caps_preserved
        ),
        reconciled_risk_basis_only=True,
        all_reconciliations_clean=bool(
            fixed_path.all_reconciliations_clean
            and compound_path.all_reconciliations_clean
        ),
        drawdown_circuit_applied=True,
        formula=(
            'fixedRiskBudget = initialCapital * riskFraction; '
            'compoundRiskBudget = cleanReconciledSettledEquity * riskFraction * drawdownRiskMultiplier'
        ),
    )


__all__ = [
    'BASELINE_RISK_FRACTION',
    'BatchAction',
    'BatchEntryDecision',
    'BatchEntryRequest',
    'BatchPlan',
    'BatchState',
    'CircuitDecision',
    'CircuitLevel',
    'CircuitMetrics',
    'CompoundSignal',
    'CompoundingDecision',
    'CompoundingPath',
    'CompoundingPolicy',
    'CompoundingProfile',
    'CompoundingStudy',
    'DAILY_LOSS_PAUSE_PCT',
    'DEFAULT_CORRELATION_GROUPS',
    'DEFAULT_GROSS_EXPOSURE_USDT',
    'DEFAULT_MINIMUM_CASH_BUFFER_USDT',
    'DEFAULT_PORTFOLIO_LIMITS',
    'DRAWDOWN_OPEN_HALT_PCT',
    'DRAWDOWN_PROTECT_PCT',
    'DRAWDOWN_RISK_REDUCTION_PCT',
    'DualPositionDecision',
    'DualPositionRequest',
    'EXIT_FAMILIES',
    'ExitBar',
    'ExitComparison',
    'ExitFamily',
    'ExitFamilyComparison',
    'ExitFamilyResult',
    'ExitFill',
    'ExitStopRecord',
    'ExitTrade',
    'ExitTradeResult',
    'INITIAL_CAPITAL_USDT',
    'LEVERAGE_CHECKPOINTS',
    'LeverageCheck',
    'LeverageCheckpoint',
    'LeverageCycleDecision',
    'LeverageDecision',
    'LeverageRiskAction',
    'LeverageSymbolCycleDecision',
    'MINIMUM_CASH_BUFFER_FRACTION',
    'OPERATIONAL_FAULTS',
    'OpportunityQueueDecision',
    'PartialExitDecision',
    'PartialExitRequest',
    'PartialTakeProfit',
    'PlannedBatch',
    'PortfolioAdmissionDecision',
    'PortfolioEvaluation',
    'PortfolioLimits',
    'PortfolioMetrics',
    'PortfolioPosition',
    'PortfolioViolation',
    'PROMOTION_STAGES',
    'PROMOTION_STAGE_CHECKS',
    'PROMOTION_STAGE_DETAILS',
    'PROMOTION_STAGE_METRICS',
    'DEFAULT_PROMOTION_THRESHOLDS',
    'PromotionAssessment',
    'PromotionStage',
    'PromotionStageAssessment',
    'PromotionStageEvidence',
    'PromotionThresholds',
    'PERMISSIONS',
    'QueueDecisionRecord',
    'REVIEW_GATES',
    'REVIEW_GATE_SPECS',
    'RISK_BUDGET_FRACTIONS',
    'RISK_BUDGET_USDT_ON_200',
    'ROUND4_VERSION',
    'RISK_REDUCTION_MULTIPLIER',
    'ReviewGateResult',
    'ReviewGateSpec',
    'ReconciliationStatus',
    'RiskBasisReconciliation',
    'RiskBudgetComparison',
    'RiskBudgetScenario',
    'RiskBudgetSignal',
    'RiskBudgetTradeResult',
    'RiskSizingDecision',
    'RiskSizingRequest',
    'SEVERE_OPERATIONAL_FAULTS',
    'TradeOpportunity',
    'WEEKLY_LOSS_PAUSE_PCT',
    'calculate_risk_basis',
    'compare_exit_families',
    'compare_fixed_and_compound',
    'evaluate_batch_entry',
    'evaluate_circuit_breaker',
    'evaluate_dual_positions',
    'evaluate_leverage_checkpoint',
    'evaluate_leverage_cycle',
    'evaluate_partial_exit',
    'evaluate_portfolio',
    'evaluate_portfolio_admission',
    'evaluate_promotion',
    'evaluate_risk_sizing',
    'initial_batch_state',
    'rank_opportunity_queue',
    'run_risk_budget_comparison',
]
