"""Bounded Pydantic input models for the isolated research service.

The request mirrors the legacy read-only research payload so the new service
can be compared against the old /research endpoint field by field. Only fixed
types, explicit upper bounds and closed-bar evidence are accepted; nothing in
this module can express an order, an account or an exchange credential.
"""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
from typing import Any, Literal, Optional

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from . import (
    AI_RESEARCH_STAGE_TYPE,
    AI_RESEARCH_STAGE_VERSIONS,
    ALGORITHM_VERSION,
    LEGACY_TASK_TYPE,
    MARKET_STATE_VERSION,
    SUPPORTED_ALGORITHM_VERSIONS,
    TASK_TYPE,
)

# Item 21 widens the 20A BTC pilot to the four approved markets.
ALLOWED_INST_IDS = ("BTC-USDT-SWAP", "XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP")
ALLOWED_PAIRED_INST_IDS = ("ETH-USDT-SWAP",)
ALLOWED_BARS = ("4H",)

BAR_SECONDS = {"15m": 900, "1H": 3600, "4H": 14400}
EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)

REQUIRED_CANDLES = 300
MAX_ORDER_FLOW_POINTS = 288
MAX_DATA_CHECKS = 32
MAX_PRICE = 1e9
MAX_VOLUME = 1e18
MAX_DETAIL_LENGTH = 512
DATA_CHECK_STATUSES = ("ready", "stale", "unavailable", "unsupported")


def _utc(value: datetime) -> datetime:
    if value.tzinfo is None or value.utcoffset() is None:
        raise ValueError("时间戳必须带时区。")
    return value.astimezone(timezone.utc)


def _iso(value: datetime) -> str:
    return _utc(value).isoformat()


def _utc_microseconds(value: datetime) -> int:
    utc = _utc(value)
    delta = utc - EPOCH
    return (delta.days * 86400 + delta.seconds) * 1_000_000 + delta.microseconds


class Candle(BaseModel):
    """One closed bar. An unclosed bar is rejected instead of silently dropped."""

    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)

    datetime: datetime
    open: float = Field(gt=0, le=MAX_PRICE)
    high: float = Field(gt=0, le=MAX_PRICE)
    low: float = Field(gt=0, le=MAX_PRICE)
    close: float = Field(gt=0, le=MAX_PRICE)
    volume: float = Field(ge=0, le=MAX_VOLUME)
    confirmed: Literal[True]

    @field_validator("datetime")
    @classmethod
    def _require_timezone(cls, value: datetime) -> datetime:
        return _utc(value)

    @model_validator(mode="after")
    def _price_relations(self) -> "Candle":
        if self.high < max(self.open, self.close) or self.low > min(self.open, self.close):
            raise ValueError("K 线最高价不得低于开盘价或收盘价，最低价不得高于开盘价或收盘价。")
        return self

    def to_payload(self) -> dict[str, Any]:
        return {"datetime": _iso(self.datetime), "open": self.open, "high": self.high, "low": self.low,
                "close": self.close, "volume": self.volume, "confirmed": True}


class OrderFlowPoint(BaseModel):
    """One five minute taker bucket. The Java payload carries extra counters."""

    model_config = ConfigDict(extra="ignore", allow_inf_nan=False)

    timestamp: datetime
    buyVolume: float = Field(ge=0, le=MAX_VOLUME)
    sellVolume: float = Field(ge=0, le=MAX_VOLUME)

    @field_validator("timestamp")
    @classmethod
    def _require_timezone(cls, value: datetime) -> datetime:
        return _utc(value)

    def to_payload(self) -> dict[str, Any]:
        return {"timestamp": _iso(self.timestamp), "buyVolume": self.buyVolume, "sellVolume": self.sellVolume}


