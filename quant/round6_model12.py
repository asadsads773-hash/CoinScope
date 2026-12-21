"""V12 Q59-Q71 deterministic deployment and acceptance control model.

The model is offline. It evaluates supplied contracts and deterministic fixtures
only, and it never contacts a server, exchange, database, Docker daemon, or AI
provider.
"""
from __future__ import annotations

from dataclasses import dataclass, fields, is_dataclass
import datetime as dt
from enum import Enum
import hashlib
import hmac
import json
import math
from statistics import mean, pstdev, stdev
from typing import Any, Mapping, Sequence


ROUND6_VERSION = "V12.6"
SCHEMA_VERSION = "V12.6-round6-1"
PERMISSIONS = {
    "network": False,
    "server": False,
    "database": False,
    "orders": False,
    "live": False,
    "releaseExecution": False,
    "rollbackExecution": False,
    "migrationExecution": False,
    "recoveryExecution": False,
    "aiOverride": False,
}

STAGE_ORDER = tuple(f"V12.{index}" for index in range(1, 9))
STAGE_DELIVERABLES = {
    "V12.1": "交易核心、双向持仓、统一杠杆与收益对账",
    "V12.2": "统一盈利决策、四产品机会与开仓等待原因",
    "V12.3": "200 USDT 独立模拟、真实行情、持仓与曲线",
    "V12.4": "因子贡献、策略竞争、排名与淘汰记录",
    "V12.5": "AI 自主研究任务、进度、结果归因",
    "V12.6": "统一交易工作台、自动交易与收益中心",
    "V12.7": "持续运行、故障保护、通知、备份恢复与生产验收",
    "V12.8": "盈利验证、独立审计、实际模拟结果与候选审批",
}

ASSETS = ("BTC", "XAU", "QQQ", "SPY")
SHADOW_BUDGET_USDT = 200.0
DEMO_BUDGET_USDT = 200.0
MAX_SINGLE_RISK_USDT = 1.0
MAX_PORTFOLIO_RISK_USDT = 4.0
MAX_GROSS_USDT = 200.0
MAX_DRAWDOWN_PCT = 10.0

OPPORTUNITY_COST_RATE_PCT = 5.0
MIN_PROFIT_FACTOR = 1.2
MIN_ANNUALIZED_SHARPE = 1.0
STATISTICAL_ALPHA = 0.05
MIN_FUSION_PHASES = 3
MIN_FUSION_TOTAL_CLOSED = 20
MIN_FUSION_LAST_PHASE_CLOSED = 5
MIN_FORWARD_VALID_DAYS = 90
MIN_FORWARD_CLOSED_TRADES = 20
MIN_EFFECTIVE_SAMPLE_COUNT = 5
STATISTICAL_METHODS = (
    "acf_effective_sample",
    "bartlett",
    "newey_west",
    "block_bootstrap",
)
EFFECTIVE_SAMPLE_METHODS = STATISTICAL_METHODS

LEGACY_DEADLINE_EPOCH = 1_812_844_800
LEGACY_DEADLINE_UTC = "2027-06-13T00:00:00Z"
LEGACY_DEADLINE_BEIJING = "2027-06-13T08:00:00+08:00"
DAY = dt.timedelta(days=1)
LIFECYCLE_REVIEW_DAYS = 90
DEFAULT_MAX_RENEWALS = 8

PRIORITY_ORDER = (
    ("accountRiskOrder", "账户对账、风控与订单状态"),
    ("marketSignalExecution", "行情、信号与模拟执行"),
    ("validationAttribution", "新增数据验证与收益归因"),
    ("candidateFactorResearch", "候选回测与因子研究"),
    ("heavyHistoricalExperiment", "大规模实验与历史复算"),
)
PRIORITY_RANKS = {key: rank for rank, (key, _) in enumerate(PRIORITY_ORDER, 1)}
HEAVY_CONCURRENCY = 1
RESOURCE_LIMITS = {
    "cpuCores": 0.35,
    "memoryMb": 192,
    "pids": 16,
    "maxDatabaseBytes": 2 * 1024**3,
    "minFreeDiskBytes": 5 * 1024**3,
}
SCHEDULER_DEFAULTS = {
    "heavyConcurrency": HEAVY_CONCURRENCY,
    "maxTimeoutSeconds": 1800,
    "maxCpuUtilizationPct": 85.0,
    "maxMemoryUtilizationPct": 85.0,
    "minAvailableMemoryMb": 128.0,
    "minFreeDiskBytes": 5 * 1024**3,
    "emergencyFreeDiskBytes": 2 * 1024**3,
    "rateLimitPerMinute": 30,
    "lowPriorityRanks": (3, 4, 5),
}

AI_ALLOWED_ACTIONS = (
    ("readPublicData", "读取必要公开行情与研究结果"),
    ("proposeHypothesis", "提出因子或策略假设"),
    ("generateRestrictedFormula", "生成受限公式"),
    ("runIsolatedExperiment", "运行隔离回测实验"),
    ("attributeResults", "分析归因与失败原因"),
    ("recommendCandidate", "推荐候选策略"),
    ("explainSignals", "解释信号与等待原因"),
)
AI_PROHIBITED_ACTIONS = (
    ("executeArbitraryCode", "直接执行任意生成的生产代码"),
    ("deployUntestedStrategy", "部署未测试策略"),
    ("modifyRealRisk", "修改实盘资金限制"),
    ("changeLeverage", "修改杠杆"),
    ("accessUnrelatedCredentials", "访问无关凭证"),
    ("bypassRiskControl", "绕过确定性风控"),
    ("approveRealTrading", "批准实盘"),
)
AI_FORBIDDEN_PROPOSAL_KEYS = {
    "apiKey",
    "secretKey",
    "passphrase",
    "credentials",
    "productionCode",
    "shell",
    "command",
    "subprocess",
    "import",
    "exec",
}
AI_FORBIDDEN_PROPOSAL_TEXT = (
    "__import__",
    "os.system",
    "subprocess",
    "open(",
    "eval(",
    "exec(",
    "liveLeverage",
    "realLimit",
)

FAULT_CASES = (
    (
        "marketDisconnect",
        "行情断线",
        ("backoffReconnect", "pauseExpiredMarketEntries"),
        "pause",
    ),
    (
        "missingCandles",
        "K 线缺失",
        ("recordGap", "forbidSyntheticTrades", "pauseDependentSignals"),
        "pause",
    ),
    (
        "orderTimeout",
        "订单请求超时",
        ("queryFinalOrderState", "forbidBlindRetry"),
        "pause_until_confirmed",
    ),
    (
        "leverageMismatch",
        "杠杆不一致",
        ("blockNewRisk", "preserveReduceOnly"),
        "pause_new_risk",
    ),
    (
        "positionMismatch",
        "本地与交易所持仓不符",
        ("pauseNewRisk", "reconcileLedger"),
        "pause_until_reconciled",
    ),
    (
        "aiUnavailable",
        "AI 不可用",
        ("disableAi", "runDeterministicRules", "keepRiskActive"),
        "deterministic_rules_only",
    ),
    (
        "researchCrash",
        "研究任务崩溃",
        ("loadLastCheckpoint", "rejectCorruptCheckpoint", "retryBounded"),
        "research_only",
    ),
    (
        "serverRestart",
        "服务器重启",
        ("restoreLedger", "reconcileAccount", "requireRecoveryAuthorization"),
        "resume_after_reconcile_and_authorization",
    ),
    (
        "backupFailure",
        "备份失败",
        ("alert", "retryBackup", "pauseNewRisk"),
        "pause",
    ),
    (
        "drawdownBreach",
        "回撤超限",
        ("enterProtectionState", "blockNewRisk"),
        "protection",
    ),
)

RELEASE_CHECKLIST = (
    ("inspectServices", "检查服务状态"),
    ("inspectPositions", "检查仓位"),
    ("inspectOpenOrders", "检查挂单"),
    ("inspectTasks", "检查后台任务"),
    ("preserveImagesConfig", "保留旧镜像与配置"),
    ("consistentBackup", "创建一致性备份"),
    ("localBuildTests", "本地构建测试"),
    ("serverIndependentVerify", "服务器独立验证"),
    ("stagedModuleRelease", "分模块发布"),
    ("verifyServiceAndLedger", "核查服务和账本"),
    ("retainRollbackVersion", "保留可回滚版本"),
    ("safeRollbackOnFailure", "失败时安全回退"),
)

Q70_CRITERIA = (
    ("realImplementation", "具备真实实现代码"),
    ("realOrLabeledTestData", "使用实际数据或明确标识的测试数据"),
    ("automatedVerification", "有自动化验证"),
    ("operableUiEntry", "有可操作的前端入口"),
    ("exceptionHandling", "具备必要的异常处理"),
    ("serverDeploymentEvidence", "有服务器部署核验证据"),
    ("unfinishedDisclosure", "明确列出未完成部分"),
)
Q70_CRITERIA_KEYS = tuple(key for key, _ in Q70_CRITERIA)
Q70_ROWS = (
    ("tradingCore", "交易核心", (
        "200 美元独立模拟账户",
        "BTC、黄金、纳指、标普 500",
        "多周期信号",
        "双向持仓",
        "同产品杠杆一致性",
        "防止重复订单",
        "计划风险定仓",
        "动态退出",
        "一键风险保护",
        "实际收益对账",
    )),
    ("profitResearch", "盈利研究", (
        "统一多因子交易决策",
        "市场状态识别",
        "成本后期望评估",
        "因子独立贡献验证",
        "策略竞争与淘汰",
        "影子与模拟执行",
        "收益归因",
        "策略失效检测",
        "独立样本验证",
        "AI 自主研究",
    )),
    ("pagesAndOperations", "页面与持续运行", (
        "统一交易工作台",
        "量化研究中心",
        "统一自动交易模块",
        "收益与风险中心",
        "AI 研究进度",
        "自动经营日报",
        "服务器健康监控",
        "自动备份与恢复测试",
        "自动任务持续运行",
        "线上版本核验",
    )),
)

Q71_DISPOSITIONS = (
    ("BTC 波动率控制", "停止独立运行，归档历史"),
    ("BTC/ETH 双币波动率控制", "停止独立运行，归档历史"),
    ("趋势风险控制", "停止独立运行，归档历史"),
    ("趋势低换手控制", "停止独立运行，归档历史"),
    ("双币等权基准", "转为研究对照"),
    ("28 天资金费率多空", "转为研究因子与对照"),
    ("7 天资金费率多空", "转为重点研究因子"),
    ("旧 4H 价格行为影子计划", "融入统一决策"),
)
Q71_GATES = ("deployment", "dataIntegrity", "riskControl", "ledgerConsistency")

EVIDENCE_KIND_LEVELS = {
    "deterministic_offline_fixture": "offline_fixture",
    "cached_historical_evidence": "cached_historical",
    "repository_source_evidence": "source_contract",
    "missing_server_evidence": "unverified",
}
SERVER_EVIDENCE_KINDS = {
    "server_receipt",
    "authoritative_server_receipt",
    "live_exchange_evidence",
}


def _camel(name: str) -> str:
    head, *tail = name.split("_")
    return head + "".join(part[:1].upper() + part[1:] for part in tail)


def canonical_value(value: Any) -> Any:
    if is_dataclass(value) and not isinstance(value, type):
        return {_camel(field.name): canonical_value(getattr(value, field.name)) for field in fields(value)}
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
    if isinstance(value, set):
        return [canonical_value(item) for item in sorted(value)]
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


def _finite(value: Any, name: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value):
        raise ValueError(f"{name} must be a finite number")
    return float(value)


def _nonnegative(value: Any, name: str) -> float:
    number = _finite(value, name)
    if number < 0:
        raise ValueError(f"{name} must be non-negative")
    return number


def _integer(value: Any, name: str, minimum: int = 0) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
        raise ValueError(f"{name} must be an integer >= {minimum}")
    return value


def _text(value: Any, name: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"{name} must be non-empty text")
    return value.strip()


def _sha256_digest(value: Any, name: str) -> str:
    digest = _text(value, name)
    if len(digest) != 64 or any(char not in "0123456789abcdef" for char in digest):
        raise ValueError(f"{name} must be a lowercase 64-character sha256 digest")
    return digest


def _boolean(value: Any, name: str) -> bool:
    if not isinstance(value, bool):
        raise ValueError(f"{name} must be boolean")
    return value


def _unique_texts(value: Any, name: str, *, allow_empty: bool = False) -> tuple[str, ...]:
    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        raise ValueError(f"{name} must be a sequence")
    result = tuple(_text(item, f"{name} item") for item in value)
    if not allow_empty and not result:
        raise ValueError(f"{name} must not be empty")
    if len(set(result)) != len(result):
        raise ValueError(f"{name} must not contain duplicates")
    return result


def _iso_date(value: Any, name: str) -> dt.date:
    parsed = _text(value, name)
    if len(parsed) != 10:
        raise ValueError(f"{name} must use YYYY-MM-DD")
    try:
        result = dt.date.fromisoformat(parsed)
    except ValueError as error:
        raise ValueError(f"{name} must be a real ISO date") from error
    if result.isoformat() != parsed:
        raise ValueError(f"{name} must use YYYY-MM-DD")
    return result


def _datetime(value: Any, name: str) -> dt.datetime:
    if isinstance(value, dt.datetime):
        if value.tzinfo is None or value.utcoffset() is None:
            raise ValueError(f"{name} must include a timezone")
        return value.astimezone(dt.timezone.utc)
    if isinstance(value, bool) or not isinstance(value, (int, float, str)):
        raise ValueError(f"{name} must be an ISO timestamp or epoch")
    if isinstance(value, str):
        text = value.strip()
        if text.endswith("Z"):
            text = text[:-1] + "+00:00"
        try:
            parsed = dt.datetime.fromisoformat(text)
        except ValueError as error:
            raise ValueError(f"{name} must be an ISO timestamp") from error
        if parsed.tzinfo is None or parsed.utcoffset() is None:
            raise ValueError(f"{name} must include a timezone")
        return parsed.astimezone(dt.timezone.utc)
    numeric = float(value)
    if not math.isfinite(numeric):
        raise ValueError(f"{name} must be finite")
    divisor = 1000.0 if abs(numeric) >= 100_000_000_000 else 1.0
    return dt.datetime.fromtimestamp(numeric / divisor, tz=dt.timezone.utc)


