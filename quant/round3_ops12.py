"""Offline operational and research infrastructure for V12 round three (Q31-Q34).

The module never talks to a model provider, exchange, production database, or
remote server. Callers may inject local handlers and providers for integration.
"""

from __future__ import annotations

import argparse
import ast
import copy
import datetime as dt
import hashlib
import json
import math
import os
from pathlib import Path
import re
from tempfile import NamedTemporaryFile
import threading
from typing import Any, Callable, Iterable, Mapping


UTC = dt.timezone.utc
VERSION = "V12.3"
PIPELINE_STAGES = (
    "ai_proposal",
    "rule_check",
    "isolated_replay",
    "independent_oos",
    "adversarial_audit",
    "demo_candidate",
)
PROPOSAL_SCHEMA_VERSION = "v12.round3.proposal.v1"
PIPELINE_RESULT_SCHEMA_VERSION = "v12.round3.pipeline-result.v2"
ADVISORY_SCHEMA_VERSION = "v12.round3.advisory.v1"
USAGE_SCHEMA_VERSION = "v12.round3.ai-usage.v1"
SCHEDULER_STATE_SCHEMA_VERSION = "v12.round3.scheduler-state.v1"
SCHEDULER_RESULT_SCHEMA_VERSION = "v12.round3.scheduler-result.v1"
OPS_REPORT_SCHEMA_VERSION = "v12.round3.ops.v1"

__all__ = [
    "ADVISORY_SCHEMA_VERSION",
    "AIAdvisor",
    "AIUsageError",
    "AIUsageLedger",
    "ALLOWED_SYMBOLS",
    "ALLOWED_TIMEFRAMES",
    "BudgetExceeded",
    "BudgetUnknown",
    "CADENCES",
    "CONDITION_OPERATORS",
    "DEFAULT_COMPUTE_BUDGET",
    "DEFAULT_MAX_JOBS",
    "DEFAULT_REPORT_PATH",
    "DEFAULT_STATE_PATH",
    "EXAMPLE_STATE_PATH",
    "IdempotencyConflict",
    "JOB_SPECS",
    "OPS_REPORT_SCHEMA_VERSION",
    "PERMISSIONS",
    "PIPELINE_RESULT_SCHEMA_VERSION",
    "PIPELINE_STAGES",
    "PROPOSAL_SCHEMA",
    "PROPOSAL_SCHEMA_VERSION",
    "ProposalPipeline",
    "ProposalSchemaError",
    "SCHEDULER_RESULT_SCHEMA_VERSION",
    "SCHEDULER_STATE_SCHEMA_VERSION",
    "STOP_AT",
    "STOP_AT_DT",
    "STOP_DATE",
    "Scheduler",
    "SchedulerError",
    "USAGE_SCHEMA_VERSION",
    "VERSION",
    "attach_ai_advisory",
    "ai_request_digest",
    "build_ops_report",
    "canonical_bytes",
    "decision_digest",
    "deterministic_rule_check",
    "digest_bytes",
    "digest_json",
    "estimate_usage_cost",
    "iso_utc",
    "latest_schedule_slot",
    "load_scheduler_state",
    "normalize_prices",
    "normalize_usage",
    "parse_utc",
    "proposal_digest",
    "proposal_issues",
    "project_economics",
    "publish_ops_report",
    "run_proposal_pipeline",
    "run_scheduler_once",
    "utc_day",
    "validate_proposal",
]

PERMISSIONS = {
    "live": False,
    "orders": False,
    "aiOverride": False,
    "realTradePromotion": False,
}
ALLOWED_SYMBOLS = ("BTC", "XAU", "QQQ", "SPY")
ALLOWED_TIMEFRAMES = ("15m", "1H", "4H", "1D", "1W")
ALLOWED_DIRECTIONS = ("long", "short", "both")
CONDITION_OPERATORS = (
    "gt",
    "gte",
    "lt",
    "lte",
    "eq",
    "ne",
    "crossesAbove",
    "crossesBelow",
)
SAFE_FUNCTIONS = frozenset(
    {
        "abs",
        "clip",
        "corr",
        "cov",
        "ema",
        "ewm",
        "exp",
        "lag",
        "log",
        "max",
        "mean",
        "min",
        "rank",
        "returns",
        "roc",
        "rolling_max",
        "rolling_mean",
        "rolling_min",
        "rolling_std",
        "rolling_sum",
        "shift",
        "sign",
        "sqrt",
        "std",
        "var",
        "zscore",
    }
)
PROPOSAL_SCHEMA = {
    "$schema": "https://json-schema.org/draft/2020-12/schema",
    "$id": PROPOSAL_SCHEMA_VERSION,
    "$defs": {
        "condition": {
            "description": "Declarative predicate; leaf factor must equal top-level factor.name.",
            "oneOf": [
                {
                    "type": "object",
                    "additionalProperties": False,
                    "required": ["factor", "op", "value"],
                    "properties": {
                        "factor": {"type": "string", "pattern": "^[a-z][a-z0-9_]{0,63}$"},
                        "op": {"enum": list(CONDITION_OPERATORS)},
                        "value": {"type": "number"},
                    },
                },
                {
                    "type": "array",
                    "minItems": 1,
                    "maxItems": 24,
                    "items": {"$ref": "#/$defs/condition"},
                },
                {
                    "type": "object",
                    "additionalProperties": False,
                    "required": ["all"],
                    "properties": {
                        "all": {
                            "type": "array",
                            "minItems": 1,
                            "maxItems": 24,
                            "items": {"$ref": "#/$defs/condition"},
                        }
                    },
                },
                {
                    "type": "object",
                    "additionalProperties": False,
                    "required": ["any"],
                    "properties": {
                        "any": {
                            "type": "array",
                            "minItems": 1,
                            "maxItems": 24,
                            "items": {"$ref": "#/$defs/condition"},
                        }
                    },
                },
                {
                    "type": "object",
                    "additionalProperties": False,
                    "required": ["not"],
                    "properties": {"not": {"$ref": "#/$defs/condition"}},
                },
            ],
        }
    },
    "type": "object",
    "additionalProperties": False,
    "required": [
        "schemaVersion",
        "proposalId",
        "createdAt",
        "source",
        "title",
        "hypothesis",
        "mechanism",
        "symbols",
        "timeframe",
        "direction",
        "factor",
        "rules",
        "invalidation",
        "expectedEffect",
    ],
    "properties": {
        "schemaVersion": {"const": PROPOSAL_SCHEMA_VERSION},
        "proposalId": {"type": "string", "pattern": "^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$"},
        "createdAt": {"type": "string", "format": "date-time"},
        "source": {
            "type": "object",
            "required": ["type", "model"],
            "properties": {
                "type": {"const": "ai"},
                "model": {
                    "type": "string",
                    "maxLength": 160,
                    "pattern": "^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,159}$",
                },
                "provider": {"type": "string", "maxLength": 80},
            },
            "additionalProperties": False,
        },
        "title": {"type": "string", "minLength": 1, "maxLength": 120},
        "hypothesis": {"type": "string", "minLength": 1, "maxLength": 1000},
        "mechanism": {"type": "string", "minLength": 1, "maxLength": 1000},
        "symbols": {
            "type": "array",
            "minItems": 1,
            "maxItems": 4,
            "uniqueItems": True,
            "items": {"enum": list(ALLOWED_SYMBOLS)},
        },
        "timeframe": {"enum": list(ALLOWED_TIMEFRAMES)},
        "direction": {"enum": list(ALLOWED_DIRECTIONS)},
        "factor": {
            "type": "object",
            "required": ["name", "inputs", "formula"],
            "properties": {
                "name": {"type": "string", "pattern": "^[a-z][a-z0-9_]{0,63}$"},
                "inputs": {
                    "type": "array",
                    "minItems": 1,
                    "maxItems": 24,
                    "uniqueItems": True,
                    "items": {"type": "string", "pattern": "^[a-z][a-z0-9_]{0,63}$"},
                },
                "formula": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 500,
                    "description": "Arithmetic AST limited to declared inputs/parameters and allowlisted functions.",
                },
                "lookbackBars": {"type": "integer", "minimum": 1, "maximum": 5000},
            },
            "additionalProperties": False,
        },
        "rules": {
            "type": "object",
            "required": ["entry", "exit", "risk"],
            "properties": {
                "entry": {"$ref": "#/$defs/condition"},
                "exit": {"$ref": "#/$defs/condition"},
                "risk": {
                    "type": "object",
                    "required": ["stopAtr", "maxHoldBars"],
                    "properties": {
                        "stopAtr": {"type": "number", "exclusiveMinimum": 0, "maximum": 10},
                        "targetAtr": {"type": "number", "exclusiveMinimum": 0, "maximum": 20},
                        "maxHoldBars": {"type": "integer", "minimum": 1, "maximum": 1000},
                        "maxRiskUsdt": {"type": "number", "exclusiveMinimum": 0, "maximum": 1},
                        "cooldownBars": {"type": "integer", "minimum": 1, "maximum": 1000},
                    },
                    "additionalProperties": False,
                },
                "parameters": {
                    "type": "object",
                    "propertyNames": {"pattern": "^[a-z][a-z0-9_]{0,63}$"},
                    "additionalProperties": {"type": "number"},
                },
            },
            "additionalProperties": False,
        },
        "invalidation": {
            "type": "array",
            "minItems": 1,
            "maxItems": 12,
            "items": {"type": "string", "minLength": 5, "maxLength": 500},
        },
        "expectedEffect": {"type": "string", "minLength": 1, "maxLength": 500},
    },
}

PROPOSAL_TOP_LEVEL_KEYS = frozenset(PROPOSAL_SCHEMA["properties"])
PROPOSAL_REQUIRED_KEYS = frozenset(PROPOSAL_SCHEMA["required"])
IDENTIFIER = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
PROPOSAL_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$")
MODEL_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,159}$")


class ProposalSchemaError(ValueError):
    """Raised when an AI proposal does not match the restricted schema."""

    def __init__(self, issues: Iterable[str]):
        self.issues = list(issues)
        super().__init__("; ".join(self.issues) or "invalid proposal")


class AIUsageError(ValueError):
    """Base error for invalid AI usage accounting."""


class BudgetExceeded(AIUsageError):
    """Raised when a known cost would exceed the hard daily cap."""


class BudgetUnknown(AIUsageError):
    """Raised when cost cannot be bounded before a provider call."""


class IdempotencyConflict(AIUsageError):
    """Raised when one idempotency key is reused for a different decision."""


class SchedulerError(ValueError):
    """Raised when scheduler configuration or persisted state is invalid."""


def canonical_bytes(data: Any) -> bytes:
    return json.dumps(
        data,
        sort_keys=True,
        ensure_ascii=False,
        allow_nan=False,
        separators=(",", ":"),
    ).encode("utf-8")


def digest_bytes(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def digest_json(data: Any) -> str:
    return digest_bytes(canonical_bytes(data))


def json_copy(data: Any, label: str = "value") -> Any:
    try:
        return json.loads(canonical_bytes(data).decode("utf-8"))
    except (TypeError, ValueError, OverflowError) as exc:
        raise ValueError(f"{label} must be finite JSON data") from exc


def parse_utc(value: Any, field: str = "time") -> dt.datetime:
    if isinstance(value, dt.datetime):
        moment = value
    elif isinstance(value, bool):
        raise ValueError(f"{field} cannot be a boolean")
    elif isinstance(value, int):
        try:
            moment = dt.datetime.fromtimestamp(value / 1000.0, tz=UTC)
        except (OverflowError, OSError, ValueError) as exc:
            raise ValueError(f"{field} is outside the supported millisecond range") from exc
    elif isinstance(value, float):
        if not math.isfinite(value):
            raise ValueError(f"{field} must be finite")
        try:
            moment = dt.datetime.fromtimestamp(value / 1000.0, tz=UTC)
        except (OverflowError, OSError, ValueError) as exc:
            raise ValueError(f"{field} is outside the supported millisecond range") from exc
    elif isinstance(value, str):
        text = value.strip()
        if not text:
            raise ValueError(f"{field} is empty")
        if text.endswith(("Z", "z")):
            text = text[:-1] + "+00:00"
        try:
            moment = dt.datetime.fromisoformat(text)
        except ValueError as exc:
            raise ValueError(f"{field} must be ISO-8601 or epoch milliseconds") from exc
    else:
        raise ValueError(f"{field} must be ISO-8601, datetime, or epoch milliseconds")
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=UTC)
    return moment.astimezone(UTC)


def iso_utc(value: dt.datetime) -> str:
    moment = value.astimezone(UTC)
    timespec = "microseconds" if moment.microsecond else "seconds"
    return moment.isoformat(timespec=timespec).replace("+00:00", "Z")


def utc_day(value: Any) -> str:
    return parse_utc(value, "time").date().isoformat()


def _text_issue(value: Any, where: str, minimum: int, maximum: int) -> str | None:
    if not isinstance(value, str):
        return f"{where} must be a string"
    cleaned = value.strip()
    if not minimum <= len(cleaned) <= maximum:
        return f"{where} length must be between {minimum} and {maximum}"
    if any(ord(ch) < 32 and ch not in "\n\t" for ch in cleaned):
        return f"{where} contains control characters"
    return None


def _number(value: Any, where: str, issues: list[str]) -> float | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        issues.append(f"{where} must be a number")
        return None
    number = float(value)
    if not math.isfinite(number):
        issues.append(f"{where} must be finite")
        return None
    return number


def _formula_identifiers(formula: str, where: str, issues: list[str]) -> set[str]:
    used: set[str] = set()
    nodes = 0

    def walk(node: ast.AST, depth: int) -> None:
        nonlocal nodes
        nodes += 1
        if nodes > 160 or depth > 24:
            issues.append(f"{where} is too complex")
            return
        if isinstance(node, ast.Expression):
            walk(node.body, depth + 1)
            return
        if isinstance(node, ast.BinOp):
            if not isinstance(node.op, (ast.Add, ast.Sub, ast.Mult, ast.Div, ast.Mod, ast.Pow)):
                issues.append(f"{where} uses an unsupported binary operator")
                return
            walk(node.left, depth + 1)
            walk(node.right, depth + 1)
            return
        if isinstance(node, ast.UnaryOp):
            if not isinstance(node.op, (ast.UAdd, ast.USub)):
                issues.append(f"{where} uses an unsupported unary operator")
                return
            walk(node.operand, depth + 1)
            return
        if isinstance(node, ast.Constant):
            if (
                isinstance(node.value, bool)
                or not isinstance(node.value, (int, float))
                or not math.isfinite(float(node.value))
                or abs(float(node.value)) > 1e9
            ):
                issues.append(f"{where} constants must be finite numbers within 1e9")
            return
        if isinstance(node, ast.Name):
            if not IDENTIFIER.fullmatch(node.id) or node.id.startswith("__"):
                issues.append(f"{where} has an unsafe identifier: {node.id}")
            else:
                used.add(node.id)
            return
        if isinstance(node, ast.Call):
            if not isinstance(node.func, ast.Name) or node.func.id not in SAFE_FUNCTIONS:
                issues.append(f"{where} calls a function outside the allowlist")
                return
            if node.keywords:
                issues.append(f"{where} does not allow keyword arguments")
                return
            if len(node.args) > 12:
                issues.append(f"{where} call has too many arguments")
                return
            for argument in node.args:
                walk(argument, depth + 1)
            return
        issues.append(f"{where} uses unsupported syntax: {type(node).__name__}")

    try:
        tree = ast.parse(formula, mode="eval")
    except SyntaxError:
        issues.append(f"{where} is not a valid arithmetic expression")
        return set()
    walk(tree, 0)
    return used


def _condition_issues(condition: Any, factor_name: str | None, where: str, issues: list[str], depth: int = 0) -> None:
    if depth > 8:
        issues.append(f"{where} is nested too deeply")
        return
    if isinstance(condition, list):
        if not 1 <= len(condition) <= 24:
            issues.append(f"{where} must contain between 1 and 24 conditions")
            return
        for index, item in enumerate(condition):
            _condition_issues(item, factor_name, f"{where}[{index}]", issues, depth + 1)
        return
    if not isinstance(condition, Mapping):
        issues.append(f"{where} must be a condition object or list")
        return
    keys = set(condition)
    if keys == {"factor", "op", "value"}:
        if condition.get("factor") != factor_name:
            issues.append(f"{where}.factor must reference {factor_name}")
        if condition.get("op") not in CONDITION_OPERATORS:
            issues.append(f"{where}.op is not allowed")
        _number(condition.get("value"), f"{where}.value", issues)
        return
    if keys in ({"all"}, {"any"}):
        children = next(iter(condition.values()))
        _condition_issues(children, factor_name, f"{where}.{next(iter(keys))}", issues, depth + 1)
        return
    if keys == {"not"}:
        _condition_issues(condition["not"], factor_name, f"{where}.not", issues, depth + 1)
        return
    issues.append(f"{where} has invalid condition keys")