class OrderFlow(BaseModel):
    """Active taker flow window. Auxiliary evidence never drives execution."""

    model_config = ConfigDict(extra="ignore", allow_inf_nan=False)

    instId: str = Field(min_length=1, max_length=32)
    source: Literal["OKX"]
    marketType: Literal["CONTRACTS"]
    unit: str = Field(min_length=1, max_length=16)
    period: Literal["5m"]
    windowEnd: datetime
    updatedAt: Optional[datetime] = None
    points: list[OrderFlowPoint] = Field(min_length=1, max_length=MAX_ORDER_FLOW_POINTS)

    @field_validator("windowEnd", "updatedAt")
    @classmethod
    def _require_timezone(cls, value: Optional[datetime]) -> Optional[datetime]:
        return None if value is None else _utc(value)

    def to_payload(self) -> dict[str, Any]:
        payload = {"instId": self.instId, "source": self.source, "marketType": self.marketType,
                   "unit": self.unit, "period": self.period, "windowEnd": _iso(self.windowEnd),
                   "points": [point.to_payload() for point in self.points]}
        if self.updatedAt is not None:
            payload["updatedAt"] = _iso(self.updatedAt)
        return payload


class Funding(BaseModel):
    """Current funding rate with its settlement window."""

    model_config = ConfigDict(extra="ignore", allow_inf_nan=False)

    instId: str = Field(min_length=1, max_length=32)
    fundingRate: float = Field(ge=-1, le=1)
    stale: bool = False
    datetime: datetime
    fundingTime: datetime
    nextFundingTime: datetime

    @field_validator("datetime", "fundingTime", "nextFundingTime")
    @classmethod
    def _require_timezone(cls, value: datetime) -> datetime:
        return _utc(value)

    def to_payload(self) -> dict[str, Any]:
        return {"instId": self.instId, "fundingRate": self.fundingRate, "stale": self.stale,
                "datetime": _iso(self.datetime), "fundingTime": _iso(self.fundingTime),
                "nextFundingTime": _iso(self.nextFundingTime)}


class DataCheck(BaseModel):
    """Upstream data quality marker carried with the frozen input."""

    model_config = ConfigDict(extra="ignore")

    key: str = Field(min_length=1, max_length=64)
    status: Literal["ready", "stale", "unavailable", "unsupported"]
    detail: str = Field(max_length=MAX_DETAIL_LENGTH)

    def to_payload(self) -> dict[str, Any]:
        return {"key": self.key, "status": self.status, "detail": self.detail}


class MarketStateRequest(BaseModel):
    """Frozen research input for one approved market's 4H state."""

    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)

    instId: str
    bar: str
    observedAt: datetime
    pairedInstId: Optional[str] = None
    candles: list[Candle] = Field(min_length=REQUIRED_CANDLES, max_length=REQUIRED_CANDLES)
    pairedCandles: list[Candle] = Field(default_factory=list, max_length=REQUIRED_CANDLES)
    orderFlow: Optional[OrderFlow] = None
    funding: Optional[Funding] = None
    dataChecks: list[DataCheck] = Field(default_factory=list, max_length=MAX_DATA_CHECKS)

    @field_validator("observedAt")
    @classmethod
    def _require_timezone(cls, value: datetime) -> datetime:
        return _utc(value)

    @field_validator("instId")
    @classmethod
    def _allowed_instrument(cls, value: str) -> str:
        if value not in ALLOWED_INST_IDS:
            raise ValueError(f"本服务仅接受 {', '.join(ALLOWED_INST_IDS)} 研究输入。")
        return value

    @field_validator("bar")
    @classmethod
    def _allowed_bar(cls, value: str) -> str:
        if value not in ALLOWED_BARS:
            raise ValueError(f"本服务仅接受 {'、'.join(ALLOWED_BARS)} 周期。")
        return value

    @field_validator("pairedInstId")
    @classmethod
    def _allowed_pair(cls, value: Optional[str]) -> Optional[str]:
        if value is None:
            return None
        if value not in ALLOWED_PAIRED_INST_IDS:
            raise ValueError(f"配对合约仅接受 {', '.join(ALLOWED_PAIRED_INST_IDS)}。")
        return value

    @model_validator(mode="after")
    def _evidence_consistency(self) -> "MarketStateRequest":
        period = BAR_SECONDS[self.bar] * 1_000_000
        previous = None
        for candle in self.candles:
            stamp = _utc_microseconds(candle.datetime)
            if stamp % period:
                raise ValueError("K 线时间未对齐到周期边界。")
            if previous is not None and stamp - previous != period:
                raise ValueError("K 线存在缺口或重复。")
            previous = stamp
        observed = _utc_microseconds(self.observedAt)
        latest_closed = observed // period * period - period
        if previous != latest_closed:
            raise ValueError("最后一根已收盘 K 线不是观察时刻的最新已收盘周期。")
        if self.pairedInstId is not None and (
            self.instId != "BTC-USDT-SWAP" or self.pairedInstId != "ETH-USDT-SWAP"
        ):
            raise ValueError("配对模型仅适用于 BTC / ETH，其他市场不得携带 BTC / ETH 配对条件。")
        if self.pairedCandles:
            if self.pairedInstId is None:
                raise ValueError("提供配对行情时必须声明配对合约。")
            if len(self.pairedCandles) != len(self.candles):
                raise ValueError("配对行情与主行情的根数必须一致。")
            for candle, paired in zip(self.candles, self.pairedCandles):
                if _utc_microseconds(candle.datetime) != _utc_microseconds(paired.datetime):
                    raise ValueError("配对行情与主行情的时间窗口未对齐。")
        if self.orderFlow is not None and self.orderFlow.instId != self.instId:
            raise ValueError("订单流的合约与请求合约不一致。")
        if self.funding is not None and self.funding.instId != self.instId:
            raise ValueError("资金费的合约与请求合约不一致。")
        return self

    def to_payload(self) -> dict[str, Any]:
        """Rebuild the legacy research payload from the validated input."""
        payload: dict[str, Any] = {"instId": self.instId, "bar": self.bar,
                                   "observedAt": _iso(self.observedAt),
                                   "pairedInstId": self.pairedInstId,
                                   "candles": [candle.to_payload() for candle in self.candles],
                                   "pairedCandles": [candle.to_payload() for candle in self.pairedCandles],
                                   "orderFlow": self.orderFlow.to_payload() if self.orderFlow else None,
                                   "funding": self.funding.to_payload() if self.funding else None,
                                   "dataChecks": [check.to_payload() for check in self.dataChecks]}
        return payload