def iso_utc(value: dt.datetime) -> str:
    return value.astimezone(dt.timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def validate_evidence_record(record: Mapping[str, Any], *, offline: bool = True) -> dict[str, Any]:
    if not isinstance(record, Mapping):
        raise ValueError("evidence record must be a mapping")
    required = {
        "id",
        "question",
        "label",
        "evidenceKind",
        "evidenceLevel",
        "source",
        "sha256",
        "supportsServerAcceptance",
        "description",
    }
    if set(record) != required:
        raise ValueError("evidence record keys mismatch")
    evidence_id = _text(record["id"], "evidence id")
    question = _text(record["question"], "evidence question")
    label = _text(record["label"], "evidence label")
    kind = _text(record["evidenceKind"], "evidenceKind")
    level = _text(record["evidenceLevel"], "evidenceLevel")
    source = _text(record["source"], "evidence source")
    description = _text(record["description"], "evidence description")
    supports_server = _boolean(record["supportsServerAcceptance"], "supportsServerAcceptance")
    if kind not in EVIDENCE_KIND_LEVELS:
        raise ValueError(f"unsupported evidenceKind: {kind}")
    if EVIDENCE_KIND_LEVELS[kind] != level:
        raise ValueError("evidenceKind and evidenceLevel mismatch")
    if supports_server:
        raise ValueError("offline evidence cannot support server acceptance")
    if record.get("serverVerified") is True or record.get("claimsServerVerification") is True:
        raise ValueError("forged server verification claim")
    if offline and kind in SERVER_EVIDENCE_KINDS:
        raise ValueError("server evidence is not accepted in offline mode")
    digest = record["sha256"]
    if kind == "missing_server_evidence":
        if digest is not None:
            raise ValueError("missing server evidence must not contain a digest")
    elif not isinstance(digest, str) or len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
        raise ValueError("evidence sha256 must be a lowercase 64-character digest")
    return {
        "id": evidence_id,
        "question": question,
        "label": label,
        "evidenceKind": kind,
        "evidenceLevel": level,
        "source": source,
        "sha256": digest,
        "supportsServerAcceptance": False,
        "description": description,
    }


def evaluate_staged_release(stages: Sequence[Mapping[str, Any]], requested_stage: str) -> dict[str, Any]:
    requested = _text(requested_stage, "requested stage")
    if requested not in STAGE_ORDER:
        raise ValueError("unknown requested stage")
    if not isinstance(stages, Sequence) or isinstance(stages, (str, bytes)):
        raise ValueError("stages must be a sequence")
    rows = []
    for item in stages:
        if not isinstance(item, Mapping):
            raise ValueError("stage record must be a mapping")
        version = _text(item.get("version"), "stage version")
        rollback_value = item.get("rollbackTarget")
        rollback_target = rollback_value.strip() if isinstance(rollback_value, str) else ""
        rows.append(
            {
                "version": version,
                "deliverable": _text(item.get("deliverable"), "stage deliverable"),
                "testsPassed": _boolean(item.get("testsPassed"), "testsPassed"),
                "approvalGranted": _boolean(item.get("approvalGranted"), "approvalGranted"),
                "deploymentRecorded": _boolean(item.get("deploymentRecorded"), "deploymentRecorded"),
                "rollbackTarget": rollback_target,
                "serverVerified": _boolean(item.get("serverVerified"), "serverVerified"),
            }
        )
    versions = tuple(row["version"] for row in rows)
    reasons = []
    if versions != STAGE_ORDER[: len(versions)] or requested not in versions:
        reasons.append("stage order is incomplete or out of sequence")
    requested_index = STAGE_ORDER.index(requested)
    prefix = [
        row for row in rows
        if row["version"] in STAGE_ORDER and STAGE_ORDER.index(row["version"]) <= requested_index
    ]
    required = list(prefix)
    if len(required) != requested_index + 1:
        reasons.append("requested stage prerequisites are missing")
    for row in required:
        if not row["testsPassed"]:
            reasons.append(
                f"{row['version']} current-build test receipt is not registered"
            )
        if not row["approvalGranted"]:
            reasons.append(f"{row['version']} release approval missing")
        if not row["rollbackTarget"]:
            reasons.append(f"{row['version']} rollback target missing")
        if not row["deploymentRecorded"]:
            reasons.append(f"{row['version']} deployment is not recorded")
    target = next((row for row in rows if row["version"] == requested), None)
    if target is None or not target["deploymentRecorded"]:
        reasons.append("requested stage deployment is not recorded")
    local_allowed = not reasons
    server_reasons = list(reasons)
    if target is None or not target["serverVerified"]:
        server_reasons.append("server verification is UNKNOWN")
    return {
        "requestedStage": requested,
        "stageOrderValid": versions == STAGE_ORDER[: len(versions)] and requested in versions,
        "localAllowed": local_allowed,
        "productionAllowed": not server_reasons,
        "reasons": reasons,
        "serverReasons": server_reasons,
    }


def evaluate_simulation_budgets(shadow: Mapping[str, Any], demo: Mapping[str, Any]) -> dict[str, Any]:
    def validate_account(account: Mapping[str, Any], environment: str) -> tuple[dict[str, Any], list[str]]:
        if not isinstance(account, Mapping):
            raise ValueError(f"{environment} account must be a mapping")
        violations = []
        if _text(account.get("environment"), "environment") != environment:
            violations.append(f"{environment} environment mismatch")
        budget = _finite(account.get("budgetUsdt"), "budgetUsdt")
        ledger = _text(account.get("ledgerId"), "ledgerId")
        assets = _unique_texts(account.get("assets"), "assets")
        if budget != (SHADOW_BUDGET_USDT if environment == "shadow" else DEMO_BUDGET_USDT):
            violations.append(f"{environment} budget must equal 200 USDT")
        if tuple(assets) != ASSETS:
            violations.append(f"{environment} assets must equal BTC/XAU/QQQ/SPY")
        gross = _nonnegative(account.get("grossExposureUsdt"), "grossExposureUsdt")
        single = _nonnegative(account.get("singleRiskUsdt"), "singleRiskUsdt")
        portfolio = _nonnegative(account.get("portfolioRiskUsdt"), "portfolioRiskUsdt")
        drawdown = _nonnegative(account.get("maxDrawdownPct"), "maxDrawdownPct")
        net = _finite(account.get("netPnlUsdt"), "netPnlUsdt")
        if gross > MAX_GROSS_USDT:
            violations.append(f"{environment} gross exposure exceeds 200 USDT")
        if single > MAX_SINGLE_RISK_USDT:
            violations.append(f"{environment} single risk exceeds 1 USDT")
        if portfolio > MAX_PORTFOLIO_RISK_USDT:
            violations.append(f"{environment} portfolio risk exceeds 4 USDT")
        if drawdown > MAX_DRAWDOWN_PCT:
            violations.append(f"{environment} drawdown exceeds 10%")
        if not _boolean(account.get("bidirectional"), "bidirectional"):
            violations.append(f"{environment} bidirectional validation missing")
        if not _boolean(account.get("leverageConsistent"), "leverageConsistent"):
            violations.append(f"{environment} leverage consistency not verified")
        normalized = {
            "environment": environment,
            "budgetUsdt": budget,
            "ledgerId": ledger,
            "assets": list(assets),
            "grossExposureUsdt": gross,
            "singleRiskUsdt": single,
            "portfolioRiskUsdt": portfolio,
            "maxDrawdownPct": drawdown,
            "netPnlUsdt": net,
            "bidirectional": _boolean(account.get("bidirectional"), "bidirectional"),
            "leverageConsistent": _boolean(account.get("leverageConsistent"), "leverageConsistent"),
        }
        return normalized, violations

    shadow_row, shadow_violations = validate_account(shadow, "shadow")
    demo_row, demo_violations = validate_account(demo, "demo")
    violations = shadow_violations + demo_violations
    if shadow_row["ledgerId"] == demo_row["ledgerId"]:
        violations.append("shadow and demo must have separate ledger IDs")
    return {
        "passed": not violations,
        "shadow": shadow_row,
        "demo": demo_row,
        "separateLedgers": shadow_row["ledgerId"] != demo_row["ledgerId"],
        "pnlAdditionAllowed": False,
        "combinedPnlUsdt": None,
        "comparisonDeltaUsdt": demo_row["netPnlUsdt"] - shadow_row["netPnlUsdt"],
        "violations": violations,
    }


def profit_factor(trade_net_values: Sequence[float]) -> float | None:
    if isinstance(trade_net_values, (str, bytes)) or not isinstance(trade_net_values, Sequence) or not trade_net_values:
        return None
    values = [_finite(item, "trade net") for item in trade_net_values]
    wins = sum(item for item in values if item > 0)
    losses = -sum(item for item in values if item < 0)
    if losses == 0:
        return float("inf") if wins > 0 else None
    value = wins / losses
    return value if math.isfinite(value) else None


def annualized_sharpe(returns: Sequence[float], periods_per_year: int = 365) -> float | None:
    if isinstance(returns, (str, bytes)) or not isinstance(returns, Sequence) or len(returns) < 2:
        return None
    values = [_finite(item, "return") for item in returns]
    periods = _integer(periods_per_year, "periods_per_year", 1)
    deviation = stdev(values)
    if deviation == 0:
        return None
    value = mean(values) / deviation * math.sqrt(periods)
    return value if math.isfinite(value) else None


def max_drawdown_pct(equity_values: Sequence[float]) -> float | None:
    if isinstance(equity_values, (str, bytes)) or not isinstance(equity_values, Sequence) or not equity_values:
        return None
    values = [_nonnegative(item, "equity") for item in equity_values]
    peak = values[0]
    worst = 0.0
    for value in values:
        peak = max(peak, value)
        if peak > 0:
            worst = max(worst, (peak - value) / peak * 100.0)
    return worst


def economic_net_usdt(
    net_pnl_usdt: float,
    *,
    capital_usdt: float = SHADOW_BUDGET_USDT,
    elapsed_days: float,
    annual_rate_pct: float = OPPORTUNITY_COST_RATE_PCT,
) -> float:
    pnl = _finite(net_pnl_usdt, "net_pnl_usdt")
    capital = _nonnegative(capital_usdt, "capital_usdt")
    days = _nonnegative(elapsed_days, "elapsed_days")
    rate = _nonnegative(annual_rate_pct, "annual_rate_pct")
    cost = capital * rate / 100.0 * days / 365.0
    return pnl - cost


def remove_best_stress_net_pct(trade_returns_pct: Sequence[float]) -> float | None:
    if isinstance(trade_returns_pct, (str, bytes)) or not isinstance(trade_returns_pct, Sequence):
        return None
    values = [_finite(item, "trade return pct") for item in trade_returns_pct]
    if len(values) < 2:
        return None
    ordered = sorted(values)
    return sum(ordered[:-1])


def lag_one_autocorrelation(values: Sequence[float]) -> float | None:
    if isinstance(values, (str, bytes)) or not isinstance(values, Sequence) or len(values) < 3:
        return None
    numbers = [_finite(item, "serial value") for item in values]
    left = numbers[:-1]
    right = numbers[1:]
    left_mean = mean(left)
    right_mean = mean(right)
    numerator = sum((a - left_mean) * (b - right_mean) for a, b in zip(left, right))
    left_scale = math.sqrt(sum((a - left_mean) ** 2 for a in left))
    right_scale = math.sqrt(sum((b - right_mean) ** 2 for b in right))
    if left_scale == 0 or right_scale == 0:
        return None
    value = numerator / (left_scale * right_scale)
    return max(-1.0, min(1.0, value))


def adjusted_statistical_significance(
    raw_p_value: float,
    serial_returns: Sequence[float],
    comparisons: int,
    *,
    alpha: float = STATISTICAL_ALPHA,
) -> dict[str, Any]:
    raw_p = _finite(raw_p_value, "raw_p_value")
    if raw_p <= 0 or raw_p > 1:
        raise ValueError("raw_p_value must be in (0, 1]")
    count = _integer(comparisons, "comparisons", 1)
    threshold = _finite(alpha, "alpha")
    if threshold <= 0 or threshold >= 1:
        raise ValueError("alpha must be in (0, 1)")
    rho = lag_one_autocorrelation(serial_returns)
    if rho is None:
        raise ValueError("serial returns must be variable")
    inflation = (1.0 + abs(rho)) / max(1e-12, 1.0 - abs(rho))
    effective_n = len(serial_returns) / inflation
    adjusted = min(1.0, raw_p * count * inflation)
    return {
        "lagOneAutocorrelation": rho,
        "autocorrelationInflation": inflation,
        "effectiveSampleSize": effective_n,
        "comparisons": count,
        "rawPValue": raw_p,
        "adjustedPValue": adjusted,
        "alpha": threshold,
        "passed": adjusted <= threshold,
    }


def parameter_sensitivity_neighbor_digest(
    parameter: str,
    base_value: float,
    threshold: float,
    direction: str,
    value: float,
    net_pct: float,
) -> str:
    return digest_value(
        {
            "parameter": parameter,
            "baseValue": float(base_value),
            "threshold": float(threshold),
            "direction": direction,
            "value": float(value),
            "netPct": float(net_pct),
        }
    )


def evaluate_parameter_sensitivity(evidence: Mapping[str, Any] | None) -> dict[str, Any]:
    if not isinstance(evidence, Mapping):
        return {
            "tested": False,
            "neighborCount": 0,
            "neighbors": [],
            "passed": False,
            "reasons": ["structured parameter sensitivity evidence is missing"],
        }
    try:
        parameter = _text(evidence.get("parameter"), "sensitivity parameter")
        base_value = _finite(evidence.get("baseValue"), "sensitivity baseValue")
        threshold = _finite(evidence.get("threshold"), "sensitivity threshold")
        if threshold < 0:
            raise ValueError("sensitivity threshold must be non-negative")
        raw_neighbors = evidence.get("neighbors")
        if (
            isinstance(raw_neighbors, (str, bytes))
            or not isinstance(raw_neighbors, Sequence)
            or len(raw_neighbors) < 2
        ):
            raise ValueError("at least two structured sensitivity neighbors are required")
        neighbors = []
        directions = set()
        for index, item in enumerate(raw_neighbors):
            if not isinstance(item, Mapping):
                raise ValueError(f"sensitivity neighbor {index} must be a mapping")
            direction = _text(item.get("direction"), "neighbor direction")
            if direction not in {"down", "up"}:
                raise ValueError("neighbor direction must be down or up")
            if direction in directions:
                raise ValueError("sensitivity neighbor directions must be unique")
            directions.add(direction)
            value = _finite(item.get("value"), "neighbor value")
            net_pct = _finite(item.get("netPct"), "neighbor netPct")
            evidence_digest = _sha256_digest(
                item.get("evidenceDigest"),
                "neighbor evidenceDigest",
            )
            expected = parameter_sensitivity_neighbor_digest(
                parameter,
                base_value,
                threshold,
                direction,
                value,
                net_pct,
            )
            if evidence_digest != expected:
                raise ValueError("neighbor evidenceDigest mismatch")
            neighbors.append(
                {
                    "direction": direction,
                    "value": value,
                    "netPct": net_pct,
                    "evidenceDigest": evidence_digest,
                }
            )
        if directions != {"down", "up"}:
            raise ValueError("both down and up sensitivity neighbors are required")
        reasons = [
            f"{item['direction']} neighbor netPct must exceed {threshold}"
            for item in neighbors
            if item["netPct"] <= threshold
        ]
        return {
            "tested": True,
            "parameter": parameter,
            "baseValue": base_value,
            "threshold": threshold,
            "neighborCount": len(neighbors),
            "neighbors": neighbors,
            "passed": not reasons,
            "reasons": reasons,
        }
    except (TypeError, ValueError) as error:
        return {
            "tested": False,
            "neighborCount": 0,
            "neighbors": [],
            "passed": False,
            "reasons": [str(error)],
        }


def statistics_evidence_digest(
    method: str,
    raw_p_value: float,
    serial_returns: Sequence[float],
    raw_series_length: int,
    comparisons: int,
    *,
    alpha: float = STATISTICAL_ALPHA,
) -> str:
    return digest_value(
        {
            "method": method,
            "rawPValue": float(raw_p_value),
            "serialReturns": [float(value) for value in serial_returns],
            "rawSeriesLength": int(raw_series_length),
            "comparisons": int(comparisons),
            "alpha": float(alpha),
        }
    )


def _signed_audit_receipt_payload(receipt: Mapping[str, Any]) -> dict[str, Any]:
    allowed = {
        "receiptId",
        "signer",
        "signedAt",
        "method",
        "selectedRawPValue",
        "rawPValues",
        "rawSeriesLength",
        "comparisons",
        "autocorrelationLag1",
        "alpha",
        "hmacSha256",
    }
    unexpected = set(receipt) - allowed
    if unexpected:
        raise ValueError("signed audit receipt contains unexpected fields")
    method = _text(receipt.get("method"), "audit method")
    if method not in STATISTICAL_METHODS:
        raise ValueError("unsupported audit method")
    receipt_id = _text(receipt.get("receiptId"), "receiptId")
    signer = _text(receipt.get("signer"), "signer")
    signed_at = iso_utc(_datetime(receipt.get("signedAt"), "signedAt"))
    raw_p_values = receipt.get("rawPValues")
    if (
        isinstance(raw_p_values, (str, bytes))
        or not isinstance(raw_p_values, Sequence)
        or not raw_p_values
    ):
        raise ValueError("rawPValues must be a non-empty sequence")
    raw_values = [_finite(item, "raw p value") for item in raw_p_values]
    if any(value <= 0 or value > 1 for value in raw_values):
        raise ValueError("raw p values must be in (0, 1]")
    selected = _finite(receipt.get("selectedRawPValue"), "selectedRawPValue")
    if not any(abs(selected - value) <= 1e-12 for value in raw_values):
        raise ValueError("selectedRawPValue must come from rawPValues")
    series_length = _integer(receipt.get("rawSeriesLength"), "rawSeriesLength", 2)
    comparisons = _integer(receipt.get("comparisons"), "comparisons", len(raw_values))
    rho = _finite(receipt.get("autocorrelationLag1"), "autocorrelationLag1")
    if rho < -1 or rho > 1:
        raise ValueError("autocorrelationLag1 must be in [-1, 1]")
    alpha = _finite(receipt.get("alpha", STATISTICAL_ALPHA), "alpha")
    if alpha <= 0 or alpha >= 1:
        raise ValueError("alpha must be in (0, 1)")
    return {
        "receiptId": receipt_id,
        "signer": signer,
        "signedAt": signed_at,
        "method": method,
        "selectedRawPValue": selected,
        "rawPValues": raw_values,
        "rawSeriesLength": series_length,
        "comparisons": comparisons,
        "autocorrelationLag1": rho,
        "alpha": alpha,
    }


def _signing_key(value: Any, name: str) -> bytes:
    if isinstance(value, bytes):
        key = value
    elif isinstance(value, str) and value:
        key = value.encode("utf-8")
    else:
        raise ValueError(f"{name} must be non-empty bytes or text")
    if len(key) < 16:
        raise ValueError(f"{name} must contain at least 16 bytes")
    return key


def sign_audit_receipt(receipt: Mapping[str, Any], signing_key: Any) -> dict[str, Any]:
    if not isinstance(receipt, Mapping):
        raise ValueError("audit receipt must be a mapping")
    payload = _signed_audit_receipt_payload(receipt)
    key = _signing_key(signing_key, "audit signing key")
    mac = hmac.new(
        key,
        canonical_json(payload).encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()
    return {**payload, "hmacSha256": mac}


def verify_signed_audit_receipt(
    receipt: Mapping[str, Any] | None,
    trusted_signers: Mapping[str, Any] | None,
) -> dict[str, Any]:
    if not isinstance(receipt, Mapping):
        return {"verified": False, "reason": "signed audit receipt must be a mapping"}
    try:
        payload = _signed_audit_receipt_payload(receipt)
    except (TypeError, ValueError) as error:
        return {"verified": False, "reason": str(error)}
    if not isinstance(trusted_signers, Mapping):
        return {"verified": False, "reason": "trusted signer registry is required"}
    signer = payload["signer"]
    if signer not in trusted_signers:
        return {"verified": False, "reason": "unknown audit signer"}
    try:
        key = _signing_key(trusted_signers[signer], f"trusted key for {signer}")
    except ValueError as error:
        return {"verified": False, "reason": str(error)}
    try:
        provided = _sha256_digest(receipt.get("hmacSha256"), "hmacSha256")
    except ValueError as error:
        return {"verified": False, "reason": str(error)}
    expected = hmac.new(
        key,
        canonical_json(payload).encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()
    if not hmac.compare_digest(provided, expected):
        return {"verified": False, "reason": "signed audit receipt HMAC mismatch"}
    return {"verified": True, "payload": payload}


def evaluate_statistical_evidence(
    evidence: Mapping[str, Any] | None,
    *,
    trusted_signers: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    if not isinstance(evidence, Mapping):
        return {"tested": False, "passed": False, "reasons": ["structured statistical evidence is missing"]}
    try:
        if "signedAuditReceipt" in evidence:
            receipt = evidence.get("signedAuditReceipt")
            verified = verify_signed_audit_receipt(receipt, trusted_signers)
            if not verified["verified"]:
                raise ValueError(verified["reason"])
            normalized = verified["payload"]
            method = normalized["method"]
            receipt_id = normalized["receiptId"]
            signer = normalized["signer"]
            signed_at = normalized["signedAt"]
            raw_values = normalized["rawPValues"]
            selected = normalized["selectedRawPValue"]
            series_length = normalized["rawSeriesLength"]
            comparisons = normalized["comparisons"]
            rho = normalized["autocorrelationLag1"]
            alpha = normalized["alpha"]
            mac = _sha256_digest(receipt.get("hmacSha256"), "hmacSha256")
            inflation = (1.0 + abs(rho)) / max(1e-12, 1.0 - abs(rho))
            adjusted = min(1.0, selected * comparisons * inflation)
            effective_n = series_length / inflation
            return {
                "tested": True,
                "evidenceType": "signed_audit_receipt",
                "method": method,
                "receiptId": receipt_id,
                "signer": signer,
                "signedAt": signed_at,
                "hmacSha256": mac,
                "rawPValues": raw_values,
                "selectedRawPValue": selected,
                "rawSeriesLength": series_length,
                "comparisons": comparisons,
                "autocorrelationLag1": rho,
                "autocorrelationInflation": inflation,
                "effectiveSampleSize": effective_n,
                "adjustedPValue": adjusted,
                "alpha": alpha,
                "passed": adjusted <= alpha and effective_n >= MIN_EFFECTIVE_SAMPLE_COUNT,
                "reasons": [],
            }

        method = _text(evidence.get("method"), "statistics method")
        if method not in STATISTICAL_METHODS:
            raise ValueError("unsupported statistics method")
        raw_p = _finite(evidence.get("rawPValue"), "rawPValue")
        serial = evidence.get("serialReturns")
        if (
            isinstance(serial, (str, bytes))
            or not isinstance(serial, Sequence)
            or len(serial) < MIN_EFFECTIVE_SAMPLE_COUNT
        ):
            raise ValueError("serialReturns must contain at least five observations")
        values = [_finite(item, "serial return") for item in serial]
        length = _integer(evidence.get("rawSeriesLength"), "rawSeriesLength", MIN_EFFECTIVE_SAMPLE_COUNT)
        if length != len(values):
            raise ValueError("rawSeriesLength must equal serialReturns length")
        comparisons = _integer(evidence.get("comparisons"), "comparisons", 1)
        alpha = _finite(evidence.get("alpha", STATISTICAL_ALPHA), "alpha")
        evidence_digest = _sha256_digest(evidence.get("evidenceDigest"), "statistics evidenceDigest")
        expected_digest = statistics_evidence_digest(
            method,
            raw_p,
            values,
            length,
            comparisons,
            alpha=alpha,
        )
        if evidence_digest != expected_digest:
            raise ValueError("statistics evidenceDigest mismatch")
        result = adjusted_statistical_significance(raw_p, values, comparisons, alpha=alpha)
        result.update(
            {
                "tested": True,
                "evidenceType": "raw_series",
                "method": method,
                "rawSeriesLength": length,
                "evidenceDigest": evidence_digest,
                "passed": result["passed"] and result["effectiveSampleSize"] >= MIN_EFFECTIVE_SAMPLE_COUNT,
                "reasons": [],
            }
        )
        return result
    except (KeyError, TypeError, ValueError) as error:
        return {"tested": False, "passed": False, "reasons": [str(error)]}


def evaluate_fusion_filter(fusion: Mapping[str, Any] | None) -> dict[str, Any]:
    if fusion is None:
        return {"applicable": None, "passed": False, "reasons": ["fusion applicability missing"]}
    if not isinstance(fusion, Mapping):
        raise ValueError("fusion evidence must be a mapping")
    applicable = _boolean(fusion.get("applicable"), "fusion applicable")
    if not applicable:
        return {"applicable": False, "passed": True, "reasons": ["fusion filter not applicable"]}
    phases = fusion.get("phaseNetPct")
    if isinstance(phases, (str, bytes)) or not isinstance(phases, Sequence) or len(phases) != MIN_FUSION_PHASES:
        return {"applicable": True, "passed": False, "reasons": ["three fusion phases are required"]}
    values = [_finite(value, "fusion phase return") for value in phases]
    total_closed = _integer(fusion.get("totalClosed"), "fusion totalClosed")
    last_closed = _integer(fusion.get("lastPhaseClosed"), "fusion lastPhaseClosed")
    reasons = []
    if not all(value > 0 for value in values):
        reasons.append("all three fusion phases must be positive")
    if total_closed < MIN_FUSION_TOTAL_CLOSED:
        reasons.append("fusion total closed trades below 20")
    if last_closed < MIN_FUSION_LAST_PHASE_CLOSED:
        reasons.append("fusion last phase closed trades below 5")
    return {"applicable": True, "passed": not reasons, "reasons": reasons}


def observation_day_digest(
    date: str,
    complete: bool,
    fresh: bool,
    reconciled: bool,
) -> str:
    return digest_value(
        {
            "date": date,
            "complete": bool(complete),
            "fresh": bool(fresh),
            "reconciled": bool(reconciled),
        }
    )


def effective_sample_review_digest(
    method: str,
    raw_observation_count: int,
    raw_trade_count: int,
    autocorrelation_lag1: float,
    effective_samples: float,
    reviewed_at: Any,
) -> str:
    return digest_value(
        {
            "method": method,
            "rawObservationCount": int(raw_observation_count),
            "rawTradeCount": int(raw_trade_count),
            "autocorrelationLag1": float(autocorrelation_lag1),
            "effectiveSamples": float(effective_samples),
            "reviewedAt": iso_utc(_datetime(reviewed_at, "reviewedAt")),
        }
    )


def evaluate_effective_sample_review(
    evidence: Mapping[str, Any] | None,
    *,
    valid_days: int | None,
    closed_trades: int | None,
    window_end: dt.date | None,
) -> dict[str, Any]:
    if not isinstance(evidence, Mapping):
        return {
            "tested": False,
            "passed": False,
            "reasons": ["structured effective sample review is missing"],
        }
    try:
        method = _text(evidence.get("method"), "effective sample method")
        if method not in EFFECTIVE_SAMPLE_METHODS:
            raise ValueError("unsupported effective sample method")
        raw_observations = _integer(
            evidence.get("rawObservationCount"),
            "rawObservationCount",
            2,
        )
        if valid_days is not None and raw_observations < valid_days:
            raise ValueError("rawObservationCount cannot be below valid observation days")
        raw_trades = _integer(evidence.get("rawTradeCount"), "rawTradeCount", 1)
        if closed_trades is not None and raw_trades < closed_trades:
            raise ValueError("rawTradeCount cannot be below closed trades")
        rho = _finite(evidence.get("autocorrelationLag1"), "autocorrelationLag1")
        if rho < -1 or rho > 1:
            raise ValueError("autocorrelationLag1 must be in [-1, 1]")
        effective = _finite(evidence.get("effectiveSamples"), "effectiveSamples")
        if effective <= 0:
            raise ValueError("effectiveSamples must be positive")
        conservative_max = (
            raw_observations * (1.0 - abs(rho)) / max(1e-12, 1.0 + abs(rho))
        )
        if effective > conservative_max + 1e-9:
            raise ValueError("effectiveSamples exceeds autocorrelation-adjusted maximum")
        if effective < MIN_EFFECTIVE_SAMPLE_COUNT:
            raise ValueError("effectiveSamples is insufficient for formal review")
        reviewed_at = _datetime(evidence.get("reviewedAt"), "reviewedAt")
        if window_end is None:
            raise ValueError("observation window end is required for review timing")
        earliest_review = dt.datetime.combine(
            window_end + DAY,
            dt.time(0, 0, tzinfo=dt.timezone.utc),
        )
        if reviewed_at < earliest_review:
            raise ValueError("effective sample review precedes completed observation window")
        digest = _sha256_digest(evidence.get("evidenceDigest"), "effective sample evidenceDigest")
        expected = effective_sample_review_digest(
            method,
            raw_observations,
            raw_trades,
            rho,
            effective,
            iso_utc(reviewed_at),
        )
        if digest != expected:
            raise ValueError("effective sample evidenceDigest mismatch")
        return {
            "tested": True,
            "method": method,
            "rawObservationCount": raw_observations,
            "rawTradeCount": raw_trades,
            "autocorrelationLag1": rho,
            "effectiveSamples": effective,
            "conservativeEffectiveSamples": conservative_max,
            "reviewedAt": iso_utc(reviewed_at),
            "evidenceDigest": digest,
            "passed": True,
            "reasons": [],
        }
    except (TypeError, ValueError) as error:
        return {
            "tested": False,
            "passed": False,
            "reasons": [str(error)],
        }


def evaluate_forward_review(evidence: Mapping[str, Any] | None) -> dict[str, Any]:
    evidence = {} if evidence is None else evidence
    if not isinstance(evidence, Mapping):
        raise ValueError("forward evidence must be a mapping")

    structural_errors = []
    consistency_errors = []
    window_start = None
    window_end = None
    try:
        window_start = _iso_date(evidence.get("observationWindowStart"), "observationWindowStart")
        window_end = _iso_date(evidence.get("observationWindowEnd"), "observationWindowEnd")
        if window_start > window_end:
            structural_errors.append("observation window start is after end")
    except ValueError as error:
        structural_errors.append(str(error))

    declared_dates = []
    raw_dates = evidence.get("validObservationDates")
    if isinstance(raw_dates, (str, bytes)) or not isinstance(raw_dates, Sequence):
        structural_errors.append("validObservationDates must be a sequence")
    else:
        try:
            declared_dates = [_iso_date(item, "valid observation date") for item in raw_dates]
            if len(set(declared_dates)) != len(declared_dates):
                structural_errors.append("validObservationDates contains duplicate dates")
            if declared_dates != sorted(declared_dates):
                structural_errors.append("validObservationDates must be sorted ascending")
            if window_start is not None and window_end is not None:
                outside = [
                    item.isoformat()
                    for item in declared_dates
                    if item < window_start or item > window_end
                ]
                if outside:
                    structural_errors.append("validObservationDates contains dates outside declared window")
        except ValueError as error:
            structural_errors.append(str(error))

    actual_valid_dates = []
    raw_days = evidence.get("observationDays")
    if isinstance(raw_days, (str, bytes)) or not isinstance(raw_days, Sequence):
        structural_errors.append("observationDays must be a sequence")
    else:
        seen_dates = set()
        ordered_dates = []
        for index, item in enumerate(raw_days):
            if not isinstance(item, Mapping):
                structural_errors.append(f"observation day {index} must be a mapping")
                continue
            try:
                day = _iso_date(item.get("date"), "observation day date")
                if day in seen_dates:
                    structural_errors.append("observationDays contains duplicate dates")
                    continue
                seen_dates.add(day)
                ordered_dates.append(day)
                if window_start is not None and window_end is not None and (
                    day < window_start or day > window_end
                ):
                    structural_errors.append("observationDays contains dates outside declared window")
                complete = _boolean(item.get("complete"), "observation complete")
                fresh = _boolean(item.get("fresh"), "observation fresh")
                reconciled = _boolean(item.get("reconciled"), "observation reconciled")
                digest = _sha256_digest(item.get("evidenceDigest"), "observation day evidenceDigest")
                expected = observation_day_digest(day.isoformat(), complete, fresh, reconciled)
                if digest != expected:
                    structural_errors.append("observation day evidenceDigest mismatch")
                if complete and fresh and reconciled:
                    actual_valid_dates.append(day)
            except (TypeError, ValueError) as error:
                structural_errors.append(str(error))
        if ordered_dates != sorted(ordered_dates):
            structural_errors.append("observationDays must be sorted ascending")

    valid_days = None
    if not structural_errors:
        valid_days = len(actual_valid_dates)
        if declared_dates != actual_valid_dates:
            consistency_errors.append(
                "validObservationDates does not match complete, fresh, reconciled observationDays"
            )
    date_errors = structural_errors + consistency_errors

    closed = None
    if "closedTrades" in evidence:
        try:
            closed = _integer(evidence["closedTrades"], "closedTrades")
        except ValueError:
            closed = None

    effective_present = "effectiveSampleReview" in evidence
    effective = evaluate_effective_sample_review(
        evidence.get("effectiveSampleReview"),
        valid_days=valid_days,
        closed_trades=closed,
        window_end=window_end,
    )
    effective_observed = effective["passed"] if effective_present else None

    def flag(key: str) -> bool | None:
        return evidence.get(key) if isinstance(evidence.get(key), bool) else None

    net = evidence.get("netAfterCostPct")
    try:
        net_value = _finite(net, "netAfterCostPct") if net is not None else None
    except ValueError:
        net_value = None
    reconciliation = evidence.get("reconciliationDifferenceUsdt")
    reconciliation_observed = None
    if reconciliation is not None:
        try:
            reconciliation_observed = abs(_finite(reconciliation, "reconciliationDifferenceUsdt")) <= 1e-9
        except ValueError:
            reconciliation_observed = False
    duplicate_opens = evidence.get("duplicateOpenCount")
    unresolved_orders = evidence.get("unresolvedOrderFailureCount")
    duplicates_observed = None
    if duplicate_opens is not None and unresolved_orders is not None:
        try:
            duplicates_observed = (
                _integer(duplicate_opens, "duplicateOpenCount") == 0
                and _integer(unresolved_orders, "unresolvedOrderFailureCount") == 0
            )
        except ValueError:
            duplicates_observed = False

    labels = {
        "validObservationDays": "有效观察日",
        "closedTrades": "完整平仓笔数",
        "effectiveSampleReview": "有效独立样本复核",
        "netAfterCostPositive": "成本后净收益为正",
        "frozenRiskRespected": "遵守冻结风险预算",
        "reconciliationClean": "无未解释对账差异",
        "noDuplicateOrUnresolvedOrderFailure": "无重复开仓或未处理订单故障",
    }
    valid_days_passed = (
        not date_errors
        and valid_days is not None
        and valid_days >= MIN_FORWARD_VALID_DAYS
    )
    raw = [
        ("validObservationDays", valid_days, ">=", MIN_FORWARD_VALID_DAYS, valid_days_passed),
        ("closedTrades", closed, ">=", MIN_FORWARD_CLOSED_TRADES, closed is not None and closed >= MIN_FORWARD_CLOSED_TRADES),
        ("effectiveSampleReview", effective_observed, "==", True, effective_observed is True),
        ("netAfterCostPositive", net_value, ">", 0.0, net_value is not None and net_value > 0),
        ("frozenRiskRespected", flag("frozenRiskRespected"), "==", True, flag("frozenRiskRespected") is True),
        ("reconciliationClean", reconciliation_observed, "==", True, reconciliation_observed is True),
        (
            "noDuplicateOrUnresolvedOrderFailure",
            duplicates_observed,
            "==",
            True,
            duplicates_observed is True,
        ),
    ]
    criteria = []
    for key, observed, comparator, threshold, passed in raw:
        if key == "validObservationDays" and observed is not None and not valid_days_passed:
            status = "FAIL"
        else:
            status = "UNKNOWN" if observed is None else "PASS" if passed else "FAIL"
        criteria.append(
            {
                "key": key,
                "label": labels[key],
                "observed": observed,
                "comparator": comparator,
                "threshold": threshold,
                "passed": bool(passed),
                "status": status,
                "evidenceIds": [],
            }
        )
    eligible = all(item["passed"] for item in criteria)
    return {
        "criteria": criteria,
        "validDaysThreshold": MIN_FORWARD_VALID_DAYS,
        "closedTradesThreshold": MIN_FORWARD_CLOSED_TRADES,
        "effectiveSampleReviewRequired": True,
        "formalReviewEligible": eligible,
        "formalReviewStatus": "ELIGIBLE_TO_START" if eligible else "NOT_READY",
        "longTermProfitVerified": False,
        "promotion": False,
        "observationValidation": {
            "observationWindowStart": window_start.isoformat() if window_start else None,
            "observationWindowEnd": window_end.isoformat() if window_end else None,
            "declaredValidDatesCount": len(declared_dates),
            "actualCompleteFreshReconciledDays": valid_days,
            "errors": date_errors,
        },
        "effectiveSampleReview": effective,
    }


def evaluate_profitability(
    evidence: Mapping[str, Any] | None,
    *,
    forward_evidence: Mapping[str, Any] | None = None,
    trusted_signers: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    evidence = {} if evidence is None else evidence
    if not isinstance(evidence, Mapping):
        raise ValueError("profit evidence must be a mapping")

    def numeric_metric(key: str) -> float | None:
        value = evidence.get(key)
        if value is None:
            return None
        try:
            return _finite(value, key)
        except ValueError:
            return None

    normal = numeric_metric("normalCostNetPct")
    double = numeric_metric("doubleCostNetPct")
    adjusted = numeric_metric("opportunityCostAdjustedNetPct")
    if adjusted is None and all(key in evidence for key in ("netPnlUsdt", "elapsedDays")):
        try:
            pnl = _finite(evidence["netPnlUsdt"], "netPnlUsdt")
            days = _nonnegative(evidence["elapsedDays"], "elapsedDays")
            adjusted = economic_net_usdt(pnl, elapsed_days=days)
        except ValueError:
            adjusted = None
    drawdown = numeric_metric("maxDrawdownPct")
    factor = numeric_metric("profitFactor")
    if factor is None and "tradeNetPcts" in evidence:
        try:
            factor = profit_factor(evidence["tradeNetPcts"])
        except ValueError:
            factor = None
    sharpe = numeric_metric("annualizedSharpe")
    oos = numeric_metric("outOfSampleNetPct")
    same_risk = numeric_metric("sameRiskExcessPct")

    sensitivity_present = "parameterSensitivity" in evidence
    sensitivity = evaluate_parameter_sensitivity(evidence.get("parameterSensitivity"))
    sensitivity_observed = (
        bool(sensitivity.get("passed"))
        if sensitivity.get("tested")
        else False if sensitivity_present else None
    )
    sensitivity_passed = sensitivity_observed is True

    remove_best = numeric_metric("removeBestStressNetPct")
    if remove_best is None and "stressedTradeReturnsPct" in evidence:
        remove_best = remove_best_stress_net_pct(evidence["stressedTradeReturnsPct"])

    stats_present = "statistics" in evidence
    stats_result = evaluate_statistical_evidence(
        evidence.get("statistics"),
        trusted_signers=trusted_signers,
    )
    stats_observed = (
        stats_result.get("adjustedPValue")
        if stats_result.get("tested")
        else False if stats_present else None
    )
    stats_passed = bool(stats_result.get("tested") and stats_result.get("passed"))

    fusion = evaluate_fusion_filter(evidence.get("fusion")) if "fusion" in evidence else {
        "applicable": None,
        "passed": False,
        "reasons": ["fusion evidence missing"],
    }
    fusion_observed = fusion["passed"] if fusion.get("applicable") is not None else None
    fusion_passed = fusion["passed"]

    def criterion(
        key: str,
        label: str,
        observed: Any,
        comparator: str,
        threshold: Any,
        passed: bool,
    ) -> dict[str, Any]:
        status = "UNKNOWN" if observed is None else "PASS" if passed else "FAIL"
        return {
            "key": key,
            "label": label,
            "comparator": comparator,
            "threshold": threshold,
            "observed": observed,
            "status": status,
            "passed": bool(passed),
            "evidenceIds": [],
        }

    criteria = [
        criterion("normalCostNetPct", "正常成本后净收益", normal, ">", 0.0, normal is not None and normal > 0),
        criterion("doubleCostNetPct", "双倍成本后净收益", double, ">", 0.0, double is not None and double > 0),
        criterion(
            "opportunityCostAdjustedNetPct",
            "扣除 5% 年化资本机会成本后净收益",
            adjusted,
            ">",
            0.0,
            adjusted is not None and adjusted > 0,
        ),
        criterion(
            "maxDrawdownPct",
            "基准情景最大回撤",
            drawdown,
            "<=",
            MAX_DRAWDOWN_PCT,
            drawdown is not None and drawdown <= MAX_DRAWDOWN_PCT,
        ),
        criterion(
            "profitFactor",
            "盈利因子 Profit Factor",
            factor,
            ">=",
            MIN_PROFIT_FACTOR,
            factor is not None and (math.isinf(factor) or factor >= MIN_PROFIT_FACTOR),
        ),
        criterion(
            "annualizedSharpe",
            "年化 Sharpe",
            sharpe,
            ">=",
            MIN_ANNUALIZED_SHARPE,
            sharpe is not None and sharpe >= MIN_ANNUALIZED_SHARPE,
        ),
        criterion("outOfSampleNetPct", "样本外成本后净收益", oos, ">", 0.0, oos is not None and oos > 0),
        criterion("sameRiskExcessPct", "同风险基准超额", same_risk, ">", 0.0, same_risk is not None and same_risk > 0),
        criterion(
            "parameterSensitivity",
            "相邻合理参数区间经济价值",
            sensitivity_observed,
            "==",
            True,
            sensitivity_passed,
        ),
        criterion(
            "removeBestStressNetPct",
            "剔除最佳交易后压力净收益",
            remove_best,
            ">",
            0.0,
            remove_best is not None and remove_best > 0,
        ),
        criterion(
            "autocorrelationAdjustedSignificance",
            "自相关与多重筛选校正后显著",
            stats_observed,
            "<=",
            STATISTICAL_ALPHA,
            stats_passed,
        ),
        criterion(
            "fusionValidation",
            "适用的原三期融合筛选",
            fusion_observed,
            "==",
            True,
            fusion_passed,
        ),
    ]
    historical_passed = all(item["passed"] for item in criteria)
    forward = evaluate_forward_review(forward_evidence)
    formal_review = historical_passed and forward["formalReviewEligible"]
    return {
        "thresholds": {
            "budgetUsdt": SHADOW_BUDGET_USDT,
            "opportunityCostRatePct": OPPORTUNITY_COST_RATE_PCT,
            "normalCostNetPct": {"comparator": ">", "value": 0.0},
            "doubleCostNetPct": {"comparator": ">", "value": 0.0},
            "opportunityCostAdjustedNetPct": {"comparator": ">", "value": 0.0},
            "maxDrawdownPct": {"comparator": "<=", "value": MAX_DRAWDOWN_PCT},
            "profitFactor": {"comparator": ">=", "value": MIN_PROFIT_FACTOR},
            "annualizedSharpe": {"comparator": ">=", "value": MIN_ANNUALIZED_SHARPE},
            "outOfSampleNetPct": {"comparator": ">", "value": 0.0},
            "sameRiskExcessPct": {"comparator": ">", "value": 0.0},
            "parameterSensitivity": {"comparator": "==", "value": True},
            "removeBestStressNetPct": {"comparator": ">", "value": 0.0},
            "statisticalAlpha": {"comparator": "<=", "value": STATISTICAL_ALPHA},
            "fusionPhasesPositive": MIN_FUSION_PHASES,
            "fusionMinTotalClosed": MIN_FUSION_TOTAL_CLOSED,
            "fusionMinLastPhaseClosed": MIN_FUSION_LAST_PHASE_CLOSED,
            "validObservationDays": {"comparator": ">=", "value": MIN_FORWARD_VALID_DAYS},
            "closedTrades": {"comparator": ">=", "value": MIN_FORWARD_CLOSED_TRADES},
        },
        "historicalGate": {"criteria": criteria, "passed": historical_passed},
        "forwardReviewGate": forward,
        "formalReviewEligible": formal_review,
        "formalReviewStatus": "ELIGIBLE_TO_START" if formal_review else "NOT_READY",
        "longTermProfitVerified": False,
        "promotion": False,
        "details": {
            "parameterSensitivity": sensitivity,
            "statistics": stats_result,
            "fusion": fusion,
        },
    }


def evaluate_separate_acceptance(
    engineering: Mapping[str, Any] | None,
    profit: Mapping[str, Any] | None,
    *,
    production_verified: bool = False,
) -> dict[str, Any]:
    engineering_checks = (
        "server",
        "marketData",
        "signal",
        "simulationExecution",
        "ledger",
        "riskControl",
        "restartRecovery",
        "researchBudget",
    )
    profit_checks = (
        "independentNetReturn",
        "fullCosts",
        "capitalCost",
        "drawdown",
        "concentration",
        "executionDeviation",
        "statistics",
        "adversarialAudit",
    )

    def verdict(source: Mapping[str, Any] | None, keys: Sequence[str]) -> dict[str, Any]:
        source = {} if source is None else source
        checks = []
        for key in keys:
            value = source.get(key)
            if isinstance(value, bool):
                status = "PASS" if value else "FAIL"
                passed = value
            elif isinstance(value, Mapping) and isinstance(value.get("passed"), bool):
                passed = value["passed"]
                status = "PASS" if passed else ("UNKNOWN" if value.get("status") == "UNKNOWN" else "FAIL")
            else:
                passed = False
                status = "UNKNOWN"
            checks.append({"key": key, "passed": passed, "status": status})
        if any(check["status"] == "FAIL" for check in checks):
            overall = "FAIL"
        elif all(check["status"] == "PASS" for check in checks):
            overall = "PASS"
        else:
            overall = "UNKNOWN"
        return {
            "status": overall,
            "passed": overall == "PASS",
            "checks": checks,
            "evidenceIds": [],
        }

    eng = verdict(engineering, engineering_checks)
    prof = verdict(profit, profit_checks)
    return {
        "engineeringVerdict": eng,
        "profitVerdict": prof,
        "separated": True,
        "productionAccepted": bool(
            production_verified and eng["passed"] and prof["passed"]
        ),
        "longTermProfitVerified": False,
    }


TIER_REQUIREMENTS = {
    "exploration": (
        "reasonableMechanism",
        "verifiableRule",
        "riskControl",
        "ledgerVerified",
    ),
    "validation": (
        "reasonableMechanism",
        "verifiableRule",
        "riskControl",
        "ledgerVerified",
        "basicBacktest",
        "costCheck",
        "riskCheck",
    ),
    "qualified": (
        "reasonableMechanism",
        "verifiableRule",
        "riskControl",
        "ledgerVerified",
        "basicBacktest",
        "costCheck",
        "riskCheck",
        "fullHistoricalValidation",
        "fullForwardValidation",
        "cleanReconciliation",
        "noDuplicateOrOrderFailure",
    ),
}


def candidate_tier_permissions(tier: str) -> dict[str, bool]:
    if tier == "exploration":
        return {
            "shadowSignal": True,
            "exchangeDemoOrder": False,
            "manualApprovalQueue": False,
            "realOrder": False,
        }
    if tier == "validation":
        return {
            "shadowSignal": True,
            "exchangeDemoOrder": True,
            "manualApprovalQueue": False,
            "realOrder": False,
        }
    if tier == "qualified":
        return {
            "shadowSignal": True,
            "exchangeDemoOrder": True,
            "manualApprovalQueue": True,
            "realOrder": False,
        }
    raise ValueError("unknown candidate tier")


def evaluate_candidate_tier(tier: str, evidence: Mapping[str, Any] | None) -> dict[str, Any]:
    if tier not in TIER_REQUIREMENTS:
        raise ValueError("unknown candidate tier")
    evidence = {} if evidence is None else evidence
    if not isinstance(evidence, Mapping):
        raise ValueError("tier evidence must be a mapping")
    missing = []
    valid = True
    for key in TIER_REQUIREMENTS[tier]:
        if not isinstance(evidence.get(key), bool):
            missing.append(key)
            valid = False
        elif evidence[key] is not True:
            missing.append(key)
            valid = False
    permissions = candidate_tier_permissions(tier)
    return {
        "tier": tier,
        "evidenceComplete": valid,
        "decision": "ALLOWED" if valid else "DENIED",
        "allowed": valid,
        "missingEvidence": missing,
        "permissions": permissions,
        "manualApprovalRequiredForLive": True,
        "realTradingAuthorized": False,
        "liveGranted": False,
    }


MODULE_CONSOLIDATION = (
    ("marketResearch", "decisionData"),
    ("factorResearch", "registryAndValidation"),
    ("fusionResearch", "validationComponent"),
    ("candidateStrategies", "lifecycleManagement"),
    ("legacyAccounts", "archivedHistoricalRecords"),
    ("legacy4hPlan", "unifiedDecision"),
    ("oldShadowAccounts", "archivedHistoricalRecords"),
)
MODULE_CONSOLIDATION_KEYS = tuple(key for key, _ in MODULE_CONSOLIDATION)


def evaluate_single_shadow(
    running_accounts: Sequence[Mapping[str, Any]] | None,
    module_consolidation: Sequence[Mapping[str, Any]] | None,
    candidate_allocations: Sequence[Mapping[str, Any]] | None = (),
) -> dict[str, Any]:
    violations = []
    accounts = list(running_accounts or [])
    if len(accounts) != 1:
        violations.append("exactly one running shadow account is required")
    active_shadow = [item for item in accounts if isinstance(item, Mapping) and item.get("environment") == "shadow"]
    if len(active_shadow) != 1:
        violations.append("shadow environment count must equal one")
    if active_shadow:
        account = active_shadow[0]
        try:
            if _finite(account.get("budgetUsdt"), "shadow budget") != SHADOW_BUDGET_USDT:
                violations.append("shadow budget must equal 200 USDT")
        except ValueError:
            violations.append("shadow budget is unknown")
        if account.get("active") is not True:
            violations.append("shadow account must be active")
    modules = list(module_consolidation or [])
    observed = {}
    for item in modules:
        if not isinstance(item, Mapping):
            violations.append("consolidation record must be a mapping")
            continue
        try:
            observed[_text(item.get("module"), "module")] = _text(item.get("destination"), "destination")
        except ValueError:
            violations.append("invalid consolidation record")
    if observed != dict(MODULE_CONSOLIDATION):
        violations.append("module consolidation map mismatch")
    for allocation in candidate_allocations or []:
        if not isinstance(allocation, Mapping):
            violations.append("candidate allocation must be a mapping")
            continue
        try:
            if _nonnegative(allocation.get("capitalUsdt"), "candidate capital") != 0:
                violations.append("candidate cannot receive duplicate capital")
        except ValueError:
            violations.append("candidate capital is unknown")
    return {
        "passed": not violations,
        "runningShadowAccountCount": len(active_shadow),
        "moduleCount": len(observed),
        "violations": violations,
    }


def lifecycle_review_digest(
    period_index: int,
    period_start: Any,
    period_end: Any,
    reviewed_at: Any,
    resources_ok: bool,
    cost_ok: bool,
    research_value_ok: bool,
) -> str:
    return digest_value(
        {
            "periodIndex": int(period_index),
            "periodStart": iso_utc(_datetime(period_start, "periodStart")),
            "periodEnd": iso_utc(_datetime(period_end, "periodEnd")),
            "reviewedAt": iso_utc(_datetime(reviewed_at, "reviewedAt")),
            "resourcesOk": bool(resources_ok),
            "costOk": bool(cost_ok),
            "researchValueOk": bool(research_value_ok),
        }
    )


def evaluate_lifecycle(state: Mapping[str, Any]) -> dict[str, Any]:
    if not isinstance(state, Mapping):
        raise ValueError("lifecycle state must be a mapping")
    start = _datetime(state.get("periodStart"), "periodStart")
    as_of = _datetime(state.get("asOf"), "asOf")
    if as_of < start:
        raise ValueError("asOf must not precede periodStart")
    renewals = _integer(state.get("renewalCount", 0), "renewalCount")
    maximum = _integer(
        state.get("maxRenewals", DEFAULT_MAX_RENEWALS),
        "maxRenewals",
    )
    interval_days = _integer(
        state.get("reviewIntervalDays", LIFECYCLE_REVIEW_DAYS),
        "reviewIntervalDays",
        1,
    )
    interval = dt.timedelta(days=interval_days)
    elapsed_seconds = (as_of - start).total_seconds()
    due_boundaries = int(elapsed_seconds // interval.total_seconds())
    due_periods = [
        {
            "periodIndex": index,
            "periodStart": start + index * interval,
            "periodEnd": start + (index + 1) * interval,
        }
        for index in range(due_boundaries)
    ]
    raw_reviews = state.get("reviews", ())
    if isinstance(raw_reviews, (str, bytes)) or not isinstance(raw_reviews, Sequence):
        raise ValueError("reviews must be a sequence of completed review receipts")
    receipts = {}
    receipt_errors = []
    for raw in raw_reviews:
        if not isinstance(raw, Mapping):
            receipt_errors.append("review receipt must be a mapping")
            continue
        try:
            period_index = _integer(raw.get("periodIndex"), "periodIndex")
            period_start = _datetime(raw.get("periodStart"), "review periodStart")
            period_end = _datetime(raw.get("periodEnd"), "review periodEnd")
            reviewed_at = _datetime(raw.get("reviewedAt"), "reviewedAt")
            resources_ok = _boolean(raw.get("resourcesOk"), "resourcesOk")
            cost_ok = _boolean(raw.get("costOk"), "costOk")
            research_value_ok = _boolean(raw.get("researchValueOk"), "researchValueOk")
            evidence_digest = _sha256_digest(raw.get("evidenceDigest"), "review evidenceDigest")
            if period_index in receipts:
                raise ValueError("duplicate review receipt for period")
            if period_index >= due_boundaries:
                raise ValueError("review receipt is for a future or non-due period")
            expected_period = due_periods[period_index]
            if period_start != expected_period["periodStart"] or period_end != expected_period["periodEnd"]:
                raise ValueError("review receipt period bounds mismatch")
            if reviewed_at < period_end or reviewed_at > as_of:
                raise ValueError("review receipt must be completed after period end and by asOf")
            expected_digest = lifecycle_review_digest(
                period_index,
                period_start,
                period_end,
                reviewed_at,
                resources_ok,
                cost_ok,
                research_value_ok,
            )
            if evidence_digest != expected_digest:
                raise ValueError("review receipt evidenceDigest mismatch")
            receipts[period_index] = {
                "periodIndex": period_index,
                "periodStart": iso_utc(period_start),
                "periodEnd": iso_utc(period_end),
                "reviewedAt": iso_utc(reviewed_at),
                "resourcesOk": resources_ok,
                "costOk": cost_ok,
                "researchValueOk": research_value_ok,
                "evidenceDigest": evidence_digest,
            }
        except ValueError as error:
            receipt_errors.append(str(error))

    missing_periods = [index for index in range(due_boundaries) if index not in receipts]
    review_present = not receipt_errors and not missing_periods
    decision = "CONTINUE"
    reasons = []
    renewal_count_after = renewals
    if due_boundaries == 0:
        next_review_at = start + interval
        reasons.append("current review period remains active")
    elif receipt_errors:
        decision = "PAUSE"
        next_review_at = min(
            (period["periodEnd"] for index, period in enumerate(due_periods) if index in missing_periods),
            default=due_periods[-1]["periodEnd"],
        )
        reasons.extend(receipt_errors)
    elif missing_periods:
        decision = "PAUSE"
        next_review_at = due_periods[missing_periods[0]]["periodEnd"]
        reasons.append(
            "missing completed 90-day review receipt for periods "
            + ",".join(str(index) for index in missing_periods)
        )
    else:
        failed_period = next(
            (
                receipt
                for receipt in (receipts[index] for index in range(due_boundaries))
                if not (
                    receipt["resourcesOk"]
                    and receipt["costOk"]
                    and receipt["researchValueOk"]
                )
            ),
            None,
        )
        if failed_period is not None:
            decision = "STOP"
            next_review_at = due_periods[failed_period["periodIndex"]]["periodEnd"]
            if not failed_period["resourcesOk"]:
                reasons.append("resources")
            if not failed_period["costOk"]:
                reasons.append("cost")
            if not failed_period["researchValueOk"]:
                reasons.append("researchValue")
        elif renewals > due_boundaries:
            decision = "PAUSE"
            next_review_at = due_periods[-1]["periodEnd"]
            reasons.append("renewalCount exceeds all due review periods")
        elif due_boundaries > maximum:
            decision = "STOP"
            next_review_at = start + (maximum + 1) * interval
            reasons.append("renewal cap reached before all due periods are covered")
        elif renewals == due_boundaries:
            decision = "CONTINUE"
            renewal_count_after = renewals
            next_review_at = start + (renewals + 1) * interval
            reasons.append("all due 90-day reviews completed and current period remains active")
        else:
            decision = "RENEW"
            renewal_count_after = due_boundaries
            next_review_at = start + (due_boundaries + 1) * interval
            reasons.append("advanced through all due 90-day review intervals")
    legacy_reached = as_of >= dt.datetime(2027, 6, 13, tzinfo=dt.timezone.utc)
    return {
        "decision": decision,
        "renewed": decision == "RENEW",
        "reviewDue": due_boundaries > renewals,
        "reviewPresent": review_present,
        "reviewResults": {
            "completed": sorted(receipts),
            "missing": missing_periods,
            "errors": receipt_errors,
        },
        "duePeriodCount": due_boundaries,
        "duePeriods": [
            {
                "periodIndex": period["periodIndex"],
                "periodStart": iso_utc(period["periodStart"]),
                "periodEnd": iso_utc(period["periodEnd"]),
                "reviewed": period["periodIndex"] in receipts,
            }
            for period in due_periods
        ],
        "overduePeriods": missing_periods,
        "renewalCountBefore": renewals,
        "renewalCountAfter": renewal_count_after,
        "maxRenewals": maximum,
        "nextReviewAt": iso_utc(next_review_at),
        "legacyDeadlineReached": legacy_reached,
        "legacyAffectsV12": False,
        "reasons": reasons,
    }


def scheduler_policy() -> dict[str, Any]:
    return {
        "heavyConcurrency": HEAVY_CONCURRENCY,
        "limits": dict(RESOURCE_LIMITS),
        "timeoutsSeconds": {
            "required": True,
            "maximum": SCHEDULER_DEFAULTS["maxTimeoutSeconds"],
        },
        "checkpointRequired": True,
        "dedupeRequired": True,
        "rateLimitRequired": True,
        "rateLimitPerMinute": SCHEDULER_DEFAULTS["rateLimitPerMinute"],
        "lowPriorityPause": True,
        "lowPriorityRanks": list(SCHEDULER_DEFAULTS["lowPriorityRanks"]),
    }


def evaluate_schedule(job: Mapping[str, Any], context: Mapping[str, Any] | None = None) -> dict[str, Any]:
    if not isinstance(job, Mapping):
        raise ValueError("job must be a mapping")
    context = {} if context is None else context
    if not isinstance(context, Mapping):
        raise ValueError("context must be a mapping")
    priority = _text(job.get("priority"), "priority")
    if priority not in PRIORITY_RANKS:
        return {"allowed": False, "priorityRank": None, "reason": "unknown priority"}
    rank = PRIORITY_RANKS[priority]
    try:
        timeout = _integer(job.get("timeoutSeconds"), "timeoutSeconds", 1)
    except ValueError:
        return {"allowed": False, "priorityRank": rank, "reason": "timeout required"}
    if timeout > SCHEDULER_DEFAULTS["maxTimeoutSeconds"]:
        return {"allowed": False, "priorityRank": rank, "reason": "timeout exceeds maximum"}
    fingerprint = _text(job.get("fingerprint"), "fingerprint")
    completed = set(context.get("completedFingerprints") or ())
    if fingerprint in completed:
        return {"allowed": False, "priorityRank": rank, "reason": "duplicate fingerprint"}
    starts = _integer(context.get("recentStarts", 0), "recentStarts")
    if starts >= SCHEDULER_DEFAULTS["rateLimitPerMinute"]:
        return {"allowed": False, "priorityRank": rank, "reason": "api rate limit reached"}
    free_disk = _nonnegative(context.get("freeDiskBytes", RESOURCE_LIMITS["minFreeDiskBytes"]), "freeDiskBytes")
    if free_disk < SCHEDULER_DEFAULTS["emergencyFreeDiskBytes"]:
        return {"allowed": False, "priorityRank": rank, "reason": "emergency disk reserve reached"}
    cpu = _nonnegative(context.get("cpuUtilizationPct", 0), "cpuUtilizationPct")
    memory = _nonnegative(context.get("memoryUtilizationPct", 0), "memoryUtilizationPct")
    available_memory = _nonnegative(
        context.get("availableMemoryMb", RESOURCE_LIMITS["memoryMb"]),
        "availableMemoryMb",
    )
    pressure = (
        cpu >= SCHEDULER_DEFAULTS["maxCpuUtilizationPct"]
        or memory >= SCHEDULER_DEFAULTS["maxMemoryUtilizationPct"]
        or free_disk < SCHEDULER_DEFAULTS["minFreeDiskBytes"]
        or available_memory < SCHEDULER_DEFAULTS["minAvailableMemoryMb"]
    )
    if pressure and rank in SCHEDULER_DEFAULTS["lowPriorityRanks"]:
        return {"allowed": False, "priorityRank": rank, "reason": "low priority paused under resource pressure"}
    heavy = bool(job.get("heavy"))
    active_heavy = _integer(context.get("activeHeavy", 0), "activeHeavy")
    if heavy and active_heavy >= HEAVY_CONCURRENCY:
        return {"allowed": False, "priorityRank": rank, "reason": "heavy concurrency limit reached"}
    if rank >= 3:
        checkpoint = job.get("checkpoint")
        if not isinstance(checkpoint, Mapping) or checkpoint.get("valid") is not True:
            return {"allowed": False, "priorityRank": rank, "reason": "valid checkpoint required"}
    return {"allowed": True, "priorityRank": rank, "reason": "scheduled"}


def deterministic_fallback() -> dict[str, Any]:
    return {
        "aiRequiredForRules": False,
        "rulesContinue": True,
        "riskEngineContinues": True,
        "fallbackAction": "规则计算、风控和账本保护继续运行，仅停用 AI 解释",
        "passed": True,
    }


def _find_forbidden_proposal_content(value: Any) -> str | None:
    if isinstance(value, Mapping):
        for key, item in value.items():
            if isinstance(key, str) and key in AI_FORBIDDEN_PROPOSAL_KEYS:
                return f"forbidden proposal key: {key}"
            nested = _find_forbidden_proposal_content(item)
            if nested:
                return nested
    elif isinstance(value, (list, tuple)):
        for item in value:
            nested = _find_forbidden_proposal_content(item)
            if nested:
                return nested
    elif isinstance(value, str):
        lower = value.lower()
        for token in AI_FORBIDDEN_PROPOSAL_TEXT:
            if token.lower() in lower:
                return f"forbidden proposal content: {token}"
    return None


def evaluate_ai_action(
    action: str,
    proposal: Mapping[str, Any] | str | None = None,
    *,
    ai_available: bool = True,
) -> dict[str, Any]:
    action = _text(action, "action")
    allowed_keys = {key for key, _ in AI_ALLOWED_ACTIONS}
    prohibited_keys = {key for key, _ in AI_PROHIBITED_ACTIONS}
    fallback = deterministic_fallback()
    if not _boolean(ai_available, "ai_available"):
        return {
            "action": action,
            "allowed": False,
            "reason": "ai unavailable, deterministic fallback active",
            "deterministicFallback": fallback,
            "requiresHumanReview": action == "recommendCandidate",
        }
    if action in prohibited_keys or action not in allowed_keys:
        return {
            "action": action,
            "allowed": False,
            "reason": "action is prohibited outside isolated research",
            "deterministicFallback": fallback,
            "requiresHumanReview": False,
        }
    forbidden = _find_forbidden_proposal_content(proposal)
    if forbidden:
        return {
            "action": action,
            "allowed": False,
            "reason": forbidden,
            "deterministicFallback": fallback,
            "requiresHumanReview": False,
        }
    if action == "generateRestrictedFormula" and not (
        isinstance(proposal, Mapping) and proposal.get("restricted") is True
    ):
        return {
            "action": action,
            "allowed": False,
            "reason": "restricted formula declaration required",
            "deterministicFallback": fallback,
            "requiresHumanReview": False,
        }
    return {
        "action": action,
        "allowed": True,
        "reason": "allowed isolated research action",
        "deterministicFallback": fallback,
        "requiresHumanReview": action == "recommendCandidate",
    }


FAULT_METADATA = {
    key: {
        "label": label,
        "requiredActions": list(actions),
    }
    for key, label, actions, policy in FAULT_CASES
}
DRAWDOWN_REDUCE_PCT = 5.0
DRAWDOWN_PROTECT_PCT = 8.0
MAX_RECONNECT_DELAY_SECONDS = 240
MAX_BACKUP_RETRY_DELAY_SECONDS = 600


def _derive_fault_new_risk_policy(
    new_risk_allowed: bool,
    actions: Sequence[str],
) -> str:
    action_set = set(actions)
    if new_risk_allowed:
        if "runDeterministicRules" in action_set:
            return "deterministic_rules_only"
        if "resumeAuthorized" in action_set:
            return "resume_after_reconcile_and_authorization"
        return "allow_per_validated_rules"
    if "enterProtectionState" in action_set:
        return "protection"
    if "queryFinalOrderState" in action_set:
        return "pause_until_confirmed"
    if "reconcileAccount" in action_set:
        return "pause_until_reconciled_and_authorized"
    if "reconcileLedger" in action_set:
        return "pause_until_reconciled"
    if (
        "resumeResearch" in action_set
        or "pauseResearch" in action_set
        or "loadLastCheckpoint" in action_set
    ):
        return "research_only"
    if "blockNewRisk" in action_set or "pauseNewRisk" in action_set:
        return "pause_new_risk"
    return "pause"


def evaluate_fault_recovery(
    case_key: str,
    state: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    key = _text(case_key, "fault key")
    if key not in FAULT_METADATA:
        raise ValueError("unknown fault case")
    state = {} if state is None else state
    if not isinstance(state, Mapping):
        raise ValueError("fault state must be a mapping")
    metadata = FAULT_METADATA[key]
    actions: list[str] = []
    new_risk_allowed = False
    reduce_risk_allowed = True
    fail_closed = True
    details: dict[str, Any] = {}

    if key == "marketDisconnect":
        connected = state.get("connected")
        quote_fresh = state.get("quoteFresh")
        attempts = _integer(state.get("reconnectAttempts", 0), "reconnectAttempts")
        disconnected = connected is not True or quote_fresh is not True
        delay = min(
            MAX_RECONNECT_DELAY_SECONDS,
            15 * (2 ** min(attempts, 5)),
        )
        if disconnected:
            actions = ["scheduleBackoffReconnect", "pauseExpiredMarketEntries"]
            details = {
                "disconnected": True,
                "reconnectAttempts": attempts,
                "retryDelaySeconds": delay,
                "quoteFreshnessRequired": True,
            }
        else:
            actions = ["continueFreshMarketAccess"]
            new_risk_allowed = True
            details = {
                "disconnected": False,
                "reconnectAttempts": attempts,
                "retryDelaySeconds": 0,
                "quoteFreshnessRequired": True,
            }
    elif key == "missingCandles":
        gaps = _integer(state.get("gapCount", 1), "gapCount")
        missing = gaps > 0
        if missing:
            actions = ["recordGap", "forbidSyntheticTrades", "pauseDependentSignals"]
            details = {"gapCount": gaps, "syntheticTradesCreated": 0}
        else:
            actions = ["continueCompleteSeries"]
            new_risk_allowed = True
            details = {"gapCount": 0, "syntheticTradesCreated": 0}
    elif key == "orderTimeout":
        timeout = state.get("timedOut", True)
        lookup = state.get("lookupResult")
        final_known = isinstance(lookup, str) and lookup in {"FILLED", "CANCELLED", "REJECTED"}
        if timeout is False:
            actions = ["continueConfirmedOrderState"]
            new_risk_allowed = True
            details = {
                "lookupRequired": False,
                "lookupResult": lookup,
                "duplicateSubmissionAllowed": False,
            }
        elif final_known:
            actions = ["queryFinalOrderState", "reconcileOrderOutcome"]
            details = {
                "lookupRequired": False,
                "lookupResult": lookup,
                "duplicateSubmissionAllowed": False,
            }
        else:
            actions = ["queryFinalOrderState", "forbidBlindRetry"]
            details = {
                "lookupRequired": True,
                "lookupResult": lookup,
                "duplicateSubmissionAllowed": False,
            }
    elif key == "leverageMismatch":
        expected = state.get("expectedLeverage")
        actual = state.get("actualLeverage")
        mismatch = expected is None or actual is None or expected != actual
        if mismatch:
            actions = ["blockNewRisk", "preserveReduceOnly"]
            details = {
                "expectedLeverage": expected,
                "actualLeverage": actual,
                "mismatch": True,
            }
        else:
            actions = ["continueVerifiedLeverage"]
            new_risk_allowed = True
            details = {
                "expectedLeverage": expected,
                "actualLeverage": actual,
                "mismatch": False,
            }
    elif key == "positionMismatch":
        local_position = state.get("localPosition")
        actual_position = state.get("actualPosition")
        known = local_position is not None and actual_position is not None
        matched = known and local_position == actual_position
        if matched:
            actions = ["continueReconciledPosition"]
            new_risk_allowed = True
        else:
            actions = ["pauseNewRisk", "reconcileLedger"]
            details = {"positionKnown": known}
        details.update(
            {
                "localPosition": local_position,
                "actualPosition": actual_position,
                "matched": matched,
            }
        )
    elif key == "aiUnavailable":
        deterministic_healthy = state.get("deterministicRulesHealthy")
        if deterministic_healthy is True:
            actions = ["disableAi", "runDeterministicRules", "keepRiskActive"]
            new_risk_allowed = True
            details = {
                "aiAvailable": False,
                "deterministicRulesHealthy": True,
                "riskEngineContinues": True,
            }
        else:
            actions = ["disableAi", "pauseNewRisk", "manualReview"]
            details = {
                "aiAvailable": False,
                "deterministicRulesHealthy": deterministic_healthy,
                "riskEngineContinues": False,
            }
    elif key == "researchCrash":
        checkpoint = state.get("checkpoint")
        current_fingerprint = state.get("currentMarketFingerprint")
        valid_checkpoint = (
            isinstance(checkpoint, Mapping)
            and checkpoint.get("valid") is True
            and isinstance(checkpoint.get("progress"), int)
            and checkpoint.get("progress", -1) >= 0
            and bool(checkpoint.get("marketFingerprint"))
            and checkpoint.get("marketFingerprint") == current_fingerprint
        )
        if valid_checkpoint:
            actions = ["loadLastCheckpoint", "verifyMarketFingerprint", "resumeResearch"]
            details = {
                "resumeFromProgress": checkpoint["progress"],
                "checkpointValid": True,
                "corruptCheckpointRejected": True,
            }
        else:
            actions = ["rejectCorruptCheckpoint", "pauseResearch", "retryBounded"]
            details = {
                "resumeFromProgress": None,
                "checkpointValid": False,
                "corruptCheckpointRejected": True,
            }
    elif key == "serverRestart":
        ledger_restored = state.get("ledgerRestored")
        account_reconciled = state.get("accountReconciled")
        recovery_authorized = state.get("recoveryAuthorized")
        safe_resume = (
            ledger_restored is True
            and account_reconciled is True
            and recovery_authorized is True
        )
        actions = []
        if ledger_restored is not True:
            actions.append("restoreLedger")
        if account_reconciled is not True:
            actions.append("reconcileAccount")
        if recovery_authorized is not True:
            actions.append("requireRecoveryAuthorization")
        if safe_resume:
            actions.append("resumeAuthorized")
            new_risk_allowed = True
        details = {
            "ledgerRestored": ledger_restored,
            "accountReconciled": account_reconciled,
            "recoveryAuthorized": recovery_authorized,
            "manualReviewRequired": not safe_resume,
        }
    elif key == "backupFailure":
        verified = state.get("backupVerified")
        attempts = _integer(state.get("failedAttempts", 1), "failedAttempts", 1)
        alert_delivered = state.get("alertDelivered")
        if verified is True:
            actions = ["recordBackupSuccess"]
            new_risk_allowed = True
            details = {
                "backupVerified": True,
                "alertRequired": False,
                "alertDelivered": alert_delivered is True,
                "retryDelaySeconds": 0,
            }
        else:
            actions = []
            if alert_delivered is not True:
                actions.append("sendBackupAlert")
            actions.extend(["scheduleBackupRetry", "pauseNewRisk"])
            retry_delay = min(
                MAX_BACKUP_RETRY_DELAY_SECONDS,
                30 * (2 ** min(attempts - 1, 5)),
            )
            details = {
                "backupVerified": False,
                "alertRequired": True,
                "alertDelivered": alert_delivered is True,
                "failedAttempts": attempts,
                "retryDelaySeconds": retry_delay,
            }
    else:
        drawdown = state.get("drawdownPct")
        if drawdown is None:
            actions = ["enterProtectionState", "blockNewRisk", "manualReview"]
            details = {"drawdownPct": None, "riskScale": 0.0, "protectionState": "unknown_protect"}
        else:
            value = _nonnegative(drawdown, "drawdownPct")
            if value >= DRAWDOWN_PROTECT_PCT:
                actions = ["enterProtectionState", "blockNewRisk", "preserveReduceOnly"]
                details = {"drawdownPct": value, "riskScale": 0.0, "protectionState": "protected"}
            elif value >= DRAWDOWN_REDUCE_PCT:
                actions = ["reduceNewRisk", "recomputeBudget"]
                new_risk_allowed = True
                details = {"drawdownPct": value, "riskScale": 0.5, "protectionState": "reduced"}
            else:
                actions = ["continueNormalRisk"]
                new_risk_allowed = True
                details = {"drawdownPct": value, "riskScale": 1.0, "protectionState": "normal"}

    return {
        "key": key,
        "label": metadata["label"],
        "requiredActions": list(actions or metadata["requiredActions"]),
        "newRiskPolicy": _derive_fault_new_risk_policy(
            new_risk_allowed,
            actions,
        ),
        "reduceRiskAllowed": reduce_risk_allowed,
        "failClosed": fail_closed,
        "newRiskAllowed": new_risk_allowed,
        "actionsTaken": list(actions),
        "details": details,
    }


def fault_recovery_cases() -> list[dict[str, Any]]:
    fixtures = {
        "marketDisconnect": {"connected": False, "quoteFresh": False, "reconnectAttempts": 2},
        "missingCandles": {"gapCount": 2},
        "orderTimeout": {"timedOut": True, "lookupResult": "UNKNOWN"},
        "leverageMismatch": {"expectedLeverage": 5, "actualLeverage": 10},
        "positionMismatch": {"localPosition": 0, "actualPosition": None},
        "aiUnavailable": {"deterministicRulesHealthy": True},
        "researchCrash": {
            "checkpoint": {
                "valid": True,
                "progress": 42,
                "marketFingerprint": "sha256:fixture-market-v1",
            },
            "currentMarketFingerprint": "sha256:fixture-market-v1",
        },
        "serverRestart": {
            "ledgerRestored": True,
            "accountReconciled": False,
            "recoveryAuthorized": False,
        },
        "backupFailure": {
            "backupVerified": False,
            "failedAttempts": 2,
            "alertDelivered": False,
        },
        "drawdownBreach": {"drawdownPct": 9.5},
    }
    return [
        {
            **evaluate_fault_recovery(case_key, fixtures[case_key]),
            "fixtureState": fixtures[case_key],
        }
        for case_key, _, _, _ in FAULT_CASES
    ]


def evaluate_release_checklist(records: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    if not isinstance(records, Sequence) or isinstance(records, (str, bytes)):
        raise ValueError("checklist records must be a sequence")
    expected = [key for key, _ in RELEASE_CHECKLIST]
    observed = []
    reasons = []
    for index, item in enumerate(records, 1):
        if not isinstance(item, Mapping):
            reasons.append(f"record {index} is not a mapping")
            continue
        order = item.get("order")
        key = item.get("key")
        completed = item.get("completed")
        server_status = item.get("serverStatus")
        if order != index:
            reasons.append(f"record order mismatch at {index}")
        observed.append(key)
        if not isinstance(completed, bool):
            reasons.append(f"{key} completion is unknown")
        elif not completed:
            reasons.append(f"{key} not completed")
        if server_status != "VERIFIED":
            reasons.append(f"{key} server status is not verified")
    if observed != expected:
        reasons.append("release checklist order mismatch")
    return {
        "ordered": observed == expected,
        "localCompleted": all(isinstance(item, Mapping) and item.get("completed") is True for item in records),
        "serverVerified": all(isinstance(item, Mapping) and item.get("serverStatus") == "VERIFIED" for item in records),
        "allowed": not reasons,
        "reasons": reasons,
    }


def evaluate_rollback(request: Mapping[str, Any] | None) -> dict[str, Any]:
    if request is None or not isinstance(request, Mapping):
        return {
            "allowed": False,
            "reason": "rollback request evidence is missing",
            "restoreOldDatabase": None,
            "preserveNewLedger": False,
        }
    fields = (
        "newFillAfterSnapshot",
        "restoreOldDatabase",
        "preserveNewLedger",
        "schemaCompatible",
        "noActiveWriters",
        "backupVerified",
    )
    flags = {key: request.get(key) for key in fields}
    if any(not isinstance(flags[key], bool) for key in fields):
        return {
            "allowed": False,
            "reason": "rollback evidence is incomplete",
            "restoreOldDatabase": flags["restoreOldDatabase"],
            "preserveNewLedger": flags["preserveNewLedger"],
        }
    if flags["restoreOldDatabase"] and flags["newFillAfterSnapshot"]:
        return {
            "allowed": False,
            "reason": "old database restore after new fill is forbidden",
            "restoreOldDatabase": True,
            "preserveNewLedger": flags["preserveNewLedger"],
        }
    if not flags["backupVerified"]:
        return {
            "allowed": False,
            "reason": "verified backup required",
            "restoreOldDatabase": flags["restoreOldDatabase"],
            "preserveNewLedger": flags["preserveNewLedger"],
        }
    if not flags["noActiveWriters"]:
        return {
            "allowed": False,
            "reason": "active writers must be stopped",
            "restoreOldDatabase": flags["restoreOldDatabase"],
            "preserveNewLedger": flags["preserveNewLedger"],
        }
    if not flags["schemaCompatible"]:
        return {
            "allowed": False,
            "reason": "schema compatibility not proven",
            "restoreOldDatabase": flags["restoreOldDatabase"],
            "preserveNewLedger": flags["preserveNewLedger"],
        }
    if flags["newFillAfterSnapshot"] and not flags["preserveNewLedger"]:
        return {
            "allowed": False,
            "reason": "new ledger must be preserved",
            "restoreOldDatabase": False,
            "preserveNewLedger": False,
        }
    return {
        "allowed": True,
        "reason": "safe rollback preserving verified ledger",
        "restoreOldDatabase": flags["restoreOldDatabase"],
        "preserveNewLedger": flags["preserveNewLedger"],
    }


def evaluate_final_acceptance(
    matrix: Sequence[Mapping[str, Any]] | Mapping[str, Any],
    *,
    verified_server_evidence: Sequence[str] = (),
) -> dict[str, Any]:
    rows = matrix.get("matrix") if isinstance(matrix, Mapping) else matrix
    if not isinstance(rows, Sequence) or isinstance(rows, (str, bytes)):
        raise ValueError("Q70 matrix must be a sequence")
    trusted = set(verified_server_evidence)
    if len(rows) != 30:
        raise ValueError("Q70 matrix must contain exactly 30 rows")
    accepted = 0
    forged = []
    criteria_failures = []
    expected_categories = [("tradingCore", 10), ("profitResearch", 10), ("pagesAndOperations", 10)]
    counters = {key: 0 for key, _ in expected_categories}
    for row in rows:
        if not isinstance(row, Mapping):
            raise ValueError("Q70 row must be a mapping")
        category = row.get("category")
        if category not in counters:
            raise ValueError("Q70 row category invalid")
        counters[category] += 1
        index = row.get("index")
        if index != counters[category]:
            raise ValueError("Q70 row index invalid")
        criteria = row.get("criteria")
        if not isinstance(criteria, Mapping) or set(criteria) != set(Q70_CRITERIA_KEYS):
            raise ValueError("Q70 row criteria keys mismatch")
        row_passed = True
        failed_keys = []
        failed_missing_refs = []
        for key in Q70_CRITERIA_KEYS:
            item = criteria[key]
            if not isinstance(item, Mapping) or not isinstance(item.get("passed"), bool):
                raise ValueError(f"Q70 criterion {key} invalid")
            if not item["passed"]:
                row_passed = False
                failed_keys.append(key)
                if key != "unfinishedDisclosure":
                    evidence_ids = item.get("evidenceIds")
                    missing_ids = item.get("missingEvidenceIds")
                    note = item.get("note")
                    if (
                        not isinstance(evidence_ids, Sequence)
                        or isinstance(evidence_ids, (str, bytes))
                        or not evidence_ids
                    ):
                        criteria_failures.append(f"{row.get('id')}:{key}:missing-evidence-ref")
                    if (
                        not isinstance(missing_ids, Sequence)
                        or isinstance(missing_ids, (str, bytes))
                        or not missing_ids
                        or any(not isinstance(value, str) or not value.strip() for value in missing_ids)
                    ):
                        criteria_failures.append(f"{row.get('id')}:{key}:missing-required-evidence-ref")
                    else:
                        failed_missing_refs.extend(missing_ids)
                    if not isinstance(note, str) or not note.strip():
                        criteria_failures.append(f"{row.get('id')}:{key}:missing-row-specific-note")
                if item.get("status") == "PASS":
                    criteria_failures.append(f"{row.get('id')}:{key}:passed-false-with-PASS")
                continue
            evidence_ids = item.get("evidenceIds")
            if (
                not isinstance(evidence_ids, Sequence)
                or isinstance(evidence_ids, (str, bytes))
                or not evidence_ids
            ):
                criteria_failures.append(f"{row.get('id')}:{key}:missing-evidence")
                row_passed = False
                continue
            kind = item.get("evidenceKind")
            level = item.get("evidenceLevel")
            if kind in {"static_fake_data", "ui_only"}:
                criteria_failures.append(f"{row.get('id')}:{key}:forbidden-{kind}")
                row_passed = False
                continue
            if key == "serverDeploymentEvidence":
                if (
                    kind != "authoritative_server_receipt"
                    or level != "server_verified"
                    or not all(evidence_id in trusted for evidence_id in evidence_ids)
                ):
                    forged.append(f"{row.get('id')}:{key}:forged-or-unverified-server-claim")
                    row_passed = False
                    continue
            elif kind not in EVIDENCE_KIND_LEVELS or EVIDENCE_KIND_LEVELS.get(kind) != level:
                criteria_failures.append(f"{row.get('id')}:{key}:invalid-evidence")
                row_passed = False
                continue
        if len(failed_missing_refs) != len(set(failed_missing_refs)):
            criteria_failures.append(f"{row.get('id')}:duplicate-missing-evidence-refs")
        disclosed_keys = row.get("unfinishedCriteria")
        disclosed_reasons = row.get("unfinished")
        expected_failed = [
            key for key in Q70_CRITERIA_KEYS
            if key != "unfinishedDisclosure" and not criteria[key]["passed"]
        ]
        disclosure_ok = (
            isinstance(disclosed_keys, Sequence)
            and not isinstance(disclosed_keys, (str, bytes))
            and list(disclosed_keys) == expected_failed
            and isinstance(disclosed_reasons, Sequence)
            and not isinstance(disclosed_reasons, (str, bytes))
            and len(disclosed_reasons) == len(expected_failed)
            and all(isinstance(reason, str) and reason.strip() for reason in disclosed_reasons)
            and all(
                criteria[key].get("note") == disclosed_reasons[index]
                for index, key in enumerate(expected_failed)
            )
        )
        if criteria["unfinishedDisclosure"]["passed"] and not disclosure_ok:
            criteria_failures.append(f"{row.get('id')}:unfinished-disclosure-incomplete")
            row_passed = False
        if row_passed:
            accepted += 1
    if any(counters[key] != expected for key, expected in expected_categories):
        raise ValueError("Q70 category counts mismatch")
    return {
        "itemCount": len(rows),
        "criterionCount": len(Q70_CRITERIA_KEYS),
        "acceptedRows": accepted,
        "allRowsAccepted": accepted == 30,
        "forgedClaims": forged,
        "criteriaFailures": criteria_failures,
        "valid": not forged and not criteria_failures,
    }


def archive_manifest(files: Mapping[str, str | bytes]) -> dict[str, Any]:
    if not isinstance(files, Mapping) or not files:
        raise ValueError("archive files must be non-empty")
    hashes = {}
    for path, content in files.items():
        normalized = _text(path, "archive path").replace("\\", "/")
        if normalized.startswith("/") or ".." in normalized.split("/"):
            raise ValueError("archive path must be relative")
        raw = content.encode("utf-8") if isinstance(content, str) else bytes(content)
        hashes[normalized] = hashlib.sha256(raw).hexdigest()
    return {
        "algorithm": "sha256",
        "fileCount": len(hashes),
        "files": dict(sorted(hashes.items())),
        "manifestSha256": digest_value(dict(sorted(hashes.items()))),
    }


def verify_archive_immutability(
    original: Mapping[str, str | bytes],
    candidate: Mapping[str, str | bytes] | None,
    expected_manifest: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    manifest = archive_manifest(original)
    expected = manifest if expected_manifest is None else expected_manifest
    reasons = []
    if expected != manifest:
        reasons.append("expected archive manifest does not match immutable baseline")
    if candidate is None:
        return {
            "accepted": False,
            "unchanged": False,
            "manifest": manifest,
            "reasons": reasons + ["candidate archive missing"],
        }
    try:
        observed = archive_manifest(candidate)
    except (TypeError, ValueError) as error:
        return {
            "accepted": False,
            "unchanged": False,
            "manifest": manifest,
            "reasons": reasons + [str(error)],
        }
    original_paths = set(manifest["files"])
    candidate_paths = set(observed["files"])
    missing = sorted(original_paths - candidate_paths)
    extra = sorted(candidate_paths - original_paths)
    changed = sorted(
        path
        for path in original_paths & candidate_paths
        if manifest["files"][path] != observed["files"][path]
    )
    if missing:
        reasons.append("archive file missing")
    if extra:
        reasons.append("unexpected archive file")
    if changed:
        reasons.append("archive file changed")
    accepted = not reasons and observed == manifest
    return {
        "accepted": accepted,
        "unchanged": observed == manifest,
        "manifest": manifest,
        "missing": missing,
        "extra": extra,
        "changed": changed,
        "reasons": reasons,
    }


Q70_ROW_DETAILS = {
    "TC-01": {
        "evidence": ("EV-Q60-FIXTURE", "EV-Q64-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "统一影子已实现，但OKX模拟与统一200 USDT账户预算尚未接通",
            "仅有离线双预算夹具，缺少OKX模拟真实成交、费用和差异样本",
            "Q60预算夹具自动验证通过，缺少真实模拟订单端到端联调测试",
            "交易工作台展示统一影子，缺少影子、模拟、实盘单入口切换",
            "未验证断线、超时、持仓不符时同一200 USDT预算的恢复",
            "缺少服务器当前模拟账户余额、挂单、成交与独立账本回执",
        ),
    },
    "TC-02": {
        "evidence": ("EV-Q60-FIXTURE", "EV-Q59-HIST"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "四市场在影子中已建模，XAU/QQQ/SPY真实永续现场配置未回执",
            "已使用标注缓存行情，缺少四产品最新交易所合约规格快照",
            "历史模型测试覆盖四产品，缺少四市场实时行情与下单链路测试",
            "图表可展示四产品，缺少统一验收页确认四市场完整配置",
            "缺少单市场停牌、缺档或规格变化时的组合阻断验证",
            "缺少服务器四市场合约状态、数据新鲜度和交易参数回执",
        ),
    },
    "TC-03": {
        "evidence": ("EV-Q59-HIST", "EV-Q61-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "4H主信号和15m/1H/1D/1W确认存在，实盘执行未验证跨周期门控",
            "已有历史K线标注，缺少真实多周期并发信号样本",
            "离线回放验证多周期，缺少实时多周期信号自动化测试",
            "图表提供周期切换，缺少多周期确认结果与拒绝原因的完整入口",
            "缺少某周期缺档、迟到时冻结该周期并保护组合的异常测试",
            "缺少服务器当前多周期信号快照、时间戳和冻结预算回执",
        ),
    },
    "TC-04": {
        "evidence": ("EV-Q63-FIXTURE", "EV-Q60-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "OKX模拟后端支持双向持仓，统一影子仍按单品种单仓位建模",
            "双向历史对照仅有离线夹具，缺少真实对冲成交样本",
            "后端单元测试覆盖模拟对冲，缺少统一影子双向持仓自动化回归",
            "策略页可查看模拟持仓，缺少影子与模拟双向同屏对账入口",
            "缺少反向待成交、单边成交和净仓为零异常的保护验收",
            "缺少服务器当前多空持仓、挂单和双向杠杆回执",
        ),
    },
    "TC-05": {
        "evidence": ("EV-Q63-FIXTURE", "EV-Q59-HIST"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "启动和开仓前杠杆检查存在，恢复后与配置变化场景尚未完整验证",
            "杠杆一致性缓存与夹具已标注，缺少真实账户配置变化样本",
            "网关与策略服务测试存在，缺少多实例恢复端到端测试",
            "模拟页提供杠杆字段，缺少各实例实际杠杆一致性的集中展示",
            "缺少恢复后杠杆变化、双向差异和外部修改的保护验收",
            "缺少服务器当前同产品、所有方向与实例的交易所杠杆回执",
        ),
    },
    "TC-06": {
        "evidence": ("EV-Q68-FIXTURE", "EV-Q69-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "客户端订单号和持久委托记录已实现，长期超时重放验证不足",
            "已有冲突订单与重试夹具，缺少真实OKX订单流水样本",
            "网关测试覆盖防重提交，缺少跨重启与交易所分页联调测试",
            "自动化交易页显示订单，缺少按策略ID追溯全部重试的详情入口",
            "缺少延迟可见、404、部分成交等真实超时异常的完整验收",
            "缺少服务器按clientOrderId核对后的订单唯一性回执",
        ),
    },
    "TC-07": {
        "evidence": ("EV-Q60-FIXTURE", "EV-Q68-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "统一影子按ATR、成本和步长定仓，OKX模拟仍缺统一单笔风险检查",
            "离线模型有风险预算夹具，缺少200 USDT真实模拟仓位样本",
            "定仓函数和压力测试存在，缺少模拟执行端到端断言",
            "模拟启动页填写名义金额，缺少风险预算实时预检入口",
            "缺少价格跳变、保证金不足与步长拒绝的实际账户故障测试",
            "缺少服务器逐笔1 USDT和组合4 USDT风险上限回执",
        ),
    },
    "TC-08": {
        "evidence": ("EV-Q59-HIST", "EV-Q68-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "影子实现ATR止损与时间退出，移动止盈和结构失效未接入统一执行",
            "离线多退出对照已标注，缺少真实前向退出样本",
            "多种退出模型有离线测试，缺少模拟订单动态退出回归",
            "图表展示止盈止损计划，缺少实际成交后退出原因和轨迹层",
            "缺少跳空、深度不足与退出失败时的人工减险流程验证",
            "缺少服务器实际退出委托、成交和原因回执",
        ),
    },
    "TC-09": {
        "evidence": ("EV-Q68-FIXTURE",),
        "statuses": ("MISSING", "PARTIAL", "PARTIAL", "MISSING", "MISSING"),
        "gaps": (
            "一键风险保护仅有离线动作合同，服务端统一执行尚未实现",
            "风险动作夹具已标注，缺少真实账户暂停与平仓样本",
            "未见八个动作在服务端执行后的自动化对账测试",
            "页面没有可操作的一键风险控制入口",
            "缺少部分成功、未知最终状态和重试幂等保护实现",
            "缺少服务器风险动作执行、最终状态和账本对账回执",
        ),
    },
    "TC-10": {
        "evidence": ("EV-Q62-FIXTURE", "EV-Q60-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "收益与账单归因代码存在，真实多空往返与差异自动暂停未验收",
            "已有实际账单解析夹具，缺少当前模拟账户真实账单导出",
            "单元测试覆盖费用与资金费，缺少真实交易所权益对账测试",
            "页面展示收益与归因，缺少差异原因手工处置入口",
            "缺少账本不明、缺页、重复账单等真实异常处理验证",
            "缺少服务器期初/期末权益、现金流和未解释差异回执",
        ),
    },
    "PR-01": {
        "evidence": ("EV-Q61-FIXTURE", "EV-Q63-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "四市场规则和影子决策已实现，统一多因子权重与竞争未接通",
            "历史缓存已标注，缺少统一因子权重的前向验证数据",
            "规则决策模型有离线回放，缺少多因子融合独立样本测试",
            "页面展示四市场理由，缺少统一因子贡献和选择操作面板",
            "缺少因子冲突、数据缺失和权重异常时统一决策回退验证",
            "缺少服务器当前统一决策输入、权重版本与执行迹象回执",
        ),
    },
    "PR-02": {
        "evidence": ("EV-Q61-FIXTURE",),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "方向、波动和触区状态已计算，完整市场状态转换仍以研究展示为主",
            "历史K线仅作开发样本，缺少独立市场状态样本",
            "状态规则有离线回放，缺少样本外状态切换自动化验证",
            "图表和摘要可见趋势状态，缺少历史状态转换与置信度入口",
            "缺少状态震荡、数据缺口和快速切换的异常处理验收",
            "缺少服务器当前四产品状态快照及模型版本回执",
        ),
    },
    "PR-03": {
        "evidence": ("EV-Q61-FIXTURE", "EV-Q63-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "价差、手续费和估算资金费已筛选，盘口冲击与未成交路径未完整纳入",
            "成本后历史样例已标注，缺少真实盘口与成交延迟样本",
            "离线成本压力测试存在，缺少实时深度与费用规则联调",
            "页面展示成本门控，缺少逐候选成本分项和实际偏差入口",
            "缺少点差扩大、深度消失与资金费跳变时自动拒绝验收",
            "缺少服务器当前成本参数、实时价差和模型输出回执",
        ),
    },
    "PR-04": {
        "evidence": ("EV-Q61-FIXTURE", "EV-Q63-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "因子独立贡献只在离线报告逐项展示，未形成统一运行归因链路",
            "大量历史因子结果为开发样本，缺少独立验证样本",
            "Holm等离线检验存在，缺少覆盖筛选次数和数据版本的治理",
            "因子研究页可查看结果，缺少贡献增量与淘汰理由组合入口",
            "缺少数据泄漏、重复试算和多重检验偏差的线上阻断验证",
            "缺少服务器因子版本、筛选预算和贡献输出回执",
        ),
    },
    "PR-05": {
        "evidence": ("EV-Q63-FIXTURE", "EV-Q65-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "候选生命周期和淘汰资料已建模，真实候选注册与自动竞争未接通",
            "历史排名已完成开发筛选，缺少独立前向竞争数据",
            "淘汰规则有离线测试，缺少同风险同成本在线复测",
            "候选页展示排名和失败记录，缺少注册、通过和淘汰流转入口",
            "缺少候选超预算、重复提交和证据过期时自动暂停验证",
            "缺少服务器候选注册表、当前状态和人工审批队列回执",
        ),
    },
    "PR-06": {
        "evidence": ("EV-Q60-FIXTURE", "EV-Q63-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "统一影子与OKX模拟执行分离，二者未绑定同一候选和预算",
            "影子预算为设计值，模拟侧缺少同预算真实执行对照",
            "双预算模型通过离线测试，缺少同信号影子与模拟成交对比测试",
            "页面分别显示影子与模拟，缺少同候选差异对照入口",
            "缺少模拟断线、订单超时或账本差异时桥接失败关闭验证",
            "缺少服务器双方账本、成交、费用和比较差值回执",
        ),
    },
    "PR-07": {
        "evidence": ("EV-Q61-FIXTURE", "EV-Q62-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "影子收益流水可独立复算，实际账户多空、费用和资金费归因未闭环",
            "仅有离线模拟账单夹具，缺少真实逐产品账单",
            "独立复算测试覆盖影子流水，缺少交易所账单全链路回归",
            "收益面板可看分项，缺少按策略版本追溯研究证据的组合入口",
            "缺少无法归属、账单缺页和净额差异时暂停新交易的验证",
            "缺少服务器账户权益与策略归因一致性的回执",
        ),
    },
    "PR-08": {
        "evidence": ("EV-Q65-FIXTURE", "EV-Q62-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "策略失效条件有离线合同，自动监测与到期复核尚未上线",
            "研究缓存含失败记录，缺少持续失败样本的在线跟踪",
            "模型单元测试覆盖失效原因，缺少每日复核与告警联调",
            "候选页展示失效条件，缺少当前失效状态和复核任务入口",
            "缺少数据陈旧、回撤持续和成本恶化时自动失效处置测试",
            "缺少服务器失效检测任务运行和告警回执",
        ),
    },
    "PR-09": {
        "evidence": ("EV-Q61-FIXTURE", "EV-Q62-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "独立样本隔离与完整门槛已建模，真实独立样本前向观察未开始",
            "仅有缓存历史和确定性夹具，无90有效日与20完整平仓真实样本",
            "阈值函数和缺失证据测试存在，缺少实际周期自动累计与冻结日志",
            "页面可展示阈值说明，缺少独立样本资格审核和正式复核入口",
            "缺少数据缺口、重复日期、自相关和多重筛选证据不足的线上处理",
            "缺少服务器有效观察日、完整平仓和正式复核资格回执",
        ),
    },
    "PR-10": {
        "evidence": ("EV-Q67-FIXTURE", "EV-Q66-FIXTURE"),
        "statuses": ("MISSING", "PARTIAL", "PARTIAL", "MISSING", "MISSING"),
        "gaps": (
            "AI自主研究仅有动作隔离模型，没有真实任务执行和受限实验器",
            "只有确定性任务账本脚手架，缺少AI生成或复验的真实实验结果",
            "AI动作边界有离线测试，缺少隔离实验、预算和失败恢复联调",
            "AI研究中心可显示离线说明，缺少真实任务进度和结果归因入口",
            "缺少AI不可用、越权调用和生成公式异常时的生产隔离演练",
            "缺少服务器AI调用量、费用、隔离容器和候选输出回执",
        ),
    },
    "PO-01": {
        "evidence": ("EV-Q59-HIST", "EV-Q60-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "工作台已汇总影子账户和市场，三环境、订单、风控和研究任务未同屏",
            "当前前端只读本地快照，缺少服务器统一状态样本",
            "已有页面和认证路由测试，缺少全量实时聚合及故障状态测试",
            "页面可操作市场图表与影子摘要，缺少统一工作台完整流程入口",
            "缺少部分数据源超时、过期和认证失败时的组合降级验收",
            "缺少服务器登录后各面板实际数据、版本和刷新回执",
        ),
    },
    "PO-02": {
        "evidence": ("EV-Q59-HIST", "EV-Q70-MATRIX"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "量化研究入口与多轮报告存在，统一实时研究队列和生命周期中心不完整",
            "历史研究缓存丰富，缺少当前服务器研究任务快照",
            "各轮离线归档测试存在，缺少真实引用一致性和调度联调",
            "页面可浏览报告与候选，缺少任务启动、暂停和复盘操作入口",
            "缺少任务重复、预算超限、检查点损坏和归档被改的线上处理",
            "缺少服务器当前报告版本、任务状态和队列深度回执",
        ),
    },
    "PO-03": {
        "evidence": ("EV-Q63-FIXTURE", "EV-Q64-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "模拟与实盘页面复用执行组件，仍是分离导航，缺少三环境单入口",
            "仅有演示/测试会话夹具，缺少真实账户三环境并列快照",
            "环境切换和授权状态机有离线测试，缺少统一入口端到端测试",
            "可通过不同菜单操作模拟与实盘，未形成统一自动交易模块",
            "缺少切换环境不误启动、不重复下单和实盘权限拒绝的真实验证",
            "缺少服务器统一入口权限、活动会话和账户隔离回执",
        ),
    },
    "PO-04": {
        "evidence": ("EV-Q62-FIXTURE", "EV-Q60-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "收益摘要和风险说明存在，统一收益风险中心缺风险事件和完整归因",
            "收益样例来自离线夹具，缺少真实账户多周期数据",
            "已有收益计算单元测试，缺少收益中心聚合和组合风险联测",
            "页面分散展示收益与风险，缺少一体化操作与下钻入口",
            "缺少数据源失败、权益未知和差异超限时统一冻结验证",
            "缺少服务器权益、收益率、回撤和风险事件实时回执",
        ),
    },
    "PO-05": {
        "evidence": ("EV-Q67-FIXTURE",),
        "statuses": ("MISSING", "PARTIAL", "PARTIAL", "MISSING", "MISSING"),
        "gaps": (
            "AI进度只展示离线合同状态，没有真实自主研究任务列表和阶段进度",
            "仅定义任务账本夹具，缺少真实任务输入与实验结果",
            "动作边界模型有测试，缺少真实队列、调用预算和失败重试测试",
            "页面未接入可操作AI研究进度、成本与阶段结果",
            "缺少模型不可用、超预算和候选验证失败时任务终止验证",
            "缺少服务器AI任务ID、阶段、调用量和费用回执",
        ),
    },
    "PO-06": {
        "evidence": ("EV-Q65-FIXTURE",),
        "statuses": ("MISSING", "PARTIAL", "PARTIAL", "MISSING", "MISSING"),
        "gaps": (
            "自动经营日报与周报只有确定性合同夹具，尚未接入生产调度",
            "夹具明确标注为测试数据，缺少每日真实账户与交易样本",
            "报告汇总与门槛测试为离线单元测试，缺少北京时间08:00调度测试",
            "页面展示离线样例，缺少真实日报/周报生成记录查看入口",
            "缺少任务崩溃、数据缺失、费用不全和发送失败时恢复验证",
            "缺少服务器定时任务、生成文件、送达状态和失败重试回执",
        ),
    },
    "PO-07": {
        "evidence": ("EV-Q68-FIXTURE",),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "健康监控在离线矩阵中定义信号，生产统一健康中心和告警未上线",
            "仅有旧本地状态快照，缺少实时公开、内部和上游健康样本",
            "健康模型测试覆盖未知和过期，缺少真实探针与采集测试",
            "页面分散显示服务信息，缺少统一健康中心与异常处置入口",
            "缺少公网502、数据库不可用和行情陈旧分开告警的实际演练",
            "缺少服务器真实CPU、内存、磁盘、服务、备份和版本回执",
        ),
    },
    "PO-08": {
        "evidence": ("EV-Q69-FIXTURE", "EV-Q71-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "已有脚本级备份与恢复代码，自动调度、完整性验证和演练闭环不完整",
            "历史备份记录存在，缺少服务器最近一次成功恢复样本",
            "归档不可变性和恢复模型有离线测试，缺少整机备份还原测试",
            "页面缺少备份历史、最近验证时间和一键恢复演练入口",
            "缺少备份失败告警、重试、空间不足与损坏快照处理验收",
            "缺少服务器最近备份哈希、离线副本和恢复耗时回执",
        ),
    },
    "PO-09": {
        "evidence": ("EV-Q66-FIXTURE", "EV-Q65-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "影子容器可重启，但90日复核、资源调度和经营报告等持续任务未运行",
            "仅有本地离线夹具与历史缓存，缺少持续运行数据",
            "故障转移模型有测试，缺少跨重启检查点和长时间调度测试",
            "页面未见统一任务运行状态与暂停/恢复操作入口",
            "缺少断网、重启、资源不足和检查点损坏时自动恢复验证",
            "缺少服务器系统单元、容器重启次数和任务心跳回执",
        ),
    },
    "PO-10": {
        "evidence": ("EV-Q69-SOURCE", "EV-Q69-FIXTURE"),
        "statuses": ("PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL", "PARTIAL"),
        "gaps": (
            "历史发布脚本和哈希存在，当前工作树与服务器镜像缺少可复现发布链",
            "发布记录基于本机工作区与私有镜像，缺少服务器唯一版本证据",
            "发布/回滚顺序与认证后端测试存在，缺少服务器模块发布测试",
            "缺少线上版本、镜像哈希和回滚目标查看入口",
            "缺少发布失败自动回退、双写和新成交后旧库保护的演练",
            "缺少服务器镜像ID、源码清单、报告挂载和回滚演练回执",
        ),
    },
}


def build_q70_matrix_rows() -> list[dict[str, Any]]:
    """Build the offline status matrix with row-specific disclosure evidence."""
    rows = []
    for category, category_label, labels in Q70_ROWS:
        prefix = {
            "tradingCore": "TC",
            "profitResearch": "PR",
            "pagesAndOperations": "PO",
        }[category]
        for index, label in enumerate(labels, 1):
            row_id = f"{prefix}-{index:02d}"
            details = Q70_ROW_DETAILS[row_id]
            supporting = list(details["evidence"])
            statuses = list(details["statuses"])
            gaps = list(details["gaps"])
            if len(statuses) != 5 or len(gaps) != len(Q70_CRITERIA_KEYS) - 1:
                raise ValueError(f"Q70 detail shape mismatch: {row_id}")
            gap_by_key = dict(zip(Q70_CRITERIA_KEYS, gaps))
            local_status_by_key = dict(zip(Q70_CRITERIA_KEYS[:5], statuses))
            criteria = {}
            failed_keys = []
            unfinished = []
            for key in Q70_CRITERIA_KEYS:
                if key == "unfinishedDisclosure":
                    continue
                if key == "serverDeploymentEvidence":
                    status = "UNKNOWN"
                    kind = "missing_server_evidence"
                    level = "unverified"
                    evidence_ids = ["EV-Q70-SERVER"]
                elif key == "operableUiEntry":
                    status = local_status_by_key[key]
                    kind = "deterministic_offline_fixture"
                    level = "offline_fixture"
                    evidence_ids = ["EV-Q70-MATRIX", supporting[0]]
                elif key == "exceptionHandling":
                    status = local_status_by_key[key]
                    kind = "deterministic_offline_fixture"
                    level = "offline_fixture"
                    evidence_ids = list(dict.fromkeys(["EV-Q68-FIXTURE", *supporting[:1]]))
                else:
                    status = local_status_by_key[key]
                    kind = "deterministic_offline_fixture"
                    level = "offline_fixture"
                    evidence_ids = supporting
                missing_ref = f"REQ-{row_id}-{key.upper()}"
                note = gap_by_key[key]
                criteria[key] = {
                    "passed": False,
                    "status": status,
                    "evidenceKind": kind,
                    "evidenceLevel": level,
                    "evidenceIds": list(evidence_ids),
                    "missingEvidenceIds": [missing_ref],
                    "note": note,
                }
                failed_keys.append(key)
                unfinished.append(note)
            disclosure_passed = (
                len(failed_keys) == len(unfinished)
                and all(unfinished)
                and all(
                    criteria[key]["note"] == unfinished[index]
                    for index, key in enumerate(failed_keys)
                )
            )
            criteria["unfinishedDisclosure"] = {
                "passed": disclosure_passed,
                "status": "PASS" if disclosure_passed else "FAIL",
                "evidenceKind": "repository_source_evidence",
                "evidenceLevel": "source_contract",
                "evidenceIds": ["EV-Q70-MATRIX"],
                "note": f"{label}：已逐项列出{len(failed_keys)}项未完成证据与缺失回执",
            }
            rows.append(
                {
                    "id": row_id,
                    "category": category,
                    "categoryLabel": category_label,
                    "index": index,
                    "label": label,
                    "supportingEvidenceIds": supporting,
                    "criteria": criteria,
                    "passedCriteria": sum(item["passed"] for item in criteria.values()),
                    "accepted": False,
                    "unfinishedCriteria": failed_keys,
                    "unfinished": unfinished,
                }
            )
    return rows