def _proposal_issues(proposal: Any) -> tuple[list[str], dict[str, Any] | None]:
    issues: list[str] = []
    if not isinstance(proposal, Mapping):
        return ["proposal must be an object"], None
    keys = set(proposal)
    missing = sorted(PROPOSAL_REQUIRED_KEYS - keys)
    if missing:
        issues.append("missing required keys: " + ", ".join(missing))
    unknown = sorted(keys - PROPOSAL_TOP_LEVEL_KEYS)
    if unknown:
        issues.append("unknown keys: " + ", ".join(unknown))
    if proposal.get("schemaVersion") != PROPOSAL_SCHEMA_VERSION:
        issues.append(f"schemaVersion must equal {PROPOSAL_SCHEMA_VERSION}")
    proposal_id = proposal.get("proposalId")
    if not isinstance(proposal_id, str) or not PROPOSAL_ID.fullmatch(proposal_id):
        issues.append("proposalId has an invalid format")
    created_at = proposal.get("createdAt")
    normalized_created: str | None = None
    if not isinstance(created_at, str):
        issues.append("createdAt must be an ISO-8601 string")
    else:
        try:
            normalized_created = iso_utc(parse_utc(created_at, "createdAt"))
        except ValueError as exc:
            issues.append(str(exc))
    source = proposal.get("source")
    normalized_source: dict[str, Any] | None = None
    if not isinstance(source, Mapping):
        issues.append("source must be an object")
    else:
        source_keys = set(source)
        source_missing = {"type", "model"} - source_keys
        source_unknown = source_keys - {"type", "model", "provider"}
        if source_missing:
            issues.append("source is missing: " + ", ".join(sorted(source_missing)))
        if source_unknown:
            issues.append("source has unknown keys: " + ", ".join(sorted(source_unknown)))
        if source.get("type") != "ai":
            issues.append("source.type must equal ai")
        model = source.get("model")
        if not isinstance(model, str) or not MODEL_ID.fullmatch(model):
            issues.append("source.model has an invalid format")
        provider = source.get("provider")
        if provider is not None and (
            not isinstance(provider, str)
            or not 1 <= len(provider.strip()) <= 80
            or any(ord(ch) < 32 for ch in provider)
        ):
            issues.append("source.provider must be text of at most 80 characters")
        if not source_missing and not source_unknown:
            normalized_source = {"type": "ai", "model": model}
            if provider is not None:
                normalized_source["provider"] = provider.strip()

    for field, maximum in (("title", 120), ("hypothesis", 1000), ("mechanism", 1000), ("expectedEffect", 500)):
        problem = _text_issue(proposal.get(field), field, 1, maximum)
        if problem:
            issues.append(problem)

    symbols = proposal.get("symbols")
    normalized_symbols: list[str] | None = None
    if not isinstance(symbols, list) or not symbols:
        issues.append("symbols must be a non-empty list")
    elif any(not isinstance(symbol, str) or symbol not in ALLOWED_SYMBOLS for symbol in symbols):
        issues.append("symbols may only contain BTC, XAU, QQQ, SPY")
    elif len(set(symbols)) != len(symbols):
        issues.append("symbols must be unique")
    else:
        normalized_symbols = list(symbols)
    if proposal.get("timeframe") not in ALLOWED_TIMEFRAMES:
        issues.append("timeframe is not allowed")
    if proposal.get("direction") not in ALLOWED_DIRECTIONS:
        issues.append("direction is not allowed")

    rules = proposal.get("rules")
    parameters: dict[str, float] = {}
    if not isinstance(rules, Mapping):
        issues.append("rules must be an object")
    else:
        rules_missing = {"entry", "exit", "risk"} - set(rules)
        rules_unknown = set(rules) - {"entry", "exit", "risk", "parameters"}
        if rules_missing:
            issues.append("rules is missing: " + ", ".join(sorted(rules_missing)))
        if rules_unknown:
            issues.append("rules has unknown keys: " + ", ".join(sorted(rules_unknown)))
        raw_parameters = rules.get("parameters", {})
        if not isinstance(raw_parameters, Mapping):
            issues.append("rules.parameters must be an object")
        else:
            if len(raw_parameters) > 32:
                issues.append("rules.parameters has too many entries")
            for name, raw_value in raw_parameters.items():
                if not isinstance(name, str) or not IDENTIFIER.fullmatch(name) or name in SAFE_FUNCTIONS:
                    issues.append(f"rules.parameters has invalid name: {name}")
                    continue
                numeric = _number(raw_value, f"rules.parameters.{name}", issues)
                if numeric is not None:
                    parameters[name] = numeric
        risk = rules.get("risk")
        if rules_missing or not isinstance(risk, Mapping):
            if "risk" in rules and not isinstance(risk, Mapping):
                issues.append("rules.risk must be an object")
        else:
            allowed_risk = {"stopAtr", "targetAtr", "maxHoldBars", "maxRiskUsdt", "cooldownBars"}
            if set(risk) - allowed_risk:
                issues.append("rules.risk has unknown keys")
            if "stopAtr" not in risk:
                issues.append("rules.risk.stopAtr is required")
            if "maxHoldBars" not in risk:
                issues.append("rules.risk.maxHoldBars is required")
            if "stopAtr" in risk:
                stop = _number(risk["stopAtr"], "rules.risk.stopAtr", issues)
                if stop is not None and not 0 < stop <= 10:
                    issues.append("rules.risk.stopAtr must be in (0, 10]")
            if "targetAtr" in risk:
                target = _number(risk["targetAtr"], "rules.risk.targetAtr", issues)
                if target is not None and not 0 < target <= 20:
                    issues.append("rules.risk.targetAtr must be in (0, 20]")
            if "maxRiskUsdt" in risk:
                max_risk = _number(risk["maxRiskUsdt"], "rules.risk.maxRiskUsdt", issues)
                if max_risk is not None and not 0 < max_risk <= 1:
                    issues.append("rules.risk.maxRiskUsdt must be in (0, 1]")
            for name, upper in (("maxHoldBars", 1000), ("cooldownBars", 1000)):
                if name in risk:
                    value = risk[name]
                    if isinstance(value, bool) or not isinstance(value, int) or not 1 <= value <= upper:
                        issues.append(f"rules.risk.{name} must be an integer in [1, {upper}]")
    factor = proposal.get("factor")
    factor_name: str | None = None
    normalized_factor: dict[str, Any] | None = None
    if not isinstance(factor, Mapping):
        issues.append("factor must be an object")
    else:
        factor_missing = {"name", "inputs", "formula"} - set(factor)
        factor_unknown = set(factor) - {"name", "inputs", "formula", "lookbackBars"}
        if factor_missing:
            issues.append("factor is missing: " + ", ".join(sorted(factor_missing)))
        if factor_unknown:
            issues.append("factor has unknown keys: " + ", ".join(sorted(factor_unknown)))
        raw_name = factor.get("name")
        if not isinstance(raw_name, str) or not IDENTIFIER.fullmatch(raw_name):
            issues.append("factor.name has an invalid format")
        else:
            factor_name = raw_name
        inputs = factor.get("inputs")
        normalized_inputs: list[str] | None = None
        if not isinstance(inputs, list) or not inputs or len(inputs) > 24:
            issues.append("factor.inputs must contain between 1 and 24 names")
        elif any(not isinstance(name, str) or not IDENTIFIER.fullmatch(name) for name in inputs):
            issues.append("factor.inputs contains an invalid name")
        elif len(set(inputs)) != len(inputs):
            issues.append("factor.inputs must be unique")
        else:
            normalized_inputs = list(inputs)
        formula = factor.get("formula")
        if not isinstance(formula, str) or not 1 <= len(formula.strip()) <= 500:
            issues.append("factor.formula must be non-empty text of at most 500 characters")
        else:
            formula = formula.strip()
            used = _formula_identifiers(formula, "factor.formula", issues)
            allowed_names = set(normalized_inputs or []) | set(parameters)
            unknown_names = sorted(used - allowed_names)
            if unknown_names:
                issues.append("factor.formula uses undeclared names: " + ", ".join(unknown_names))
        lookback = factor.get("lookbackBars")
        if lookback is not None and (
            isinstance(lookback, bool) or not isinstance(lookback, int) or not 1 <= lookback <= 5000
        ):
            issues.append("factor.lookbackBars must be an integer in [1, 5000]")
        if normalized_inputs is not None and isinstance(formula, str):
            normalized_factor = {"name": factor_name, "inputs": normalized_inputs, "formula": formula}
            if lookback is not None:
                normalized_factor["lookbackBars"] = lookback

    if isinstance(rules, Mapping):
        if "entry" in rules:
            if factor_name is None:
                issues.append("rules.entry cannot be checked without a valid factor.name")
            else:
                _condition_issues(rules["entry"], factor_name, "rules.entry", issues)
        if "exit" in rules:
            if factor_name is None:
                issues.append("rules.exit cannot be checked without a valid factor.name")
            else:
                _condition_issues(rules["exit"], factor_name, "rules.exit", issues)

    invalidation = proposal.get("invalidation")
    normalized_invalidation: list[str] | None = None
    if not isinstance(invalidation, list) or not 1 <= len(invalidation) <= 12:
        issues.append("invalidation must contain between 1 and 12 strings")
    else:
        normalized_invalidation = []
        for index, item in enumerate(invalidation):
            problem = _text_issue(item, f"invalidation[{index}]", 5, 500)
            if problem:
                issues.append(problem)
            else:
                normalized_invalidation.append(item.strip())

    if issues:
        return issues, None
    normalized = {
        "schemaVersion": PROPOSAL_SCHEMA_VERSION,
        "proposalId": proposal_id,
        "createdAt": normalized_created,
        "source": normalized_source,
        "title": proposal["title"].strip(),
        "hypothesis": proposal["hypothesis"].strip(),
        "mechanism": proposal["mechanism"].strip(),
        "symbols": normalized_symbols,
        "timeframe": proposal["timeframe"],
        "direction": proposal["direction"],
        "factor": normalized_factor,
        "rules": {
            "entry": json_copy(rules["entry"], "rules.entry"),
            "exit": json_copy(rules["exit"], "rules.exit"),
            "risk": {name: value for name, value in rules["risk"].items()},
        },
        "invalidation": normalized_invalidation,
        "expectedEffect": proposal["expectedEffect"].strip(),
    }
    if parameters:
        normalized["rules"]["parameters"] = parameters
    return [], normalized


def proposal_issues(proposal: Any) -> list[str]:
    """Return every static schema issue without mutating the proposal."""

    return _proposal_issues(proposal)[0]


def validate_proposal(proposal: Any) -> dict[str, Any]:
    """Validate and return a normalized copy of a declarative AI proposal."""

    issues, normalized = _proposal_issues(proposal)
    if issues or normalized is None:
        raise ProposalSchemaError(issues)
    return normalized


def proposal_digest(proposal: Any) -> str:
    return digest_json(validate_proposal(proposal))


def deterministic_rule_check(proposal: Any) -> dict[str, Any]:
    """Run the deterministic static rule gate used by stage two."""

    try:
        normalized = validate_proposal(proposal)
    except ProposalSchemaError as exc:
        return {
            "status": "failed",
            "error": {"code": "proposal_schema_invalid", "issues": exc.issues},
            "checks": {"schema": False, "declarativeOnly": False},
        }
    return {
        "status": "passed",
        "proposalId": normalized["proposalId"],
        "proposalHash": digest_json(normalized),
        "checks": {
            "schema": True,
            "declarativeOnly": True,
            "restrictedSymbols": True,
            "formulaAllowlist": True,
            "riskBounds": True,
        },
    }


def _real_trade_requested(value: Any, path: str = "stage") -> str | None:
    forbidden_true = {
        "aiOverride",
        "approveLive",
        "autoTrade",
        "executeTrade",
        "executeOrders",
        "liveExecution",
        "liveOrders",
        "liveTrading",
        "orderRequest",
        "placeOrders",
        "promoteRealTrades",
        "realTradePromotion",
        "submitOrder",
    }
    forbidden_presence = {"auto_trade", "execute_trade", "place_order", "submit_order"}
    permission_blocks = {"permissions", "permissionRequest", "requestedPermissions"}
    promotion_blocks = {"promotion", "promoted", "promotionTarget"}
    permission_flags = {"orders", "live", "realTrading", "aiOverride"}
    if isinstance(value, Mapping):
        for key, child in value.items():
            child_path = f"{path}.{key}"
            if key in forbidden_true and child not in (False, None, 0):
                return child_path
            if key in forbidden_presence and child:
                return child_path
            if key in permission_blocks and isinstance(child, Mapping):
                for flag in permission_flags:
                    if child.get(flag) not in (False, None, 0):
                        return f"{child_path}.{flag}"
            if key in promotion_blocks and isinstance(child, Mapping):
                for flag in {"approvedLive", "live", "orders", "realTrades", "realTrading"}:
                    if child.get(flag) not in (False, None, 0):
                        return f"{child_path}.{flag}"
            if key in {"promotion", "promotionTarget"} and isinstance(child, str):
                if child.strip().lower() in {"live", "real", "production", "exchange"}:
                    return child_path
            found = _real_trade_requested(child, child_path)
            if found:
                return found
    elif isinstance(value, list):
        for index, child in enumerate(value):
            found = _real_trade_requested(child, f"{path}[{index}]")
            if found:
                return found
    return None


def _normalize_stage_result(stage: str, index: int, raw: Any) -> tuple[dict[str, Any], dict[str, Any] | None]:
    record: dict[str, Any] = {"index": index, "stage": stage}
    if raw is None:
        return record, {
            "code": "stage_skipped",
            "message": f"{stage} was not supplied",
        }
    if isinstance(raw, bool):
        status = "passed" if raw else "failed"
        payload: dict[str, Any] = {}
    elif isinstance(raw, Mapping):
        try:
            payload = json_copy(dict(raw), f"{stage} result")
        except ValueError:
            return record, {
                "code": "stage_result_invalid",
                "message": f"{stage} result must be finite JSON data",
            }
        raw_status = payload.get("status")
        passed = payload.get("passed")
        skipped = payload.get("skipped")
        if raw_status is None:
            if skipped is True:
                status = "skipped"
            elif isinstance(passed, bool):
                status = "passed" if passed else "failed"
            elif skipped is False:
                status = "passed"
            else:
                return record, {
                    "code": "stage_result_invalid",
                    "message": f"{stage} result must contain status or passed",
                }
        elif not isinstance(raw_status, str):
            return record, {
                "code": "stage_result_invalid",
                "message": f"{stage} status must be text",
            }
        else:
            normalized = raw_status.strip().lower()
            if normalized in {"passed", "pass", "ok", "success", "completed", "done"}:
                status = "passed"
            elif normalized in {"skipped", "skip", "not_run", "missing"}:
                status = "skipped"
            elif normalized in {"failed", "fail", "rejected", "blocked", "error", "paused"}:
                status = "failed"
            else:
                return record, {
                    "code": "stage_result_invalid",
                    "message": f"{stage} returned an unknown status",
                }
        if skipped is True:
            status = "skipped"
        if isinstance(passed, bool):
            expected = "passed" if passed else "failed"
            if status != "skipped" and status != expected:
                return record, {
                    "code": "stage_result_invalid",
                    "message": f"{stage} has conflicting status and passed fields",
                }
    else:
        return record, {
            "code": "stage_result_invalid",
            "message": f"{stage} result must be an object or boolean",
        }
    requested = _real_trade_requested(payload, stage)
    if requested:
        return record, {
            "code": "real_trade_promotion_forbidden",
            "message": f"{stage} attempted a live or order action at {requested}",
        }
    record["status"] = status
    record["result"] = payload
    if status == "skipped":
        return record, {
            "code": "stage_skipped",
            "message": f"{stage} reported skipped",
        }
    if status == "failed":
        failure = {
            "code": "stage_failed",
            "message": f"{stage} failed",
        }
        if "error" in payload:
            failure["detail"] = payload["error"]
        return record, failure
    return record, None