class JobSchedule(BaseModel):
    """Natural key for a server-scheduled market-state job."""

    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)

    market: str
    timeframe: str
    closeAt: datetime

    @field_validator("closeAt")
    @classmethod
    def _close_at_utc(cls, value: datetime) -> datetime:
        return _utc(value)


class AiResearchStageInput(BaseModel):
    """Frozen input for one bounded item 31 research stage."""

    model_config = ConfigDict(extra="forbid", populate_by_name=True, allow_inf_nan=False)

    schema_version: Literal["v12.ai-research.stage-input.v1"] = Field(
        default="v12.ai-research.stage-input.v1", alias="schemaVersion"
    )
    item: int = Field(ge=23, le=27)
    task_id: str = Field(alias="taskId", min_length=1, max_length=64)
    run_id: str = Field(alias="runId", min_length=1, max_length=64)
    task_key: str = Field(alias="taskKey", min_length=1, max_length=128)
    idempotency_key: str = Field(alias="idempotencyKey", min_length=1, max_length=180)
    parent_job_id: Optional[str] = Field(default=None, alias="parentJobId", max_length=128)
    proposal: dict[str, Any]
    normalized_proposal: dict[str, Any] = Field(alias="normalizedProposal")
    proposal_hash: str = Field(alias="proposalHash", pattern=r"^[0-9a-f]{64}$")
    verified_parent: Optional[dict[str, Any]] = Field(default=None, alias="verifiedParent")
    stage_constraints: dict[str, Any] = Field(alias="stageConstraints")
    research_only: Literal[True] = Field(alias="researchOnly")

    def to_payload(self) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "schemaVersion": self.schema_version,
            "item": self.item,
            "taskId": self.task_id,
            "runId": self.run_id,
            "taskKey": self.task_key,
            "idempotencyKey": self.idempotency_key,
            "parentJobId": self.parent_job_id,
            "proposal": self.proposal,
            "normalizedProposal": self.normalized_proposal,
            "proposalHash": self.proposal_hash,
            "verifiedParent": self.verified_parent,
            "stageConstraints": self.stage_constraints,
            "researchOnly": self.research_only,
        }
        return payload