def _append_failure_log(path: Path, outcome: Mapping[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    entry = {
        "schemaVersion": "v12.round3.pipeline-failure.v1",
        "at": outcome.get("at"),
        "proposalId": outcome.get("proposalId"),
        "proposalHash": outcome.get("proposalHash"),
        "status": outcome.get("status"),
        "failedStage": outcome.get("failedStage"),
        "failure": outcome.get("failure"),
        "permissions": outcome.get("permissions"),
    }
    with path.open("a", encoding="utf-8", newline="\n") as handle:
        handle.write(canonical_bytes(entry).decode("utf-8") + "\n")
        handle.flush()
        os.fsync(handle.fileno())


def _finish_pipeline(
    *,
    proposal_id: str | None,
    proposal_hash: str | None,
    records: list[dict[str, Any]],
    failed: tuple[str, dict[str, Any]] | None,
    at: str | None,
    failure_log: Path | None,
) -> dict[str, Any]:
    stages = list(records)
    if failed:
        failed_stage, failure = failed
        for record in stages:
            if record["stage"] == failed_stage:
                if record.get("status") not in {"skipped", "failed", "missing"}:
                    record["status"] = "failed"
                record.setdefault("failure", failure)
        seen_failed = False
        for record in stages:
            if record["stage"] == failed_stage:
                seen_failed = True
                continue
            if seen_failed and record["status"] == "pending":
                record["status"] = "blocked"
        status = "rejected"
        candidate = False
        failed_stage_name = failed_stage
        failure_payload = dict(failure)
        failure_payload["stage"] = failed_stage
    else:
        status = "candidate"
        candidate = True
        failed_stage_name = None
        failure_payload = None
    for index, stage in enumerate(PIPELINE_STAGES, start=1):
        if not any(record["stage"] == stage for record in stages):
            stages.append({"index": index, "stage": stage, "status": "blocked"})
    stages.sort(key=lambda item: item["index"])
    outcome: dict[str, Any] = {
        "schemaVersion": PIPELINE_RESULT_SCHEMA_VERSION,
        "proposalId": proposal_id,
        "proposalHash": proposal_hash,
        "status": status,
        "candidate": candidate,
        "at": at,
        "stages": stages,
        "failedStage": failed_stage_name,
        "failure": failure_payload,
        "failureRecorded": failure_payload is not None,
        "promotion": {
            "demoCandidate": candidate,
            "realTrades": False,
            "approvedLive": False,
        },
        "permissions": dict(PERMISSIONS),
    }
    if failure_payload is not None and failure_log is not None:
        _append_failure_log(failure_log, outcome)
        outcome["failureLog"] = str(failure_log)
    return outcome


def run_proposal_pipeline(
    proposal: Any,
    stage_results: Mapping[str, Any] | list[Any] | None = None,
    *,
    at: Any = None,
    failure_log: str | Path | None = None,
) -> dict[str, Any]:
    """Evaluate six strict stages; skipped or missing stages reject the proposal."""

    at_iso = iso_utc(parse_utc(at, "at")) if at is not None else None
    log_path = Path(failure_log) if failure_log is not None else None
    raw_id = proposal.get("proposalId") if isinstance(proposal, Mapping) else None
    proposal_id = raw_id if isinstance(raw_id, str) else None
    try:
        normalized = validate_proposal(proposal)
    except ProposalSchemaError as exc:
        records = [
            {
                "index": 1,
                "stage": "ai_proposal",
                "status": "failed",
                "failure": {"code": "proposal_schema_invalid", "message": "proposal schema validation failed", "issues": exc.issues},
            }
        ]
        for index, stage in enumerate(PIPELINE_STAGES[1:], start=2):
            records.append({"index": index, "stage": stage, "status": "blocked"})
        failure = {"code": "proposal_schema_invalid", "message": "proposal schema validation failed", "issues": exc.issues}
        return _finish_pipeline(
            proposal_id=proposal_id,
            proposal_hash=None,
            records=records,
            failed=("ai_proposal", failure),
            at=at_iso,
            failure_log=log_path,
        )
    proposal_hash = digest_json(normalized)
    proposal_id = normalized["proposalId"]
    provided: dict[str, Any] = {}
    explicit_stage_one = False
    if stage_results is None:
        raw_stages: Mapping[str, Any] = {}
    elif isinstance(stage_results, Mapping):
        raw_stages = stage_results
    elif isinstance(stage_results, list):
        if len(stage_results) != len(PIPELINE_STAGES):
            records = []
            for index, stage in enumerate(PIPELINE_STAGES, start=1):
                records.append(
                    {
                        "index": index,
                        "stage": stage,
                        "status": "pending" if index == 1 else "blocked",
                    }
                )
            failure = {
                "code": "stage_skipped",
                "message": "ordered stage list must contain exactly six stages",
            }
            return _finish_pipeline(
                proposal_id=proposal_id,
                proposal_hash=proposal_hash,
                records=records,
                failed=("ai_proposal", failure),
                at=at_iso,
                failure_log=log_path,
            )
        raw_stages = {}
        for index, item in enumerate(stage_results, start=1):
            if not isinstance(item, Mapping) or item.get("stage") != PIPELINE_STAGES[index - 1]:
                records = []
                for position, stage in enumerate(PIPELINE_STAGES, start=1):
                    records.append({"index": position, "stage": stage, "status": "pending" if position == 1 else "blocked"})
                failure = {
                    "code": "stage_order_invalid",
                    "message": f"stage {index} must be {PIPELINE_STAGES[index - 1]}",
                }
                return _finish_pipeline(
                    proposal_id=proposal_id,
                    proposal_hash=proposal_hash,
                    records=records,
                    failed=("ai_proposal", failure),
                    at=at_iso,
                    failure_log=log_path,
                )
            raw_stages[PIPELINE_STAGES[index - 1]] = item
        explicit_stage_one = True
    else:
        raise TypeError("stage_results must be a mapping, a six-item list, or None")
    unknown_stages = sorted(set(raw_stages) - set(PIPELINE_STAGES))
    if unknown_stages:
        records = [
            {
                "index": 1,
                "stage": "ai_proposal",
                "status": "failed",
                "failure": {
                    "code": "stage_order_invalid",
                    "message": "unknown stages: " + ", ".join(unknown_stages),
                },
            }
        ] + [{"index": index, "stage": stage, "status": "blocked"} for index, stage in enumerate(PIPELINE_STAGES[1:], start=2)]
        failure = {"code": "stage_order_invalid", "message": "unknown stages: " + ", ".join(unknown_stages)}
        return _finish_pipeline(
            proposal_id=proposal_id,
            proposal_hash=proposal_hash,
            records=records,
            failed=("ai_proposal", failure),
            at=at_iso,
            failure_log=log_path,
        )

    records: list[dict[str, Any]] = []
    if explicit_stage_one or "ai_proposal" in raw_stages:
        record, failure = _normalize_stage_result("ai_proposal", 1, raw_stages.get("ai_proposal"))
    else:
        record = {
            "index": 1,
            "stage": "ai_proposal",
            "status": "passed",
            "result": {
                "schemaVersion": PROPOSAL_SCHEMA_VERSION,
                "proposalId": proposal_id,
                "proposalHash": proposal_hash,
            },
        }
        failure = None
    text = normalized.get("schemaVersion", PROPOSAL_SCHEMA_VERSION)
    record.setdefault("result", {})["validatedSchemaVersion"] = text
    record["result"]["proposalHash"] = proposal_hash
    records.append(record)
    if failure:
        for index, stage in enumerate(PIPELINE_STAGES[1:], start=2):
            records.append({"index": index, "stage": stage, "status": "pending"})
        return _finish_pipeline(
            proposal_id=proposal_id,
            proposal_hash=proposal_hash,
            records=records,
            failed=("ai_proposal", failure),
            at=at_iso,
            failure_log=log_path,
        )
    for index, stage in enumerate(PIPELINE_STAGES[1:], start=2):
        record, failure = _normalize_stage_result(stage, index, raw_stages.get(stage))
        if failure and failure["code"] == "stage_skipped" and stage not in raw_stages:
            record["status"] = "missing"
        records.append(record)
        if failure:
            for later_index, later_stage in enumerate(PIPELINE_STAGES[index:], start=index + 1):
                records.append({"index": later_index, "stage": later_stage, "status": "pending"})
            return _finish_pipeline(
                proposal_id=proposal_id,
                proposal_hash=proposal_hash,
                records=records,
                failed=(stage, failure),
                at=at_iso,
                failure_log=log_path,
            )
    return _finish_pipeline(
        proposal_id=proposal_id,
        proposal_hash=proposal_hash,
        records=records,
        failed=None,
        at=at_iso,
        failure_log=log_path,
    )


class ProposalPipeline:
    """Execute proposal handlers in canonical order and enforce stage continuity."""

    def __init__(
        self,
        handlers: Mapping[str, Callable[[dict[str, Any], dict[str, Any]], Any]] | None = None,
        *,
        failure_log: str | Path | None = None,
    ):
        self.handlers = dict(handlers or {})
        unknown = sorted(set(self.handlers) - set(PIPELINE_STAGES[1:]))
        if unknown:
            raise ValueError("handlers may only define downstream stages: " + ", ".join(unknown))
        self.failure_log = failure_log

    def run(self, proposal: Any, *, at: Any = None) -> dict[str, Any]:
        try:
            normalized = validate_proposal(proposal)
        except ProposalSchemaError:
            return run_proposal_pipeline(proposal, {}, at=at, failure_log=self.failure_log)
        proposal_hash = digest_json(normalized)
        results: dict[str, Any] = {}
        prior: list[dict[str, Any]] = [
            {
                "stage": "ai_proposal",
                "status": "passed",
                "proposalHash": proposal_hash,
            }
        ]
        for stage in PIPELINE_STAGES[1:]:
            handler = self.handlers.get(stage)
            if handler is None:
                break
            context = {
                "proposal": copy.deepcopy(normalized),
                "proposalHash": proposal_hash,
                "priorStages": copy.deepcopy(prior),
            }
            try:
                result = handler(copy.deepcopy(normalized), context)
            except Exception as exc:
                result = {
                    "status": "failed",
                    "error": {
                        "code": "handler_exception",
                        "type": type(exc).__name__,
                        "message": str(exc)[:500],
                    },
                }
            results[stage] = result
            record, failure = _normalize_stage_result(stage, PIPELINE_STAGES.index(stage) + 1, result)
            prior.append({"stage": stage, "status": record.get("status"), "failure": failure})
            if failure:
                break
        return run_proposal_pipeline(normalized, results, at=at, failure_log=self.failure_log)


def decision_digest(decision: Any) -> str:
    """Hash a deterministic rule decision using canonical JSON."""

    return digest_json(decision)


def attach_ai_advisory(
    decision: Any,
    advisory: Any = None,
    *,
    status: str = "ok",
    error: Any = None,
) -> dict[str, Any]:
    """Return a separated envelope without mutating the deterministic decision."""

    deterministic = json_copy(decision, "deterministic decision")
    before = digest_json(deterministic)
    try:
        advisory_copy = json_copy(advisory, "advisory") if advisory is not None else None
    except ValueError:
        advisory_copy = {"text": str(advisory)}
    error_copy = json_copy(error, "advisory error") if error is not None else None
    after = digest_json(deterministic)
    return {
        "schemaVersion": ADVISORY_SCHEMA_VERSION,
        "status": status,
        "deterministicDecision": deterministic,
        "decisionHash": before,
        "decisionHashAfter": after,
        "unchanged": before == after,
        "advisory": advisory_copy,
        "error": error_copy,
        "separation": {
            "mode": "advisory_only",
            "decisionChanged": before != after,
            "aiOverride": False,
            "orders": False,
            "live": False,
        },
        "permissions": dict(PERMISSIONS),
    }


_UNSET = object()
TOKEN_ALIASES = {
    "inputTokens": ("inputTokens", "input_tokens", "prompt_tokens", "promptTokens"),
    "outputTokens": ("outputTokens", "output_tokens", "completion_tokens", "completionTokens"),
    "totalTokens": ("totalTokens", "total_tokens"),
    "cachedInputTokens": ("cachedInputTokens", "cached_input_tokens", "cacheReadTokens", "cache_read_tokens"),
}
PRICE_ALIASES = {
    "inputPerMillion": ("inputPerMillion", "input_per_million"),
    "outputPerMillion": ("outputPerMillion", "output_per_million"),
    "cacheReadPerMillion": ("cacheReadPerMillion", "cache_read_per_million"),
    "perMillion": ("perMillion", "per_million"),
    "currency": ("currency",),
}


def _nonnegative_number(value: Any, field: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise AIUsageError(f"{field} must be a non-negative number")
    number = float(value)
    if not math.isfinite(number) or number < 0:
        raise AIUsageError(f"{field} must be a finite non-negative number")
    return number


def normalize_prices(prices: Any) -> dict[str, Any] | None:
    if prices is None:
        return None
    if not isinstance(prices, Mapping):
        raise AIUsageError("prices must be an object or None")
    normalized: dict[str, Any] = {}
    for canonical, aliases in PRICE_ALIASES.items():
        present = [(alias, prices[alias]) for alias in aliases if alias in prices]
        if not present:
            continue
        values = [value for _, value in present]
        if any(value != values[0] for value in values[1:]):
            raise AIUsageError(f"conflicting price aliases for {canonical}")
        value = values[0]
        if canonical == "currency":
            if value != "USD":
                raise AIUsageError("only USD pricing is supported")
            normalized[canonical] = value
        else:
            normalized[canonical] = _nonnegative_number(value, canonical)
    known_inputs = set()
    for aliases in PRICE_ALIASES.values():
        known_inputs.update(aliases)
    unknown = set(prices) - known_inputs
    if unknown:
        raise AIUsageError("unknown price fields: " + ", ".join(sorted(map(str, unknown))))
    if not any(key in normalized for key in ("inputPerMillion", "outputPerMillion", "cacheReadPerMillion", "perMillion")):
        raise AIUsageError("prices must include at least one per-million price")
    normalized.setdefault("currency", "USD")
    return normalized


def normalize_usage(usage: Any) -> dict[str, int | None]:
    normalized: dict[str, int | None] = {key: None for key in TOKEN_ALIASES}
    if usage is None:
        return normalized
    if not isinstance(usage, Mapping):
        raise AIUsageError("usage must be an object or None")
    for canonical, aliases in TOKEN_ALIASES.items():
        present = [(alias, usage[alias]) for alias in aliases if alias in usage]
        if not present:
            continue
        values = [value for _, value in present]
        if any(value != values[0] for value in values[1:]):
            raise AIUsageError(f"conflicting usage aliases for {canonical}")
        value = values[0]
        if value is None:
            continue
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            raise AIUsageError(f"{canonical} must be a non-negative integer or null")
        normalized[canonical] = value
    if (
        normalized["cachedInputTokens"] is not None
        and normalized["inputTokens"] is not None
        and normalized["cachedInputTokens"] > normalized["inputTokens"]
    ):
        raise AIUsageError("cachedInputTokens cannot exceed inputTokens")
    if (
        normalized["totalTokens"] is not None
        and normalized["inputTokens"] is not None
        and normalized["outputTokens"] is not None
        and normalized["totalTokens"] < normalized["inputTokens"] + normalized["outputTokens"]
    ):
        raise AIUsageError("totalTokens cannot be less than inputTokens plus outputTokens")
    return normalized


def estimate_usage_cost(tokens: Mapping[str, int | None], prices: Any) -> float | None:
    normalized_prices = normalize_prices(prices)
    if normalized_prices is None:
        return None
    input_tokens = tokens.get("inputTokens")
    output_tokens = tokens.get("outputTokens")
    total_tokens = tokens.get("totalTokens")
    cached_tokens = tokens.get("cachedInputTokens")
    if input_tokens is None and output_tokens is None and total_tokens is None and cached_tokens is None:
        return None
    if input_tokens is not None and output_tokens is not None:
        if total_tokens is not None and total_tokens != input_tokens + output_tokens:
            return None
        input_price = normalized_prices.get("inputPerMillion")
        output_price = normalized_prices.get("outputPerMillion")
        if input_price is None or output_price is None:
            return None
        cached_count = cached_tokens if cached_tokens is not None else 0
        regular_count = input_tokens - cached_count
        cache_price = normalized_prices.get("cacheReadPerMillion")
        if cached_count and cache_price is None:
            return None
        cost = regular_count * input_price / 1_000_000
        if cached_count:
            cost += cached_count * cache_price / 1_000_000
        cost += output_tokens * output_price / 1_000_000
        return round(cost, 12)
    if input_tokens is None and output_tokens is None and total_tokens is not None:
        price = normalized_prices.get("perMillion")
        if price is None:
            return None
        return round(total_tokens * price / 1_000_000, 12)
    return None


def _usage_key(value: Any) -> str:
    if not isinstance(value, str) or not 1 <= len(value.strip()) <= 200:
        raise AIUsageError("idempotency key must be text between 1 and 200 characters")
    return value.strip()


def _event_day(value: Any, field: str = "at") -> tuple[dt.datetime, str]:
    moment = parse_utc(value, field)
    return moment, moment.date().isoformat()


REQUEST_DIGEST = re.compile(r"^[0-9a-f]{64}$")


def _validated_request_digest(value: Any, field: str = "request_digest") -> str:
    if not isinstance(value, str) or not REQUEST_DIGEST.fullmatch(value):
        raise AIUsageError(f"{field} must be a lowercase SHA-256 digest")
    return value


def ai_request_digest(
    decision: Any,
    *,
    prompt: str,
    model: str,
    context: Any = None,
    code: Any = None,
    params: Any = None,
) -> str:
    """Hash every input that can change an advisory response."""

    if not isinstance(prompt, str):
        raise AIUsageError("prompt must be text")
    if not isinstance(model, str) or not MODEL_ID.fullmatch(model):
        raise AIUsageError("model has an invalid format")
    payload = {
        "decision": json_copy(decision, "deterministic decision"),
        "prompt": prompt,
        "model": model,
        "context": json_copy(context, "context") if context is not None else None,
        "code": json_copy(code, "code") if code is not None else None,
        "params": json_copy(params, "params") if params is not None else None,
    }
    return digest_json(payload)


class AIUsageLedger:
    """In-memory daily AI usage, cost, budget, and idempotency ledger."""

    def __init__(
        self,
        *,
        daily_budget_usd: Any = _UNSET,
        prices: Any = _UNSET,
        server_cost_usd: Any = _UNSET,
        server_allocation_usd: Any = _UNSET,
        state: Mapping[str, Any] | None = None,
    ):
        self._lock = threading.RLock()
        if state is not None and not isinstance(state, Mapping):
            raise AIUsageError("state must be an object")
        persisted = dict(state) if state is not None else {}
        budget = (
            persisted.get("dailyBudgetUsd", 0.0)
            if daily_budget_usd is _UNSET
            else daily_budget_usd
        )
        selected_prices = (
            persisted.get("defaultPrices")
            if prices is _UNSET
            else prices
        )
        server_cost = (
            persisted.get("serverCostUsd")
            if server_cost_usd is _UNSET
            else server_cost_usd
        )
        server_allocation = (
            persisted.get("serverAllocationUsd")
            if server_allocation_usd is _UNSET
            else server_allocation_usd
        )
        self.daily_budget_usd = _nonnegative_number(budget, "daily_budget_usd")
        self.default_prices = normalize_prices(selected_prices)
        self.server_cost_usd = (
            None if server_cost is None else _nonnegative_number(server_cost, "server_cost_usd")
        )
        self.server_allocation_usd = (
            None
            if server_allocation is None
            else _nonnegative_number(server_allocation, "server_allocation_usd")
        )
        self.entries: list[dict[str, Any]] = []
        self.events: list[dict[str, Any]] = []
        self.reservations: dict[str, dict[str, Any]] = {}
        self._active_reservations: dict[str, str] = {}
        self._cache: dict[str, dict[str, Any]] = {}
        self._cache_index: dict[str, str] = {}
        self._entry_by_key: dict[str, dict[str, Any]] = {}
        if state is not None:
            for entry in state.get("entries", []):
                copied = json_copy(entry, "usage entry")
                key = copied.get("idempotencyKey")
                if not isinstance(key, str):
                    raise AIUsageError("persisted entry is missing idempotencyKey")
                self.entries.append(copied)
                self._entry_by_key[key] = copied
            for event in state.get("events", []):
                self.events.append(json_copy(event, "usage event"))
            for reservation_id, reservation in state.get("reservations", {}).items():
                copied = json_copy(reservation, "usage reservation")
                if not isinstance(copied, Mapping) or copied.get("reservationId") != reservation_id:
                    raise AIUsageError("persisted reservation does not match its id")
                self.reservations[reservation_id] = copied
                if copied.get("status") == "active":
                    key = copied.get("idempotencyKey")
                    if not isinstance(key, str) or key in self._active_reservations:
                        raise AIUsageError("persisted active reservation has an invalid key")
                    self._active_reservations[key] = reservation_id
            for key, cached in state.get("cache", {}).items():
                copied_cache = json_copy(cached, "usage cache")
                if (
                    not isinstance(copied_cache, Mapping)
                    or copied_cache.get("cacheKey") != key
                ):
                    raise AIUsageError("persisted cache key is inconsistent")
                idempotency_key = copied_cache.get("idempotencyKey")
                entry_id = copied_cache.get("entryId")
                if (
                    not isinstance(idempotency_key, str)
                    or idempotency_key in self._cache_index
                    or idempotency_key not in self._entry_by_key
                    or self._entry_by_key[idempotency_key].get("entryId") != entry_id
                ):
                    raise AIUsageError("persisted cache does not match usage entries")
                self._cache[key] = copied_cache
                self._cache_index[idempotency_key] = key

    def _next_event_id(self) -> str:
        return f"event-{len(self.events) + 1:06d}"

    def _day_entries(self, day: str | None) -> list[dict[str, Any]]:
        if day is None:
            return list(self.entries)
        return [entry for entry in self.entries if entry["day"] == day]

    def _day_events(self, day: str | None, event_type: str) -> list[dict[str, Any]]:
        return [
            event
            for event in self.events
            if event.get("type") == event_type and (day is None or event.get("day") == day)
        ]

    def _day_budget_state(self, day: str) -> tuple[float, bool]:
        entries = self._day_entries(day)
        costs = [entry.get("estimatedCostUsd") for entry in entries]
        known = all(cost is not None for cost in costs)
        spent = round(math.fsum(float(cost) for cost in costs if cost is not None), 12)
        return spent, known

    def _active_reserved(self, day: str) -> float:
        return math.fsum(
            float(reservation["reservedUsd"])
            for reservation in self.reservations.values()
            if reservation.get("status") == "active" and reservation.get("day") == day
        )

    def authorize(
        self,
        idempotency_key: str,
        *,
        model: str,
        estimated_cost_usd: float,
        at: Any,
        request_digest: str | None = None,
    ) -> dict[str, Any]:
        with self._lock:
            key = _usage_key(idempotency_key)
            if not isinstance(model, str) or not MODEL_ID.fullmatch(model):
                raise AIUsageError("model has an invalid format")
            expected_request = (
                _validated_request_digest(request_digest)
                if request_digest is not None
                else None
            )
            if key in self._entry_by_key:
                entry = self._entry_by_key[key]
                if expected_request is not None and entry.get("requestDigest") != expected_request:
                    raise IdempotencyConflict(
                        f"idempotency key {key!r} was reused with a different full request"
                    )
                return {
                    "allowed": True,
                    "cacheHit": True,
                    "idempotencyKey": key,
                    "entryId": entry["entryId"],
                    "cacheKey": entry.get("cacheKey"),
                    "requestDigest": entry.get("requestDigest"),
                    "dailyBudgetUsd": self.daily_budget_usd,
                    "estimatedCostUsd": 0.0,
                }
            if key in self._active_reservations:
                raise IdempotencyConflict(f"idempotency key {key!r} already has an active reservation")
            estimate = _nonnegative_number(estimated_cost_usd, "estimated_cost_usd")
            moment, day = _event_day(at)
            spent, known = self._day_budget_state(day)
            if not known:
                raise BudgetUnknown(f"daily AI cost is indeterminate on {day}")
            reserved = self._active_reserved(day)
            if spent + reserved + estimate > self.daily_budget_usd + 1e-12:
                raise BudgetExceeded(
                    f"worst-case reservation {estimate:.8f} exceeds available budget "
                    f"{max(0.0, self.daily_budget_usd - spent - reserved):.8f} on {day}"
                )
            reservation_id = f"reservation-{len(self.reservations) + 1:06d}"
            reservation = {
                "reservationId": reservation_id,
                "idempotencyKey": key,
                "requestDigest": expected_request,
                "model": model,
                "day": day,
                "at": iso_utc(moment),
                "reservedUsd": estimate,
                "status": "active",
                "createdAt": iso_utc(moment),
                "entryId": None,
                "actualCostUsd": None,
                "reservationExcessUsd": None,
                "overspendDelta": None,
                "budgetViolation": False,
            }
            self.reservations[reservation_id] = reservation
            self._active_reservations[key] = reservation_id
            self.events.append(
                {
                    "eventId": self._next_event_id(),
                    "type": "reservation_created",
                    "at": iso_utc(moment),
                    "day": day,
                    "idempotencyKey": key,
                    "reservationId": reservation_id,
                    "reservedUsd": estimate,
                    "model": model,
                }
            )
            return {
                "allowed": True,
                "cacheHit": False,
                "idempotencyKey": key,
                "reservationId": reservation_id,
                "model": model,
                "requestDigest": expected_request,
                "day": day,
                "at": iso_utc(moment),
                "reservedUsd": estimate,
                "estimatedCostUsd": estimate,
                "spentUsd": spent,
                "activeReservedUsd": reserved,
                "committedUsd": spent + reserved + estimate,
                "dailyBudgetUsd": self.daily_budget_usd,
                "remainingUsd": max(0.0, self.daily_budget_usd - spent - reserved - estimate),
            }

    def release(
        self,
        reservation_id: str,
        *,
        at: Any,
        reason: str = "cancelled",
    ) -> dict[str, Any]:
        with self._lock:
            reservation = self.reservations.get(reservation_id)
            if reservation is None:
                raise AIUsageError("unknown reservation id")
            if reservation.get("status") != "active":
                return copy.deepcopy(reservation)
            moment, day = _event_day(at)
            reservation["status"] = "released"
            reservation["releasedAt"] = iso_utc(moment)
            reservation["releaseReason"] = str(reason)[:200]
            self._active_reservations.pop(reservation["idempotencyKey"], None)
            self.events.append(
                {
                    "eventId": self._next_event_id(),
                    "type": "reservation_released",
                    "at": iso_utc(moment),
                    "day": day,
                    "idempotencyKey": reservation["idempotencyKey"],
                    "reservationId": reservation_id,
                    "reservedUsd": reservation["reservedUsd"],
                    "reason": reservation["releaseReason"],
                }
            )
            return copy.deepcopy(reservation)

    def record(
        self,
        idempotency_key: str,
        *,
        model: str,
        at: Any,
        usage: Mapping[str, Any] | None = None,
        prices: Any = _UNSET,
        request_digest: str | None = None,
        reservation_id: str | None = None,
        result: Any = None,
        metadata: Mapping[str, Any] | None = None,
    ) -> dict[str, Any]:
        with self._lock:
            key = _usage_key(idempotency_key)
            if not isinstance(model, str) or not MODEL_ID.fullmatch(model):
                raise AIUsageError("model has an invalid format")
            moment, day = _event_day(at)
            if key in self._entry_by_key:
                existing = self._entry_by_key[key]
                if request_digest is not None:
                    supplied_request = _validated_request_digest(request_digest)
                    if existing.get("requestDigest") != supplied_request:
                        raise IdempotencyConflict(
                            "idempotency key was reused with a different full request"
                        )
                if existing["model"] != model:
                    raise IdempotencyConflict(
                        "idempotency key was reused with a different model"
                    )
                self.events.append(
                    {
                        "eventId": self._next_event_id(),
                        "type": "idempotency_replay",
                        "at": iso_utc(moment),
                        "day": day,
                        "idempotencyKey": key,
                        "model": existing["model"],
                        "cacheHit": False,
                        "tokens": None,
                        "estimatedCostUsd": 0.0,
                        "sourceEntryId": existing["entryId"],
                    }
                )
                replay = copy.deepcopy(existing)
                replay["idempotencyReplay"] = True
                return replay
            reservation: dict[str, Any] | None = None
            if reservation_id is not None:
                reservation = self.reservations.get(reservation_id)
                if reservation is None:
                    raise AIUsageError("unknown reservation id")
                if reservation.get("status") != "active":
                    raise AIUsageError("reservation is not active")
                if reservation.get("idempotencyKey") != key or reservation.get("model") != model:
                    raise IdempotencyConflict("reservation does not match idempotency key or model")
                if reservation.get("day") != day:
                    raise AIUsageError("reservation belongs to a different UTC day")
            elif key in self._active_reservations:
                reservation = self.reservations[self._active_reservations[key]]
            if request_digest is None:
                if reservation is not None and reservation.get("requestDigest") is not None:
                    request_digest = reservation["requestDigest"]
                else:
                    digest_metadata: dict[str, Any] = {}
                    if metadata is not None:
                        try:
                            digest_metadata = json_copy(dict(metadata), "metadata")
                        except (TypeError, ValueError):
                            digest_metadata = {}
                    request_digest = digest_json(
                        {
                            "model": model,
                            "metadata": digest_metadata,
                        }
                    )
            request_digest = _validated_request_digest(request_digest)
            if (
                reservation is not None
                and reservation.get("requestDigest") is not None
                and reservation["requestDigest"] != request_digest
            ):
                raise IdempotencyConflict("reservation request digest does not match")
            selected_prices = self.default_prices if prices is _UNSET else normalize_prices(prices)
            tokens = normalize_usage(usage)
            estimated_cost = estimate_usage_cost(tokens, selected_prices)
            result_copy = None
            result_error = None
            if result is not None:
                try:
                    result_copy = json_copy(result, "cached result")
                except ValueError as exc:
                    result_error = str(exc)
            metadata_copy: dict[str, Any] = {}
            if metadata is not None:
                try:
                    metadata_copy = json_copy(dict(metadata), "metadata")
                except (TypeError, ValueError) as exc:
                    metadata_copy = {"metadataError": str(exc)}
            if result_error is not None:
                metadata_copy["resultSerializationError"] = result_error
            prior_spent, prior_known = self._day_budget_state(day)
            day_cost_known = prior_known and estimated_cost is not None
            new_spent = prior_spent + (estimated_cost if estimated_cost is not None else 0.0)
            reserved_cost = float(reservation["reservedUsd"]) if reservation is not None else None
            if estimated_cost is not None:
                active_after = max(
                    0.0,
                    self._active_reserved(day) - (reserved_cost or 0.0),
                )
                committed_after = new_spent + active_after
                reservation_excess = (
                    round(max(0.0, estimated_cost - reserved_cost), 12)
                    if reserved_cost is not None
                    else None
                )
                overspend_delta = (
                    round(max(0.0, new_spent - self.daily_budget_usd), 12)
                    if day_cost_known
                    else None
                )
                budget_violation = bool(
                    (overspend_delta is not None and overspend_delta > 1e-12)
                    or (
                        estimated_cost > self.daily_budget_usd + 1e-12
                    )
                    or (
                        day_cost_known
                        and committed_after > self.daily_budget_usd + 1e-12
                    )
                    or (
                        reservation_excess is not None
                        and reservation_excess > 1e-12
                    )
                )
            else:
                reservation_excess = None
                overspend_delta = None
                budget_violation = False
            remaining_after = (
                round(max(0.0, self.daily_budget_usd - new_spent), 12)
                if day_cost_known
                else None
            )
            cache_key = digest_json(
                {"idempotencyKey": key, "requestDigest": request_digest}
            )
            entry: dict[str, Any] = {
                "entryId": f"usage-{len(self.entries) + 1:06d}",
                "at": iso_utc(moment),
                "day": day,
                "idempotencyKey": key,
                "model": model,
                "cacheHit": False,
                "tokens": tokens,
                "usageReported": any(value is not None for value in tokens.values()),
                "prices": copy.deepcopy(selected_prices),
                "estimatedCostUsd": estimated_cost,
                "costKnown": estimated_cost is not None,
                "reservationId": reservation["reservationId"] if reservation is not None else None,
                "reservedCostUsd": reserved_cost,
                "reservationExcessUsd": reservation_excess,
                "overspendDelta": overspend_delta,
                "budgetViolation": budget_violation,
                "budgetState": (
                    "violation"
                    if budget_violation
                    else ("ok" if day_cost_known else "indeterminate")
                ),
                "remainingBudgetUsd": remaining_after,
                "requestDigest": request_digest,
                "cacheKey": cache_key,
                "resultHash": digest_json(result_copy) if result_copy is not None else None,
                "metadata": metadata_copy,
            }
            self.entries.append(entry)
            self._entry_by_key[key] = entry
            cache_record = {
                "cacheKey": cache_key,
                "idempotencyKey": key,
                "requestDigest": request_digest,
                "entryId": entry["entryId"],
                "model": model,
                "result": result_copy,
                "metadata": metadata_copy,
            }
            self._cache[cache_key] = cache_record
            self._cache_index[key] = cache_key
            if reservation is not None:
                reservation.update(
                    {
                        "status": "settled",
                        "settledAt": iso_utc(moment),
                        "entryId": entry["entryId"],
                        "actualCostUsd": estimated_cost,
                        "reservationExcessUsd": reservation_excess,
                        "overspendDelta": overspend_delta,
                        "budgetViolation": budget_violation,
                    }
                )
                self._active_reservations.pop(key, None)
                self.events.append(
                    {
                        "eventId": self._next_event_id(),
                        "type": "reservation_settled",
                        "at": iso_utc(moment),
                        "day": day,
                        "idempotencyKey": key,
                        "reservationId": reservation["reservationId"],
                        "reservedUsd": reserved_cost,
                        "actualCostUsd": estimated_cost,
                        "reservationExcessUsd": reservation_excess,
                        "overspendDelta": overspend_delta,
                        "budgetViolation": budget_violation,
                        "entryId": entry["entryId"],
                    }
                )
            return copy.deepcopy(entry)

    def cache_lookup(
        self,
        idempotency_key: str,
        *,
        at: Any,
        expected_metadata: Mapping[str, Any] | None = None,
        request_digest: str | None = None,
    ) -> dict[str, Any] | None:
        with self._lock:
            key = _usage_key(idempotency_key)
            cache_key = self._cache_index.get(key)
            cached = self._cache.get(cache_key) if cache_key is not None else None
            if cached is None:
                return None
            expected = dict(expected_metadata or {})
            if request_digest is not None:
                normalized_request = _validated_request_digest(request_digest)
                if (
                    "requestDigest" in expected
                    and expected["requestDigest"] != normalized_request
                ):
                    raise IdempotencyConflict("conflicting request digest expectations")
                expected["requestDigest"] = normalized_request
            if "requestDigest" in expected:
                expected_request = _validated_request_digest(
                    expected["requestDigest"], "expected_metadata.requestDigest"
                )
                expected_cache_key = digest_json(
                    {"idempotencyKey": key, "requestDigest": expected_request}
                )
                if (
                    cached.get("requestDigest") != expected_request
                    or cached.get("cacheKey") != expected_cache_key
                ):
                    raise IdempotencyConflict(
                        "idempotency key was reused with a different prompt, context, model, code, or params"
                    )
            for name, value in expected.items():
                if name == "requestDigest":
                    continue
                actual = cached.get("metadata", {}).get(name)
                if actual != value:
                    raise IdempotencyConflict(
                        f"idempotency key {key!r} was reused with a different {name}"
                    )
            moment, day = _event_day(at)
            event = {
                "eventId": self._next_event_id(),
                "type": "cache_hit",
                "at": iso_utc(moment),
                "day": day,
                "idempotencyKey": key,
                "cacheKey": cache_key,
                "requestDigest": cached.get("requestDigest"),
                "model": cached["model"],
                "cacheHit": True,
                "tokens": {name: None for name in TOKEN_ALIASES},
                "estimatedCostUsd": 0.0,
                "sourceEntryId": cached["entryId"],
            }
            self.events.append(event)
            return {
                "entry": copy.deepcopy(self._entry_by_key[key]),
                "result": copy.deepcopy(cached["result"]),
                "metadata": copy.deepcopy(cached["metadata"]),
                "cacheHit": True,
                "cacheKey": cache_key,
                "requestDigest": cached.get("requestDigest"),
                "cacheHitEvent": copy.deepcopy(event),
            }

    def summary(self, *, as_of: Any = None) -> dict[str, Any]:
        with self._lock:
            day = utc_day(as_of) if as_of is not None else None
            entries = self._day_entries(day)
            events_cache_hits = self._day_events(day, "cache_hit")
            idempotency_hits = self._day_events(day, "idempotency_replay")
            costs = [entry.get("estimatedCostUsd") for entry in entries]
            cost_known = all(cost is not None for cost in costs)
            estimated_cost = (
                round(math.fsum(float(cost) for cost in costs), 12)
                if cost_known and entries
                else (0.0 if cost_known else None)
            )
            spent, budget_known = (
                self._day_budget_state(day)
                if day is not None
                else (estimated_cost, cost_known)
            )
            reported_spent = spent if budget_known else None
            active_reservations = [
                reservation
                for reservation in self.reservations.values()
                if reservation.get("status") == "active"
                and (day is None or reservation.get("day") == day)
            ]
            reserved = round(
                math.fsum(
                    float(reservation["reservedUsd"]) for reservation in active_reservations
                ),
                12,
            )
            violation_calls = sum(bool(entry.get("budgetViolation")) for entry in entries)
            if day is not None:
                budget_violation = bool(
                    violation_calls
                    or (budget_known and spent is not None and spent > self.daily_budget_usd + 1e-12)
                )
                overspend_delta = (
                    round(max(0.0, spent - self.daily_budget_usd), 12)
                    if budget_known and spent is not None
                    else None
                )
                remaining = (
                    round(max(0.0, self.daily_budget_usd - spent), 12)
                    if budget_known
                    else None
                )
                available_to_reserve = (
                    None
                    if not budget_known
                    else (
                        0.0
                        if budget_violation
                        else round(max(0.0, self.daily_budget_usd - spent - reserved), 12)
                    )
                )
            else:
                budget_violation = bool(violation_calls)
                by_day: dict[str, list[float | None]] = {}
                for entry in entries:
                    by_day.setdefault(entry["day"], []).append(entry.get("estimatedCostUsd"))
                if all(
                    all(cost is not None for cost in values)
                    for values in by_day.values()
                ):
                    overspend_delta = round(
                        math.fsum(
                            max(
                                0.0,
                                math.fsum(float(cost) for cost in values if cost is not None)
                                - self.daily_budget_usd,
                            )
                            for values in by_day.values()
                        ),
                        12,
                    )
                else:
                    overspend_delta = None
                remaining = None
                available_to_reserve = None
            tokens: dict[str, int | None] = {}
            for token_field in TOKEN_ALIASES:
                reported = [entry["tokens"].get(token_field) for entry in entries]
                if not entries:
                    tokens[token_field] = None
                elif all(value is not None for value in reported):
                    tokens[token_field] = sum(int(value) for value in reported)
                else:
                    tokens[token_field] = None
            models: dict[str, int] = {}
            for entry in entries:
                models[entry["model"]] = models.get(entry["model"], 0) + 1
            server_cost = self.server_cost_usd
            server_allocation = self.server_allocation_usd
            total_cost = (
                estimated_cost + server_cost
                if estimated_cost is not None and server_cost is not None
                else None
            )
            return {
                "schemaVersion": USAGE_SCHEMA_VERSION,
                "day": day,
                "currency": "USD",
                "dailyBudgetUsd": self.daily_budget_usd,
                "hardCap": True,
                "hardCapEnforcedBeforeCall": True,
                "calls": len(entries),
                "cacheHits": len(events_cache_hits),
                "idempotencyHits": len(idempotency_hits),
                "budgetViolations": violation_calls,
                "budgetViolation": budget_violation,
                "overspendDelta": overspend_delta,
                "models": models,
                "model": next(iter(models)) if len(models) == 1 else None,
                "tokens": tokens,
                "usageReportedCalls": sum(bool(entry["usageReported"]) for entry in entries),
                "costKnown": cost_known,
                "estimatedCostUsd": estimated_cost,
                "spentUsd": reported_spent,
                "budgetKnown": budget_known,
                "activeReservations": len(active_reservations),
                "reservedUsd": reserved,
                "availableToReserveUsd": available_to_reserve,
                "remainingUsd": remaining,
                "serverCostUsd": server_cost,
                "serverCostKnown": server_cost is not None,
                "serverAllocationUsd": server_allocation,
                "serverAllocationKnown": server_allocation is not None,
                "totalCostUsd": total_cost,
            }

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            return {
                "schemaVersion": USAGE_SCHEMA_VERSION,
                "dailyBudgetUsd": self.daily_budget_usd,
                "defaultPrices": copy.deepcopy(self.default_prices),
                "serverCostUsd": self.server_cost_usd,
                "serverAllocationUsd": self.server_allocation_usd,
                "entries": copy.deepcopy(self.entries),
                "events": copy.deepcopy(self.events),
                "reservations": copy.deepcopy(self.reservations),
                "cacheKeys": sorted(self._cache),
                "cache": copy.deepcopy(self._cache),
            }


class AIAdvisor:
    """Provider-agnostic advisory boundary with a default zero-call policy."""

    def __init__(
        self,
        *,
        provider: Any = None,
        ledger: AIUsageLedger | None = None,
        model: str | None = None,
        daily_budget_usd: float = 0.0,
        prices: Mapping[str, Any] | None = None,
        server_cost_usd: float | None = None,
        server_allocation_usd: float | None = None,
    ):
        if model is not None and (not isinstance(model, str) or not MODEL_ID.fullmatch(model)):
            raise AIUsageError("model has an invalid format")
        self.provider = provider
        self.model = model
        self.ledger = ledger or AIUsageLedger(
            daily_budget_usd=daily_budget_usd,
            prices=prices,
            server_cost_usd=server_cost_usd,
            server_allocation_usd=server_allocation_usd,
        )
        self.calls = 0
        self._calls_lock = threading.Lock()

    def policy(self, *, as_of: Any = None) -> dict[str, Any]:
        summary = self.ledger.summary(as_of=as_of)
        with self._calls_lock:
            calls = self.calls
        return {
            "providerConfigured": self.provider is not None,
            "model": self.model,
            "calls": calls,
            "recordedCalls": summary["calls"],
            "payBudgetUsd": self.ledger.daily_budget_usd,
            "pricingConfigured": self.ledger.default_prices is not None,
            "activeReservations": summary["activeReservations"],
            "reservedUsd": summary["reservedUsd"],
            "remainingUsd": summary["remainingUsd"],
            "budgetViolation": summary["budgetViolation"],
            "overspendDelta": summary["overspendDelta"],
            "serverCostUsd": summary["serverCostUsd"],
            "serverAllocationUsd": summary["serverAllocationUsd"],
            "projectedProjectCostUsd": summary["totalCostUsd"],
            "aiOverride": False,
            "orders": False,
            "live": False,
        }

    def _call_provider(self, request: Mapping[str, Any]) -> Any:
        if callable(self.provider):
            return self.provider(request)
        complete = getattr(self.provider, "complete", None)
        if callable(complete):
            return complete(request)
        raise TypeError("provider must be callable or expose complete(request)")

    def advise(
        self,
        decision: Any,
        *,
        idempotency_key: str,
        prompt: str,
        model: str | None = None,
        max_cost_usd: float | None = None,
        at: Any = None,
        context: Any = None,
        code: Any = None,
        params: Any = None,
        prices: Any = _UNSET,
    ) -> dict[str, Any]:
        deterministic = json_copy(decision, "deterministic decision")
        decision_hash = digest_json(deterministic)
        key = _usage_key(idempotency_key)
        if at is None:
            raise AIUsageError("as-of timestamp is required for budget accounting")
        if not isinstance(prompt, str) or not 1 <= len(prompt) <= 4000:
            return attach_ai_advisory(
                deterministic,
                status="unavailable",
                error={"code": "invalid_prompt", "message": "prompt must contain 1 to 4000 characters"},
            )
        selected_model = model or self.model
        if not isinstance(selected_model, str) or not MODEL_ID.fullmatch(selected_model):
            error_code = "provider_not_configured" if self.provider is None else "model_not_configured"
            message = "AI advisory is disabled" if self.provider is None else "AI model is not configured"
            return attach_ai_advisory(
                deterministic,
                status="unavailable",
                error={"code": error_code, "message": message},
            )
        try:
            context_copy = json_copy(context, "context") if context is not None else None
            code_copy = json_copy(code, "code") if code is not None else None
            params_copy = json_copy(params, "params") if params is not None else None
            request_digest = ai_request_digest(
                deterministic,
                prompt=prompt,
                model=selected_model,
                context=context_copy,
                code=code_copy,
                params=params_copy,
            )
        except (AIUsageError, ValueError) as exc:
            return attach_ai_advisory(
                deterministic,
                status="unavailable",
                error={"code": "invalid_request", "message": str(exc)},
            )
        try:
            cached = self.ledger.cache_lookup(
                key,
                at=at,
                expected_metadata={
                    "decisionHash": decision_hash,
                    "requestDigest": request_digest,
                },
            )
        except IdempotencyConflict as exc:
            return attach_ai_advisory(
                deterministic,
                status="error",
                error={"code": "idempotency_conflict", "message": str(exc)},
            )
        if cached is not None:
            advisory = try_cached_advisory(cached["result"])
            summary = self.ledger.summary(as_of=at)
            envelope = attach_ai_advisory(deterministic, advisory, status="cached")
            envelope["cacheHit"] = True
            envelope["idempotencyKey"] = key
            envelope["requestDigest"] = request_digest
            envelope["cacheKey"] = cached["cacheKey"]
            envelope["usageEntry"] = cached["entry"]
            envelope["usageSummary"] = summary
            envelope["budgetViolation"] = summary["budgetViolation"]
            envelope["overspendDelta"] = summary["overspendDelta"]
            return envelope
        if self.provider is None:
            return attach_ai_advisory(
                deterministic,
                status="unavailable",
                error={"code": "provider_not_configured", "message": "AI advisory is disabled"},
            )
        if self.ledger.daily_budget_usd <= 0:
            return attach_ai_advisory(
                deterministic,
                status="budget_blocked",
                error={
                    "code": "BudgetExceeded",
                    "message": "paid AI budget is zero; no provider call was made",
                },
            )
        try:
            effective_prices = (
                self.ledger.default_prices
                if prices is _UNSET
                else normalize_prices(prices)
            )
        except AIUsageError as exc:
            return attach_ai_advisory(
                deterministic,
                status="budget_blocked",
                error={"code": "invalid_pricing", "message": str(exc)},
            )
        if effective_prices is None:
            return attach_ai_advisory(
                deterministic,
                status="budget_blocked",
                error={
                    "code": "BudgetUnknown",
                    "message": "pricing is unknown; no provider call was made",
                },
            )
        if max_cost_usd is None:
            return attach_ai_advisory(
                deterministic,
                status="unavailable",
                error={
                    "code": "reservation_required",
                    "message": "an explicit worst-case reservation is required before a provider call",
                },
            )
        reservation = _nonnegative_number(max_cost_usd, "max_cost_usd")
        if reservation <= 0:
            return attach_ai_advisory(
                deterministic,
                status="budget_blocked",
                error={
                    "code": "reservation_required",
                    "message": "worst-case reservation must be greater than zero",
                },
            )
        try:
            authorization = self.ledger.authorize(
                key,
                model=selected_model,
                estimated_cost_usd=reservation,
                at=at,
                request_digest=request_digest,
            )
        except IdempotencyConflict as exc:
            return attach_ai_advisory(
                deterministic,
                status="error",
                error={"code": "idempotency_conflict", "message": str(exc)},
            )
        except (BudgetExceeded, BudgetUnknown, AIUsageError) as exc:
            return attach_ai_advisory(
                deterministic,
                status="budget_blocked",
                error={"code": type(exc).__name__, "message": str(exc)},
            )
        if authorization.get("cacheHit"):
            cached = self.ledger.cache_lookup(
                key,
                at=at,
                expected_metadata={
                    "decisionHash": decision_hash,
                    "requestDigest": request_digest,
                },
            )
            if cached is not None:
                advisory = try_cached_advisory(cached["result"])
                summary = self.ledger.summary(as_of=at)
                envelope = attach_ai_advisory(deterministic, advisory, status="cached")
                envelope["cacheHit"] = True
                envelope["idempotencyKey"] = key
                envelope["requestDigest"] = request_digest
                envelope["cacheKey"] = cached["cacheKey"]
                envelope["usageEntry"] = cached["entry"]
                envelope["usageSummary"] = summary
                envelope["budgetViolation"] = summary["budgetViolation"]
                envelope["overspendDelta"] = summary["overspendDelta"]
                return envelope
        reservation_id = authorization["reservationId"]
        code_digest = digest_json(code_copy) if code_copy is not None else None
        params_digest = digest_json(params_copy) if params_copy is not None else None
        request = {
            "deterministicDecision": copy.deepcopy(deterministic),
            "decisionHash": decision_hash,
            "prompt": prompt,
            "model": selected_model,
            "idempotencyKey": key,
            "context": copy.deepcopy(context_copy),
            "code": copy.deepcopy(code_copy),
            "params": copy.deepcopy(params_copy),
            "requestDigest": request_digest,
            "reservationId": reservation_id,
            "maxCostUsd": reservation,
        }
        with self._calls_lock:
            self.calls += 1
        try:
            response = self._call_provider(request)
        except Exception as exc:
            released = False
            try:
                self.ledger.release(reservation_id, at=at, reason="provider_error")
                released = True
            except AIUsageError:
                pass
            return attach_ai_advisory(
                deterministic,
                status="error",
                error={
                    "code": "provider_error",
                    "type": type(exc).__name__,
                    "message": str(exc)[:500],
                    "reservationReleased": released,
                },
            )
        usage = None
        if isinstance(response, Mapping) and "advisory" in response:
            advisory = response.get("advisory")
            usage = response.get("usage")
        else:
            advisory = response
        try:
            advisory_copy = json_copy(advisory, "advisory") if advisory is not None else None
        except ValueError:
            advisory_copy = {"text": str(advisory)[:4000]}
        metadata = {
            "decisionHash": decision_hash,
            "requestDigest": request_digest,
            "maxAuthorizedCostUsd": reservation,
            "codeDigest": code_digest,
            "paramsDigest": params_digest,
        }
        usage_fallback = False
        record_prices = _UNSET if prices is _UNSET else effective_prices
        try:
            entry = self.ledger.record(
                key,
                model=selected_model,
                at=at,
                usage=usage,
                prices=record_prices,
                request_digest=request_digest,
                reservation_id=reservation_id,
                result={
                    "advisory": advisory_copy,
                    "decisionHash": decision_hash,
                    "requestDigest": request_digest,
                    "decision": deterministic,
                },
                metadata=metadata,
            )
        except (AIUsageError, ValueError) as first_error:
            usage_fallback = True
            try:
                entry = self.ledger.record(
                    key,
                    model=selected_model,
                    at=at,
                    usage=None,
                    prices=record_prices,
                    request_digest=request_digest,
                    reservation_id=reservation_id,
                    result={
                        "advisory": advisory_copy,
                        "decisionHash": decision_hash,
                        "requestDigest": request_digest,
                        "decision": deterministic,
                    },
                    metadata={
                        **metadata,
                        "usageError": type(first_error).__name__,
                    },
                )
            except (AIUsageError, ValueError) as second_error:
                try:
                    self.ledger.release(reservation_id, at=at, reason="accounting_error")
                except AIUsageError:
                    pass
                return attach_ai_advisory(
                    deterministic,
                    status="error",
                    error={
                        "code": "accounting_error",
                        "message": str(second_error)[:500],
                    },
                )
        after = digest_json(deterministic)
        outcome_status = "budget_violation" if entry["budgetViolation"] else "ok"
        envelope = attach_ai_advisory(deterministic, advisory_copy, status=outcome_status)
        if after != decision_hash or not envelope["unchanged"]:
            return attach_ai_advisory(
                deterministic,
                status="error",
                error={"code": "decision_mutation_detected", "message": "decision hash changed"},
            )
        summary = self.ledger.summary(as_of=at)
        envelope["cacheHit"] = False
        envelope["idempotencyKey"] = key
        envelope["cacheKey"] = entry["cacheKey"]
        envelope["requestDigest"] = request_digest
        envelope["reservationId"] = reservation_id
        envelope["usageEntry"] = entry
        envelope["usageSummary"] = summary
        envelope["usageFallback"] = usage_fallback
        envelope["budgetViolation"] = entry["budgetViolation"]
        envelope["overspendDelta"] = entry["overspendDelta"]
        envelope["reservationExcessUsd"] = entry["reservationExcessUsd"]
        envelope["spentUsd"] = summary["spentUsd"]
        envelope["remainingUsd"] = summary["remainingUsd"]
        envelope["budgetKnown"] = summary["budgetKnown"]
        return envelope


def try_cached_advisory(cached_result: Any) -> Any:
    if isinstance(cached_result, Mapping) and "advisory" in cached_result:
        return cached_result["advisory"]
    return cached_result


def _optional_finite(value: Any, field: str) -> float | None:
    if value is None:
        return None
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError(f"{field} must be a finite number or None")
    number = float(value)
    if not math.isfinite(number):
        raise ValueError(f"{field} must be finite")
    return number


def project_economics(
    trading_net_usdt: Any,
    *,
    capital_usdt: Any = None,
    elapsed_days: Any = None,
    capital_opportunity_annual: Any = None,
    usage_summary: Mapping[str, Any] | None = None,
    server_cost_usd: Any = _UNSET,
    server_allocation_usd: Any = _UNSET,
) -> dict[str, Any]:
    """Build separate trade, capital-cost, and project-cost economic tiers."""

    trading_net = _optional_finite(trading_net_usdt, "trading_net_usdt")
    capital = _optional_finite(capital_usdt, "capital_usdt")
    days = _optional_finite(elapsed_days, "elapsed_days")
    annual = _optional_finite(
        capital_opportunity_annual, "capital_opportunity_annual"
    )
    if capital is not None and capital < 0:
        raise ValueError("capital_usdt cannot be negative")
    if days is not None and days < 0:
        raise ValueError("elapsed_days cannot be negative")
    if annual is not None and annual < 0:
        raise ValueError("capital_opportunity_annual cannot be negative")
    opportunity = (
        capital * annual * days / 365.0
        if capital is not None and days is not None and annual is not None
        else None
    )
    after_capital = (
        trading_net - opportunity
        if trading_net is not None and opportunity is not None
        else None
    )
    summary = usage_summary if isinstance(usage_summary, Mapping) else {}
    ai_cost = summary.get("estimatedCostUsd")
    ai_cost = _optional_finite(ai_cost, "usage_summary.estimatedCostUsd")
    if server_cost_usd is _UNSET:
        server_total = _optional_finite(
            summary.get("serverCostUsd"), "usage_summary.serverCostUsd"
        )
    else:
        server_total = _optional_finite(server_cost_usd, "server_cost_usd")
    if server_allocation_usd is _UNSET:
        server_allocation = _optional_finite(
            summary.get("serverAllocationUsd"), "usage_summary.serverAllocationUsd"
        )
    else:
        server_allocation = _optional_finite(
            server_allocation_usd, "server_allocation_usd"
        )
    if server_total is not None and server_total < 0:
        raise ValueError("server_cost_usd cannot be negative")
    if server_allocation is not None and server_allocation < 0:
        raise ValueError("server_allocation_usd cannot be negative")
    after_operating = (
        after_capital - ai_cost - server_allocation
        if after_capital is not None
        and ai_cost is not None
        and server_allocation is not None
        else None
    )
    unknowns = []
    if opportunity is None:
        unknowns.append("capitalOpportunityCostUsdt")
    if ai_cost is None:
        unknowns.append("aiEstimatedCostUsd")
    if server_allocation is None:
        unknowns.append("serverAllocationUsd")
    return {
        "schemaVersion": "v12.round3.economics.v1",
        "currency": "USD",
        "tradingNetUsdt": trading_net,
        "capitalOpportunityCostUsdt": opportunity,
        "afterCapitalCostUsdt": after_capital,
        "aiEstimatedCostUsd": ai_cost,
        "serverCostUsd": server_total,
        "serverAllocationUsd": server_allocation,
        "afterOperatingCostsUsdt": after_operating,
        "projectEconomicReturnUsdt": after_operating,
        "tiers": {
            "tradingNet": trading_net,
            "afterCapitalOpportunityCost": after_capital,
            "afterAiAndAllocatedServerCost": after_operating,
        },
        "unknowns": unknowns,
        "rule": "serverCostUsd is not substituted for an unknown serverAllocationUsd",
    }


STOP_DATE = "2027-06-13"
STOP_AT = "2027-06-13T00:00:00Z"
STOP_AT_DT = parse_utc(STOP_AT, "STOP_AT")
DEFAULT_STATE_PATH = Path("output/v12-local/round3/scheduler-state.json")
DEFAULT_REPORT_PATH = Path("output/v12-local/round3/ops.json")
EXAMPLE_STATE_PATH = Path("output/v12-local/round3/scheduler-state.example.json")
DEFAULT_MAX_JOBS = 7
DEFAULT_COMPUTE_BUDGET = 15.0
CADENCES = ("realtime", "15m", "1H", "4H", "daily", "weekly", "monthly")
JOB_SPECS = {
    "realtime": {
        "jobKey": "watch-realtime-market-position-anomaly",
        "priority": 5,
        "computeUnits": 1,
        "requires": ["market-realtime", "positions", "risk-state"],
        "description": "Realtime market, position and anomaly watch",
        "trigger": "Each UTC minute; deduplicated by minute slot",
    },
    "15m": {
        "jobKey": "closure-conditions-liquidity",
        "priority": 20,
        "computeUnits": 1,
        "requires": ["market-15m"],
        "description": "Closed-candle execution conditions and liquidity",
        "trigger": "Every 15 minutes; latest UTC boundary at or before as-of",
    },
    "1H": {
        "jobKey": "entry-risk-review",
        "priority": 10,
        "computeUnits": 1,
        "requires": ["market-1H", "risk-state"],
        "description": "Hourly entry-condition and risk review",
        "trigger": "Every hour; latest UTC hour boundary at or before as-of",
    },
    "4H": {
        "jobKey": "core-signal",
        "priority": 30,
        "computeUnits": 2,
        "requires": ["market-4H", "funding"],
        "description": "Four-hour core deterministic signal",
        "trigger": "Every 4 hours UTC; latest 00/04/08/12/16/20 boundary at or before as-of",
    },
    "daily": {
        "jobKey": "return-attribution-strategy-health",
        "priority": 40,
        "computeUnits": 2,
        "requires": ["market-1D", "okx-demo-account", "trades"],
        "description": "Daily return attribution and strategy health",
        "trigger": "Every day 00:00 UTC; retry within the current UTC day",
    },
    "weekly": {
        "jobKey": "candidate-competition-rolling-validation",
        "priority": 50,
        "computeUnits": 3,
        "requires": ["market-4H", "replay-evidence", "research-memory"],
        "description": "Weekly candidate competition and rolling validation",
        "trigger": "Monday 00:00 UTC; eligible through Monday and paused jobs stay retryable",
    },
    "monthly": {
        "jobKey": "profitability-review-invalidation-audit",
        "priority": 60,
        "computeUnits": 5,
        "requires": ["market-1D", "okx-demo-account", "trades", "research-memory"],
        "description": "Monthly profitability review and invalidation audit",
        "trigger": "Day 1 00:00 UTC; eligible through day 1 and paused jobs stay retryable",
    },
}


def _scheduler_limits(max_jobs: Any, compute_budget: Any) -> tuple[int, float]:
    if isinstance(max_jobs, bool) or not isinstance(max_jobs, int) or not 1 <= max_jobs <= 64:
        raise SchedulerError("max_jobs must be an integer between 1 and 64")
    if isinstance(compute_budget, bool) or not isinstance(compute_budget, (int, float)):
        raise SchedulerError("compute_budget must be a non-negative number")
    budget = float(compute_budget)
    if not math.isfinite(budget) or budget < 0:
        raise SchedulerError("compute_budget must be a finite non-negative number")
    return max_jobs, budget


def _initial_state() -> dict[str, Any]:
    return {
        "schemaVersion": SCHEDULER_STATE_SCHEMA_VERSION,
        "mode": "offline",
        "daemonRunning": False,
        "stopDate": STOP_DATE,
        "stopAt": STOP_AT,
        "runCount": 0,
        "lastRunAt": None,
        "lastAsOf": None,
        "lastLimits": None,
        "completedTaskIds": [],
        "failedTaskIds": [],
        "deferredTasks": {},
        "pausedJobs": {},
        "recoveryEvents": [],
        "history": [],
        "lastRun": None,
    }


def load_scheduler_state(path: str | Path) -> dict[str, Any]:
    state_path = Path(path)
    if not state_path.exists():
        return _initial_state()
    try:
        state = json.loads(state_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise SchedulerError(f"cannot read scheduler state: {exc}") from exc
    if not isinstance(state, dict) or state.get("schemaVersion") != SCHEDULER_STATE_SCHEMA_VERSION:
        raise SchedulerError("unsupported scheduler state schema")
    if state.get("daemonRunning") is not False:
        raise SchedulerError("scheduler state must keep daemonRunning=false")
    defaults = _initial_state()
    for key, default in defaults.items():
        state.setdefault(key, copy.deepcopy(default))
    if not isinstance(state["runCount"], int) or state["runCount"] < 0:
        raise SchedulerError("scheduler runCount is invalid")
    for key in ("completedTaskIds", "failedTaskIds"):
        if not isinstance(state[key], list) or any(not isinstance(item, str) for item in state[key]):
            raise SchedulerError(f"scheduler {key} is invalid")
    if not isinstance(state["pausedJobs"], dict):
        raise SchedulerError("scheduler pausedJobs is invalid")
    if not isinstance(state["deferredTasks"], dict):
        raise SchedulerError("scheduler deferredTasks is invalid")
    if not isinstance(state["recoveryEvents"], list) or not isinstance(state["history"], list):
        raise SchedulerError("scheduler history is invalid")
    return state


def _atomic_write_json(path: Path, data: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    raw = json.dumps(data, ensure_ascii=False, sort_keys=True, allow_nan=False, indent=2).encode("utf-8") + b"\n"
    with NamedTemporaryFile(dir=path.parent, delete=False) as temporary:
        temporary.write(raw)
        temporary.flush()
        os.fsync(temporary.fileno())
    try:
        os.replace(temporary.name, path)
    finally:
        Path(temporary.name).unlink(missing_ok=True)


def latest_schedule_slot(as_of: Any, cadence: str) -> dt.datetime:
    moment = parse_utc(as_of, "as_of") if not isinstance(as_of, dt.datetime) else as_of.astimezone(UTC)
    if cadence == "realtime":
        return moment.replace(second=0, microsecond=0)
    if cadence == "15m":
        minute = (moment.minute // 15) * 15
        return moment.replace(minute=minute, second=0, microsecond=0)
    if cadence == "1H":
        return moment.replace(minute=0, second=0, microsecond=0)
    if cadence == "4H":
        hour = (moment.hour // 4) * 4
        return moment.replace(hour=hour, minute=0, second=0, microsecond=0)
    if cadence == "daily":
        return moment.replace(hour=0, minute=0, second=0, microsecond=0)
    if cadence == "weekly":
        monday = moment - dt.timedelta(days=moment.weekday())
        return monday.replace(hour=0, minute=0, second=0, microsecond=0)
    if cadence == "monthly":
        return moment.replace(day=1, hour=0, minute=0, second=0, microsecond=0)
    raise SchedulerError(f"unknown cadence: {cadence}")


def _task_descriptor(cadence: str, slot: dt.datetime, as_of_iso: str) -> dict[str, Any]:
    spec = JOB_SPECS[cadence]
    slot_iso = iso_utc(slot)
    compact = slot.strftime("%Y%m%dT%H%M%SZ")
    task_id = f"v12-r3-{cadence.lower()}-{compact}-{spec['jobKey']}"
    digest_input = {
        "cadence": cadence,
        "jobKey": spec["jobKey"],
        "slot": slot_iso,
    }
    return {
        "taskId": task_id,
        "taskDigest": digest_json(digest_input),
        "cadence": cadence,
        "jobKey": spec["jobKey"],
        "description": spec["description"],
        "priority": spec["priority"],
        "computeUnits": float(spec["computeUnits"]),
        "requires": list(spec["requires"]),
        "trigger": spec["trigger"],
        "slot": slot_iso,
        "asOf": as_of_iso,
    }


def _missing_data_set(
    missing_data: Any = None,
    data_status: Mapping[str, Any] | None = None,
) -> set[str]:
    if missing_data is not None and data_status is not None:
        raise SchedulerError("supply missing_data or data_status, not both")
    if data_status is not None:
        if not isinstance(data_status, Mapping):
            raise SchedulerError("data_status must be a mapping of source to boolean")
        missing: set[str] = set()
        for source, available in data_status.items():
            if not isinstance(source, str) or not source:
                raise SchedulerError("data_status source names must be non-empty strings")
            if not isinstance(available, bool):
                raise SchedulerError("data_status values must be booleans")
            if not available:
                missing.add(source)
        return missing
    if missing_data is None:
        return set()
    if isinstance(missing_data, str):
        values: Iterable[Any] = [part.strip() for part in missing_data.split(",") if part.strip()]
    elif isinstance(missing_data, Mapping):
        values = [key for key, value in missing_data.items() if value]
    else:
        try:
            values = list(missing_data)
        except TypeError as exc:
            raise SchedulerError("missing_data must be a string or iterable") from exc
    missing = set()
    for value in values:
        if not isinstance(value, str) or not value.strip():
            raise SchedulerError("missing_data entries must be non-empty strings")
        missing.update(part.strip() for part in value.split(",") if part.strip())
    return missing


def _local_plan_handler(task: Mapping[str, Any]) -> dict[str, Any]:
    return {
        "status": "planned",
        "evidence": {
            "mode": "local-plan",
            "dryRun": True,
            "externalWork": False,
            "taskDigest": task["taskDigest"],
        },
    }


class Scheduler:
    """One-shot persistent scheduler for Q34. It never starts a background daemon."""

    def __init__(
        self,
        *,
        state_path: str | Path | None = None,
        max_jobs: int = DEFAULT_MAX_JOBS,
        compute_budget: float = DEFAULT_COMPUTE_BUDGET,
        handlers: Mapping[str, Callable[[dict[str, Any]], Any]] | None = None,
        state: Mapping[str, Any] | None = None,
        dry_run: bool = True,
    ):
        self.max_jobs, self.compute_budget = _scheduler_limits(max_jobs, compute_budget)
        if not isinstance(dry_run, bool):
            raise SchedulerError("dry_run must be a boolean")
        self.dry_run = dry_run
        self.state_path = Path(state_path) if state_path is not None else None
        if state is not None and self.state_path is not None:
            raise SchedulerError("pass either state or state_path")
        if state is not None:
            self.state = json_copy(dict(state), "scheduler state")
        elif self.state_path is not None:
            self.state = load_scheduler_state(self.state_path)
        else:
            self.state = _initial_state()
        self.handlers: dict[str, Callable[[dict[str, Any]], Any]] = {}
        for key, handler in dict(handlers or {}).items():
            if key not in CADENCES and key not in {spec["jobKey"] for spec in JOB_SPECS.values()}:
                raise SchedulerError(f"unknown handler key: {key}")
            if not callable(handler):
                raise SchedulerError(f"handler for {key} is not callable")
            self.handlers[key] = handler

    def _resolve_handler(
        self,
        cadence: str,
        job_key: str,
        override: Mapping[str, Callable[[dict[str, Any]], Any]] | None,
    ) -> Callable[[dict[str, Any]], Any] | None:
        combined = dict(self.handlers)
        if override is not None:
            combined.update(override)
        return combined.get(cadence) or combined.get(job_key)

    def _persist(self) -> bool:
        if self.state_path is None:
            return False
        _atomic_write_json(self.state_path, self.state)
        return True

    def run(
        self,
        as_of: Any,
        *,
        missing_data: Any = None,
        data_status: Mapping[str, Any] | None = None,
        max_jobs: int | None = None,
        compute_budget: float | None = None,
        handlers: Mapping[str, Callable[[dict[str, Any]], Any]] | None = None,
        dry_run: bool | None = None,
    ) -> dict[str, Any]:
        moment = parse_utc(as_of, "as_of")
        as_of_iso = iso_utc(moment)
        dry_run_mode = self.dry_run if dry_run is None else dry_run
        if not isinstance(dry_run_mode, bool):
            raise SchedulerError("dry_run must be a boolean")
        job_limit, budget = _scheduler_limits(
            self.max_jobs if max_jobs is None else max_jobs,
            self.compute_budget if compute_budget is None else compute_budget,
        )
        if handlers is not None:
            for key, handler in handlers.items():
                if key not in CADENCES and key not in {spec["jobKey"] for spec in JOB_SPECS.values()}:
                    raise SchedulerError(f"unknown handler key: {key}")
                if not callable(handler):
                    raise SchedulerError(f"handler for {key} is not callable")
        self.state["daemonRunning"] = False
        self.state["stopDate"] = STOP_DATE
        self.state["stopAt"] = STOP_AT
        self.state["runCount"] += 1
        self.state["lastRunAt"] = as_of_iso
        self.state["lastAsOf"] = as_of_iso
        self.state.setdefault("deferredTasks", {})
        self.state["lastLimits"] = {
            "maxJobs": job_limit,
            "computeBudget": budget,
            "dryRun": dry_run_mode,
        }
        if moment >= STOP_AT_DT:
            pending_deferred = sorted(self.state["deferredTasks"])
            summary = {
                "asOf": as_of_iso,
                "status": "stopped",
                "dueTaskIds": [],
                "completedTaskIds": [],
                "deduplicatedTaskIds": [],
                "plannedTaskIds": [],
                "pausedTaskIds": [],
                "deferredTaskIds": [],
                "failedTaskIds": [],
                "pendingDeferredTaskIds": pending_deferred,
                "computeUsed": 0.0,
                "maxJobs": job_limit,
                "computeBudget": budget,
                "dryRun": dry_run_mode,
            }
            self.state["history"] = (self.state["history"] + [summary])[-50:]
            self.state["lastRun"] = summary
            persisted = self._persist()
            return {
                "schemaVersion": SCHEDULER_RESULT_SCHEMA_VERSION,
                "mode": "offline",
                "daemonRunning": False,
                "serverTouched": False,
                "status": "stopped",
                "asOf": as_of_iso,
                "stopDate": STOP_DATE,
                "stopAt": STOP_AT,
                "computeBudget": budget,
                "computeUsed": 0.0,
                "maxJobs": job_limit,
                "tasks": [],
                "dueTaskIds": [],
                "completedTaskIds": [],
                "deduplicatedTaskIds": [],
                "plannedTaskIds": [],
                "pausedTaskIds": [],
                "deferredTaskIds": [],
                "failedTaskIds": [],
                "recoveredTaskIds": [],
                "pendingDeferredTaskIds": pending_deferred,
                "dryRun": dry_run_mode,
                "statePath": self.state_path.as_posix() if self.state_path is not None else None,
                "statePersisted": persisted,
                "permissions": dict(PERMISSIONS),
            }

        missing = _missing_data_set(missing_data, data_status)
        due_by_id: dict[str, dict[str, Any]] = {}
        active_cadences: set[str] = set()
        for cadence in CADENCES:
            if cadence == "weekly" and moment.weekday() != 0:
                continue
            if cadence == "monthly" and moment.day != 1:
                continue
            slot = latest_schedule_slot(moment, cadence)
            descriptor = _task_descriptor(cadence, slot, as_of_iso)
            due_by_id[descriptor["taskId"]] = descriptor
            active_cadences.add(cadence)
        deferred_jobs = self.state["deferredTasks"]
        for task_id, stored in sorted(deferred_jobs.items()):
            if not isinstance(stored, Mapping):
                raise SchedulerError(f"deferred task {task_id} is invalid")
            cadence = stored.get("cadence")
            if cadence not in CADENCES or stored.get("jobKey") != JOB_SPECS[cadence]["jobKey"]:
                raise SchedulerError(f"deferred task {task_id} does not match a known job")
            try:
                stored_slot = parse_utc(stored.get("slot"), f"deferredTasks.{task_id}.slot")
            except ValueError as exc:
                raise SchedulerError(str(exc)) from exc
            descriptor = _task_descriptor(
                cadence,
                stored_slot,
                stored.get("asOf", as_of_iso),
            )
            if stored.get("taskId") not in (None, descriptor["taskId"]) or descriptor["taskId"] != task_id:
                raise SchedulerError(f"deferred task {task_id} has an inconsistent task id")
            descriptor["deferredSince"] = stored.get("deferredSince", stored.get("asOf", as_of_iso))
            descriptor["lastDeferredReason"] = stored.get("lastDeferredReason")
            descriptor["fromDeferredQueue"] = True
            due_by_id[task_id] = descriptor
        for pause_key, paused in sorted(self.state["pausedJobs"].items()):
            if not isinstance(paused, Mapping):
                raise SchedulerError(f"paused job {pause_key} is invalid")
            cadence = paused.get("cadence")
            if cadence not in CADENCES or cadence in active_cadences:
                continue
            if paused.get("jobKey") != JOB_SPECS[cadence]["jobKey"]:
                raise SchedulerError(f"paused job {pause_key} does not match its cadence")
            try:
                paused_slot = parse_utc(paused.get("slot"), f"pausedJobs.{pause_key}.slot")
            except ValueError as exc:
                raise SchedulerError(str(exc)) from exc
            descriptor = _task_descriptor(cadence, paused_slot, as_of_iso)
            if paused.get("taskId") not in (None, descriptor["taskId"]):
                raise SchedulerError(f"paused job {pause_key} has an inconsistent taskId")
            descriptor["fromPausedQueue"] = True
            due_by_id[descriptor["taskId"]] = descriptor
        due = sorted(
            due_by_id.values(),
            key=lambda task: (
                task["priority"],
                task["slot"],
                CADENCES.index(task["cadence"]),
            ),
        )
        remaining_deferred = copy.deepcopy(deferred_jobs)
        pending_deferred_ids = set(deferred_jobs)
        completed_set = set(self.state["completedTaskIds"])
        failed_set = set(self.state["failedTaskIds"])
        paused_jobs = self.state["pausedJobs"]
        tasks: list[dict[str, Any]] = []
        completed_now: list[str] = []
        deduplicated: list[str] = []
        planned_now: list[str] = []
        paused_now: list[str] = []
        deferred: list[str] = []
        failed_now: list[str] = []
        recovered: list[str] = []
        attempts = 0
        compute_used = 0.0
        injected_handler_used = False
        local_plan_used = False

        for task in due:
            task_id = task["taskId"]
            if task_id in completed_set:
                remaining_deferred.pop(task_id, None)
                tasks.append(
                    {
                        "taskId": task_id,
                        "cadence": task["cadence"],
                        "jobKey": task["jobKey"],
                        "slot": task["slot"],
                        "status": "deduplicated",
                    }
                )
                deduplicated.append(task_id)
                continue
            pause_key = f"{task['cadence']}:{task['jobKey']}"
            previous_pause = paused_jobs.get(pause_key)
            missing_required = sorted(source for source in task["requires"] if source in missing)
            if missing_required:
                previous_deferred = remaining_deferred.get(task_id)
                if isinstance(previous_deferred, Mapping):
                    remaining_deferred[task_id] = {
                        **copy.deepcopy(task),
                        "deferredSince": previous_deferred.get(
                            "deferredSince",
                            task.get("deferredSince", as_of_iso),
                        ),
                        "deferredAt": previous_deferred.get("deferredAt", as_of_iso),
                        "deferCount": int(previous_deferred.get("deferCount", 1)),
                        "lastDeferredReason": previous_deferred.get("lastDeferredReason"),
                        "lastStatus": "paused",
                        "missingData": missing_required,
                    }
                else:
                    remaining_deferred.pop(task_id, None)
                paused_since = (
                    previous_pause.get("pausedSince", as_of_iso)
                    if isinstance(previous_pause, Mapping)
                    else as_of_iso
                )
                paused_entry = {
                    "taskId": task_id,
                    "taskDigest": task["taskDigest"],
                    "cadence": task["cadence"],
                    "jobKey": task["jobKey"],
                    "slot": task["slot"],
                    "missingData": missing_required,
                    "pausedSince": paused_since,
                    "lastSeenAt": as_of_iso,
                }
                paused_jobs[pause_key] = paused_entry
                tasks.append(
                    {
                        "taskId": task_id,
                        "cadence": task["cadence"],
                        "jobKey": task["jobKey"],
                        "slot": task["slot"],
                        "status": "paused",
                        "reason": "missing_data",
                        "missingData": missing_required,
                        "pausedSince": paused_since,
                        "computeUnits": 0.0,
                    }
                )
                paused_now.append(task_id)
                continue
            if attempts >= job_limit:
                previous = remaining_deferred.get(task_id, {})
                remaining_deferred[task_id] = {
                    **copy.deepcopy(task),
                    "deferredSince": previous.get("deferredSince", as_of_iso),
                    "deferredAt": as_of_iso,
                    "deferCount": int(previous.get("deferCount", 0)) + 1,
                    "lastDeferredReason": "max_jobs",
                    "lastStatus": "deferred",
                }
                tasks.append(
                    {
                        "taskId": task_id,
                        "cadence": task["cadence"],
                        "jobKey": task["jobKey"],
                        "slot": task["slot"],
                        "status": "deferred",
                        "reason": "max_jobs",
                        "computeUnits": 0.0,
                    }
                )
                deferred.append(task_id)
                continue
            if compute_used + task["computeUnits"] > budget + 1e-12:
                previous = remaining_deferred.get(task_id, {})
                remaining_deferred[task_id] = {
                    **copy.deepcopy(task),
                    "deferredSince": previous.get("deferredSince", as_of_iso),
                    "deferredAt": as_of_iso,
                    "deferCount": int(previous.get("deferCount", 0)) + 1,
                    "lastDeferredReason": "compute_budget",
                    "lastStatus": "deferred",
                }
                tasks.append(
                    {
                        "taskId": task_id,
                        "cadence": task["cadence"],
                        "jobKey": task["jobKey"],
                        "slot": task["slot"],
                        "status": "deferred",
                        "reason": "compute_budget",
                        "computeUnits": 0.0,
                        "remainingBudget": max(0.0, budget - compute_used),
                    }
                )
                deferred.append(task_id)
                continue
            pause_resume_attempted = isinstance(previous_pause, Mapping)
            attempts += 1
            compute_used += task["computeUnits"]
            handler = self._resolve_handler(task["cadence"], task["jobKey"], handlers)
            if handler is None:
                if dry_run_mode:
                    handler = _local_plan_handler
                    handler_kind = "local-plan"
                    local_plan_used = True
                else:
                    handler_kind = "missing"
            else:
                handler_kind = "injected"
                injected_handler_used = True
            handler_task = copy.deepcopy(task)
            handler_task["resumedFromPause"] = pause_resume_attempted
            handler_task["dryRun"] = handler_kind == "local-plan"
            task_record: dict[str, Any] = {
                "taskId": task_id,
                "taskDigest": task["taskDigest"],
                "cadence": task["cadence"],
                "jobKey": task["jobKey"],
                "slot": task["slot"],
                "computeUnits": task["computeUnits"],
                "fromDeferredQueue": bool(task.get("fromDeferredQueue")),
                "pauseResumeAttempted": pause_resume_attempted,
                "recoveredFromPause": False,
                "recoveryCommitted": False,
                "handler": handler_kind,
            }
            if handler is None:
                normalized_output = {
                    "status": "failed",
                    "error": {
                        "code": "handler_missing",
                        "message": f"no external handler supplied for {task['cadence']} in non-dry-run mode",
                    },
                }
            else:
                try:
                    output = handler(handler_task)
                    copied = json_copy(output, f"handler output for {task_id}")
                    if not isinstance(copied, Mapping):
                        normalized_output = {
                            "status": "failed",
                            "error": {
                                "code": "handler_result_invalid",
                                "message": "external handler must return an object with status",
                            },
                        }
                    else:
                        normalized_output = dict(copied)
                        real_request = _real_trade_requested(normalized_output, task_id)
                        if real_request:
                            normalized_output = {
                                "status": "failed",
                                "error": {
                                    "code": "handler_forbidden_live_action",
                                    "message": f"handler attempted live or order action at {real_request}",
                                },
                            }
                        else:
                            raw_status = normalized_output.get("status")
                            if raw_status is None:
                                normalized_output = {
                                    "status": "failed",
                                    "error": {
                                        "code": "handler_status_missing",
                                        "message": "handler result is missing status",
                                    },
                                }
                            elif not isinstance(raw_status, str):
                                normalized_output = {
                                    "status": "failed",
                                    "error": {
                                        "code": "handler_status_invalid",
                                        "message": "handler status must be text",
                                    },
                                }
                            else:
                                normalized_status = raw_status.strip().lower()
                                if normalized_status not in {
                                    "completed",
                                    "failed",
                                    "paused",
                                    "missing_data",
                                    "planned",
                                }:
                                    normalized_output = {
                                        "status": "failed",
                                        "error": {
                                            "code": "handler_status_invalid",
                                            "message": f"unsupported handler status: {raw_status}",
                                        },
                                    }
                                else:
                                    normalized_output["status"] = normalized_status
                except Exception as exc:
                    normalized_output = {
                        "status": "failed",
                        "error": {
                            "code": "handler_exception",
                            "type": type(exc).__name__,
                            "message": str(exc)[:500],
                        },
                    }
            status = normalized_output["status"]
            task_record["result"] = dict(normalized_output)
            if status == "completed":
                task_record["status"] = "completed"
                remaining_deferred.pop(task_id, None)
                if task_id not in completed_set:
                    completed_set.add(task_id)
                    self.state["completedTaskIds"].append(task_id)
                if task_id in failed_set:
                    failed_set.remove(task_id)
                    self.state["failedTaskIds"] = [item for item in self.state["failedTaskIds"] if item != task_id]
                completed_now.append(task_id)
                if pause_resume_attempted:
                    paused_jobs.pop(pause_key, None)
                    recovery_event = {
                        "at": as_of_iso,
                        "cadence": task["cadence"],
                        "jobKey": task["jobKey"],
                        "pausedTaskId": previous_pause.get("taskId"),
                        "pausedSlot": previous_pause.get("slot"),
                        "resumedTaskId": task_id,
                        "resumedSlot": task["slot"],
                    }
                    self.state["recoveryEvents"].append(recovery_event)
                    recovered.append(task_id)
                    task_record["recoveredFromPause"] = True
                    task_record["recoveryCommitted"] = True
            elif status == "planned":
                task_record["status"] = "planned"
                task_record["dedupeConsumed"] = False
                planned_now.append(task_id)
                if task_id in pending_deferred_ids:
                    previous = remaining_deferred.get(task_id, {})
                    remaining_deferred[task_id] = {
                        **copy.deepcopy(task),
                        "deferredSince": previous.get("deferredSince", task.get("deferredSince", as_of_iso)),
                        "deferredAt": previous.get("deferredAt", as_of_iso),
                        "lastPlannedAt": as_of_iso,
                        "deferCount": int(previous.get("deferCount", 1)),
                        "lastDeferredReason": previous.get("lastDeferredReason"),
                        "lastStatus": "planned",
                    }
            elif status in {"paused", "missing_data"}:
                remaining_deferred.pop(task_id, None)
                missing_from_handler = normalized_output.get("missingData", normalized_output.get("missing_data"))
                if isinstance(missing_from_handler, str):
                    missing_from_handler = [missing_from_handler]
                if isinstance(missing_from_handler, list) and missing_from_handler:
                    handler_missing = sorted(str(item) for item in missing_from_handler)
                else:
                    handler_missing = list(task["requires"])
                paused_jobs[pause_key] = {
                    "taskId": task_id,
                    "taskDigest": task["taskDigest"],
                    "cadence": task["cadence"],
                    "jobKey": task["jobKey"],
                    "slot": task["slot"],
                    "missingData": handler_missing,
                    "pausedSince": as_of_iso,
                    "lastSeenAt": as_of_iso,
                }
                task_record["status"] = "paused"
                task_record["reason"] = "handler_missing_data"
                task_record["missingData"] = handler_missing
                paused_now.append(task_id)
            else:
                task_record["status"] = "failed"
                task_record.setdefault("error", normalized_output.get("error", {"message": f"handler status {status}"}))
                if task_id not in failed_set:
                    failed_set.add(task_id)
                    self.state["failedTaskIds"].append(task_id)
                failed_now.append(task_id)
                if pause_resume_attempted:
                    remaining_deferred.pop(task_id, None)
                    preserved = copy.deepcopy(previous_pause)
                    preserved["lastAttemptAt"] = as_of_iso
                    preserved["lastError"] = task_record["error"]
                    paused_jobs[pause_key] = preserved
                else:
                    previous = remaining_deferred.get(task_id, {})
                    remaining_deferred[task_id] = {
                        **copy.deepcopy(task),
                        "deferredSince": previous.get("deferredSince", task.get("deferredSince", as_of_iso)),
                        "deferredAt": as_of_iso,
                        "deferCount": int(previous.get("deferCount", 0)) + 1,
                        "lastDeferredReason": "handler_failed",
                        "lastStatus": "failed",
                        "lastError": task_record["error"],
                    }
            tasks.append(task_record)

        if failed_now:
            status = (
                "failed"
                if not (completed_now or deduplicated or planned_now)
                else "partial"
            )
        elif deferred:
            status = "partial"
        elif paused_now:
            status = (
                "partial"
                if (completed_now or deduplicated or planned_now)
                else "paused"
            )
        elif planned_now and (completed_now or deduplicated):
            status = "partial"
        elif planned_now:
            status = "planned"
        elif completed_now or deduplicated:
            status = "completed"
        else:
            status = "idle"
        if injected_handler_used and local_plan_used:
            execution_mode = "mixed"
        elif injected_handler_used:
            execution_mode = "injected-handlers"
        elif local_plan_used:
            execution_mode = "local-plan"
        else:
            execution_mode = "none"
        pending_deferred = sorted(remaining_deferred)
        self.state["deferredTasks"] = remaining_deferred
        run_summary = {
            "asOf": as_of_iso,
            "status": status,
            "executionMode": execution_mode,
            "dryRun": dry_run_mode,
            "dueTaskIds": [task["taskId"] for task in due],
            "completedTaskIds": completed_now,
            "deduplicatedTaskIds": deduplicated,
            "plannedTaskIds": planned_now,
            "pausedTaskIds": paused_now,
            "deferredTaskIds": deferred,
            "failedTaskIds": failed_now,
            "recoveredTaskIds": recovered,
            "pendingDeferredTaskIds": pending_deferred,
            "computeUsed": compute_used,
            "maxJobs": job_limit,
            "computeBudget": budget,
        }
        self.state["history"] = (self.state["history"] + [run_summary])[-50:]
        self.state["lastRun"] = run_summary
        persisted = self._persist()
        return {
            "schemaVersion": SCHEDULER_RESULT_SCHEMA_VERSION,
            "mode": "offline",
            "daemonRunning": False,
            "serverTouched": False,
            "executionMode": execution_mode,
            "dryRun": dry_run_mode,
            "status": status,
            "asOf": as_of_iso,
            "stopDate": STOP_DATE,
            "stopAt": STOP_AT,
            "computeBudget": budget,
            "computeUsed": compute_used,
            "maxJobs": job_limit,
            "jobsAttempted": attempts,
            "tasks": tasks,
            "dueTaskIds": [task["taskId"] for task in due],
            "completedTaskIds": completed_now,
            "deduplicatedTaskIds": deduplicated,
            "plannedTaskIds": planned_now,
            "pausedTaskIds": paused_now,
            "deferredTaskIds": deferred,
            "failedTaskIds": failed_now,
            "recoveredTaskIds": recovered,
            "pendingDeferredTaskIds": pending_deferred,
            "statePath": self.state_path.as_posix() if self.state_path is not None else None,
            "statePersisted": persisted,
            "permissions": dict(PERMISSIONS),
        }


def run_scheduler_once(
    as_of: Any,
    *,
    state_path: str | Path | None = DEFAULT_STATE_PATH,
    max_jobs: int = DEFAULT_MAX_JOBS,
    compute_budget: float = DEFAULT_COMPUTE_BUDGET,
    missing_data: Any = None,
    data_status: Mapping[str, Any] | None = None,
    handlers: Mapping[str, Callable[[dict[str, Any]], Any]] | None = None,
    dry_run: bool = True,
) -> dict[str, Any]:
    """Run one scheduler pass; the default path persists only when called."""

    scheduler = Scheduler(
        state_path=state_path,
        max_jobs=max_jobs,
        compute_budget=compute_budget,
        handlers=handlers,
        dry_run=dry_run,
    )
    return scheduler.run(
        as_of,
        missing_data=missing_data,
        data_status=data_status,
    )


def build_ops_report(*, as_of: Any = "2026-12-16T00:00:00Z") -> dict[str, Any]:
    advisor = AIAdvisor()
    ledger = AIUsageLedger()
    policy = advisor.policy(as_of=as_of)
    empty_summary = ledger.summary(as_of=as_of)
    empty_economics = project_economics(None, usage_summary=empty_summary)
    scheduler_jobs = []
    for cadence in CADENCES:
        spec = JOB_SPECS[cadence]
        scheduler_jobs.append(
            {
                "cadence": cadence,
                "jobKey": spec["jobKey"],
                "priority": spec["priority"],
                "computeUnits": float(spec["computeUnits"]),
                "requires": list(spec["requires"]),
                "description": spec["description"],
                "trigger": spec["trigger"],
            }
        )
    return {
        "schemaVersion": OPS_REPORT_SCHEMA_VERSION,
        "version": VERSION,
        "round": 3,
        "items": ["Q31", "Q32", "Q33", "Q34"],
        "mode": "offline",
        "serverTouched": False,
        "daemonRunning": False,
        "permissions": dict(PERMISSIONS),
        "proposalPipeline": {
            "implementationStatus": "scaffold_contract_only",
            "stages": list(PIPELINE_STAGES),
            "stageCount": len(PIPELINE_STAGES),
            "proposalSchemaVersion": PROPOSAL_SCHEMA_VERSION,
            "proposalSchema": PROPOSAL_SCHEMA,
            "conditionOperators": list(CONDITION_OPERATORS),
            "safeFormulaFunctions": sorted(SAFE_FUNCTIONS),
            "skippedStagePolicy": "reject",
            "outOfOrderStagePolicy": "reject",
            "failureRecorded": True,
            "optionalFailureLog": "JSONL when failure_log is supplied",
            "failureLogSchemaVersion": "v12.round3.pipeline-failure.v1",
            "promotionTarget": "demo_candidate_only",
            "realTradePromotion": False,
            "aiCanExecuteCode": False,
            "aiCanChangeRiskOrPermissions": False,
            "bundledRunners": {
                "proposalSchemaAndRuleCheck": True,
                "aiProvider": False,
                "isolatedBacktest": False,
                "independentOutOfSample": False,
                "adversarialAudit": False,
                "demoExecution": False,
            },
            "handlersRequiredFor": [
                "isolated_replay",
                "independent_oos",
                "adversarial_audit",
                "demo_candidate",
            ],
            "resultSchemaVersion": PIPELINE_RESULT_SCHEMA_VERSION,
        },
        "aiSeparation": {
            "policy": policy,
            "defaultCalls": policy["calls"],
            "payBudgetUsd": policy["payBudgetUsd"],
            "advisoryOnly": True,
            "aiOverride": False,
            "orders": False,
            "live": False,
            "decisionHashAlgorithm": "sha256",
            "decisionHashCanonicalization": "sorted-json-utf8",
            "advisoryCannotMutateDecision": True,
            "advisoryEnvelopeSchemaVersion": ADVISORY_SCHEMA_VERSION,
            "entrypoints": ["round3_ops12.AIAdvisor", "round3_ops12.attach_ai_advisory"],
        },
        "usageLedger": {
            "schemaVersion": USAGE_SCHEMA_VERSION,
            "defaultDailyBudgetUsd": 0.0,
            "hardDailyCap": True,
            "reservationModel": "reserve worst-case before provider call and settle actual usage",
            "unknownPricingBlocksCall": True,
            "zeroBudgetBlocksCall": True,
            "alwaysRecordsActualCallOnProviderReturn": True,
            "reservationOverrunRecordedAsViolation": True,
            "overspendDeltaField": "overspendDelta",
            "concurrencyControl": "threading.RLock",
            "defaultCalls": empty_summary["calls"],
            "recordsModel": True,
            "recordsTokensWhenReported": True,
            "missingTokenFields": None,
            "recordsCacheHits": True,
            "cacheHitMethod": "AIUsageLedger.cache_lookup",
            "idempotencyCache": True,
            "cacheKeyFields": ["idempotencyKey", "requestDigest"],
            "requestDigestInputs": [
                "decision",
                "prompt",
                "context",
                "model",
                "code",
                "params",
            ],
            "cacheMismatchPolicy": "reject",
            "estimatedCostWhenPricesSupplied": True,
            "priceFields": [
                "inputPerMillion",
                "outputPerMillion",
                "cacheReadPerMillion",
                "perMillion",
                "currency",
            ],
            "tokenFields": list(TOKEN_ALIASES),
            "unknownCost": None,
            "serverCostDefaultUsd": None,
            "serverAllocationDefaultUsd": None,
            "serverCostConfiguredOnlyByCaller": True,
            "snapshotRestores": [
                "dailyBudgetUsd",
                "defaultPrices",
                "serverCostUsd",
                "serverAllocationUsd",
                "reservations",
                "entries",
                "events",
                "cache",
            ],
            "emptySummary": empty_summary,
        },
        "economics": {
            "schemaVersion": empty_economics["schemaVersion"],
            "entrypoint": "round3_ops12.project_economics",
            "tiers": [
                "tradingNetUsdt",
                "afterCapitalCostUsdt",
                "afterOperatingCostsUsdt",
            ],
            "capitalOpportunityFormula": "capitalUsdt * annualRate * elapsedDays / 365",
            "operatingCostFormula": "aiEstimatedCostUsd + serverAllocationUsd",
            "serverAllocationUnknownPolicy": "null, never substituted from serverCostUsd",
            "emptyExample": empty_economics,
        },
        "scheduler": {
            "cadences": list(CADENCES),
            "jobs": scheduler_jobs,
            "realtimeWatchIncluded": True,
            "defaultMaxJobs": DEFAULT_MAX_JOBS,
            "defaultComputeBudget": DEFAULT_COMPUTE_BUDGET,
            "deterministicTaskIds": True,
            "taskIdDeduplication": True,
            "deferredSlotsPersisted": True,
            "deferredCatchUpAcrossDays": True,
            "pendingDeferredStateField": "deferredTasks",
            "missingDataPausesRelatedJobs": True,
            "recoveryResumes": True,
            "recoveryClearedOnlyAfterSuccess": True,
            "defaultDryRun": True,
            "localPlanStatus": "planned",
            "localPlanConsumesDedupe": False,
            "missingExternalHandlerPolicy": "planned in dry-run; failed in non-dry-run",
            "invalidExternalStatusPolicy": "failed",
            "statePath": DEFAULT_STATE_PATH.as_posix(),
            "exampleStatePath": EXAMPLE_STATE_PATH.as_posix(),
            "exampleStateExecutionMode": "local-plan planned only; completedTaskIds remains empty",
            "persistence": "only on scheduler invocation",
            "stateSchemaVersion": SCHEDULER_STATE_SCHEMA_VERSION,
            "resultSchemaVersion": SCHEDULER_RESULT_SCHEMA_VERSION,
            "stopDate": STOP_DATE,
            "stopAt": STOP_AT,
            "daemonRunning": False,
            "taskIdFormat": "v12-r3-<cadence>-<UTC slot compact>-<jobKey>",
            "cli": "py -3.12 -B quant/round3_ops12.py --once --as-of <ISO-8601-UTC> --dry-run",
            "allCadencesExampleAsOf": "2027-02-01T00:00:00Z",
        },
        "itemSummary": {
            "Q31": {
                "status": "scaffold_contract_only",
                "entrypoint": "round3_ops12.run_proposal_pipeline / ProposalPipeline",
                "proof": "Six ordered schema and outcome contracts, strict proposal validation, explicit failures, and OKX demo candidate ceiling.",
                "limit": "No bundled AI provider, isolated backtest engine, independent OOS runner, adversarial runtime, or demo runner.",
            },
            "Q32": {
                "status": "local_implementation",
                "entrypoint": "round3_ops12.AIAdvisor / attach_ai_advisory",
                "proof": "Advisory envelope is separate from deterministic decision and preserves its canonical hash.",
            },
            "Q33": {
                "status": "local_implementation",
                "entrypoint": "round3_ops12.AIUsageLedger",
                "proof": "Pre-call worst-case reservations, locked daily cap, actual overrun recording with overspendDelta, full-request cache digest, reported-only tokens, nullable server costs, and three-tier economics with unknown server allocation kept null.",
            },
            "Q34": {
                "status": "local_implementation",
                "entrypoint": "round3_ops12.Scheduler / round3_ops12.run_scheduler_once",
                "proof": "Realtime watch plus six scheduled cadences, persisted deferred catch-up, planned dry-run state, strict external handler status, post-success pause recovery, resource limits, fixed stop date.",
            },
        },
        "tests": "quant/test_round3_ops12.py",
        "testCommand": "py -3.12 -B -m unittest discover -s quant -p \"test_round3_ops12.py\" -v",
        "limitations": [
            "All adapters are local and offline. No exchange, production account, database, or external AI provider is contacted.",
            "Q31 is a scaffold and contract. It does not bundle an autonomous AI provider, backtest engine, out-of-sample runner, adversarial runner, or demo execution service.",
            "Scheduler CLI is one-shot and does not install or run a background daemon.",
            "The default scheduler handler returns planned only. It never consumes deduplication or proves that market, replay, or model jobs ran.",
            "Replay, out-of-sample, adversarial, and demo handlers must be supplied by the caller; this module enforces their order and outcomes.",
            "A pre-authorized reservation limits calls launched under known pricing and budget. If a provider returns higher actual usage, the call is recorded with budgetViolation and overspendDelta rather than hidden or rejected.",
            "AI cost is null when prices or required token counts are unavailable, and server cost is null unless configured by the caller.",
            "Server allocation remains null unless explicitly configured; total server cost is not substituted into project economics.",
        ],
    }


def publish_ops_report(
    path: str | Path = DEFAULT_REPORT_PATH,
    *,
    report: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    payload = json_copy(dict(report), "ops report") if report is not None else build_ops_report()
    _atomic_write_json(Path(path), payload)
    return payload


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--once", action="store_true", help="run one local scheduler pass and exit")
    parser.add_argument("--as-of", help="ISO-8601 UTC scheduler time; defaults to current UTC time")
    parser.add_argument("--state", default=DEFAULT_STATE_PATH.as_posix(), help="persistent local state path")
    parser.add_argument("--max-jobs", type=int, default=DEFAULT_MAX_JOBS, help="maximum jobs attempted this pass")
    parser.add_argument(
        "--compute-budget",
        type=float,
        default=DEFAULT_COMPUTE_BUDGET,
        help="maximum compute units available this pass",
    )
    parser.add_argument(
        "--missing-data",
        action="append",
        default=[],
        help="missing data source (repeatable or comma-separated)",
    )
    parser.add_argument(
        "--dry-run",
        action=argparse.BooleanOptionalAction,
        default=True,
        help="plan missing handlers without marking work complete (default: true)",
    )
    args = parser.parse_args(argv)
    if not args.once:
        parser.error("only --once mode is supported; no background daemon is installed")
    as_of = args.as_of if args.as_of is not None else dt.datetime.now(UTC)
    result = run_scheduler_once(
        as_of,
        state_path=Path(args.state),
        max_jobs=args.max_jobs,
        compute_budget=args.compute_budget,
        missing_data=args.missing_data,
        dry_run=args.dry_run,
    )
    print(json.dumps(result, ensure_ascii=False, sort_keys=True, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