class SubmitJobRequest(BaseModel):
    """Frozen job submission accepted from the trusted internal control plane."""

    model_config = ConfigDict(extra="forbid", populate_by_name=True, allow_inf_nan=False)

    task_type: Literal["MARKET_STATE_4H", "BTC_4H_MARKET_STATE", "AI_RESEARCH_STAGE"] = Field(
        alias="taskType"
    )
    subject: str = Field(min_length=1, max_length=191)
    idempotency_key: str = Field(alias="idempotencyKey", min_length=1, max_length=128)
    algorithm_version: str = Field(alias="algorithmVersion", min_length=1, max_length=64)
    parameters: dict[str, Any]
    input: MarketStateRequest | AiResearchStageInput
    max_attempts: int = Field(default=3, alias="maxAttempts", ge=1, le=10)
    schedule: Optional[JobSchedule] = None

    @field_validator("subject", "idempotency_key")
    @classmethod
    def _identifier_text(cls, value: str) -> str:
        if value != value.strip() or any(ord(character) < 32 or ord(character) == 127 for character in value):
            raise ValueError("标识不得包含控制字符或首尾空白。")
        return value

    @field_validator("algorithm_version")
    @classmethod
    def _supported_algorithm(cls, value: str) -> str:
        if value not in SUPPORTED_ALGORITHM_VERSIONS:
            raise ValueError("algorithmVersion 不属于已登记版本。")
        return value

    @model_validator(mode="after")
    def _fixed_job_contract(self) -> "SubmitJobRequest":
        if self.task_type == AI_RESEARCH_STAGE_TYPE:
            if not isinstance(self.input, AiResearchStageInput):
                raise ValueError("AI research job input is invalid.")
            if self.algorithm_version != AI_RESEARCH_STAGE_VERSIONS[self.input.item]:
                raise ValueError("AI research algorithmVersion does not match the registered item.")
            expected = {
                "item": self.input.item,
                "taskId": self.input.task_id,
                "runId": self.input.run_id,
                "taskKey": self.input.task_key,
                "idempotencyKey": self.input.idempotency_key,
                "parentJobId": self.input.parent_job_id,
                "researchOnly": True,
            }
            if self.parameters != expected:
                raise ValueError("AI research parameters do not match the frozen input.")
            if self.schedule is not None:
                raise ValueError("AI research stage must not declare a market-state schedule.")
            return self
        if not isinstance(self.input, MarketStateRequest):
            raise ValueError("Market-state job input is invalid.")
        expected = {"market": self.input.instId, "timeframe": self.input.bar, "candleCount": REQUIRED_CANDLES}
        if self.parameters != expected:
            raise ValueError("任务类型或参数不属于当前白名单。")
        if self.algorithm_version not in {ALGORITHM_VERSION, MARKET_STATE_VERSION}:
            raise ValueError("algorithmVersion does not match the market-state task.")
        if self.task_type == LEGACY_TASK_TYPE and self.input.instId != "BTC-USDT-SWAP":
            raise ValueError("旧 BTC 任务类型只能用于 BTC-USDT-SWAP。")
        if self.schedule is not None:
            closed_at = self.input.candles[-1].datetime + timedelta(seconds=BAR_SECONDS[self.input.bar])
            if (
                self.schedule.market != self.input.instId
                or self.schedule.timeframe != self.input.bar
                or self.schedule.closeAt != closed_at
            ):
                raise ValueError("定时任务自然键必须与冻结输入的合约、周期和收盘时间一致。")
        return self


class CancelRequest(BaseModel):
    """Subject-scoped cancellation request from the trusted internal caller."""

    model_config = ConfigDict(extra="forbid")

    subject: str = Field(min_length=1, max_length=191)
    requested_by: str = Field(alias="requestedBy", min_length=1, max_length=191)

    @field_validator("subject", "requested_by")
    @classmethod
    def _cancel_identifier(cls, value: str) -> str:
        if value != value.strip() or any(ord(character) < 32 or ord(character) == 127 for character in value):
            raise ValueError("标识不得包含控制字符或首尾空白。")
        return value
